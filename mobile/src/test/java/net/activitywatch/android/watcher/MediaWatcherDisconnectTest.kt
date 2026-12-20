package net.activitywatch.android.watcher

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import org.threeten.bp.Instant
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class MediaWatcherDisconnectTest {
    private fun field(name: String) =
        MediaWatcher::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun delayedTeardown(destroy: Boolean) {
        // Do not call onCreate: no native datastore or media-session permissions are needed.
        val service = Robolectric.buildService(MediaWatcher::class.java).get()
        val emitted = mutableListOf<Double>()
        val segments = MediaPlaybackSegments<String>(SystemClock::elapsedRealtime) { _, seconds, _ ->
            emitted += seconds
        }
        field("segments").set(service, segments)
        // A paused looper models a worker occupied by an in-flight checkpoint write.
        field("handler").set(service, Handler(Looper.getMainLooper()))
        try {
            segments.observe("player", "song", JSONObject(), true, Instant.ofEpochSecond(1000))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
            if (destroy) service.onDestroy() else service.onListenerDisconnected()
            assertEquals(emptyList<Double>(), emitted)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(120))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(20.0), emitted)
        } finally {
            (field("handlerThread").get(service) as HandlerThread).quitSafely()
        }
    }

    @Test
    fun disconnectDoesNotCountQueuedTeardownDelay() = delayedTeardown(destroy = false)

    @Test
    fun destroyDoesNotCountQueuedTeardownDelay() = delayedTeardown(destroy = true)
}
