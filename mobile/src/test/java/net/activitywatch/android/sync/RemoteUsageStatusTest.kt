package net.activitywatch.android.sync

import android.app.Application
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RemoteUsageStatusTest {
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

    @Test fun failedSetupSurvivesReopeningWithoutSavingCredentialsOrEnablingSync() {
        val context = RuntimeEnvironment.getApplication()
        recordUploadError(context, null, UploadError.SERVER)
        assertNull(readRemoteUsageConfig(remoteUsageConfig(context)))
        val saved = readRemoteUsageConfig(remoteUsageProgress(context))!!
        assertEquals(1, saved.length())
        assertEquals("SERVER", saved.getString("lastError"))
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
