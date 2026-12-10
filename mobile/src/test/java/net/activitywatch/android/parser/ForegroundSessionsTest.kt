package net.activitywatch.android.parser

import android.app.usage.UsageEvents
import net.activitywatch.android.data.UsageEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundSessionsTest {
    private val hour = 60 * 60 * 1000L

    private fun event(type: Int, time: Long, pkg: String = "") = UsageEvent(type, time, pkg, "")

    private fun parse(vararg events: UsageEvent) =
        parseForegroundSessions(events.toList()) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }

    @Test
    fun keepsSessionLongerThanFourHours() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "maps"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 5 * hour, "maps"),
        )
        assertEquals(listOf(Triple("maps", 0L, 5 * hour)), sessions)
    }

    @Test
    fun screenOffEndsSessionWhosePauseNeverArrives() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "reader"),
            event(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 10 * 60 * 1000L),
            // Next morning: a different app resumes with no PAUSE recorded for "reader".
            event(UsageEvents.Event.ACTIVITY_RESUMED, 9 * hour, "mail"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 9 * hour + 60_000L, "mail"),
        )
        assertEquals(
            listOf(
                Triple("reader", 0L, 10 * 60 * 1000L),
                Triple("mail", 9 * hour, 9 * hour + 60_000L),
            ),
            sessions,
        )
    }

    @Test
    fun screenOffBeforeNowLeavesNoOpenSessionToEmit() {
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "reader"),
                event(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 10 * 60 * 1000L),
            ),
            openSessionEnd = 5 * hour,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(listOf(Triple("reader", 0L, 10 * 60 * 1000L)), sessions)
    }

    @Test
    fun sameAppResumingAgainKeepsTheOriginalStart() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 30_000L, "chat"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 60_000L, "chat"),
        )
        assertEquals(listOf(Triple("chat", 0L, 60_000L)), sessions)
    }

    @Test
    fun anotherAppResumingEndsTheSessionWithoutAPause() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 60_000L, "mail"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 90_000L, "mail"),
            // chat's PAUSE arrives late; it must not end or extend anything.
            event(UsageEvents.Event.ACTIVITY_PAUSED, 95_000L, "chat"),
        )
        assertEquals(
            listOf(Triple("chat", 0L, 60_000L), Triple("mail", 60_000L, 90_000L)),
            sessions,
        )
    }

    @Test
    fun stalePauseFromAnotherAppDoesNotEndTheSession() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "mail"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 60_000L, "chat"),
        )
        assertEquals(listOf(Triple("chat", 0L, 60_000L)), sessions)
    }

    @Test
    fun trailingOpenSessionIsNotEmitted() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 60_000L, "chat"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 70_000L, "mail"),
        )
        assertEquals(listOf(Triple("chat", 0L, 60_000L)), sessions)
    }

    @Test
    fun earlierActivityPausingAfterSameAppResumedAgainKeepsTheSessionOpen() {
        fun activity(type: Int, time: Long, cls: String) = UsageEvent(type, time, "chat", cls)
        val sessions = parse(
            activity(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat.Main"),
            // The next activity resumes before the previous one has paused.
            activity(UsageEvents.Event.ACTIVITY_RESUMED, 30_000L, "chat.Conversation"),
            activity(UsageEvents.Event.ACTIVITY_PAUSED, 30_200L, "chat.Main"),
            activity(UsageEvents.Event.ACTIVITY_PAUSED, 10 * 60_000L, "chat.Conversation"),
        )
        assertEquals(listOf(Triple("chat", 0L, 10 * 60_000L)), sessions)
    }

    @Test
    fun missingPauseOfEarlierActivityIsBoundedByTheNextAppResuming() {
        fun activity(type: Int, time: Long, pkg: String, cls: String) = UsageEvent(type, time, pkg, cls)
        val sessions = parse(
            activity(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
            activity(UsageEvents.Event.ACTIVITY_RESUMED, 30_000L, "chat", "chat.Conversation"),
            // chat.Main's PAUSE never arrives, so its entry stays after Conversation pauses.
            activity(UsageEvents.Event.ACTIVITY_PAUSED, 10 * 60_000L, "chat", "chat.Conversation"),
            activity(UsageEvents.Event.ACTIVITY_RESUMED, 10 * 60_000L + 500L, "launcher", "launcher.Home"),
            activity(UsageEvents.Event.ACTIVITY_PAUSED, 11 * 60_000L, "launcher", "launcher.Home"),
        )
        assertEquals(
            listOf(
                Triple("chat", 0L, 10 * 60_000L + 500L),
                Triple("launcher", 10 * 60_000L + 500L, 11 * 60_000L),
            ),
            sessions,
        )
    }

    @Test
    fun twoInstancesOfOneClassShareAnEntrySoTheFirstPauseEndsTheSession() {
        // Known limit: UsageEvents has no per-instance id, so two windows of the same
        // activity class are one entry. Pinned so a change to this is deliberate.
        fun activity(type: Int, time: Long) = UsageEvent(type, time, "chat", "chat.Main")
        val sessions = parse(
            activity(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            activity(UsageEvents.Event.ACTIVITY_RESUMED, 10_000L),
            activity(UsageEvents.Event.ACTIVITY_PAUSED, 60_000L),
            activity(UsageEvents.Event.ACTIVITY_PAUSED, 120_000L),
        )
        assertEquals(listOf(Triple("chat", 0L, 60_000L)), sessions)
    }

    @Test
    fun deviceStartupDiscardsUnclosedPreCrashSessionInsteadOfCreditingOfflineTime() {
        // After a crash/battery drain, Android back-dates DEVICE_SHUTDOWN to its last save
        // (before openStart) or omits it on API 26-28. The overnight gap before DEVICE_STARTUP
        // must not be credited to the app that was open before the crash.
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "reader"),
                event(UsageEvents.Event.DEVICE_STARTUP, 8 * hour),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 8 * hour + 5_000L, "launcher"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 8 * hour + 65_000L, "launcher"),
            ),
            openSessionEnd = 8 * hour + 120_000L,
            storedSessionStart = 0L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(Triple("launcher", 8 * hour + 5_000L, 8 * hour + 65_000L)),
            sessions,
        )
    }

    @Test
    fun orderlyShutdownBeforeStartupKeepsPreShutdownSession() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "reader"),
            event(UsageEvents.Event.DEVICE_SHUTDOWN, 10 * 60_000L),
            event(UsageEvents.Event.DEVICE_STARTUP, 8 * hour),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 8 * hour + 5_000L, "launcher"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 8 * hour + 65_000L, "launcher"),
        )
        assertEquals(
            listOf(
                Triple("reader", 0L, 10 * 60_000L),
                Triple("launcher", 8 * hour + 5_000L, 8 * hour + 65_000L),
            ),
            sessions,
        )
    }
}
