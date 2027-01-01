package net.activitywatch.android.watcher

import android.content.ComponentName
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.HandlerThread
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import net.activitywatch.android.RustInterface
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import org.threeten.bp.Instant

/**
 * Watches active media sessions (music, podcasts, video) and logs playback events
 * to ActivityWatch using the NotificationListenerService API.
 *
 * Requires the user to grant "Notification Access" in system settings.
 *
 * Bucket: aw-watcher-android-media
 * Event data: app, title, artist, album, state (playing/paused/stopped)
 */
class MediaWatcher : NotificationListenerService() {

    companion object {
        private const val TAG = "MediaWatcher"
        private const val BUCKET_ID = "aw-watcher-android-media"
        private const val BUCKET_TYPE = "media.playback"
        // How often to poll active media sessions (also bounds how late a segment is written)
        private const val POLL_INTERVAL_MS = 15000L

        fun isNotificationAccessGranted(context: android.content.Context): Boolean {
            val flattenedComponent = ComponentName(context, MediaWatcher::class.java).flattenToString()
            val enabledListeners = android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            // Parse colon-separated list and match exactly to avoid false positives
            return enabledListeners.split(":").any { it == flattenedComponent }
        }
    }

    // Written from the handlerThread (see onCreate), read from handlerThread callbacks/polling;
    // @Volatile guarantees the initialized instance is visible once the init post completes.
    @Volatile private var ri: RustInterface? = null
    private var sessionManager: MediaSessionManager? = null
    private var activeSessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    // ConcurrentHashMap: onDestroy (main thread) and pollActiveSessions (handlerThread) may
    // access these maps concurrently; CHM prevents ConcurrentModificationException.
    private val activeControllers = ConcurrentHashMap<MediaSession.Token, MediaController>()
    private val activeCallbacks = ConcurrentHashMap<MediaSession.Token, MediaController.Callback>()
    // Only touched on handlerThread: callbacks, polling, the session scan and the final
    // writes all run there, so writes never block the service's main thread.
    private val segments = MediaPlaybackSegments<MediaSession.Token> { start, durationSeconds, data ->
        // A pause may arrive while metadata/package lookup is running on this thread.
        if (!collectionPrefs.isLiveCollectionPaused() && collectionGeneration == collectionPrefs.liveCollectionGeneration()) {
            ri?.insertEvent(BUCKET_ID, start, durationSeconds, data)
        }
    }

    // Written on the main thread (disconnect) and the handler thread (register, teardown);
    // read on the handler thread, so callbacks and polls queued around a disconnect return
    // early instead of reopening a segment.
    @Volatile private var connected = false
    @Volatile private var listenerAttached = false
    // Handler thread only. Set only when the native library can't be loaded, which retrying
    // won't fix; a datastore error while creating the bucket is retried on the next poll.
    private var initFailed = false
    // Handler thread only. Caches resolved app labels without GET_META_DATA Binder payloads.
    private val appLabelCache = HashMap<String, String>()
    private val collectionPrefs by lazy { net.activitywatch.android.AWPreferences(this) }
    private var collectionGeneration = 0L

    // Handler thread only. Persisted generation catches quick pause/resume even if
    // teardown cancels the preference listener's posted reset.
    private fun canCollect(): Boolean {
        val generation = collectionPrefs.liveCollectionGeneration()
        if (generation != collectionGeneration) {
            segments.clear()
            collectionGeneration = generation
            // A callback carries the generation in which Android queued its payload.
            // Replace registrations at the boundary; already queued old callbacks can
            // only request a fresh sample, never submit their historical payloads.
            for ((token, controller) in activeControllers) {
                activeCallbacks.remove(token)?.let { controller.unregisterCallback(it) }
                val callback = createMediaCallback(controller)
                controller.registerCallback(callback, handler)
                activeCallbacks[token] = callback
            }
        }
        return !collectionPrefs.isLiveCollectionPaused()
    }

    private val pauseListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == net.activitywatch.android.AWPreferences.LIVE_COLLECTION_PAUSED) {
            handler?.post {
                if (canCollect()) {
                    pollActiveSessions()
                }
                syncPollingSchedule()
            }
        }
    }

    // Demand-driven polling while at least one session is actively playing (or bucket init
    // is pending retry), bounding how late a long segment is flushed without waking every
    // 15s when idle.
    private var handler: android.os.Handler? = null
    private var pollingRunnable: Runnable? = null
    private var pollingScheduled = false
    private val handlerThread = HandlerThread("MediaWatcher").also { it.start() }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "MediaWatcher created")
        handler = android.os.Handler(handlerThread.looper)
        collectionPrefs.registerListener(pauseListener)

        // RustInterface construction and createBucketHelper() can block for seconds, especially at
        // boot. Run them on the handlerThread so they never block the NotificationListenerService
        // main thread. This is posted before the polling runnable and per-session callbacks (all
        // on the same looper), so ri is initialized before the first poll; any event arriving
        // earlier is dropped by the ri?. null-safe calls.
        handler?.post { ensureInitialized() }

        val localRunnable = object : Runnable {
            override fun run() {
                pollingScheduled = false
                if (!connected) return
                ensureInitialized()
                pollActiveSessions()
                // If disconnect() lands while this runs, the teardown it posts removes this.
                syncPollingSchedule()
            }
        }
        pollingRunnable = localRunnable
        sessionManager = getSystemService(MEDIA_SESSION_SERVICE) as? MediaSessionManager
    }

    // Handler thread only. Idempotent, and called again on connect and on every poll, so a
    // disconnect() that drops onCreate's init post, or a datastore that isn't ready yet at
    // boot, doesn't leave ri null for the rest of the process.
    private fun ensureInitialized() {
        if (ri != null || initFailed) return
        try {
            val r = RustInterface(applicationContext)
            // Only once the bucket exists: writes to a missing bucket fail, and a set ri
            // would stop the retries.
            if (r.createBucketHelper(BUCKET_ID, BUCKET_TYPE)) {
                ri = r
            } else {
                Log.w(TAG, "Media bucket not created yet; will retry")
            }
        } catch (e: LinkageError) {
            // System.loadLibrary throws UnsatisfiedLinkError (an Error, not Exception).
            initFailed = true
            Log.e(TAG, "Failed to load native library; media tracking disabled", e)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize media bucket; will retry", e)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "MediaWatcher listener connected")
        listenerAttached = true
        handler?.post {
            if (!listenerAttached) return@post
            ensureInitialized()
            registerActiveSessionListener()
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.i(TAG, "MediaWatcher listener disconnected")
        disconnect()
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "MediaWatcher destroyed")
        collectionPrefs.unregisterListener(pauseListener)
        disconnect()
        // quitSafely still runs the teardown disconnect() just posted.
        handlerThread.quitSafely()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // We rely on MediaSessionManager for media tracking, not individual notifications.
        // This callback is required by NotificationListenerService but we don't need it.
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // Not needed for media tracking.
    }

    /**
     * Register a listener for active media session changes.
     * This is called once on service creation and handles all session lifecycle.
     */
    private fun registerActiveSessionListener() {
        connected = true
        pollingScheduled = false
        pollingRunnable?.let { handler?.removeCallbacks(it) }
        val componentName = ComponentName(this, MediaWatcher::class.java)
        try {
            activeSessionsListener?.let { existing ->
                sessionManager?.removeOnActiveSessionsChangedListener(existing)
            }
            val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                onActiveSessionsChanged(controllers)
            }
            activeSessionsListener = listener
            // Pass handler so session-change callbacks run on handlerThread, same as the polling loop.
            sessionManager?.addOnActiveSessionsChangedListener(listener, componentName, handler)
            // Process currently active sessions
            val activeSessions = sessionManager?.getActiveSessions(componentName)
            if (activeSessions != null) {
                onActiveSessionsChanged(activeSessions)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Notification access not granted: ${e.message}")
        }
        // Arm on the handler thread (after any previous connection's queued teardown) only
        // when playback is active or bucket setup still needs a retry.
        syncPollingSchedule()
    }

    /**
     * Called when the list of active media sessions changes.
     * Registers callbacks for new sessions and cleans up stale ones.
     */
    private fun onActiveSessionsChanged(controllers: List<MediaController>?) {
        if (controllers == null || !connected) return
        canCollect()

        val currentTokens = controllers.map { it.sessionToken }.toSet()

        // Remove callbacks for sessions that are no longer active
        val staleTokens = activeControllers.keys - currentTokens
        val now = Instant.now()
        for (token in staleTokens) {
            // An inactive session no longer reports state, so close its playback now.
            segments.end(token, now)
            val controller = activeControllers.remove(token)
            val callback = activeCallbacks.remove(token)
            if (controller != null && callback != null) {
                controller.unregisterCallback(callback)
                Log.d(TAG, "Unregistered callback for ${controller.packageName}")
            }
        }

        // Register callbacks for new sessions
        for (controller in controllers) {
            val token = controller.sessionToken
            if (!activeControllers.containsKey(token)) {
                val callback = createMediaCallback(controller)
                // Pass handler so all callback methods run on handlerThread, same as the polling loop.
                controller.registerCallback(callback, handler)
                activeControllers[token] = controller
                activeCallbacks[token] = callback
                Log.i(TAG, "Registered callback for ${controller.packageName}")

                // Initial scan only picks up already-playing sessions; avoid fetching
                // MediaMetadata (and embedded album-art Bitmaps) for idle/paused notifications.
                readPlayback(controller, onlyPlaying = true)
            }
        }
        syncPollingSchedule()
    }

    /**
     * Create a MediaController.Callback that logs playback state changes.
     */
    private fun createMediaCallback(controller: MediaController): MediaController.Callback {
        val generation = collectionPrefs.liveCollectionGeneration()
        return object : MediaController.Callback() {
            private fun acceptsPayload(): Boolean {
                if (generation != collectionPrefs.liveCollectionGeneration()) {
                    readPlayback(controller)
                    return false
                }
                return connected && canCollect() && isCurrentObservation(generation)
            }

            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (!acceptsPayload() || state == null) return
                val metadata = controller.metadata
                if (!isCurrentObservation(generation)) return
                if (metadata == null) {
                    if (state.state != PlaybackState.STATE_PLAYING) {
                        segments.end(controller.sessionToken, Instant.now())
                        syncPollingSchedule()
                    }
                    return
                }
                handlePlaybackChange(controller, state, metadata, generation)
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                if (!acceptsPayload() || metadata == null) return
                val state = controller.playbackState ?: return
                if (isCurrentObservation(generation)) {
                    handlePlaybackChange(controller, state, metadata, generation)
                }
            }

            override fun onSessionDestroyed() {
                canCollect()
                val token = controller.sessionToken
                activeControllers.remove(token)
                activeCallbacks.remove(token)?.let { controller.unregisterCallback(it) }
                segments.end(token, Instant.now())
                syncPollingSchedule()
                Log.d(TAG, "Session destroyed for ${controller.packageName}")
            }
        }
    }

    // Capture the generation BEFORE any controller read (Binder calls can block).
    // All acquisition paths use this boundary, including initial registration and callbacks.
    private fun readPlayback(controller: MediaController, onlyPlaying: Boolean = false) {
        if (!connected || !canCollect()) return
        val generation = collectionGeneration
        val state = controller.playbackState
        if (state == null) {
            if (onlyPlaying) {
                segments.end(controller.sessionToken, Instant.now())
                syncPollingSchedule()
            }
            return
        }
        // Check playback state before fetching controller.metadata so idle/paused sessions
        // never parcel MediaMetadata (and embedded album-art Bitmaps) across Binder.
        // Keep the session's lastStateKeys entry intact so identical pause callbacks
        // aren't emitted again while another player keeps polling active.
        if (onlyPlaying && state.state != PlaybackState.STATE_PLAYING) {
            segments.closeOpenSegment(controller.sessionToken, Instant.now())
            syncPollingSchedule()
            return
        }
        val metadata = controller.metadata
        if (!isCurrentObservation(generation)) return
        if (metadata == null) {
            // Some players clear metadata when playback ends.
            if (state.state != PlaybackState.STATE_PLAYING) {
                segments.end(controller.sessionToken, Instant.now())
                syncPollingSchedule()
            }
            return
        }
        handlePlaybackChange(controller, state, metadata, generation)
    }

    private fun isCurrentObservation(generation: Long): Boolean {
        if (generation != collectionPrefs.liveCollectionGeneration() || collectionPrefs.isLiveCollectionPaused()) {
            canCollect()
            return false
        }
        return true
    }

    /**
     * Process a playback state or metadata change and send an event.
     */
    private fun handlePlaybackChange(
        controller: MediaController,
        state: PlaybackState,
        metadata: MediaMetadata,
        generation: Long
    ) {
        if (!connected || !isCurrentObservation(generation)) return
        val packageName = controller.packageName ?: return
        val token = controller.sessionToken

        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: ""
        val album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""

        val playbackState = when (state.state) {
            PlaybackState.STATE_PLAYING -> "playing"
            PlaybackState.STATE_PAUSED -> "paused"
            PlaybackState.STATE_STOPPED -> "stopped"
            PlaybackState.STATE_BUFFERING -> "buffering"
            else -> {
                // Transitional states (none, connecting, etc.) aren't logged, but they
                // aren't playback either.
                segments.end(token, Instant.now())
                syncPollingSchedule()
                return
            }
        }

        // Skip events with no useful metadata, ending any playback they replace.
        if (title.isEmpty() && artist.isEmpty()) {
            segments.end(token, Instant.now())
            syncPollingSchedule()
            return
        }

        val appName = resolveAppLabel(packageName)

        // Build event data
        val data = JSONObject().apply {
            put("app", appName)
            put("package", packageName)
            put("title", title)
            put("artist", artist)
            put("album", album)
            put("state", playbackState)
        }

        // Everything written to the event, so a segment never outlives the data it records.
        val eventKey = "$packageName|$title|$artist|$album|$playbackState"
        // Don't admit metadata read before a pause into a fresh post-resume segment.
        if (!isCurrentObservation(generation)) return
        val changed = segments.observe(token, eventKey, data, playbackState == "playing", Instant.now())
        syncPollingSchedule()
        // Titles and artists are private listening history: log them only when enabled with
        //   adb shell setprop log.tag.MediaWatcher DEBUG
        if (changed && Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "Media event: $playbackState — $artist - $title ($appName)")
        }
    }

    private fun resolveAppLabel(packageName: String): String {
        appLabelCache[packageName]?.let { return it }
        return try {
            val pm = applicationContext.packageManager
            val resolved = pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
            if (appLabelCache.size >= 128) appLabelCache.clear()
            appLabelCache[packageName] = resolved
            resolved
        } catch (e: PackageManager.NameNotFoundException) {
            Log.e(TAG, "Application info not found for package: $packageName", e)
            packageName
        }
    }

    private fun shouldPoll(): Boolean =
        connected && (
            (ri == null && !initFailed) ||
                (!collectionPrefs.isLiveCollectionPaused() && segments.hasOpenSegments)
        )

    private fun syncPollingSchedule() {
        val h = handler ?: return
        val runnable = pollingRunnable ?: return
        val wantPoll = shouldPoll()
        if (wantPoll && !pollingScheduled) {
            pollingScheduled = true
            h.postDelayed(runnable, POLL_INTERVAL_MS)
        } else if (!wantPoll && pollingScheduled) {
            pollingScheduled = false
            h.removeCallbacks(runnable)
        }
    }

    private fun pollActiveSessions() {
        if (!canCollect()) {
            syncPollingSchedule()
            return
        }
        for (controller in activeControllers.values) {
            readPlayback(controller, onlyPlaying = true)
        }
        syncPollingSchedule()
    }

    // Called on the main thread. Teardown runs on the handler thread, after any session scan
    // already running there, so a scan can never register callbacks after it.
    private fun disconnect() {
        listenerAttached = false
        connected = false
        // Drops queued polls, callbacks and a session scan that hasn't started yet.
        handler?.removeCallbacksAndMessages(null)
        val now = Instant.now()
        handler?.post { unregisterAllCallbacks(now) }
    }

    // Handler thread only. Ends at [disconnectedAt] whatever is still playing.
    private fun unregisterAllCallbacks(disconnectedAt: Instant) {
        connected = false
        pollingScheduled = false
        pollingRunnable?.let { handler?.removeCallbacks(it) }
        appLabelCache.clear()
        // Remove the active sessions listener to prevent leaks
        activeSessionsListener?.let { listener ->
            sessionManager?.removeOnActiveSessionsChangedListener(listener)
        }
        activeSessionsListener = null

        // Remove all per-controller callbacks
        for ((token, controller) in activeControllers) {
            activeCallbacks[token]?.let { controller.unregisterCallback(it) }
        }
        activeControllers.clear()
        activeCallbacks.clear()
        if (canCollect()) segments.endAll(disconnectedAt)
    }
}
