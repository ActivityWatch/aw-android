package net.activitywatch.android.watcher

import android.app.Application
import android.content.Context
import android.os.Handler
import net.activitywatch.android.RustInterface
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.threeten.bp.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = Application::class,
    shadows = [MediaWatcherLifecycleTest.FakeRustInterface::class],
    instrumentedPackages = ["net.activitywatch.android.RustInterface"],
)
class MediaWatcherLifecycleTest {
    private fun field(name: String) =
        MediaWatcher::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun method(name: String) =
        MediaWatcher::class.java.getDeclaredMethod(name).apply { isAccessible = true }

    @Before
    fun resetFake() {
        FakeRustInterface.throwLinkError = false
        FakeRustInterface.bucketsError = null
        FakeRustInterface.onConstruct = null
        FakeRustInterface.createdBuckets.clear()
        FakeRustInterface.writes.clear()
    }

    @Test
    fun `a disconnect during a running poll leaves no poll queued`() {
        // Bucket setup fails at first, so the poll's ensureInitialized() constructs a
        // RustInterface again, which gives the test a point to hold the poll mid-run.
        FakeRustInterface.bucketsError = "database is locked"
        val service = Robolectric.buildService(MediaWatcher::class.java).create().get()
        try {
            val handler = field("handler").get(service) as Handler
            val pollingRunnable = field("pollingRunnable").get(service) as Runnable
            service.onListenerConnected()
            shadowOf(handler.looper).idle()

            val running = CountDownLatch(1)
            val release = CountDownLatch(1)
            FakeRustInterface.onConstruct = {
                running.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            handler.post(pollingRunnable)
            assertTrue(running.await(5, TimeUnit.SECONDS))

            service.onListenerDisconnected()
            release.countDown()
            shadowOf(handler.looper).idle()

            assertFalse(
                "a poll running at disconnect must not stay queued",
                handler.hasCallbacks(pollingRunnable),
            )
        } finally {
            FakeRustInterface.onConstruct = null
            service.onDestroy()
        }
    }

    @Test
    fun `reconnect still initializes RustInterface if early disconnect cleared onCreate init post`() {
        val service = Robolectric.buildService(MediaWatcher::class.java).get()
        val handlerThread = field("handlerThread").get(service) as android.os.HandlerThread
        val handler = Handler(handlerThread.looper)
        field("handler").set(service, handler)
        // Simulate onCreate's init post having been wiped by an early disconnect() before running.
        method("disconnect").invoke(service)
        shadowOf(handler.looper).idle()
        assertNull(field("ri").get(service))

        service.onListenerConnected()
        shadowOf(handler.looper).idle()

        assertNotNull("reconnect must initialize RustInterface", field("ri").get(service))
        service.onDestroy()
    }

    @Test
    fun `what is playing is written before the process is ended on purpose`() {
        val service = Robolectric.buildService(MediaWatcher::class.java).create().get()
        try {
            val handler = field("handler").get(service) as Handler
            @Suppress("UNCHECKED_CAST")
            val segments = field("segments").get(service) as MediaPlaybackSegments<Any>
            handler.post {
                method("canCollect").invoke(service)
                segments.observe("player", "song", JSONObject(), true, Instant.now().minusSeconds(60))
            }
            shadowOf(handler.looper).idle()
            FakeRustInterface.writes.clear()

            MediaWatcher.saveOpenPlayback()

            assertEquals(listOf("aw-watcher-android-media"), FakeRustInterface.writes.toList())
        } finally {
            service.onDestroy()
        }
        // Without a running watcher there is nothing to wait for.
        MediaWatcher.saveOpenPlayback()
    }

    @Test
    fun `ensureInitialized catches UnsatisfiedLinkError without crashing handler thread`() {
        FakeRustInterface.throwLinkError = true
        val service = Robolectric.buildService(MediaWatcher::class.java).create().get()
        try {
            val handler = field("handler").get(service) as Handler
            shadowOf(handler.looper).idle()
            assertNull(field("ri").get(service))
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `quick reconnect keeps polling after the previous teardown runs`() {
        val service = Robolectric.buildService(MediaWatcher::class.java).create().get()
        try {
            val handler = field("handler").get(service) as Handler
            val pollingRunnable = field("pollingRunnable").get(service) as Runnable
            service.onListenerConnected()
            shadowOf(handler.looper).idle()

            // Hold the handler thread so the teardown is still queued when the listener
            // reconnects, as when the system rebinds while the thread is busy writing.
            val running = CountDownLatch(1)
            val release = CountDownLatch(1)
            handler.post {
                running.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(running.await(5, TimeUnit.SECONDS))
            service.onListenerDisconnected()
            service.onListenerConnected()
            release.countDown()
            shadowOf(handler.looper).idle()

            assertTrue(
                "the reconnected listener must still poll",
                handler.hasCallbacks(pollingRunnable),
            )
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `a bucket error at startup is retried on the next poll`() {
        // The real createBucketHelper runs: the datastore fails to list buckets, which the
        // helper logs and reports as not created rather than throwing.
        FakeRustInterface.bucketsError = "database is locked"
        val service = Robolectric.buildService(MediaWatcher::class.java).create().get()
        try {
            val handler = field("handler").get(service) as Handler
            service.onListenerConnected()
            shadowOf(handler.looper).idle()
            assertNull("ri must stay unset while the bucket is missing", field("ri").get(service))
            assertTrue(FakeRustInterface.createdBuckets.isEmpty())

            FakeRustInterface.bucketsError = null
            shadowOf(handler.looper).idleFor(java.time.Duration.ofSeconds(15))

            assertNotNull("init must be retried after a datastore error", field("ri").get(service))
            assertEquals(listOf("aw-watcher-android-media"), FakeRustInterface.createdBuckets)
        } finally {
            service.onDestroy()
        }
    }

    /**
     * Replaces only the constructor (native library loading) and the native datastore
     * calls, so the real bucket helpers run against them.
     */
    @Implements(RustInterface::class, isInAndroidSdk = false)
    class FakeRustInterface {
        @RealObject private lateinit var real: RustInterface

        companion object {
            @Volatile var throwLinkError = false
            // Non-null: getBuckets() reports this error, as the JNI does when the datastore fails.
            @Volatile var bucketsError: String? = null
            @Volatile var onConstruct: (() -> Unit)? = null
            val createdBuckets: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
            // The bucket of every event written.
            val writes = CopyOnWriteArrayList<String>()
        }

        @Implementation
        fun __constructor__(context: Context?) {
            onConstruct?.invoke()
            if (throwLinkError) throw UnsatisfiedLinkError("libaw_server.so missing")
            RustInterface::class.java.getDeclaredField("appContext").apply { isAccessible = true }
                .set(real, context?.applicationContext)
        }

        @Implementation
        fun getBuckets(): String =
            bucketsError?.let { org.json.JSONObject().put("error", it).toString() }
                ?: org.json.JSONObject().apply {
                    createdBuckets.forEach { put(it, org.json.JSONObject()) }
                }.toString()

        @Implementation
        fun createBucket(bucket: String): String {
            createdBuckets.add(org.json.JSONObject(bucket).getString("id"))
            return "Bucket successfully created"
        }

        @Implementation
        fun heartbeat(bucket_id: String, event: String, pulsetime: Double): String? {
            writes.add(bucket_id)
            return "Heartbeat successfully received"
        }
    }
}
