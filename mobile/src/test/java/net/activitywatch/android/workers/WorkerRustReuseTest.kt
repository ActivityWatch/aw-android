package net.activitywatch.android.workers

import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.os.Process
import android.os.UserManager
import androidx.work.ListenableWorker
import androidx.work.testing.TestWorkerBuilder
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.RustInterface
import net.activitywatch.android.watcher.SCREEN_STATE_BUCKET_ID
import net.activitywatch.android.watcher.SESSION_BUCKET_ID
import net.activitywatch.android.watcher.UNLOCK_BUCKET_ID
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
import org.robolectric.annotation.RealObject
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [30],
    application = Application::class,
    shadows = [WorkerRustReuseTest.CountingRustInterface::class],
    instrumentedPackages = ["net.activitywatch.android.RustInterface"],
)
class WorkerRustReuseTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val executor = Executors.newSingleThreadExecutor()

    @Before
    fun setUp() {
        CountingRustInterface.reset()
        val appOps = app.getSystemService(AppOpsManager::class.java)
        shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            app.packageName,
            AppOpsManager.MODE_ALLOWED,
        )
        val userManager = app.getSystemService(UserManager::class.java)
        shadowOf(userManager).setUserUnlocked(true)
    }

    @Test
    fun `EventParsingWorker constructs RustInterface once and lists existing buckets once`() {
        CountingRustInterface.buckets.addAll(
            listOf(SESSION_BUCKET_ID, UNLOCK_BUCKET_ID, SCREEN_STATE_BUCKET_ID)
        )

        val worker = TestWorkerBuilder<EventParsingWorker>(app, executor).build()
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(
            "EventParsingWorker must reuse its RustInterface instead of spawning a second one",
            1,
            CountingRustInterface.constructions,
        )
        assertEquals(
            "Existing watcher buckets from checkServer must not trigger redundant getBuckets() JNI calls",
            1,
            CountingRustInterface.getBucketsCalls,
        )
    }

    @Test
    fun `NotifyWorker reuses RustInterface across checkServer and usage ingest with one bucket listing`() {
        AWPreferences(app).setNotifyOptInMigrated()
        CountingRustInterface.buckets.addAll(
            listOf(SESSION_BUCKET_ID, UNLOCK_BUCKET_ID, SCREEN_STATE_BUCKET_ID)
        )

        val worker = TestWorkerBuilder<NotifyWorker>(app, executor).build()
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(
            "NotifyWorker must reuse its RustInterface for ingestLatestUsage()",
            1,
            CountingRustInterface.constructions,
        )
        assertEquals(
            "NotifyWorker checkServer + ScreenStateWatcher + SessionEventWatcher must list buckets once",
            1,
            CountingRustInterface.getBucketsCalls,
        )
    }

    @Implements(RustInterface::class, isInAndroidSdk = false)
    class CountingRustInterface {
        @RealObject
        private lateinit var real: RustInterface

        companion object {
            var constructions = 0
            var getBucketsCalls = 0
            val buckets = linkedSetOf<String>()

            fun reset() {
                constructions = 0
                getBucketsCalls = 0
                buckets.clear()
            }
        }

        @Implementation
        fun __constructor__(context: Context?) {
            constructions++
            RustInterface::class.java.getDeclaredField("appContext")
                .apply { isAccessible = true }
                .set(real, context?.applicationContext)
        }

        @Implementation
        fun getBuckets(): String {
            getBucketsCalls++
            return JSONObject().apply {
                buckets.forEach { put(it, JSONObject()) }
            }.toString()
        }

        @Implementation
        fun createBucket(bucket: String): String {
            buckets.add(JSONObject(bucket).getString("id"))
            return "Bucket successfully created"
        }

        @Implementation
        fun getEvents(bucketId: String, limit: Int): String = "[]"

        @Implementation
        fun getSetting(key: String): String = when (key) {
            "aw-notify" -> """{"enabled":true,"alerts":[{"category":"Work","thresholds_minutes":[60]}]}"""
            "startOfDay" -> "\"04:00\""
            else -> "null"
        }

        @Implementation
        fun androidQuery(timeperiods: String): String = """[{"cat_events":[]}]"""
    }
}
