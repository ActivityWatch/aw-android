package net.activitywatch.android.watcher

import android.content.Context
import android.util.Log
import net.activitywatch.android.OffThreadInit
import net.activitywatch.android.RustInterface
import net.activitywatch.android.data.AppSession
import net.activitywatch.android.parser.SessionParser
import net.activitywatch.android.utils.SessionUtils
import org.json.JSONException
import org.json.JSONObject
import org.threeten.bp.DateTimeUtils
import org.threeten.bp.Instant
import kotlinx.coroutines.*
import kotlin.math.roundToLong

const val SESSION_BUCKET_ID = "aw-watcher-android"
const val UNLOCK_BUCKET_ID = "aw-watcher-android-unlock"
// Every stored session exceeds MIN_SESSION_DURATION (1s), so 65 events cover the full
// 60s clock-shift lookback window plus the cursor event in a single datastore read.
private const val RECENT_STORED_SESSIONS_LIMIT = 65

class SessionEventWatcher(val context: Context) {
    // Lazy so constructing SessionEventWatcher on the main thread (e.g. from the
    // lifecycleScope.launch body in MainActivity.onResume, which runs inline via
    // Dispatchers.Main.immediate) does not call Thread.start() on the UI thread.
    // On a heavily-loaded fresh boot Thread.start() can block long enough to ANR.
    // RustInterface itself uses loadLibrary + JNI init; those run on the worker
    // thread inside OffThreadInit, same pattern as WebWatcher/MediaWatcher (#262).
    private val rust by lazy {
        OffThreadInit(
            threadName = "SessionEventWatcher-init",
            logTag = TAG,
        ) { RustInterface(context.applicationContext) }
    }
    private val sessionParser = SessionParser(context)

    var lastUpdated: Instant? = null

    companion object {
        const val TAG = "SessionEventWatcher"
        private val lock = java.util.concurrent.locks.ReentrantLock()
    }

    // Resume from the last stored session's start, inclusive. The parser emits the
    // still-open foreground session ending "now", so that event must be read again on
    // the next run to extend it. Re-emitting it is safe: it has the same start and data
    // as the stored event, and insertEvent's heartbeat (pulsetime 0) merges it into that
    // event, keeping the later end, rather than inserting a duplicate.
    private fun nextQueryStartTimestamp(): Long = lastUpdated?.toEpochMilli() ?: 0L

    // Unlocks are zero-duration and never extended, so they resume strictly after the
    // last stored one: queryEvents' lower bound is inclusive, and replaying that
    // timestamp would duplicate the event on every run.
    private fun queryStartAfter(last: Instant?): Long = (last?.toEpochMilli()?.plus(1L)) ?: 0L

    suspend fun sendSessionEventsSuspend() {
        Log.w(TAG, "Starting SendSessionEventTask (awaitable)")
        withContext(Dispatchers.IO) {
            val result = processEventsSinceLastUpdate()
            Log.w(TAG, "Finished SendSessionEventTask, sent $result session events")
        }
    }

    private fun rustInterface(): RustInterface? = rust.await()

    // Data of the last stored session, reused when that session is emitted again so the
    // server merge (which needs identical data) extends it. Re-deriving it would read the
    // app's current label, which a language change or app update can alter, and the
    // replay would then be inserted as a second copy.
    private var lastStoredData: JSONObject? = null

    private fun getRecentEvents(bucketId: String, limit: Int): org.json.JSONArray {
        val ri = rustInterface() ?: return org.json.JSONArray()
        return try {
            ri.getEventsJSON(bucketId, limit = limit)
        } catch (e: JSONException) {
            // Distinct from the empty-bucket case below: the read failed, so the caller
            // must not treat this as "no session stored yet" and re-derive one.
            Log.e(TAG, "Could not read recent events from '$bucketId': ${e.message}")
            throw e
        }
    }

    private fun getLastEvent(bucketId: String): JSONObject? {
        val events = getRecentEvents(bucketId, limit = 1)
        return if (events.length() == 1) {
            events[0] as JSONObject
        } else if (events.length() == 0) {
            null  // normal on first run
        } else {
            Log.w(TAG, "Expected 1 event for last-event lookup in $bucketId, got ${events.length()}")
            null
        }
    }

    private data class StoredSessionCursor(
        val lastSession: JSONObject?,
        val sessionCursor: Instant?,
        val priorSessions: List<StoredSessionSpan>,
    )

    private fun readStoredSessionCursor(): StoredSessionCursor {
        val events = getRecentEvents(SESSION_BUCKET_ID, limit = RECENT_STORED_SESSIONS_LIMIT)
        if (events.length() == 0) {
            return StoredSessionCursor(null, null, emptyList())
        }
        val topEvent = events.getJSONObject(0)
        val topStart = eventStart(topEvent)
            ?: return StoredSessionCursor(topEvent, null, emptyList())
        val topStartMs = topStart.toEpochMilli()
        val topId = topEvent.optLong("id", Long.MIN_VALUE)

        // get_events orders by starttime DESC. After a backward clock shift, a newly
        // inserted post-shift session can have a slightly earlier starttime than the
        // pre-shift session but a strictly higher row id within the tolerance window.
        var cursorIdx = 0
        var cursorEvent = topEvent
        var cursorInstant = topStart
        var cursorId = topId
        if (topId != Long.MIN_VALUE) {
            for (i in 1 until events.length()) {
                val candidate = events.getJSONObject(i)
                val id = candidate.optLong("id", Long.MIN_VALUE)
                if (id <= cursorId) continue
                val start = parseAwTimestamp(candidate.optString("timestamp", "")) ?: continue
                if (start.toEpochMilli() >= topStartMs - CLOCK_SHIFT_TOLERANCE_MS) {
                    cursorIdx = i
                    cursorEvent = candidate
                    cursorInstant = start
                    cursorId = id
                }
            }
        }

        val cursorStartMs = cursorInstant.toEpochMilli()
        val minWindowMs = sessionQueryStartWithClockTolerance(cursorStartMs)
        val prior = ArrayList<StoredSessionSpan>()
        for (i in 0 until events.length()) {
            if (i == cursorIdx) continue
            val ev = events.getJSONObject(i)
            if (cursorId != Long.MIN_VALUE) {
                val evId = ev.optLong("id", Long.MIN_VALUE)
                if (evId != Long.MIN_VALUE && evId > cursorId) continue
            }
            val start = parseAwTimestamp(ev.optString("timestamp", ""))?.toEpochMilli() ?: continue
            val durMs = maxOf(0L, (ev.optDouble("duration", 0.0) * 1000.0).roundToLong())
            val end = start + durMs
            if (end < minWindowMs || start > cursorStartMs) continue
            val pkg = ev.optJSONObject("data")?.optString("package")?.takeIf { it.isNotEmpty() } ?: continue
            prior.add(StoredSessionSpan(packageName = pkg, startTime = start, endTime = end))
        }
        return StoredSessionCursor(cursorEvent, cursorInstant, prior)
    }

    private fun eventStart(event: JSONObject): Instant? {
        val timestampString = event.getString("timestamp")
        return parseAwTimestamp(timestampString)
            ?: run {
                Log.e(TAG, "Unable to parse timestamp: $timestampString")
                null
            }
    }

    /**
     * Synchronously process events since last update.
     * Returns the number of events sent.
     */
    fun processEventsSinceLastUpdate(): Int {
        if (!lock.tryLock()) {
            Log.i(TAG, "processEventsSinceLastUpdate already running, skipping concurrent call")
            return 0
        }
        try {
            return processEventsSinceLastUpdateLocked()
        } finally {
            lock.unlock()
        }
    }

    private fun processEventsSinceLastUpdateLocked(): Int {
        val ri = rustInterface() ?: run {
            Log.w(TAG, "RustInterface not ready; skipping session event processing")
            return 0
        }
        Log.i(TAG, "Processing session events...")
        ScreenStateWatcher(context).sendSinceLastStored(ri)

        // Create bucket for session events
        ri.createBucketsHelper(
            mapOf(SESSION_BUCKET_ID to "currentwindow", UNLOCK_BUCKET_ID to "os.lockscreen.unlocks")
        )

        // Read both cursors before changing state or querying Android history. A failed
        // lookup is not an empty bucket: skip this batch rather than replay from zero.
        val (storedCursor, lastUnlockEvent) = try {
            readStoredSessionCursor() to getLastEvent(UNLOCK_BUCKET_ID)
        } catch (e: JSONException) {
            Log.w(TAG, "Skipping session batch after a failed cursor read", e)
            return 0
        }
        val lastSession = storedCursor.lastSession
        val priorStoredSessions = storedCursor.priorSessions
        lastStoredData = lastSession?.optJSONObject("data")
        lastUpdated = storedCursor.sessionCursor
        Log.w(TAG, "lastUpdated: ${lastUpdated?.toString() ?: "never"}")

        val storedStart = lastUpdated?.toEpochMilli()
        val storedDurationMs = lastSession?.let {
            maxOf(0L, (it.optDouble("duration", 0.0) * 1000.0).roundToLong())
        }
        val storedEnd = if (storedStart != null && storedDurationMs != null) {
            storedStart + storedDurationMs
        } else {
            null
        }
        val storedPackage = lastStoredData?.optString("package")?.takeIf { it.isNotEmpty() }
        val queryStart = sessionQueryStartWithClockTolerance(storedStart)
        // Unlocks need their own cursor. Resuming them from the last *session* start
        // re-sent every unlock since then on each run, and the server only merges a
        // heartbeat into the newest event, so all but the last were inserted again.
        val lastUnlock = lastUnlockEvent?.let(::eventStart)
        val lastUnlockMs = lastUnlock?.toEpochMilli()
        val batch = sessionParser.parseSessionsAndUnlocksSince(
            queryStart, queryStartAfter(lastUnlock), storedStart
        )
        val sessions = reconcileClockShiftedSessions(
            batch.sessions,
            storedStart = storedStart,
            storedEnd = storedEnd,
            storedPackage = storedPackage,
            priorStoredSessions = if (storedStart != null) priorStoredSessions else null,
        )
        val unlockTimestamps = filterClockShiftedUnlocks(batch.unlockTimestamps, lastUnlockMs)

        var eventsSent = 0

        for (session in sessions) {
            // Insert session as individual event
            val storedData = lastStoredData.takeIf { session.startTime == storedStart }
            insertSessionAsEvent(session, storedData)
            eventsSent++
        }
        
        for (timestamp in unlockTimestamps) {
            val instant = DateTimeUtils.toInstant(java.util.Date(timestamp))
            ri.heartbeatHelper(UNLOCK_BUCKET_ID, instant, 0.0, JSONObject(), 0.0)
        }
        
        Log.i(TAG, "Finished processing events, sent $eventsSent session events and ${unlockTimestamps.size} unlock events")
        return eventsSent
    }



    /**
     * Insert a single session as an individual event (not a heartbeat)
     */
    private fun insertSessionAsEvent(session: AppSession, storedData: JSONObject? = null) {
        val ri = rustInterface() ?: return
        val startInstant = DateTimeUtils.toInstant(java.util.Date(session.startTime))
        val duration = session.durationSeconds
        val data = storedData ?: session.toEventData()

        // Use insertEvent method to insert as discrete event
        // This prevents merging behavior and treats each session as a separate event
        ri.insertEvent(SESSION_BUCKET_ID, startInstant, duration, data)

        // Off by default, also in release builds: the system log ends up in bug reports.
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "Inserted session event for ${session.appName}: ${SessionUtils.formatDuration(session.durationMs)} (${session.startTime} - ${session.endTime})")
    }

    /**
     * Insert session as discrete event with specific timestamp and duration
     */
    fun insertSessionEvent(
        packageName: String,
        appName: String,
        className: String = "",
        startTime: Long,
        durationMs: Long
    ) {
        val session = AppSession(
            packageName = packageName,
            appName = appName,
            className = className,
            startTime = startTime,
            endTime = startTime + durationMs
        )

        val ri = rustInterface() ?: return
        ri.createBucketHelper(SESSION_BUCKET_ID, "currentwindow")
        insertSessionAsEvent(session)

        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "Inserted individual session event for $appName: ${SessionUtils.formatDuration(durationMs)}")
    }

    /**
     * Clear all session events from the bucket (useful for testing)
     */
    fun clearSessionEvents() {
        // Note: There's no direct clear method in RustInterface
        // This is a placeholder for potential future implementation
        Log.w(TAG, "Clear session events not implemented - would require new RustInterface method")
    }

    /**
     * Get count of events in session bucket
     */
    fun getSessionEventCount(): Int {
        val ri = rustInterface() ?: return 0
        return try {
            ri.getEventsJSON(SESSION_BUCKET_ID).length()
        } catch (e: JSONException) {
            Log.e(TAG, "Could not read session events: ${e.message}")
            0
        }
    }
}
