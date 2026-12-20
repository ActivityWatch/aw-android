package net.activitywatch.android.watcher

import android.os.SystemClock
import org.json.JSONObject
import org.threeten.bp.Duration
import org.threeten.bp.Instant

// Longest stretch of playback held in memory before it is written. Bounds how much is
// lost if the process dies mid-track, and how stale the bucket is during a long episode.
internal val MEDIA_SEGMENT_MAX_LENGTH: Duration = Duration.ofMinutes(5)

/**
 * Turns per-player playback observations into discrete events.
 *
 * Playback used to be sent as heartbeats, but the server only merges a heartbeat into the
 * newest event in the bucket. With two players active, their heartbeats alternated, never
 * merged, and every poll inserted new zero-duration events. Instead each player's playing
 * time is tracked as an open segment with a known start and written once, with its real
 * duration, when the track or state changes, the session ends, or the segment reaches
 * [MEDIA_SEGMENT_MAX_LENGTH].
 *
 * Not thread-safe; callers serialize access.
 */
internal class MediaPlaybackSegments<P>(
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val emit: (start: Instant, durationSeconds: Double, data: JSONObject) -> Unit,
) {
    private class Segment(
        val key: String, val data: JSONObject, val start: Instant, val elapsedStart: Long
    )

    // Keyed by player (one media session), not by app: an app can run several sessions.
    private val open = HashMap<P, Segment>()
    private val lastStateKeys = HashMap<P, String>()

    /** Returns true when this observation is a change worth logging. */
    fun observe(player: P, key: String, data: JSONObject, playing: Boolean, now: Instant): Boolean {
        val elapsed = elapsedRealtime()
        val segment = open[player]
        if (playing) {
            if (segment != null && segment.key == key) {
                if (elapsed - segment.elapsedStart >= MEDIA_SEGMENT_MAX_LENGTH.toMillis()) {
                    flush(segment, elapsed)
                    // Keep the event timeline contiguous even when wall time steps.
                    val nextStart = segment.start.plusMillis(elapsed - segment.elapsedStart)
                    open[player] = Segment(key, data, nextStart, elapsed)
                }
                return false
            }
            segment?.let { flush(it, elapsed) }
            val start = segment?.let { it.start.plusMillis(elapsed - it.elapsedStart) } ?: now
            open[player] = Segment(key, data, start, elapsed)
            lastStateKeys[player] = key
            return true
        }

        segment?.let { flush(it, elapsed) }
        open.remove(player)
        if (lastStateKeys[player] == key) return false
        lastStateKeys[player] = key
        // Pauses and stops have no duration; record the transition itself.
        emit(now, 0.0, data)
        return true
    }

    /**
     * Writes and forgets the player's open segment: its session went away, or it reported
     * something that isn't recognisable playback (no metadata, an unknown state).
     */
    @Suppress("UNUSED_PARAMETER") // Preserve callers that supply the observation's wall time.
    fun end(player: P, now: Instant) {
        val elapsed = elapsedRealtime()
        open.remove(player)?.let { flush(it, elapsed) }
        lastStateKeys.remove(player)
    }

    @Suppress("UNUSED_PARAMETER")
    fun endAll(now: Instant) {
        val elapsed = elapsedRealtime()
        open.values.forEach { flush(it, elapsed) }
        open.clear()
        lastStateKeys.clear()
    }

    private fun flush(segment: Segment, elapsed: Long) {
        val millis = elapsed - segment.elapsedStart
        if (millis > 0) emit(segment.start, millis / 1000.0, segment.data)
    }
}
