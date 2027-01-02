package net.activitywatch.android

import android.app.Application
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BackgroundServiceNotificationTest {
    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        DatastoreStartup.start(app)
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }

    @Test
    fun tappingTheNotificationReusesTheOpenDashboard() {
        val service = Robolectric.buildService(BackgroundService::class.java).create().get()
        val intent = shadowOf(shadowOf(service).lastForegroundNotification.contentIntent).savedIntent
        val reuse = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        assertEquals(reuse, intent.flags and reuse)
    }
}
