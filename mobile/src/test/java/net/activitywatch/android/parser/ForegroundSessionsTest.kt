package net.activitywatch.android.parser

import android.app.usage.UsageEvents
import net.activitywatch.android.data.UsageEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundSessionsTest {
    private val hour = 60 * 60 * 1000L

    private fun event(type: Int, time: Long, pkg: String = "", cls: String = "") = UsageEvent(type, time, pkg, cls)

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
    fun ingestToNowOvercountsWhenWorkProfileOmitsPause() {
        // ActivityWatch/aw-android#475: work-profile UsageEvents omit ACTIVITY_PAUSED
        // when the user leaves for a personal-profile app. Incremental ingest used
        // to extend that session to "now" until the screen turned off.
        val sessions = parseForegroundSessions(
            listOf(event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk")),
            openSessionEnd = hour,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(listOf(Triple("vk", 0L, hour)), sessions)
    }

    @Test
    fun hiddenPackageGetsASyntheticPauseAtLastVisible() {
        val events = closeAbandonedForegroundIfHidden(
            listOf(event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk")),
            now = hour,
            lastVisibleAt = { 60_000L },
        )
        assertEquals(
            listOf(
                Triple("vk", 0L, 60_000L),
            ),
            parseForegroundSessions(events, openSessionEnd = hour) { it }
                .map { Triple(it.packageName, it.startTime, it.endTime) },
        )
    }

    @Test
    fun stillVisiblePackageIsNotClosedEarly() {
        val events = closeAbandonedForegroundIfHidden(
            listOf(event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk")),
            now = hour,
            lastVisibleAt = { 0L },
        )
        assertEquals(
            listOf(Triple("vk", 0L, hour)),
            parseForegroundSessions(events, openSessionEnd = hour) { it }
                .map { Triple(it.packageName, it.startTime, it.endTime) },
        )
    }

    @Test
    fun screenOffAlreadyClosedSessionNeedsNoSyntheticPause() {
        val events = closeAbandonedForegroundIfHidden(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk"),
                event(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 10 * 60 * 1000L),
            ),
            now = hour,
            lastVisibleAt = { 60_000L },
        )
        assertEquals(
            listOf(Triple("vk", 0L, 10 * 60 * 1000L)),
            parseForegroundSessions(events, openSessionEnd = hour) { it }
                .map { Triple(it.packageName, it.startTime, it.endTime) },
        )
    }

    @Test
    fun lastVisibleBeforeResumeDoesNotInject() {
        val events = closeAbandonedForegroundIfHidden(
            listOf(event(UsageEvents.Event.ACTIVITY_RESUMED, 50_000L, "vk")),
            now = hour,
            lastVisibleAt = { 10_000L },
        )
        assertEquals(
            listOf(Triple("vk", 50_000L, hour)),
            parseForegroundSessions(events, openSessionEnd = hour) { it }
                .map { Triple(it.packageName, it.startTime, it.endTime) },
        )
    }

    @Test
    fun hiddenPackageWithTwoResumedActivitiesGetsPausedOnce() {
        val events = closeAbandonedForegroundIfHidden(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk", "Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 5_000L, "vk", "Chat"),
            ),
            now = hour,
            lastVisibleAt = { 60_000L },
        )
        assertEquals(
            listOf(Triple("vk", 0L, 60_000L)),
            parseForegroundSessions(events, openSessionEnd = hour) { it }
                .map { Triple(it.packageName, it.startTime, it.endTime) },
        )
    }

    @Test
    fun sameAppReresumeWithLastVisibleAtSecondResumeStaysOpen() {
        val events = closeAbandonedForegroundIfHidden(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk", "Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 5_000L, "vk", "Chat"),
            ),
            now = hour,
            lastVisibleAt = { 5_000L },
        )
        assertEquals(
            listOf(Triple("vk", 0L, hour)),
            parseForegroundSessions(events, openSessionEnd = hour) { it }
                .map { Triple(it.packageName, it.startTime, it.endTime) },
        )
    }
}
