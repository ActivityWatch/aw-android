package net.activitywatch.android.watcher

import net.activitywatch.android.data.AppSession
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionClockSkewTest {
    private fun session(pkg: String, start: Long, end: Long) = AppSession(
        packageName = pkg,
        appName = pkg,
        className = "",
        startTime = start,
        endTime = end,
    )

    @Test
    fun `backward clock shift preserves and extends open session anchored at storedStart`() {
        // Stored open session [100_000, 400_000] for YouTube. NTP shifts clock back by 100ms,
        // moving ACTIVITY_RESUMED to 99_900 while user watches until 900_000.
        val reconciled = reconcileClockShiftedSessions(
            sessions = listOf(
                session("chat", 50_000L, 90_000L),
                session("youtube", 99_900L, 900_000L),
            ),
            storedStart = 100_000L,
            storedEnd = 400_000L,
            storedPackage = "youtube",
        )

        assertEquals(listOf(session("youtube", 100_000L, 900_000L)), reconciled)
    }

    @Test
    fun `backward clock shift on an already closed session does not invent extra usage`() {
        // Stored closed 2s session [100_000, 102_000]. Clock shifts back 5s -> [95_000, 97_000].
        val reconciled = reconcileClockShiftedSessions(
            sessions = listOf(session("notes", 95_000L, 97_000L)),
            storedStart = 100_000L,
            storedEnd = 102_000L,
            storedPackage = "notes",
        )

        assertEquals(listOf(session("notes", 100_000L, 102_000L)), reconciled)
    }

    @Test
    fun `forward clock shift drops prior closed sessions and re-anchors stored session without inflation`() {
        // Stored closed 2s session [100_000, 102_000] for notes; prior chat [90_000, 98_000].
        // Clock shifts forward +5s -> chat [95_000, 103_000], notes [105_000, 107_000], plus new mail.
        val reconciled = reconcileClockShiftedSessions(
            sessions = listOf(
                session("chat", 95_000L, 103_000L),
                session("notes", 105_000L, 107_000L),
                session("mail", 120_000L, 150_000L),
            ),
            storedStart = 100_000L,
            storedEnd = 102_000L,
            storedPackage = "notes",
        )

        assertEquals(
            listOf(
                session("notes", 100_000L, 102_000L),
                session("mail", 120_000L, 150_000L),
            ),
            reconciled,
        )
    }

    @Test
    fun `sub-second forward clock jitter on unlock does not duplicate stored unlock`() {
        assertEquals(
            listOf(102_000L),
            filterClockShiftedUnlocks(listOf(100_150L, 102_000L), lastUnlockMs = 100_000L),
        )
    }
}
