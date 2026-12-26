package net.activitywatch.android.watcher

import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.threeten.bp.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// aw-android#429: an open visit must reach the datastore while it is still open, so a
// process killed without onDestroy loses at most one segment.
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [28], application = android.app.Application::class)
class WebWatcherCheckpointTest {
    private val browser = "org.example.browser"
    // Do not call onCreate: the native datastore and installed-package query are unrelated.
    private val service = Robolectric.buildService(WebWatcher::class.java).get()
    private var now = Instant.ofEpochSecond(1000)

    private class RecordingWriter : ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()
    ) {
        var submitted = 0
        override fun execute(command: Runnable) {
            check(!isShutdown) { "Write submitted after shutdown" }
            submitted++
        }
    }

    private fun field(name: String) =
        WebWatcher::class.java.getDeclaredField(name).apply { isAccessible = true }

    private val writer = RecordingWriter().also { field("writer").set(service, it) }

    init {
        field("sessionTracker").set(service, BrowserSessionTracker { now })
    }

    private fun handleUrl(url: String?, browser: String?) {
        WebWatcher::class.java.getDeclaredMethod("handleUrl", String::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(service, url, browser)
    }

    private fun advance(seconds: Long) {
        now = now.plusSeconds(seconds)
        shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)
    }

    @Test
    fun `a quiet open visit is written in segments`() {
        handleUrl("example.org/page", browser)

        advance(BROWSER_SEGMENT_MAX_LENGTH.seconds - 60)
        assertEquals(0, writer.submitted)
        advance(60)
        assertEquals(1, writer.submitted)
        advance(BROWSER_SEGMENT_MAX_LENGTH.seconds)
        assertEquals(2, writer.submitted)
    }

    @Test
    fun `browser events on the same page do not postpone the checkpoint`() {
        handleUrl("example.org/page", browser)
        advance(BROWSER_SEGMENT_MAX_LENGTH.seconds - 60)

        // An event every 30 s would push a rescheduled check out forever.
        repeat(2) {
            advance(30)
            handleUrl("example.org/page", browser)
        }

        assertEquals(1, writer.submitted)
    }

    @Test
    fun `no checkpoints once the visit has ended`() {
        handleUrl("example.org/page", browser)
        advance(30)
        handleUrl(null, null)
        assertEquals(1, writer.submitted)

        advance(3 * BROWSER_SEGMENT_MAX_LENGTH.seconds)

        assertEquals(1, writer.submitted)
    }

    @Test
    fun `no checkpoints after the service is destroyed`() {
        val packageReceiver = field("packageChangeReceiver").get(service) as BroadcastReceiver
        service.registerReceiver(packageReceiver, IntentFilter(Intent.ACTION_PACKAGE_ADDED))
        val screenOffReceiver = field("screenOffReceiver").get(service) as BroadcastReceiver
        service.registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        handleUrl("example.org/page", browser)
        advance(30)

        service.onDestroy()
        // RecordingWriter fails the test on a write after shutdown.
        advance(3 * BROWSER_SEGMENT_MAX_LENGTH.seconds)

        assertEquals(1, writer.submitted)
    }
}
