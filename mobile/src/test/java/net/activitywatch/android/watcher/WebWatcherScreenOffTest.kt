package net.activitywatch.android.watcher

import android.content.BroadcastReceiver
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// aw-android#487: screen-off without an immediate keyguard window must end the
// active browser visit so screen-off time is not attributed to browsing.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class WebWatcherScreenOffTest {
    private val browser = "org.example.browser"
    private val service = Robolectric.buildService(WebWatcher::class.java).get()

    private class RecordingWriter : ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()
    ) {
        var submitted = 0
        override fun execute(command: Runnable) {
            submitted++
        }
    }

    private fun field(name: String) =
        WebWatcher::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun installRecordingWriter(): RecordingWriter =
        RecordingWriter().also { field("writer").set(service, it) }

    private fun tracker() = field("sessionTracker").get(service) as BrowserSessionTracker

    private fun screenOffReceiver() =
        field("screenOffReceiver").get(service) as BroadcastReceiver

    @Test
    fun `screen off ends an open browser visit and queues it`() {
        val writer = installRecordingWriter()
        tracker().handleUrl("https://example.org/page", browser)

        screenOffReceiver().onReceive(service, Intent(Intent.ACTION_SCREEN_OFF))

        assertEquals(1, writer.submitted)
        assertNull(tracker().currentBrowser)
    }

    @Test
    fun `screen off with no open visit writes nothing`() {
        val writer = installRecordingWriter()

        screenOffReceiver().onReceive(service, Intent(Intent.ACTION_SCREEN_OFF))

        assertEquals(0, writer.submitted)
    }

    @Test
    fun `non-screen-off action leaves the open visit running`() {
        val writer = installRecordingWriter()
        tracker().handleUrl("https://example.org/page", browser)

        screenOffReceiver().onReceive(service, Intent(Intent.ACTION_SCREEN_ON))

        assertEquals(0, writer.submitted)
        assertEquals(browser, tracker().currentBrowser)
    }
}
