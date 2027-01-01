package net.activitywatch.android.watcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import net.activitywatch.android.BackgroundService

/**
 * Receives the system broadcasts after which ActivityWatch has to start by itself, so
 * [AlarmReceiver] (which handles app-internal `LOG_DATA` alarms) can remain
 * `android:exported="false"`: `BOOT_COMPLETED`, and `MY_PACKAGE_REPLACED`, because an app
 * update ends the running app and Android doesn't bring its service back.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> startInBackground(context, BackgroundService.START_ORIGIN_BOOT)
            Intent.ACTION_MY_PACKAGE_REPLACED -> startInBackground(context, BackgroundService.START_ORIGIN_UPDATE)
        }
    }
}
