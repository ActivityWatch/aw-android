package net.activitywatch.android.watcher

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// aw-android#434: a keyboard event tolerated by #342 must not make the browser's next
// event look like a window change.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class WebWatcherOverlayTest {
    private val chrome = "com.android.chrome"
    private val keyboard = "com.google.android.inputmethod.latin"
    private val browserWindow = 10
    private val keyboardWindow = 20
    // Do not call onCreate: the native datastore and installed-package query are unrelated.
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

    private fun activeRoot(pkg: String) {
        shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo.obtain().apply { packageName = pkg })
    }

    // A page-content event (e.g. the edited input). It has no source, so URL extraction
    // returns null, as it does for a Chromium page node without the url_bar beneath it.
    private fun event(pkg: String, windowId: Int): AccessibilityEvent =
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = pkg
            AccessibilityRecord::class.java.getDeclaredMethod("setWindowId", Int::class.javaPrimitiveType)
                .invoke(this, windowId)
        }

    private fun startVisit() {
        tracker().handleUrl("example.org", chrome)
        field("lastWindowId").set(service, browserWindow)
    }

    @Test
    fun `chrome page event after a keyboard event does not end the visit`() {
        val writer = installRecordingWriter()
        startVisit()

        // On the same window, a null-URL page event keeps the visit.
        service.onAccessibilityEvent(event(chrome, browserWindow))
        assertEquals(chrome, tracker().currentBrowser)

        // Keyboard window event while Chrome stays the active window: tolerated by #342.
        activeRoot(chrome)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))
        assertEquals(chrome, tracker().currentBrowser)

        // The same kind of page event, now arriving after the keyboard's.
        service.onAccessibilityEvent(event(chrome, browserWindow))

        assertEquals("Typing into a page must not split the visit", 0, writer.submitted)
        assertEquals(chrome, tracker().currentBrowser)
        assertEquals("example.org", tracker().handleUrl(null, null)?.url)
    }

    @Test
    fun `leaving the browser after a keyboard event still ends the visit`() {
        val writer = installRecordingWriter()
        startVisit()

        activeRoot(chrome)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))
        assertEquals(chrome, tracker().currentBrowser)

        // The user switches to another app; its window takes focus.
        val otherApp = "org.example.notes"
        activeRoot(otherApp)
        service.onAccessibilityEvent(event(otherApp, 30))

        assertEquals(1, writer.submitted)
        assertEquals(null, tracker().currentBrowser)
    }

    @Test
    fun `keyboard event in an autodetected browser does not end the visit`() {
        val detected = "org.example.browser"
        field("detectedBrowsers").set(service, mapOf(detected to 1L))
        field("probeMemory").set(service, BrowserProbeMemory(null) {})
        val writer = installRecordingWriter()
        tracker().handleUrl("example.org", detected)
        field("lastWindowId").set(service, browserWindow)

        activeRoot(detected)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))

        assertEquals(0, writer.submitted)
        assertEquals(detected, tracker().currentBrowser)
    }

    @Test
    fun `keyboard event that takes focus from the browser ends the visit`() {
        val writer = installRecordingWriter()
        startVisit()

        activeRoot(keyboard)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))

        assertEquals(1, writer.submitted)
        assertEquals(null, tracker().currentBrowser)
    }
}
