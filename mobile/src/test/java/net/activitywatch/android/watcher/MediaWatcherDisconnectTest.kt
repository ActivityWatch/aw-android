package net.activitywatch.android.watcher

import android.media.session.MediaController
import android.media.session.MediaSession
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

    @Test
    fun staleSessionBatchUsesOneCutoffDespiteSlowFirstWrite() {
        val service = Robolectric.buildService(MediaWatcher::class.java).get()
        val sessions = listOf(MediaSession(service, "first"), MediaSession(service, "second"))
        val emitted = mutableListOf<Double>()
        val segments = MediaPlaybackSegments<MediaSession.Token>(SystemClock::elapsedRealtime) { _, seconds, _ ->
            emitted += seconds
            // A synchronous datastore write delays processing the next stale player.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        }
        field("segments").set(service, segments)
        field("connected").setBoolean(service, true)
        @Suppress("UNCHECKED_CAST")
        val controllers = field("activeControllers").get(service) as MutableMap<MediaSession.Token, MediaController>
        try {
            for (session in sessions) {
                controllers[session.sessionToken] = session.controller
                segments.observe(session.sessionToken, "song", JSONObject(), true, Instant.ofEpochSecond(1000))
            }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
            MediaWatcher::class.java.getDeclaredMethod("onActiveSessionsChanged", List::class.java)
                .apply { isAccessible = true }.invoke(service, emptyList<MediaController>())
            assertEquals(listOf(20.0, 20.0), emitted)
        } finally {
            sessions.forEach { it.release() }
            (field("handlerThread").get(service) as HandlerThread).quitSafely()
        }
    }
}
