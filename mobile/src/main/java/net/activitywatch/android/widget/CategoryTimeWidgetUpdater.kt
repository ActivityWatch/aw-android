package net.activitywatch.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.MainActivity
import net.activitywatch.android.R
import net.activitywatch.android.RustInterface
import net.activitywatch.android.utils.logicalDate
import net.activitywatch.android.utils.logicalDayWindow
import com.jakewharton.threetenabp.AndroidThreeTen
import org.json.JSONArray
import org.json.JSONObject
import org.threeten.bp.Instant
import org.threeten.bp.LocalTime
import org.threeten.bp.ZoneId
import org.threeten.bp.ZonedDateTime
import org.threeten.bp.format.DateTimeFormatter

private const val TAG = "CategoryTimeWidget"

// Bar chart dimensions
private const val BAR_WIDTH = 400
private const val BAR_HEIGHT = 24
private const val BAR_CORNER_RADIUS = 12f

// Fallback accent colors used when a category has no configured color in aw-webui
private val FALLBACK_ACCENT_COLORS = intArrayOf(
    Color.parseColor("#00BFA5"),  // Teal
    Color.parseColor("#7986CB"),  // Purple
    Color.parseColor("#42A5F5")   // Blue
)

/**
 * Utility object that updates the widget data.
 */
object CategoryTimeWidgetUpdater {

    private val DEFAULT_START_OF_DAY = LocalTime.of(4, 0)  // matches aw-webui default "04:00"

    // App row IDs
    private val appRowIds = intArrayOf(
        R.id.app_row_1,
        R.id.app_row_2,
        R.id.app_row_3
    )

    private val appNameIds = intArrayOf(
        R.id.app_name_1,
        R.id.app_name_2,
        R.id.app_name_3
    )

    private val appTimeIds = intArrayOf(
        R.id.app_time_1,
        R.id.app_time_2,
        R.id.app_time_3
    )

    private val appDotIds = intArrayOf(
        R.id.app_dot_1,
        R.id.app_dot_2,
        R.id.app_dot_3
    )

    /**
     * Today's data for the widget, loaded once per update pass and rendered to every
     * widget instance.
     */
    internal data class WidgetData(
        val categories: List<Pair<String, Long>>,
        val configuredColors: Map<String, String>,
        /** When app usage was last read (epoch millis): how current the totals are. */
        val usageReadAt: Long? = null,
    )

    /**
     * Update all instances of the widget
     */
    fun updateAllWidgets(context: Context) {
        val appWidgetManager = AppWidgetManager.getInstance(context)
        val componentName = ComponentName(context, CategoryTimeWidgetProvider::class.java)
        updateWidgets(context, appWidgetManager, appWidgetManager.getAppWidgetIds(componentName))
    }

    /**
     * Load today's data once and render it to [appWidgetIds].
     *
     * This blocks (JNI into the Rust datastore), so call it off the main thread. If the
     * datastore can't be read, every widget shows the "no data yet" state instead of throwing.
     */
    fun updateWidgets(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        Log.d(TAG, "Updating ${appWidgetIds.size} widget instances")
        if (appWidgetIds.isEmpty()) return
        val data = try {
            loadData(context)
        } catch (e: Exception) {
            Log.e(TAG, "Could not load widget data", e)
            null
        }
        render(context, appWidgetManager, appWidgetIds, data)
    }

    /**
     * Called when a widget broadcast's work failed or overran its budget.
     *
     * Only hide the loading spinner, for every kind of failure. This cleanup runs detached
     * and may still be inside a binder call when a later pass renders. A partial update
     * cannot replace that pass's totals, even if the cleanup's write lands last. A check
     * before a full update cannot close that race, and locking across binder calls would
     * let a stuck cleanup block fresh data. [updateWidgets] still renders "no data yet"
     * when loading data fails; a broadcast failure preserves the last rendered state.
     */
    fun onUpdateFailed(context: Context, failure: Throwable) {
        Log.e(TAG, "Widget update failed; preserving rendered data", failure)
        val appWidgetManager = AppWidgetManager.getInstance(context)
        val appWidgetIds = appWidgetManager.getAppWidgetIds(
            ComponentName(context, CategoryTimeWidgetProvider::class.java)
        )
        for (appWidgetId in appWidgetIds) {
            try {
                val views = RemoteViews(context.packageName, R.layout.widget_category_time)
                views.setViewVisibility(R.id.widget_loading_indicator, View.GONE)
                appWidgetManager.partiallyUpdateAppWidget(appWidgetId, views)
            } catch (e: Exception) {
                Log.e(TAG, "Could not hide the loading indicator on widget $appWidgetId", e)
            }
        }
    }

    private fun loadData(context: Context): WidgetData {
        // Initialize ThreeTenABP timezone data (required for widgets running in background)
        AndroidThreeTen.init(context)
        val ri = RustInterface(context)
        // Before the query: a read that finishes in between must not date older totals.
        val usageReadAt = AWPreferences(context).lastUsageReadAt()
        return WidgetData(
            categories = getCategoryTimesToday(ri),
            configuredColors = parseCategoryColors(ri.getSetting("classes")),
            usageReadAt = usageReadAt,
        )
    }

    /**
     * Render [data] to the given widgets, or the "no data yet" state when [data] is null.
     * Every instance shows the same thing, so the views and the bar chart are built once.
     * Never throws: a widget that can't be updated (e.g. removed meanwhile) is logged.
     */
    private fun render(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        data: WidgetData?
    ) {
        if (appWidgetIds.isEmpty()) return
        val views = try {
            buildViews(context, data)
        } catch (e: Exception) {
            Log.e(TAG, "Could not build widget views", e)
            return
        }
        for (appWidgetId in appWidgetIds) {
            try {
                appWidgetManager.updateAppWidget(appWidgetId, views)
                Log.d(TAG, "Widget $appWidgetId updated (${if (data == null) "no data" else "${data.categories.size} categories"})")
            } catch (e: Exception) {
                Log.e(TAG, "Could not update widget $appWidgetId", e)
            }
        }
    }

    private fun buildViews(context: Context, data: WidgetData?): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_category_time)
        val categoryData = data?.categories.orEmpty()
        val configuredColors = data?.configuredColors.orEmpty()
        val totalMillis = categoryData.sumOf { it.second }

        // Update total time (hours and minutes separately)
        val totalSeconds = totalMillis / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        views.setTextViewText(R.id.widget_hours, hours.toString())
        views.setTextViewText(R.id.widget_minutes, minutes.toString())

        // Draw and set the bar chart
        val barChartBitmap = createBarChartBitmap(context, categoryData, totalMillis, configuredColors)
        views.setImageViewBitmap(R.id.widget_bar_chart, barChartBitmap)

        // Update top 3 apps
        val topApps = categoryData.take(3)
        val dotColors = resolveBarColors(context, topApps.map { it.first }, configuredColors)

        for (i in 0 until 3) {
            if (i < topApps.size) {
                val (name, duration) = topApps[i]
                views.setTextViewText(appNameIds[i], name)
                views.setTextViewText(appTimeIds[i], formatDurationShort(duration))
                views.setInt(appDotIds[i], "setColorFilter", dotColors[i])
                views.setViewVisibility(appRowIds[i], View.VISIBLE)
            } else {
                views.setViewVisibility(appRowIds[i], View.GONE)
            }
        }

        // The time of the last usage read, not of this update: most updates only redraw
        // what is stored, so the current time would make old totals look current.
        val timestamp = when {
            data?.usageReadAt != null -> DateTimeFormatter.ofPattern("M/d, HH:mm")
                .format(Instant.ofEpochMilli(data.usageReadAt).atZone(ZoneId.systemDefault()))
            categoryData.isEmpty() -> context.getString(R.string.widget_no_data_yet)
            else -> ""  // totals from before the read time was stored; the next read fills it in
        }
        views.setTextViewText(R.id.widget_timestamp, timestamp)

        // Single tap on widget body → refresh
        val refreshIntent = Intent(context, CategoryTimeWidgetProvider::class.java).apply {
            action = ACTION_REFRESH
        }
        val refreshPendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            refreshIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_root, refreshPendingIntent)

        // Open-app button → launch MainActivity
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val launchPendingIntent = PendingIntent.getActivity(
            context,
            2,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_open_button, launchPendingIntent)

        // Ensure loading indicator is hidden
        views.setViewVisibility(R.id.widget_loading_indicator, View.GONE)
        return views
    }

        /**
         * Parse the aw-webui `classes` setting JSON into a map of top-level category
         * name → CSS hex color string (e.g. "#00BFA5").  Only top-level categories
         * (name array length == 1) are included.  Returns an empty map on any error.
         *
         * This function is kept free of Android APIs so it can be tested on the JVM.
         */
        internal fun parseCategoryColors(settingsJson: String): Map<String, String> {
            val result = mutableMapOf<String, String>()
            val v = settingsJson.trim()
            if (v == "null" || !v.startsWith("[")) return result
            try {
                val array = JSONArray(v)
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val nameArr = obj.optJSONArray("name") ?: continue
                    if (nameArr.length() != 1) continue  // only top-level categories
                    val name = nameArr.optString(0) ?: continue
                    val color = obj.optJSONObject("data")?.optString("color") ?: continue
                    if (color.isBlank()) continue
                    result[name] = color
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not parse classes setting for colors", e)
            }
            return result
        }

        private val SHORT_HEX = Regex("^#[0-9a-fA-F]{3,4}$")

        /**
         * Expand CSS short hex to the long form [Color.parseColor] accepts:
         * `#RGB` to `#RRGGBB`, and CSS `#RGBA` (alpha last) to Android's
         * `#AARRGGBB` (alpha first). aw-webui uses short hex for its defaults,
         * e.g. `COLOR_UNCAT = '#CCC'`. Other strings pass through unchanged.
         */
        internal fun expandShortHex(hex: String): String {
            if (!SHORT_HEX.matches(hex)) return hex
            val digits = hex.drop(1).map { "$it$it" }
            val argb = if (digits.size == 4) listOf(digits[3]) + digits.take(3) else digits
            return "#" + argb.joinToString("")
        }

        /**
         * aw-webui's old default colors mapped to the current ones, per top-level
         * category. aw-webui only swaps these when displaying, so the stored setting
         * keeps the old value. Keep in sync with `LEGACY_DEFAULT_COLORS` and
         * `defaultCategories` in aw-webui's src/util/classes.ts.
         */
        private val LEGACY_DEFAULT_COLORS = mapOf(
            "Work" to ("#0F0" to "#4ADE80"),
            "Media" to ("#F33" to "#F87171"),
            "Comms" to ("#9FF" to "#67E8F9")
        )

        /** Replace a category's own old default color; keep every other color. */
        private fun migrateLegacyDefaultColor(name: String, color: String): String {
            val (legacy, current) = LEGACY_DEFAULT_COLORS[name] ?: return color
            return if (color.equals(legacy, ignoreCase = true)) current else color
        }

        /**
         * Resolve the 4-element color array for the bar chart: top-3 category colors
         * (from configured settings, falling back to hardcoded defaults) + others color.
         * Silently skips invalid hex strings and uses the fallback.
         */
        internal fun resolveBarColors(
            context: Context,
            categoryNames: List<String>,
            configuredColors: Map<String, String>
        ): IntArray {
            val othersColor = ContextCompat.getColor(context, R.color.widget_bar_bg)
            val colors = IntArray(4) { i ->
                if (i < 3) {
                    val name = categoryNames.getOrNull(i)
                    val hex = name?.let { n ->
                        configuredColors[n]?.let { migrateLegacyDefaultColor(n, it) }
                    }
                    if (hex != null) {
                        try {
                            Color.parseColor(expandShortHex(hex))
                        } catch (_: IllegalArgumentException) {
                            Log.w(TAG, "Invalid color '$hex' for category '$name', using fallback")
                            FALLBACK_ACCENT_COLORS[i]
                        }
                    } else {
                        FALLBACK_ACCENT_COLORS[i]
                    }
                } else {
                    othersColor
                }
            }
            return colors
        }

        /**
         * Create a bitmap with the stacked bar chart
         */
        private fun createBarChartBitmap(
            context: Context,
            categoryData: List<Pair<String, Long>>,
            totalMillis: Long,
            configuredColors: Map<String, String> = emptyMap()
        ): Bitmap {
            val categoryNames = categoryData.take(3).map { it.first }
            val categoryColors = resolveBarColors(context, categoryNames, configuredColors)
            val bitmap = Bitmap.createBitmap(BAR_WIDTH, BAR_HEIGHT, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val paint = Paint().apply {
                isAntiAlias = true
                style = Paint.Style.FILL
            }

            // Clip canvas to rounded rect so both ends are always perfectly rounded
            val barRect = RectF(0f, 0f, BAR_WIDTH.toFloat(), BAR_HEIGHT.toFloat())
            val path = android.graphics.Path().apply {
                addRoundRect(barRect, BAR_CORNER_RADIUS, BAR_CORNER_RADIUS, android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(path)

            if (totalMillis == 0L || categoryData.isEmpty()) {
                paint.color = categoryColors[3]
                canvas.drawRect(barRect, paint)
                return bitmap
            }

            // Draw segments as simple rects — the clip handles rounding
            val top3 = categoryData.take(3)
            val top3Total = top3.sumOf { it.second }
            val othersTotal = totalMillis - top3Total
            var currentX = 0f

            for (i in top3.indices) {
                val segmentWidth = top3[i].second.toFloat() / totalMillis * BAR_WIDTH
                paint.color = categoryColors[i]
                canvas.drawRect(currentX, 0f, currentX + segmentWidth, BAR_HEIGHT.toFloat(), paint)
                currentX += segmentWidth
            }

            // Fill remaining width with "others" color to avoid gaps from float rounding
            if (othersTotal > 0 || currentX < BAR_WIDTH) {
                paint.color = categoryColors[3]
                canvas.drawRect(currentX, 0f, BAR_WIDTH.toFloat(), BAR_HEIGHT.toFloat(), paint)
            }

            return bitmap
        }

        /**
         * Parse the datastore's startOfDay JSON value into a LocalTime.
         * Native settings return null (unset) or a quoted string like "04:00" or "04:30".
         */
        internal fun parseStartOfDay(response: String): LocalTime {
            val v = response.trim()
            return when {
                v == "null" -> DEFAULT_START_OF_DAY
                v.startsWith("\"") -> {
                    val parts = v.trim('"').split(":")
                    val hour = parts.getOrNull(0)?.toIntOrNull() ?: return DEFAULT_START_OF_DAY
                    val minute = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    try {
                        LocalTime.of(hour, minute)
                    } catch (e: Exception) {
                        DEFAULT_START_OF_DAY
                    }
                }
                else -> DEFAULT_START_OF_DAY
            }
        }

        /**
         * Query today's category times, using the same day boundary as aw-webui.
         * Reads startOfDay directly from the datastore so the widget matches the Activity view
         * even when the authenticated HTTP server is unavailable.
         */
        private fun getCategoryTimesToday(ri: RustInterface): List<Pair<String, Long>> {
            val zone = ZoneId.systemDefault()
            val formatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
            val startOfDayTime = parseStartOfDay(ri.getSetting("startOfDay"))

            // Match aw-webui's day boundary: if current time is before startOfDay we're still
            // in the previous day's period (e.g. 3:45 AM with startOfDay=04:00 → "yesterday")
            val today = logicalDate(ZonedDateTime.now(zone), startOfDayTime)
            val (startOfDay, endOfDay) = logicalDayWindow(today, startOfDayTime, zone)

            val timeperiod = "[\"${formatter.format(startOfDay)}/${formatter.format(endOfDay)}\"]"
            Log.d(TAG, "Querying for timeperiod: $timeperiod (startOfDay=${startOfDayTime})")

            val result = ri.androidQuery(timeperiod)
            Log.d(TAG, "Query result length: ${result.length}")

            return parseCategories(result)
        }

        /**
         * Parse category events from the androidQuery response.
         *
         * Groups by the top-level category only (`$category[0]`), so subcategories roll
         * up into a single row (e.g. "Work > Programming" and "Work > Planning" both
         * contribute to "Work") and every "Uncategorized > *" subcategory collapses into
         * a single "Uncategorized" row. This matches the widget's compact display; the
         * Activity view's finer full-path grouping lives elsewhere.
         */
        internal fun parseCategories(jsonResult: String): List<Pair<String, Long>> {
            val categories = mutableMapOf<String, Double>()

            try {
                val resultArray = JSONArray(jsonResult)
                if (resultArray.length() == 0) return emptyList()

                val periodResult = resultArray.getJSONObject(0)
                val catEvents = periodResult.optJSONArray("cat_events") ?: return emptyList()

                for (i in 0 until catEvents.length()) {
                    val event = catEvents.getJSONObject(i)
                    val duration = event.optDouble("duration", 0.0)
                    val data = event.optJSONObject("data") ?: continue
                    
                    // Get category array from data
                    val categoryArray = data.optJSONArray("\$category")
                    if (categoryArray == null || categoryArray.length() == 0) continue

                    // Get top-level category (first element only)
                    val topLevelCategory = categoryArray.optString(0, "Uncategorized")

                    // Aggregate time by top-level category
                    categories[topLevelCategory] = categories.getOrDefault(topLevelCategory, 0.0) + duration
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing categories", e)
            }

            // Sort by duration descending and convert to milliseconds
            return categories.entries
                .sortedByDescending { it.value }
                .map { Pair(it.key, (it.value * 1000).toLong()) }
        }

        /**
         * Format duration in short format (e.g., "4 h 23 m" or "15 m")
         */
        private fun formatDurationShort(millis: Long): String {
            val totalSeconds = millis / 1000
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60

            return when {
                hours > 0 -> "${hours} h ${minutes} m"
                minutes > 0 -> "${minutes} m"
                else -> "<1 m"
            }
        }
}
