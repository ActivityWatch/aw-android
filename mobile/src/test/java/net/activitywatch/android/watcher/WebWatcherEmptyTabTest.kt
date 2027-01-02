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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAccessibilityNodeInfo

// Robolectric's node has no lookup by view id, which the Chromium extractor uses.
@Implements(AccessibilityNodeInfo::class)
class NodeWithIdLookup : ShadowAccessibilityNodeInfo() {
    @RealObject private lateinit var node: AccessibilityNodeInfo

    @Implementation
    fun findAccessibilityNodeInfosByViewId(viewId: String): List<AccessibilityNodeInfo> =
        (0 until node.childCount).map { node.getChild(it) }.filter { it.viewIdResourceName == viewId }
}

// An empty private tab shows the address bar's placeholder, which Android reports as its text.
// It was recorded as a website called "Search or type web address".
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class, shadows = [NodeWithIdLookup::class])
class WebWatcherEmptyTabTest {
    private val chrome = "com.android.chrome"
    // Do not call onCreate: the native datastore and installed-package query are unrelated.
    private val service = Robolectric.buildService(WebWatcher::class.java).get()

    private val tracker = WebWatcher::class.java.getDeclaredField("sessionTracker")
        .apply { isAccessible = true }.get(service) as BrowserSessionTracker

    private fun addressBar(text: String, placeholder: Boolean = false, focused: Boolean = false) {
        val root = AccessibilityNodeInfo.obtain().apply { packageName = chrome }
        val bar = AccessibilityNodeInfo.obtain().apply {
            packageName = chrome
            viewIdResourceName = "$chrome:id/url_bar"
            this.text = text
            isShowingHintText = placeholder
            isFocused = focused
        }
        shadowOf(root).addChild(bar)
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            .apply { packageName = chrome }
        shadowOf(event).setSourceNode(root)
        service.onAccessibilityEvent(event)
    }

    @Test
    fun `an empty tab ends the visit and starts none`() {
        addressBar("example.org")
        assertEquals(chrome, tracker.currentBrowser)

        addressBar("Search or type web address", placeholder = true)

        assertNull(tracker.currentBrowser)
        assertNull(tracker.handleUrl(null, null))
    }

    @Test
    fun `a page opened in the empty tab starts a visit`() {
        addressBar("Search or type web address", placeholder = true)
        addressBar("example.org")

        assertEquals("example.org", tracker.handleUrl(null, null)?.url)
    }

    @Test
    fun `the placeholder in a focused address bar keeps the visit`() {
        addressBar("example.org")

        addressBar("Search or type web address", placeholder = true, focused = true)

        assertEquals("example.org", tracker.handleUrl(null, null)?.url)
    }

    private fun firefoxAddressBar(description: String) {
        val firefox = "org.mozilla.firefox"
        val root = AccessibilityNodeInfo.obtain().apply { packageName = firefox }
        shadowOf(root).addChild(AccessibilityNodeInfo.obtain().apply {
            viewIdResourceName = "ADDRESSBAR_URL_BOX"
            contentDescription = description
        })
        shadowOf(service).setRootInActiveWindow(root)
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            .apply { packageName = firefox })
    }

    @Test
    fun `Firefox's home screen and search results end the visit`() {
        // Both as read from Firefox 162.
        for (description in listOf("Search", " pizza near me. Search or enter address")) {
            firefoxAddressBar(" example.org. Search or enter address")
            assertEquals("org.mozilla.firefox", tracker.currentBrowser)

            firefoxAddressBar(description)

            assertNull(description, tracker.currentBrowser)
        }
    }

    @Test
    fun `a Firefox custom tab is recorded under its address, not its title`() {
        firefoxAddressBar("Example Domain example.com. Search or enter address")

        assertEquals("example.com", tracker.handleUrl(null, null)?.url)
    }

    // "Open in browser" opens buildDashboardUrl(...), and Chrome shows it without http://.
    @Test
    fun `the dashboard's own address is stored without its key`() {
        val opened = net.activitywatch.android.buildDashboardUrl(
            "http://127.0.0.1:${net.activitywatch.android.ServerPort.value}/#/activity/unknown/",
            "secret-key",
        )
        addressBar(opened.removePrefix("http://"))

        assertEquals(
            "127.0.0.1:${net.activitywatch.android.ServerPort.value}/#/activity/unknown/",
            tracker.handleUrl(null, null)?.url,
        )
    }
}
