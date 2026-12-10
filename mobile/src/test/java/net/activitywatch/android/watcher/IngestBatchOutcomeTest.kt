package net.activitywatch.android.watcher

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.testing.TestWorkerBuilder
import com.jakewharton.threetenabp.AndroidThreeTen
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import net.activitywatch.android.OffThreadInit
import net.activitywatch.android.RustInterface
import net.activitywatch.android.parseBucketsJSON
import net.activitywatch.android.parseEventsJSON
import net.activitywatch.android.workers.EventParsingWorker
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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
import org.robolectric.shadows.ShadowUsageStatsManager
import org.threeten.bp.Instant

/**
 * A session batch either persists what Android reported or fails visibly: an unreadable
 * cursor establishes a persistent recovery boundary instead of replaying stored history,
 * a contended call waits for the running ingest, and the worker retries a failed batch
 * instead of reporting success.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28], application = Application::class,
    shadows = [IngestBatchOutcomeTest.Datastore::class, IngestBatchOutcomeTest.UsageSource::class],
    instrumentedPackages = ["net.activitywatch.android.RustInterface"],
)
class IngestBatchOutcomeTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val previous = Instant.parse("2026-11-05T12:00:00Z")
    private val background = Executors.newSingleThreadExecutor()

    @Before
    fun setup() {
        AndroidThreeTen.init(context)
        Datastore.reset()
        context.getSharedPreferences("session-ingest-recovery", Context.MODE_PRIVATE).edit().clear().commit()
        UsageSource.queries = 0
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(),
            context.packageName, AppOpsManager.MODE_ALLOWED)
    }

    @After
    fun teardown() {
        background.shutdownNow()
    }

    private fun watcher(): SessionEventWatcher {
        val watcher = SessionEventWatcher(context)
        val init = OffThreadInit("test-datastore", "test", isMainThread = { false }) {
            RustInterface(context)
        }
        watcher.javaClass.getDeclaredField("rust\$delegate").apply { isAccessible = true }
            .set(watcher, lazyOf(init))
        watcher.lastUpdated = previous
        return watcher
    }

    private fun assertBatchFailsWithoutQuerying(watcher: SessionEventWatcher) {
        assertThrows(SessionEventWatcher.IngestFailedException::class.java) {
            watcher.processEventsSinceLastUpdate()
        }
        assertEquals(previous, watcher.lastUpdated)
        assertEquals(0, UsageSource.queries)
    }

    private val readable = """{"timestamp": "2026-11-06T08:00:00Z", "duration": 60, "data": {}}"""
    private val missing = """{"duration": 60, "data": {}}"""
    private val malformed = """{"timestamp": "not a time", "duration": 60, "data": {}}"""

    private fun unreadableWindow(): String =
        List(20) { malformed }.joinToString(",", "[", "]")

    @Test
    fun corruptNewestSessionDoesNotReplayOlderStoredSessionsAndKeepsItsRecoveryBoundary() {
        Datastore.events[SESSION_BUCKET_ID] = "[$missing, $readable]"
        val usage = shadowOf(context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager)
        val oldStart = Instant.parse("2026-11-06T08:00:00Z").toEpochMilli()
        usage.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent()
            .setPackage("example.old").setClass("Main").setTimeStamp(oldStart)
            .setEventType(UsageEvents.Event.ACTIVITY_RESUMED).build())
        usage.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent()
            .setPackage("example.old").setClass("Main").setTimeStamp(oldStart + 60_000)
            .setEventType(UsageEvents.Event.ACTIVITY_PAUSED).build())

        val before = System.currentTimeMillis()
        val first = watcher()
        assertEquals("must not reinsert the older stored session", 0, first.processEventsSinceLastUpdate())
        val boundary = first.lastUpdated!!
        assertTrue(boundary.toEpochMilli() >= before)
        assertEquals(0, Datastore.sessionWrites)
        // A new watcher (as on the next worker/app launch), with the corrupt newest row
        // still in place, must retain the boundary rather than moving it forward forever.
        val next = watcher()
        assertEquals(0, next.processEventsSinceLastUpdate())
        assertEquals(boundary, next.lastUpdated)
    }

    @Test
    fun recoveryCollectsNewSessionsAndUnlocksThenHandsOffToReadableCursors() {
        val boundary = System.currentTimeMillis() - 120_000L
        val preferences = context.getSharedPreferences("session-ingest-recovery", Context.MODE_PRIVATE)
        preferences.edit().putLong(SESSION_BUCKET_ID, boundary)
            .putLong(UNLOCK_BUCKET_ID, boundary).commit()
        Datastore.events[SESSION_BUCKET_ID] = "[$malformed, $readable]"
        Datastore.events[UNLOCK_BUCKET_ID] = "[$missing, $readable]"
        val usage = shadowOf(context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager)
        fun event(type: Int, at: Long) {
            usage.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent()
                .setPackage("example.new").setClass("Main").setTimeStamp(at)
                .setEventType(type).build())
        }
        event(UsageEvents.Event.ACTIVITY_RESUMED, boundary + 10_000)
        event(UsageEvents.Event.ACTIVITY_PAUSED, boundary + 70_000)
        event(UsageEvents.Event.KEYGUARD_HIDDEN, boundary) // recovery lower bound is exclusive
        event(UsageEvents.Event.KEYGUARD_HIDDEN, boundary + 5_000)
        assertEquals(1, watcher().processEventsSinceLastUpdate())
        assertEquals(1, Datastore.sessionWrites)
        assertEquals(1, Datastore.unlockWrites)

        // Writes update the shadow's stored rows, so this handoff must happen without
        // the test replacing the read response. Keep the corrupt historical row too.
        assertEquals(3, JSONArray(Datastore.events[SESSION_BUCKET_ID]).length())
        val next = watcher()
        next.processEventsSinceLastUpdate()
        assertEquals(Instant.ofEpochMilli(boundary + 10_000), next.lastUpdated)
        assertFalse(preferences.contains(SESSION_BUCKET_ID))
        assertFalse(preferences.contains(UNLOCK_BUCKET_ID))
        assertEquals("stored unlock must not be replayed", 1, Datastore.unlockWrites)
        assertEquals("only the newest session is extended, not duplicated",
            3, JSONArray(Datastore.events[SESSION_BUCKET_ID]).length())
    }

    @Test
    fun failedReadStillAbortsWithoutChangingCursorOrQueryingHistory() {
        Datastore.events[SESSION_BUCKET_ID] = """{"error": "read failed"}"""
        assertBatchFailsWithoutQuerying(watcher())
    }

    @Test
    fun missingNewestSessionStartEstablishesRecoveryBoundary() {
        Datastore.events[SESSION_BUCKET_ID] = "[$missing, $readable]"
        val watcher = watcher()
        val before = System.currentTimeMillis()
        assertEquals(0, watcher.processEventsSinceLastUpdate())
        assertTrue(watcher.lastUpdated!!.toEpochMilli() >= before)
        assertEquals(1, UsageSource.queries)
    }

    @Test
    fun malformedNewestUnlockDoesNotReplayStoredUnlocks() {
        Datastore.events[UNLOCK_BUCKET_ID] = "[$malformed, $readable]"
        val usage = shadowOf(context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager)
        usage.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent()
            .setTimeStamp(Instant.parse("2026-11-06T09:00:00Z").toEpochMilli())
            .setEventType(UsageEvents.Event.KEYGUARD_HIDDEN).build())
        assertEquals(0, watcher().processEventsSinceLastUpdate())
        assertEquals(0, Datastore.unlockWrites)
        val preferences = context.getSharedPreferences("session-ingest-recovery", Context.MODE_PRIVATE)
        val boundary = preferences.getLong(UNLOCK_BUCKET_ID, -1)
        assertTrue(boundary >= 0)
        assertEquals(0, watcher().processEventsSinceLastUpdate())
        assertEquals(boundary, preferences.getLong(UNLOCK_BUCKET_ID, -1))
        assertEquals(0, Datastore.unlockWrites)
    }

    @Test
    fun bucketWithNoReadableStartDoesNotCountAsEmpty() {
        Datastore.events[SESSION_BUCKET_ID] = "[$malformed]"
        val watcher = watcher()
        assertEquals(0, watcher.processEventsSinceLastUpdate())
        assertTrue(watcher.lastUpdated != null)
        assertEquals(1, UsageSource.queries)
    }

    @Test
    fun fullWindowOfUnreadableSessionStartsRecoversWithoutReplay() {
        Datastore.events[SESSION_BUCKET_ID] = unreadableWindow()
        assertEquals(0, watcher().processEventsSinceLastUpdate())
        assertEquals(0, Datastore.sessionWrites)
    }

    @Test
    fun fullWindowOfUnreadableUnlockStartsRecoversWithoutReplay() {
        Datastore.events[UNLOCK_BUCKET_ID] = unreadableWindow()
        assertEquals(0, watcher().processEventsSinceLastUpdate())
        assertEquals(0, Datastore.unlockWrites)
    }

    @Test
    fun validCursorsStillQueryFromTheStoredSession() {
        Datastore.events[SESSION_BUCKET_ID] =
            """[{"timestamp": "2026-11-06T08:00:00Z", "duration": 60, "data": {}}]"""
        assertEquals(0, watcher().processEventsSinceLastUpdate())
        assertEquals(1, UsageSource.queries)
    }

    @Test
    fun contendedCallWaitsForTheRunningIngest() {
        val lock = ingestLock()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            lock.lock()
            try {
                held.countDown()
                release.await()
            } finally {
                lock.unlock()
            }
        }.apply { start() }
        assertTrue(held.await(5, TimeUnit.SECONDS))

        val contender = java.util.concurrent.atomic.AtomicReference<Thread>()
        val contended = try {
            val call = background.submit<Int> {
                contender.set(Thread.currentThread())
                watcher().processEventsSinceLastUpdate()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (contender.get()?.let { lock.hasQueuedThread(it) } != true &&
                !call.isDone && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertTrue("contender never waited on the ingest lock",
                contender.get()?.let { lock.hasQueuedThread(it) } == true)
            assertFalse("returned before the running ingest finished", call.isDone)
            assertEquals(0, UsageSource.queries)
            call
        } finally {
            // The lock is static: never leave it held for the rest of the class.
            release.countDown()
            holder.join(5_000)
        }
        assertEquals(0, contended.get(5, TimeUnit.SECONDS))
        assertEquals("contended call ran its own batch once the lock was free", 1, UsageSource.queries)
    }

    @Test
    fun contendedCallThatTimesOutFailsInsteadOfReportingNothingSent() {
        val lock = ingestLock()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            lock.lock()
            try {
                held.countDown()
                release.await()
            } finally {
                lock.unlock()
            }
        }.apply { start() }
        assertTrue(held.await(5, TimeUnit.SECONDS))
        val saved = SessionEventWatcher.lockWaitMillis
        SessionEventWatcher.lockWaitMillis = 100
        try {
            val contended = background.submit<Int> { watcher().processEventsSinceLastUpdate() }
            val error = runCatching { contended.get(5, TimeUnit.SECONDS) }.exceptionOrNull()
            assertTrue("got $error", error?.cause is SessionEventWatcher.IngestFailedException)
            assertEquals(0, UsageSource.queries)
        } finally {
            SessionEventWatcher.lockWaitMillis = saved
            release.countDown()
            holder.join(5_000)
        }
    }

    @Test
    fun interruptedLockWaitFailsAsAnIngestFailureAndPreservesInterrupt() {
        val result = background.submit<Boolean> {
            Thread.currentThread().interrupt()
            try {
                assertThrows(SessionEventWatcher.IngestFailedException::class.java) {
                    watcher().processEventsSinceLastUpdate()
                }
                Thread.currentThread().isInterrupted
            } finally {
                Thread.interrupted() // Do not leak the interrupt to the executor's next task.
            }
        }
        assertTrue(result.get(5, TimeUnit.SECONDS))
        assertEquals(0, UsageSource.queries)
    }

    @Test
    fun awaitableEntryPointSurvivesAFailedBatch() {
        Datastore.events[SESSION_BUCKET_ID] = """{"error": "read failed"}"""
        val watcher = watcher()
        // MainActivity.onResume awaits this without a catch; a failed batch must not crash it.
        background.submit { kotlinx.coroutines.runBlocking { watcher.sendSessionEventsSuspend() } }
            .get(5, TimeUnit.SECONDS)
        assertEquals(0, UsageSource.queries)
    }

    @Test
    fun workerRetriesAFailedCursorRead() {
        Datastore.events[SESSION_BUCKET_ID] = """{"error": "read failed"}"""
        assertEquals(ListenableWorker.Result.retry(), runWorker())
    }

    @Test
    fun workerRecoversAnUnreadableCursorWithoutStalling() {
        Datastore.events[SESSION_BUCKET_ID] = unreadableWindow()
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, UsageSource.queries)
    }

    @Test
    fun workerRetriesWhenTheNativeLibraryFailsToLoad() {
        Datastore.failConstruction = true
        assertEquals(ListenableWorker.Result.retry(), runWorker())
    }

    @Test
    fun workerSucceedsOnAHealthyBatch() {
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, UsageSource.queries)
    }

    /** Off the Robolectric main thread, as WorkManager runs it, so OffThreadInit waits. */
    private fun runWorker(): ListenableWorker.Result {
        val worker = TestWorkerBuilder.from(context, EventParsingWorker::class.java, background).build()
        return background.submit<ListenableWorker.Result> { worker.doWork() }.get(10, TimeUnit.SECONDS)
    }

    private fun ingestLock(): ReentrantLock =
        SessionEventWatcher::class.java.getDeclaredField("lock").apply { isAccessible = true }
            .get(null) as ReentrantLock

    @Implements(UsageStatsManager::class)
    class UsageSource : ShadowUsageStatsManager() {
        companion object {
            @Volatile var queries = 0
        }

        @Implementation
        public override fun queryEvents(beginTime: Long, endTime: Long): UsageEvents {
            queries++
            return super.queryEvents(beginTime, endTime)
        }
    }

    // Replace JNI only; exercise the real watcher batch and worker.
    @Implements(RustInterface::class, isInAndroidSdk = false)
    class Datastore {
        companion object {
            val events = mutableMapOf<String, String>()
            @Volatile var failConstruction = false
            var sessionWrites = 0
            var unlockWrites = 0

            fun reset() {
                events.clear()
                failConstruction = false
                sessionWrites = 0
                unlockWrites = 0
            }
        }

        @Implementation
        fun __constructor__(context: Context?) {
            if (failConstruction) throw UnsatisfiedLinkError("dlopen failed: libaw_server.so")
        }

        @Implementation
        fun createBucketsHelper(buckets: Map<String, String>, client: String) {}

        @Implementation
        fun getBucketsJSON(): JSONObject = parseBucketsJSON("{}")

        @Implementation
        fun getEventsJSON(bucketId: String, limit: Int): JSONArray {
            val all = parseEventsJSON(events[bucketId] ?: "[]")
            return JSONArray((0 until minOf(limit, all.length())).map { all[it] })
        }

        @Implementation
        fun heartbeatHelper(
            bucket_id: String, timestamp: Instant, duration: Double, data: JSONObject, pulsetime: Double,
        ) {
            if (bucket_id == UNLOCK_BUCKET_ID) {
                unlockWrites++
                saveNewest(bucket_id, timestamp, duration, data)
            }
        }

        @Implementation
        fun insertEvent(bucket_id: String, timestamp: Instant, duration: Double, data: JSONObject) {
            sessionWrites++
            saveNewest(bucket_id, timestamp, duration, data)
        }

        private fun saveNewest(bucketId: String, timestamp: Instant, duration: Double, data: JSONObject) {
            val old = JSONArray(events[bucketId] ?: "[]")
            val saved = JSONObject().put("timestamp", timestamp.toString())
                .put("duration", duration).put("data", data)
            // getEventsJSON returns descending starttime. A successful post-boundary
            // write becomes the newest row; it does not erase the corrupt history.
            val newest = old.optJSONObject(0)
            val extendsNewest = newest != null &&
                newest.optString("timestamp") == timestamp.toString() &&
                newest.optJSONObject("data")?.toString() == data.toString()
            val rows = JSONArray().put(saved)
            for (i in (if (extendsNewest) 1 else 0) until old.length()) rows.put(old[i])
            events[bucketId] = rows.toString()
        }
    }
}
