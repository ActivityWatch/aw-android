package net.activitywatch.android.models

import android.app.usage.UsageEvents
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import net.activitywatch.android.utils.attributedPackage
import org.json.JSONObject
import org.threeten.bp.DateTimeUtils
import org.threeten.bp.Instant

data class Event(val timestamp: Instant, val duration: Double = 0.0, val data: JSONObject) {
    companion object {
        fun fromUsageEvent(
            usageEvent: UsageEvents.Event,
            context: Context,
            includeClassname: Boolean = true,
            appLabelCache: MutableMap<String, String>? = null,
        ): Event {
            val timestamp = DateTimeUtils.toInstant(java.util.Date(usageEvent.timeStamp))
            val packageName = attributedPackage(usageEvent)
            val appName = appLabelCache?.get(packageName) ?: run {
                val pm = context.packageManager
                try {
                    val resolved = pm.getApplicationLabel(
                        pm.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                    ).toString()
                    appLabelCache?.put(packageName, resolved)
                    resolved
                } catch (e: PackageManager.NameNotFoundException) {
                    val fallback = "Unknown ($packageName)"
                    appLabelCache?.put(packageName, fallback)
                    fallback
                }
            }

            // Construct the data object in an exception-safe manner
            val data = JSONObject()
            data.put("app", appName)
            data.put("package", packageName)
            if(includeClassname) {
                data.put("classname", usageEvent.className)
            }

            return Event(
                timestamp = timestamp,
                duration = 0.0,
                data = data
            )
        }
    }

    override fun toString(): String {
        val event = JSONObject()
        event.put("timestamp", timestamp)
        event.put("duration", duration)
        event.put("data", data)
        return event.toString()
    }
}