package net.activitywatch.android.watcher

import android.os.SystemClock
import org.threeten.bp.Duration
import org.threeten.bp.Instant

// Longest stretch of an open visit held only in memory. Bounds what is lost when the
// process dies without onDestroy (app update, force-stop, crash; aw-android#429).
internal val BROWSER_SEGMENT_MAX_LENGTH: Duration = Duration.ofMinutes(5)

internal data class CompletedBrowserSession(
    val url: String,
    val browser: String,
    val title: String,
    val start: Instant,
    val duration: Duration
) {
    // Seconds passed to the heartbeat.
    val durationSeconds: Double get() = duration.toMillis() / 1000.0
}

// Pure session/state-machine logic extracted out of WebWatcher so it can be unit-tested
// (mobile/src/test) without an AccessibilityService or device/emulator.
internal class BrowserSessionTracker(
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val now: () -> Instant = { Instant.ofEpochMilli(System.currentTimeMillis()) }
) {
    private var lastUrlTimestamp: Instant? = null
    private var lastUrlElapsed: Long = 0
    private var lastUrl: String? = null
    private var lastBrowser: String? = null
    private var lastWindowTitle: String? = null

    // The browser of the session in progress, if any.
    val currentBrowser: String? get() = lastBrowser

    // Whether the current page's title has been seen since the url last changed.
    val hasTitle: Boolean get() = lastWindowTitle != null

    // Returns the just-completed session (previous url/browser/title) when the url or
    // browser changes, so the caller can log it. We wait for the url to change before
    // logging so we have a chance to receive the page title, which often only arrives
    // after the page loads and/or the user interacts with it.
    fun handleUrl(newUrl: String?, newBrowser: String?): CompletedBrowserSession? {
        if (newUrl == lastUrl && newBrowser == lastBrowser) return null

        val elapsed = elapsedRealtime()
        val duration = Duration.ofMillis((elapsed - lastUrlElapsed).coerceAtLeast(0))
        val completed = lastUrl?.let { url ->
            lastBrowser?.let { browser ->
                val start = lastUrlTimestamp!!
                CompletedBrowserSession(
                    url = url,
                    browser = browser,
                    title = lastWindowTitle ?: "",
                    start = start,
                    duration = duration
                )
            }
        }

        // An uninterrupted browser visit keeps one timeline across clock corrections.
        lastUrlTimestamp = completed?.let { it.start.plus(it.duration) } ?: now()
        lastUrlElapsed = elapsed
        lastUrl = newUrl
        lastBrowser = newBrowser
        lastWindowTitle = null
        return completed
    }

    // Returns the open visit's time since its last write once it reaches
    // BROWSER_SEGMENT_MAX_LENGTH, and starts the next segment from now; the visit stays
    // open. Advancing the start keeps segments contiguous, so a title that arrives later
    // goes on the later segments without overlapping the earlier ones, and identical
    // segments merge on the server.
    fun checkpoint(): CompletedBrowserSession? {
        val url = lastUrl ?: return null
        val browser = lastBrowser ?: return null
        val start = lastUrlTimestamp ?: return null
        val elapsed = elapsedRealtime()
        val duration = Duration.ofMillis((elapsed - lastUrlElapsed).coerceAtLeast(0))
        if (duration < BROWSER_SEGMENT_MAX_LENGTH) return null
        lastUrlTimestamp = start.plus(duration)
        lastUrlElapsed = elapsed
        return CompletedBrowserSession(url, browser, lastWindowTitle ?: "", start, duration)
    }

    // Returns true when the title actually changed (so the caller can log it).
    fun handleWindowTitle(newWindowTitle: String): Boolean {
        if (newWindowTitle == lastWindowTitle) return false
        lastWindowTitle = newWindowTitle
        return true
    }
}
