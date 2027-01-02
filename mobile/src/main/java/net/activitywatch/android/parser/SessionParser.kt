package net.activitywatch.android.parser

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.util.Log
import net.activitywatch.android.data.*
import net.activitywatch.android.utils.SessionUtils
import net.activitywatch.android.utils.attributedPackage
import org.threeten.bp.DateTimeUtils
import org.threeten.bp.Instant
import java.util.*
import java.text.SimpleDateFormat

/**
 * SessionParser - Converts raw Android usage events into meaningful app usage sessions
 *
 * CURRENT STATE: Session parsing functionality implemented but using HEARTBEAT approach
 *
 * BACKGROUND:
 * - Original aw-android heartbeat system showed ~18 seconds for apps that should show ~35 minutes
 * - This was due to heartbeat merging behavior losing most duration data
 * - Session parser was implemented to fix this by creating discrete events with exact durations
 * - The discrete event approach achieved 99.1% accuracy vs Digital Wellbeing (35.3min vs 35.0min)
 *
 * CURRENT APPROACH:
 * - Using discrete event insertion (insertEvent method with pulsetime=0)
 * - Session-based parsing with individual event insertion (99.1% accuracy achieved)
 * - Session detection logic active and uses strict Digital Wellbeing compatibility
 * - Each app session becomes a discrete event with precise start time and duration
 */
class SessionParser(private val context: Context) {

    private val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager

    companion object {
        private const val TAG = "SessionParser"

        // Usage event types from UsageEvents.Event
        // Use Android's UsageEvents.Event constants directly
        // ACTIVITY_RESUMED = 1, MOVE_TO_FOREGROUND = 1 (same value)
        // ACTIVITY_PAUSED = 2, MOVE_TO_BACKGROUND = 2 (same value)

        // Session limits
        private const val MAX_ORPHANED_SESSION_DURATION = 5 * 60 * 1000L // 5 minutes for sessions without proper end events
    }

    /**
     * Parse usage events for a given day and create timeline
     */
    fun parseUsageEventsForDay(dayStartMs: Long): DayTimeline {
        val dayEndMs = dayStartMs + 24 * 60 * 60 * 1000 // 24 hours later

        // Get raw usage events
        val usageEvents = usageStatsManager.queryEvents(dayStartMs, dayEndMs)
        val rawEvents = extractRawEvents(usageEvents)

        Log.d(TAG, "Processing ${rawEvents.size} events for day")

        // Parse events into sessions
        val sessions = parseEventsIntoSessions(rawEvents, dayEndMs)

        // Create app summaries
        val appSummaries = createAppSummaries(sessions)

        // Calculate total screen time
        val totalScreenTime = sessions.sumOf { it.durationMs }

        return DayTimeline(
            date = dayStartMs,
            sessions = sessions.sortedBy { it.startTime },
            appSummaries = appSummaries.sortedByDescending { it.totalTimeMs },
            totalScreenTimeMs = totalScreenTime
        )
    }

    /**
     * Parse usage events for a period starting from a timestamp
     */
    fun parseUsageEventsForPeriod(startTimestamp: Long, endTimestamp: Long): List<AppSession> {
        val usageEvents = usageStatsManager.queryEvents(startTimestamp, endTimestamp)
        val rawEvents = extractRawEvents(usageEvents)

        Log.d(TAG, "Processing ${rawEvents.size} events for period")

        return parseEventsIntoSessions(rawEvents, endTimestamp)
    }

    class IngestBatch(val sessions: List<AppSession>, val unlockTimestamps: List<Long>)

    /**
     * Sessions since [sessionsSince] and unlock (KEYGUARD_HIDDEN) timestamps since
     * [unlocksSince], for incremental ingest, from a single pass over the usage events.
     *
     * Unlike the period/day parsers, the sessions include the still-open foreground session,
     * ending now, so time in the current app counts before the user leaves it.
     * [storedSessionStart], [storedActivity] and [storedBehind] are passed through to
     * [parseForegroundSessions].
     */
    fun parseSessionsAndUnlocksSince(
        sessionsSince: Long,
        unlocksSince: Long,
        storedSessionStart: Long? = null,
        storedActivity: Pair<String, String>? = null,
        storedBehind: Map<String, String> = emptyMap(),
    ): IngestBatch {
        val currentTime = System.currentTimeMillis()
        // Also read just before [sessionsSince]: a PAUSE there explains a later STOPPED.
        val lifecycleSince = maxOf(0L, sessionsSince - LIFECYCLE_LOOKBACK)
        val usageEvents = usageStatsManager.queryEvents(minOf(lifecycleSince, unlocksSince), currentTime)
        if (usageEvents == null) {
            Log.w(TAG, "queryEvents returned null (user locked or usage stats unavailable); skipping batch")
            return IngestBatch(emptyList(), emptyList())
        }
        val rawEvents = mutableListOf<UsageEvent>()
        val unlockTimestamps = mutableListOf<Long>()

        val event = UsageEvents.Event()
        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.KEYGUARD_HIDDEN) {
                if (event.timeStamp >= unlocksSince) unlockTimestamps.add(event.timeStamp)
            } else if (isRelevantEvent(event) && event.timeStamp >= lifecycleSince) {
                rawEvents.add(
                    UsageEvent(
                        eventType = event.eventType,
                        timeStamp = event.timeStamp,
                        packageName = attributedPackage(event),
                        className = event.className ?: ""
                    )
                )
            }
        }

        Log.d(TAG, "Processing ${rawEvents.size} events and ${unlockTimestamps.size} unlocks")

        return IngestBatch(
            sessions = parseEventsIntoSessions(
                rawEvents.sortedBy { it.timeStamp }, currentTime,
                openSessionEnd = currentTime, storedSessionStart = storedSessionStart,
                sessionsSince = sessionsSince, storedActivity = storedActivity,
                storedBehind = storedBehind
            ),
            unlockTimestamps = unlockTimestamps.sorted()
        )
    }

    /**
     * Parse unlock (KEYGUARD_HIDDEN) events for a period starting from a timestamp
     */
    fun parseUnlockEventsForPeriod(startTimestamp: Long, endTimestamp: Long): List<Long> {
        val usageEvents = usageStatsManager.queryEvents(startTimestamp, endTimestamp) ?: run {
            Log.w(TAG, "queryEvents returned null while reading unlock events")
            return emptyList()
        }
        val unlockTimestamps = mutableListOf<Long>()

        while (usageEvents.hasNextEvent()) {
            val event = UsageEvents.Event()
            usageEvents.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.KEYGUARD_HIDDEN) {
                unlockTimestamps.add(event.timeStamp)
            }
        }

        return unlockTimestamps.sorted()
    }

    /**
     * Parse unlock events for a given day
     */
    fun parseUnlockEventsForDay(dayStartMs: Long): List<Long> {
        val dayEndMs = dayStartMs + 24 * 60 * 60 * 1000 // 24 hours later
        return parseUnlockEventsForPeriod(dayStartMs, dayEndMs)
    }

    /**
     * Extract raw events from UsageEvents iterator
     */
    private fun extractRawEvents(usageEvents: UsageEvents?): List<UsageEvent> {
        if (usageEvents == null) {
            Log.w(TAG, "queryEvents returned null (user locked or usage stats unavailable)")
            return emptyList()
        }
        val events = mutableListOf<UsageEvent>()

        while (usageEvents.hasNextEvent()) {
            val event = UsageEvents.Event()
            usageEvents.getNextEvent(event)

            // Filter for relevant activity events
            if (isRelevantEvent(event)) {
                events.add(
                    UsageEvent(
                        eventType = event.eventType,
                        timeStamp = event.timeStamp,
                        packageName = attributedPackage(event),
                        className = event.className ?: ""
                    )
                )
            }
        }

        return events.sortedBy { it.timeStamp }
    }

    /**
     * Check if an event is relevant for timeline creation
     */
    private fun isRelevantEvent(event: UsageEvents.Event): Boolean {
        return when (event.eventType) {
            UsageEvents.Event.ACTIVITY_RESUMED, // Also covers MOVE_TO_FOREGROUND (same value)
            UsageEvents.Event.ACTIVITY_PAUSED, // Also covers MOVE_TO_BACKGROUND (same value)
            UsageEvents.Event.ACTIVITY_STOPPED,
            UsageEvents.Event.SCREEN_NON_INTERACTIVE,
            UsageEvents.Event.DEVICE_SHUTDOWN,
            UsageEvents.Event.DEVICE_STARTUP -> true
            else -> false
        }
    }

    private fun parseEventsIntoSessions(
        events: List<UsageEvent>,
        periodEnd: Long,
        openSessionEnd: Long? = null,
        storedSessionStart: Long? = null,
        sessionsSince: Long = 0L,
        storedActivity: Pair<String, String>? = null,
        storedBehind: Map<String, String> = emptyMap()
    ): List<AppSession> {
        // One PackageManager binder call per app rather than per session.
        val appNames = HashMap<String, String>()
        Log.d(TAG, "Parsing ${events.size} events into sessions (foreground state machine)")
        val sessions = parseForegroundSessions(
            events, openSessionEnd, storedSessionStart, sessionsSince, storedActivity, storedBehind
        ) { pkg ->
            appNames.getOrPut(pkg) { SessionUtils.getAppName(context, pkg) }
        }
        Log.d(TAG, "Created ${sessions.size} sessions")
        return sessions
    }

    // Removed old session handling methods - using conservative pair matching instead

    /**
     * Create app usage summaries from sessions
     */
    private fun createAppSummaries(sessions: List<AppSession>): List<AppUsageSummary> {
        val appSessionsMap = sessions.groupBy { it.packageName }

        return appSessionsMap.map { (packageName, appSessions) ->
            AppUsageSummary(
                packageName = packageName,
                appName = appSessions.first().appName, // All sessions for same app should have same name
                totalTimeMs = appSessions.sumOf { it.durationMs },
                sessionCount = appSessions.size,
                sessions = appSessions.sortedBy { it.startTime }
            )
        }
    }

    /**
     * Parse usage events for multiple days
     */
    fun parseUsageEventsForPeriod(startDay: Long, numberOfDays: Int): List<DayTimeline> {
        val timelines = mutableListOf<DayTimeline>()

        for (i in 0 until numberOfDays) {
            val dayStart = startDay + (i * 24 * 60 * 60 * 1000)
            val timeline = parseUsageEventsForDay(dayStart)
            timelines.add(timeline)
        }

        return timelines
    }

    /**
     * Get session statistics for analysis
     */
    fun getSessionStats(sessions: List<AppSession>): SessionStats {
        if (sessions.isEmpty()) {
            return SessionStats(
                totalSessions = 0,
                averageSessionDuration = 0L,
                longestSession = null,
                shortestSession = null,
                mostUsedApp = null
            )
        }

        val averageDuration = sessions.map { it.durationMs }.average().toLong()
        val longestSession = sessions.maxByOrNull { it.durationMs }
        val shortestSession = sessions.minByOrNull { it.durationMs }

        // Calculate most used app
        val appSummaries = createAppSummaries(sessions)
        val mostUsedApp = appSummaries.maxByOrNull { it.totalTimeMs }

        return SessionStats(
            totalSessions = sessions.size,
            averageSessionDuration = averageDuration,
            longestSession = longestSession,
            shortestSession = shortestSession,
            mostUsedApp = mostUsedApp
        )
    }


}

// Upper bound on a single session. Screen-off ends the open session (see
// parseForegroundSessions), so this is only a guard against a corrupt event stream; a
// lower cap silently dropped genuine long sessions such as navigation or video.
internal const val MAX_REASONABLE_SESSION_DURATION = 24 * 60 * 60 * 1000L
internal const val MIN_SESSION_DURATION = 1000L // 1 second minimum
// Android stops the previous activity at most 10 s (its idle timeout) after the next one
// resumes; the extra second covers delivery of the callback.
internal const val STALE_STOP_WINDOW = 11_000L
// How far before the first session incremental ingest reads lifecycle events.
internal const val LIFECYCLE_LOOKBACK = 60_000L

/**
 * Parse events into app sessions using a sequential foreground state machine.
 *
 * At any instant only one app is in the foreground, so we track a single open session and
 * close it at whichever comes first: the foreground app's own PAUSE, another app's RESUME
 * (which implicitly backgrounds the previous app even if its PAUSE is late or missing), or
 * the screen turning off / the device shutting down. This avoids the overlapping-session
 * double-counting that strict RESUME->PAUSE pair-matching produced when events for
 * different apps interleaved, and bounds a session whose PAUSE never arrives.
 *
 * An app that another one covers without a PAUSE of its own is still resumed. Android records
 * this when the user opens Recents and goes back to the same app: the launcher resumes and
 * pauses, and the app gets neither a PAUSE nor a new RESUME. So when the app in front closes,
 * the app behind it continues in a new session, which starts at that moment.
 *
 * The trailing still-open session is emitted only when [openSessionEnd] is given, ending
 * there. Incremental ingest passes the current time: the next run re-reads from that
 * session's start and emits it again with a later end, and the server merges it into the
 * stored event (same start and data) instead of inserting a duplicate.
 *
 * [storedSessionStart] is the start of the session already stored (possibly while it was
 * still open). That session is capped at the maximum duration instead of being dropped:
 * dropping it would leave its earlier, shorter stored value in place for good.
 * [storedActivity] is that session's package and class. A replay needs it when the stored
 * session continued an app from behind, because no RESUME marks the start of such a session.
 * [storedBehind] is that session's [AppSession.behind]. The apps in it were covered before the
 * replay starts, such as the first app of a split screen, so no event in it shows them.
 *
 * Events before [sessionsSince] never open or close a session. They are only the context
 * [withoutStaleStops] needs.
 */
internal fun parseForegroundSessions(
    events: List<UsageEvent>,
    openSessionEnd: Long? = null,
    storedSessionStart: Long? = null,
    sessionsSince: Long = 0L,
    storedActivity: Pair<String, String>? = null,
    storedBehind: Map<String, String> = emptyMap(),
    appName: (packageName: String) -> String,
): List<AppSession> {
    val sessions = mutableListOf<AppSession>()

    var openPackage: String? = null
    var openClassName = ""
    var openStart = 0L
    // Activities of the open app that have resumed and not yet paused. An app can
    // resume its next activity before the previous one pauses; that earlier PAUSE
    // must not end the session while the newer activity is still in front.
    //
    // Entries are class names, because the public UsageEvents API exposes no
    // per-instance id. Two instances of the same class (e.g. two windows of one
    // activity) share an entry, so the first one's PAUSE ends the session. That is
    // the same as before this set existed. If an activity's PAUSE never arrives,
    // its stale entry keeps the session open only until another app resumes or the
    // screen turns off, which still close it unconditionally.
    //
    // ACTIVITY_STOPPED clears entries the same way PAUSED does. Work-profile
    // UsageEvents on Android 15 often record only STOPPED when an app is closed or
    // left for a personal-profile app (ActivityWatch/aw-android#475, 2026-12-20
    // export), so ignoring it extended the session to the next resume or screen-off.
    // A STOPPED left over from an older instance is removed first, by [withoutStaleStops].
    val resumedActivities = mutableSetOf<String>()
    // Apps that another app covered without a PAUSE, latest last, with the activity that was
    // in front. Only that one: a replay knows no other, and has to give the same sessions.
    val behind = LinkedHashMap<String, String>()
    // [behind] when the open session started.
    var openBehind = emptyMap<String, String>()
    // The open app's activity that resumed last. Once it has paused, an entry left in
    // [resumedActivities] is one whose PAUSE got lost, not an activity still on screen.
    var frontClassName = ""

    fun closeSession(sessionEnd: Long) {
        val pkg = openPackage ?: return
        openPackage = null
        resumedActivities.clear()
        val endTime = if (openStart == storedSessionStart) {
            minOf(sessionEnd, openStart + MAX_REASONABLE_SESSION_DURATION - 1)
        } else {
            sessionEnd
        }
        val duration = endTime - openStart
        if (duration > MIN_SESSION_DURATION && duration < MAX_REASONABLE_SESSION_DURATION) {
            sessions.add(
                AppSession(
                    packageName = pkg,
                    appName = appName(pkg),
                    className = openClassName,
                    startTime = openStart,
                    endTime = endTime,
                    behind = openBehind
                )
            )
        }
    }

    fun continueAppBehind(start: Long) {
        val (pkg, className) = behind.entries.lastOrNull() ?: return
        behind.remove(pkg)
        openPackage = pkg
        openClassName = className
        frontClassName = className
        openStart = start
        openBehind = LinkedHashMap(behind)
        resumedActivities.add(className)
    }

    val relevantEvents = withoutStaleStops(events)

    if (storedSessionStart != null && storedActivity != null) {
        val (pkg, className) = storedActivity
        val atStart = relevantEvents.filter { it.timeStamp == storedSessionStart }
        val resumedThen = atStart.any {
            it.eventType == UsageEvents.Event.ACTIVITY_RESUMED && it.packageName == pkg
        }
        // Without the event that uncovered the app, Android's history no longer reaches
        // back to this session, and nothing says how long it lasted.
        val uncoveredThen = atStart.any {
            it.packageName != pkg && (it.eventType == UsageEvents.Event.ACTIVITY_PAUSED ||
                it.eventType == UsageEvents.Event.ACTIVITY_STOPPED)
        }
        if (uncoveredThen || resumedThen) behind.putAll(storedBehind)
        if (uncoveredThen && !resumedThen) {
            behind[pkg] = className
            continueAppBehind(storedSessionStart)
        }
    }

    for (event in relevantEvents) {
        if (event.timeStamp < sessionsSince) continue
        when (event.eventType) {
            UsageEvents.Event.ACTIVITY_RESUMED -> {
                // Same app re-resumed without an intervening PAUSE: keep the original session
                // open (earliest start) rather than restarting it.
                if (openPackage == event.packageName) {
                    resumedActivities.add(event.className)
                    frontClassName = event.className
                    continue
                }
                // A different app came to the foreground: end the previous session here.
                openPackage?.let { covered ->
                    if (frontClassName in resumedActivities) behind[covered] = frontClassName
                }
                closeSession(event.timeStamp)
                behind.remove(event.packageName)
                openPackage = event.packageName
                openClassName = event.className
                frontClassName = event.className
                openStart = event.timeStamp
                openBehind = LinkedHashMap(behind)
                resumedActivities.add(event.className)
            }
            UsageEvents.Event.ACTIVITY_PAUSED,
            UsageEvents.Event.ACTIVITY_STOPPED -> {
                // Only the currently-foreground app's PAUSE/STOPPED ends the session;
                // for an app behind it, it means that the app won't continue.
                if (openPackage == event.packageName) {
                    resumedActivities.remove(event.className)
                    if (resumedActivities.isEmpty()) {
                        closeSession(event.timeStamp)
                        continueAppBehind(event.timeStamp)
                    }
                } else if (behind[event.packageName] == event.className) {
                    behind.remove(event.packageName)
                }
            }
            // Nothing is in the foreground once the screen is off, whether or not the app's
            // PAUSE was recorded.
            UsageEvents.Event.SCREEN_NON_INTERACTIVE,
            UsageEvents.Event.DEVICE_SHUTDOWN -> {
                closeSession(event.timeStamp)
                behind.clear()
            }
            // A startup while a session is still open means the device crashed or lost power
            // without a shutdown/screen-off after openStart (Android back-dates DEVICE_SHUTDOWN
            // on crashes to its last periodic save). Discard the indeterminate open session
            // rather than crediting the powered-off interval to the pre-crash app.
            UsageEvents.Event.DEVICE_STARTUP -> {
                openPackage = null
                resumedActivities.clear()
                behind.clear()
            }
        }
    }

    if (openSessionEnd != null) {
        closeSession(openSessionEnd)
    }

    return sessions
}

/**
 * Removes each STOPPED that belongs to an older instance of an activity. Android orders a
 * relaunch as old PAUSE, new RESUME, old STOPPED, and events identify activities only by
 * class, so that late STOPPED would otherwise end the new instance's session.
 *
 * It sees the whole list, including the lookback before the first session, so an ingest
 * replay and a full parse agree.
 */
private fun withoutStaleStops(events: List<UsageEvent>): List<UsageEvent> {
    // Activities of [frontPackage] that have resumed and not yet paused or stopped.
    var frontPackage = ""
    val resumed = mutableSetOf<String>()
    // When each activity last paused, while that pause still lacks its STOPPED.
    val pausedAt = mutableMapOf<Pair<String, String>, Long>()
    // STOPPEDs that older instances still owe, and until when they can arrive.
    val owedStops = mutableMapOf<Pair<String, String>, Int>()
    val owedUntil = mutableMapOf<Pair<String, String>, Long>()

    fun leaveFront(className: String) {
        resumed.remove(className)
        // The app behind it, if any, is in front again.
        if (resumed.isEmpty()) frontPackage = ""
    }

    return events.filter { event ->
        val activity = event.packageName to event.className
        val stopOwed = event.timeStamp <= (owedUntil[activity] ?: Long.MIN_VALUE)
        when (event.eventType) {
            UsageEvents.Event.ACTIVITY_RESUMED -> {
                if (event.packageName != frontPackage) {
                    frontPackage = event.packageName
                    resumed.clear()
                }
                val alreadyResumed = !resumed.add(event.className)
                // An older instance pauses just before the new one resumes. An earlier
                // pause is this activity's own history, not a second instance.
                val justPaused = pausedAt.remove(activity)
                    ?.let { event.timeStamp - it <= STALE_STOP_WINDOW } == true
                if (justPaused || alreadyResumed) {
                    val carried = if (stopOwed) owedStops[activity] ?: 0 else 0
                    owedStops[activity] = carried + 1
                    owedUntil[activity] = event.timeStamp + STALE_STOP_WINDOW
                }
                true
            }
            UsageEvents.Event.ACTIVITY_PAUSED -> {
                pausedAt[activity] = event.timeStamp
                if (event.packageName == frontPackage) leaveFront(event.className)
                true
            }
            UsageEvents.Event.ACTIVITY_STOPPED -> {
                val owed = owedStops[activity] ?: 0
                val stale = stopOwed && owed > 0
                if (stale) {
                    owedStops[activity] = owed - 1
                } else {
                    pausedAt.remove(activity)
                    if (event.packageName == frontPackage) leaveFront(event.className)
                }
                // With another app in front it cannot end a live session, and it may be the only
                // sign that the app won't continue.
                !stale || (frontPackage.isNotEmpty() && event.packageName != frontPackage)
            }
            UsageEvents.Event.SCREEN_NON_INTERACTIVE,
            UsageEvents.Event.DEVICE_SHUTDOWN,
            UsageEvents.Event.DEVICE_STARTUP -> {
                resumed.clear()
                true
            }
            else -> true
        }
    }
}
