package net.activitywatch.android.watcher

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.util.Log
import com.jakewharton.threetenabp.AndroidThreeTen
import net.activitywatch.android.OffThreadInit
import net.activitywatch.android.RustInterface
import net.activitywatch.android.parseEventsJSON
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowUsageStatsManager
import org.threeten.bp.Instant
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28], application = Application::class,
    shadows = [FailedEventReadTest.Datastore::class, FailedEventReadTest.UsageSource::class],
    instrumentedPackages = ["net.activitywatch.android.RustInterface"],
)
class FailedEventReadTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val previous = Instant.parse("2026-11-05T12:00:00Z")

    @Before
    fun setup() {
        AndroidThreeTen.init(context)
        Datastore.failedBucket = null
        Datastore.stored = "[]"
        Datastore.perBucketStored.clear()
        Datastore.inserted = 0
        Datastore.insertedBuckets.clear()
        Datastore.reads.clear()
        UsageSource.queries = 0
        UsageSource.lastBeginTime = -1L
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(),
            context.packageName, AppOpsManager.MODE_ALLOWED)
    }

    private fun injectDatastore(watcher: Any) {
        val init = OffThreadInit("test-datastore", "test", isMainThread = { false }) {
            RustInterface(context)
        }
        watcher.javaClass.getDeclaredField("rust\$delegate").apply { isAccessible = true }
            .set(watcher, lazyOf(init))
    }

    @Test
    fun failedSessionReadAbortsWithoutResettingCursor() {
        val watcher = SessionEventWatcher(context)
        injectDatastore(watcher)
        watcher.lastUpdated = previous
        Datastore.failedBucket = SESSION_BUCKET_ID

        assertEquals(0, watcher.processEventsSinceLastUpdate())
        assertEquals(previous, watcher.lastUpdated)
        assertEquals(listOf(SESSION_BUCKET_ID), Datastore.reads)
        assertEquals(0, UsageSource.queries)
    }

    @Test
    fun failedUnlockReadAbortsWithoutResettingSessionCursor() {
        val watcher = SessionEventWatcher(context)
        injectDatastore(watcher)
        watcher.lastUpdated = previous
        Datastore.failedBucket = UNLOCK_BUCKET_ID

        assertEquals(0, watcher.processEventsSinceLastUpdate())
        assertEquals(previous, watcher.lastUpdated)
        assertEquals(listOf(SESSION_BUCKET_ID, UNLOCK_BUCKET_ID), Datastore.reads)
        assertEquals(0, UsageSource.queries)
    }

    @Test
    fun emptyBucketsStillAllowFirstRun() {
        val watcher = SessionEventWatcher(context)
        injectDatastore(watcher)
        watcher.lastUpdated = previous

        assertEquals(0, watcher.processEventsSinceLastUpdate())
        assertEquals(null, watcher.lastUpdated)
        assertEquals(listOf(SESSION_BUCKET_ID, UNLOCK_BUCKET_ID), Datastore.reads)
        assertEquals(1, UsageSource.queries)
    }

    // The system log ends up in bug reports, so the apps somebody used must not be in it.
    private fun logged(tag: String, text: String) =
        ShadowLog.getLogsForTag(tag).orEmpty().any { text in it.msg }

    @Test
    fun usedAppsAreLoggedOnlyOnRequest() {
        for (level in listOf(Log.INFO, Log.DEBUG)) {
            ShadowLog.clear()
            ShadowLog.setLoggable(SessionEventWatcher.TAG, level)
            val watcher = SessionEventWatcher(context)
            injectDatastore(watcher)

            watcher.insertSessionEvent("org.example.diary", "Diary", startTime = 0, durationMs = 5000)

            assertEquals(level == Log.DEBUG, logged(SessionEventWatcher.TAG, "Diary"))
        }
        assertEquals(2, Datastore.inserted)
    }

    @Test
    fun lastUsedAppIsLoggedOnlyOnRequest() {
        Datastore.stored = """[{"timestamp":"$previous","duration":5,"data":{"app":"Diary"}}]"""
        for (level in listOf(Log.INFO, Log.DEBUG)) {
            ShadowLog.clear()
            ShadowLog.setLoggable(UsageStatsWatcher.TAG, level)
            val watcher = UsageStatsWatcher(context)
            injectDatastore(watcher)

            runLegacyBatch(watcher)

            assertTrue(logged(UsageStatsWatcher.TAG, "lastUpdated: $previous"))
            assertEquals(level == Log.DEBUG, logged(UsageStatsWatcher.TAG, "Diary"))
        }
    }

    private fun runLegacyBatch(watcher: UsageStatsWatcher): Int? {
        val taskClass = Class.forName("net.activitywatch.android.watcher.UsageStatsWatcher\$SendHeartbeatsTask")
        val task = taskClass.getDeclaredConstructor(UsageStatsWatcher::class.java)
            .apply { isAccessible = true }.newInstance(watcher)
        return taskClass.getDeclaredMethod("doInBackground", Array<URL>::class.java)
            .apply { isAccessible = true }.invoke(task, emptyArray<URL>()) as Int?
    }

    @Test
    fun failedLegacyReadAbortsWithoutResettingCursor() {
        val watcher = UsageStatsWatcher(context)
        injectDatastore(watcher)
        watcher.lastUpdated = previous
        Datastore.failedBucket = SESSION_BUCKET_ID

        assertEquals(0, runLegacyBatch(watcher))
        assertEquals(previous, watcher.lastUpdated)
        assertEquals(0, UsageSource.queries)
    }

    @Test
    fun emptyLegacyBucketStillAllowsFirstRun() {
        val watcher = UsageStatsWatcher(context)
        injectDatastore(watcher)
        watcher.lastUpdated = previous

        assertEquals(0, runLegacyBatch(watcher))
        assertEquals(null, watcher.lastUpdated)
        assertEquals(1, UsageSource.queries)
    }

    @Test
    fun emptyUnlockBucketDoesNotTriggerEpochZeroUsageEventsScanWhenSessionsExist() {
        val storedEpochMs = previous.toEpochMilli()
        Datastore.perBucketStored[SESSION_BUCKET_ID] =
            """[{"timestamp":"$previous","duration":30,"data":{"app":"Notes","package":"org.example.notes"}}]"""
        Datastore.perBucketStored[UNLOCK_BUCKET_ID] = "[]"

        val watcher = SessionEventWatcher(context)
        injectDatastore(watcher)
        watcher.processEventsSinceLastUpdate()

        assertEquals(1, UsageSource.queries)
        assertEquals(
            "Empty unlock bucket must not reset queryEvents beginTime to 0L when sessions exist",
            storedEpochMs - net.activitywatch.android.parser.LIFECYCLE_LOOKBACK,
            UsageSource.lastBeginTime,
        )
    }

    @Test
    @Config(sdk = [30])
    fun screenStateAndSessionIngestShareASingleQueryEventsCall() {
        val userManager = context.getSystemService(Context.USER_SERVICE) as android.os.UserManager
        shadowOf(userManager).setUserUnlocked(true)
        Datastore.perBucketStored[SCREEN_STATE_BUCKET_ID] =
            """[{"timestamp":"$previous","duration":10,"data":{"screen":"interactive","keyguard":"hidden"}}]"""
        Datastore.perBucketStored[SESSION_BUCKET_ID] =
            """[{"timestamp":"$previous","duration":10,"data":{"app":"Notes","package":"org.example.notes"}}]"""
        Datastore.perBucketStored[UNLOCK_BUCKET_ID] = "[]"

        val watcher = SessionEventWatcher(context)
        injectDatastore(watcher)
        watcher.processEventsSinceLastUpdate()

        assertEquals(
            "ScreenStateWatcher and SessionParser must share a single queryEvents() Binder IPC",
            1,
            UsageSource.queries,
        )
        assertTrue(
            "Shared queryEvents() pass must still commit the extended screen-state span",
            SCREEN_STATE_BUCKET_ID in Datastore.insertedBuckets,
        )
    }

    @Implements(UsageStatsManager::class)
    class UsageSource : ShadowUsageStatsManager() {
        companion object {
            var queries = 0
            var lastBeginTime = -1L
        }

        @Implementation
        public override fun queryEvents(beginTime: Long, endTime: Long): UsageEvents {
            queries++
            lastBeginTime = beginTime
            return super.queryEvents(beginTime, endTime)
        }
    }

    // Replace JNI only; exercise the real watcher batches and error-object parser.
    @Implements(RustInterface::class, isInAndroidSdk = false)
    class Datastore {
        companion object {
            var failedBucket: String? = null
            var stored = "[]"
            val perBucketStored = mutableMapOf<String, String>()
            var inserted = 0
            val insertedBuckets = mutableListOf<String>()
            val reads = mutableListOf<String>()
        }

        @Implementation
        fun __constructor__(context: Context?) {}

        @Implementation
        fun createBucketsHelper(buckets: Map<String, String>, client: String): Boolean = true

        @Implementation
        fun createBucketHelper(bucketId: String, type: String, client: String): Boolean = true

        @Implementation
        fun getEvents(bucketId: String, limit: Int): String =
            if (bucketId == failedBucket) """{"error":"read failed"}"""
            else perBucketStored[bucketId] ?: stored

        @Implementation
        fun getEventsJSON(bucketId: String, limit: Int): JSONArray {
            reads.add(bucketId)
            val payload = if (bucketId == failedBucket) {
                """{"error":"read failed"}"""
            } else {
                perBucketStored[bucketId] ?: stored
            }
            return parseEventsJSON(payload)
        }

        @Implementation
        fun insertEvent(bucketId: String, timestamp: Instant, duration: Double, data: JSONObject) {
            inserted++
            insertedBuckets.add(bucketId)
        }
    }
}
