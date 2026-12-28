package net.activitywatch.android

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val TAG = "SyncScheduler"
// internal (not private): SyncSettingsActivity reads this to render "next sync at" without
// duplicating the interval or requiring a data-model change.
internal const val SYNC_INTERVAL_MS = 15 * 60 * 1000L

// The in-process Handler chain and the AlarmManager fallback both run every
// SYNC_INTERVAL_MS. While the Handler chain is alive its last pass is always less than
// one interval old, so the alarm only syncs once the chain's last pass is a full interval
// old, i.e. the chain has stopped. Only the chain's own passes count
// ([AWPreferences.getHandlerPassAt]): counting the fallback's syncs would make it skip
// every other alarm once the chain is gone.
internal fun alarmSyncIsRedundant(lastHandlerPassAt: Long?, now: Long): Boolean =
    lastHandlerPassAt != null && now - lastHandlerPassAt in 0 until SYNC_INTERVAL_MS
private const val ACTION_SYNC_ALARM = "net.activitywatch.android.SYNC_ALARM"

class SyncScheduler(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = AWPreferences(context)
    private val lifecycleLock = Any()
    @Volatile private var syncInterface: SyncInterface? = null
    @Volatile private var isRunning = false
    private var startGeneration = 0L
    private var initJob: Job? = null

    private val syncRunnable = object : Runnable {
        override fun run() {
            if (isRunning) {
                performSync()
                // Next sync is scheduled inside the performSync callback, after the current one completes.
            }
        }
    }

    fun start() {
        val generation: Long
        synchronized(lifecycleLock) {
            if (isRunning) {
                Log.w(TAG, "Sync scheduler already running")
                return
            }
            Log.i(TAG, "Starting sync scheduler - first sync in 1 minute, then every 15 minutes")
            isRunning = true
            generation = ++startGeneration
            initJob?.cancel()
            // Construct SyncInterface on IO — its init{} block resolves the sync directory,
            // sets XDG env vars, and calls JNI (getDeviceName), all of which can block on
            // cold starts and would risk an ANR if done on the main thread.
            initJob = CoroutineScope(Dispatchers.IO).launch {
                try {
                    val si = SyncInterface(context)
                    synchronized(lifecycleLock) {
                        if (!isRunning || generation != startGeneration) {
                            Log.i(TAG, "Sync scheduler stopped during init; skipping arming")
                            return@launch
                        }
                        syncInterface = si
                        // Handler and AlarmManager calls are thread-safe; post from IO is fine.
                        val firstRunAt = System.currentTimeMillis() + 60 * 1000L
                        // A sync from before a stop()/start() may still be in flight and repost
                        // syncRunnable when it completes; removing first keeps a single chain.
                        handler.removeCallbacks(syncRunnable)
                        handler.postDelayed(syncRunnable, 60 * 1000L)
                        prefs.setSchedulerNextRunAt(firstRunAt)
                        scheduleAlarm()
                    }
                } catch (e: UnsatisfiedLinkError) {
                    Log.e(TAG, "aw-sync native library unavailable; sync scheduler disabled", e)
                    synchronized(lifecycleLock) {
                        if (generation == startGeneration) isRunning = false
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start sync scheduler", e)
                    synchronized(lifecycleLock) {
                        if (generation == startGeneration) isRunning = false
                    }
                }
            }
        }
    }

    fun stop() {
        Log.i(TAG, "Stopping sync scheduler (Handler chain stopped; AlarmManager fallback kept alive)")
        synchronized(lifecycleLock) {
            startGeneration++
            isRunning = false
            initJob?.cancel()
            initJob = null
            handler.removeCallbacks(syncRunnable)
        }
        // Intentionally do NOT cancel the AlarmManager alarm here: if the service is killed by
        // the OS (including on OEM devices that suppress START_STICKY restarts), the alarm must
        // survive to fire SyncAlarmReceiver. The alarm is only ever registered once (in start())
        // and is idempotent across service restarts.
    }

    /**
     * Stops the scheduler when the user has disabled sync, also disarming the 15-minute
     * wakeup alarm so the device is not woken merely to discover sync is off.
     */
    fun disable() {
        stop()
        prefs.setSchedulerNextRunAt(0L)
        cancelAlarm(context)
    }

    private fun getSyncPendingIntent(): PendingIntent {
        val intent = Intent(ACTION_SYNC_ALARM).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleAlarm() {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            android.os.SystemClock.elapsedRealtime() + SYNC_INTERVAL_MS,
            SYNC_INTERVAL_MS,
            getSyncPendingIntent()
        )
        Log.i(TAG, "Scheduled AlarmManager fallback sync every 15 minutes")
    }

    private fun performSync() {
        val si = syncInterface ?: return
        Log.i(TAG, "Performing automatic sync...")
        // Recorded when the pass starts too, so an alarm delivered while it runs sees it.
        prefs.setHandlerPassAt(System.currentTimeMillis())

        si.syncBothAsync { success, message ->
            if (success) {
                Log.i(TAG, "Automatic sync completed successfully: $message")
            } else {
                Log.w(TAG, "Automatic sync failed: $message")
            }
            // Schedule next sync only after this one completes, preventing overlapping JNI calls.
            // Recorded even when this pass was skipped because the fallback was already
            // syncing: the chain is alive and has its next pass scheduled, so the next alarm
            // must not run a sync just before it.
            val finishedAt = System.currentTimeMillis()
            prefs.setHandlerPassAt(finishedAt)
            synchronized(lifecycleLock) {
                if (isRunning) {
                    val nextRunAt = finishedAt + SYNC_INTERVAL_MS
                    Log.i(TAG, "Scheduling next sync in 15 minutes")
                    handler.removeCallbacks(syncRunnable)
                    handler.postDelayed(syncRunnable, SYNC_INTERVAL_MS)
                    prefs.setSchedulerNextRunAt(nextRunAt)
                }
            }
        }
    }

    companion object {
        // Called by SyncAlarmReceiver when sync is disabled, to cancel a stale alarm left
        // from a previous enable session or an older build that registered it before the pref existed.
        fun cancelAlarm(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(ACTION_SYNC_ALARM).setPackage(context.packageName)
            val pi = PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                am.cancel(pi)
                pi.cancel()
                Log.i(TAG, "Cancelled stale AlarmManager sync alarm (sync disabled)")
            }
        }
    }
}
