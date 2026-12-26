package net.activitywatch.android.watcher

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// A keyboard or overlay event comes from another window while the browser stays the
// active window, so it must not end the visit (aw-android#342). That has to hold for
// runtime-detected browsers too, not only the built-in list (aw-android#435).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class WebWatcherActiveWindowTest {
    private val keyboard = "com.google.android.inputmethod.latin"
    private val detected = "com.vivaldi.browser"
    // Do not call onCreate: the native datastore and installed-package query are unrelated.
    private val service = Robolectric.buildService(WebWatcher::class.java).get()

    private class RecordingWriter : ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()
    ) {
        var submitted = 0
        override fun execute(command: Runnable) { submitted++ }
    }

    private fun field(name: String) =
        WebWatcher::class.java.getDeclaredField(name).apply { isAccessible = true }

    private val writer = RecordingWriter().also { field("writer").set(service, it) }

    init {
        field("probeMemory").set(service, BrowserProbeMemory(null) {})
        field("detectedBrowsers").set(service, mapOf(detected to 1L))
    }

    private fun tracker() = field("sessionTracker").get(service) as BrowserSessionTracker

    private fun activeWindow(pkg: String) {
        shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo.obtain().apply { packageName = pkg })
    }

    // Its window id differs from the last seen one, so the watcher sees a window change.
    private fun keyboardEvent() =
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply { packageName = keyboard }

    private fun assertVisitContinues(browser: String) {
        assertEquals("A keyboard event must not split the visit", 0, writer.submitted)
        assertEquals(browser, tracker().currentBrowser)
        assertEquals("example.org", tracker().handleUrl(null, null)?.url)
    }

    @Test
    fun `keyboard event does not end a visit in a built-in browser`() {
        tracker().handleUrl("example.org", "com.android.chrome")
        activeWindow("com.android.chrome")

        service.onAccessibilityEvent(keyboardEvent())

        assertVisitContinues("com.android.chrome")
    }

    @Test
    fun `keyboard event does not end a visit in a detected browser`() {
        tracker().handleUrl("example.org", detected)
        activeWindow(detected)

        service.onAccessibilityEvent(keyboardEvent())

        assertVisitContinues(detected)
    }

    @Test
    fun `switching to a non-browser app ends a detected browser's visit`() {
        tracker().handleUrl("example.org", detected)
        activeWindow("org.example.notes")

        service.onAccessibilityEvent(
            AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply { packageName = "org.example.notes" }
        )

        assertEquals(1, writer.submitted)
        assertNull(tracker().currentBrowser)
    }

    @Test
    fun `windows changed on lockscreen still ends visit after an earlier windows changed event`() {
        tracker().handleUrl("example.org", "com.android.chrome")
        field("lastWindowId").set(service, 10)
        activeWindow("com.android.chrome")

        // Transient overlay/keyboard window change while browser remains active: windowId is -1.
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
        assertEquals(0, writer.submitted)
        assertEquals(10, field("lastWindowId").get(service))

        // Screen locks: systemui's own state event is ignored, leaving TYPE_WINDOWS_CHANGED
        // (still windowId == -1) to observe that the active window is now systemui.
        activeWindow("com.android.systemui")
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))

        assertEquals(1, writer.submitted)
        assertNull(tracker().currentBrowser)
    }

    private fun setWindowId(event: AccessibilityEvent, id: Int) {
        android.view.accessibility.AccessibilityRecord::class.java
            .getDeclaredMethod("setWindowId", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(event, id)
    }

    @Test
    @Config(shadows = [CountingAccessibilityService::class])
    fun `non-browser window changes do not query rootInActiveWindow when no browser session is active`() {
        CountingAccessibilityService.rootQueries = 0
        activeWindow("org.example.notes")

        service.onAccessibilityEvent(
            AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = "org.example.notes"
                setWindowId(this, 10)
            }
        )
        service.onAccessibilityEvent(
            AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = "org.example.chat"
                setWindowId(this, 11)
            }
        )

        assertEquals(0, CountingAccessibilityService.rootQueries)
        assertEquals(0, writer.submitted)
    }

    @org.robolectric.annotation.Implements(android.accessibilityservice.AccessibilityService::class)
    class CountingAccessibilityService : org.robolectric.shadows.ShadowAccessibilityService() {
        companion object {
            var rootQueries = 0
        }

        @org.robolectric.annotation.Implementation
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? {
            rootQueries++
            return super.getRootInActiveWindow()
        }
    }
}
