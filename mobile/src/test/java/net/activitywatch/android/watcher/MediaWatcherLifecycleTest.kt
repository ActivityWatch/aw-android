package net.activitywatch.android.watcher

import android.app.Application
import android.content.Context
import android.os.Handler
import net.activitywatch.android.RustInterface
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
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

    @Test
    fun `disconnect prevents in-flight poll from re-posting itself`() {
        FakeRustInterface.throwLinkError = false
        val service = Robolectric.buildService(MediaWatcher::class.java).create().get()
        try {
            val handler = field("handler").get(service) as Handler
            val pollingRunnable = field("pollingRunnable").get(service) as Runnable
            shadowOf(handler.looper).idle()

            // Simulate disconnect() landing on the main thread right before pollingRunnable finishes.
            field("connected").set(service, true)
            method("disconnect").invoke(service)
            shadowOf(handler.looper).idle()

            pollingRunnable.run()
            assertFalse(
                "disconnected pollingRunnable must not re-queue itself",
                handler.hasCallbacks(pollingRunnable),
            )
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `reconnect still initializes RustInterface if early disconnect cleared onCreate init post`() {
        FakeRustInterface.throwLinkError = false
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
    fun `ensureInitialized catches UnsatisfiedLinkError without crashing handler thread`() {
        FakeRustInterface.throwLinkError = true
        val service = Robolectric.buildService(MediaWatcher::class.java).create().get()
        try {
            val handler = field("handler").get(service) as Handler
            shadowOf(handler.looper).idle()
            assertNull(field("ri").get(service))
        } finally {
            FakeRustInterface.throwLinkError = false
            service.onDestroy()
        }
    }

    @Test
    fun `quick reconnect keeps polling after the previous teardown runs`() {
        FakeRustInterface.throwLinkError = false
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
        FakeRustInterface.throwLinkError = false
        FakeRustInterface.failCreateBucket = true
        val service = Robolectric.buildService(MediaWatcher::class.java).create().get()
        try {
            val handler = field("handler").get(service) as Handler
            service.onListenerConnected()
            shadowOf(handler.looper).idle()
            assertNull(field("ri").get(service))

            FakeRustInterface.failCreateBucket = false
            shadowOf(handler.looper).idleFor(java.time.Duration.ofSeconds(15))

            assertNotNull("init must be retried after a datastore error", field("ri").get(service))
        } finally {
            FakeRustInterface.failCreateBucket = false
            service.onDestroy()
        }
    }

    @Implements(RustInterface::class, isInAndroidSdk = false)
    class FakeRustInterface {
        companion object {
            @Volatile var throwLinkError = false
            @Volatile var failCreateBucket = false
        }

        @Implementation
        fun __constructor__(context: Context?) {
            if (throwLinkError) throw UnsatisfiedLinkError("libaw_server.so missing")
        }

        @Implementation
        fun createBucketHelper(bucketId: String, type: String, client: String) {
            if (failCreateBucket) throw org.json.JSONException("getBuckets failed: database is locked")
        }
    }
}
