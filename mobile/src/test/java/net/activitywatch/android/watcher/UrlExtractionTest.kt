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
    fun `reads an address bar without a page as no page`() {
        // "Search" is the home screen of Firefox 162.
        for (cd in listOf("Search", "Search or enter address", ". Search or enter address", " . Search or enter address")) {
            assertEquals(cd, NO_PAGE, parseFirefoxAddressBarContentDescription(cd))
        }
    }

    @Test
    fun `returns null for null content description`() {
        assertNull(parseFirefoxAddressBarContentDescription(null))
    }

    @Test
    fun `takes only the address from a custom tab, not the page title`() {
        // Both as read from Firefox 162.
        assertEquals("example.com",
            parseFirefoxAddressBarContentDescription("Example Domain example.com. Search or enter address"))
        assertEquals("en.wikipedia.org",
            parseFirefoxAddressBarContentDescription("Dr. Strangelove - Wikipedia en.wikipedia.org. Search or enter address"))
        assertEquals("b.example",
            parseFirefoxAddressBarContentDescription("Two\nlines b.example. Search or enter address"))
    }

    @Test
    fun `does not record search words as an address`() {
        // The first as read from Firefox 162.
        for (words in listOf("pizza near me", "pizza", "tcp/ip", "what is 3/4", "a.example or b.example", "Dr. Strangelove")) {
            assertEquals(words, NO_PAGE, parseFirefoxAddressBarContentDescription(" $words. Search or enter address"))
        }
    }

    @Test
    fun `keeps local addresses`() {
        for (address in listOf("localhost", "localhost/a", "nas:8080/a", "192.168.1.1", "[::1]:5600", "http://nas/a b")) {
            assertEquals(address, parseFirefoxAddressBarContentDescription(" $address. Search or enter address"))
        }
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
        assertEquals(NO_PAGE, parseFirefoxAddressBarContentDescription("Search or enter address. Search or enter address"))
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
}
