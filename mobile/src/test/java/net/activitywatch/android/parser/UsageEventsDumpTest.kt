package net.activitywatch.android.parser

import android.app.usage.UsageEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UsageEventsDumpTest {
    @Test
    fun typeNamesMatchAndroidConstants() {
        assertEquals("ACTIVITY_RESUMED", usageEventTypeName(UsageEvents.Event.ACTIVITY_RESUMED))
        assertEquals("ACTIVITY_PAUSED", usageEventTypeName(UsageEvents.Event.ACTIVITY_PAUSED))
        assertEquals("ACTIVITY_STOPPED", usageEventTypeName(UsageEvents.Event.ACTIVITY_STOPPED))
        assertEquals("SCREEN_NON_INTERACTIVE", usageEventTypeName(UsageEvents.Event.SCREEN_NON_INTERACTIVE))
        assertEquals("KEYGUARD_HIDDEN", usageEventTypeName(UsageEvents.Event.KEYGUARD_HIDDEN))
        assertEquals("USER_INTERACTION", usageEventTypeName(UsageEvents.Event.USER_INTERACTION))
        assertEquals("TYPE_99", usageEventTypeName(99))
    }

    @Test
    fun formatIncludesSwitchAndFrozenLastVisible() {
        val snapshot = UsageEventsDumpSnapshot(
            capturedAtMs = 1_700_000_000_000L,
            windowStartMs = 1_700_000_000_000L - 15 * 60 * 1000L,
            sdkInt = 35,
            userHandle = "UserHandle{10}",
            usageAccessAllowed = true,
            events = listOf(
                UsageEventDumpRow(1_700_000_000_000L - 20_000L, UsageEvents.Event.ACTIVITY_RESUMED, "com.vk.vkclient", "Main"),
                UsageEventDumpRow(1_700_000_000_000L - 5_000L, UsageEvents.Event.ACTIVITY_STOPPED, "com.vk.vkclient", "Main"),
            ),
            intervalStats = listOf(
                UsageIntervalDumpRow(
                    packageName = "com.vk.vkclient",
                    lastTimeVisible = 1_700_000_000_000L - 5_000L,
                    lastTimeUsed = 1_700_000_000_000L - 5_000L,
                    totalTimeVisible = 15_000L,
                    totalTimeInForeground = 15_000L,
                ),
            ),
        )
        val text = formatUsageEventsDump(snapshot)
        assertTrue(text.contains("user=UserHandle{10}"))
        assertTrue(text.contains("ACTIVITY_RESUMED\tcom.vk.vkclient\tMain"))
        assertTrue(text.contains("ACTIVITY_STOPPED\tcom.vk.vkclient\tMain"))
        assertTrue(text.contains("lastVisible="))
        assertTrue(text.contains("com.vk.vkclient"))
        assertFalse(text.contains("truncated=true"))
    }

    @Test
    fun formatRecordsEmptyQueryAndDeniedAccess() {
        val snapshot = UsageEventsDumpSnapshot(
            capturedAtMs = 1_700_000_000_000L,
            windowStartMs = 1_699_000_000_000L,
            sdkInt = 36,
            userHandle = "UserHandle{10}",
            usageAccessAllowed = false,
            events = emptyList(),
            intervalStats = emptyList(),
        )
        val text = formatUsageEventsDump(snapshot)
        assertTrue(text.contains("usage_access=false"))
        assertTrue(text.contains("event_count=0"))
        assertTrue(text.contains("(none)"))
    }

    @Test
    fun writeDumpFileExpiresOnlyOldSharedFiles() {
        val dir = File.createTempFile("aw-dump", "dir").apply {
            delete()
            mkdirs()
        }
        val now = System.currentTimeMillis()
        try {
            val old = File(dir, "aw-usage-events-old.txt").apply {
                writeText("old")
                setLastModified(now - 25 * 60 * 60 * 1000L)
            }
            val recent = File(dir, "aw-usage-events-recent.txt").apply { writeText("recent") }
            val otherExport = File(dir, "dashboard-export.json").apply {
                writeText("other export")
                setLastModified(now - 25 * 60 * 60 * 1000L)
            }
            val file = writeUsageEventsDumpFile(dir, "new", now)
            assertFalse(old.exists())
            assertEquals("recent", recent.readText())
            assertEquals("other export", otherExport.readText())
            assertEquals("new", file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun writeDumpFileUsesCaptureTimestamp() {
        val dir = File.createTempFile("aw-dump", "dir").apply {
            delete()
            mkdirs()
        }
        try {
            val file = writeUsageEventsDumpFile(dir, "hello\n", 42L)
            assertEquals("aw-usage-events-42.txt", file.name)
            assertEquals("hello\n", file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
