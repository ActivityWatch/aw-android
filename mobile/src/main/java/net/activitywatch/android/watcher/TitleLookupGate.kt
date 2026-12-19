package net.activitywatch.android.watcher

import android.os.SystemClock

// Minimum time between page-title lookups while the current page's title is unknown, and
// once it has been found (so in-page title changes are still picked up).
internal const val TITLE_LOOKUP_MS = 500L
internal const val TITLE_RECHECK_MS = 5_000L

// WebView title lookups walk the accessibility tree (up to MAX_TRAVERSAL_NODES binder calls
// on the service's main thread), and content-change events arrive up to every 100ms while a
// page is open. This decides when a lookup may run.
internal class TitleLookupGate(
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private var lastLookup: Long? = null

    /**
     * Remaining wait in milliseconds without recording a lookup, so callers can skip
     * fetching accessibility roots over Binder while throttled.
     */
    fun remainingDelay(hasTitle: Boolean): Long {
        val current = now()
        val interval = if (hasTitle) TITLE_RECHECK_MS else TITLE_LOOKUP_MS
        val wait = lastLookup?.let { interval - (current - it) } ?: 0L
        return wait.coerceAtLeast(0L)
    }

    /**
     * Milliseconds to wait before the next lookup: 0 means look up now (and the lookup is
     * recorded). Firefox follows the same throttling as other browsers now that its
     * page title can be read from the active window root.
     */
    @Suppress("UNUSED_PARAMETER") // Keep the scheduling call sites' browser identity explicit.
    fun delayBeforeLookup(browser: String, hasTitle: Boolean): Long? {
        val current = now()
        val interval = if (hasTitle) TITLE_RECHECK_MS else TITLE_LOOKUP_MS
        val wait = lastLookup?.let { interval - (current - it) } ?: 0L
        if (wait > 0) return wait
        lastLookup = current
        return 0L
    }

    companion object {
        const val FIREFOX_PACKAGE = "org.mozilla.firefox"
    }
}

/**
 * Whether a pending follow-up lookup already covers a new one for [browser] due at [dueAt]:
 * only when it is for the same browser and runs no later.
 */
internal fun keepPendingTitleFollowUp(
    pendingBrowser: String,
    pendingDueAt: Long,
    browser: String,
    dueAt: Long,
): Boolean = pendingBrowser == browser && pendingDueAt <= dueAt
