package net.activitywatch.android.watcher

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.threeten.bp.Instant

class SegmentClockStepTest {
    private data class Emitted(val start: Instant, val seconds: Double)

    @Test
    fun mediaClockStepsPreserveElapsedPlaybackAndContiguousChunks() {
        for (step in listOf(-3600L, 18000L)) {
            var elapsed = 0L
            val emitted = mutableListOf<Emitted>()
            val segments = MediaPlaybackSegments<String>({ elapsed }) { start, seconds, _ ->
                emitted += Emitted(start, seconds)
            }
            val start = Instant.ofEpochSecond(1000)
            val data = JSONObject().put("title", "song")
            segments.observe("player", "song", data, true, start)
            elapsed = 20000
            segments.observe("player", "song", data, true, start.plusSeconds(step + 20))
            assertEquals(emptyList<Emitted>(), emitted)
            elapsed = 300000
            segments.observe("player", "song", data, true, start.plusSeconds(step + 300))
            elapsed = 320000
            segments.end("player", start.plusSeconds(step + 320))
            assertEquals(listOf(Emitted(start, 300.0), Emitted(start.plusSeconds(300), 20.0)), emitted)
        }
    }

    @Test
    fun browserClockStepsPreserveElapsedVisitAndContiguousCheckpoints() {
        for (step in listOf(-3600L, 18000L)) {
            val start = Instant.ofEpochSecond(1000)
            var wall = start
            var elapsed = 0L
            val tracker = BrowserSessionTracker({ elapsed }, { wall })
            tracker.handleUrl("example.com", "chrome")
            wall = start.plusSeconds(step + 20)
            elapsed = 20000
            assertNull(tracker.checkpoint())
            elapsed = 300000
            val checkpoint = tracker.checkpoint()!!
            assertEquals(start, checkpoint.start)
            assertEquals(300.0, checkpoint.durationSeconds, 0.0)
            elapsed = 320000
            wall = start.plusSeconds(step + 320)
            val completed = tracker.handleUrl("example.org", "chrome")!!
            assertEquals(start.plusSeconds(300), completed.start)
            assertEquals(20.0, completed.durationSeconds, 0.0)
            elapsed = 330000
            val next = tracker.handleUrl(null, null)!!
            assertEquals(wall, next.start)
            assertEquals(10.0, next.durationSeconds, 0.0)
        }
    }

    @Test
    fun browserChangeReanchorsTheSameUrlToWallTime() {
        val start = Instant.ofEpochSecond(1000)
        var wall = start
        var elapsed = 0L
        val tracker = BrowserSessionTracker({ elapsed }, { wall })
        tracker.handleUrl("example.com", "chrome")
        elapsed = 20000
        wall = start.plusSeconds(18020)
        assertEquals(20.0, tracker.handleUrl("example.com", "firefox")!!.durationSeconds, 0.0)
        elapsed = 30000
        val next = tracker.handleUrl(null, null)!!
        assertEquals(wall, next.start)
        assertEquals(10.0, next.durationSeconds, 0.0)
    }

    @Test
    fun mediaEndAllAndTrackChangesUseMonotonicDuration() {
        var elapsed = 0L
        val emitted = mutableListOf<Emitted>()
        val segments = MediaPlaybackSegments<String>({ elapsed }) { start, seconds, _ ->
            emitted += Emitted(start, seconds)
        }
        val start = Instant.ofEpochSecond(1000)
        val data = JSONObject().put("title", "song")
        segments.observe("player", "first", data, true, start)
        elapsed = 20000
        segments.observe("player", "second", data, true, start.minusSeconds(3600))
        elapsed = 30000
        segments.endAll(start.plusSeconds(18000))
        assertEquals(listOf(Emitted(start, 20.0), Emitted(start.minusSeconds(3600), 10.0)), emitted)
    }
}
