package net.activitywatch.android.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import net.activitywatch.android.R
import net.activitywatch.android.watcher.UsageStatsWatcher

private const val TAG = "CategoryTimeWidget"
internal const val ACTION_REFRESH = "net.activitywatch.android.widget.ACTION_REFRESH"
const val ACTION_PERIODIC_UPDATE = "net.activitywatch.android.widget.ACTION_PERIODIC_UPDATE"
private const val UPDATE_INTERVAL_MS = 5 * 60 * 1000L // 5 minutes

/**
 * Widget provider for displaying category time stats.
 * Updates are handled every 5 mins by an AlarmManager alarm and every 30 mins by
 * Android's widget update mechanism. Every broadcast's async work goes through
 * [AsyncBroadcast], which finishes the PendingResult exactly once and never throws.
 */
class CategoryTimeWidgetProvider internal constructor(
    private val requestUpdateFn: (Context, Boolean) -> kotlinx.coroutines.Deferred<Unit>,
) : AppWidgetProvider() {

    constructor() : this(::requestUpdate)

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        Log.d(TAG, "onUpdate called for ${appWidgetIds.size} widgets")
        // Restore the periodic alarm after reboot (Android calls onUpdate for existing widgets on boot).
        schedulePeriodicUpdates(context)
        val pendingResult = goAsync()
        AsyncBroadcast.launch(
            finish = { pendingResult?.finish() },
            onFailure = { CategoryTimeWidgetUpdater.onUpdateFailed(context, it) },
        ) { requestUpdateFn(context, false) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> {
                Log.d(TAG, "Refresh button clicked - re-parsing usage events and updating widgets")

                val appWidgetManager = AppWidgetManager.getInstance(context)
                val componentName = ComponentName(context, CategoryTimeWidgetProvider::class.java)
                val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)

                // Show loading indicator while async work runs
                for (appWidgetId in appWidgetIds) {
                    showLoadingState(context, appWidgetManager, appWidgetId)
                }

                // goAsync() extends BroadcastReceiver lifetime past onReceive() return
                val pendingResult = goAsync()
                AsyncBroadcast.launch(
                    finish = { pendingResult?.finish() },
                    onFailure = { CategoryTimeWidgetUpdater.onUpdateFailed(context, it) },
                ) { requestUpdateFn(context, true) }
            }
            ACTION_PERIODIC_UPDATE -> {
                if (!isDeviceInteractive(context)) {
                    Log.d(TAG, "Skipping periodic widget update while display is non-interactive")
                    try {
                        reconcilePeriodicUpdates(context)
                    } catch (e: Exception) {
                        Log.e(TAG, "Could not reschedule the periodic widget update", e)
                    }
                    return
                }
                Log.d(TAG, "Periodic update triggered by AlarmManager")
                val pendingResult = goAsync()
                AsyncBroadcast.launch(
                    finish = {
                        // Reschedule the next alarm only while at least one widget is still placed;
                        // onDisabled() or a concurrent re-add (onEnabled/onUpdate) is serialized
                        // through reconcilePeriodicUpdates under alarmLock.
                        try {
                            reconcilePeriodicUpdates(context)
                        } catch (e: Exception) {
                            Log.e(TAG, "Could not reschedule the periodic widget update", e)
                        }
                        pendingResult?.finish()
                    },
                    onFailure = { CategoryTimeWidgetUpdater.onUpdateFailed(context, it) },
                ) { requestUpdateFn(context, false) }
            }
        }
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        Log.d(TAG, "Widget enabled - scheduling 5-minute background updates")
        schedulePeriodicUpdates(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        Log.d(TAG, "Widget disabled - cancelling background updates")
        cancelPeriodicUpdates(context)
    }

    companion object {
        /**
         * What a widget broadcast asks for. Every pass renders all current widget ids, so
         * requests only differ in whether usage events are re-parsed first.
         */
        private data class WidgetRequest(val context: Context, val refreshUsage: Boolean)

        /**
         * Shared by every widget broadcast: one update pass at a time, so passes stuck in
         * the datastore can't pile up, and requests that arrive meanwhile are merged into
         * one follow-up pass instead of being dropped.
         */
        private val widgetUpdates = CoalescingWorker<WidgetRequest>(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            merge = { a, b -> a.copy(refreshUsage = a.refreshUsage || b.refreshUsage) },
            process = { request ->
                if (request.refreshUsage) {
                    try {
                        // Await event persistence before updating the widget
                        UsageStatsWatcher(request.context).sendHeartbeatsSuspend()
                        Log.d(TAG, "Usage events re-parsed; updating widgets")
                    } catch (e: Exception) {
                        // Still show whatever is already stored.
                        Log.e(TAG, "Error re-parsing usage events", e)
                    }
                }
                CategoryTimeWidgetUpdater.updateAllWidgets(request.context)
            },
        )

        private fun requestUpdate(context: Context, refreshUsage: Boolean) =
            widgetUpdates.submit(WidgetRequest(context.applicationContext, refreshUsage))

        /**
         * Show loading state - show spinner
         */
        private fun showLoadingState(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_category_time)
            views.setViewVisibility(R.id.widget_loading_indicator, View.VISIBLE)
            // Keep the cached totals and tap bindings if refresh fails or the host rebuilds.
            appWidgetManager.partiallyUpdateAppWidget(appWidgetId, views)
            Log.d(TAG, "Showing loading indicator for widget $appWidgetId")
        }

        // Serializes widget-count inspection + alarm mutation across onEnabled, onDisabled,
        // onUpdate, and ACTION_PERIODIC_UPDATE's IO completion callback so a finishing empty
        // check cannot pause and cancel an alarm just armed by a newly placed widget.
        private val alarmLock = Any()

        internal fun reconcilePeriodicUpdates(context: Context) {
            synchronized(alarmLock) {
                val appWidgetManager = AppWidgetManager.getInstance(context)
                val ids = appWidgetManager.getAppWidgetIds(
                    ComponentName(context, CategoryTimeWidgetProvider::class.java)
                )
                if (ids.isNotEmpty()) {
                    schedulePeriodicUpdates(context)
                } else {
                    cancelPeriodicUpdates(context)
                }
            }
        }

        private fun getUpdateIntent(context: Context): PendingIntent {
            val intent = Intent(context, CategoryTimeWidgetProvider::class.java).apply {
                action = ACTION_PERIODIC_UPDATE
            }
            return PendingIntent.getBroadcast(
                context,
                1,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        internal fun isDeviceInteractive(context: Context): Boolean =
            context.getSystemService(PowerManager::class.java)?.isInteractive != false

        fun schedulePeriodicUpdates(context: Context) {
            synchronized(alarmLock) {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pendingIntent = getUpdateIntent(context)
                val triggerAt = SystemClock.elapsedRealtime() + UPDATE_INTERVAL_MS

                // Non-wakeup ELAPSED_REALTIME: never wake a sleeping/Doze CPU while the screen
                // is off; Android delivers a due alarm on the next wakeup.
                val canScheduleExact =
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
                if (canScheduleExact) {
                    try {
                        alarmManager.setExact(
                            AlarmManager.ELAPSED_REALTIME,
                            triggerAt,
                            pendingIntent,
                        )
                        Log.d(TAG, "Scheduled exact non-wakeup widget update in 5 minutes")
                        return
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Exact alarm denied; falling back to inexact one-shot alarm", e)
                    }
                }
                alarmManager.set(
                    AlarmManager.ELAPSED_REALTIME,
                    triggerAt,
                    pendingIntent,
                )
                Log.d(TAG, "Scheduled inexact non-wakeup widget update in 5 minutes")
            }
        }

        fun cancelPeriodicUpdates(context: Context) {
            synchronized(alarmLock) {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pendingIntent = getUpdateIntent(context)
                alarmManager.cancel(pendingIntent)
                Log.d(TAG, "Cancelled AlarmManager periodic updates")
            }
        }
    }
}
