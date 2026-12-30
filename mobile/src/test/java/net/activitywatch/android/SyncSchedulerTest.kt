package net.activitywatch.android

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import net.activitywatch.android.workers.SyncWorker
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

    @Test
    fun disablingSyncCancelsWakeupAlarmUnlikeServiceStop() = runBlocking {
        val init = InitAttempt().also { it.proceed.countDown() }
        ControlledSyncInterface.enqueue(init)

        val scheduler = SyncScheduler(context)
        scheduler.start()
        requireNotNull(readInitJob(scheduler)).join()

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertNotNull(shadowOf(alarmManager).peekNextScheduledAlarm())
        assertTrue(AWPreferences(context).getSchedulerNextRunAt() > 0L)

        // Ordinary service stop (e.g. BackgroundService.onDestroy) keeps the fallback alarm alive.
        scheduler.stop()
        assertNotNull(
            "Service teardown must leave the fallback alarm armed",
            shadowOf(alarmManager).peekNextScheduledAlarm(),
        )

        // Explicit user disable must disarm the 15-minute wakeup alarm and clear next-run timestamp.
        scheduler.disable()
        assertNull(
            "Disabling sync must cancel the 15-minute ELAPSED_REALTIME_WAKEUP alarm",
            shadowOf(alarmManager).peekNextScheduledAlarm(),
        )
        assertEquals(0L, AWPreferences(context).getSchedulerNextRunAt())
    }

    @Test
    fun backgroundServiceSyncDisableToggleCancelsArmedWakeupAlarm() = runBlocking {
        val init = InitAttempt().also { it.proceed.countDown() }
        ControlledSyncInterface.enqueue(init)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val prefs = AWPreferences(context)

        // Arm the alarm first as an enabled scheduler would.
        val armedScheduler = SyncScheduler(context)
        armedScheduler.start()
        requireNotNull(readInitJob(armedScheduler)).join()
        assertNotNull(shadowOf(alarmManager).peekNextScheduledAlarm())

        val service = org.robolectric.Robolectric.buildService(BackgroundService::class.java).get()
        BackgroundService::class.java.getDeclaredField("rustInterface")
            .apply { isAccessible = true }
            .set(service, OffThreadInit("test-rust", "test") { throw RuntimeException("unused") })
        BackgroundService::class.java.getDeclaredField("syncScheduler")
            .apply { isAccessible = true }
            .set(service, armedScheduler)
        BackgroundService::class.java.getDeclaredField("isFullyStarted")
            .apply { isAccessible = true }
            .set(service, true)

        prefs.setSyncEnabled(false)
        service.onStartCommand(
            Intent(context, BackgroundService::class.java).apply {
                action = BackgroundService.ACTION_SYNC_ENABLED_CHANGED
            },
            0,
            1,
        )

        assertNull(
            "ACTION_SYNC_ENABLED_CHANGED with sync=false must cancel the armed wakeup alarm",
            shadowOf(alarmManager).peekNextScheduledAlarm(),
        )
        assertEquals(0L, prefs.getSchedulerNextRunAt())
    }

    @Test
    fun syncWorkerRunsOffMainThreadAndCompletesWithoutMainLooper() = runBlocking {
        val prefs = AWPreferences(context)
        prefs.setSyncEnabled(true)
        prefs.setHandlerPassAt(0L)
        ControlledSyncInterface.enqueue(InitAttempt().also { it.proceed.countDown() })

        val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertFalse(
            "SyncWorker must construct SyncInterface off the main thread",
            ControlledSyncInterface.constructedOnMainThread.get(),
        )
    }

    @Test
    fun syncInterfaceCompletionDoesNotWaitOnPausedMainLooper() {
        DatastoreStartup.start(context)
        ControlledSyncInterface.enqueue(InitAttempt().also { it.proceed.countDown() })
        val si = SyncInterface(context)
        SyncInterface::class.java.getDeclaredField("appContext").apply { isAccessible = true }.set(si, context)
        SyncInterface::class.java.getDeclaredField("legacyFoldersMigrated").apply { isAccessible = true }.set(si, true)

        val portField = ServerPort::class.java.getDeclaredField("value").apply { isAccessible = true }
        val originalPort = portField.getInt(ServerPort)
        val originalStarted = RustInterface.serverStarted
        val serverSocket = java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                while (!serverSocket.isClosed) {
                    val socket = serverSocket.accept()
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = it.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
                        out.flush()
                    }
                }
            } catch (_: java.io.IOException) {
            }
        }.apply { isDaemon = true; start() }

        val completed = CountDownLatch(1)
        val syncFnRan = java.util.concurrent.atomic.AtomicBoolean(false)
        val callbackSuccess = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        val callbackMessage = java.util.concurrent.atomic.AtomicReference<String?>()
        try {
            portField.setInt(ServerPort, serverSocket.localPort)
            RustInterface.serverStarted = true

            val performSyncAsync = SyncInterface::class.java.getDeclaredMethod(
                "performSyncAsync",
                String::class.java,
                Function2::class.java,
                Boolean::class.javaPrimitiveType,
                Function0::class.java,
            ).apply { isAccessible = true }

            performSyncAsync.invoke(
                si,
                "Test Sync",
                { success: Boolean, msg: String ->
                    callbackSuccess.set(success)
                    callbackMessage.set(msg)
                    completed.countDown()
                },
                false,
                {
                    syncFnRan.set(true)
                    """{"success":true,"message":"ok"}"""
                },
            )
            assertTrue(
                "Sync completion callback must run without bouncing through Looper.getMainLooper()",
                completed.await(5, TimeUnit.SECONDS),
            )
            assertTrue("syncFn must run when server is ready", syncFnRan.get())
            assertEquals("Expected successful callback, got: ${callbackMessage.get()}", true, callbackSuccess.get())
        } finally {
            RustInterface.serverStarted = originalStarted
            portField.setInt(ServerPort, originalPort)
            serverSocket.close()
            serverThread.join(1000)
        }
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
            val constructedOnMainThread = AtomicBoolean(false)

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
                constructedOnMainThread.set(false)
            }
        }

        @Implementation
        fun __constructor__(context: Context) {
            constructedOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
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

        @Implementation
        fun syncBothAndMirrorAsync(callback: (Boolean, String) -> Unit) {
            attempt?.syncCalls?.incrementAndGet()
            callback(true, "ok")
        }
    }
}
