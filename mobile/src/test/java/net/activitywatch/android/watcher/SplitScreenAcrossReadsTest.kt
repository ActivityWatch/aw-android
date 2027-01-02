package net.activitywatch.android.watcher

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import com.jakewharton.threetenabp.AndroidThreeTen
import net.activitywatch.android.OffThreadInit
import net.activitywatch.android.RustInterface
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
    instrumentedPackages = ["net.activitywatch.android.RustInterface"],
)
class SplitScreenAcrossReadsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val minute = 60_000L
    private val now = System.currentTimeMillis()

    @Before
    fun setup() {
        AndroidThreeTen.init(context)
        Datastore.sessions.clear()
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(),
            context.packageName, AppOpsManager.MODE_ALLOWED)
    }

    private fun happened(type: Int, minutesAgo: Long, app: String) {
        val usage = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        shadowOf(usage).addEvent(
            EventBuilder.buildEvent().setEventType(type).setTimeStamp(now - minutesAgo * minute)
                .setPackage(app).setClass("$app.Main").build()
        )
    }

    /** A new watcher each time: Android may have ended the app's process in between. */
    private fun readUsage() {
        val watcher = SessionEventWatcher(context)
        val init = OffThreadInit("test-datastore", "test", isMainThread = { false }) { RustInterface(context) }
        watcher.javaClass.getDeclaredField("rust\$delegate").apply { isAccessible = true }
            .set(watcher, lazyOf(init))
        watcher.processEventsSinceLastUpdate()
    }

    @Test
    fun appThatStaysOpenGetsItsTimeAfterAReadDuringTheSplit() {
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 60, "video")
        happened(UsageEvents.Event.ACTIVITY_RESUMED, 55, "chat")
        readUsage()
        happened(UsageEvents.Event.ACTIVITY_PAUSED, 50, "chat")
        readUsage()
        readUsage()

        assertEquals(
            listOf("video" to 5L, "chat" to 5L, "video" to 50L),
            Datastore.sessions.values.map { it.getJSONObject("data").getString("package") to
                Math.round(it.getDouble("duration") / 60) },
        )
    }

    /** Keeps one event per start, as the server's merge does. */
    @Implements(RustInterface::class, isInAndroidSdk = false)
    class Datastore {
        companion object {
            val sessions = sortedMapOf<String, JSONObject>()
        }

        @Implementation
        fun __constructor__(context: Context?) {}

        @Implementation
        fun createBucketsHelper(buckets: Map<String, String>, client: String): Boolean = true

        @Implementation
        fun createBucketHelper(bucketId: String, type: String, client: String): Boolean = true

        @Implementation
        fun getEventsJSON(bucketId: String, limit: Int): JSONArray =
            JSONArray(if (bucketId == SESSION_BUCKET_ID) listOfNotNull(sessions.values.lastOrNull()) else emptyList<Any>())

        @Implementation
        fun insertEvent(bucketId: String, timestamp: Instant, duration: Double, data: JSONObject) {
            if (bucketId != SESSION_BUCKET_ID) return
            sessions["$timestamp"] = JSONObject().put("timestamp", "$timestamp")
                .put("duration", duration).put("data", data)
        }
    }
}
