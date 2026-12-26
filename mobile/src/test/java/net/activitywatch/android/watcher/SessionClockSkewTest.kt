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
        // moving ACTIVITY_RESUMED to 99_900 while user watches until 900_000 (duration 800_100ms).
        val reconciled = reconcileClockShiftedSessions(
            sessions = listOf(
                session("chat", 50_000L, 90_000L),
                session("youtube", 99_900L, 900_000L),
            ),
            storedStart = 100_000L,
            storedEnd = 400_000L,
            storedPackage = "youtube",
        )

        assertEquals(listOf(session("youtube", 100_000L, 900_100L)), reconciled)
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
    fun `forward clock shift with repeated visits to same package matches stored visit instead of earlier visit`() {
        // Earlier notes [90_000, 98_000] and stored notes [100_000, 102_000] become
        // [95_000, 103_000] and [105_000, 107_000] after a +5s forward shift.
        val reconciled = reconcileClockShiftedSessions(
            sessions = listOf(
                session("notes", 95_000L, 103_000L),
                session("notes", 105_000L, 107_000L),
            ),
            storedStart = 100_000L,
            storedEnd = 102_000L,
            storedPackage = "notes",
        )

        assertEquals(listOf(session("notes", 100_000L, 102_000L)), reconciled)
    }

    @Test
    fun `prior stored session history disambiguates same-package visits even when stored visit stayed open`() {
        // Earlier closed notes [90_000, 92_000] + chat [92_000, 100_000] + stored open notes [100_000, 102_000].
        // Clock shifts +6s (so earlier notes at 96_000 is closer to 100_000 than 106_000 is!) while
        // the open notes session continues until 120_000 (14s total duration -> [100_000, 114_000]).
        val reconciled = reconcileClockShiftedSessions(
            sessions = listOf(
                session("notes", 96_000L, 98_000L),
                session("chat", 98_000L, 106_000L),
                session("notes", 106_000L, 120_000L),
            ),
            storedStart = 100_000L,
            storedEnd = 102_000L,
            storedPackage = "notes",
            priorStoredSessions = listOf(
                StoredSessionSpan("notes", 90_000L, 92_000L),
                StoredSessionSpan("chat", 92_000L, 100_000L),
            ),
        )

        assertEquals(listOf(session("notes", 100_000L, 114_000L)), reconciled)
    }

    @Test
    fun `backward clock shift preserves new visits before and across pre-shift storedEnd`() {
        // Stored open youtube [100_000, 400_000]. After a 5s backward correction (cutoff -> 395_000),
        // user watches youtube 1s longer until 396_000, then switches to mail [396_000, 399_000]
        // and browser [399_000, 405_000]. Neither new visit may be discarded or shortened.
        val reconciled = reconcileClockShiftedSessions(
            sessions = listOf(
                session("youtube", 95_000L, 396_000L),
                session("mail", 396_000L, 399_000L),
                session("browser", 399_000L, 405_000L),
            ),
            storedStart = 100_000L,
            storedEnd = 400_000L,
            storedPackage = "youtube",
        )

        assertEquals(
            listOf(
                session("youtube", 100_000L, 401_000L),
                session("mail", 396_000L, 399_000L),
                session("browser", 399_000L, 405_000L),
            ),
            reconciled,
        )
    }

    @Test
    fun `consecutive runs after a single forward shift do not double-apply delta and drop later visits`() {
        // Run 1 stored open notes [100_000, 102_000]. Clock shifts +5s once.
        // Run 2 observes open notes [105_000, 120_000] (15s actual usage -> stored [100_000, 115_000]).
        val run2 = reconcileClockShiftedSessions(
            sessions = listOf(session("notes", 105_000L, 120_000L)),
            storedStart = 100_000L,
            storedEnd = 102_000L,
            storedPackage = "notes",
        )
        assertEquals(listOf(session("notes", 100_000L, 115_000L)), run2)

        // Run 3 (no further clock shift): notes closes at 124_600 and mail runs [124_600, 126_000] (1.4s).
        // Using Run 2's stored [100_000, 115_000], cutoffEnd must be 120_000 (not 125_000),
        // preserving mail's full 1.4s visit instead of trimming it below MIN_SESSION_DURATION.
        val storedAfterRun2 = run2.single()
        val run3 = reconcileClockShiftedSessions(
            sessions = listOf(
                session("notes", 105_000L, 124_600L),
                session("mail", 124_600L, 126_000L),
            ),
            storedStart = storedAfterRun2.startTime,
            storedEnd = storedAfterRun2.endTime,
            storedPackage = storedAfterRun2.packageName,
        )

        assertEquals(
            listOf(
                session("notes", 100_000L, 119_600L),
                session("mail", 124_600L, 126_000L),
            ),
            run3,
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
