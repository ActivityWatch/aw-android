package net.activitywatch.android.parser

import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager.EventBuilder
import org.robolectric.shadows.ShadowUsageStatsManager.UsageStatsBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class UsageEventsDumpCollectionTest {
    private val now = 1_700_000_000_000L
    private val windowStart = now - USAGE_EVENTS_DUMP_WINDOW_MS
    private val usm: UsageStatsManager
        get() = RuntimeEnvironment.getApplication().getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager

    private fun collect() = collectUsageEventsDump(
        usm = usm, nowMs = now, sdkInt = 28,
        userHandle = "UserHandle{10}", usageAccessAllowed = true,
    )

    private fun addEvents(count: Int) {
        repeat(count) { index ->
            shadowOf(usm).addEvent(EventBuilder.buildEvent()
                .setTimeStamp(windowStart + index + 1)
                .setPackage("com.example.work")
                .setClass("WorkActivity$index")
                .setEventType(when (index) {
                    2598 -> UsageEvents.Event.ACTIVITY_RESUMED
                    2599 -> UsageEvents.Event.ACTIVITY_STOPPED
                    else -> UsageEvents.Event.USER_INTERACTION
                }).build())
        }
    }

    @Test
    fun overflowRetainsNewestEventsIncludingJustReproducedSwitch() {
        addEvents(2600)
        val snapshot = collect()
        assertEquals(2000, snapshot.events.size)
        assertEquals(windowStart + 601, snapshot.events.first().timeMs)
        assertEquals(windowStart + 2600, snapshot.events.last().timeMs)
        assertEquals((601L..2600L).map { windowStart + it }, snapshot.events.map { it.timeMs })
        assertEquals("WorkActivity2598", snapshot.events[1998].className)
        assertEquals(UsageEvents.Event.ACTIVITY_RESUMED, snapshot.events[1998].type)
        assertEquals(UsageEvents.Event.ACTIVITY_STOPPED, snapshot.events[1999].type)
        assertTrue(snapshot.eventsTruncated)
        val text = formatUsageEventsDump(snapshot)
        assertTrue(text.contains("truncated=true"))
        assertTrue(text.contains("ACTIVITY_STOPPED\tcom.example.work\tWorkActivity2599"))
    }

    @Test
    fun exactlyAtCapKeepsAllEventsWithoutTruncation() {
        addEvents(2000)
        val snapshot = collect()
        assertEquals(2000, snapshot.events.size)
        assertEquals(windowStart + 1, snapshot.events.first().timeMs)
        assertEquals(windowStart + 2000, snapshot.events.last().timeMs)
        assertFalse(snapshot.eventsTruncated)
    }

    @Test
    fun noEventsDoesNotReportTruncation() {
        val snapshot = collect()
        assertTrue(snapshot.events.isEmpty())
        assertFalse(snapshot.eventsTruncated)
    }

    @Test
    fun intervalBucketsExcludeOldPackagesAndLabelWholeBucketTotals() {
        for ((pkg, lastUsed) in listOf("old.package" to windowStart - 1, "recent.package" to windowStart + 1)) {
            shadowOf(usm).addUsageStats(UsageStatsManager.INTERVAL_BEST,
                UsageStatsBuilder.newBuilder()
                    .setPackageName(pkg)
                    .setFirstTimeStamp(now - 24 * 60 * 60 * 1000L)
                    .setLastTimeStamp(now)
                    .setLastTimeUsed(lastUsed)
                    .setTotalTimeInForeground(10_800_000L)
                    .build())
        }
        val snapshot = collect()
        assertEquals(listOf("recent.package"), snapshot.intervalStats.map { it.packageName })
        val text = formatUsageEventsDump(snapshot)
        assertFalse(text.contains("old.package"))
        assertTrue(text.contains("bucketStart="))
        assertTrue(text.contains("bucketEnd="))
        assertTrue(text.contains("totals cover whole buckets, not the event window"))
        assertTrue(text.contains("totalForegroundMs=10800000"))
    }
}
