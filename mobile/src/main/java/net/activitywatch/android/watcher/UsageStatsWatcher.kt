package net.activitywatch.android.watcher

import android.Manifest
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.*
import android.os.Build.VERSION
import android.os.Build.VERSION_CODES
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import net.activitywatch.android.OffThreadInit
import net.activitywatch.android.RustInterface
import net.activitywatch.android.models.Event
import net.activitywatch.android.watcher.SessionEventWatcher
import org.json.JSONException
import org.json.JSONObject
import org.threeten.bp.DateTimeUtils
import org.threeten.bp.Instant
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Single source of truth lives in SessionEventWatcher; alias here so the two watchers
// can never drift to different bucket names.
const val bucket_id = SESSION_BUCKET_ID
const val unlock_bucket_id = UNLOCK_BUCKET_ID

class UsageStatsWatcher constructor(val context: Context) {
    // Same off-thread init as WebWatcher/MediaWatcher (aw-android#262): constructing
    // RustInterface on MainActivity / AlarmReceiver / TestFragment blocked those
    // callers on loadLibrary + JNI initialize even when they only wanted setupAlarm().
    // Lazy so setupAlarm() does not start JNI at all; session mode never uses [rust].
    private val rust by lazy {
        OffThreadInit(
            threadName = "UsageStatsWatcher-init",
            logTag = TAG,
        ) { RustInterface(context.applicationContext) }
    }
    private val sessionWatcher by lazy { SessionEventWatcher(context) }

    var lastUpdated: Instant? = null
    var useSessionBasedEvents = true // Toggle between individual events and session-based events


    enum class PermissionStatus {
        GRANTED, DENIED, CANNOT_BE_GRANTED
    }

    companion object {
        const val TAG = "UsageStatsWatcher"

        fun isUsageAllowed(context: Context): Boolean {
            // https://stackoverflow.com/questions/27215013/check-if-my-application-has-usage-access-enabled
            val applicationInfo: ApplicationInfo = try {
                context.packageManager.getApplicationInfo(context.packageName, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                Log.e(TAG, e.toString())
                return false
            }

            return getUsageStatsPermissionsStatus(context)
        }

        fun isAccessibilityAllowed(context: Context): Boolean {
            return getAccessibilityPermissionStatus(context)
        }

        private fun getUsageStatsPermissionsStatus(context: Context): Boolean {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
           return if (mode == AppOpsManager.MODE_DEFAULT) context.checkCallingOrSelfPermission(
                    Manifest.permission.PACKAGE_USAGE_STATS
                ) == PackageManager.PERMISSION_GRANTED else mode == AppOpsManager.MODE_ALLOWED
        }

        private fun getAccessibilityPermissionStatus(context: Context): Boolean {
            // https://stackoverflow.com/a/54839499/4957939
            val accessibilityManager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            val accessibilityServices = accessibilityManager.getEnabledAccessibilityServiceList(
                AccessibilityEvent.TYPES_ALL_MASK)
            return accessibilityServices.any {
                isOwnAccessibilityService(
                    servicePackageName = it.resolveInfo?.serviceInfo?.packageName,
                    serviceId = it.id,
                    appPackageName = context.packageName,
                )
            }
        }
    }

    private fun getUSM(): UsageStatsManager? {
        val usageIsAllowed = isUsageAllowed(context)

        return if (usageIsAllowed) {
            // Get UsageStatsManager stuff
            val usm: UsageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            usm
        } else {
            Log.w(TAG, "Was not allowed access to UsageStats, enable in settings.")

            // Unused, deprecated in favor of OnboardingActivity
            /*
            Handler(Looper.getMainLooper()).post {
                // Create an alert dialog to inform the user
                AlertDialog.Builder(context)
                    .setTitle("ActivityWatch needs Usage Access")
                    .setMessage("This gives ActivityWatch access to your device use data, which is required for the basic functions of the application.\n\nWe respect your privacy, no data leaves your device.")
                    .setPositiveButton("Continue") { _, _ ->
                        context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    }
                    .setNegativeButton("Cancel") { dialog, _ ->
                        dialog.cancel()
                        System.exit(0)
                    }
                    .show()
            }
             */
            null
        }
    }

    private var alarmMgr: AlarmManager? = null
    private lateinit var alarmIntent: PendingIntent

    fun setupAlarm() {
        alarmMgr = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmIntent = Intent(context, AlarmReceiver::class.java).let { intent ->
            intent.action = "net.activitywatch.android.watcher.LOG_DATA"
            PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        }

        val interval = AlarmManager.INTERVAL_HOUR   // Or if testing: AlarmManager.INTERVAL_HOUR / 60
        alarmMgr?.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME,
            SystemClock.elapsedRealtime() + interval,
            interval,
            alarmIntent
        )
    }


    fun queryUsage() {
        val usm = getUSM() ?: return

        // Print per application
        val usageStats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, 0, Long.MAX_VALUE)
        Log.i(TAG, "usageStats.size=${usageStats.size}")
        for(e in usageStats) {
            Log.i(TAG, "${e.packageName}: ${e.totalTimeInForeground/1000}")
        }
    }

    private fun rustInterface(): RustInterface? = rust.await()

    private fun getLastEvent(): JSONObject? {
        val ri = rustInterface() ?: return null
        val events = try {
            ri.getEventsJSON(bucket_id, limit=1)
        } catch (e: JSONException) {
            // A failed read must not look like an empty bucket: the caller would treat
            // it as "no previous event" and re-send a heartbeat for time already stored.
            Log.e(TAG, "Could not read the last event from '$bucket_id': ${e.message}")
            throw e
        }
        return if (events.length() == 1) {
            //Log.d(TAG, "Last event: ${events[0]}")
            events[0] as JSONObject
        } else {
            Log.w(TAG, "More or less than one event was retrieved when trying to get last event, actual length: ${events.length()}")
            null
        }
    }

    // TODO: Maybe return end of event instead of start?
    private fun getLastEventTime(): Instant? {
        val lastEvent = getLastEvent()
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "Last event: $lastEvent")

        return if(lastEvent != null) {
            val timestampString = lastEvent.getString("timestamp")
            parseAwTimestamp(timestampString)
                ?: run {
                    Log.e(TAG, "Unable to parse timestamp: $timestampString")
                    null
                }
        } else {
            null
        }
    }

    private inner class SendHeartbeatsTask : AsyncTask<URL, Instant, Int>() {
        override fun doInBackground(vararg urls: URL): Int? {
            Log.i(TAG, "Sending heartbeats...")
            val ri = rustInterface() ?: run {
                Log.w(TAG, "RustInterface not ready; skipping heartbeat send")
                return 0
            }

            // TODO: Use other bucket type when support for such a type has been implemented in aw-webui
            ri.createBucketHelper(bucket_id, "currentwindow")
            ri.createBucketHelper(unlock_bucket_id, "os.lockscreen.unlocks")
            lastUpdated = try {
                getLastEventTime()
            } catch (e: JSONException) {
                Log.w(TAG, "Skipping heartbeat batch after a failed cursor read", e)
                return 0
            }
            Log.w(TAG, "lastUpdated: ${lastUpdated?.toString() ?: "never"}")

            val usm = getUSM() ?: return 0

            // Store activities here that have had a RESUMED but not a PAUSED event.
            // (to handle out-of-order events)
            //val activeActivities = [];

            // TODO: Fix issues that occur when usage stats events are out of order (RESUME before PAUSED)
            var heartbeatsSent = 0
            // Private intervals (#385). Legacy heartbeats carry pulsetime 24h on ACTIVITY_PAUSED,
            // so an identically-labelled RESUMED after a short pause lands inside
            // `last.end + pulsetime` and merges straight across the excluded gap. The first
            // event inserted after a gap therefore uses insertEvent (pulsetime 0). Starting
            // in that mode whenever intervals exist is the conservative direction for a
            // privacy filter: at worst one merge into an older event is skipped.
            // Bound the query BEFORE sampling intervals. A pause recorded after the snapshot
            // cannot expose newer Android events through an otherwise unbounded query.
            val queryUntil = System.currentTimeMillis()
            val pauseIntervals = PauseIntervalStore(context).loadOrMigrate(
                flagPaused = net.activitywatch.android.AWPreferences(context).isLiveCollectionPaused(),
                nowMs = queryUntil,
            )
            val queryFrom = lastUpdated?.toEpochMilli() ?: 0L
            // Timestamp of the previously inserted event (or the resume cursor). The merge
            // guard is computed per event from this, not from a flag consumed once: a pause
            // can contain no Android events at all (pause and resume without leaving
            // ActivityWatch), in which case a flag would be spent on the pre-pause event and
            // the post-pause one would merge across the gap with pulsetime 24h.
            var lastInsertedAt = queryFrom
            val usageEvents = usm.queryEvents(queryFrom, queryUntil)
            nextEvent@ while(usageEvents.hasNextEvent()) {
                val event = UsageEvents.Event()
                usageEvents.getNextEvent(event)

                // Nothing inside a private interval may reach the bucket: not the unlock
                // point, not the activity, not a heartbeat that could extend an older event
                // into the interval.
                if (PauseIntervals.isExcluded(pauseIntervals, event.timeStamp)) {
                    continue@nextEvent
                }

                // Log screen unlock
                if(event.eventType !in arrayListOf(UsageEvents.Event.ACTIVITY_RESUMED, UsageEvents.Event.ACTIVITY_PAUSED)) {
                    if(event.eventType == UsageEvents.Event.KEYGUARD_HIDDEN){
                        val timestamp = DateTimeUtils.toInstant(java.util.Date(event.timeStamp))
                        // NOTE: getLastEventTime() returns the last time of an event from  the activity bucket(bucket_id)
                        // Therefore, if an unlock happens after last event from main bucket, unlock event will get sent twice.
                        // Fortunately not an issue because identical events will get merged together (see heartbeats)
                        ri.heartbeatHelper(unlock_bucket_id, timestamp, 0.0, JSONObject(), 0.0)
                    }
                    // Not sure which events are triggered here, so we use a (probably safe) fallback
                    //Log.d(TAG, "Rare eventType: ${event.eventType}, skipping")
                    continue@nextEvent
                }

                // Log activity
                val awEvent = Event.fromUsageEvent(event, context, includeClassname = true)
                val mergePulsetime: Double
                when(event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> {
                        // ACTIVITY_RESUMED: Activity was opened/reopened
                        mergePulsetime = 1.0
                    }
                    UsageEvents.Event.ACTIVITY_PAUSED -> {
                        // ACTIVITY_PAUSED: Activity was moved to background
                        mergePulsetime = 24 * 60 * 60.0   // 24h, we will assume events should never grow longer than that
                    }
                    else -> {
                        Log.w(TAG, "This should never happen!")
                        continue@nextEvent
                    }
                }

                // pulsetime 0 stops the server from bridging the gap: it merges only
                // exactly-adjacent events, which an excluded interval cannot produce.
                val pulsetime =
                    if (PauseIntervals.crossesPause(pauseIntervals, lastInsertedAt, event.timeStamp)) 0.0
                    else mergePulsetime
                lastInsertedAt = event.timeStamp

                ri.heartbeatHelper(bucket_id, awEvent.timestamp, awEvent.duration, awEvent.data, pulsetime)
                if(heartbeatsSent % 100 == 0) {
                    publishProgress(awEvent.timestamp)
                }
                heartbeatsSent++
            }
            return heartbeatsSent
        }

        override fun onProgressUpdate(vararg progress: Instant) {
            lastUpdated = progress[0]
            Log.i(TAG, "Progress: ${lastUpdated.toString()}")
            // The below is useful in testing, but otherwise just noisy.
            //Toast.makeText(context, "Logging data, progress: $lastUpdated", Toast.LENGTH_LONG).show()
        }

        override fun onPostExecute(result: Int?) {
            Log.w(TAG, "Finished SendHeartbeatTask, sent $result events")
            // The below is useful in testing, but otherwise just noisy.
            /*
            if(result != 0) {
                Toast.makeText(context, "Completed logging of data! Logged events: $result", Toast.LENGTH_LONG).show()
            }
            */
        }
    }

    /***
     * Returns the number of events sent
     */
    @Deprecated(
        "Use sendHeartbeatsSuspend() from a coroutine scope. In session mode this is a no-op; " +
            "callers should switch to the suspend variant to avoid silent data loss.",
        ReplaceWith("sendHeartbeatsSuspend()")
    )
    fun sendHeartbeats() {
        if (!useSessionBasedEvents) {
            Log.w(TAG, "Starting SendHeartbeatTask (individual events)")
            SendHeartbeatsTask().execute()
        }
    }

    /**
     * Awaitable variant — use when the caller needs to wait for events to be persisted
     * before querying (e.g. widget refresh).
     *
     * In legacy mode (useSessionBasedEvents=false) this is intentionally a no-op because
     * SendHeartbeatsTask is not awaitable; callers on the legacy path should use sendHeartbeats().
     */
    suspend fun sendHeartbeatsSuspend() {
        if (useSessionBasedEvents) {
            // Dispatch to IO before touching the lazy sessionWatcher so its construction
            // (and the nested SessionEventWatcher.rust OffThreadInit) never runs on the
            // main thread, even when called from lifecycleScope.launch (Dispatchers.Main.immediate).
            withContext(Dispatchers.IO) {
                sessionWatcher.sendSessionEventsSuspend()
            }
        }
        // Legacy SendHeartbeatsTask path is not awaitable; skip for widget use case.
    }

    /**
     * Send session-based events for today only
     */
    /**
     * Enable or disable session-based events
     */
    fun setSessionBasedEvents(enabled: Boolean) {
        useSessionBasedEvents = enabled
        Log.i(TAG, "Session-based events ${if (enabled) "enabled" else "disabled"}")
    }

    /**
     * Enable discrete event insertion mode (recommended for accuracy)
     */
    fun enableDiscreteEventMode() {
        setSessionBasedEvents(true)
        Log.i(TAG, "Switched to discrete event insertion mode (insert_event with pulsetime=0)")
    }

    /**
     * Enable heartbeat mode (traditional merging behavior)
     */
    fun enableHeartbeatMode() {
        setSessionBasedEvents(false)
        Log.i(TAG, "Switched to heartbeat mode (traditional event merging)")
    }

    /**
     * Check if currently using discrete events
     */
    fun isUsingDiscreteEvents(): Boolean = useSessionBasedEvents

}

internal fun isOwnAccessibilityService(
    servicePackageName: String?,
    serviceId: String?,
    appPackageName: String,
): Boolean {
    if (!servicePackageName.isNullOrEmpty()) {
        return servicePackageName == appPackageName
    }
    val idPkg = serviceId?.substringBefore('/', missingDelimiterValue = "") ?: return false
    return idPkg == appPackageName
}
