package net.activitywatch.android.sync

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RemoteUsageStatusTest {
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
