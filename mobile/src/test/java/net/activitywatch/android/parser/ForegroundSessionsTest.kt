package net.activitywatch.android.parser

import android.app.usage.UsageEvents
import kotlin.random.Random
import net.activitywatch.android.data.AppSession
import net.activitywatch.android.data.UsageEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundSessionsTest {
    private val hour = 60 * 60 * 1000L

    private fun event(type: Int, time: Long, pkg: String = "", cls: String = "") =
        UsageEvent(type, time, pkg, cls)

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
            // chat's PAUSE arrives late; it must not end or extend anything.
            event(UsageEvents.Event.ACTIVITY_PAUSED, 65_000L, "chat"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 90_000L, "mail"),
        )
        assertEquals(
            listOf(Triple("chat", 0L, 60_000L), Triple("mail", 60_000L, 90_000L)),
            sessions,
        )
    }

    // Recents opened over the browser and left again for the same app, as Android 14 records
    // it: no PAUSE when Recents opens, no RESUME on the way back (activitywatch#1136).
    private val glanceAtRecents = listOf(
        event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "browser", "Tabs"),
        event(UsageEvents.Event.ACTIVITY_RESUMED, 20_000L, "launcher", "Home"),
        event(UsageEvents.Event.ACTIVITY_PAUSED, 23_000L, "launcher", "Home"),
        event(UsageEvents.Event.ACTIVITY_STOPPED, 23_100L, "launcher", "Home"),
    )
    private val leaveBrowser = listOf(
        event(UsageEvents.Event.ACTIVITY_PAUSED, hour, "browser", "Tabs"),
        event(UsageEvents.Event.ACTIVITY_RESUMED, hour + 100L, "launcher", "Home"),
        event(UsageEvents.Event.ACTIVITY_STOPPED, hour + 900L, "browser", "Tabs"),
        event(UsageEvents.Event.ACTIVITY_PAUSED, hour + 5_000L, "launcher", "Home"),
    )

    @Test
    fun appContinuesAfterAGlanceAtRecents() {
        assertEquals(
            listOf(
                Triple("browser", 0L, 20_000L),
                Triple("launcher", 20_000L, 23_000L),
                Triple("browser", 23_000L, hour),
                Triple("launcher", hour + 100L, hour + 5_000L),
            ),
            parse(*(glanceAtRecents + leaveBrowser).toTypedArray()),
        )
    }

    @Test
    fun appLeftFromRecentsDoesNotContinue() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "browser", "Tabs"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 20_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 22_000L, "browser", "Tabs"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 30_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 40_000L, "mail", "Inbox"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 50_000L, "mail", "Inbox"),
        )
        assertEquals(
            listOf(
                Triple("browser", 0L, 20_000L),
                Triple("launcher", 20_000L, 30_000L),
                Triple("mail", 40_000L, 50_000L),
            ),
            sessions,
        )
    }

    /** Recents over the browser, then [interruption], and hours later ten seconds of mail. */
    private fun recentsInterruptedBy(vararg interruption: UsageEvent) = parse(
        event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "browser", "Tabs"),
        event(UsageEvents.Event.ACTIVITY_RESUMED, 20_000L, "launcher", "Home"),
        *interruption,
        event(UsageEvents.Event.ACTIVITY_RESUMED, 9 * hour, "mail", "Inbox"),
        event(UsageEvents.Event.ACTIVITY_PAUSED, 9 * hour + 10_000L, "mail", "Inbox"),
        // Would end the browser's session, had it continued when mail closed.
        event(UsageEvents.Event.ACTIVITY_RESUMED, 9 * hour + 20_000L, "launcher", "Home"),
    )

    @Test
    fun screenOffInRecentsForgetsTheAppBehind() {
        assertEquals(
            listOf(
                Triple("browser", 0L, 20_000L),
                Triple("launcher", 20_000L, 25_000L),
                Triple("mail", 9 * hour, 9 * hour + 10_000L),
            ),
            recentsInterruptedBy(
                event(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 25_000L),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 25_100L, "launcher", "Home"),
            ),
        )
    }

    @Test
    fun deviceStartupForgetsTheAppBehind() {
        assertEquals(
            listOf(Triple("browser", 0L, 20_000L), Triple("mail", 9 * hour, 9 * hour + 10_000L)),
            recentsInterruptedBy(event(UsageEvents.Event.DEVICE_STARTUP, 8 * hour)),
        )
    }

    @Test
    fun appResumedAgainFromBehindEndsWithItsPause() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "browser", "Tabs"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 20_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 23_000L, "browser", "Tabs"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 23_100L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 60_000L, "browser", "Tabs"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 70_000L, "mail", "Inbox"),
        )
        assertEquals(
            listOf(
                Triple("browser", 0L, 20_000L),
                Triple("launcher", 20_000L, 23_000L),
                Triple("browser", 23_000L, 60_000L),
            ),
            sessions,
        )
    }

    @Test
    fun stoppedShortlyAfterAResumeKeepsACoveredAppFromContinuing() {
        // A permission dialog, then the app is left within seconds and only gets a STOPPED.
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "work", "Main"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 5_000L, "work", "Main"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 5_100L, "dialog", "Grant"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 8_000L, "dialog", "Grant"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 8_100L, "work", "Main"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 12_000L, "chat", "Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 12_600L, "work", "Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 600_000L, "chat", "Main"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 2 * hour, "mail", "Inbox"),
        )
        assertEquals(
            listOf(
                Triple("work", 0L, 5_000L),
                Triple("dialog", 5_100L, 8_000L),
                Triple("work", 8_100L, 12_000L),
                Triple("chat", 12_000L, 600_000L),
            ),
            sessions,
        )
    }

    @Test
    fun replayOfAContinuedAppWithTwoActivitiesMatchesAFullParse() {
        val events = listOf(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "mail", "List"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 1_000L, "mail", "Message"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 100_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 103_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 2_000_000L, "mail", "Message"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 2_000_100L, "mail", "Editor"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 2 * hour, "mail", "Editor"),
        )
        val continued = listOf(
            Triple("mail", 103_000L, 2_000_000L),
            Triple("mail", 2_000_100L, 2 * hour),
        )
        assertEquals(continued, parse(*events.toTypedArray()).filter { it.second >= 103_000L && it.first == "mail" })
        assertEquals(continued, replay(events, 103_000L, "mail", "Message"))
    }

    @Test
    fun twoGlancesAtRecentsKeepTheAppCounting() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "browser", "Tabs"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 20_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 23_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 40_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 43_000L, "launcher", "Home"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, hour, "browser", "Tabs"),
        )
        assertEquals(Triple("browser", 43_000L, hour), sessions.last())
    }

    @Test
    fun activityWhosePauseGotLostDoesNotContinueTheApp() {
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 30_000L, "chat", "Conversation"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 600_000L, "chat", "Conversation"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 600_500L, "launcher", "Home"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 660_000L, "launcher", "Home"),
            ),
            openSessionEnd = hour,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(Triple("chat", 0L, 600_500L), Triple("launcher", 600_500L, 660_000L)),
            sessions,
        )
    }

    @Test
    fun lateStopOfAnOlderInstanceDoesNotEndAContinuedApp() {
        // In a work profile, an app can close with a STOPPED only.
        for (close in listOf(UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED)) {
            val events = listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "browser", "Tabs"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "browser", "Tabs"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 10_200L, "browser", "Tabs"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 12_000L, "launcher", "Home"),
                event(close, 14_000L, "launcher", "Home"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 15_500L, "browser", "Tabs"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, hour, "browser", "Tabs"),
            )
            val continued = Triple("browser", 14_000L, hour)
            assertEquals(continued, parse(*events.toTypedArray()).last())
            assertEquals(listOf(continued), replay(events, 14_000L, "browser", "Tabs"))
        }
    }

    /** What the watcher does on its next run: read again from the stored session's start. */
    private fun replay(events: List<UsageEvent>, start: Long, pkg: String, cls: String, now: Long? = null) =
        parseForegroundSessions(
            events.filter { it.timeStamp >= start - LIFECYCLE_LOOKBACK },
            openSessionEnd = now, storedSessionStart = start, sessionsSince = start,
            storedActivity = pkg to cls,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }

    /** Reads [events] at each of [readTimes], as the watcher does, and returns what is stored. */
    private fun readInPieces(events: List<UsageEvent>, readTimes: List<Long>): List<Triple<String, Long, Long>> {
        val stored = sortedMapOf<Long, AppSession>()
        for (now in readTimes) {
            val last = stored.values.lastOrNull()
            val since = last?.startTime ?: 0L
            parseForegroundSessions(
                events.filter { it.timeStamp <= now && it.timeStamp >= since - LIFECYCLE_LOOKBACK },
                openSessionEnd = now, storedSessionStart = last?.startTime, sessionsSince = since,
                storedActivity = last?.let { it.packageName to it.className },
                storedBehind = last?.behind.orEmpty(),
            ) { it }.forEach { stored[it.startTime] = it }
        }
        return stored.values.map { Triple(it.packageName, it.startTime, it.endTime) }
    }

    @Test
    fun appLeftOpenAfterSplitScreenKeepsCountingAcrossReads() {
        val events = listOf(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "video", "Player"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 20_000L, "chat", "Main"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 600_000L, "chat", "Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 600_500L, "chat", "Main"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, hour, "video", "Player"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, hour + 500L, "video", "Player"),
        )
        val expected = listOf(
            Triple("video", 0L, 20_000L), Triple("chat", 20_000L, 600_000L), Triple("video", 600_000L, hour),
        )
        assertEquals(expected, readInPieces(events, listOf(hour + 1_000L)))
        assertEquals(expected, readInPieces(events, (1..5L).map { it * 15 * 60_000L }))
        assertEquals(expected, readInPieces(events, (1..800L).map { it * 5_000L }))
    }

    @Test
    fun readingInPiecesStoresTheSameAsOneRead() {
        // Random use of four apps, with lost PAUSEs, split screens, Recents and screen off.
        val types = listOf(
            UsageEvents.Event.ACTIVITY_RESUMED, UsageEvents.Event.ACTIVITY_RESUMED,
            UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_PAUSED,
        )
        for (seed in 0 until 2_000) {
            val random = Random(seed)
            var time = 0L
            val events = List(40) {
                // Further apart than STALE_STOP_WINDOW and than the shortest session kept.
                time += random.nextLong(12_000L, 300_000L)
                if (random.nextInt(25) == 0) event(UsageEvents.Event.SCREEN_NON_INTERACTIVE, time)
                else event(types.random(random), time, "app${random.nextInt(4)}", "Main")
            }
            val end = time + 60_000L
            // At least 2 s after an event, so that no read sees a session that is too short.
            val reads = events.filter { random.nextInt(3) == 0 }.map { it.timeStamp + random.nextLong(2_000L, 11_000L) }
            assertEquals("seed $seed", readInPieces(events, listOf(end)), readInPieces(events, reads + end))
        }
    }

    @Test
    fun replayAfterAndroidForgotTheStoredSessionForgetsTheAppsBehindIt() {
        val daysLater = 20 * 24 * hour
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, daysLater, "mail", "Inbox"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, daysLater + 10_000L, "mail", "Inbox"),
            ),
            openSessionEnd = daysLater + hour, storedSessionStart = 20_000L, sessionsSince = 20_000L,
            storedActivity = "chat" to "Main", storedBehind = mapOf("video" to "Player"),
        ) { it }
        assertEquals(listOf("mail"), sessions.map { it.packageName })
    }

    @Test
    fun replayFromASessionContinuedAfterRecentsExtendsIt() {
        assertEquals(
            listOf(Triple("browser", 23_000L, hour / 2)),
            replay(glanceAtRecents, 23_000L, "browser", "Tabs", now = hour / 2),
        )
        assertEquals(
            listOf(Triple("browser", 23_000L, hour), Triple("launcher", hour + 100L, hour + 5_000L)),
            replay(glanceAtRecents + leaveBrowser, 23_000L, "browser", "Tabs"),
        )
    }

    @Test
    fun replayAfterAndroidForgotTheStoredSessionDoesNotContinueIt() {
        val daysLater = 20 * 24 * hour
        val sessions = replay(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, daysLater, "mail", "Inbox"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, daysLater + 10_000L, "mail", "Inbox"),
            ),
            23_000L, "browser", "Tabs",
        )
        assertEquals(listOf(Triple("mail", daysLater, daysLater + 10_000L)), sessions)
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
    fun stoppedWithoutPauseEndsTheSession() {
        // Work-profile UsageEvents record only ACTIVITY_STOPPED when an app is closed
        // (ActivityWatch/aw-android#475 export, 2026-12-20).
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk", "vk.Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 60_000L, "vk", "vk.Main"),
        )
        assertEquals(listOf(Triple("vk", 0L, 60_000L)), sessions)
    }

    @Test
    fun stoppedForAnotherAppIsIgnored() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 60_000L, "mail", "mail.Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 65_000L, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 90_000L, "mail", "mail.Main"),
        )
        assertEquals(
            listOf(Triple("chat", 0L, 60_000L), Triple("mail", 60_000L, 90_000L)),
            sessions,
        )
    }

    @Test
    fun stoppedForOneOfTwoActivitiesKeepsTheSessionOpen() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 30_000L, "chat", "chat.Conversation"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 40_000L, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 60_000L, "chat", "chat.Conversation"),
        )
        assertEquals(listOf(Triple("chat", 0L, 60_000L)), sessions)
    }

    @Test
    fun stoppedThenResumeOfTheSameClassSplitsRatherThanTruncates() {
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 10_000L, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 20_000L, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 30_000L, "chat", "chat.Main"),
        )
        assertEquals(
            listOf(Triple("chat", 0L, 10_000L), Triple("chat", 20_000L, 30_000L)),
            sessions,
        )
    }

    @Test
    fun lateStoppedOfAnEarlierActivityDoesNotCloseTheLiveSession() {
        // P1-1 from the old heuristic: a lifecycle event for the old activity must not
        // truncate the session of the activity that just resumed.
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk", "Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 29_900L, "vk", "Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 30_000L, "vk", "Chat"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 30_300L, "vk", "Main"),
            ),
            openSessionEnd = 3_600_000L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(Triple("vk", 0L, 29_900L), Triple("vk", 30_000L, 3_600_000L)),
            sessions,
        )
    }

    @Test
    fun replayFromStoredSessionStartKeepsTheStoppedClose() {
        // P1-2 from the old heuristic: the close is a real event, so replaying the raw
        // history from the stored session start reproduces the same split.
        val raw = listOf(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "vk", "Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 300_000L, "vk", "Main"),
        )
        val replay = parseForegroundSessions(
            raw + event(UsageEvents.Event.ACTIVITY_RESUMED, 1_200_000L, "vk", "Main"),
            openSessionEnd = 3_600_000L,
            storedSessionStart = 0L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(Triple("vk", 0L, 300_000L), Triple("vk", 1_200_000L, 3_600_000L)),
            replay,
        )
    }

    @Test
    fun workProfileExportEndsSessionsAtStoppedNotAtTheNextResume() {
        // Real ActivityWatch/aw-android#475 capture (2026-12-20, work profile user 10),
        // milliseconds relative to 01:24:06.008Z. AW was left for the personal profile
        // (PAUSED + STOPPED), then closed (STOPPED only); VK was closed (STOPPED only).
        val t = 0L
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.DEVICE_STARTUP, t + 2_392L, "android"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, t + 2_395L, "net.activitywatch.android.debug", "MainActivity"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, t + 70_908L, "net.activitywatch.android.debug", "MainActivity"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, t + 71_188L, "net.activitywatch.android.debug", "MainActivity"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, t + 137_632L, "net.activitywatch.android.debug", "MainActivity"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, t + 202_836L, "net.activitywatch.android.debug", "MainActivity"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, t + 205_231L, "com.vkontakte.android", "MainActivity"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, t + 271_223L, "com.vkontakte.android", "MainActivity"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, t + 274_085L, "net.activitywatch.android.debug", "MainActivity"),
            ),
            openSessionEnd = t + 278_472L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(
                Triple("net.activitywatch.android.debug", t + 2_395L, t + 70_908L),
                Triple("net.activitywatch.android.debug", t + 137_632L, t + 202_836L),
                Triple("com.vkontakte.android", t + 205_231L, t + 271_223L),
                Triple("net.activitywatch.android.debug", t + 274_085L, t + 278_472L),
            ),
            sessions,
        )
    }

    @Test
    fun lateStoppedOfAPausedInstanceDoesNotCloseARelaunchOfTheSameClass() {
        // Android order for a relaunch: old PAUSED, new RESUMED, old STOPPED.
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 10_200L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 10_600L, "chat", "chat.Main"),
            ),
            openSessionEnd = 600_000L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(Triple("chat", 0L, 10_000L), Triple("chat", 10_200L, 600_000L)),
            sessions,
        )
    }

    @Test
    fun lateStoppedAfterASecondResumeWithoutPauseKeepsTheSessionOpen() {
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 10_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 10_400L, "chat", "chat.Main"),
            ),
            openSessionEnd = 600_000L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(listOf(Triple("chat", 0L, 600_000L)), sessions)
    }

    @Test
    fun stoppedOnlyCloseLongAfterAResumeFromPauseStillEndsTheSession() {
        // A dialog can pause and resume one instance without ever stopping it. A later
        // STOPPED-only close is real and must not be mistaken for an older instance's.
        val sessions = parse(
            event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_RESUMED, 15_000L, "chat", "chat.Main"),
            event(UsageEvents.Event.ACTIVITY_STOPPED, 75_000L, "chat", "chat.Main"),
        )
        assertEquals(
            listOf(Triple("chat", 0L, 10_000L), Triple("chat", 15_000L, 75_000L)),
            sessions,
        )
    }

    @Test
    fun replayFromARelaunchUsesThePauseBeforeTheStoredStart() {
        // Ingest replays from the stored session start (10_200). The old instance's PAUSE
        // is just before it, and its STOPPED must still be recognised as stale.
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 10_200L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 10_600L, "chat", "chat.Main"),
            ),
            openSessionEnd = 600_000L,
            storedSessionStart = 10_200L,
            sessionsSince = 10_200L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(listOf(Triple("chat", 10_200L, 600_000L)), sessions)
    }

    @Test
    fun aDiscardedStoppedDoesNotAffectALaterVisit() {
        val later = 3_600_000L
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 15_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 18_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 18_300L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, later, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, later + 8_000L, "chat", "chat.Main"),
            ),
            openSessionEnd = 2 * later,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(
                Triple("chat", 0L, 10_000L),
                Triple("chat", 15_000L, 18_000L),
                Triple("chat", later, later + 8_000L),
            ),
            sessions,
        )
    }

    @Test
    fun twoQuickRelaunchesIgnoreBothLateStops() {
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 10_200L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 12_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 12_300L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 12_500L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 12_700L, "chat", "chat.Main"),
            ),
            openSessionEnd = 600_000L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(
                Triple("chat", 0L, 10_000L),
                Triple("chat", 10_200L, 12_000L),
                Triple("chat", 12_500L, 600_000L),
            ),
            sessions,
        )
    }

    @Test
    fun replayAfterTwoQuickRelaunchesMatchesAFullParse() {
        // The window armed before the stored start must survive into the replay.
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 10_200L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 12_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 12_300L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 12_500L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 12_700L, "chat", "chat.Main"),
            ),
            openSessionEnd = 600_000L,
            storedSessionStart = 12_500L,
            sessionsSince = 12_500L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(listOf(Triple("chat", 12_500L, 600_000L)), sessions)
    }

    @Test
    fun aRealCloseAfterTheOldStopArrivedIsHonoured() {
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_PAUSED, 10_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 10_200L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 10_600L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 20_000L, "chat", "chat.Main"),
            ),
            openSessionEnd = 600_000L,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(
            listOf(Triple("chat", 0L, 10_000L), Triple("chat", 10_200L, 20_000L)),
            sessions,
        )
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

    @Test
    fun closeAfterACrashIsNotTakenForAnOlderInstance() {
        // The device crashes with the app open, and the same activity is the first one back.
        val sessions = parseForegroundSessions(
            listOf(
                event(UsageEvents.Event.ACTIVITY_RESUMED, 0, "chat", "chat.Main"),
                event(UsageEvents.Event.DEVICE_STARTUP, 8 * hour),
                event(UsageEvents.Event.ACTIVITY_RESUMED, 8 * hour + 5_000L, "chat", "chat.Main"),
                event(UsageEvents.Event.ACTIVITY_STOPPED, 8 * hour + 9_000L, "chat", "chat.Main"),
            ),
            openSessionEnd = 9 * hour,
        ) { it }.map { Triple(it.packageName, it.startTime, it.endTime) }
        assertEquals(listOf(Triple("chat", 8 * hour + 5_000L, 8 * hour + 9_000L)), sessions)
    }
}
