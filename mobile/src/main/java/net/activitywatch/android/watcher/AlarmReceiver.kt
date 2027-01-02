package net.activitywatch.android.watcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.SYNC_INTERVAL_MS
import net.activitywatch.android.widget.AsyncBroadcast

private const val TAG = "AlarmReceiver"
private const val ACTION_SYNC_ALARM = "net.activitywatch.android.SYNC_ALARM"

/**
 * Runs [work] detached on IO while bounding how long `PendingResult` stays open ([budgetMs]),
 * preventing BroadcastReceiver ANRs when datastore startup or catch-up ingests stall past
 * Android's 10 s broadcast deadline.
 */
internal fun launchAlarmHeartbeats(
    finish: () -> Unit,
    budgetMs: Long = AsyncBroadcast.DEFAULT_BUDGET_MS,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    log: (String, Throwable?) -> Unit = { message, error -> Log.e(TAG, message, error); Unit },
    work: suspend () -> Unit,
): Job {
    val once = AsyncBroadcast.FinishOnce(finish, log)
    return scope.launch {
        val handedOff = AtomicBoolean(false)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        try {
            val pending = AsyncBroadcast.detached {
                try {
                    work()
                } catch (t: Throwable) {
                    failure.set(t)
                    if (!handedOff.compareAndSet(false, true)) {
                        log("Detached alarm heartbeat failed after broadcast finished", t)
                    }
                }
            }
            val done = withTimeoutOrNull(budgetMs) { pending.await() }
            if (done == null && handedOff.compareAndSet(false, true)) {
                log(
                    "Alarm heartbeat exceeded $budgetMs ms; finishing broadcast while ingest continues",
                    TimeoutException("Alarm heartbeat exceeded $budgetMs ms"),
                )
            } else {
                failure.get()?.let { log("Failed to send heartbeats from alarm", it) }
            }
        } catch (t: Throwable) {
            log("Failed to send heartbeats from alarm", t)
        } finally {
            once.finish()
        }
    }
}

/** Alarms and service after a boot or an app update; [origin] says which. */
internal fun startInBackground(context: Context, origin: String) {
    Log.w(TAG, "Setting up alarms and starting background service after: $origin")
    UsageStatsWatcher(context).setupAlarm()

    // Re-arm the fallback sync alarm directly: AlarmManager alarms do not survive
    // reboots, and on Android 12+/14+ startForegroundService(BackgroundService) can be
    // rejected from BOOT_COMPLETED, in which case SyncScheduler.start() never runs.
    if (AWPreferences(context).isSyncEnabled()) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val syncIntent = Intent(ACTION_SYNC_ALARM).setPackage(context.packageName)
        val pi = PendingIntent.getBroadcast(
            context,
            0,
            syncIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        am.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + SYNC_INTERVAL_MS,
            SYNC_INTERVAL_MS,
            pi,
        )
        Log.i(TAG, "Re-armed fallback sync alarm after $origin")
    }

    val serviceIntent = Intent(
        context,
        net.activitywatch.android.BackgroundService::class.java,
    ).apply {
        putExtra(
            net.activitywatch.android.BackgroundService.EXTRA_START_ORIGIN,
            origin,
        )
    }
    try {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
    } catch (e: IllegalStateException) {
        // Covers ForegroundServiceStartNotAllowedException (API 31+, subclass of
        // IllegalStateException) without referencing an API 31 class on API 26-30.
        Log.e(TAG, "Foreground-service start rejected after $origin; service remains stopped", e)
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.w(TAG, "AlarmReceiver called")
        if (intent.action == "android.intent.action.BOOT_COMPLETED") {
            startInBackground(context, net.activitywatch.android.BackgroundService.START_ORIGIN_BOOT)
        } else if (intent.action == "net.activitywatch.android.watcher.LOG_DATA") {
            Log.w(TAG, "Action ${intent.action}, running sendHeartbeats")
            if (UsageStatsWatcher.isUsageAllowed(context)) {
                val usw = UsageStatsWatcher(context)
                val pendingResult = goAsync()
                launchAlarmHeartbeats(finish = pendingResult::finish) {
                    usw.sendHeartbeatsSuspend()
                }
            }
        } else {
            Log.w(TAG, "Unknown intent $intent with action ${intent.action}, doing nothing")
        }
    }
}
