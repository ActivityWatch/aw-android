package net.activitywatch.android.watcher

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.RustInterface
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowApplicationPackageManager
import org.robolectric.shadows.ShadowMediaController
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = Application::class,
    instrumentedPackages = ["net.activitywatch.android.RustInterface"],
)
@LooperMode(LooperMode.Mode.PAUSED)
class MediaWatcherPerfTest {

    private fun field(name: String) =
        MediaWatcher::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun playbackState(state: Int): PlaybackState =
        PlaybackState.Builder().setState(state, 0L, 1.0f).build()

    private fun trackMetadata(title: String, artist: String = "Artist"): MediaMetadata =
        MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .build()

    @Test
    @Config(shadows = [CountingControllerShadow::class, MediaWatcherLifecycleTest.FakeRustInterface::class])
    fun `idle and paused sessions do not schedule 15s polling or fetch MediaMetadata`() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = AWPreferences(context)
        val service = Robolectric.buildService(MediaWatcher::class.java).get()
        val handler = Handler(Looper.getMainLooper())
        val pollingRunnable = Runnable {}
        val emittedStates = mutableListOf<String>()
        val segments = MediaPlaybackSegments<MediaSession.Token> { _, _, data ->
            emittedStates += data.getString("state")
        }
        field("segments").set(service, segments)
        field("handler").set(service, handler)
        field("pollingRunnable").set(service, pollingRunnable)
        field("ri").set(service, RustInterface(context))
        field("connected").set(service, true)
        ReflectionHelpers.setField(service, "mBase", context)
        val pauseListener = field("pauseListener").get(service) as SharedPreferences.OnSharedPreferenceChangeListener
        prefs.registerListener(pauseListener)

        val session = MediaSession(context, "test-player")
        try {
            shadowOf(session.controller).setPackageName(context.packageName)
            shadowOf(session.controller).setMetadata(trackMetadata("Paused Song"))
            shadowOf(session.controller).setPlaybackState(playbackState(PlaybackState.STATE_PAUSED))

            val onSessionsChanged = MediaWatcher::class.java.getDeclaredMethod(
                "onActiveSessionsChanged", List::class.java,
            ).apply { isAccessible = true }

            CountingControllerShadow.metadataReads = 0
            onSessionsChanged.invoke(service, listOf(session.controller))

            assertEquals("Paused initial scan must not fetch MediaMetadata", 0, CountingControllerShadow.metadataReads)
            assertFalse("Idle/paused session must not arm 15s polling", handler.hasCallbacks(pollingRunnable))

            @Suppress("UNCHECKED_CAST")
            val callbacks = field("activeCallbacks").get(service) as Map<MediaSession.Token, MediaController.Callback>
            val callback = callbacks.getValue(session.controller.sessionToken)

            // Transition to playing arms the 15s segment-flush poll.
            val playingMeta = trackMetadata("Playing Song")
            shadowOf(session.controller).setMetadata(playingMeta)
            shadowOf(session.controller).setPlaybackState(playbackState(PlaybackState.STATE_PLAYING))
            callback.onPlaybackStateChanged(playbackState(PlaybackState.STATE_PLAYING))
            assertTrue("Active playback must arm 15s segment-flush polling", handler.hasCallbacks(pollingRunnable))

            // Pausing live collection immediately disarms polling; resuming while still playing re-arms it.
            prefs.setLiveCollectionPaused(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Live-collection pause must disarm 15s polling", handler.hasCallbacks(pollingRunnable))

            prefs.setLiveCollectionPaused(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Resuming live collection during active playback must re-arm polling", handler.hasCallbacks(pollingRunnable))

            // If playback stops before the next poll without firing a callback, the poll ends
            // the open segment without fetching MediaMetadata and disarms further polling.
            CountingControllerShadow.metadataReads = 0
            shadowOf(session.controller).setPlaybackState(playbackState(PlaybackState.STATE_PAUSED))
            val poll = MediaWatcher::class.java.getDeclaredMethod("pollActiveSessions").apply { isAccessible = true }
            poll.invoke(service)

            assertEquals("Polling a paused controller must not read MediaMetadata", 0, CountingControllerShadow.metadataReads)
            assertFalse("Ending open playback must disarm 15s polling", handler.hasCallbacks(pollingRunnable))
        } finally {
            prefs.setLiveCollectionPaused(false)
            prefs.unregisterListener(pauseListener)
            session.release()
            (field("handlerThread").get(service) as android.os.HandlerThread).quitSafely()
        }
    }

    @Test
    @Config(shadows = [CountingPackageManagerShadow::class, MediaWatcherLifecycleTest.FakeRustInterface::class])
    fun `repeated playback polls cache app labels without GET_META_DATA`() {
        val context = RuntimeEnvironment.getApplication()
        val pkg = "org.example.music"
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().apply {
                    packageName = pkg
                    nonLocalizedLabel = "Test Player"
                }
            }
        )

        val emittedApps = mutableListOf<String>()
        val service = Robolectric.buildService(MediaWatcher::class.java).get()
        val segments = MediaPlaybackSegments<MediaSession.Token> { _, _, data ->
            emittedApps += data.getString("app")
        }
        field("segments").set(service, segments)
        field("handler").set(service, Handler(Looper.getMainLooper()))
        field("ri").set(service, RustInterface(context))
        field("connected").set(service, true)
        ReflectionHelpers.setField(service, "mBase", context)

        val session = MediaSession(context, "label-cache-player")
        try {
            shadowOf(session.controller).setPackageName(pkg)
            shadowOf(session.controller).setPlaybackState(playbackState(PlaybackState.STATE_PLAYING))
            shadowOf(session.controller).setMetadata(trackMetadata("Track 1"))

            val onSessionsChanged = MediaWatcher::class.java.getDeclaredMethod(
                "onActiveSessionsChanged", List::class.java,
            ).apply { isAccessible = true }
            val poll = MediaWatcher::class.java.getDeclaredMethod("pollActiveSessions").apply { isAccessible = true }

            CountingPackageManagerShadow.calls = 0
            CountingPackageManagerShadow.flags.clear()

            onSessionsChanged.invoke(service, listOf(session.controller))
            poll.invoke(service)
            shadowOf(session.controller).setMetadata(trackMetadata("Track 2"))
            poll.invoke(service)
            segments.endAll(org.threeten.bp.Instant.now().plusSeconds(10))

            assertEquals(1, CountingPackageManagerShadow.calls)
            assertEquals(listOf(0), CountingPackageManagerShadow.flags)
            assertEquals(listOf("Test Player"), emittedApps.distinct())
        } finally {
            session.release()
            (field("handlerThread").get(service) as android.os.HandlerThread).quitSafely()
        }
    }

    @Test
    @Config(shadows = [MediaWatcherLifecycleTest.FakeRustInterface::class])
    fun `polling while player B plays does not make player A re-emit an unchanged pause`() {
        val context = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(MediaWatcher::class.java).get()
        val handler = Handler(Looper.getMainLooper())
        val pollingRunnable = Runnable {}
        val emitted = mutableListOf<Pair<String, String>>()
        val segments = MediaPlaybackSegments<MediaSession.Token> { _, _, data ->
            emitted += data.getString("title") to data.getString("state")
        }
        field("segments").set(service, segments)
        field("handler").set(service, handler)
        field("pollingRunnable").set(service, pollingRunnable)
        field("ri").set(service, RustInterface(context))
        field("connected").set(service, true)
        ReflectionHelpers.setField(service, "mBase", context)

        val playerA = MediaSession(context, "player-a")
        val playerB = MediaSession(context, "player-b")
        try {
            val metaA = trackMetadata("Track A")
            val metaB = trackMetadata("Track B")
            shadowOf(playerA.controller).setPackageName(context.packageName)
            shadowOf(playerB.controller).setPackageName(context.packageName)
            shadowOf(playerA.controller).setMetadata(metaA)
            shadowOf(playerB.controller).setMetadata(metaB)
            shadowOf(playerA.controller).setPlaybackState(playbackState(PlaybackState.STATE_PLAYING))
            shadowOf(playerB.controller).setPlaybackState(playbackState(PlaybackState.STATE_PLAYING))

            val onSessionsChanged = MediaWatcher::class.java.getDeclaredMethod(
                "onActiveSessionsChanged", List::class.java,
            ).apply { isAccessible = true }
            val poll = MediaWatcher::class.java.getDeclaredMethod("pollActiveSessions").apply { isAccessible = true }

            onSessionsChanged.invoke(service, listOf(playerA.controller, playerB.controller))

            @Suppress("UNCHECKED_CAST")
            val callbacks = field("activeCallbacks").get(service) as Map<MediaSession.Token, MediaController.Callback>
            val callbackA = callbacks.getValue(playerA.controller.sessionToken)

            // Player A pauses while Player B keeps playing.
            val pausedState = playbackState(PlaybackState.STATE_PAUSED)
            shadowOf(playerA.controller).setPlaybackState(pausedState)
            callbackA.onPlaybackStateChanged(pausedState)
            assertEquals(1, emitted.count { it == ("Track A" to "paused") })

            // Poll runs because Player B is still playing.
            poll.invoke(service)
            assertTrue(handler.hasCallbacks(pollingRunnable))

            // Identical paused callback/metadata from Player A must not emit a duplicate pause event.
            callbackA.onPlaybackStateChanged(pausedState)
            callbackA.onMetadataChanged(metaA)
            assertEquals(
                "Unchanged pause for Player A must not be re-emitted after polling",
                1,
                emitted.count { it == ("Track A" to "paused") },
            )
        } finally {
            playerA.release()
            playerB.release()
            (field("handlerThread").get(service) as android.os.HandlerThread).quitSafely()
        }
    }

    @Implements(MediaController::class)
    class CountingControllerShadow : ShadowMediaController() {
        companion object {
            var metadataReads = 0
        }

        @Implementation
        public override fun getMetadata(): MediaMetadata? {
            metadataReads++
            return super.getMetadata()
        }
    }

    @Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    class CountingPackageManagerShadow : ShadowApplicationPackageManager() {
        companion object {
            var calls = 0
            val flags = mutableListOf<Int>()
        }

        @Implementation
        public override fun getApplicationInfo(packageName: String, flags: Int): ApplicationInfo {
            if (packageName == "org.example.music") {
                calls++
                Companion.flags += flags
            }
            return super.getApplicationInfo(packageName, flags)
        }
    }
}
