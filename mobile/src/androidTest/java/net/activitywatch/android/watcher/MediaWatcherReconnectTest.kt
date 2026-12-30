package net.activitywatch.android.watcher

import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import net.activitywatch.android.RustInterface
import org.awaitility.Awaitility.await
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

private const val MEDIA_BUCKET_ID = "aw-watcher-android-media"

@LargeTest
@RunWith(AndroidJUnit4::class)
class MediaWatcherReconnectTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val component = ComponentName(context, MediaWatcher::class.java).flattenToString()

    @Test
    fun listenerReconnectAndInitialConnectDoNotDuplicatePausedEvents() {
        val runId = System.currentTimeMillis()
        val prePausedTitle = "PrePaused-$runId"
        val sentinel1Title = "Sentinel1-$runId"
        val sentinel2Title = "Sentinel2-$runId"
        val originalListeners = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ) ?: ""
        val hadListener = originalListeners.split(":").any { it == component }

        val ri = RustInterface(context)
        val sessions = mutableListOf<MediaSession>()

        fun newSession(tag: String): MediaSession =
            MediaSession(context, tag).also {
                it.isActive = true
                sessions.add(it)
            }

        fun setState(session: MediaSession, title: String, state: Int) {
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .build()
            )
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                    .setState(state, 0L, if (state == PlaybackState.STATE_PLAYING) 1f else 0f)
                    .build()
            )
        }

        fun pausedEvents(title: String): List<JSONObject> =
            try {
                val arr = ri.getEventsJSON(MEDIA_BUCKET_ID, 100)
                (0 until arr.length()).map { arr.getJSONObject(it) }.filter { event ->
                    val data = event.optJSONObject("data") ?: return@filter false
                    data.optString("title") == title && data.optString("state") == "paused"
                }
            } catch (_: JSONException) {
                emptyList()
            }

        fun shell(cmd: String) {
            instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).readBytes()
            }
        }

        fun triggerSentinel(tag: String, title: String) {
            val s = newSession(tag)
            await("paused event for $title").atMost(20, TimeUnit.SECONDS).pollInterval(500, TimeUnit.MILLISECONDS).until {
                if (pausedEvents(title).isNotEmpty()) return@until true
                setState(s, title, PlaybackState.STATE_PLAYING)
                Thread.sleep(400)
                setState(s, title, PlaybackState.STATE_PAUSED)
                pausedEvents(title).isNotEmpty()
            }
        }

        try {
            // Start from disconnected state so initial connect sees prePausedSession already paused.
            shell("cmd notification disallow_listener $component")
            await("listener disabled").atMost(10, TimeUnit.SECONDS).until {
                !MediaWatcher.isNotificationAccessGranted(context)
            }

            val prePaused = newSession("aw-pre-paused-$runId")
            setState(prePaused, prePausedTitle, PlaybackState.STATE_PAUSED)

            shell("cmd notification allow_listener $component")
            await("listener enabled").atMost(10, TimeUnit.SECONDS).until {
                MediaWatcher.isNotificationAccessGranted(context)
            }

            // Sentinel proves MediaWatcher connected, initialized its bucket, and processed initial sessions.
            triggerSentinel("aw-sentinel1-$runId", sentinel1Title)
            assertEquals(
                "fresh connect must not emit paused event for an already-paused session",
                0,
                pausedEvents(prePausedTitle).size,
            )

            // Transition prePaused through playing -> paused to emit its single real paused event.
            setState(prePaused, prePausedTitle, PlaybackState.STATE_PLAYING)
            Thread.sleep(400)
            setState(prePaused, prePausedTitle, PlaybackState.STATE_PAUSED)
            await("paused event for $prePausedTitle").atMost(15, TimeUnit.SECONDS).until {
                pausedEvents(prePausedTitle).size == 1
            }

            // Force a real NotificationListenerService disconnect and reconnect.
            shell("cmd notification disallow_listener $component")
            await("listener disabled for reconnect").atMost(10, TimeUnit.SECONDS).until {
                !MediaWatcher.isNotificationAccessGranted(context)
            }
            Thread.sleep(1000)

            shell("cmd notification allow_listener $component")
            await("listener re-enabled").atMost(10, TimeUnit.SECONDS).until {
                MediaWatcher.isNotificationAccessGranted(context)
            }

            // Second sentinel proves reconnect finished its getActiveSessions() scan on handlerThread.
            triggerSentinel("aw-sentinel2-$runId", sentinel2Title)
            assertEquals(
                "reconnect must not emit a duplicate paused event for unchanged paused session",
                1,
                pausedEvents(prePausedTitle).size,
            )
        } finally {
            sessions.forEach { it.release() }
            if (hadListener) {
                shell("cmd notification allow_listener $component")
            } else {
                shell("cmd notification disallow_listener $component")
            }
        }
    }
}
