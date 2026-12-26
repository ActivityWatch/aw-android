package net.activitywatch.android

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import net.activitywatch.android.watcher.PauseIntervalStore

class AWPreferences(context: Context) {
    private val sharedPreferences: SharedPreferences =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    companion object {
        // Live readers must not see a closed interval with the preceding generation.
        // Shared across instances; interval-store operations never acquire this lock.
        private val collectionTransitionLock = Any()
        // Accessibility payload times use uptime. No callbacks survive process death;
        // never interpret a persisted uptime from a previous boot as a boundary.
        private var accessibilityBoundaryUptime = Long.MIN_VALUE
        const val PREFERENCES_NAME = "AWPreferences"
        const val LIVE_COLLECTION_PAUSED = "liveCollectionPaused"
        // Changes on every transition, including a pause that writes true over a stale true.
        const val LIVE_COLLECTION_GENERATION = "liveCollectionGeneration"
        const val LAST_SYNC_STATUS_CHANGED_ACTION =
            "net.activitywatch.android.LAST_SYNC_STATUS_CHANGED"
    }

    private val appContext = context.applicationContext

    // The interval rename commits the state. The preference remains the migration fallback
    // and listener notification, not a second authority after a process dies mid-transition.
    fun isLiveCollectionPaused(): Boolean = synchronized(collectionTransitionLock) {
        PauseIntervalStore(appContext).isPaused(
            sharedPreferences.getBoolean(LIVE_COLLECTION_PAUSED, false)
        )
    }

    fun setLiveCollectionPaused(paused: Boolean): Boolean = synchronized(collectionTransitionLock) {
        // Record the history interval *before* flipping the flag: the usage importer
        // subtracts these intervals from every import window, so the boundary is effective
        // before any later import can observe the pause. Ordering is what keeps a session
        // that is open at pause time from being persisted with an end inside the private
        // window (heartbeat merge never shortens a stored event, so that could not be
        // repaired afterwards).
        val store = PauseIntervalStore(appContext)
        val now = System.currentTimeMillis()
        val persisted = if (paused) store.recordPause(now) else store.recordResume(now)
        if (!persisted) {
            // Flipping the flag without the interval would let the next import start the
            // exclusion at a later time and store the interval since the user's pause.
            // Fail closed: stay in the current state rather than report a pause that does
            // not hold.
            Log.e("AWPreferences", "Unable to persist the pause interval; not changing collection state")
            return@synchronized false
        }

        accessibilityBoundaryUptime = SystemClock.uptimeMillis()
        sharedPreferences.edit()
            .putBoolean(LIVE_COLLECTION_PAUSED, paused)
            .putLong(LIVE_COLLECTION_GENERATION, liveCollectionGeneration() + 1L)
            .apply()
        true
    }

    fun acceptsAccessibilityEvent(eventUptime: Long): Boolean = synchronized(collectionTransitionLock) {
        !isLiveCollectionPaused() && eventUptime > accessibilityBoundaryUptime
    }

    fun liveCollectionGeneration(): Long = synchronized(collectionTransitionLock) {
        sharedPreferences.getLong(LIVE_COLLECTION_GENERATION, 0L)
    }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener)
    }

    // To check if it is the first time the app is being run
    // Set to false when user finishes onboarding
    fun isFirstTime(): Boolean {
        return sharedPreferences.getBoolean("isFirstTime", true)
    }

    // To set the first time flag to false after the first run
    fun setFirstTimeRunFlag() {
        val editor = sharedPreferences.edit()
        editor.putBoolean("isFirstTime", false)
        editor.apply()
    }

    // Optional: To reset the first time flag to true (for debugging, perhaps)
    fun resetFirstTimeRunFlag() {
        val editor = sharedPreferences.edit()
        editor.putBoolean("isFirstTime", true)
        editor.apply()
    }

    // To check if the hostname migration has already been run
    fun hasMigratedHostname(): Boolean {
        return sharedPreferences.getBoolean("hasMigratedHostname", false)
    }

    // To mark the hostname migration as done so it won't run again
    fun setHostnameMigrated() {
        sharedPreferences.edit().putBoolean("hasMigratedHostname", true).apply()
    }

    // Sanitized-hostname follow-up (ActivityWatch/aw-android#272). Distinct from
    // hasMigratedHostname, which only rewrites unknown/Unknown and is already true
    // on devices that still store the pre-#183 marketing name.
    fun sanitizedHostnameMigratedTo(): String? {
        return sharedPreferences.getString("sanitizedHostnameMigratedTo", null)
    }

    fun setSanitizedHostnameMigratedTo(hostname: String) {
        sharedPreferences.edit().putString("sanitizedHostnameMigratedTo", hostname).apply()
    }

    fun hasMigratedWatcherAndroidBucketNames(): Boolean {
        return sharedPreferences.getBoolean("hasMigratedWatcherAndroidBucketNames", false)
    }

    fun setWatcherAndroidBucketNamesMigrated() {
        sharedPreferences
            .edit()
            .putBoolean("hasMigratedWatcherAndroidBucketNames", true)
            .apply()
    }

    fun hasMigratedNotifyOptIn(): Boolean {
        return sharedPreferences.getBoolean("hasMigratedNotifyOptIn", false)
    }

    fun setNotifyOptInMigrated() {
        sharedPreferences.edit().putBoolean("hasMigratedNotifyOptIn", true).apply()
    }

    // Written once by DatastoreStartup before the datastore opens; null until then.
    fun notifyOptInExistingData(): Boolean? {
        if (!sharedPreferences.contains("notifyOptInExistingData")) return null
        return sharedPreferences.getBoolean("notifyOptInExistingData", false)
    }

    // commit(), not apply(): if the process died before an async write reached disk, the
    // next start would re-derive the signal from a datastore this install already created.
    fun setNotifyOptInExistingData(existing: Boolean): Boolean =
        sharedPreferences.edit().putBoolean("notifyOptInExistingData", existing).commit()

    // Per hostname, since staging lives under {sync_dir}/{hostname}/ (see StagingReset).
    fun isStagingResetDone(hostname: String): Boolean {
        return sharedPreferences.getBoolean(StagingReset.prefKey(hostname), false)
    }

    fun setStagingResetDone(hostname: String) {
        sharedPreferences.edit().putBoolean(StagingReset.prefKey(hostname), true).apply()
    }

    fun hasRequestedNotificationPermission(): Boolean {
        return sharedPreferences.getBoolean("hasRequestedNotificationPermission", false)
    }

    fun setNotificationPermissionRequested() {
        sharedPreferences.edit().putBoolean("hasRequestedNotificationPermission", true).apply()
    }

    // Sync is off by default; user must explicitly enable it once a sync directory
    // is configured (e.g. via Storage Access Framework).
    fun isSyncEnabled(): Boolean {
        return sharedPreferences.getBoolean("syncEnabled", false)
    }

    fun setSyncEnabled(enabled: Boolean) {
        sharedPreferences.edit().putBoolean("syncEnabled", enabled).apply()
    }

    // SAF URI for the user-chosen sync directory (content:// URI string, or null if not configured).
    // The URI has persisted permission granted via contentResolver.takePersistableUriPermission().
    fun getSyncDirUri(): String? {
        return sharedPreferences.getString("syncDirUri", null)
    }

    fun setSyncDirUri(uri: String?) {
        sharedPreferences.edit().putString("syncDirUri", uri).apply()
    }

    fun getLastSyncStatus(): SyncStatus? {
        val completedAt = sharedPreferences.getLong("lastSyncCompletedAt", 0L)
        if (completedAt == 0L) return null

        return SyncStatus(
            completedAt = completedAt,
            success = sharedPreferences.getBoolean("lastSyncSucceeded", false),
            error = sharedPreferences.getString("lastSyncError", null)
                ?.takeIf { it.isNotEmpty() },
            summary = sharedPreferences.getString("lastSyncSummary", null)
                ?.takeIf { it.isNotEmpty() },
            hasReport = sharedPreferences.getBoolean("lastSyncHasReport", false),
            eventsPulled = sharedPreferences.getInt("lastSyncEventsPulled", 0),
            eventsPushed = sharedPreferences.getInt("lastSyncEventsPushed", 0),
            peersImported = sharedPreferences.getInt("lastSyncPeersImported", 0),
            peersSkipped = sharedPreferences.getInt("lastSyncPeersSkipped", 0),
            peersFailed = sharedPreferences.getInt("lastSyncPeersFailed", 0),
            // Warnings are normalized to single lines before they get here, so a
            // newline join round-trips exactly and unlike a JSON array it cannot
            // fail to parse.
            warnings = sharedPreferences.getString("lastSyncWarnings", null)
                ?.split("\n")
                ?.filter { it.isNotEmpty() }
                ?: emptyList(),
            peers = SyncStatus.decodePeers(
                sharedPreferences.getString("lastSyncPeers", null),
            ),
        )
    }

    fun setLastSyncStatus(status: SyncStatus) {
        val editor = sharedPreferences.edit()
            .putLong("lastSyncCompletedAt", status.completedAt)
            .putBoolean("lastSyncSucceeded", status.success)
            .putBoolean("lastSyncHasReport", status.hasReport)
            .putInt("lastSyncEventsPulled", status.eventsPulled)
            .putInt("lastSyncEventsPushed", status.eventsPushed)
            .putInt("lastSyncPeersImported", status.peersImported)
            .putInt("lastSyncPeersSkipped", status.peersSkipped)
            .putInt("lastSyncPeersFailed", status.peersFailed)
        val error = status.error?.takeIf { it.isNotEmpty() }
        if (error == null) {
            editor.remove("lastSyncError")
        } else {
            editor.putString("lastSyncError", error)
        }
        val summary = status.summary?.takeIf { it.isNotEmpty() }
        if (summary == null) {
            editor.remove("lastSyncSummary")
        } else {
            editor.putString("lastSyncSummary", summary)
        }
        if (status.warnings.isEmpty()) {
            editor.remove("lastSyncWarnings")
        } else {
            editor.putString("lastSyncWarnings", status.warnings.joinToString("\n"))
        }
        val peersEncoded = SyncStatus.encodePeers(status.peers)
        if (peersEncoded == null) {
            editor.remove("lastSyncPeers")
        } else {
            editor.putString("lastSyncPeers", peersEncoded)
        }
        editor.apply()
        appContext.sendBroadcast(
            android.content.Intent(LAST_SYNC_STATUS_CHANGED_ACTION).setPackage(appContext.packageName)
        )
    }

    // When the SyncScheduler registers the next run (on start or after each completed sync),
    // it records the epoch-ms of that run here so the UI can display the actual scheduled time
    // rather than computing it from lastCompletedAt + interval (which diverges after restarts).
    // Returns 0L if no scheduled time has been recorded yet.
    fun getSchedulerNextRunAt(): Long {
        return sharedPreferences.getLong("schedulerNextRunAt", 0L)
    }

    fun setSchedulerNextRunAt(epochMs: Long) {
        sharedPreferences.edit().putLong("schedulerNextRunAt", epochMs).apply()
    }

    // When the in-process Handler chain last ran a pass (epoch-ms), or null: whether it
    // synced or found a sync already in flight, it has scheduled its next pass. Only that
    // chain records it. The AlarmManager fallback uses it to tell whether the chain is still
    // on schedule, and its own syncs must not make the chain look alive.
    fun getHandlerPassAt(): Long? =
        sharedPreferences.getLong("handlerPassAt", 0L).takeIf { it > 0L }

    fun setHandlerPassAt(epochMs: Long) {
        sharedPreferences.edit().putLong("handlerPassAt", epochMs).apply()
    }

    // BrowserProbeMemory state for PackageManager-detected browsers, as its own JSON.
    fun getBrowserProbeState(): String? = sharedPreferences.getString("browserProbeState", null)

    fun setBrowserProbeState(json: String) {
        sharedPreferences.edit().putString("browserProbeState", json).apply()
    }

    // Dashboard authentication. Defaults to true so first-run gets a key generated
    // automatically. Set to false when the user explicitly disables auth in settings;
    // ensureDashboardApiKey() checks this before generating a new key so that the
    // "disabled" setting survives app restarts.
    fun isDashboardAuthEnabled(): Boolean {
        return sharedPreferences.getBoolean("dashboardAuthEnabled", true)
    }

    fun setDashboardAuthEnabled(enabled: Boolean) {
        sharedPreferences.edit().putBoolean("dashboardAuthEnabled", enabled).commit()
    }

    // aw-webui Appearance setting (`light` / `dark` / `auto`). Native Auth/Sync
    // screens read this because they cannot see WebView localStorage.
    fun getWebUiTheme(): String {
        return normalizeWebUiTheme(sharedPreferences.getString("webUiTheme", "auto"))
    }

    fun setWebUiTheme(setting: String) {
        sharedPreferences.edit().putString("webUiTheme", normalizeWebUiTheme(setting)).apply()
    }
}
