package net.activitywatch.android

import android.app.Application
import android.os.Looper
import android.widget.Button
import androidx.appcompat.app.AlertDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PrivateSyncPreparationActivityTest {
    @Test
    fun confirmationCopiesImmediatelyEvenWhenSyncIsDisabled() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val source = File(context.getExternalFilesDir(null), "sync")
        val destination = File(context.filesDir, "sync")
        val complete = File(context.filesDir, ".private-sync-migration-complete")
        val approval = File(context.filesDir, ".private-sync-migration-approved")
        source.deleteRecursively()
        destination.deleteRecursively()
        complete.delete()
        approval.delete()
        source.mkdirs()
        File(source, "sync.db").writeText("database")
        File(source, "sync.db-wal").writeText("wal")
        AWPreferences(context).apply {
            setSyncEnabled(false)
            setSyncDirUri(null)
        }
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val button = controller.get().findViewById<Button>(R.id.btn_prepare_private_sync)
            button.performClick()
            (ShadowDialog.getLatestDialog() as AlertDialog)
                .getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            // Run real IO, then drain the main queue to observe its UI completion.
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
            do {
                shadowOf(Looper.getMainLooper()).idle()
                if (complete.exists() && button.visibility == android.view.View.GONE) break
                Thread.sleep(10)
            } while (System.nanoTime() < deadline)
            assertTrue("Confirmation must perform the copy, not wait for a scheduled sync", complete.isFile)
            assertEquals("database", File(destination, "sync.db").readText())
            assertEquals("wal", File(destination, "sync.db-wal").readText())
            assertFalse("No reusable approval may survive the action", approval.exists())
            assertFalse(AWPreferences(context).isSyncEnabled())
            assertEquals(android.view.View.GONE, button.visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
