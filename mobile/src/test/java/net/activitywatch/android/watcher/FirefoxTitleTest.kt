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
    private val browser = FIREFOX_STABLE_PACKAGE
    private val service = Robolectric.buildService(WebWatcher::class.java).get()

    // Android only hands out sealed nodes, and looking up a view by its id refuses any other.
    private fun seal(node: AccessibilityNodeInfo) {
        AccessibilityNodeInfo::class.java.getDeclaredMethod("setSealed", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(node, true)
    }

    @Test
    fun `all Firefox channels read the page title from the window root even without an event source`() {
        for (browser in FIREFOX_PACKAGES) {
            assertVisitIsReadFromWindowRoot(browser)
        }
    }

    private fun assertVisitIsReadFromWindowRoot(browser: String) {
        val service = Robolectric.buildService(WebWatcher::class.java).get()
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
        val completed = checkNotNull(tracker.handleUrl(null, null)) { "No visit recorded for $browser" }
        assertEquals("example.org/a", completed.url)
        assertEquals(browser, completed.browser)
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
        seal(foreignRoot)
        seal(firefoxRoot)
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
        seal(root)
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
    fun `detected browser reads page title from active window root on sourceless retry event`() {
        val detectedGeckoFork = "org.mozilla.firefox_beta"
        WebWatcher::class.java.getDeclaredField("detectedBrowsers")
            .apply { isAccessible = true }.set(service, mapOf(detectedGeckoFork to 1L))
        WebWatcher::class.java.getDeclaredField("probeMemory")
            .apply { isAccessible = true }.set(service, BrowserProbeMemory(null) {})

        val root = AccessibilityNodeInfo.obtain().apply { packageName = detectedGeckoFork }
        val page = AccessibilityNodeInfo.obtain().apply {
            className = "android.webkit.WebView"
            text = "Recovered Title"
        }
        val toolbar = AccessibilityNodeInfo.obtain().apply {
            viewIdResourceName = "ADDRESSBAR_URL_BOX"
            contentDescription = "example.org/retry. Search or enter address"
        }
        shadowOf(root).addChild(page)
        shadowOf(root).addChild(toolbar)
        // Framework by-id queries (tried first for detected browsers) require sealed nodes.
        AccessibilityNodeInfo::class.java.getDeclaredMethod("setSealed", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(root, true)
        shadowOf(service).setRootInActiveWindow(root)

        val tracker = WebWatcher::class.java.getDeclaredField("sessionTracker")
            .apply { isAccessible = true }.get(service) as BrowserSessionTracker

        // Probe follow-ups construct a synthetic TYPE_WINDOW_CONTENT_CHANGED with source == null.
        val syntheticRetry = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = detectedGeckoFork
        }
        val method = WebWatcher::class.java.getDeclaredMethod(
            "processBrowserEvent", String::class.java, AccessibilityEvent::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        method.invoke(service, detectedGeckoFork, syntheticRetry, false)

        val completed = tracker.handleUrl(null, null)!!
        assertEquals("example.org/retry", completed.url)
        assertEquals("Recovered Title", completed.title)
    }

    @Test
    fun `detected browser reads page title from active window root when event source is toolbar`() {
        val detectedGeckoFork = "org.mozilla.iceraven"
        WebWatcher::class.java.getDeclaredField("detectedBrowsers")
            .apply { isAccessible = true }.set(service, mapOf(detectedGeckoFork to 1L))
        WebWatcher::class.java.getDeclaredField("probeMemory")
            .apply { isAccessible = true }.set(service, BrowserProbeMemory(null) {})

        val root = AccessibilityNodeInfo.obtain().apply { packageName = detectedGeckoFork }
        val page = AccessibilityNodeInfo.obtain().apply {
            className = "android.webkit.WebView"
            text = "Toolbar Sibling Title"
        }
        val toolbar = AccessibilityNodeInfo.obtain().apply {
            packageName = detectedGeckoFork
            viewIdResourceName = "ADDRESSBAR_URL_BOX"
            contentDescription = "example.org/toolbar. Search or enter address"
        }
        shadowOf(root).addChild(page)
        shadowOf(root).addChild(toolbar)
        val setSealed = AccessibilityNodeInfo::class.java.getDeclaredMethod(
            "setSealed",
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        setSealed.invoke(root, true)
        setSealed.invoke(toolbar, true)
        shadowOf(service).setRootInActiveWindow(root)

        val tracker = WebWatcher::class.java.getDeclaredField("sessionTracker")
            .apply { isAccessible = true }.get(service) as BrowserSessionTracker

        // Non-null toolbar source: page WebView is a sibling under root, not a child of toolbar,
        // so removing `browser in detectedBrowsers` from preferActiveRoot would miss the title.
        val toolbarEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = detectedGeckoFork
        }
        shadowOf(toolbarEvent).setSourceNode(toolbar)

        val method = WebWatcher::class.java.getDeclaredMethod(
            "processBrowserEvent", String::class.java, AccessibilityEvent::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        method.invoke(service, detectedGeckoFork, toolbarEvent, false)

        val completed = tracker.handleUrl(null, null)!!
        assertEquals("example.org/toolbar", completed.url)
        assertEquals("Toolbar Sibling Title", completed.title)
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

        // Once the throttle window elapses, the scheduled follow-up reads the fresh title
        // without needing another accessibility event.
        CountingRootService.rootQueries = 0
        shadowOf(android.os.Looper.getMainLooper()).idleFor(
            TITLE_RECHECK_MS,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        assertEquals(1, CountingRootService.rootQueries)
        val tracker = WebWatcher::class.java.getDeclaredField("sessionTracker")
            .apply { isAccessible = true }.get(service) as BrowserSessionTracker
        assertEquals("Updated Title", tracker.handleUrl(null, null)!!.title)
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
