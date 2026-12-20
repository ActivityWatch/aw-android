package net.activitywatch.android.parser

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.os.Build
import net.activitywatch.android.fragments.SHARED_EXPORT_MAX_AGE_MS
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal const val USAGE_EVENTS_DUMP_WINDOW_MS = 15 * 60 * 1000L
private const val USAGE_EVENTS_DUMP_MAX_EVENTS = 2000

data class UsageEventDumpRow(
    val timeMs: Long,
    val type: Int,
    val packageName: String,
    val className: String,
)

data class UsageIntervalDumpRow(
    val packageName: String,
    val lastTimeVisible: Long,
    val lastTimeUsed: Long,
    val totalTimeVisible: Long,
    val totalTimeInForeground: Long,
    val bucketStartMs: Long = 0,
    val bucketEndMs: Long = 0,
)

data class UsageEventsDumpSnapshot(
    val capturedAtMs: Long,
    val windowStartMs: Long,
    val sdkInt: Int,
    val userHandle: String,
    val usageAccessAllowed: Boolean,
    val events: List<UsageEventDumpRow>,
    val intervalStats: List<UsageIntervalDumpRow>,
    val eventsTruncated: Boolean = false,
)

fun usageEventTypeName(type: Int): String = when (type) {
    UsageEvents.Event.ACTIVITY_RESUMED -> "ACTIVITY_RESUMED"
    UsageEvents.Event.ACTIVITY_PAUSED -> "ACTIVITY_PAUSED"
    UsageEvents.Event.ACTIVITY_STOPPED -> "ACTIVITY_STOPPED"
    UsageEvents.Event.USER_INTERACTION -> "USER_INTERACTION"
    UsageEvents.Event.SCREEN_INTERACTIVE -> "SCREEN_INTERACTIVE"
    UsageEvents.Event.SCREEN_NON_INTERACTIVE -> "SCREEN_NON_INTERACTIVE"
    UsageEvents.Event.KEYGUARD_SHOWN -> "KEYGUARD_SHOWN"
    UsageEvents.Event.KEYGUARD_HIDDEN -> "KEYGUARD_HIDDEN"
    UsageEvents.Event.DEVICE_SHUTDOWN -> "DEVICE_SHUTDOWN"
    UsageEvents.Event.DEVICE_STARTUP -> "DEVICE_STARTUP"
    UsageEvents.Event.FOREGROUND_SERVICE_START -> "FOREGROUND_SERVICE_START"
    UsageEvents.Event.FOREGROUND_SERVICE_STOP -> "FOREGROUND_SERVICE_STOP"
    else -> "TYPE_$type"
}

fun collectUsageEventsDump(
    usm: UsageStatsManager,
    nowMs: Long,
    windowMs: Long = USAGE_EVENTS_DUMP_WINDOW_MS,
    sdkInt: Int = Build.VERSION.SDK_INT,
    userHandle: String,
    usageAccessAllowed: Boolean,
): UsageEventsDumpSnapshot {
    val windowStart = nowMs - windowMs
    val events = ArrayDeque<UsageEventDumpRow>(USAGE_EVENTS_DUMP_MAX_EVENTS)
    var truncated = false
    if (usageAccessAllowed) {
        val usageEvents = usm.queryEvents(windowStart, nowMs)
        val event = UsageEvents.Event()
        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            if (events.size >= USAGE_EVENTS_DUMP_MAX_EVENTS) {
                truncated = true
                events.removeFirst()
            }
            events.add(
                UsageEventDumpRow(
                    timeMs = event.timeStamp,
                    type = event.eventType,
                    packageName = event.packageName ?: "",
                    className = event.className ?: "",
                ),
            )
        }
    }

    val intervalStats = mutableListOf<UsageIntervalDumpRow>()
    if (usageAccessAllowed) {
        for (stats in usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, windowStart, nowMs)) {
            val lastVisible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) stats.lastTimeVisible else stats.lastTimeUsed
            val totalVisible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) stats.totalTimeVisible else stats.totalTimeInForeground
            if (maxOf(lastVisible, stats.lastTimeUsed) < windowStart) continue
            intervalStats.add(
                UsageIntervalDumpRow(
                    packageName = stats.packageName ?: "",
                    lastTimeVisible = lastVisible,
                    lastTimeUsed = stats.lastTimeUsed,
                    totalTimeVisible = totalVisible,
                    totalTimeInForeground = stats.totalTimeInForeground,
                    bucketStartMs = stats.firstTimeStamp,
                    bucketEndMs = stats.lastTimeStamp,
                ),
            )
        }
        intervalStats.sortByDescending { it.lastTimeVisible }
    }

    return UsageEventsDumpSnapshot(
        capturedAtMs = nowMs,
        windowStartMs = windowStart,
        sdkInt = sdkInt,
        userHandle = userHandle,
        usageAccessAllowed = usageAccessAllowed,
        events = events.toList(),
        intervalStats = intervalStats,
        eventsTruncated = truncated,
    )
}

fun formatUsageEventsDump(snapshot: UsageEventsDumpSnapshot): String {
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    fun ts(ms: Long): String = if (ms <= 0L) "0" else "${fmt.format(Date(ms))} ($ms)"
    val lines = ArrayList<String>(32 + snapshot.events.size + snapshot.intervalStats.size)
    lines += "ActivityWatch usage-event dump"
    lines += "redact package names you do not want public before posting"
    lines += "captured_at=${ts(snapshot.capturedAtMs)}"
    lines += "window_start=${ts(snapshot.windowStartMs)}"
    lines += "sdk=${snapshot.sdkInt} user=${snapshot.userHandle} usage_access=${snapshot.usageAccessAllowed}"
    lines += "event_count=${snapshot.events.size} truncated=${snapshot.eventsTruncated}"
    lines += ""
    lines += "events:"
    if (snapshot.events.isEmpty()) {
        lines += "(none)"
    } else {
        for (event in snapshot.events) {
            lines += "${ts(event.timeMs)}\t${usageEventTypeName(event.type)}\t${event.packageName}\t${event.className}"
        }
    }
    lines += ""
    lines += "interval_stats (recent packages; totals cover whole buckets, not the event window):"
    if (snapshot.intervalStats.isEmpty()) {
        lines += "(none)"
    } else {
        for (row in snapshot.intervalStats) {
            lines += listOf(
                row.packageName,
                "bucketStart=${ts(row.bucketStartMs)}",
                "bucketEnd=${ts(row.bucketEndMs)}",
                "lastVisible=${ts(row.lastTimeVisible)}",
                "lastUsed=${ts(row.lastTimeUsed)}",
                "totalVisibleMs=${row.totalTimeVisible}",
                "totalForegroundMs=${row.totalTimeInForeground}",
            ).joinToString("\t")
        }
    }
    lines += ""
    return lines.joinToString("\n")
}

fun writeUsageEventsDumpFile(dir: File, text: String, capturedAtMs: Long): File {
    if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
        throw IllegalStateException("could not create ${dir.path}")
    }
    dir.listFiles()?.forEach { old ->
        if (old.isFile && old.name.startsWith("aw-usage-events-") &&
            capturedAtMs - old.lastModified() > SHARED_EXPORT_MAX_AGE_MS
        ) old.delete()
    }
    val file = File(dir, "aw-usage-events-$capturedAtMs.txt")
    file.writeText(text)
    return file
}
