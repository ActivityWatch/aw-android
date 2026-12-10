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

const val SESSION_BUCKET_ID = "aw-watcher-android"
const val UNLOCK_BUCKET_ID = "aw-watcher-android-unlock"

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

        // How long a caller waits for another ingest to finish before failing its own batch.
        // Bounded so a stuck ingest can't pin a WorkManager or broadcast thread indefinitely.
        @Volatile internal var lockWaitMillis = 30_000L
    }

    /**
     * The batch did not run, or stopped before querying session and unlock history: a
     * cursor could not be read, or another ingest held the lock for too long. Distinct from a
     * successful batch that found nothing new, so workers retry instead of reporting success.
     */
    class IngestFailedException(message: String, cause: Throwable? = null) : Exception(message, cause)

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
            try {
                val result = processEventsSinceLastUpdate()
                Log.w(TAG, "Finished SendSessionEventTask, sent $result session events")
            } catch (e: IngestFailedException) {
                // Callers (MainActivity, widget, alarm) then show what is already stored; the
                // periodic EventParsingWorker retries the batch.
                Log.e(TAG, "Session event batch failed", e)
            }
        }
    }

    private fun rustInterface(): RustInterface? = rust.await()

    // Data of the last stored session, reused when that session is emitted again so the
    // server merge (which needs identical data) extends it. Re-deriving it would read the
    // app's current label, which a language change or app update can alter, and the
    // replay would then be inserted as a second copy.
    private var lastStoredData: JSONObject? = null

    private class Cursor(val event: JSONObject?, val start: Instant)

    private val recovery by lazy {
        context.applicationContext.getSharedPreferences("session-ingest-recovery", Context.MODE_PRIVATE)
    }

    /**
     * Resume inclusively only from the newest stored event, which the server can extend.
     * Falling back to an older event replays it through a newest-only merge and duplicates it.
     *
     * If the newest start is unreadable, preserve the rows and persist a recovery boundary
     * at now. This deliberately forgoes ambiguous retained history rather than inflating
     * totals or permanently stalling collection. Keep that boundary across watcher/process
     * restarts until a newer readable event takes over; do not advance it on every retry.
     */
    private fun readCursor(bucketId: String): Cursor? {
        val ri = rustInterface() ?: return null
        val events = try {
            ri.getEventsJSON(bucketId, limit = 1)
        } catch (e: JSONException) {
            // Distinct from an empty bucket: the read failed, so the caller must not treat
            // this as "no session stored yet" and re-derive one.
            throw IngestFailedException("Could not read the last event from '$bucketId'", e)
        }
        if (events.length() == 0) {
            // A deleted/recreated bucket is genuinely empty and can backfill normally.
            // Retry removal even when a previous failed commit removed the in-memory key.
            if (!recovery.edit().remove(bucketId).commit()) {
                throw IngestFailedException("Could not clear recovery boundary for '$bucketId'")
            }
            return null
        }
        val event = events.optJSONObject(0)
        val start = event?.let { parseAwTimestamp(it.optString("timestamp")) }
        val boundary = if (recovery.contains(bucketId)) recovery.getLong(bucketId, 0L) else null
        if (start != null && (boundary == null || start.toEpochMilli() >= boundary)) {
            if (boundary != null && !recovery.edit().remove(bucketId).commit()) {
                throw IngestFailedException("Could not clear recovery boundary for '$bucketId'")
            }
            return Cursor(event, start)
        }
        val resume = boundary ?: System.currentTimeMillis()
        // Retry persistence even for an existing value: commit() updates the in-memory
        // preferences before reporting a disk failure, so contains() alone proves nothing.
        if (!recovery.edit().putLong(bucketId, resume).commit()) {
            throw IngestFailedException("Could not save recovery boundary for '$bucketId'")
        }
        if (boundary == null) {
            Log.e(TAG, "Unreadable newest start in '$bucketId'; resuming at $resume without backfill")
        }
        return Cursor(null, Instant.ofEpochMilli(resume))
    }

    /**
     * Synchronously process events since last update.
     *
     * If another ingest is running, waits for it (up to [lockWaitMillis]) and then runs its
     * own batch, so a caller that awaits this has its events persisted when it returns.
     *
     * @return the number of session events sent.
     * @throws IngestFailedException when the batch could not run. Session and unlock history
     *   was not queried; screen-state ingest (Android 10+) may already have run.
     */
    fun processEventsSinceLastUpdate(): Int {
        val acquired = try {
            lock.tryLock(lockWaitMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IngestFailedException("Interrupted while waiting for session ingest", e)
        }
        if (!acquired) {
            throw IngestFailedException("Another session ingest held the lock for over ${lockWaitMillis}ms")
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
        // lookup is not an empty bucket: fail this batch rather than replay from zero.
        val sessionCursor = readCursor(SESSION_BUCKET_ID)
        val lastUnlock = readCursor(UNLOCK_BUCKET_ID)?.start
        lastStoredData = sessionCursor?.event?.optJSONObject("data")
        lastUpdated = sessionCursor?.start
        Log.w(TAG, "lastUpdated: ${lastUpdated?.toString() ?: "never"}")

        val startTimestamp = nextQueryStartTimestamp()
        val storedStart = lastUpdated?.toEpochMilli()
        // Unlocks need their own cursor. Resuming them from the last *session* start
        // re-sent every unlock since then on each run, and the server only merges a
        // heartbeat into the newest event, so all but the last were inserted again.
        val batch = sessionParser.parseSessionsAndUnlocksSince(
            startTimestamp, queryStartAfter(lastUnlock), storedStart
        )
        val sessions = batch.sessions
        val unlockTimestamps = batch.unlockTimestamps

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

        Log.d(TAG, "Inserted session event for ${session.appName}: ${SessionUtils.formatDuration(session.durationMs)} (${session.startTime} - ${session.endTime})")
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

        Log.d(TAG, "Inserted individual session event for $appName: ${SessionUtils.formatDuration(durationMs)}")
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
