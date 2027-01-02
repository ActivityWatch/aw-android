package net.activitywatch.android.workers

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.SYNC_INTERVAL_MS
import net.activitywatch.android.SyncInterface
import net.activitywatch.android.alarmSyncIsRedundant
import kotlin.coroutines.resume

private const val TAG = "SyncWorker"

/** Keeps alarm-triggered sync and SAF mirroring inside WorkManager's process lifecycle. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // Each retry is a new attempt. Sync may have been disabled since the alarm
        // was delivered or the previous attempt failed; do not initialize JNI then.
        val prefs = AWPreferences(applicationContext)
        if (!prefs.isSyncEnabled()) {
            Log.i(TAG, "Sync is disabled; skipping queued background sync")
            return@withContext Result.success()
        }
        // Checked again here, not only when the alarm was delivered: a worker can start
        // after a Handler pass that began or finished in between, and would then repeat it.
        val lastHandlerPassAt = prefs.getHandlerPassAt()
        if (alarmSyncIsRedundant(lastHandlerPassAt, System.currentTimeMillis())) {
            Log.i(TAG, "Scheduler synced since the alarm; skipping fallback sync")
            return@withContext Result.success()
        }
        val syncInterface = try {
            SyncInterface(applicationContext)
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "aw-sync native library unavailable; skipping sync", e)
            return@withContext Result.failure()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize sync", e)
            return@withContext Result.failure()
        }
        suspendCancellableCoroutine { continuation ->
            // When WorkManager stops or cancels this worker, propagate the cancellation to the
            // SyncInterface executor so the SAF mirror thread is also interrupted promptly.
            // Without this, the executor continues copying files after the coroutine is cancelled,
            // leaving a truncated SAF write running without WorkManager's lifecycle protection.
            continuation.invokeOnCancellation { syncInterface.cancel() }

            try {
                syncInterface.syncBothAndMirrorAsync { success, message ->
                    if (!continuation.isActive) return@syncBothAndMirrorAsync

                    // The alarm-triggered path runs independently of SyncScheduler (whose in-process
                    // Handler chain may be dead after a process kill) — re-anchor here too, or the
                    // "Next sync" display gets stuck showing a stale/past time forever after a restart.
                    AWPreferences(applicationContext).setSchedulerNextRunAt(
                        System.currentTimeMillis() + SYNC_INTERVAL_MS
                    )

                    if (success) {
                        Log.i(TAG, "Automatic sync completed successfully: $message")
                        continuation.resume(Result.success())
                    } else {
                        Log.w(TAG, "Automatic sync failed: $message")
                        continuation.resume(if (runAttemptCount < 2) Result.retry() else Result.failure())
                    }
                }
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "aw-sync native library unavailable; skipping sync", e)
                continuation.resume(Result.failure())
            } catch (e: Exception) {
                Log.e(TAG, "Failed to perform sync", e)
                continuation.resume(Result.failure())
            }
        }
    }
}
