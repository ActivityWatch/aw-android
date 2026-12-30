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

/** Sub-second IPC/rounding tolerance when verifying a candidate did not shrink below stored duration. */
private const val DURATION_SHRINK_TOLERANCE_MS = 500L

internal data class StoredSessionSpan(
    val packageName: String,
    val startTime: Long,
    val endTime: Long,
) {
    val durationMs: Long get() = endTime - startTime
}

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
    priorStoredSessions: List<StoredSessionSpan>? = null,
): List<AppSession> {
    if (storedStart == null || storedEnd == null) return sessions

    val storedDuration = maxOf(0L, storedEnd - storedStart)
    val matchIdx = if (storedPackage != null) {
        selectMatchingStoredSessionIndex(
            sessions = sessions,
            storedStart = storedStart,
            storedDuration = storedDuration,
            storedPackage = storedPackage,
            priorStoredSessions = priorStoredSessions,
        )
    } else {
        -1
    }

    val delta = if (matchIdx >= 0) sessions[matchIdx].startTime - storedStart else 0L
    val cutoffEnd = maxOf(0L, storedEnd + delta)

    val out = ArrayList<AppSession>(sessions.size)
    for ((idx, session) in sessions.withIndex()) {
        if (matchIdx >= 0 && idx < matchIdx) {
            // Appeared chronologically before the already-stored session inside the lookback window.
            continue
        }
        if (idx == matchIdx) {
            // Keep both storedStart and mergedEnd in the stored session's pre-shift clock frame
            // (storedStart + session.durationMs == session.endTime - delta). That avoids
            // inflating duration on forward shifts and prevents consecutive runs on a still-open
            // session from adding delta a second time when computing cutoffEnd = storedEnd + delta.
            val mergedEnd = maxOf(storedEnd, storedStart + session.durationMs)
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
        // Unmatched sessions finishing at or before Run 1's clock-adjusted cutoff belong to earlier runs.
        if (session.endTime <= cutoffEnd) continue

        val clampedStart = maxOf(session.startTime, cutoffEnd)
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

private fun selectMatchingStoredSessionIndex(
    sessions: List<AppSession>,
    storedStart: Long,
    storedDuration: Long,
    storedPackage: String,
    priorStoredSessions: List<StoredSessionSpan>?,
): Int {
    val queryStart = sessionQueryStartWithClockTolerance(storedStart)
    var bestIdx = -1
    var bestExactStart = -1
    var bestHistoryMismatches = Int.MAX_VALUE
    var bestHistoryMatches = -1
    var bestExactDuration = -1
    var bestAbsDelta = Long.MAX_VALUE

    for ((idx, candidate) in sessions.withIndex()) {
        if (candidate.packageName != storedPackage) continue
        val delta = candidate.startTime - storedStart
        val absDelta = abs(delta)
        if (absDelta > CLOCK_SHIFT_TOLERANCE_MS) continue
        if (candidate.durationMs + DURATION_SHRINK_TOLERANCE_MS < storedDuration) continue

        val exactStart = if (delta == 0L) 1 else 0
        val (historyMismatches, historyMatches) = if (priorStoredSessions != null) {
            scorePriorHistoryAlignment(
                preCandidateSessions = sessions.subList(0, idx),
                priorStoredSessions = priorStoredSessions,
                delta = delta,
                queryStart = queryStart,
            )
        } else {
            0 to 0
        }
        val exactDuration = if (abs(candidate.durationMs - storedDuration) <= 1L) 1 else 0

        val isBetter = when {
            bestIdx == -1 -> true
            exactStart != bestExactStart -> exactStart > bestExactStart
            historyMismatches != bestHistoryMismatches -> historyMismatches < bestHistoryMismatches
            historyMatches != bestHistoryMatches -> historyMatches > bestHistoryMatches
            exactDuration != bestExactDuration -> exactDuration > bestExactDuration
            absDelta != bestAbsDelta -> absDelta < bestAbsDelta
            else -> idx > bestIdx
        }
        if (isBetter) {
            bestIdx = idx
            bestExactStart = exactStart
            bestHistoryMismatches = historyMismatches
            bestHistoryMatches = historyMatches
            bestExactDuration = exactDuration
            bestAbsDelta = absDelta
        }
    }
    return bestIdx
}

private fun scorePriorHistoryAlignment(
    preCandidateSessions: List<AppSession>,
    priorStoredSessions: List<StoredSessionSpan>,
    delta: Long,
    queryStart: Long,
): Pair<Int, Int> {
    val expectedStored = priorStoredSessions.filter { it.startTime + delta >= queryStart }
    val usedStored = BooleanArray(expectedStored.size)
    var matched = 0
    for (pre in preCandidateSessions) {
        val matchPos = expectedStored.indices.firstOrNull { i ->
            !usedStored[i] &&
                expectedStored[i].packageName == pre.packageName &&
                abs((expectedStored[i].startTime + delta) - pre.startTime) <= 1L &&
                abs(expectedStored[i].durationMs - pre.durationMs) <= 1L
        }
        if (matchPos != null) {
            usedStored[matchPos] = true
            matched++
        }
    }
    val unexplainedPre = preCandidateSessions.size - matched
    val missingExpected = expectedStored.size - matched
    return (unexplainedPre + missingExpected) to matched
}
