package net.activitywatch.android

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.DocumentsContract
import android.widget.Button
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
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

    @Test
    fun launchAndResume_resolvesSyncDirDisplayNameOffMainThreadAndCachesIt() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val queryCount = AtomicInteger(0)
        val ranOnMainThread = AtomicBoolean(true)
        val queried = CountDownLatch(1)

        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor {
                ranOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                queryCount.incrementAndGet()
                queried.countDown()
                return MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)).apply {
                    addRow(arrayOf("AW-Sync"))
                }
            }
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        provider.onCreate()
        ShadowContentResolver.registerProviderInternal("com.example.docs", provider)

        val prefs = AWPreferences(app)
        prefs.setSyncDirUri("content://com.example.docs/tree/primary%3AAW-Sync")

        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            assertTrue("Expected off-thread SAF display-name query", queried.await(5, TimeUnit.SECONDS))
            // Allow the IO coroutine's continuation to post back onto the main looper.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val tvStatus = controller.get().findViewById<TextView>(R.id.tv_sync_dir_status)
            while (tvStatus.text.toString() != "Directory: AW-Sync" && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }

            assertFalse("SAF display-name query must not run on the main thread", ranOnMainThread.get())
            assertEquals("Expected single SAF query across onCreate/onStart/onResume", 1, queryCount.get())
            assertEquals("Directory: AW-Sync", tvStatus.text.toString())

            controller.pause().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Resuming with unchanged URI must reuse cached display name", 1, queryCount.get())
            assertEquals("Directory: AW-Sync", tvStatus.text.toString())
        } finally {
            controller.pause().stop().destroy()
            prefs.setSyncDirUri(null)
        }
    }
}
