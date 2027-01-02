package net.activitywatch.android.widget

import android.app.AlarmManager
import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.PowerManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import net.activitywatch.android.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CategoryTimeWidgetAlarmTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        CategoryTimeWidgetProvider.cancelPeriodicUpdates(app)
    }

    @After
    fun tearDown() {
        CategoryTimeWidgetProvider.cancelPeriodicUpdates(app)
    }

    private fun hasPeriodicWidgetAlarm(): Boolean {
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return shadowOf(alarmManager).scheduledAlarms.any { alarm ->
            shadowOf(alarm.operation).savedIntent.action == ACTION_PERIODIC_UPDATE
        }
    }

    @Test
    fun reconcilePeriodicUpdates_whenNoWidgetsRemain_cancelsAlarm() {
        CategoryTimeWidgetProvider.schedulePeriodicUpdates(app)
        assertTrue(hasPeriodicWidgetAlarm())

        CategoryTimeWidgetProvider.reconcilePeriodicUpdates(app)

        assertFalse("Periodic alarm must be cancelled when 0 widgets remain", hasPeriodicWidgetAlarm())
    }

    @Test
    fun reconcilePeriodicUpdates_serializedWithConcurrentWidgetAdd_preservesNewWidgetAlarm() {
        // Reproduce the exact IO-finish vs concurrent widget-placement race:
        // 1. reconcilePeriodicUpdates reads 0 placed widgets and enters cancelPeriodicUpdates.
        // 2. While paused before cancelling, a new widget is added (invoking onEnabled/onUpdate).
        // With alarmLock, onEnabled/onUpdate block until the empty-widget cancellation completes
        // and then arm the new widget's alarm instead of having its alarm wiped afterward.
        val enteredCancel = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        var finishError: Throwable? = null
        var addError: Throwable? = null

        val pausingContext = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.ALARM_SERVICE) {
                    enteredCancel.countDown()
                    check(releaseCancel.await(5, TimeUnit.SECONDS))
                }
                return super.getSystemService(name)
            }
        }

        val finishThread = thread(name = "periodic-finish-io") {
            try {
                CategoryTimeWidgetProvider.reconcilePeriodicUpdates(pausingContext)
            } catch (t: Throwable) {
                finishError = t
            }
        }
        assertTrue(enteredCancel.await(5, TimeUnit.SECONDS))

        // ShadowAppWidgetManager.createWidget registers the widget ID and dispatches
        // CategoryTimeWidgetProvider.onEnabled/onUpdate on addWidgetThread.
        val addWidgetThread = thread(name = "widget-add") {
            try {
                shadowOf(AppWidgetManager.getInstance(app))
                    .createWidget(CategoryTimeWidgetProvider::class.java, R.layout.widget_category_time)
            } catch (t: Throwable) {
                addError = t
            }
        }

        // Wait until addWidgetThread blocks on alarmLock inside onEnabled/schedulePeriodicUpdates.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (addWidgetThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertTrue(
            "Expected widget placement lifecycle to serialize on alarmLock, but state was ${addWidgetThread.state}",
            addWidgetThread.state == Thread.State.BLOCKED,
        )

        releaseCancel.countDown()
        finishThread.join(5_000)
        addWidgetThread.join(5_000)
        assertNull(finishError)
        assertNull(addError)

        assertTrue(
            "Newly added widget must retain its periodic alarm after concurrent finish callback",
            hasPeriodicWidgetAlarm(),
        )
    }

    @Test
    @Config(sdk = [34])
    fun schedulePeriodicUpdates_usesNonWakeupOneShotAlarmEvenWithoutExactPermission() {
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        try {
            CategoryTimeWidgetProvider.schedulePeriodicUpdates(app)

            val scheduled = shadowOf(alarmManager).scheduledAlarms.singleOrNull { alarm ->
                shadowOf(alarm.operation).savedIntent.action == ACTION_PERIODIC_UPDATE
            }
            assertNotNull("Expected a periodic widget alarm to be scheduled", scheduled)
            assertEquals(
                "Periodic widget alarm must not wake the CPU during sleep/Doze",
                AlarmManager.ELAPSED_REALTIME,
                scheduled!!.type,
            )
            assertEquals(
                "Fallback must use a one-shot alarm rather than re-arming setInexactRepeating each tick",
                0L,
                scheduled.interval,
            )
        } finally {
            org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        }
    }

    @Test
    @Config(shadows = [WidgetFailureCleanupTest.WidgetManager::class])
    fun periodicBroadcastWhileScreenOffSkipsUpdateAndReconcilesAlarm() {
        DatastoreStartupForWidgetTest.ensureReady(app)
        CategoryTimeWidgetProvider.cancelPeriodicUpdates(app)
        assertFalse(hasPeriodicWidgetAlarm())

        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(powerManager).setIsInteractive(false)

        val updateRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val provider = CategoryTimeWidgetProvider { _, _ ->
            updateRequests.incrementAndGet()
            kotlinx.coroutines.CompletableDeferred(Unit)
        }
        provider.onReceive(
            app,
            Intent(app, CategoryTimeWidgetProvider::class.java).apply {
                action = ACTION_PERIODIC_UPDATE
            },
        )

        assertEquals(
            "Screen-off periodic tick must not launch a widget update",
            0,
            updateRequests.get(),
        )
        assertTrue(
            "Screen-off tick must still re-arm the next non-wakeup periodic alarm for placed widgets",
            hasPeriodicWidgetAlarm(),
        )
    }

    @Test
    @Config(shadows = [WidgetFailureCleanupTest.WidgetManager::class])
    fun periodicBroadcastWhileInteractiveStartsUpdateAndReconcilesAlarm() {
        DatastoreStartupForWidgetTest.ensureReady(app)
        CategoryTimeWidgetProvider.cancelPeriodicUpdates(app)
        assertFalse(hasPeriodicWidgetAlarm())

        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(powerManager).setIsInteractive(true)

        val updateRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val refreshUsed = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        val started = CountDownLatch(1)
        val provider = CategoryTimeWidgetProvider { _, refresh ->
            updateRequests.incrementAndGet()
            refreshUsed.set(refresh)
            started.countDown()
            kotlinx.coroutines.CompletableDeferred(Unit)
        }
        provider.onReceive(
            app,
            Intent(app, CategoryTimeWidgetProvider::class.java).apply {
                action = ACTION_PERIODIC_UPDATE
            },
        )

        assertTrue("Interactive periodic tick must start a widget update", started.await(5, TimeUnit.SECONDS))
        assertEquals(1, updateRequests.get())
        assertEquals(false, refreshUsed.get())

        val deadline = System.currentTimeMillis() + 2_000L
        while (!hasPeriodicWidgetAlarm() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(
            "Interactive tick must re-arm the next non-wakeup periodic alarm for placed widgets",
            hasPeriodicWidgetAlarm(),
        )
    }

    private object DatastoreStartupForWidgetTest {
        fun ensureReady(context: Context) {
            net.activitywatch.android.DatastoreStartup.start(context)
        }
    }
}
