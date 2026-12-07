package net.activitywatch.android.watcher

import net.activitywatch.android.data.AppSession
import net.activitywatch.android.parser.MIN_SESSION_DURATION
import kotlin.math.abs

/**
 * Maximum wall-clock step (NTP/NITZ) absorbed when resuming incremental session ingest.
 *
 * When Android corrects the system wall clock, `UsageStatsService` shifts persisted
 * `UsageEvents` timestamps by the clock delta while events already written to ActivityWatch's
 * datastore keep their pre-correction timestamps. Querying slightly before `storedStart` and
 * re-anchoring the stored session prevents:
 * - backward shifts from hiding an open session's `ACTIVITY_RESUMED` before `storedStart`
 *   (which otherwise drops the remainder of the active session), and
 * - forward shifts from re-inserting prior sessions or failing `heartbeat(pulsetime = 0)`
 *   merge on the last stored session.
 */
internal const val CLOCK_SHIFT_TOLERANCE_MS = 60_000L

/**
 * Sub-second forward NTP jitter bound for unlock deduplication. A real lock + keyguard +
 * unlock sequence takes well over 500 ms, whereas sub-second forward clock adjustments shift
 * the last stored `KEYGUARD_HIDDEN` timestamp just past `lastUnlock + 1`.
 */
internal const val UNLOCK_CLOCK_JITTER_MS = 500L

internal fun sessionQueryStartWithClockTolerance(storedStart: Long?): Long =
    if (storedStart != null) maxOf(0L, storedStart - CLOCK_SHIFT_TOLERANCE_MS) else 0L

internal fun filterClockShiftedUnlocks(unlockTimestamps: List<Long>, lastUnlockMs: Long?): List<Long> {
    if (lastUnlockMs == null) return unlockTimestamps
    return unlockTimestamps.filter { ts -> ts > lastUnlockMs + UNLOCK_CLOCK_JITTER_MS }
}

internal fun reconcileClockShiftedSessions(
    sessions: List<AppSession>,
    storedStart: Long?,
    storedEnd: Long?,
    storedPackage: String?,
): List<AppSession> {
    if (storedStart == null || storedEnd == null) return sessions

    val matchIdx = if (storedPackage != null) {
        sessions.indexOfFirst { s ->
            s.packageName == storedPackage && abs(s.startTime - storedStart) <= CLOCK_SHIFT_TOLERANCE_MS
        }
    } else {
        -1
    }

    val out = ArrayList<AppSession>(sessions.size)
    for ((idx, session) in sessions.withIndex()) {
        if (matchIdx >= 0 && idx < matchIdx) {
            // Appeared chronologically before the already-stored session inside the lookback window.
            continue
        }
        if (idx == matchIdx) {
            val delta = session.startTime - storedStart
            // If a forward clock shift moved an already-closed session without extending its
            // unshifted end past storedEnd, keep storedEnd so duration is not inflated by +delta.
            val unshiftedEnd = if (delta > 0) session.endTime - delta else session.endTime
            val mergedEnd = if (unshiftedEnd <= storedEnd && delta > 0) {
                storedEnd
            } else {
                maxOf(storedEnd, session.endTime)
            }
            if (mergedEnd - storedStart > MIN_SESSION_DURATION) {
                out.add(
                    session.copy(
                        startTime = storedStart,
                        endTime = mergedEnd,
                        durationMs = mergedEnd - storedStart,
                    )
                )
            }
            continue
        }
        // Unmatched sessions that already finished at or before storedEnd belong to earlier runs.
        if (session.endTime <= storedEnd) continue

        val clampedStart = maxOf(session.startTime, storedEnd)
        if (session.endTime - clampedStart > MIN_SESSION_DURATION) {
            out.add(
                if (clampedStart == session.startTime) {
                    session
                } else {
                    session.copy(
                        startTime = clampedStart,
                        durationMs = session.endTime - clampedStart,
                    )
                }
            )
        }
    }
    return out
}
