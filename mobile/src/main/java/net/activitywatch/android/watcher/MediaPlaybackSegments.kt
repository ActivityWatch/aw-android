package net.activitywatch.android.watcher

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
    private val emit: (start: Instant, durationSeconds: Double, data: JSONObject) -> Unit,
) {
    private class Segment(val key: String, val data: JSONObject, val start: Instant)

    // Keyed by player (one media session), not by app: an app can run several sessions.
    private val open = HashMap<P, Segment>()
    private val lastStateKeys = HashMap<P, String>()

    /**
     * Records a playback observation for [player].
     *
     * Returns true when this observation is a change worth logging. When [emitInactive] is
     * false (snapshot read of an already-paused/stopped session on connect, reconnect, or
     * process restart), an inactive state is remembered for deduplication without emitting a
     * zero-duration transition event.
     */
    fun observe(
        player: P,
        key: String,
        data: JSONObject,
        playing: Boolean,
        now: Instant,
        emitInactive: Boolean = true,
    ): Boolean {
        val segment = open[player]
        if (playing) {
            if (segment != null && segment.key == key) {
                if (Duration.between(segment.start, now) >= MEDIA_SEGMENT_MAX_LENGTH) {
                    flush(segment, now)
                    open[player] = Segment(key, data, now)
                }
                return false
            }
            segment?.let { flush(it, now) }
            open[player] = Segment(key, data, now)
            lastStateKeys[player] = key
            return true
        }

        segment?.let { flush(it, now) }
        open.remove(player)
        if (lastStateKeys[player] == key) return false
        lastStateKeys[player] = key
        if (!emitInactive) return false
        // Pauses and stops have no duration; record the transition itself.
        emit(now, 0.0, data)
        return true
    }

    /**
     * Writes and forgets the player's open segment: its session went away, or it reported
     * something that isn't recognisable playback (no metadata, an unknown state).
     */
    fun end(player: P, now: Instant) {
        open.remove(player)?.let { flush(it, now) }
        lastStateKeys.remove(player)
    }

    // A user collection pause drops unfinished segments, including deduplication state.
    fun clear() {
        open.clear()
        lastStateKeys.clear()
    }

    /**
     * Drops remembered inactive state for players that are no longer in [activePlayers]
     * and have no open segment.
     */
    fun prune(activePlayers: Set<P>) {
        lastStateKeys.keys.removeAll { it !in activePlayers && it !in open }
    }

    /**
     * Flushes and closes all open playing segments (e.g. on listener disconnect), while
     * retaining [lastStateKeys] so unchanged inactive sessions are not re-emitted on reconnect.
     */
    fun endAll(now: Instant) {
        open.values.forEach { flush(it, now) }
        open.clear()
    }

    private fun flush(segment: Segment, end: Instant) {
        val millis = Duration.between(segment.start, end).toMillis()
        if (millis > 0) emit(segment.start, millis / 1000.0, segment.data)
    }
}
