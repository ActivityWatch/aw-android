package net.activitywatch.android.watcher

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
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

    @Before
    fun portraitDisplay() = setDisplay(1080, 2400, Surface.ROTATION_0)

    private fun startChromeVisit(bounds: Rect = fullScreen) {
        tracker().handleUrl("example.org", chrome)
        field("lastWindowId").set(service, browserWindow)
        showWindow(browserWindow, bounds)
        rememberPageWindow(browserWindow)
    }

    private fun rememberPageWindow(id: Int, browser: String = chrome) {
        WebWatcher::class.java.getDeclaredMethod(
            "rememberPageWindow", Int::class.javaPrimitiveType, String::class.java,
        ).apply { isAccessible = true }.invoke(service, id, browser)
    }

    // Bounds measured with Chrome 113 on Android 14. While the menu is open Android lists
    // neither the page nor anything else of Chrome's, so each case has one window.
    private val fullScreen = Rect(0, 0, 1080, 2400)
    private val menu = Rect(373, 128, 1080, 2178)

    private fun window(id: Int, bounds: Rect, active: Boolean = true): AccessibilityWindowInfo {
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).apply {
            setId(id)
            setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            setActive(active)
            setBoundsInScreen(bounds)
        }
        return window
    }

    private fun showWindow(id: Int, bounds: Rect) {
        shadowOf(service).setWindows(listOf(window(id, bounds)))
    }

    private fun windowsChanged() {
        shadowOf(service).setRootInActiveWindow(
            AccessibilityNodeInfo.obtain().apply { packageName = chrome }
        )
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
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

    @Test
    fun `chrome menu keeps the visit although the page window is not listed`() {
        startChromeVisit()
        showWindow(dialogWindow, menu)

        service.onAccessibilityEvent(event(chrome, dialogWindow))
        windowsChanged()

        assertEquals(chrome, tracker().currentBrowser)
    }

    @Test
    fun `chrome settings screen ends the visit`() {
        startChromeVisit()
        showWindow(dialogWindow, fullScreen)

        service.onAccessibilityEvent(event(chrome, dialogWindow))

        assertNull(tracker().currentBrowser)
    }

    @Test
    fun `chrome settings screen ends the visit when the window list updates after its event`() {
        startChromeVisit()
        service.onAccessibilityEvent(event(chrome, dialogWindow))
        assertEquals(chrome, tracker().currentBrowser)

        showWindow(dialogWindow, fullScreen)
        windowsChanged()

        assertNull(tracker().currentBrowser)
    }

    @Test
    fun `page event after a closed menu keeps the visit`() {
        startChromeVisit()
        showWindow(dialogWindow, menu)
        service.onAccessibilityEvent(event(chrome, dialogWindow))
        showWindow(browserWindow, fullScreen)

        service.onAccessibilityEvent(event(chrome, browserWindow))

        assertEquals(chrome, tracker().currentBrowser)
    }

    @Test
    fun `a url without a window id is not compared with the previous page's window`() {
        startChromeVisit()
        // The probe retry reads a new page's URL without a window id in the same browser.
        tracker().handleUrl("example.com", chrome)
        rememberPageWindow(-1)
        showWindow(dialogWindow, fullScreen)

        windowsChanged()

        assertEquals(chrome, tracker().currentBrowser)
    }

    @Test
    fun `a popup's url event does not become the page window`() {
        tracker().handleUrl("example.org", chrome)
        // A non-focusable popup of Chrome reports the URL while the page stays active.
        shadowOf(service).setWindows(
            listOf(window(dialogWindow, menu, active = false), window(browserWindow, fullScreen))
        )
        rememberPageWindow(dialogWindow)
        rememberPageWindow(browserWindow)
        rememberPageWindow(dialogWindow)
        // The popup closes; the page is the only window and it is still active.
        showWindow(browserWindow, fullScreen)

        windowsChanged()

        assertEquals(chrome, tracker().currentBrowser)
    }

    @Test
    fun `a url event from a window the list does not show yet does not become the page window`() {
        tracker().handleUrl("example.org", chrome)
        shadowOf(service).setWindows(emptyList())
        rememberPageWindow(dialogWindow)
        // The popup is listed afterwards, next to the page that stayed active.
        shadowOf(service).setWindows(
            listOf(window(dialogWindow, menu, active = false), window(browserWindow, fullScreen))
        )

        windowsChanged()

        assertEquals(chrome, tracker().currentBrowser)
    }

    @Test
    fun `switching browsers through an inactive popup forgets the previous browser's page`() {
        switchThroughInactivePopup(chrome)
    }

    @Test
    fun `switching windows of the same browser through an inactive popup forgets the old page`() {
        switchThroughInactivePopup(firefox)
    }

    private fun switchThroughInactivePopup(previousBrowser: String) {
        showWindow(browserWindow, fullScreen)
        tracker().handleUrl("example.com/previous", previousBrowser)
        rememberPageWindow(browserWindow, previousBrowser)
        val firefoxWindow = 30
        val leftHalf = Rect(0, 0, 540, 2400)
        val rightHalf = Rect(540, 0, 1080, 2400)
        shadowOf(service).setWindows(listOf(window(browserWindow, leftHalf)))
        // Refresh the previous page's remembered bounds to the split-screen size.
        windowsChanged()
        shadowOf(service).setWindows(listOf(
            window(browserWindow, leftHalf, active = false),
            window(dialogWindow, Rect(700, 200, 1000, 1000), active = false),
            window(firefoxWindow, rightHalf),
        ))
        val firefoxRoot = AccessibilityNodeInfo.obtain().apply { packageName = firefox }
        val toolbar = AccessibilityNodeInfo.obtain().apply {
            viewIdResourceName = "ADDRESSBAR_URL_BOX"
            contentDescription = "example.com/firefox. Search or enter address"
        }
        shadowOf(firefoxRoot).addChild(toolbar)
        shadowOf(service).setRootInActiveWindow(firefoxRoot)

        // The real extractor reads Firefox's active root on its inactive popup's event.
        service.onAccessibilityEvent(event(firefox, dialogWindow))
        assertEquals(firefox, tracker().currentBrowser)

        // The new page becomes fullscreen; the old page window is no longer listed.
        showWindow(firefoxWindow, fullScreen)
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))

        assertEquals(firefox, tracker().currentBrowser)
        assertEquals("example.com/firefox", tracker().handleUrl(null, null)?.url)
    }

    @Test
    fun `a new page the list does not show yet is not compared with the previous page's window`() {
        startChromeVisit()
        shadowOf(service).setWindows(emptyList())
        tracker().handleUrl("example.com", chrome)
        rememberPageWindow(dialogWindow)
        showWindow(dialogWindow, fullScreen)

        windowsChanged()

        assertEquals(chrome, tracker().currentBrowser)
    }

    // Landscape bounds measured with Chrome 113 on Android 14 with a camera cutout: the page's
    // window starts beside the cutout. Unlike the menu, page info stays open on a rotation.
    private val pageInfo = Rect(0, 128, 1080, 683)
    private val landscapePageInfo = Rect(128, 63, 2400, 618)
    private val landscapeScreen = Rect(128, 0, 2400, 1080)
    private val reverseLandscapeScreen = Rect(0, 0, 2272, 1080)

    private fun setDisplay(width: Int, height: Int, rotation: Int) {
        val displays = service.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        shadowOf(displays.getDisplay(Display.DEFAULT_DISPLAY)).apply {
            setRealWidth(width)
            setRealHeight(height)
            setRotation(rotation)
        }
    }

    @Test
    fun `settings opened from page info after a rotation ends the visit`() {
        startChromeVisit()
        showWindow(dialogWindow, pageInfo)
        service.onAccessibilityEvent(event(chrome, dialogWindow))

        setDisplay(2400, 1080, Surface.ROTATION_90)
        showWindow(dialogWindow, landscapePageInfo)
        windowsChanged()
        assertEquals(chrome, tracker().currentBrowser)

        showWindow(30, landscapeScreen)
        windowsChanged()
        assertNull(tracker().currentBrowser)
    }

    @Test
    fun `settings opened from page info after turning to portrait ends the visit`() {
        setDisplay(2400, 1080, Surface.ROTATION_90)
        startChromeVisit(landscapeScreen)

        setDisplay(1080, 2400, Surface.ROTATION_0)
        showWindow(dialogWindow, pageInfo)
        windowsChanged()
        assertEquals(chrome, tracker().currentBrowser)

        showWindow(30, fullScreen)
        windowsChanged()
        assertNull(tracker().currentBrowser)
    }

    @Test
    fun `settings opened from page info after turning the phone upside down ends the visit`() {
        setDisplay(2400, 1080, Surface.ROTATION_90)
        startChromeVisit(landscapeScreen)

        // The display keeps its size, but the cutout is now on the other side.
        setDisplay(2400, 1080, Surface.ROTATION_270)
        showWindow(dialogWindow, Rect(0, 63, 2272, 618))
        windowsChanged()
        assertEquals(chrome, tracker().currentBrowser)

        showWindow(30, reverseLandscapeScreen)
        windowsChanged()
        assertNull(tracker().currentBrowser)
    }

    // Seen on the emulator: while the display turns, the page is listed once more with bounds
    // that are neither the old nor the new ones.
    @Test
    fun `settings ends the visit when the page was last read during the rotation`() {
        startChromeVisit()
        showWindow(browserWindow, Rect(0, 0, 1080, 1080))
        windowsChanged()
        setDisplay(2400, 1080, Surface.ROTATION_90)
        showWindow(browserWindow, Rect(0, 0, 2272, 1080))
        windowsChanged()
        showWindow(dialogWindow, landscapePageInfo)
        windowsChanged()
        assertEquals(chrome, tracker().currentBrowser)

        showWindow(30, landscapeScreen)
        windowsChanged()
        assertNull(tracker().currentBrowser)
    }
}
