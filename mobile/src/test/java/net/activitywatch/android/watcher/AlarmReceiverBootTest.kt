package net.activitywatch.android.watcher

import android.app.AlarmManager
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.BackgroundService
import net.activitywatch.android.SYNC_INTERVAL_MS
import net.activitywatch.android.SyncScheduler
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
class AlarmReceiverBootTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        SyncScheduler.cancelAlarm(app)
        AWPreferences(app).setSyncEnabled(false)
    }

    @After
    fun tearDown() {
        SyncScheduler.cancelAlarm(app)
        AWPreferences(app).setSyncEnabled(false)
    }

    @Test
    fun bootCompleted_whenSyncEnabledAndServiceStartRejected_armsCancelableSyncAlarm() {
        AWPreferences(app).setSyncEnabled(true)
        val attemptedServices = mutableListOf<Intent>()
        val rejectingContext = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent?): ComponentName? {
                if (service != null) attemptedServices.add(service)
                throw IllegalStateException("Foreground service start rejected from BOOT_COMPLETED")
            }

            override fun startService(service: Intent?): ComponentName? {
                if (service != null) attemptedServices.add(service)
                throw IllegalStateException("Service start rejected from BOOT_COMPLETED")
            }
        }

        AlarmReceiver().onReceive(rejectingContext, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertEquals(1, attemptedServices.size)
        assertEquals(
            BackgroundService.START_ORIGIN_BOOT,
            attemptedServices.single().getStringExtra(BackgroundService.EXTRA_START_ORIGIN),
        )

        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val syncAlarm = shadowOf(alarmManager).scheduledAlarms.firstOrNull { alarm ->
            shadowOf(alarm.operation).savedIntent.action == "net.activitywatch.android.SYNC_ALARM"
        }
        assertNotNull("Expected BOOT_COMPLETED to arm SYNC_ALARM when sync is enabled", syncAlarm)
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, syncAlarm!!.type)
        assertEquals(SYNC_INTERVAL_MS, syncAlarm.interval)
        assertEquals(app.packageName, shadowOf(syncAlarm.operation).savedIntent.`package`)

        // PendingIntent identity must match SyncScheduler.cancelAlarm so disabling sync later cancels it.
        SyncScheduler.cancelAlarm(app)
        val afterCancel = shadowOf(alarmManager).scheduledAlarms.firstOrNull { alarm ->
            shadowOf(alarm.operation).savedIntent.action == "net.activitywatch.android.SYNC_ALARM"
        }
        assertNull("SyncScheduler.cancelAlarm must cancel the boot-armed SYNC_ALARM", afterCancel)
    }

    @Test
    fun bootCompleted_whenSyncDisabled_doesNotScheduleSyncAlarm() {
        AWPreferences(app).setSyncEnabled(false)

        AlarmReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))

        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val hasSyncAlarm = shadowOf(alarmManager).scheduledAlarms.any { alarm ->
            shadowOf(alarm.operation).savedIntent.action == "net.activitywatch.android.SYNC_ALARM"
        }
        assertFalse("SYNC_ALARM must not be armed when sync is disabled", hasSyncAlarm)
        // UsageStatsWatcher heartbeat alarm is still restored on boot.
        assertTrue(
            shadowOf(alarmManager).scheduledAlarms.any { alarm ->
                shadowOf(alarm.operation).savedIntent.action == "net.activitywatch.android.watcher.LOG_DATA"
            }
        )
    }

    @Test
    fun appUpdate_startsTheServiceAndTheHourlyAlarmAgain() {
        val updated = Intent(Intent.ACTION_MY_PACKAGE_REPLACED).setPackage(app.packageName)
        val receivers = app.packageManager.queryBroadcastReceivers(updated, 0).map { it.activityInfo.name }
        assertEquals("The manifest decides who hears of it", listOf(BootReceiver::class.java.name), receivers)

        BootReceiver().onReceive(app, updated)

        val service = shadowOf(app).nextStartedService
        assertEquals(BackgroundService::class.java.name, service?.component?.className)
        assertEquals(
            BackgroundService.START_ORIGIN_UPDATE,
            service.getStringExtra(BackgroundService.EXTRA_START_ORIGIN),
        )
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertTrue(
            shadowOf(alarmManager).scheduledAlarms.any { alarm ->
                shadowOf(alarm.operation).savedIntent.action == "net.activitywatch.android.watcher.LOG_DATA"
            }
        )
    }
}
