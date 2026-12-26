package net.activitywatch.android.widget

import android.app.AlarmManager
import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import net.activitywatch.android.R
import org.junit.After
import org.junit.Assert.assertFalse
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
}
