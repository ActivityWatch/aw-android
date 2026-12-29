package net.activitywatch.android.workers

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestWorkerBuilder
import java.util.concurrent.Executors
import net.activitywatch.android.AWPreferences
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.threeten.bp.LocalDateTime
import org.threeten.bp.OffsetDateTime
import org.threeten.bp.ZoneId
import org.threeten.bp.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class NotifyWorkerExecutionTest {
    @Before
    fun markMigrationComplete() {
        AWPreferences(RuntimeEnvironment.getApplication()).setNotifyOptInMigrated()
    }

    private class FakeBackend(
        private val setting: String,
        private val failIngest: Boolean = false,
        private val startOfDay: String = "4",
        private val category: String = "Work",
        private val seconds: Int = 120,
    ) : NotifyBackend {
        val calls = mutableListOf<String>()
        var queriedTimeperiod: String? = null

        override fun checkServer() {
            calls += "server"
        }

        override fun getSetting(key: String): String {
            calls += key
            return if (key == "aw-notify") setting else startOfDay
        }

        override fun androidQuery(timeperiod: String): String {
            calls += "query"
            queriedTimeperiod = timeperiod
            return """[{"cat_events":[{"duration":$seconds,"data":{"${'$'}category":["$category"]}}]}]"""
        }

        override fun ingestLatestUsage() {
            calls += "ingest"
            if (failIngest) throw IllegalStateException("ingest failed")
        }
    }

    private fun runWorker(
        backend: FakeBackend,
        now: (ZoneId) -> ZonedDateTime = { ZonedDateTime.now(it) },
    ): ListenableWorker.Result {
        val context = RuntimeEnvironment.getApplication()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val worker = TestWorkerBuilder.from(context, NotifyWorker::class.java, executor)
                .setWorkerFactory(object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker = NotifyWorker(appContext, workerParameters, backend, now)
                })
                .build()
            return worker.doWork()
        } finally {
            executor.shutdownNow()
        }
    }

    private fun notificationCount(): Int {
        val manager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return shadowOf(manager).allNotifications.size
    }

    @Test
    fun pendingMigrationRetriesWithoutReadingSettingsOrActivity() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(AWPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().remove("hasMigratedNotifyOptIn").commit()
        // Missing settings would otherwise enable defaults on a fresh install.
        val backend = FakeBackend("null")
        assertEquals(ListenableWorker.Result.retry(), runWorker(backend))
        assertEquals(emptyList<String>(), backend.calls)
        assertEquals(0, notificationCount())

        // A completed fresh-install migration allows the same worker to run,
        // but its explicit opt-out still prevents ingestion and notifications.
        AWPreferences(context).setNotifyOptInMigrated()
        val disabled = FakeBackend("""{"enabled":false}""")
        assertEquals(ListenableWorker.Result.success(), runWorker(disabled))
        assertEquals(listOf("server", "aw-notify"), disabled.calls)
        assertEquals(0, notificationCount())
    }

    @Test
    fun disabledReturnsSuccessWithoutActivityQueryOrNotifications() {
        val backend = FakeBackend(
            """{"enabled":false,"alerts":[{"category":"Work","thresholds_minutes":[1]}]}"""
        )
        assertEquals(ListenableWorker.Result.success(), runWorker(backend))
        assertEquals(listOf("server", "aw-notify"), backend.calls)
        assertEquals(0, notificationCount())
    }

    @Test
    fun malformedReturnsSuccessWithoutActivityQueryOrNotifications() {
        for (setting in listOf(
            "not-json",
            """{"enabled":"true","alerts":[{"category":"Work","thresholds_minutes":[1]}]}""",
            """{"enabled":true,"alerts":null}""",
        )) {
            val backend = FakeBackend(setting)
            assertEquals(setting, ListenableWorker.Result.success(), runWorker(backend))
            assertEquals(setting, listOf("server", "aw-notify"), backend.calls)
            assertEquals(setting, 0, notificationCount())
        }
    }

    @Test
    fun freshInstallSuggestionFiresOnceAndNamesTheUsersLimit() {
        val migrated = org.json.JSONObject(notifyOptInMigrationValue("null", false)!!)
        val disabled = FakeBackend(migrated.toString(), category = "Media", seconds = 2700)
        assertEquals(ListenableWorker.Result.success(), runWorker(disabled))
        assertEquals(0, notificationCount())
        val enabled = FakeBackend(migrated.put("enabled", true).toString(), category = "Media", seconds = 2700)
        assertEquals(ListenableWorker.Result.success(), runWorker(enabled))
        assertEquals(1, notificationCount())
        val manager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals("You set a 45-minute limit for Media. You're at 45 minutes.",
            notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        manager.cancelAll()
        assertEquals(ListenableWorker.Result.success(), runWorker(enabled))
        assertEquals(0, notificationCount())
    }

    @Test
    fun upgradedInstallIsNotToldItSetTheBuiltInLimits() {
        val backend = FakeBackend(
            notifyOptInMigrationValue("null", isUpgrade = true)!!, category = "Twitter", seconds = 3900)
        assertEquals(ListenableWorker.Result.success(), runWorker(backend))
        val manager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val texts = shadowOf(manager).allNotifications.map {
            it.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        }
        assertTrue(texts.toString(), "🐦 Twitter: 1h  (1h 5m)" in texts)
        assertTrue(texts.toString(), texts.none { it.startsWith("You set a") })
    }

    @Test
    fun enabledQueriesActivityAndPostsNotification() {
        val backend = FakeBackend(
            """{"enabled":true,"alerts":[{"category":"Work","thresholds_minutes":[1]}]}"""
        )
        assertEquals(ListenableWorker.Result.success(), runWorker(backend))
        assertEquals(listOf("server", "aw-notify", "ingest", "startOfDay", "query"), backend.calls)
        assertEquals(1, notificationCount())
    }

    @Test
    fun activityQueryAndDedupUsePreviousDayBeforeStartOfDay() {
        val now = LocalDateTime.of(2026, 12, 3, 4, 15)
        val frozenNow = { zone: ZoneId -> now.atZone(zone) }
        val backend = FakeBackend(
            """{"enabled":true,"alerts":[{"category":"Work","thresholds_minutes":[1]}]}""",
            startOfDay = "\"04:30\"",
        )
        assertEquals(ListenableWorker.Result.success(), runWorker(backend, frozenNow))
        val endpoints = org.json.JSONArray(backend.queriedTimeperiod!!).getString(0).split('/')
        val zone = ZoneId.systemDefault()
        assertEquals(
            listOf(
                now.minusDays(1).withMinute(30).atZone(zone).toOffsetDateTime(),
                now.withMinute(30).atZone(zone).toOffsetDateTime(),
            ),
            endpoints.map { OffsetDateTime.parse(it) },
        )
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("aw_notify_prefs", Context.MODE_PRIVATE)
        val alert = CategoryAlert("Work", "Work", listOf(1))
        assertEquals(mapOf("triggered_Work_${alertConfigHash(alert)}_2026-12-02" to 1), prefs.all)
        assertEquals(1, notificationCount())

        // Dismiss the first alert so an accidental re-post cannot hide behind its stable ID.
        val manager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancelAll()
        assertEquals(ListenableWorker.Result.success(), runWorker(backend, frozenNow))
        assertEquals(0, notificationCount())
    }

    @Test
    fun ingestFailureStillChecksStoredData() {
        val backend = FakeBackend(
            """{"enabled":true,"alerts":[{"category":"Work","thresholds_minutes":[1]}]}""",
            failIngest = true,
        )
        assertEquals(ListenableWorker.Result.success(), runWorker(backend))
        assertEquals(listOf("server", "aw-notify", "ingest", "startOfDay", "query"), backend.calls)
        assertEquals(1, notificationCount())
    }
}
