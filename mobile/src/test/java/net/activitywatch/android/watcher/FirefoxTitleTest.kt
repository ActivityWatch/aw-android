package net.activitywatch.android.watcher

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class FirefoxTitleTest {
    private val browser = "org.mozilla.firefox"
    private val service = Robolectric.buildService(WebWatcher::class.java).get()

    @Test
    fun `page title is read from the window root even when the event has no source`() {
        val root = AccessibilityNodeInfo.obtain().apply { packageName = browser }
        val page = AccessibilityNodeInfo.obtain().apply {
            className = "android.webkit.WebView"
            text = "Page A"
        }
        val toolbar = AccessibilityNodeInfo.obtain().apply {
            viewIdResourceName = "ADDRESSBAR_URL_BOX"
            contentDescription = "example.org/a. Search or enter address"
        }
        shadowOf(root).addChild(page)
        shadowOf(root).addChild(toolbar)
        shadowOf(service).setRootInActiveWindow(root)
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = browser
            // Firefox often emits a toolbar-only source (or no source); title lives at root.
        }
        service.onAccessibilityEvent(event)
        val tracker = WebWatcher::class.java.getDeclaredField("sessionTracker")
            .apply { isAccessible = true }.get(service) as BrowserSessionTracker
        val completed = tracker.handleUrl(null, null)!!
        assertEquals("example.org/a", completed.url)
        assertEquals("Page A", completed.title)
    }

    @Test
    fun `another browsers active root cannot supply the Firefox title`() {
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.android.chrome"
            className = "android.webkit.WebView"
            text = "Wrong title"
        }
        shadowOf(service).setRootInActiveWindow(root)
        val tracker = WebWatcher::class.java.getDeclaredField("sessionTracker")
            .apply { isAccessible = true }.get(service) as BrowserSessionTracker
        tracker.handleUrl("example.org/a", browser)
        // Exercise the post-URL title lookup directly, avoiding unrelated URL extraction.
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = browser
        }
        val method = WebWatcher::class.java.getDeclaredMethod(
            "processBrowserEvent", String::class.java, AccessibilityEvent::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        method.invoke(service, browser, event, false)
        assertEquals("", tracker.handleUrl(null, null)!!.title)
    }
}
