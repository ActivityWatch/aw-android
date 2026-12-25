package net.activitywatch.android.watcher

import android.content.BroadcastReceiver
import android.content.Intent
import android.net.Uri
import android.util.Log
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class WebWatcherLoggingTest {
    // Avoid onCreate's native datastore initialization. Record queued work without running it.
    private val service = Robolectric.buildService(WebWatcher::class.java).get()
    private class RecordingExecutor : ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()
    ) {
        var submitted = 0
        override fun execute(command: Runnable) { submitted++ }
    }

    private fun field(name: String) =
        WebWatcher::class.java.getDeclaredField(name).apply { isAccessible = true }

    private val writer = RecordingExecutor().also { field("writer").set(service, it) }
    private val detection = RecordingExecutor().also { field("detectionExecutor").set(service, it) }

    @After
    fun cleanup() {
        writer.shutdownNow()
        detection.shutdownNow()
    }

    private fun packageChange() {
        val receiver = field("packageChangeReceiver").get(service) as BroadcastReceiver
        receiver.onReceive(service, Intent(Intent.ACTION_PACKAGE_REMOVED, Uri.parse("package:org.example.privateapp")))
        assertEquals("Browser detection must run regardless of logging", 1, detection.submitted)
    }

    @Test
    fun `package changes do not log app identifiers by default`() {
        ShadowLog.setLoggable("WebWatcher", Log.INFO)
        packageChange()
        assertTrue(ShadowLog.getLogsForTag("WebWatcher").isEmpty())
    }

    @Test
    fun `package change diagnostics require explicit debug opt in`() {
        ShadowLog.setLoggable("WebWatcher", Log.DEBUG)
        packageChange()
        val logs = ShadowLog.getLogsForTag("WebWatcher")
        assertEquals(1, logs.size)
        assertEquals(Log.DEBUG, logs.single().type)
        assertTrue(logs.single().msg.contains("package:org.example.privateapp"))
    }

    private fun browse() {
        val handleUrl = WebWatcher::class.java.getDeclaredMethod("handleUrl", String::class.java, String::class.java)
            .apply { isAccessible = true }
        val handleTitle = WebWatcher::class.java.getDeclaredMethod("handleWindowTitle", String::class.java)
            .apply { isAccessible = true }
        handleUrl.invoke(service, "example.org/private", "com.android.chrome")
        handleTitle.invoke(service, "Private page title")
        val tracker = field("sessionTracker").get(service) as BrowserSessionTracker
        assertTrue("Title tracking must not depend on logging", tracker.hasTitle)
        handleUrl.invoke(service, null, null)
        assertEquals("The completed visit must still be queued", 1, writer.submitted)
    }

    @Test
    fun `browsing history stays out of logcat without debug opt in`() {
        ShadowLog.setLoggable("WebWatcher", Log.INFO)
        browse()
        assertTrue(ShadowLog.getLogsForTag("WebWatcher").isEmpty())
    }

    @Test
    fun `debug opt in enables URL title and event diagnostics`() {
        ShadowLog.setLoggable("WebWatcher", Log.DEBUG)
        browse()
        val logs = ShadowLog.getLogsForTag("WebWatcher")
        assertFalse(logs.isEmpty())
        assertTrue(logs.all { it.type == Log.DEBUG })
        assertTrue(logs.any { it.msg.startsWith("Url: example.org/private") })
        assertTrue(logs.any { it.msg == "Title: Private page title" })
        assertTrue(logs.any { it.msg.startsWith("Registered event:") && it.msg.contains("Private page title") })
    }
}
