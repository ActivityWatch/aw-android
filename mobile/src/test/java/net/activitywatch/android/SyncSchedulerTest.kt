package net.activitywatch.android

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.os.Looper
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = Application::class,
    shadows = [SyncSchedulerTest.ControlledSyncInterface::class],
    instrumentedPackages = ["net.activitywatch.android.SyncInterface"],
)
@LooperMode(LooperMode.Mode.PAUSED)
class SyncSchedulerTest {
    private val now = 1_000_000_000L
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ControlledSyncInterface.reset()
        AWPreferences(context).setSchedulerNextRunAt(0L)
        SyncScheduler.cancelAlarm(context)
    }

    @After
    fun tearDown() {
        ControlledSyncInterface.releaseAll()
        SyncScheduler.cancelAlarm(context)
    }

    @Test
    fun alarmSkipsWhenSchedulerSyncedRecently() {
        assertTrue(alarmSyncIsRedundant(now - 60_000L, now))
    }

    @Test
    fun alarmSkipsWhileTheHandlerChainIsOnSchedule() {
        // The Handler syncs at minute 1 and then every 15 minutes; the alarm first fires
        // near minute 15, when that sync is about 14 minutes old.
        val minute = 60_000L
        val handlerSync = now + 1 * minute
        assertTrue(alarmSyncIsRedundant(handlerSync, now + 15 * minute))
    }

    @Test
    fun alarmSyncsWhenLastPassIsStaleOrMissing() {
        assertFalse(alarmSyncIsRedundant(null, now))
        assertFalse(alarmSyncIsRedundant(now - SYNC_INTERVAL_MS, now))
    }

    @Test
    fun alarmSyncsWhenClockMovedBackwards() {
        // A completion time in the future means the wall clock stepped back; don't let
        // that suppress fallback syncs.
        assertFalse(alarmSyncIsRedundant(now + 60_000L, now))
    }

    @Test
    fun initFinishingAfterStopSchedulesNeitherHandlerNorAlarm() = runBlocking {
        val init1 = InitAttempt()
        ControlledSyncInterface.enqueue(init1)

        val scheduler = SyncScheduler(context)
        scheduler.start()
        assertTrue("Expected init #1 to start on IO", init1.entered.await(5, TimeUnit.SECONDS))
        val job1 = requireNotNull(readInitJob(scheduler))

        scheduler.stop()
        init1.proceed.countDown()
        job1.join()

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertNull(
            "Stopped scheduler must not register a fallback alarm when late init finishes",
            shadowOf(alarmManager).nextScheduledAlarm,
        )
        assertEquals(0L, AWPreferences(context).getSchedulerNextRunAt())

        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.MINUTES)
        assertEquals(0, init1.syncCalls.get())
    }

    @Test
    fun staleInitCompletingAfterRestartLeavesNewScheduleIntact() = runBlocking {
        val staleInit = InitAttempt()
        val restartedInit = InitAttempt()
        ControlledSyncInterface.enqueue(staleInit)
        ControlledSyncInterface.enqueue(restartedInit)

        val scheduler = SyncScheduler(context)
        scheduler.start()
        assertTrue(staleInit.entered.await(5, TimeUnit.SECONDS))
        val staleJob = requireNotNull(readInitJob(scheduler))

        scheduler.stop()
        scheduler.start()
        assertTrue(restartedInit.entered.await(5, TimeUnit.SECONDS))
        val restartedJob = requireNotNull(readInitJob(scheduler))
        restartedInit.proceed.countDown()
        restartedJob.join()

        val scheduledNextRunAt = AWPreferences(context).getSchedulerNextRunAt()
        assertTrue(scheduledNextRunAt > 0L)

        // Old init finishes after the restarted scheduler has already armed its schedule.
        staleInit.proceed.countDown()
        staleJob.join()

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertNotNull(shadowOf(alarmManager).nextScheduledAlarm)
        assertEquals(scheduledNextRunAt, AWPreferences(context).getSchedulerNextRunAt())

        shadowOf(Looper.getMainLooper()).idleFor(61, TimeUnit.SECONDS)
        assertEquals("Stale SyncInterface instance must never run", 0, staleInit.syncCalls.get())
        assertEquals("Active restarted SyncInterface must run at +60s", 1, restartedInit.syncCalls.get())
        scheduler.stop()
    }

    @Test
    fun staleInitFailingAfterRestartDoesNotClearRunningSchedule() = runBlocking {
        val failingStaleInit = InitAttempt(failure = UnsatisfiedLinkError("late native failure"))
        val restartedInit = InitAttempt()
        ControlledSyncInterface.enqueue(failingStaleInit)
        ControlledSyncInterface.enqueue(restartedInit)

        val scheduler = SyncScheduler(context)
        scheduler.start()
        assertTrue(failingStaleInit.entered.await(5, TimeUnit.SECONDS))
        val staleJob = requireNotNull(readInitJob(scheduler))

        scheduler.stop()
        scheduler.start()
        assertTrue(restartedInit.entered.await(5, TimeUnit.SECONDS))
        val restartedJob = requireNotNull(readInitJob(scheduler))
        restartedInit.proceed.countDown()
        restartedJob.join()

        // Let the older generation fail with UnsatisfiedLinkError; it must not set isRunning = false.
        failingStaleInit.proceed.countDown()
        staleJob.join()

        shadowOf(Looper.getMainLooper()).idleFor(61, TimeUnit.SECONDS)
        assertEquals(
            "Failed older generation must not disable the restarted scheduler's Handler pass",
            1,
            restartedInit.syncCalls.get(),
        )
        scheduler.stop()
    }

    private fun readInitJob(scheduler: SyncScheduler): Job? =
        SyncScheduler::class.java.getDeclaredField("initJob")
            .apply { isAccessible = true }
            .get(scheduler) as Job?

    class InitAttempt(val failure: Throwable? = null) {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val syncCalls = AtomicInteger(0)
    }

    @Implements(SyncInterface::class, isInAndroidSdk = false)
    class ControlledSyncInterface {
        @RealObject
        private lateinit var real: SyncInterface
        private var attempt: InitAttempt? = null

        companion object {
            private val queue = ConcurrentLinkedQueue<InitAttempt>()
            private val all = ConcurrentLinkedQueue<InitAttempt>()

            fun enqueue(attempt: InitAttempt) {
                queue.add(attempt)
                all.add(attempt)
            }

            fun releaseAll() {
                all.forEach { it.proceed.countDown() }
            }

            fun reset() {
                releaseAll()
                queue.clear()
                all.clear()
            }
        }

        @Implementation
        fun __constructor__(context: Context) {
            val current = queue.poll() ?: InitAttempt().also { it.proceed.countDown() }
            attempt = current
            current.entered.countDown()
            check(current.proceed.await(5, TimeUnit.SECONDS)) { "Timed out waiting to unblock SyncInterface init" }
            current.failure?.let { throw it }
        }

        @Implementation
        fun syncBothAsync(callback: (Boolean, String) -> Unit) {
            attempt?.syncCalls?.incrementAndGet()
            callback(true, "ok")
        }
    }
}
