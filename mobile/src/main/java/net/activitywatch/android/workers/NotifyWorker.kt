package net.activitywatch.android.workers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.jakewharton.threetenabp.AndroidThreeTen
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.EXTRA_OPEN_ACTIVITY_VIEW
import net.activitywatch.android.MainActivity
import net.activitywatch.android.R
import net.activitywatch.android.RustInterface
import net.activitywatch.android.utils.logicalDate
import net.activitywatch.android.utils.logicalDayWindow
import net.activitywatch.android.watcher.SessionEventWatcher
import net.activitywatch.android.watcher.UsageStatsWatcher
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.threeten.bp.LocalDate
import org.threeten.bp.LocalTime
import org.threeten.bp.ZoneId
import org.threeten.bp.ZonedDateTime
import org.threeten.bp.format.DateTimeFormatter
import org.threeten.bp.format.DateTimeParseException

private const val TAG = "NotifyWorker"
private const val CHANNEL_ID = "aw_notify_channel"
private const val PREFS_NAME = "aw_notify_prefs"
private val DEFAULT_START_OF_DAY = LocalTime.of(4, 0)

// PendingIntent identity ignores extras and Intent launch flags, so a request code
// shared with another MainActivity PendingIntent resolves to that existing instance
// and silently drops our FLAG_ACTIVITY_CLEAR_TOP. Request codes already taken:
// 0 = BackgroundService foreground notification, 2 = CategoryTimeWidget open button.
private const val PENDING_INTENT_REQUEST_CODE = 1

// Mirrors desktop aw-notify CategoryAlert semantics.
// positive=true → "Goal reached!" title; false → "Time spent"
internal data class CategoryAlert(
    val category: String?,   // null = aggregate "All" time
    val label: String,
    val thresholdMinutes: List<Int>,
    val positive: Boolean = false
)

// The alerts that were on for everyone before notifications became opt-in. Only installs
// from that time still get them; new ones start with one editable Media suggestion
// (ActivityWatch/activitywatch#1435).
// Categories are the ones in the default categories of aw-webui and aw-server-rust.
internal val DEFAULT_ALERTS = listOf(
    CategoryAlert(null,                   "All",             listOf(60, 240, 480)),
    CategoryAlert("Work",                 "💼 Work",         listOf(60, 120, 240), positive = true),
    CategoryAlert("Media > Social Media", "🐦 Social Media", listOf(15, 60)),
    CategoryAlert("Media > Video",        "📺 Video",        listOf(30, 60)),
)

// Earlier defaults. No default category has these names, so they only fire for
// people who made their own "Twitter" or "YouTube" category.
private val OWN_CATEGORY_ALERTS = listOf(
    CategoryAlert("Twitter",  "🐦 Twitter", listOf(15, 60)),
    CategoryAlert("YouTube",  "📺 YouTube", listOf(30, 60)),
)

// What fires while the user has not configured alerts of their own.
private val BUILT_IN_ALERTS = DEFAULT_ALERTS + OWN_CATEGORY_ALERTS

// Writes every built-in alert, including the ones for people's own categories: once
// this list is stored, only the alerts in it fire.
private fun defaultAlertsJson(): JSONArray = JSONArray().apply {
    for (alert in BUILT_IN_ALERTS) {
        put(
            JSONObject()
                .put("category", alert.category ?: "All")
                .put("label", alert.label)
                .put("thresholds_minutes", JSONArray(alert.thresholdMinutes))
                .put("positive", alert.positive)
        )
    }
}

internal fun parseAlerts(json: String): List<CategoryAlert> = parseAlertArray(JSONArray(json), legacy = true)

private fun parseAlertArray(alerts: JSONArray, legacy: Boolean): List<CategoryAlert> =
    (0 until alerts.length()).mapNotNull { i ->
        val alert = alerts.getJSONObject(i)
        val rawCategory = if (alert.isNull("category")) null else alert.optString("category")
        val category = rawCategory?.takeUnless { it.isEmpty() || it == "All" }
        val label = if (alert.isNull("label")) {
            rawCategory ?: "All"
        } else {
            alert.optString("label").ifEmpty { rawCategory ?: "All" }
        }
        val thresholdsKey = if (legacy) "thresholdMinutes" else "thresholds_minutes"
        val thresholdsArray = alert.optJSONArray(thresholdsKey) ?: return@mapNotNull null
        val thresholds = (0 until thresholdsArray.length()).mapNotNull { j ->
            val minutes = thresholdsArray.opt(j)
            (minutes as? Number)?.takeIf {
                it.toDouble() > 0 && it.toDouble() % 1.0 == 0.0 && it.toLong() <= Int.MAX_VALUE
            }?.toInt()
        }
        if (thresholds.size != thresholdsArray.length() || thresholds.isEmpty()) return@mapNotNull null
        val positive = alert.optBoolean("positive", false)
        CategoryAlert(category, label, thresholds, positive)
    }

internal fun alertsFromSetting(json: String): List<CategoryAlert> {
    val value = json.trim()
    // Missing settings retain pre-migration behavior until
    // [notifyOptInMigrationValue] has written an explicit flag.
    if (value.isEmpty() || value == "null") return BUILT_IN_ALERTS

    return try {
        if (value.startsWith("[")) {
            parseAlerts(value)
        } else {
            val config = JSONObject(value)
            // Do not coerce strings/numbers into an opt-in decision. Missing is
            // the legacy state; explicit false or an invalid flag fails closed.
            if (config.has("enabled") && config.opt("enabled") != true) return emptyList()
            // Earlier versions of the opt-in migration stored only the flag for
            // upgraded installs, so these users still have the built-in alerts.
            if (config.opt("enabled") == true && !config.has("alerts")) return BUILT_IN_ALERTS
            parseAlertArray(config.getJSONArray("alerts"), legacy = false)
        }
    } catch (e: Exception) {
        emptyList()
    }
}

/**
 * The `aw-notify` setting to store once for the opt-in migration
 * (ActivityWatch/activitywatch#1435), or null when nothing should be written.
 *
 * A missing setting becomes an explicit flag and an `alerts` array: upgraded installs
 * keep their default-on alerts; fresh installs start disabled with one editable
 * Media/45-minute daily suggestion. An object with `alerts`
 * but without `enabled` predates the flag and was being honored, so it is marked
 * enabled. Objects without `alerts` previously failed closed and stay untouched,
 * as do explicit flags, legacy arrays, and malformed values.
 */
internal fun notifyOptInMigrationValue(current: String, isUpgrade: Boolean): String? {
    val value = current.trim()
    if (value.isEmpty() || value == "null") {
        return JSONObject()
            .put("enabled", isUpgrade)
            .put("alerts", if (isUpgrade) defaultAlertsJson() else JSONArray().put(
                JSONObject().put("category", "Media").put("label", JSONObject.NULL)
                    .put("thresholds_minutes", JSONArray().put(45)).put("positive", false)
            ))
            .toString()
    }
    if (!value.startsWith("{")) return null
    val config = try {
        JSONObject(value)
    } catch (e: JSONException) {
        return null
    }
    if (config.has("enabled") || !config.has("alerts")) return null
    return config.put("enabled", true).toString()
}

/**
 * Whether the opt-in migration should treat this install as an existing user.
 *
 * Install times alone read a backup restored onto a new phone as a fresh install, which
 * would turn that user's alerts off. A datastore that existed before this install first
 * opened it marks the restore (ActivityWatch/aw-android#405).
 */
internal fun notifyOptInIsUpgrade(installTimesShowUpgrade: Boolean, existingData: Boolean): Boolean =
    installTimesShowUpgrade || existingData

internal fun parseStartOfDay(response: String): LocalTime {
    val value = response.trim()
    val parts = if (value.startsWith('"') && value.endsWith('"')) {
        value.removeSurrounding("\"").split(':')
    } else {
        listOf(value) // Legacy integer hour
    }
    if (parts.size > 2) return DEFAULT_START_OF_DAY
    val hour = parts[0].toIntOrNull() ?: return DEFAULT_START_OF_DAY
    val minute = if (parts.size == 2) parts[1].toIntOrNull() ?: return DEFAULT_START_OF_DAY else 0
    return if (hour in 0..23 && minute in 0..59) LocalTime.of(hour, minute) else DEFAULT_START_OF_DAY
}

// Include thresholds in the pref key so state resets when configuration changes.
// A lowered threshold mid-day would otherwise be silently skipped because the old
// triggered value is higher than all new thresholds.
// Logical days of fired-threshold keys kept before [logicalDate]. Moving startOfDay later
// (e.g. 04:00 -> 06:00) can move the logical day back by one, and those keys must still
// be there so already-fired alerts don't fire again.
internal const val TRIGGERED_KEY_RETENTION_DAYS = 2L

// Keys recording thresholds fired on a logical day older than the retention window.
// Without pruning the preferences file gained keys every day, and SharedPreferences
// loads it whole. Keys whose date can't be parsed are left alone.
internal fun staleTriggeredKeys(keys: Collection<String>, logicalDate: LocalDate): List<String> {
    val oldestKept = logicalDate.minusDays(TRIGGERED_KEY_RETENTION_DAYS)
    return keys.filter { key ->
        if (!key.startsWith("triggered_")) return@filter false
        val date = try {
            LocalDate.parse(key.substringAfterLast('_'))
        } catch (e: DateTimeParseException) {
            return@filter false
        }
        date.isBefore(oldestKept)
    }
}

internal fun alertConfigHash(alert: CategoryAlert): Int =
    (alert.thresholdMinutes.toString() + alert.positive.toString())
        .hashCode().and(0x3FFFFFFF)

// Separator between category levels in alert keys, matching desktop aw-notify-rs.
internal const val CATEGORY_PATH_SEPARATOR = " > "

/**
 * Parse category durations from the androidQuery response.
 *
 * Aggregates over every level of the category path, like desktop aw-notify-rs
 * (`CategoryAggregation::AllLevels`): an event in `["Work", "Programming"]` adds
 * its duration to both `"Work"` and `"Work > Programming"`. Alert keys
 * ([CategoryAlert.category]) are matched against these paths, so a top-level
 * `"Work"` alert still includes every Work subcategory (as [DEFAULT_ALERTS]
 * expect), and a `"Work > Programming"` alert covers only that subtree.
 *
 * See ActivityWatch/aw-android#472 (subcategory alerts), #231 and #142.
 */
internal fun parseCategorySeconds(jsonResult: String): Map<String?, Double> {
    val categories = mutableMapOf<String?, Double>()
    var totalDuration = 0.0

    try {
        val resultArray = JSONArray(jsonResult)
        if (resultArray.length() == 0) return emptyMap()

        val periodResult = resultArray.getJSONObject(0)
        val catEvents = periodResult.optJSONArray("cat_events") ?: return emptyMap()

        for (i in 0 until catEvents.length()) {
            val event = catEvents.getJSONObject(i)
            val duration = event.optDouble("duration", 0.0)
            val data = event.optJSONObject("data") ?: continue
            val categoryArray = data.optJSONArray("\$category")
            if (categoryArray == null || categoryArray.length() == 0) continue

            val path = (0 until categoryArray.length()).map { categoryArray.optString(it) }
            for (depth in 1..path.size) {
                val key = path.subList(0, depth).joinToString(CATEGORY_PATH_SEPARATOR)
                categories[key] = (categories[key] ?: 0.0) + duration
            }
            totalDuration += duration
        }
    } catch (e: Exception) {
        Log.e(TAG, "Error parsing category JSON", e)
    }

    categories[null] = totalDuration  // aggregate "All" key
    return categories
}

internal interface NotifyBackend {
    fun checkServer()
    fun getSetting(key: String): String
    fun androidQuery(timeperiod: String): String
    fun ingestLatestUsage()
}

private class RustNotifyBackend(context: Context) : NotifyBackend {
    private val appContext = context.applicationContext
    private val ri = RustInterface(context)

    override fun checkServer() { ri.getBucketsJSON() }
    override fun getSetting(key: String): String = ri.getSetting(key)
    override fun androidQuery(timeperiod: String): String = ri.androidQuery(timeperiod)

    // Usage events otherwise reach the datastore only on the hourly (inexact) alarm, app
    // open or widget refresh, so alerts were judged against data up to an hour old.
    // processEventsSinceLastUpdate() skips if another ingestion run holds its lock.
    override fun ingestLatestUsage() {
        if (!UsageStatsWatcher.isUsageAllowed(appContext)) return
        SessionEventWatcher(appContext).processEventsSinceLastUpdate()
    }
}

class NotifyWorker internal constructor(
    context: Context,
    params: WorkerParameters,
    private val backend: NotifyBackend?,
    private val now: (ZoneId) -> ZonedDateTime = { ZonedDateTime.now(it) },
) : Worker(context, params) {
    // WorkManager uses this public two-argument constructor in production.
    constructor(context: Context, params: WorkerParameters) :
        this(context, params, null)

    override fun doWork(): Result {
        Log.i(TAG, "Starting category time notification check")
        // Service startup migrates settings asynchronously. Gate even previously
        // scheduled workers so a missing setting cannot enable defaults before
        // the fresh-install opt-out is successfully written.
        if (!AWPreferences(applicationContext).hasMigratedNotifyOptIn()) {
            Log.i(TAG, "Opt-in migration pending; retrying later")
            return Result.retry()
        }
        AndroidThreeTen.init(applicationContext)
        val backend = backend ?: RustNotifyBackend(applicationContext)

        // Check server availability before querying
        try {
            backend.checkServer()
        } catch (e: JSONException) {
            Log.w(TAG, "Server not reachable; retrying later")
            return Result.retry()
        }

        return try {
            val alerts = alertsFromSetting(backend.getSetting("aw-notify"))
            // Keep the periodic worker scheduled so enabling later takes effect,
            // but never query activity or create notifications when disabled.
            if (alerts.isEmpty()) return Result.success()
            try {
                backend.ingestLatestUsage()
            } catch (e: Exception) {
                // Still check thresholds against what is already stored.
                Log.w(TAG, "Failed to ingest usage events before checking thresholds", e)
            }
            val zone = ZoneId.systemDefault()
            val startOfDayTime = parseStartOfDay(backend.getSetting("startOfDay"))
            val date = logicalDate(now(zone), startOfDayTime)
            val categorySeconds = getCategorySecondsToday(backend, date, zone, startOfDayTime)
            checkAndNotify(categorySeconds, date, alerts)
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Error checking notification thresholds", e)
            Result.retry()
        }
    }

    private fun getCategorySecondsToday(
        backend: NotifyBackend,
        date: LocalDate,
        zone: ZoneId,
        startOfDayTime: LocalTime,
    ): Map<String?, Double> {
        val formatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val (startOfDay, endOfDay) = logicalDayWindow(date, startOfDayTime, zone)

        val timeperiod = "[\"${formatter.format(startOfDay)}/${formatter.format(endOfDay)}\"]"
        Log.d(TAG, "Querying timeperiod: $timeperiod")

        return parseCategorySeconds(backend.androidQuery(timeperiod))
    }

    private fun checkAndNotify(
        categorySeconds: Map<String?, Double>,
        logicalDate: LocalDate,
        alerts: List<CategoryAlert>,
    ) {
        ensureNotificationChannel()

        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dayKey = logicalDate.toString()

        val stale = staleTriggeredKeys(prefs.all.keys, logicalDate)
        if (stale.isNotEmpty()) {
            prefs.edit().apply { stale.forEach { remove(it) } }.apply()
        }

        for (alert in alerts) {
            val seconds = categorySeconds[alert.category] ?: 0.0
            val minutes = seconds / 60.0

            // Suppress re-firing thresholds already triggered this logical day.
            // Config hash ensures a new lower threshold isn't silently skipped when
            // the user reconfigures mid-day — the new hash produces a fresh key.
            val configHash = alertConfigHash(alert)
            val prefKey = "triggered_${alert.category}_${configHash}_$dayKey"
            val alreadyTriggeredMinutes = prefs.getInt(prefKey, 0)

            // Find the highest newly-crossed threshold
            val nextThreshold = alert.thresholdMinutes
                .filter { it > alreadyTriggeredMinutes && minutes >= it }
                .maxOrNull() ?: continue

            sendNotification(alert, nextThreshold, minutes)
            prefs.edit().putInt(prefKey, nextThreshold).apply()
            Log.i(TAG, "Fired alert: ${alert.label} at ${nextThreshold}min (actual: ${minutes.toInt()}min)")
        }
    }

    private fun sendNotification(alert: CategoryAlert, thresholdMinutes: Int, actualMinutes: Double) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val thresholdStr = formatDuration(thresholdMinutes)
        val actualStr = formatDuration(actualMinutes.toInt())
        // Upgraded installs still have built-in limits, which the user did not set.
        val body = if (alert.positive || alert in BUILT_IN_ALERTS) {
            "${alert.label}: $thresholdStr" +
                if (thresholdStr != actualStr) "  ($actualStr)" else ""
        } else {
            "You set a $thresholdMinutes-minute limit for ${alert.label}. You're at ${actualMinutes.toInt()} minutes."
        }

        // Open the activity/timeline view (same destination as the drawer
        // "Activity" item) when the notification is tapped. SINGLE_TOP lets an
        // already-running MainActivity receive onNewIntent instead of stacking.
        val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_ACTIVITY_VIEW, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            PENDING_INTENT_REQUEST_CODE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(
                applicationContext.getString(
                    if (alert.positive) R.string.notify_title_goal_reached
                    else R.string.notify_title_time_spent
                )
            )
            .setContentText(body)
            // Adaptive launcher mipmaps are not valid status-bar icons (alpha-only).
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        // Stable ID per alert so notifications update in-place rather than stacking
        val notifId = 1000 + (alert.category?.hashCode() ?: 0).and(0xFFFF)
        nm.notify(notifId, notification)
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                applicationContext.getString(R.string.notify_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = applicationContext.getString(R.string.notify_channel_description)
            }
            (applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun formatDuration(minutes: Int): String {
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }
}
