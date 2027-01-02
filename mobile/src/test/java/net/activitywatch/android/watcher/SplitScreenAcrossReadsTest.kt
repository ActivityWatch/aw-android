package net.activitywatch.android.watcher

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.SystemClock
import com.jakewharton.threetenabp.AndroidThreeTen
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.OffThreadInit
import net.activitywatch.android.RustInterface
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowUsageStatsManager.EventBuilder
import org.threeten.bp.Instant

/** The app that stays open when a split screen ends keeps counting, whenever usage is read. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28], application = Application::class,
    shadows = [SplitScreenAcrossReadsTest.Datastore::class],
    // The parser too, so that it reads the clock this test sets.
    instrumentedPackages = ["net.activitywatch.android.RustInterface", "net.activitywatch.android.parser"],
)
class SplitScreenAcrossReadsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val start = 1_800_000_000_000L

    @Before
    fun setup() {
        AndroidThreeTen.init(context)
        Datastore.sessions.clear()
        Datastore.durableSessions.clear()
        Datastore.failWrites = false
        Datastore.failWritesForPackage = null
        Datastore.failCommits = false
        Datastore.failReadAfterCommit = false
        Datastore.failNextSessionRead = false
        Datastore.throwOnPackage = null
        Datastore.rollbackAfterPackage = null
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(),
            context.packageName, AppOpsManager.MODE_ALLOWED)
    }

    private fun happened(type: Int, minute: Long, app: String) {
        val usage = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        shadowOf(usage).addEvent(
            EventBuilder.buildEvent().setEventType(type).setTimeStamp(start + minute * 60_000L)
                .setPackage(app).setClass("$app.Main").build()
        )
    }

    /** A new watcher each time: Android may have ended the app's process in between. */
    private fun readUsageAt(minute: Long): Int {
        SystemClock.setCurrentTimeMillis(start + minute * 60_000L)
        val watcher = SessionEventWatcher(context)
        val init = OffThreadInit("test-datastore", "test", isMainThread = { false }) { RustInterface(context) }
        watcher.javaClass.getDeclaredField("rust\$delegate").apply { isAccessible = true }
            .set(watcher, lazyOf(init))
        return watcher.processEventsSinceLastUpdate()
    }

    @Test
    fun appThatStaysOpenGetsItsTimeAfterAReadDuringTheSplit() {
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 0, "video")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 5, "chat")
        readUsageAt(8)
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 10, "chat")
        readUsageAt(30)
        readUsageAt(60)

        assertStored("video" to 5L, "chat" to 5L, "video" to 50L)
    }

    @Test
    fun aFailedWriteKeepsTheAppsBehindTheSessionStoredBefore() {
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 0, "video")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 5, "chat")
        readUsageAt(8)
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 10, "chat")
        Datastore.failWrites = true
        assertEquals(0, readUsageAt(30))
        Datastore.failWrites = false
        readUsageAt(60)

        assertStored("video" to 5L, "chat" to 5L, "video" to 50L)
    }

    @Test
    fun rolledBackBatchKeepsTheContextOfTheDurableCursor() {
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 0, "video")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 5, "chat")
        readUsageAt(8)
        Datastore.commit()
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 10, "notes")
        Datastore.failCommits = true
        readUsageAt(15)
        readUsageAt(18)
        Datastore.restart()
        Datastore.failCommits = false
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 20, "notes")
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 25, "chat")
        readUsageAt(60)

        assertStored("video" to 5L, "chat" to 5L, "notes" to 10L, "chat" to 5L, "video" to 35L)
    }

    @Test
    fun aLaterInsertThrowingKeepsTheContextOfTheInsertedPrefix() {
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 0, "video")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 5, "chat")
        readUsageAt(8)
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 10, "notes")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 15, "tool")
        Datastore.throwOnPackage = "tool"
        assertThrows(IllegalStateException::class.java) { readUsageAt(18) }
        // The server can commit a prefix before Android ends the process.
        Datastore.commit()
        Datastore.restart()
        Datastore.throwOnPackage = null
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 20, "tool")
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 25, "notes")
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 30, "chat")
        readUsageAt(60)

        assertStored("video" to 5L, "chat" to 5L, "notes" to 5L, "tool" to 5L,
            "notes" to 5L, "chat" to 5L, "video" to 30L)
    }

    @Test
    fun failedMiddleInsertDoesNotAdvanceTheCursorPastMissingTime() {
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 0, "video")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 5, "chat")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 10, "notes")
        Datastore.failWritesForPackage = "chat"
        assertEquals(1, readUsageAt(15))
        assertStored("video" to 5L)

        Datastore.failWritesForPackage = null
        Datastore.restart()
        readUsageAt(60)
        assertStored("video" to 5L, "chat" to 5L, "notes" to 50L)
    }

    @Test
    fun failedCleanupReadKeepsContextsAndDoesNotInterruptCollection() {
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 0, "video")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 5, "chat")
        readUsageAt(8)
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 10, "notes")
        Datastore.failReadAfterCommit = true
        assertEquals(2, readUsageAt(15))
        val prefs = AWPreferences(context)
        assertEquals(mapOf("video" to "video.Main"), prefs.appsBehindSession(start + 5 * 60_000L))
        assertEquals(mapOf("video" to "video.Main", "chat" to "chat.Main"),
            prefs.appsBehindSession(start + 10 * 60_000L))

        Datastore.failReadAfterCommit = false
        Datastore.restart()
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 20, "notes")
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 25, "chat")
        readUsageAt(60)

        assertStored("video" to 5L, "chat" to 5L, "notes" to 10L, "chat" to 5L, "video" to 35L)
    }

    @Test
    fun automaticCommitRollbackBeforeTheForcedCommitKeepsTheActualCursorContext() {
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 0, "video")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 5, "chat")
        readUsageAt(8)
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 10, "notes")
        // The worker acknowledges the insert before its automatic batch commit. That
        // commit can fail before the later forced commit succeeds in a new transaction.
        Datastore.rollbackAfterPackage = "notes"
        readUsageAt(15)
        Datastore.rollbackAfterPackage = null
        Datastore.restart()
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 20, "notes")
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 25, "chat")
        readUsageAt(60)

        assertStored("video" to 5L, "chat" to 5L, "notes" to 10L, "chat" to 5L, "video" to 35L)
    }

    private fun assertStored(vararg appMinutes: Pair<String, Long>) {
        assertEquals(
            appMinutes.toList(),
            Datastore.sessions.values.map { it.getJSONObject("data").getString("package") to
                Math.round(it.getDouble("duration") / 60) },
        )
    }

    /** Keeps one event per start, with the later end, as the server's merge does. */
    @Implements(RustInterface::class, isInAndroidSdk = false)
    class Datastore {
        companion object {
            val sessions = sortedMapOf<String, JSONObject>()
            val durableSessions = sortedMapOf<String, JSONObject>()
            var failWrites = false
            var failWritesForPackage: String? = null
            var failCommits = false
            var failReadAfterCommit = false
            var failNextSessionRead = false
            var throwOnPackage: String? = null
            var rollbackAfterPackage: String? = null

            fun commit() {
                durableSessions.clear()
                durableSessions.putAll(sessions)
            }

            fun restart() {
                sessions.clear()
                sessions.putAll(durableSessions)
            }
        }

        @Implementation
        fun __constructor__(context: Context?) {}

        @Implementation
        fun setSetting(key: String, value: String): String {
            if (failCommits) return """{"error":"commit failed"}"""
            commit()
            failNextSessionRead = failReadAfterCommit
            return "ok"
        }

        @Implementation
        fun createBucketsHelper(buckets: Map<String, String>, client: String): Boolean = true

        @Implementation
        fun createBucketHelper(bucketId: String, type: String, client: String): Boolean = true

        @Implementation
        fun getEventsJSON(bucketId: String, limit: Int): JSONArray {
            if (bucketId == SESSION_BUCKET_ID && failNextSessionRead) {
                failNextSessionRead = false
                throw JSONException("datastore read failed after commit")
            }
            return JSONArray(if (bucketId == SESSION_BUCKET_ID) listOfNotNull(sessions.values.lastOrNull()) else emptyList<Any>())
        }

        @Implementation
        fun insertEvent(bucketId: String, timestamp: Instant, duration: Double, data: JSONObject): Boolean {
            if (failWrites || data.optString("package") == failWritesForPackage) return false
            if (bucketId != SESSION_BUCKET_ID) return true
            if (data.optString("package") == throwOnPackage) error("insert failed")
            val before = sessions["$timestamp"]?.getDouble("duration") ?: 0.0
            sessions["$timestamp"] = JSONObject().put("timestamp", "$timestamp")
                .put("duration", maxOf(before, duration)).put("data", data)
            if (data.optString("package") == rollbackAfterPackage) restart()
            return true
        }
    }
}
