package net.activitywatch.android.watcher

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

// aw-android#495: a Chrome-owned dialog/popup window (permission, save-password,
// notification prompt) fires windowChanged with no url_bar and must not end the visit.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class WebWatcherChromeDialogTest {
    private val chrome = "com.android.chrome"
    private val firefox = "org.mozilla.firefox"
    private val otherApp = "com.example.other"
    private val browserWindow = 10
    private val dialogWindow = 20
    // Do not call onCreate: the native datastore and installed-package query are unrelated.
    private val service = Robolectric.buildService(WebWatcher::class.java).get()

    private fun field(name: String) =
        WebWatcher::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun tracker() = field("sessionTracker").get(service) as BrowserSessionTracker

    // Page-content / dialog events have no url_bar under event.source, so extractUrl is null.
    private fun event(pkg: String, windowId: Int): AccessibilityEvent =
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = pkg
            AccessibilityRecord::class.java.getDeclaredMethod("setWindowId", Int::class.javaPrimitiveType)
                .invoke(this, windowId)
        }

    private fun startChromeVisit() {
        tracker().handleUrl("example.org", chrome)
        field("lastWindowId").set(service, browserWindow)
    }

    @Test
    fun `chrome dialog window without url bar keeps the current visit`() {
        startChromeVisit()

        service.onAccessibilityEvent(event(chrome, dialogWindow))

        assertEquals(chrome, tracker().currentBrowser)
        assertEquals("example.org", tracker().handleUrl(null, null)?.url)
    }

    @Test
    fun `switching to another browser without a url still ends the visit`() {
        startChromeVisit()

        service.onAccessibilityEvent(event(firefox, dialogWindow))

        assertNull(tracker().currentBrowser)
    }

    @Test
    fun `leaving chrome for another app still ends the visit`() {
        startChromeVisit()
        shadowOf(service).setRootInActiveWindow(
            AccessibilityNodeInfo.obtain().apply { packageName = otherApp }
        )

        service.onAccessibilityEvent(event(otherApp, dialogWindow))

        assertNull(tracker().currentBrowser)
    }
}
