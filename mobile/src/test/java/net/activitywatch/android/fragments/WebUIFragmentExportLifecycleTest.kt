package net.activitywatch.android.fragments

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import net.activitywatch.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class WebUIFragmentExportLifecycleTest {

    class HostActivity : FragmentActivity(), WebUIFragment.OnFragmentInteractionListener {
        override fun onFragmentInteraction(uri: Uri) {}
    }

    @Test
    fun `an export that finishes in the background opens the picker when the app returns`() {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        val activity = controller.get()
        val fragment = WebUIFragment.newInstance("http://127.0.0.1:5600/")
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()

        controller.pause().stop()
        val cache = File.createTempFile("export", ".json").apply { writeText("{}") }
        val pending = PendingExport("export.json", "application/json", cache)
        fragment.exportQueue.enqueue(pending)
        fragment.launchNextExportPicker()

        // Stopped: launching would be dropped by background activity launch limits.
        assertNull(fragment.exportQueue.inFlight)
        assertNull(shadowOf(activity).nextStartedActivityForResult)

        controller.start().resume()

        assertEquals(pending, fragment.exportQueue.inFlight)
        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("returning to the app must open the save picker", started)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
    }

    @Test
    fun `WebUIFragment forwards pause and resume to WebView and destroys it on view teardown`() {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        val activity = controller.get()
        val fragment = WebUIFragment.newInstance("http://127.0.0.1:5600/")
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()

        val webView = fragment.requireView().findViewById<WebView>(R.id.webview)
        assertNotNull(shadowOf(webView).getJavascriptInterface("Android"))
        assertFalse(shadowOf(webView).wasOnPauseCalled())

        controller.pause()
        assertTrue("Fragment onPause must pause WebView", shadowOf(webView).wasOnPauseCalled())

        controller.resume()
        assertTrue("Fragment onResume must resume WebView", shadowOf(webView).wasOnResumeCalled())

        // Navigating in-place reuses the same WebView instance without destroying it.
        fragment.navigateToUrl("http://127.0.0.1:5600/#/buckets/")
        assertSame(webView, fragment.requireView().findViewById<WebView>(R.id.webview))
        assertEquals("http://127.0.0.1:5600/#/buckets/", shadowOf(webView).lastLoadedUrl)
        assertFalse(shadowOf(webView).wasDestroyCalled())

        // Replacing the fragment tears down the JS interface, detaches, and destroys the WebView.
        activity.supportFragmentManager.beginTransaction()
            .replace(android.R.id.content, Fragment())
            .commitNow()

        assertNull("JS interface must be removed on view teardown", shadowOf(webView).getJavascriptInterface("Android"))
        assertNull("Destroyed WebView must be detached from its parent", webView.parent)
        assertTrue("Fragment onDestroyView must call WebView.destroy()", shadowOf(webView).wasDestroyCalled())
    }

    @Test
    fun `MainActivity drawer navigation reuses live WebUIFragment across SPA routes`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        net.activitywatch.android.AWPreferences(app).setFirstTimeRunFlag()
        net.activitywatch.android.AWPreferences(app).setDashboardAuthEnabled(false)
        val appOps = app.getSystemService(android.app.AppOpsManager::class.java)
        shadowOf(appOps).setMode(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(),
            app.packageName,
            android.app.AppOpsManager.MODE_ALLOWED,
        )

        val controller = Robolectric.buildActivity(net.activitywatch.android.MainActivity::class.java).setup()
        val activity = controller.get()
        activity.supportFragmentManager.executePendingTransactions()

        val initialFragment = activity.supportFragmentManager.findFragmentById(R.id.fragment_container) as WebUIFragment
        val initialWebView = initialFragment.requireView().findViewById<WebView>(R.id.webview)
        val navMenu = activity.findViewById<com.google.android.material.navigation.NavigationView>(R.id.nav_view).menu

        activity.onNavigationItemSelected(navMenu.findItem(R.id.nav_buckets))
        activity.supportFragmentManager.executePendingTransactions()
        assertSame(initialFragment, activity.supportFragmentManager.findFragmentById(R.id.fragment_container))
        assertSame(initialWebView, initialFragment.requireView().findViewById<WebView>(R.id.webview))
        assertTrue(shadowOf(initialWebView).lastLoadedUrl.endsWith("/#/buckets/"))
        assertFalse(shadowOf(initialWebView).wasDestroyCalled())

        activity.onNavigationItemSelected(navMenu.findItem(R.id.nav_settings))
        activity.supportFragmentManager.executePendingTransactions()
        assertSame(initialFragment, activity.supportFragmentManager.findFragmentById(R.id.fragment_container))
        assertTrue(shadowOf(initialWebView).lastLoadedUrl.endsWith("/#/settings/"))

        // Switching to a native fragment replaces WebUIFragment and destroys the old WebView.
        activity.onNavigationItemSelected(navMenu.findItem(R.id.nav_dashboard))
        activity.supportFragmentManager.executePendingTransactions()
        assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragment_container) is TestFragment)
        assertTrue(shadowOf(initialWebView).wasDestroyCalled())
    }

    @Test
    fun `navigateToUrl switches auth-enabled SPA route in place after token query is stripped`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val fragment = WebUIFragment.newInstance("http://127.0.0.1:5600/?token=secret#/activity/")
        val evaluated = mutableListOf<String>()
        val spyWebView = object : WebView(app) {
            override fun getUrl(): String = "http://127.0.0.1:5600/#/activity/"
            override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
                evaluated += script
            }
        }
        try {
            WebUIFragment::class.java.getDeclaredField("webView").apply { isAccessible = true }.set(fragment, spyWebView)
            WebUIFragment::class.java.getDeclaredField("spaPageReady").apply { isAccessible = true }.set(fragment, true)

            val authedBuckets = net.activitywatch.android.buildDashboardUrl("http://127.0.0.1:5600/#/buckets/", "secret")
            fragment.navigateToUrl(authedBuckets)

            org.junit.Assert.assertEquals(
                listOf("window.location.hash = ${org.json.JSONObject.quote("#/buckets/")};"),
                evaluated,
            )
            assertNull("In-place SPA navigation must not call loadUrl()", shadowOf(spyWebView).lastLoadedUrl)
        } finally {
            spyWebView.destroy()
        }
    }
}
