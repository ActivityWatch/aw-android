package net.activitywatch.android.watcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.threeten.bp.Duration
import org.threeten.bp.Instant

class BrowserSessionTrackerTest {

    // A clock we can advance/rewind by hand so duration math is deterministic and we can
    // reproduce a backward clock step (NTP sync, manual change) without waiting on real time.
    private class FakeClock(private var instant: Instant) {
        private var elapsedMillis = 0L
        fun advanceSeconds(seconds: Long) {
            instant = instant.plusSeconds(seconds)
            elapsedMillis += seconds * 1000
        }
        fun rewindSeconds(seconds: Long) { instant = instant.minusSeconds(seconds) }
        fun now(): Instant = instant
        fun elapsed(): Long = elapsedMillis
    }

    @Test
    fun `first url does not emit a completed session`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)

        val completed = tracker.handleUrl("example.com", "chrome")

        assertNull(completed)
    }

    @Test
    fun `same url and browser does not emit a completed session`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)

        tracker.handleUrl("example.com", "chrome")
        val completed = tracker.handleUrl("example.com", "chrome")

        assertNull(completed)
    }

    @Test
    fun `url change emits the previous url as a completed session with correct duration`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)

        tracker.handleUrl("example.com", "chrome")
        clock.advanceSeconds(30)
        val completed = tracker.handleUrl("example.org", "chrome")

        checkNotNull(completed)
        assertEquals("example.com", completed.url)
        assertEquals("chrome", completed.browser)
        assertEquals(Instant.ofEpochSecond(1000), completed.start)
        assertEquals(30L, completed.duration.seconds)
    }

    @Test
    fun `browser change alone (same url) also ends the session`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)

        tracker.handleUrl("example.com", "chrome")
        clock.advanceSeconds(5)
        val completed = tracker.handleUrl("example.com", "firefox")

        checkNotNull(completed)
        assertEquals("chrome", completed.browser)
    }

    @Test
    fun `unavailable url ends the previous browser session`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)
        tracker.handleUrl("example.com", "chrome")
        clock.advanceSeconds(5)

        val completed = tracker.handleUrl(null, null)

        checkNotNull(completed)
        assertEquals("example.com", completed.url)
        assertEquals("chrome", completed.browser)
        assertEquals(5L, completed.duration.seconds)
        assertNull(tracker.currentBrowser)

        clock.advanceSeconds(30)
        assertNull(tracker.handleUrl("example.org", "com.brave.browser"))
        clock.advanceSeconds(10)
        val braveSession = checkNotNull(tracker.handleUrl(null, null))
        assertEquals("com.brave.browser", braveSession.browser)
        assertEquals(Instant.ofEpochSecond(1035), braveSession.start)
        assertEquals(10L, braveSession.duration.seconds)
    }

    @Test
    fun `title set before the url changes is attached to the completed session`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)

        tracker.handleUrl("example.com", "chrome")
        tracker.handleWindowTitle("Example Domain")
        val completed = tracker.handleUrl("example.org", "chrome")

        checkNotNull(completed)
        assertEquals("Example Domain", completed.title)
    }

    @Test
    fun `missing title defaults to empty string`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)

        tracker.handleUrl("example.com", "chrome")
        val completed = tracker.handleUrl("example.org", "chrome")

        checkNotNull(completed)
        assertEquals("", completed.title)
    }

    @Test
    fun `title does not carry over into the next session`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)

        tracker.handleUrl("example.com", "chrome")
        tracker.handleWindowTitle("Example Domain")
        tracker.handleUrl("example.org", "chrome")

        // The title for the new page hasn't arrived yet - should not leak the old title.
        val completed = tracker.handleUrl("example.net", "chrome")

        checkNotNull(completed)
        assertEquals("", completed.title)
    }

    @Test
    fun `handleWindowTitle reports whether the title actually changed`() {
        val tracker = BrowserSessionTracker()

        assertEquals(true, tracker.handleWindowTitle("Example Domain"))
        assertEquals(false, tracker.handleWindowTitle("Example Domain"))
        assertEquals(true, tracker.handleWindowTitle("Something else"))
    }

    @Test
    fun `wall clock step without elapsed time does not create duration`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)

        tracker.handleUrl("example.com", "chrome")
        clock.rewindSeconds(60) // simulate NTP sync stepping the clock backward
        val completed = tracker.handleUrl("example.org", "chrome")

        checkNotNull(completed)
        assertEquals(0L, completed.duration.seconds)
    }

    @Test
    fun `completed session keeps sub-second duration for the heartbeat`() {
        val session = CompletedBrowserSession(
            url = "example.com",
            browser = "chrome",
            title = "",
            start = Instant.ofEpochSecond(1000),
            duration = Duration.ofMillis(1900),
        )

        // A 1.9 s visit must not be stored as 1 s, nor a 0.8 s visit as 0 s.
        assertEquals(1.9, session.durationSeconds, 1e-9)
        assertEquals(0.8, session.copy(duration = Duration.ofMillis(800)).durationSeconds, 1e-9)
    }

    @Test
    fun `checkpoint writes the time already spent on an open visit`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)
        tracker.handleUrl("example.com", "chrome")
        tracker.handleWindowTitle("Example Domain")
        clock.advanceSeconds(600)

        val segment = checkNotNull(tracker.checkpoint())

        assertEquals("example.com", segment.url)
        assertEquals("chrome", segment.browser)
        assertEquals("Example Domain", segment.title)
        assertEquals(Instant.ofEpochSecond(1000), segment.start)
        assertEquals(600L, segment.duration.seconds)
        // The visit stays open.
        assertEquals("chrome", tracker.currentBrowser)
    }

    @Test
    fun `segments after a checkpoint cover the visit exactly once`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)
        tracker.handleUrl("example.com", "chrome")
        clock.advanceSeconds(600)
        val first = checkNotNull(tracker.checkpoint())
        clock.advanceSeconds(90)

        val rest = checkNotNull(tracker.handleUrl("example.org", "chrome"))

        assertEquals(first.start.plus(first.duration), rest.start)
        assertEquals(90L, rest.duration.seconds)
        assertEquals("example.com", rest.url)
    }

    @Test
    fun `checkpoint before the segment length writes nothing`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)
        tracker.handleUrl("example.com", "chrome")
        clock.advanceSeconds(BROWSER_SEGMENT_MAX_LENGTH.seconds - 1)

        assertNull(tracker.checkpoint())

        clock.advanceSeconds(1)
        val segment = checkNotNull(tracker.checkpoint())
        assertEquals(BROWSER_SEGMENT_MAX_LENGTH, segment.duration)
    }

    @Test
    fun `title that arrives after a checkpoint is only on later segments`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)
        tracker.handleUrl("example.com", "chrome")
        clock.advanceSeconds(600)
        assertEquals("", checkNotNull(tracker.checkpoint()).title)

        tracker.handleWindowTitle("Example Domain")
        clock.advanceSeconds(600)

        assertEquals("Example Domain", checkNotNull(tracker.checkpoint()).title)
    }

    @Test
    fun `checkpoint without an open visit writes nothing`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)
        clock.advanceSeconds(600)
        assertNull(tracker.checkpoint())

        tracker.handleUrl("example.com", "chrome")
        tracker.handleUrl(null, null)
        clock.advanceSeconds(600)
        assertNull(tracker.checkpoint())
    }

    @Test
    fun `checkpoint resumes one segment after a backward clock step`() {
        val clock = FakeClock(Instant.ofEpochSecond(1000))
        val tracker = BrowserSessionTracker(clock::elapsed, clock::now)
        tracker.handleUrl("example.com", "chrome")
        clock.rewindSeconds(3600)

        assertNull(tracker.checkpoint())
        // Checkpointing resumes one segment after the step, not after the step plus a segment.
        clock.advanceSeconds(BROWSER_SEGMENT_MAX_LENGTH.seconds)
        val segment = checkNotNull(tracker.checkpoint())
        assertEquals(BROWSER_SEGMENT_MAX_LENGTH, segment.duration)
        assertEquals(Instant.ofEpochSecond(1000), segment.start)
        // Observe wall time through the next real visit, rather than only checkpoint().
        tracker.handleUrl("example.org", "chrome")
        clock.advanceSeconds(10)
        val next = checkNotNull(tracker.handleUrl(null, null))
        assertEquals(Instant.ofEpochSecond(1000 - 3600 + BROWSER_SEGMENT_MAX_LENGTH.seconds), next.start)
        assertEquals(Duration.ofSeconds(10), next.duration)
    }
}
