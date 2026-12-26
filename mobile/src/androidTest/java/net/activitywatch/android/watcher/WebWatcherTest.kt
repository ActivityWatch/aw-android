package net.activitywatch.android.watcher

import android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.ServiceTestRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import net.activitywatch.android.RustInterface
import net.activitywatch.android.watcher.utils.MAX_CONDITION_WAIT_TIME_MILLIS
import net.activitywatch.android.watcher.utils.PAGE_MAX_WAIT_TIME_MILLIS
import net.activitywatch.android.watcher.utils.PAGE_VISIT_TIME_MILLIS
import net.activitywatch.android.watcher.utils.createCustomTabsWrapper
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.awaitility.Awaitility.await
import org.hamcrest.TypeSafeMatcher
import org.junit.Assume
import org.junit.Assert.assertFalse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.time.Duration.Companion.milliseconds

private const val BUCKET_NAME = "aw-watcher-android-web"

@LargeTest
@RunWith(AndroidJUnit4::class)
class WebWatcherTest {

    @get:Rule
    val serviceTestRule: ServiceTestRule = ServiceTestRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val applicationContext = ApplicationProvider.getApplicationContext<Context>()

    private val servers = mutableListOf<MockWebServer>()

    // Custom tabs expose the origin, not the path. Separate ephemeral loopback ports
    // distinguish visits without public DNS, redirects or third-party title changes.
    private fun page(title: String): WebPage {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse()
                .setHeader("Content-Type", "text/html")
                .setBody("<!doctype html><title>$title</title><p>$title</p>")
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        servers.add(server)
        return WebPage("http://127.0.0.1:${server.port}", title)
    }

    @After
    fun closePages() {
        servers.forEach { it.shutdown() }
    }

    @Test
    fun registerWebActivities() {
        val ri = RustInterface(context)

        Intent(applicationContext, WebWatcher::class.java)
            .also { serviceTestRule.bindService(it) }
            .also { enableAccessibilityService(serviceName = it.component!!.flattenToString()) }

        val browsers = getAvailableBrowsers()
        Assume.assumeTrue("No known browser packages installed on this device", browsers.isNotEmpty())

        val testWebPages = (1..4).map { page("Visit $it") }
        browsers.forEach { browser ->
            val start = Instant.now()
            openUris(uris = testWebPages.map { it.url }, browser = browser)
            openHome() // to commit last event

            val matchers = testWebPages.map { it.toMatcher(browser, start) }

            await("expected events for: $browser").atMost(MAX_CONDITION_WAIT_TIME_MILLIS, MILLISECONDS).until {
                val events = ri.getEventsJSON(BUCKET_NAME, 100).asListOfJsonObjects()
                    .filter { it.getJSONObject("data").getString("browser") == browser }

                matchers.all { matcher -> events.any { matcher.matches(it) } }
            }
        }
    }

    @Test
    fun skipsFocusedAddressBars() {
        val ri = RustInterface(context)

        Intent(applicationContext, WebWatcher::class.java)
            .also { serviceTestRule.bindService(it) }
            .also { enableAccessibilityService(serviceName = it.component!!.flattenToString()) }

        val browsers = getAvailableBrowsers().filter {
            it in setOf("com.brave.browser", "com.android.chrome", "app.vanadium.browser")
        }
        Assume.assumeTrue("No browser with focused-bar filtering installed", browsers.isNotEmpty())

        val baseline = page("Before focus")
        val afterFocusPage = page("After focus")
        browsers.forEach { browser ->
            // Prove async datastore initialization completed before testing the absence of an event.
            val baselineStart = Instant.now()
            openUris(uris = listOf(baseline.url), browser = browser)
            openHome()
            val baselineMatcher = WebWatcherEventMatcher(
                expectedUrl = baseline.url.removePrefix("http://"),
                expectedTitle = null,
                expectedBrowser = browser,
                notBefore = baselineStart,
            )
            await("baseline visit for: $browser").atMost(MAX_CONDITION_WAIT_TIME_MILLIS, MILLISECONDS).until {
                ri.getEventsJSON(BUCKET_NAME, 100).asListOfJsonObjects().any { baselineMatcher.matches(it) }
            }
            val focusedText = typeInFocusedUrlBar(browser, baseline.url)
            // A fresh later visit proves the writer drained, not an event from an earlier run.
            val afterFocusStart = Instant.now()
            openUris(uris = listOf(afterFocusPage.url), browser = browser)
            openHome()
            val matcher = WebWatcherEventMatcher(
                expectedUrl = afterFocusPage.url.removePrefix("http://"),
                expectedTitle = null,
                expectedBrowser = browser,
                notBefore = afterFocusStart,
            )
            await("post-focus visit for: $browser").atMost(MAX_CONDITION_WAIT_TIME_MILLIS, MILLISECONDS).until {
                ri.getEventsJSON(BUCKET_NAME, 100).asListOfJsonObjects().any { matcher.matches(it) }
            }
            val events = ri.getEventsJSON(BUCKET_NAME, 100).asListOfJsonObjects()
            assertFalse("Focused text recorded for $browser", events.any {
                it.getJSONObject("data").optString("url").contains(focusedText)
            })
        }
    }

    private fun typeInFocusedUrlBar(browser: String, url: String): String {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .setPackage(browser).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)

        val configurator = Configurator.getInstance()
        val previousFlags = configurator.uiAutomationFlags
        configurator.uiAutomationFlags = FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
        return try {
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            checkNotNull(device.wait(Until.findObject(By.res("$browser:id/url_bar")), 5_000)).click()
            val bar = device.wait(Until.findObject(By.res("$browser:id/url_bar").focused(true)), 5_000)
            val text = "focus-${System.currentTimeMillis()}.invalid"
            checkNotNull(bar).text = text
            check(device.wait(Until.hasObject(By.res("$browser:id/url_bar").focused(true).text(text)), 5_000)) {
                "Text did not reach the focused address bar of $browser"
            }
            // Give the accessibility service time to consume the text-change event before navigating.
            android.os.SystemClock.sleep(PAGE_VISIT_TIME_MILLIS)
            text
        } finally {
            configurator.uiAutomationFlags = previousFlags
        }
    }

    private fun enableAccessibilityService(serviceName: String) {
        executeShellCmd("settings put secure enabled_accessibility_services $serviceName")
        executeShellCmd("settings put secure accessibility_enabled 1")
    }

    private fun executeShellCmd(cmd: String) {
        val result = InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            .executeShellCommand(cmd)
        ParcelFileDescriptor.AutoCloseInputStream(result).use { it.readBytes() }
    }

    private fun getAvailableBrowsers() : List<String> {
        val activityIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://"))
        val available = context.packageManager
            .queryIntentActivities(activityIntent, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName.toString() }
            .filter { it in WebWatcher.KNOWN_BROWSER_PACKAGES }
            .distinct()
        val required = InstrumentationRegistry.getArguments().getString("requiredBrowser") ?: return available
        check(required in available) { "Required browser $required unavailable. Found $available" }
        return listOf(required)
    }

    private fun openUris(uris: List<String>, browser: String) {
        val customTabs = createCustomTabsWrapper(browser, context)
        uris.forEach { uri -> customTabs.openAndWait(
            uri,
            pageVisitTime = PAGE_VISIT_TIME_MILLIS.milliseconds,
            maxWaitTime = PAGE_MAX_WAIT_TIME_MILLIS.milliseconds
        )}
    }

    private fun openHome() {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

        context.startActivity(intent)
    }
}

private fun JSONArray.asListOfJsonObjects() = this.let {
    jsonArray -> (0 until jsonArray.length()).map { jsonArray.get(it) as JSONObject }
}

data class WebPage(val url: String, val title: String) {
    fun toMatcher(expectedBrowser: String, notBefore: Instant? = null): WebWatcherEventMatcher = WebWatcherEventMatcher(
        expectedUrl = url.removePrefix("http://"),
        expectedTitle = title.takeIf { shouldMatchTitle(expectedBrowser) },
        expectedBrowser = expectedBrowser,
        notBefore = notBefore,
    )

    // Samsung Internet and Brave do not expose page titles through the WebView node.
    private fun shouldMatchTitle(browser: String) =
        browser != "com.sec.android.app.sbrowser" && browser != "com.brave.browser"
}

class WebWatcherEventMatcher(
    private val expectedUrl: String,
    private val expectedTitle: String?,
    private val expectedBrowser: String,
    private val notBefore: Instant? = null,
) : TypeSafeMatcher<JSONObject>() {

    override fun describeTo(description: org.hamcrest.Description?) {
        description?.appendText("event with url=$expectedUrl registered by: $expectedBrowser")
    }

    override fun matchesSafely(obj: JSONObject): Boolean {
        val timestamp = obj.optString("timestamp", "")

        val duration = obj.optLong("duration", -1)
        val data = obj.optJSONObject("data")

        val url = data?.optString("url")
        val title = data?.optString("title")
        val browser = data?.optString("browser")

        return timestamp.isNotBlank()
                && duration >= 0
                && url?.removePrefix("http://")?.trimEnd('/') == expectedUrl
                && expectedTitle?.let { it == title } ?: true
                && browser == expectedBrowser
                && notBefore?.let { startsAtOrAfter(timestamp, it) } ?: true
    }

    private fun startsAtOrAfter(timestamp: String, instant: Instant): Boolean =
        runCatching { !OffsetDateTime.parse(timestamp).toInstant().isBefore(instant) }.getOrDefault(false)
}
