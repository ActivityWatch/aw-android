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
 * cursor falls back to the newest readable one and never replays history from epoch zero,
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

    /** A full scan window of unreadable rows: the resume point is genuinely unknown. */
    private fun unreadableWindow(): String =
        List(SessionEventWatcher.CURSOR_SCAN_LIMIT) { malformed }.joinToString(",", "[", "]")

    @Test
    fun missingNewestSessionStartFallsBackToTheNextReadableEvent() {
        Datastore.events[SESSION_BUCKET_ID] = "[$missing, $readable]"
        val watcher = watcher()
        assertEquals(0, watcher.processEventsSinceLastUpdate())
        assertEquals(Instant.parse("2026-11-06T08:00:00Z"), watcher.lastUpdated)
        assertEquals(1, UsageSource.queries)
    }

    @Test
    fun malformedNewestUnlockFallsBackToTheNextReadableEvent() {
        Datastore.events[UNLOCK_BUCKET_ID] = "[$malformed, $readable]"
        assertEquals(0, watcher().processEventsSinceLastUpdate())
        assertEquals(1, UsageSource.queries)
    }

    @Test
    fun bucketWithNoReadableStartCountsAsEmpty() {
        Datastore.events[SESSION_BUCKET_ID] = "[$malformed]"
        val watcher = watcher()
        assertEquals(0, watcher.processEventsSinceLastUpdate())
        assertEquals(null, watcher.lastUpdated)
        assertEquals(1, UsageSource.queries)
    }

    @Test
    fun fullWindowOfUnreadableSessionStartsFailsWithoutReplay() {
        Datastore.events[SESSION_BUCKET_ID] = unreadableWindow()
        assertBatchFailsWithoutQuerying(watcher())
    }

    @Test
    fun fullWindowOfUnreadableUnlockStartsFailsWithoutReplay() {
        Datastore.events[UNLOCK_BUCKET_ID] = unreadableWindow()
        assertBatchFailsWithoutQuerying(watcher())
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

        val contended = try {
            val call = background.submit<Int> { watcher().processEventsSinceLastUpdate() }
            Thread.sleep(300)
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
    fun awaitableEntryPointSurvivesAFailedBatch() {
        Datastore.events[SESSION_BUCKET_ID] = unreadableWindow()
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
    fun workerRetriesAnUnreadableCursor() {
        Datastore.events[SESSION_BUCKET_ID] = unreadableWindow()
        assertEquals(ListenableWorker.Result.retry(), runWorker())
        assertEquals(0, UsageSource.queries)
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

            fun reset() {
                events.clear()
                failConstruction = false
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
        ) {}

        @Implementation
        fun insertEvent(bucket_id: String, timestamp: Instant, duration: Double, data: JSONObject) {}
    }
}
