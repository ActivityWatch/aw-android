package net.activitywatch.android.watcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UrlExtractionTest {

    @Test
    fun `extracts url from typical content description`() {
        val cd = " example.com/page. Search or enter address"
        assertEquals("example.com/page", parseFirefoxAddressBarContentDescription(cd))
    }

    @Test
    fun `returns null for empty address bar placeholder`() {
        val cd = ". Search or enter address"
        assertNull(parseFirefoxAddressBarContentDescription(cd))
    }

    @Test
    fun `returns null for null content description`() {
        assertNull(parseFirefoxAddressBarContentDescription(null))
    }

    @Test
    fun `returns null when content description has no separator at all`() {
        assertNull(parseFirefoxAddressBarContentDescription("Search or enter address"))
    }

    @Test
    fun `does not truncate a url that itself contains a period-space sequence`() {
        // Regression test: a non-greedy regex would previously split at the FIRST ". "
        // it found, truncating urls whose own content contains ". ".
        val cd = " example.com/search?q=World. Cup. Search or enter address"
        assertEquals("example.com/search?q=World. Cup", parseFirefoxAddressBarContentDescription(cd))
    }

    @Test
    fun `does not require the hint text to start with an ascii capital letter`() {
        // Regression test: locales where the hint text isn't Latin-script (or doesn't
        // capitalize) must not disable Firefox tracking entirely.
        val cd = " example.com. 搜索或输入网址"
        assertEquals("example.com", parseFirefoxAddressBarContentDescription(cd))
    }

    @Test
    fun `rejects a bare placeholder that parses as the hint text itself`() {
        assertNull(parseFirefoxAddressBarContentDescription("Search or enter address. Search or enter address"))
    }

    @Test
    fun `processExtractedText filters blank text`() {
        assertNull(processExtractedText(""))
        assertNull(processExtractedText("   "))
        assertNull(processExtractedText(null))
        assertEquals("example.com", processExtractedText("example.com"))
    }

    @Test
    fun `takeUrlBarText skips focused text when ignoreFocused is true`() {
        assertNull(takeUrlBarText("focus-typed.invalid", isFocused = true, ignoreFocused = true))
        assertNull(takeUrlBarText("Search or type URL", isFocused = true, ignoreFocused = true))
    }

    @Test
    fun `takeUrlBarText keeps unfocused text even when ignoreFocused is true`() {
        assertEquals("example.com", takeUrlBarText("example.com", isFocused = false, ignoreFocused = true))
    }

    @Test
    fun `takeUrlBarText keeps focused text when ignoreFocused is false`() {
        assertEquals("focus-typed.invalid", takeUrlBarText("focus-typed.invalid", isFocused = true, ignoreFocused = false))
    }

    @Test
    fun `takeUrlBarText reads a placeholder without focus as no page`() {
        for (ignoreFocused in listOf(true, false)) {
            assertEquals(NO_PAGE, takeUrlBarText("Search or type URL", isFocused = false, ignoreFocused, isPlaceholder = true))
            assertNull(takeUrlBarText("Search or type URL", isFocused = true, ignoreFocused, isPlaceholder = true))
        }
    }

    @Test
    fun `stripProtocol removes http and https prefixes only`() {
        assertEquals("example.com", stripProtocol("http://example.com"))
        assertEquals("example.com", stripProtocol("https://example.com"))
        assertEquals("example.com", stripProtocol("example.com"))
    }
    @Test
    fun `own dashboard address is stored without its token in every form a browser shows`() {
        val cases = mapOf(
            "localhost:5600/?token=KEY" to "localhost:5600/",
            "127.0.0.1:5600/?token=KEY" to "127.0.0.1:5600/",
            "[::1]:5600/?token=KEY" to "[::1]:5600/",
            "LOCALHOST:5600/?token=KEY" to "LOCALHOST:5600/",
            "127.0.0.1:5600?token=KEY" to "127.0.0.1:5600",
            "127.0.0.1:5600/?token=KEY#/activity/unknown/" to "127.0.0.1:5600/#/activity/unknown/",
            "127.0.0.1:5600/?a=1&token=KEY" to "127.0.0.1:5600/?a=1",
            "127.0.0.1:5600/?token=KEY&a=1" to "127.0.0.1:5600/?a=1",
            "127.0.0.1:5600/?a=1&token=KEY&b=2#/x" to "127.0.0.1:5600/?a=1&b=2#/x",
            "127.0.0.1:5600/?token=secret%2B+%2F%3F%3D%26#/x" to "127.0.0.1:5600/#/x",
            "127.0.0.1:5600/?token=SEC" to "127.0.0.1:5600/", // key cut off at the end
            "127.0.0.1:5600/?token=" to "127.0.0.1:5600/",
            "127.0.0.1:5600/?token" to "127.0.0.1:5600/",
            "127.0.0.1:5600/#/activity/?token=KEY" to "127.0.0.1:5600/#/activity/?token=KEY", // fragment is not a query
        )
        for ((shown, stored) in cases) {
            assertEquals(shown, stored, withoutOwnDashboardToken(stripProtocol("http://$shown"), 5600))
            assertEquals(shown, stored, withoutOwnDashboardToken(stripProtocol(shown), 5600))
        }
    }

    @Test
    fun `addresses that are not the own dashboard keep their token parameter`() {
        for (url in listOf(
            "example.com/?token=KEY",
            "localhost:8080/?token=KEY",
            "127.0.0.1:56001/?token=KEY",
            "localhost:5600.example.com/?token=KEY",
            "evil.com/localhost:5600/?token=KEY",
            "127.0.0.1:5600/?mytoken=1&token2=2",
        )) {
            assertEquals(url, withoutOwnDashboardToken(url, 5600))
        }
    }

    @Test
    fun `own dashboard on another profile's port is recognised by that port`() {
        assertEquals("localhost:11600/", withoutOwnDashboardToken("localhost:11600/?token=KEY", 11600))
        assertEquals("localhost:5600/?token=KEY", withoutOwnDashboardToken("localhost:5600/?token=KEY", 11600))
    }
}
