package net.activitywatch.android.watcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.SYNC_INTERVAL_MS
import net.activitywatch.android.widget.AsyncBroadcast

private const val TAG = "AlarmReceiver"
private const val ACTION_SYNC_ALARM = "net.activitywatch.android.SYNC_ALARM"

/** The receiver's heartbeat/completion path, with its existing unbounded IO lifetime. */
internal fun launchAlarmHeartbeats(
    finish: () -> Unit,
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    log: (String, Throwable?) -> Unit = { message, error -> Log.e(TAG, message, error); Unit },
    work: suspend () -> Unit,
): Job {
    val once = AsyncBroadcast.FinishOnce(finish, log)
    return scope.launch {
        try {
            work()
        } catch (e: Exception) {
            log("Failed to send heartbeats from alarm", e)
        } finally {
            once.finish()
        }
    }
}

internal fun handleBootCompleted(context: Context) {
    Log.w(TAG, "Received BOOT_COMPLETED, setting up alarms and starting background service")
    UsageStatsWatcher(context).setupAlarm()

    // Re-arm the fallback sync alarm directly on boot: AlarmManager alarms do not survive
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
        Log.i(TAG, "Re-armed fallback sync alarm after boot")
    }

    val serviceIntent = Intent(
        context,
        net.activitywatch.android.BackgroundService::class.java,
    ).apply {
        putExtra(
            net.activitywatch.android.BackgroundService.EXTRA_START_ORIGIN,
            net.activitywatch.android.BackgroundService.START_ORIGIN_BOOT,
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
        Log.e(TAG, "Foreground-service start rejected after boot; service remains stopped", e)
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.w(TAG, "AlarmReceiver called")
        if (intent.action == "android.intent.action.BOOT_COMPLETED") {
            handleBootCompleted(context)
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
