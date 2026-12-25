package net.activitywatch.android.watcher

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// aw-android#434: a keyboard event tolerated by #342 must not make the browser's next
// event look like a window change.
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28], application = android.app.Application::class,
    shadows = [WebWatcherOverlayTest.CountingService::class],
)
class WebWatcherOverlayTest {
    private val chrome = "com.android.chrome"
    private val keyboard = "com.google.android.inputmethod.latin"
    private val browserWindow = 10
    private val keyboardWindow = 20
    // Do not call onCreate: the native datastore and installed-package query are unrelated.
    private val service = Robolectric.buildService(WebWatcher::class.java).get()

    @Implements(AccessibilityService::class)
    class CountingService : ShadowAccessibilityService() {
        var rootReads = 0
            private set

        @Implementation
        public override fun getRootInActiveWindow(): AccessibilityNodeInfo? {
            rootReads++
            return super.getRootInActiveWindow()
        }
    }

    private fun rootReads() = (shadowOf(service) as CountingService).rootReads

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
    private fun event(pkg: String?, windowId: Int): AccessibilityEvent =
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
    fun `repeated events from the tolerated overlay skip the active root lookup`() {
        val writer = installRecordingWriter()
        startVisit()
        activeRoot(chrome)

        service.onAccessibilityEvent(event(keyboard, keyboardWindow))
        assertEquals(1, rootReads())
        repeat(3) { service.onAccessibilityEvent(event(keyboard, keyboardWindow)) }

        assertEquals("Repeated keyboard events must not add binder lookups", 1, rootReads())
        assertEquals(0, writer.submitted)
        assertEquals(chrome, tracker().currentBrowser)
    }

    @Test
    fun `browser event invalidates the tolerated overlay before its next event`() {
        val writer = installRecordingWriter()
        startVisit()
        activeRoot(chrome)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))
        assertEquals(1, rootReads())

        service.onAccessibilityEvent(event(chrome, browserWindow))
        val readsAfterBrowser = rootReads()
        assertEquals(0, writer.submitted)
        assertEquals(chrome, tracker().currentBrowser)

        // The same keyboard now takes focus; the cached decision must not survive.
        activeRoot(keyboard)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))

        assertEquals(readsAfterBrowser + 1, rootReads())
        assertEquals(1, writer.submitted)
        assertEquals(null, tracker().currentBrowser)
    }

    @Test
    fun `null package event on the browser window invalidates the tolerated overlay`() {
        val writer = installRecordingWriter()
        startVisit()
        activeRoot(chrome)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))
        assertEquals(1, rootReads())

        // Firefox can omit packageName; its window still identifies the browser event.
        service.onAccessibilityEvent(event(null, browserWindow))
        assertEquals(1, rootReads())
        assertEquals(0, writer.submitted)
        assertEquals(chrome, tracker().currentBrowser)

        activeRoot(keyboard)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))

        assertEquals(2, rootReads())
        assertEquals(1, writer.submitted)
        assertEquals(null, tracker().currentBrowser)
    }

    @Test
    fun `different overlay replaces the cached window and the old one is checked again`() {
        val writer = installRecordingWriter()
        startVisit()
        activeRoot(chrome)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))
        assertEquals(1, rootReads())

        val popup = "org.example.popup"
        service.onAccessibilityEvent(event(popup, 30))
        assertEquals("A different overlay needs its own focus check", 2, rootReads())
        service.onAccessibilityEvent(event(popup, 30))
        assertEquals("The new overlay is now cached", 2, rootReads())
        assertEquals(0, writer.submitted)
        assertEquals(chrome, tracker().currentBrowser)

        // Returning to the old window must recheck focus, not reuse its old decision.
        activeRoot(keyboard)
        service.onAccessibilityEvent(event(keyboard, keyboardWindow))

        assertEquals(3, rootReads())
        assertEquals(1, writer.submitted)
        assertEquals(null, tracker().currentBrowser)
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
        ShadowLog.setLoggable("WebWatcher", Log.INFO)
        service.onAccessibilityEvent(event(otherApp, 30))

        assertEquals(1, writer.submitted)
        assertEquals(null, tracker().currentBrowser)
        val logs = ShadowLog.getLogsForTag("WebWatcher")
        assertEquals("Window changed away from a tracked browser; ending session", logs.single().msg)
        assertFalse("App switches must not log the destination package", logs.any { it.msg.contains(otherApp) })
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
