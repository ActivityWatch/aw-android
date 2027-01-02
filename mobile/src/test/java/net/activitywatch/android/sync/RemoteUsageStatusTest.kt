package net.activitywatch.android.sync

import android.app.Application
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.allViews
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import net.activitywatch.android.AWApplication
import net.activitywatch.android.R
import net.activitywatch.android.SyncSettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RemoteUsageStatusTest {
    @Test
    @Config(application = AWApplication::class)
    fun startupRestoresMissingWorkWithoutReplacingAnExistingUpload() {
        val app = RuntimeEnvironment.getApplication() as AWApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        try {
            val manager = WorkManager.getInstance(app)
            fun active() = manager.getWorkInfosByTag(RemoteUsageWorker::class.java.name)
                .get().filterNot { it.state.isFinished }

            val config = remoteUsageConfig(app).baseFile
            val progress = remoteUsageProgress(app).baseFile
            val saved = """{"url":"https://example.org","session":"first","start":1,"key":"fixture"}"""
            val pending = """{"session":"first","start":123,"batch":"pending"}"""
            config.writeText(saved)
            progress.writeText(pending)
            assertTrue(active().isEmpty())

            app.onCreate()
            assertEquals(1, active().size)
            val id = active().single().id
            RemoteUsageWorker.restoreIfEnabled(app)
            assertEquals(id, active().single().id)
            assertEquals(saved, config.readText())
            assertEquals(pending, progress.readText())

            RemoteUsageWorker.disable(app)
            RemoteUsageWorker.restoreIfEnabled(app)
            assertTrue(active().isEmpty())
        } finally {
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test fun equivalentEndpointKeepsThePendingBatchWhenRotatingKeys() {
        val context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        try {
            val config = remoteUsageConfig(context)
            val progress = remoteUsageProgress(context)
            val pending = """{"session":"first","start":123,"batch":"pending","lastUpload":456}"""
            config.baseFile.writeText("""{"url":"https://example.org/aw","session":"first","start":1,"key":"old"}""")
            progress.baseFile.writeText(pending)

            for (address in listOf("https://example.org/aw/", "https://EXAMPLE.org:443/aw")) {
                RemoteUsageWorker.enable(context, address, "new")
                val saved = readRemoteUsageConfig(config)!!
                assertEquals("first", saved.getString("session"))
                assertEquals(1L, saved.getLong("start"))
                assertEquals("new", saved.getString("key"))
                assertEquals(pending, progress.baseFile.readText())
            }

            // Never send a previous destination's pending data to a different path.
            RemoteUsageWorker.enable(context, "https://example.org/AW", "other")
            assertNotEquals("first", readRemoteUsageConfig(config)!!.getString("session"))
            assertNull(readRemoteUsageConfig(progress))
        } finally {
            RemoteUsageWorker.disable(context)
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Implements(RemoteImportTransport::class, isInAndroidSdk = false)
    internal class UnsupportedServer {
        @Implementation
        fun checkServer(): RemoteImportTransport.Result = RemoteImportTransport.Result.UnsupportedServer
    }

    @Test
    @Config(
        shadows = [UnsupportedServer::class],
        instrumentedPackages = ["net.activitywatch.android.sync.RemoteImportTransport"],
    )
    fun failedAddressCheckLeavesActiveSyncUntouched() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val config = """{"url":"https://active.example","session":"active","start":1,"key":"old"}"""
        val progress = """{"session":"active","start":123,"lastUpload":456,"batch":"pending"}"""
        remoteUsageConfig(context).baseFile.writeText(config)
        remoteUsageProgress(context).baseFile.writeText(progress)
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            controller.get().findViewById<Button>(R.id.btn_remote_usage_sync).performClick()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val views = dialog.window!!.decorView.allViews
            val (url, key) = views.filterIsInstance<EditText>().toList()
            url.setText("https://other.example")
            key.setText("new")
            val enable = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            enable.performClick()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!enable.isEnabled && System.nanoTime() < deadline) {
                Thread.sleep(10)
                ShadowLooper.idleMainLooper()
            }
            assertTrue(views.filterIsInstance<TextView>().any { it.text == context.getString(R.string.remote_usage_server) })
            assertEquals(config, remoteUsageConfig(context).baseFile.readText())
            assertEquals(progress, remoteUsageProgress(context).baseFile.readText())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun errorPreservesLastAcknowledgementAndPendingBatchAndIgnoresRetiredWorkers() {
        val context = RuntimeEnvironment.getApplication()
        remoteUsageConfig(context).baseFile.writeText("""{"session":"new","key":"fixture-token"}""")
        remoteUsageProgress(context).baseFile.writeText(
            """{"session":"new","start":123,"lastUpload":456,"batch":"pending"}""",
        )
        recordUploadError(context, "new", UploadError.KEY)
        recordUploadError(context, "old", UploadError.TLS)
        val saved = readRemoteUsageConfig(remoteUsageProgress(context))!!
        assertEquals("KEY", saved.getString("lastError"))
        assertEquals(123L, saved.getLong("start"))
        assertEquals(456L, saved.getLong("lastUpload"))
        assertEquals("pending", saved.getString("batch"))
        assertFalse(saved.toString().contains("fixture-token"))
    }
}
