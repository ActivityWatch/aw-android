package net.activitywatch.android.fragments

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.fragment.app.FragmentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class WebUIFragmentExportLifecycleTest {

    class HostActivity : FragmentActivity(), WebUIFragment.OnFragmentInteractionListener {
        override fun onFragmentInteraction(uri: Uri) {}
    }

    @Test
    fun `an export that finishes in the background opens the picker when the app returns`() {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        val activity = controller.get()
        val fragment = WebUIFragment.newInstance("http://127.0.0.1:5600/")
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()

        controller.pause().stop()
        val cache = File.createTempFile("export", ".json").apply { writeText("{}") }
        val pending = PendingExport("export.json", "application/json", cache)
        fragment.exportQueue.enqueue(pending)
        fragment.launchNextExportPicker()

        // Stopped: launching would be dropped by background activity launch limits.
        assertNull(fragment.exportQueue.inFlight)
        assertNull(shadowOf(activity).nextStartedActivityForResult)

        controller.start().resume()

        assertEquals(pending, fragment.exportQueue.inFlight)
        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("returning to the app must open the save picker", started)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
    }
}
