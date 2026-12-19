package net.activitywatch.android

import android.app.Application
import android.widget.Button
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SyncSettingsPickerTest {
    @Test
    fun chooseDirectory_whenNoDocumentTreePickerInstalled_showsToastAndStaysOpen() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        // Enforce real Activity resolution so launching an unhandled ACTION_OPEN_DOCUMENT_TREE
        // throws ActivityNotFoundException as on devices without DocumentsUI.
        shadowOf(app).checkActivities(true)
        ShadowToast.reset()

        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.findViewById<Button>(R.id.btn_choose_sync_dir).performClick()

            assertFalse("Activity must stay open when no folder picker is available", activity.isFinishing)
            assertFalse(activity.isDestroyed)
            assertEquals(
                "No folder picker available on this device",
                ShadowToast.getTextOfLatestToast(),
            )
        } finally {
            shadowOf(app).checkActivities(false)
            controller.pause().stop().destroy()
        }
    }
}
