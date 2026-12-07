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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAccessibilityNodeInfo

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
    @Config(shadows = [CountingNode::class])
    fun `titleless WebView children are never fetched and a titled sibling is found`() {
        val root = AccessibilityNodeInfo.obtain()
        val titlelessPage = AccessibilityNodeInfo.obtain().apply {
            className = "android.webkit.WebView"
        }
        val pageContent = AccessibilityNodeInfo.obtain().apply {
            className = "android.webkit.WebView"
            text = "Page content is not the title"
        }
        val titledSibling = AccessibilityNodeInfo.obtain().apply {
            className = "android.webkit.WebView"
            text = "Page B"
        }
        shadowOf(titlelessPage).addChild(pageContent)
        shadowOf(root).addChild(titlelessPage)
        shadowOf(root).addChild(titledSibling)
        CountingNode.titlelessChildFetches = 0

        val method = WebWatcher::class.java.getDeclaredMethod(
            "findWebView", AccessibilityNodeInfo::class.java,
        ).apply { isAccessible = true }
        val found = method.invoke(service, root) as AccessibilityNodeInfo?

        assertEquals("Title lookup must not fetch page content", 0, CountingNode.titlelessChildFetches)
        assertEquals("Page B", found?.text?.toString())
    }

    @Implements(AccessibilityNodeInfo::class)
    class CountingNode : ShadowAccessibilityNodeInfo() {
        @RealObject
        private lateinit var node: AccessibilityNodeInfo

        companion object {
            var titlelessChildFetches = 0
        }

        @Implementation
        public override fun getChild(index: Int): AccessibilityNodeInfo? {
            if (node.className == "android.webkit.WebView" && node.text == null) {
                titlelessChildFetches++
            }
            return super.getChild(index)
        }
    }

    @Test
    fun `another browsers active root does not consume the Firefox title lookup interval`() {
        val foreignRoot = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.android.chrome"
            className = "android.webkit.WebView"
            text = "Wrong title"
        }
        val firefoxRoot = AccessibilityNodeInfo.obtain().apply { packageName = browser }
        val page = AccessibilityNodeInfo.obtain().apply {
            className = "android.webkit.WebView"
            text = "Page A"
        }
        shadowOf(firefoxRoot).addChild(page)
        val tracker = WebWatcher::class.java.getDeclaredField("sessionTracker")
            .apply { isAccessible = true }.get(service) as BrowserSessionTracker
        tracker.handleUrl("example.org/a", browser)
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = browser
        }
        val method = WebWatcher::class.java.getDeclaredMethod(
            "processBrowserEvent", String::class.java, AccessibilityEvent::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        shadowOf(service).setRootInActiveWindow(foreignRoot)
        method.invoke(service, browser, event, false)
        // No clock advance or scheduled retry: the rejected root was not a lookup.
        shadowOf(service).setRootInActiveWindow(firefoxRoot)
        method.invoke(service, browser, event, false)

        assertEquals("Page A", tracker.handleUrl(null, null)!!.title)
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

    @Test
    @Config(shadows = [CountingRootService::class])
    fun `throttled Firefox events skip title root fetch while scheduling follow-up`() {
        val root = AccessibilityNodeInfo.obtain().apply { packageName = browser }
        val page = AccessibilityNodeInfo.obtain().apply {
            className = "android.webkit.WebView"
            text = "Initial Title"
        }
        val toolbar = AccessibilityNodeInfo.obtain().apply {
            viewIdResourceName = "ADDRESSBAR_URL_BOX"
            contentDescription = "example.org/a. Search or enter address"
        }
        shadowOf(root).addChild(page)
        shadowOf(root).addChild(toolbar)
        shadowOf(service).setRootInActiveWindow(root)

        val firstEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = browser
        }
        CountingRootService.rootQueries = 0
        service.onAccessibilityEvent(firstEvent)
        // First event: 1 root fetch for extractFirefoxUrl + 1 root fetch for immediate title lookup.
        assertEquals(2, CountingRootService.rootQueries)

        // Immediate second event within TITLE_RECHECK_MS: only URL extraction fetches root;
        // title lookup sees remainingDelay > 0 before touching rootInActiveWindow.
        page.text = "Updated Title"
        CountingRootService.rootQueries = 0
        val secondEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = browser
        }
        service.onAccessibilityEvent(secondEvent)
        assertEquals(1, CountingRootService.rootQueries)
    }

    @Test
    @Config(shadows = [CountingRootService::class, ViewIdShadowNode::class])
    fun `detected Gecko fallback view IDs reuse a single rootInActiveWindow fetch`() {
        val detectedGecko = "org.example.geckofork"
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = detectedGecko
            val bar = AccessibilityNodeInfo.obtain().apply {
                viewIdResourceName = "$detectedGecko:id/mozac_browser_toolbar_url_view"
                text = "https://example.org/gecko"
            }
            shadowOf(this).addChild(bar)
        }
        WebWatcher::class.java.getDeclaredField("probeMemory").apply { isAccessible = true }
            .set(service, BrowserProbeMemory("""{"$detectedGecko":{"v":1,"style":"gecko"}}""") {})
        WebWatcher::class.java.getDeclaredField("detectedBrowsers").apply { isAccessible = true }
            .set(service, mapOf(detectedGecko to 1L))
        shadowOf(service).setRootInActiveWindow(root)

        val extractUrl = WebWatcher::class.java.getDeclaredMethod(
            "extractUrl", String::class.java, AccessibilityEvent::class.java,
        ).apply { isAccessible = true }
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = detectedGecko
        }

        CountingRootService.rootQueries = 0
        val url = extractUrl.invoke(service, detectedGecko, event) as String?

        assertEquals("example.org/gecko", url)
        assertEquals(1, CountingRootService.rootQueries)
    }

    @Implements(AccessibilityNodeInfo::class)
    class ViewIdShadowNode : ShadowAccessibilityNodeInfo() {
        @RealObject
        private lateinit var node: AccessibilityNodeInfo

        @Implementation
        fun findAccessibilityNodeInfosByViewId(viewId: String): List<AccessibilityNodeInfo> {
            val matches = mutableListOf<AccessibilityNodeInfo>()
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                if (child.viewIdResourceName == viewId) {
                    matches.add(child)
                } else {
                    child.recycle()
                }
            }
            return matches
        }
    }

    @Implements(android.accessibilityservice.AccessibilityService::class)
    class CountingRootService : org.robolectric.shadows.ShadowAccessibilityService() {
        companion object {
            var rootQueries = 0
        }

        @Implementation
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? {
            rootQueries++
            return super.getRootInActiveWindow()
        }
    }
}
