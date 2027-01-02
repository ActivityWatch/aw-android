package net.activitywatch.android.watcher

// Firefox (Compose toolbar) describes ADDRESSBAR_URL_BOX as "{title} {address}. {hint}", or as
// only the hint when no page is open. The title is empty except in a custom tab (a link opened
// from another app), so the description of a normal tab starts with the space. Split at the last
// ". ", because titles and addresses can contain one. The hint is translated, so don't match it.
private val FIREFOX_HINT_SEPARATOR = Regex("""\.\s+(?=\S)""")
private val WHITESPACE = Regex("""\s+""")

// Pure parsing logic, unit-testable (mobile/src/test) without any Android/Accessibility
// framework dependency. Returns null only if there is no address bar, and NO_PAGE if it shows
// no address: an empty tab, or a results page, where Firefox shows the search words instead.
internal fun parseFirefoxAddressBarContentDescription(contentDescription: String?): String? {
    if (contentDescription == null) return null
    val separator = FIREFOX_HINT_SEPARATOR.findAll(contentDescription).lastOrNull() ?: return NO_PAGE
    val page = contentDescription.substring(0, separator.range.first)
    val inCustomTab = page.firstOrNull()?.isWhitespace() == false
    // A custom tab shows only the host, so the address is the last word.
    val address = if (inCustomTab) page.split(WHITESPACE).last() else page.trim()
    return if (looksLikeAddress(address)) address else NO_PAGE
}

// Tells an address from search words. A single word such as "pizza" counts as a search, so a
// local host name without a dot or port is not recorded, apart from localhost.
private fun looksLikeAddress(text: String): Boolean {
    val host = text.takeWhile { it !in "/?#" }
    return host.none { it.isWhitespace() } &&
        (host.any { it == '.' || it == ':' } || host.equals("localhost", ignoreCase = true))
}

// Strips the URI scheme so the same page is represented identically regardless of which
// browser/UI-variant's view happened to include it (e.g. Samsung Internet's regular vs.
// custom-tab toolbar previously disagreed on this, splitting one continuous visit in two).
internal val stripProtocol: (String) -> String = { url ->
    url.removePrefix("http://").removePrefix("https://")
}

// The app's own dashboard is opened as "localhost:PORT/?token=KEY" (and the settings page tells people
// to type that address), so the key would be stored as a visited address. Addresses of the own
// dashboard are stored without the token parameter. Other hosts, other ports and other parameters
// are left as they are: they are not ours to change. Expects the scheme already removed.
internal fun withoutOwnDashboardToken(url: String, ownPort: Int): String {
    val authority = Regex("""^(?:localhost|127\.0\.0\.1|\[::1\]):$ownPort(?=[/?#]|$)""", RegexOption.IGNORE_CASE)
        .find(url)?.value ?: return url
    val rest = url.substring(authority.length)
    val fragmentAt = rest.indexOf('#').let { if (it < 0) rest.length else it }
    val beforeFragment = rest.substring(0, fragmentAt)
    val fragment = rest.substring(fragmentAt)
    val queryAt = beforeFragment.indexOf('?')
    if (queryAt < 0) return url
    val path = beforeFragment.substring(0, queryAt)
    val kept = beforeFragment.substring(queryAt + 1).split('&')
        .filter { it.isNotEmpty() && it.substringBefore('=') != "token" }
    val query = if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
    return authority + path + query + fragment
}

// Pure post-processing of text read off an accessibility node: blank text (e.g. a
// momentarily-cleared address bar) is treated as "no url", not as a real value.
internal fun processExtractedText(rawText: String?): String? =
    rawText?.takeIf { it.isNotBlank() }

// Returned instead of an address when the address bar is there but no page is open, as in an
// empty private tab. Unlike null (no address bar found), it ends the visit in progress.
// processExtractedText never returns a blank address, so the two cannot be confused.
internal const val NO_PAGE = ""

// Chrome's focused omnibox holds typed text and the "Search or type URL"
// placeholder (aw-android#409). Brave already skips that node; this is the
// same skip without depending on AccessibilityNodeInfo.
//
// Android reports a field's placeholder as its text. It is never an address. With the focus,
// the user may be about to type over an open page, so the visit goes on; without it, no page
// is open.
internal fun takeUrlBarText(
    rawText: String?,
    isFocused: Boolean,
    ignoreFocused: Boolean,
    isPlaceholder: Boolean = false,
): String? = when {
    isPlaceholder -> if (isFocused) null else NO_PAGE
    ignoreFocused && isFocused -> null
    else -> processExtractedText(rawText)
}
