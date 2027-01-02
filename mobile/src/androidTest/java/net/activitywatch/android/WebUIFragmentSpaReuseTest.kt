package net.activitywatch.android

import android.os.SystemClock
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.activitywatch.android.fragments.WebUIFragment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebUIFragmentSpaReuseTest {

    @Test
    fun navigateToUrlPreservesJsMarkerAcrossPlainAndAuthenticatedRoutes() {
        verifySpaReuse(apiKey = null)
        verifySpaReuse(apiKey = "test-secret")
    }

    private fun verifySpaReuse(apiKey: String?) {
        val baseUrl = "http://127.0.0.1:${ServerPort.value}/"
        val initialUrl = buildDashboardUrl("${baseUrl}#/activity/", apiKey)
        val bucketsUrl = buildDashboardUrl("${baseUrl}#/buckets/", apiKey)
        val settingsUrl = buildDashboardUrl("${baseUrl}#/settings/", apiKey)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val fragment = WebUIFragment.newInstance(initialUrl)
        val loaded = CountDownLatch(1)
        lateinit var webView: WebView

        instrumentation.runOnMainSync {
            webView = WebView(instrumentation.targetContext)
            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    loaded.countDown()
                }
            }
            WebUIFragment::class.java.getDeclaredField("webView").apply { isAccessible = true }.set(fragment, webView)
            WebUIFragment::class.java.getDeclaredField("spaPageReady").apply { isAccessible = true }.set(fragment, true)

            val html = """
                <!doctype html><html><head></head><body>
                <div id="route"></div>
                <script>
                window.__spaMarker = 'kept';
                if (location.search.indexOf('token=') !== -1) {
                  history.replaceState(null, '', location.pathname + location.hash);
                }
                function renderRoute() {
                  document.getElementById('route').textContent = location.hash;
                }
                window.addEventListener('hashchange', renderRoute);
                renderRoute();
                </script></body></html>
            """.trimIndent()
            webView.loadDataWithBaseURL(initialUrl, html, "text/html", "UTF-8", null)
        }

        try {
            assertTrue("Initial SPA page did not load", loaded.await(10, TimeUnit.SECONDS))
            await { evaluate(webView, "window.__spaMarker") == "\"kept\"" }

            instrumentation.runOnMainSync { fragment.navigateToUrl(bucketsUrl) }
            await { evaluate(webView, "location.hash") == "\"#/buckets/\"" }
            assertEquals("\"kept\"", evaluate(webView, "window.__spaMarker"))

            instrumentation.runOnMainSync { fragment.navigateToUrl(settingsUrl) }
            await { evaluate(webView, "location.hash") == "\"#/settings/\"" }
            assertEquals("\"kept\"", evaluate(webView, "window.__spaMarker"))
        } finally {
            instrumentation.runOnMainSync { webView.destroy() }
        }
    }

    private fun evaluate(webView: WebView, script: String): String? {
        val latch = CountDownLatch(1)
        var result: String? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.evaluateJavascript(script) { value ->
                result = value
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        return result
    }

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        throw AssertionError("Timed out waiting for WebView condition")
    }
}
