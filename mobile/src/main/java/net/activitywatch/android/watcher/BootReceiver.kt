package net.activitywatch.android.watcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives system `BOOT_COMPLETED` broadcasts so [AlarmReceiver] (which handles
 * app-internal `LOG_DATA` alarms) can remain `android:exported="false"`.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            AlarmReceiver().onReceive(context, intent)
        }
    }
}
