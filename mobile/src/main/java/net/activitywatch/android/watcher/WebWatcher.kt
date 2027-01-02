package net.activitywatch.android.watcher

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import net.activitywatch.android.RustInterface
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.ServerPort
import org.json.JSONObject

private fun extractTextByViewId(
    source: AccessibilityNodeInfo?,
    viewId: String,
    ignoreFocused: Boolean = false,
): String? {
    source ?: return null
    val nodes = source.findAccessibilityNodeInfosByViewId(viewId)
    try {
        val node = nodes.firstOrNull()
        return takeUrlBarText(
            node?.text?.toString(),
            isFocused = node?.isFocused == true,
            ignoreFocused = ignoreFocused,
            isPlaceholder = node?.isShowingHintText == true,
        )
    } finally {
        nodes.forEach { it.recycle() }
        source.recycle()
    }
}

private fun extractTextByViewId(
    event: AccessibilityEvent,
    viewId: String,
    ignoreFocused: Boolean = false,
): String? =
    extractTextByViewId(event.source, viewId, ignoreFocused)

class WebWatcher : AccessibilityService() {

    // The toolbar is a sibling of the content area, so we search from the window root.
    // findAccessibilityNodeInfosByViewId requires "package:id/name" format and silently
    // rejects bare testTag names, so we traverse manually.
    private fun extractFirefoxUrl(event: AccessibilityEvent): String? {
        val root = rootInActiveWindow ?: return null
        // In split screen the active window can be another browser; its URL bar would be
        // logged under this event's package (and teach BrowserProbeMemory a wrong style).
        if (root.packageName != event.packageName) {
            root.recycle()
            return null
        }
        try {
            // Firefox puts the page ahead of the toolbar in this tree. Walking into it spent
            // the whole node budget in binder calls on every event, causing ANRs
            // (aw-android#421). The URL bar is never inside web content.
            val found = findNode(root, descendInto = { it.className != "android.webkit.WebView" }) {
                it.viewIdResourceName == "ADDRESSBAR_URL_BOX"
            }
            val result = parseFirefoxAddressBarContentDescription(found?.contentDescription?.toString())
            if (found !== root) found?.recycle()
            return result
        } finally {
            root.recycle()
        }
    }

    private val TAG = "WebWatcher"
    private val bucket_id = "aw-watcher-android-web"
    private val lastDiagnosticDump = mutableMapOf<String, Long>()

    @Volatile private var ri : RustInterface? = null
    private var lastWindowId: Int? = null
    // Overlay window (keyboard, popup) already found not to take focus from the browser.
    private var toleratedOverlayWindowId: Int? = null
    // Window the open visit's URL was read from, and its last known bounds.
    private var pageWindowId: Int? = null
    private var pageBrowser: String? = null
    private val pageBounds = Rect()
    private val sessionTracker = BrowserSessionTracker()
    private val collectionPrefs by lazy { AWPreferences(this) }
    private val pauseListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AWPreferences.LIVE_COLLECTION_PAUSED) resetLiveCollection()
    }

    // Discard the unfinished visit rather than risk extending it across a private interval.
    private fun resetLiveCollection() {
        titleFollowUp?.let { mainHandler.removeCallbacks(it.runnable) }
        probeFollowUp?.let { mainHandler.removeCallbacks(it.runnable) }
        titleFollowUp = null
        probeFollowUp = null
        sessionTracker.handleUrl(null, null)
        lastWindowId = null
    }
    private val titleGate = TitleLookupGate()
    private val mainHandler = Handler(Looper.getMainLooper())
    // The scheduled follow-up lookup, the browser it is for and when it runs (uptime ms).
    private class TitleFollowUp(val browser: String, val dueAt: Long, val runnable: Runnable)
    private var titleFollowUp: TitleFollowUp? = null
    private var probeFollowUp: TitleFollowUp? = null
    // Writes long visits in segments while they are open (aw-android#429).
    private var checkpointPending = false
    private val checkpointRunnable = Runnable {
        checkpointPending = false
        sessionTracker.checkpoint()?.let { logBrowserEvent(it) }
        scheduleCheckpoint()
    }

    // heartbeat() blocks on the datastore worker for as long as it is busy. Calling it from
    // onAccessibilityEvent ran it on the service's main thread, the same pattern that caused
    // the createBucketHelper ANRs (aw-android#261). One thread keeps events in order.
    // The queue is bounded so a long datastore stall can't grow it without limit; past
    // MAX_PENDING_WRITES new events are dropped (and logged) rather than blocking this thread.
    private val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(MAX_PENDING_WRITES),
        { r -> Thread(r, "WebWatcher-writer") },
        { _, executor ->
            if (!executor.isShutdown) Log.w(TAG, "Datastore stalled; dropping a browser event")
        },
    )

    // ignoreFocused: Chrome's NTP omnibox / focused url_bar holds typed text and
    // the "Search or type URL" placeholder. Recording those as visits leaked
    // keystrokes (aw-android#409). Same skip Brave already uses.
    private fun extractChromiumUrl(packageName: String, event: AccessibilityEvent): String? =
        extractTextByViewId(event, "$packageName:id/url_bar", ignoreFocused = true)

    private fun extractGeckoUrl(packageName: String, event: AccessibilityEvent): String? =
        // Compose toolbar (current)
        extractFirefoxUrl(event)
            // View-based toolbar (older Firefox versions)
            ?: extractLegacyGeckoUrl(packageName) { event.source }
            // A page event's subtree can miss the older toolbar, which sits beside the page.
            ?: extractLegacyGeckoUrl(packageName) { rootInActiveWindow }

    private fun extractLegacyGeckoUrl(packageName: String, source: () -> AccessibilityNodeInfo?): String? =
        extractTextByViewId(source(), "$packageName:id/url_bar_title")
            ?: extractTextByViewId(source(), "$packageName:id/mozac_browser_toolbar_url_view")

    // Installed apps that can open https links, other than the built-in browsers. Looked
    // up via PackageManager instead of scanning each app's accessibility tree, so events
    // from non-browser apps stay a set lookup.
    // Package -> versionCode, so a browser update re-learns its URL bar style.
    @Volatile private var detectedBrowsers: Map<String, Long> = emptyMap()
    private lateinit var probeMemory: BrowserProbeMemory
    // PackageManager queries can be slow; the service thread must keep handling events.
    // One thread keeps refreshes in order, so the newest result is published last.
    private val detectionExecutor = Executors.newSingleThreadExecutor()

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                Log.d(TAG, "Package change (${intent.action} ${intent.data}), re-detecting browsers")
            }
            detectionExecutor.execute { refreshDetectedBrowsers() }
        }
    }

    // End any open visit when the screen turns off, even if no keyguard window
    // appears (delayed lock / Smart Lock, aw-android#487).
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SCREEN_OFF) return
            Log.i(TAG, "Screen turned off; ending active browser session")
            titleFollowUp?.let {
                mainHandler.removeCallbacks(it.runnable)
                titleFollowUp = null
            }
            probeFollowUp?.let {
                mainHandler.removeCallbacks(it.runnable)
                probeFollowUp = null
            }
            handleUrl(null, newBrowser = null)
        }
    }

    // Returns null when no address could be read, NO_PAGE when the address bar says no page is open.
    // Applies stripProtocol uniformly to whatever extractor matched, so the logged url is
    // formatted identically no matter which browser/view-variant produced it. Addresses of the
    // app's own dashboard are stored without their query token.
    private fun extractUrl(packageName: String, event: AccessibilityEvent): String? = when (packageName) {
        "com.android.chrome",
        "app.vanadium.browser" -> extractChromiumUrl(packageName, event)
        // Page events omit Brave's toolbar; the focused address bar may show a search hint.
        "com.brave.browser" -> extractTextByViewId(rootInActiveWindow, "com.brave.browser:id/url_bar", ignoreFocused = true)
        in GECKO_BROWSER_PACKAGES -> extractGeckoUrl(packageName, event)
        "com.sec.android.app.sbrowser" ->
            extractTextByViewId(event, "com.sec.android.app.sbrowser:id/location_bar_edit_text")
                ?: extractTextByViewId(event, "com.sec.android.app.sbrowser:id/custom_tab_toolbar_url_bar_text")
        "com.opera.browser" ->
            extractTextByViewId(event, "com.opera.browser:id/url_field")
                ?: extractTextByViewId(event, "com.opera.browser:id/address_field")
        "com.microsoft.emmx" -> extractTextByViewId(event, "com.microsoft.emmx:id/url_bar")
        // Page events omit the toolbar in Chromium forks (same as Brave), so search
        // from rootInActiveWindow with ignoreFocused to avoid recording typed text.
        in detectedBrowsers -> probeMemory.extract(packageName, detectedBrowsers.getValue(packageName), System.currentTimeMillis()) {
            when (it) {
                UrlBarStyle.CHROMIUM -> extractTextByViewId(rootInActiveWindow, "$packageName:id/url_bar", ignoreFocused = true)
                UrlBarStyle.GECKO -> extractFirefoxUrl(event)
                    ?: extractLegacyGeckoUrl(packageName) { rootInActiveWindow }
            }
        }
        else -> null
    }?.let { withoutOwnDashboardToken(stripProtocol(it), ServerPort.value) }

    private fun refreshDetectedBrowsers() {
        // A hostless https URI matches only generic handlers, not apps claiming their own
        // domains (App Links). QUERY_ALL_PACKAGES makes every such app visible.
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://")).addCategory(Intent.CATEGORY_BROWSABLE)
        val resolved = try {
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL).map { it.activityInfo.packageName }
        } catch (ex: RuntimeException) {
            Log.e(TAG, "Failed to query browsers: ${ex.message}")
            return
        }
        detectedBrowsers = selectDetectedBrowsers(resolved, KNOWN_BROWSER_PACKAGES, packageName)
            .associateWith { versionCodeOf(it) }
        probeMemory.retain(detectedBrowsers.keys)
        Log.i(TAG, "Detected browsers without a dedicated extractor: ${detectedBrowsers.keys}")
    }

    private fun versionCodeOf(pkg: String): Long = try {
        PackageInfoCompat.getLongVersionCode(packageManager.getPackageInfo(pkg, 0))
    } catch (ex: PackageManager.NameNotFoundException) {
        -1L
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Creating WebWatcher")
        collectionPrefs.registerListener(pauseListener)
        val prefs = AWPreferences(this)
        probeMemory = BrowserProbeMemory(prefs.getBrowserProbeState(), prefs::setBrowserProbeState)
        detectionExecutor.execute { refreshDetectedBrowsers() }
        ContextCompat.registerReceiver(
            this,
            packageChangeReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // createBucketHelper() blocks on the datastore worker. Doing that on the
        // accessibility service's main thread produced "Executing service
        // WebWatcher" ANRs whenever the worker was busy (aw-android#261), so
        // initialize off the main thread; events arriving earlier are dropped by
        // the null-safe ri?. calls, same as MediaWatcher.
        thread(name = "WebWatcher-init") {
            try {
                ri = RustInterface(applicationContext).also { it.createBucketHelper(bucket_id, "web.tab.current") }
            } catch (ex: Throwable) {
                // Catch Throwable (not just Exception) because System.loadLibrary() throws
                // UnsatisfiedLinkError (an Error subclass) when the native library is missing.
                Log.e(TAG, "Failed to initialize RustInterface: ${ex.message}")
            }
        }
    }

    // TODO: This method is called very often, which might affect performance. Future optimizations needed.
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (collectionPrefs.isLiveCollectionPaused()) return
        if (shouldIgnoreEvent(event)) {
            return
        }

        val packageName = event.packageName?.toString()
        probeFollowUp?.let { pending ->
            if (pending.browser != packageName) {
                mainHandler.removeCallbacks(pending.runnable)
                probeFollowUp = null
            }
        }
        // A backed-off package is handled like any non-browser app, which also skips the
        // WebView walk below.
        val isKnownBrowser = isTrackedBrowser(packageName)

        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // TYPE_WINDOWS_CHANGED always carries UNDEFINED_WINDOW_ID (-1), not a window id.
            // Recording -1 in lastWindowId would make a subsequent lockscreen windows-changed
            // event appear unchanged (com.android.systemui's own events are ignored).
            if (sessionTracker.currentBrowser != null) {
                if (!browserIsActiveWindow()) {
                    Log.i(TAG, "Active window left tracked browser on windows change; ending session")
                    lastWindowId = null
                    handleUrl(null, newBrowser = null)
                } else if (pageWindowCovered()) {
                    // The covering window's own event can arrive before the window list is updated.
                    Log.i(TAG, "Another browser screen covers the page on windows change; ending session")
                    handleUrl(null, newBrowser = null)
                }
            }
            return
        }

        val windowChanged = windowChanged(event.windowId)

        if (!isKnownBrowser) {
            packageName?.let { scheduleProbeLookup(it) }
            // For some browsers like Firefox event.packageName can be null. An event
            // on the browser's window still invalidates the previous overlay decision.
            if (!windowChanged) {
                toleratedOverlayWindowId = null
            } else if (event.windowId != toleratedOverlayWindowId) {
                if (browserIsActiveWindow()) {
                    // A keyboard or overlay event while the browser keeps focus. Keep
                    // lastWindowId on the browser's window: otherwise the browser's next
                    // event counts as a window change, and a Chromium page event (no URL
                    // bar under its source) ends the visit (aw-android#434). Remember the
                    // overlay so its further events skip the active-window lookup.
                    toleratedOverlayWindowId = event.windowId
                } else {
                    // No package name at INFO: it records which app the user opened after browsing.
                    Log.i(TAG, "Window changed away from a tracked browser; ending session")
                    lastWindowId = event.windowId
                    toleratedOverlayWindowId = null
                    handleUrl(null, newBrowser = null)
                }
            }

            return
        }

        lastWindowId = event.windowId
        toleratedOverlayWindowId = null
        processBrowserEvent(packageName!!, event, windowChanged)
    }

    private fun processBrowserEvent(browser: String, event: AccessibilityEvent, windowChanged: Boolean) {
        if (collectionPrefs.isLiveCollectionPaused()) return
        try {
            val newUrl = extractUrl(browser, event)
            if (newUrl == null) {
                maybeDumpTree(browser)
                if (windowChanged) {
                    if (sessionTracker.currentBrowser == browser && !pageWindowCovered()) {
                        // Chrome-owned dialogs/popups (permission, save-password,
                        // notification prompt) fire a window change with no url_bar.
                        // Ending the visit here cuts an active page after ~0.4s
                        // (aw-android#495). Keep it; leaving the browser still ends
                        // the visit in onAccessibilityEvent, and a full screen such as
                        // Settings or Downloads ends it here (aw-android#498).
                        Log.i(TAG, "Browser-owned window change with no URL bar; keeping current visit")
                    } else {
                        handleUrl(null, newBrowser = null)
                    }
                }
            } else if (newUrl == NO_PAGE) {
                handleUrl(null, newBrowser = null)
            } else {
                handleUrl(newUrl, newBrowser = browser)
                rememberPageWindow(event.windowId, browser)
            }

            // Gecko's page WebView and toolbar are siblings; a toolbar event cannot
            // find the title beneath event.source. Runtime-detected browsers (including
            // Gecko forks) and sourceless probe-retry events also need the active root.
            val preferActiveRoot = browser in GECKO_BROWSER_PACKAGES || browser in detectedBrowsers
            val eventSource = if (preferActiveRoot) null else event.source
            val usingActiveRoot = eventSource == null
            val titleRoot = eventSource ?: rootInActiveWindow
            titleRoot?.let { source ->
                try {
                    if (usingActiveRoot && source.packageName?.toString() != browser) return@let
                    when (val delay = titleGate.delayBeforeLookup(browser, sessionTracker.hasTitle)) {
                        null -> {}
                        0L -> lookUpTitle(source)
                        else -> scheduleTitleLookup(browser, delay)
                    }
                } finally {
                    source.recycle()
                }
            }
        } catch(ex : Exception) {
            Log.e(TAG, ex.message ?: ex.toString())
        } finally {
            scheduleProbeLookup(browser)
        }
    }

    // A failed first probe must not depend on the page emitting another event. Keep one
    // deadline, and read a fresh tree only if this package still owns the active window.
    private fun scheduleProbeLookup(browser: String) {
        val version = detectedBrowsers[browser] ?: return
        val delay = probeMemory.retryDelayMs(browser, version, System.currentTimeMillis()) ?: return
        // Only failed probes create a deadline; extraction errors must not busy-loop.
        if (delay <= 0 || probeFollowUp?.browser == browser) return
        val dueAt = SystemClock.uptimeMillis() + delay
        val followUp = Runnable {
            probeFollowUp = null
            if (detectedBrowsers[browser] != version) return@Runnable
            val root = rootInActiveWindow ?: return@Runnable
            try {
                if (root.packageName?.toString() != browser) return@Runnable
            } finally {
                root.recycle()
            }
            // No retained AccessibilityEvent/source: the originating nodes are stale now.
            val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            try {
                event.packageName = browser
                processBrowserEvent(browser, event, windowChanged = false)
            } finally {
                event.recycle()
            }
        }
        probeFollowUp = TitleFollowUp(browser, dueAt, followUp)
        mainHandler.postAtTime(followUp, dueAt)
    }

    private fun isTrackedBrowser(pkg: String?): Boolean = pkg != null && (pkg in KNOWN_BROWSER_PACKAGES ||
        detectedBrowsers[pkg]?.let { probeMemory.isActive(pkg, it, System.currentTimeMillis()) } == true)

    private fun windowChanged(windowId: Int): Boolean = windowId != lastWindowId

    // Events from the keyboard, a popup or another overlay come from a different window
    // while the user is still in the browser. Those windows never take focus, so the
    // browser is still the active window and the session should continue. Switching to
    // another browser is handled by that browser's own events.
    private fun browserIsActiveWindow(): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            return isTrackedBrowser(root.packageName?.toString())
        } finally {
            root.recycle()
        }
    }

    private fun rememberPageWindow(windowId: Int, browser: String) {
        // Split-screen browsers can both remain listed. A popup from the new browser
        // must not preserve the previous browser's page window or its bounds.
        if (pageBrowser != browser) {
            pageWindowId = null
            pageBounds.setEmpty()
            pageBrowser = browser
        }
        if (windowId == pageWindowId) return
        // Extractors that read the URL from the active root can run on an event from a popup or
        // panel of the same package while the page stays active, or before the window list has
        // caught up. Only a listed, active window is known to be the page. The probe retry's
        // synthetic event has no window (-1) at all.
        val window = windows.find { it.id == windowId }
        if (windowId == -1 || window == null || !window.isActive) {
            // Keep the remembered page only for a window that is listed but not the page (a
            // popup) while the remembered page is still listed and active. Otherwise it belongs to an
            // earlier visit, and comparing the new visit against it would end that visit.
            // Losing detection until the next URL event is the cheaper mistake.
            if (windowId == -1 || window == null || windows.none { it.id == pageWindowId && it.isActive }) {
                pageWindowId = null
                pageBounds.setEmpty()
            }
            return
        }
        pageWindowId = windowId
        pageBounds.setEmpty()
        window.getBoundsInScreen(pageBounds)
    }

    // Whether another app window has taken the page's place on screen, such as the
    // browser's own Settings or Downloads. A menu or dialog covers only part of the page.
    // The page's absence from `windows` says nothing: Android also leaves it out while a
    // modal menu or dialog is open.
    private fun pageWindowCovered(): Boolean {
        val page = pageWindowId ?: return false
        val current = windows
        current.find { it.id == page }?.getBoundsInScreen(pageBounds)
        val active = current.find { it.isActive } ?: return false
        if (active.id == page || active.type != AccessibilityWindowInfo.TYPE_APPLICATION) return false
        val bounds = Rect().also { active.getBoundsInScreen(it) }
        return fillsDisplay(bounds) || (!pageBounds.isEmpty && bounds.contains(pageBounds))
    }

    // pageBounds cannot be trusted after a rotation: Chrome's page info stays open and keeps the
    // page out of `windows`, and bounds read while the display turns can be half-way values. A
    // window that fills the display covers the page wherever it was. A window leaves out the
    // camera cutout in landscape, so it fills 95% on a Pixel 6; the menu and page info fill
    // about half. In split screen only pageBounds can tell.
    @Suppress("DEPRECATION") // The replacement needs API 30 and a window context.
    private fun fillsDisplay(bounds: Rect): Boolean {
        val display = getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
        val size = Point().also { display.getRealSize(it) }
        val visible = Rect(0, 0, size.x, size.y)
        return visible.intersect(bounds) &&
            visible.width().toLong() * visible.height() * 10 >= size.x.toLong() * size.y * 9
    }

    private fun shouldIgnoreEvent(event: AccessibilityEvent) =
        event.packageName == "com.android.systemui"

    // Runs a lookup that was skipped by the gate once it is allowed, so a title that
    // arrives on a skipped event (with the page quiet afterwards) is still captured.
    // One follow-up at a time: a pending one for the same browser that runs no later
    // already covers this event. One that runs later (a 5s recheck while a new page needs
    // its 500ms retry) or is for a browser the user has left is replaced.
    private fun scheduleTitleLookup(browser: String, delayMs: Long) {
        val dueAt = SystemClock.uptimeMillis() + delayMs
        titleFollowUp?.let { pending ->
            if (keepPendingTitleFollowUp(pending.browser, pending.dueAt, browser, dueAt)) return
            mainHandler.removeCallbacks(pending.runnable)
        }
        val followUp = Runnable {
            titleFollowUp = null
            if (collectionPrefs.isLiveCollectionPaused()) return@Runnable
            if (sessionTracker.currentBrowser != browser) return@Runnable
            if (titleGate.delayBeforeLookup(browser, sessionTracker.hasTitle) != 0L) return@Runnable
            val root = rootInActiveWindow ?: return@Runnable
            try {
                // A fresh tree: the skipped event's nodes have been recycled by now.
                if (root.packageName?.toString() == browser) lookUpTitle(root)
            } finally {
                root.recycle()
            }
        }
        titleFollowUp = TitleFollowUp(browser, dueAt, followUp)
        mainHandler.postAtTime(followUp, dueAt)
    }

    private fun lookUpTitle(from: AccessibilityNodeInfo) {
        findWebView(from)?.let { webView ->
            handleWindowTitle(webView.text.toString())
            if (webView !== from) webView.recycle()
        }
    }

    // Firefox 160 exposes the page title on a WebView under the window root.
    // Older versions may expose none. Never search inside page content when its
    // WebView has no title: page size must not turn a title retry into an ANR.
    private fun findWebView(info: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        findNode(info, descendInto = { it.className != "android.webkit.WebView" }) {
            it.className == "android.webkit.WebView" && it.text != null
        }

    // Dumps the accessibility tree to logcat at debug level, rate-limited to once per minute
    // per browser. Helps diagnose URL extraction failures when adding support for new browsers
    // or browser versions that have changed their view hierarchy. Enable with:
    //   adb shell setprop log.tag.WebWatcher DEBUG
    private fun maybeDumpTree(packageName: String) {
        if (!Log.isLoggable(TAG, Log.DEBUG)) return
        val now = System.currentTimeMillis()
        if (now - (lastDiagnosticDump[packageName] ?: 0L) < 60_000L) return
        lastDiagnosticDump[packageName] = now
        val root = rootInActiveWindow ?: return
        Log.d(TAG, "URL extraction failed for $packageName — accessibility tree:")
        try {
            forEachNode(root) { node, depth ->
                val id = node.viewIdResourceName ?: ""
                val cd = node.contentDescription?.toString()?.take(120) ?: ""
                val text = node.text?.toString()?.take(120) ?: ""
                if (id.isNotEmpty() || cd.isNotEmpty() || text.isNotEmpty()) {
                    Log.d(TAG, "${"  ".repeat(depth)}class=${node.className} id=$id cd=\"$cd\" text=\"$text\"")
                }
            }
        } finally {
            root.recycle()
        }
    }

    private fun handleUrl(newUrl : String?, newBrowser: String?) {
        // Browsing history is private: log it only when enabled, as for maybeDumpTree.
        if (newUrl != null && Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "Url: $newUrl, browser: $newBrowser")
        }
        sessionTracker.handleUrl(newUrl, newBrowser)?.let { logBrowserEvent(it) }
        scheduleCheckpoint()
    }

    // One pending check at a time: rescheduling on every event would postpone it forever
    // while the page keeps emitting events. It stops once no visit is open.
    private fun scheduleCheckpoint() {
        if (checkpointPending || sessionTracker.currentBrowser == null) return
        checkpointPending = true
        mainHandler.postDelayed(checkpointRunnable, CHECKPOINT_INTERVAL_MS)
    }

    private fun handleWindowTitle(newWindowTitle: String) {
        if (sessionTracker.handleWindowTitle(newWindowTitle) && Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "Title: $newWindowTitle")
        }
    }

    private fun logBrowserEvent(session: CompletedBrowserSession) {
        val data = JSONObject()
            .put("url", session.url)
            .put("browser", session.browser)
            .put("title", session.title)
            .put("audible", false) // TODO
            .put("incognito", false) // TODO

        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "Registered event: $data")
        }
        writer.execute {
            ri?.heartbeatHelper(bucket_id, session.start, session.durationSeconds, data, 1.0)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        collectionPrefs.unregisterListener(pauseListener)
        mainHandler.removeCallbacksAndMessages(null)
        // A visit is only written when the url, browser or window changes, so the page
        // open right now would be lost with the service (aw-android#409). Queue it
        // before shutdown, which lets already-queued events finish writing.
        handleUrl(null, newBrowser = null)
        writer.shutdown()
        unregisterReceiver(packageChangeReceiver)
        unregisterReceiver(screenOffReceiver)
        detectionExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        // Each queued write is one completed page visit, so this covers a long stall.
        private const val MAX_PENDING_WRITES = 256
        // How often an open visit is checked against BROWSER_SEGMENT_MAX_LENGTH.
        private const val CHECKPOINT_INTERVAL_MS = 60_000L

        internal val GECKO_BROWSER_PACKAGES = FIREFOX_PACKAGES + setOf(
            "org.ironfoxoss.ironfox",
            "org.mozilla.fennec_fdroid",
        )

        internal val KNOWN_BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.brave.browser",
            "com.sec.android.app.sbrowser",
            "com.opera.browser",
            "com.microsoft.emmx",
            "app.vanadium.browser",
        ) + GECKO_BROWSER_PACKAGES
    }
}
