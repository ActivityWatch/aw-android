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
        Datastore.failUnlockWrite = false
        Datastore.stored = "[]"
        Datastore.perBucketStored.clear()
        Datastore.inserted = 0
        Datastore.insertedBuckets.clear()
        Datastore.insertedEvents.clear()
        Datastore.heartbeats.clear()
        Datastore.reads.clear()
        UsageSource.queries = 0
        UsageSource.lastBeginTime = -1L
        net.activitywatch.android.AWPreferences(context).setLastUnlockIngestMs(0L)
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
    fun emptyUnlockBucketUsesSavedUnlockWatermarkWithoutSkippingInterruptedFirstIngest() {
        val prefs = net.activitywatch.android.AWPreferences(context)
        val storedEpochMs = previous.toEpochMilli()
        val unlockMs = storedEpochMs - 60_000L
        Datastore.perBucketStored[SESSION_BUCKET_ID] =
            """[{"timestamp":"$previous","duration":30,"data":{"app":"Notes","package":"org.example.notes"}}]"""
        Datastore.perBucketStored[UNLOCK_BUCKET_ID] = "[]"

        val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val unlockEvent = UsageEvents.Event().apply {
            org.robolectric.util.ReflectionHelpers.setField(this, "mTimeStamp", unlockMs)
            org.robolectric.util.ReflectionHelpers.setField(this, "mEventType", UsageEvents.Event.KEYGUARD_HIDDEN)
            org.robolectric.util.ReflectionHelpers.setField(this, "mPackage", "android")
        }
        shadowOf(usageStatsManager).addEvent(unlockEvent)

        val watcher = SessionEventWatcher(context)
        injectDatastore(watcher)
        // First run with no saved unlock watermark must scan from 0L so earlier unlocks
        // from an interrupted first ingest are recovered.
        watcher.processEventsSinceLastUpdate()

        assertEquals(1, UsageSource.queries)
        assertEquals(0L, UsageSource.lastBeginTime)
        assertEquals(
            "Interrupted first ingest must recover earlier unlocks",
            listOf(unlockMs),
            Datastore.heartbeats.filter { it.bucketId == UNLOCK_BUCKET_ID }.map { it.timestamp.toEpochMilli() },
        )
        assertTrue("Successful unlock ingest must save watermark", prefs.getLastUnlockIngestMs() > 0L)

        // Subsequent run with an empty unlock bucket uses the saved watermark rather than 0L.
        val savedWatermark = prefs.getLastUnlockIngestMs()
        UsageSource.queries = 0
        UsageSource.lastBeginTime = -1L
        watcher.processEventsSinceLastUpdate()

        assertEquals(1, UsageSource.queries)
        assertEquals(
            "Completed empty unlock read must bound the next query with a lookback window",
            minOf(
                storedEpochMs - net.activitywatch.android.parser.LIFECYCLE_LOOKBACK,
                maxOf(0L, savedWatermark - UNLOCK_RESCAN_LOOKBACK_MS),
            ),
            UsageSource.lastBeginTime,
        )
    }

    @Test
    fun emptyUnlockBucket_keepsLookbackWindowForLateUnlocks() {
        val prefs = net.activitywatch.android.AWPreferences(context)
        val savedWatermark = System.currentTimeMillis()
        val lateUnlockMs = savedWatermark - 30_000L
        prefs.setLastUnlockIngestMs(savedWatermark)
        Datastore.perBucketStored[SESSION_BUCKET_ID] =
            """[{"timestamp":"$previous","duration":30,"data":{"app":"Notes","package":"org.example.notes"}}]"""
        Datastore.perBucketStored[UNLOCK_BUCKET_ID] = "[]"

        val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val lateUnlock = UsageEvents.Event().apply {
            org.robolectric.util.ReflectionHelpers.setField(this, "mTimeStamp", lateUnlockMs)
            org.robolectric.util.ReflectionHelpers.setField(this, "mEventType", UsageEvents.Event.KEYGUARD_HIDDEN)
            org.robolectric.util.ReflectionHelpers.setField(this, "mPackage", "android")
        }
        shadowOf(usageStatsManager).addEvent(lateUnlock)

        val watcher = SessionEventWatcher(context)
        injectDatastore(watcher)
        watcher.processEventsSinceLastUpdate()

        assertEquals(
            "Lookback window must still collect unlocks dated just before the saved watermark",
            listOf(lateUnlockMs),
            Datastore.heartbeats.filter { it.bucketId == UNLOCK_BUCKET_ID }.map { it.timestamp.toEpochMilli() },
        )
    }

    @Test
    fun failedUnlockWrite_doesNotAdvanceSavedUnlockWatermarkAndRetries() {
        val prefs = net.activitywatch.android.AWPreferences(context)
        val unlockMs = previous.toEpochMilli() - 60_000L
        Datastore.perBucketStored[SESSION_BUCKET_ID] =
            """[{"timestamp":"$previous","duration":30,"data":{"app":"Notes","package":"org.example.notes"}}]"""
        Datastore.perBucketStored[UNLOCK_BUCKET_ID] = "[]"
        Datastore.failUnlockWrite = true

        val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val unlockEvent = UsageEvents.Event().apply {
            org.robolectric.util.ReflectionHelpers.setField(this, "mTimeStamp", unlockMs)
            org.robolectric.util.ReflectionHelpers.setField(this, "mEventType", UsageEvents.Event.KEYGUARD_HIDDEN)
            org.robolectric.util.ReflectionHelpers.setField(this, "mPackage", "android")
        }
        shadowOf(usageStatsManager).addEvent(unlockEvent)

        val watcher = SessionEventWatcher(context)
        injectDatastore(watcher)
        watcher.processEventsSinceLastUpdate()

        assertEquals(
            "Failed unlock write must not advance the saved unlock watermark",
            0L,
            prefs.getLastUnlockIngestMs(),
        )

        Datastore.failUnlockWrite = false
        watcher.processEventsSinceLastUpdate()

        assertEquals(
            "Retried run must persist the previously failed unlock",
            listOf(unlockMs),
            Datastore.heartbeats.filter { it.bucketId == UNLOCK_BUCKET_ID }.map { it.timestamp.toEpochMilli() },
        )
        assertTrue(
            "Successful retry must advance the saved unlock watermark",
            prefs.getLastUnlockIngestMs() > 0L,
        )
    }

    @Test
    @Config(sdk = [30])
    fun screenStateAndSessionIngestShareASingleQueryEventsCall() {
        val userManager = context.getSystemService(Context.USER_SERVICE) as android.os.UserManager
        shadowOf(userManager).setUserUnlocked(true)
        val screenTimeMs = previous.toEpochMilli() + 20_000L
        val sessionStartMs = previous.toEpochMilli() + 30_000L
        val sessionEndMs = previous.toEpochMilli() + 45_000L
        val unlockMs = previous.toEpochMilli() + 25_000L

        val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        fun addUsageEvent(timeMs: Long, type: Int, pkg: String, cls: String = "") {
            val ev = UsageEvents.Event().apply {
                org.robolectric.util.ReflectionHelpers.setField(this, "mTimeStamp", timeMs)
                org.robolectric.util.ReflectionHelpers.setField(this, "mEventType", type)
                org.robolectric.util.ReflectionHelpers.setField(this, "mPackage", pkg)
                if (cls.isNotEmpty()) {
                    org.robolectric.util.ReflectionHelpers.setField(this, "mClass", cls)
                }
            }
            shadowOf(usageStatsManager).addEvent(ev)
        }
        addUsageEvent(screenTimeMs, UsageEvents.Event.SCREEN_NON_INTERACTIVE, "android")
        addUsageEvent(unlockMs, UsageEvents.Event.KEYGUARD_HIDDEN, "android")
        addUsageEvent(sessionStartMs, UsageEvents.Event.ACTIVITY_RESUMED, "org.example.diary", "MainActivity")
        addUsageEvent(sessionEndMs, UsageEvents.Event.ACTIVITY_PAUSED, "org.example.diary", "MainActivity")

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
        val screenEvents = Datastore.insertedEvents.filter { it.bucketId == SCREEN_STATE_BUCKET_ID }
        assertTrue(
            "Shared queryEvents() pass must save screen-state transition, got $screenEvents",
            screenEvents.any {
                it.timestamp.toEpochMilli() == screenTimeMs &&
                    it.data.optString("screen") == "non-interactive"
            },
        )
        val sessionEvents = Datastore.insertedEvents.filter { it.bucketId == SESSION_BUCKET_ID }
        assertTrue(
            "Shared queryEvents() pass must save foreground session, got $sessionEvents",
            sessionEvents.any {
                it.timestamp.toEpochMilli() == sessionStartMs &&
                    it.data.optString("package") == "org.example.diary" &&
                    it.duration == 15.0
            },
        )
        val unlockEvents = Datastore.heartbeats.filter { it.bucketId == UNLOCK_BUCKET_ID }
        assertEquals(
            "Shared queryEvents() pass must save unlock event",
            listOf(unlockMs),
            unlockEvents.map { it.timestamp.toEpochMilli() },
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

    data class RecordedEvent(
        val bucketId: String,
        val timestamp: Instant,
        val duration: Double,
        val data: JSONObject,
    )

    // Replace JNI only; exercise the real watcher batches and error-object parser.
    @Implements(RustInterface::class, isInAndroidSdk = false)
    class Datastore {
        companion object {
            var failedBucket: String? = null
            var failUnlockWrite = false
            var stored = "[]"
            val perBucketStored = mutableMapOf<String, String>()
            var inserted = 0
            val insertedBuckets = mutableListOf<String>()
            val insertedEvents = mutableListOf<RecordedEvent>()
            val heartbeats = mutableListOf<RecordedEvent>()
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
            insertedEvents.add(RecordedEvent(bucketId, timestamp, duration, data))
        }

        @Implementation
        fun heartbeatHelper(
            bucketId: String,
            timestamp: Instant,
            duration: Double,
            data: JSONObject,
            pulsetime: Double,
        ): Boolean {
            if (failUnlockWrite && bucketId == UNLOCK_BUCKET_ID) return false
            heartbeats.add(RecordedEvent(bucketId, timestamp, duration, data))
            return true
        }
    }
}
