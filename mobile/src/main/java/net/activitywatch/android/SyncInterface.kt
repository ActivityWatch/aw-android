package net.activitywatch.android

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.system.Os
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SyncInterface"

/**
 * Per-peer summary from a single sync pass. Carries only the fields needed for
 * the UI: hostname (human-readable device name) and outcome kind. Full detail
 * (buckets, path) stays in the Rust layer.
 */
data class SyncPeer(
    val hostname: String,
    // "imported", "skipped", or "failed" — the "kind" field from PeerOutcome
    val outcome: String,
)

data class SyncStatus(
    val completedAt: Long,
    val success: Boolean,
    // JNI already returns {"success": false, "error": "..."}; keep a bounded
    // copy so the settings line can say why, not just that it failed.
    val error: String? = null,
    // Per-run facts from aw-sync's SyncReport. A boolean cannot tell "moved a
    // million events" from "did nothing"; these can. Every field defaults to
    // the pre-SyncReport payload (activitywatch/aw-server-rust#699), so an
    // older bundled native lib still parses.
    val summary: String? = null,
    // True only when the payload actually carried a SyncReport. The counts default
    // to 0, which is indistinguishable from a real no-op pass, so the renderer
    // keys off this instead of the values.
    val hasReport: Boolean = false,
    val eventsPulled: Int = 0,
    val eventsPushed: Int = 0,
    val peersImported: Int = 0,
    val peersSkipped: Int = 0,
    val peersFailed: Int = 0,
    val warnings: List<String> = emptyList(),
    // Per-peer breakdown from the "peers" array in the JNI response. Empty for
    // older native libs that pre-date the SyncReport JNI output.
    val peers: List<SyncPeer> = emptyList(),
) {
    companion object {
        const val MAX_ERROR_CHARS = 500
        const val MAX_WARNINGS = 5
        // Count keys only. `warnings` is deliberately excluded: it is not a
        // count, so a payload carrying warnings but no counts would mark
        // hasReport and render an invented "pulled 0, pushed 0" line for a
        // pass that never reported its numbers.
        private val REPORT_KEYS = listOf(
            "events_pulled",
            "events_pushed",
            "peers_imported",
            "peers_skipped",
            "peers_failed",
        )
        private val WHITESPACE = Regex("\\s+")

        fun normalizeError(raw: String?): String? =
            raw?.trim()
                ?.replace(WHITESPACE, " ")
                ?.take(MAX_ERROR_CHARS)
                ?.ifBlank { null }

        /**
         * Parse a JNI sync response into a status.
         *
         * Never throws: an unreadable response becomes a failure carrying the
         * raw text, rather than propagating an exception out of the sync path.
         */
        fun fromJniResponse(response: String, completedAt: Long): SyncStatus {
            val json = try {
                JSONObject(response)
            } catch (e: Exception) {
                return SyncStatus(
                    completedAt = completedAt,
                    success = false,
                    error = normalizeError("Unreadable sync response: ${e.message}"),
                )
            }

            val success = json.optBoolean("success", false)
            val warnings = json.optJSONArray("warnings")?.let { arr ->
                (0 until arr.length())
                    .mapNotNull { i -> normalizeError(arr.optString(i, "")) }
                    // Cap after blank-filtering: capping first would drop a
                    // meaningful warning trailing five blank entries.
                    .take(MAX_WARNINGS)
            } ?: emptyList()

            val peers = json.optJSONArray("peers")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val peer = arr.optJSONObject(i) ?: return@mapNotNull null
                    val hostname = peer.optString("hostname", "").ifBlank { return@mapNotNull null }
                    val outcome = peer.optJSONObject("outcome")?.optString("kind", "") ?: ""
                    SyncPeer(hostname = hostname, outcome = outcome)
                }
            } ?: emptyList()

            return SyncStatus(
                completedAt = completedAt,
                success = success,
                error = if (success) {
                    null
                } else {
                    normalizeError(json.optString("error", "")) ?: "sync failed"
                },
                summary = normalizeError(json.optString("message", "")),
                // Any report field counts: a push-only pass carries events_pushed
                // and peer counts but may omit events_pulled.
                hasReport = REPORT_KEYS.any { json.has(it) },
                eventsPulled = json.optInt("events_pulled", 0).coerceAtLeast(0),
                eventsPushed = json.optInt("events_pushed", 0).coerceAtLeast(0),
                peersImported = json.optInt("peers_imported", 0).coerceAtLeast(0),
                peersSkipped = json.optInt("peers_skipped", 0).coerceAtLeast(0),
                peersFailed = json.optInt("peers_failed", 0).coerceAtLeast(0),
                warnings = warnings,
                peers = peers,
            )
        }

        /**
         * SharedPreferences encoding for [peers]. Null means "store nothing"
         * (empty list). Decode never throws: a corrupt prefs value becomes
         * empty rather than crashing the settings screen.
         */
        fun encodePeers(peers: List<SyncPeer>): String? {
            if (peers.isEmpty()) return null
            val arr = JSONArray()
            for (peer in peers) {
                arr.put(
                    JSONObject()
                        .put("hostname", peer.hostname)
                        .put("outcome", peer.outcome),
                )
            }
            return arr.toString()
        }

        fun decodePeers(raw: String?): List<SyncPeer> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                    val hostname = obj.optString("hostname", "").ifBlank { return@mapNotNull null }
                    val outcome = obj.optString("outcome", "")
                    SyncPeer(hostname = hostname, outcome = outcome)
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}

class SyncInterface(context: Context) {

    companion object {
        // Shared across all SyncInterface instances (both Handler chain and AlarmManager path)
        // to prevent concurrent syncBoth() calls from different entry points.
        private val syncInFlight = AtomicBoolean(false)
    }
    private val appContext: Context = context.applicationContext
    private val syncDir: String

    /**
     * Holds the active executor so that [cancel] can interrupt it from any thread.
     * Written once per sync operation (guarded by [syncInFlight]) and read by [cancel].
     */
    @Volatile private var activeExecutor: ExecutorService? = null

    /**
     * Set by [cancel] to stop the SAF copy loop between file iterations without relying solely
     * on thread interruption.  Checked in [copySyncFilesToSafDir] before each file write so that
     * files whose truncate-and-write has not yet started are skipped, limiting the corruption
     * window to at most the file currently being written when cancellation is requested.
     */
    @Volatile private var cancelRequested = false

    /**
     * True while this instance's full sync holds [syncInFlight]. The guard is shared by every
     * instance, so [cancel] must only release it when this instance owns it and its queued
     * task was removed before starting.
     */
    @Volatile private var holdsSyncGuard = false
    
    /**
     * Legacy-folder migration is deferred to the first sync operation instead of
     * running in init: SyncInterface is constructed on the main thread (service
     * onCreate), and the migration traverses and renames sync directories, which
     * can ANR on a large or slow-storage sync dir. Sync workers run on background
     * executors, and performSyncAsync is the single funnel they all pass through,
     * so the first sync always happens after the migration has completed.
     */
    private val migrationLock = Any()

    @Volatile private var legacyFoldersMigrated = false

    private fun ensureLegacyFoldersMigrated() {
        if (legacyFoldersMigrated) return
        synchronized(migrationLock) {
            if (legacyFoldersMigrated) return
            // Only record completion when every planned action applied. A failed
            // rename or deletion leaves the flag unset so the next sync re-runs
            // the migration instead of skipping it with the fork still in place.
            val result = migrateLegacySyncFolders()
            if (result.failed == 0) {
                legacyFoldersMigrated = true
            } else {
                Log.w(
                    TAG,
                    "${result.failed} legacy-folder migration action(s) failed; " +
                        "retrying on the next sync",
                )
                // Never publish a journaled temporary, but a failed stale-folder
                // cleanup must not prevent an otherwise usable native sync.
                if (result.recoveryPending) throw IOException("Legacy sync-folder rename incomplete")
            }
        }
    }

    init {
        syncDir = resolveSyncDirectory(context).absolutePath
        Os.setenv("AW_SYNC_DIR", syncDir, true)
        
        // Set XDG environment variables to app-writable paths
        // This is required for aw-client-rust (used by aw-sync) to create lock files
        val cacheDir = context.cacheDir.absolutePath
        val filesDir = context.filesDir.absolutePath
        
        Os.setenv("XDG_CACHE_HOME", cacheDir, true)
        Os.setenv("XDG_CONFIG_HOME", "$filesDir/config", true)
        Os.setenv("XDG_DATA_HOME", "$filesDir/data", true)

        System.loadLibrary("aw_sync")
        // libaw_sync.so has its own ANDROID_DATA_DIR static; RustInterface.setDataDir
        // only updates libaw_server.so. Point this copy at filesDir so sync reads
        // the same config.toml as the embedded server (ActivityWatch/aw-server-rust#666).
        setDataDir(filesDir)
        Log.i(TAG, "aw-sync initialized with sync dir: $syncDir")
    }

    private fun resolveSyncDirectory(context: Context): File {
        val preferredDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "sync")
        if (preferredDir.exists() || preferredDir.mkdirs()) {
            return preferredDir
        }

        val fallbackDir = File(context.filesDir, "sync")
        if (!fallbackDir.exists() && !fallbackDir.mkdirs()) {
            Log.e(TAG, "Failed to create sync directory: ${fallbackDir.absolutePath}")
        }
        return fallbackDir
    }
    
    // Native JNI functions
    private external fun setDataDir(path: String)
    private external fun syncPullAll(port: Int, hostname: String): String
    private external fun syncPull(port: Int, hostname: String): String
    private external fun syncPush(port: Int, hostname: String): String
    private external fun syncBoth(port: Int, hostname: String): String
    private external fun resetStaging(hostname: String): String
    external fun getSyncDir(): String
    
    private fun getDeviceName(): String = deviceHostname(appContext)

    // Must run on the sync executor while syncInFlight is held, so it can never
    // race a push writing the same staging db.
    private fun resetStagingOnce(hostname: String) {
        val prefs = AWPreferences(appContext)
        when (val result = StagingReset.runOnce(
            isDone = { prefs.isStagingResetDone(hostname) },
            markDone = { prefs.setStagingResetDone(hostname) },
            reset = { resetStaging(hostname) },
        )) {
            StagingReset.Result.AlreadyDone -> Unit
            StagingReset.Result.Done -> Log.i(TAG, "Staging reset done for $hostname")
            is StagingReset.Result.Failed ->
                Log.w(TAG, "Staging reset failed for $hostname, will retry next sync: ${result.reason}")
        }
    }
    
    // Async wrapper for syncPullAll
    fun syncPullAllAsync(callback: (Boolean, String) -> Unit) {
        val hostname = getDeviceName()
        performSyncAsync("Pull All", callback) {
            syncPullAll(ServerPort.value, hostname)
        }
    }
    
    // Async wrapper for syncPush
    fun syncPushAsync(callback: (Boolean, String) -> Unit) {
        val hostname = getDeviceName()
        performSyncAsync("Push", callback) {
            syncPush(ServerPort.value, hostname)
        }
    }
    
    // Async wrapper for syncBoth
    fun syncBothAsync(callback: (Boolean, String) -> Unit) {
        syncBothAsync(mirrorBeforeCallback = true, callback)
    }

    // Background workers must remain active until the SAF mirror completes.
    fun syncBothAndMirrorAsync(callback: (Boolean, String) -> Unit) {
        syncBothAsync(mirrorBeforeCallback = true, callback)
    }

    private fun syncBothAsync(
        mirrorBeforeCallback: Boolean,
        callback: (Boolean, String) -> Unit
    ) {
        if (cancelRequested) {
            Log.i(TAG, "Sync cancelled before starting")
            callback(false, "sync cancelled")
            return
        }
        if (!syncInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "Sync already in flight; skipping concurrent call")
            callback(false, "skipped: sync already in flight")
            return
        }
        holdsSyncGuard = true
        try {
            val hostname = getDeviceName()
            performSyncAsync(
                "Full Sync",
                { success, message ->
                    holdsSyncGuard = false
                    syncInFlight.set(false)
                    // Status persistence now happens in performSyncAsync, which has the
                    // parsed SyncReport; building it here again would discard the counts.
                    callback(success, message)
                },
                mirrorBeforeCallback
            ) {
                resetStagingOnce(hostname)
                syncBoth(ServerPort.value, hostname)
            }
        } catch (t: Throwable) {
            holdsSyncGuard = false
            syncInFlight.set(false)
            throw t
        }
    }
    
    /**
     * Interrupts any in-progress sync and SAF mirror operation.
     *
     * Called by [SyncWorker] via `invokeOnCancellation` when WorkManager stops or cancels
     * the worker.  Three things happen in order:
     *
     * 1. [cancelRequested] is set so that [copySyncFilesToSafDir]'s copy loop stops before
     *    starting the next file's truncate-and-write, bounding the partial-write window to
     *    at most the file currently being copied.
     * 2. [ExecutorService.shutdownNow] sends an interrupt to the executor thread, causing
     *    any blocking I/O to throw [java.io.InterruptedIOException] promptly.
     * 3. If [shutdownNow] removed a queued-but-not-started task, [syncInFlight] is cleared
     *    so that a future sync is not permanently blocked: that task's completion callback,
     *    which normally clears the guard, will never run.
     *
     * A task that has already started keeps the guard until it finishes. Interrupting its
     * thread does not stop the native `syncBoth` call, so clearing the guard then would let
     * a second sync start while the first is still writing.
     */
    fun cancel() {
        cancelRequested = true
        val notStarted = activeExecutor?.shutdownNow().orEmpty()
        if (holdsSyncGuard && notStarted.isNotEmpty()) {
            holdsSyncGuard = false
            syncInFlight.set(false)
        }
    }

    private fun performSyncAsync(
        operation: String,
        callback: (Boolean, String) -> Unit,
        mirrorBeforeCallback: Boolean = false,
        syncFn: () -> String
    ) {
        val executor = Executors.newSingleThreadExecutor()
        activeExecutor = executor
        val handler = Handler(Looper.getMainLooper())

        // cancel() can land before activeExecutor was published or between publishing it
        // and submitting the task. In either case avoid running a cancelled sync and make
        // sure the callback still runs to release syncInFlight.
        if (cancelRequested) {
            executor.shutdownNow()
            Log.i(TAG, "$operation cancelled before submission")
            handler.post { callback(false, "sync cancelled") }
            return
        }

        // cancel() can land between the check above and this submission. The executor is
        // then already shut down, the task never runs, and shutdownNow() reported nothing
        // to clear, so report the failure here: the callback is what releases syncInFlight.
        try {
            executor.execute {
                Log.i(TAG, "Starting sync operation: $operation")
                // Native-sync report kept for the catch path: when mirroring fails after
                // a successful sync, the failure status must still carry the report
                // (counts/warnings) instead of erasing what the pass actually did.
                var nativeStatus: SyncStatus? = null
                // The native sync can't be interrupted once it starts, so a cancelled worker
                // must not reach it: anything it started would outlive the worker and hold
                // syncInFlight until it finished.
                fun cancelledBefore(step: String): Boolean {
                    if (!cancelRequested) return false
                    Log.i(TAG, "$operation cancelled before $step")
                    handler.post { callback(false, "sync cancelled") }
                    return true
                }
                try {
                    if (cancelledBefore("setup")) return@execute
                    // Alarm workers can recreate the process without BackgroundService.
                    // Start and probe the local HTTP server before JNI tries to pull/push.
                    ensureSyncServer(appContext)
                    // Can wait on a shared lock and scan folders, so cancel() may land here.
                    ensureLegacyFoldersMigrated()
                    if (cancelledBefore("native execution")) return@execute
                    val response = syncFn()
                    val status = SyncStatus.fromJniResponse(response, System.currentTimeMillis())
                    nativeStatus = status
                    val success = status.success
                    val message = if (success) {
                        status.summary ?: "sync completed"
                    } else {
                        status.error ?: "sync failed"
                    }

                    // Single choke point for status persistence: every sync operation runs
                    // through here, and this is the only place that holds the SyncReport
                    // returned across the JNI boundary. Persisting per-caller (as the full-sync
                    // path used to) is what left pull/push runs unrecorded.
                    //
                    // A configured SAF directory is part of a successful Android sync, so for
                    // full syncs the persist happens only AFTER mirroring completes: the
                    // settings UI must never show a completed sync while the mirror is still
                    // running. Non-mirroring operations persist immediately as before.
                    Log.i(TAG, "$operation completed: success=$success, message=$message")
                    if (success && mirrorBeforeCallback) {
                        mirrorSyncFilesToSafDir()
                    }
                    persistSyncStatus(status)
                    handler.post { callback(success, message) }
                } catch (t: Throwable) {
                    val native = nativeStatus
                    val status = if (native != null && native.success) {
                        // The native sync itself completed; this failure came from the
                        // post-sync step (mirroring, or delivering the callback), so keep
                        // its report.
                        val step = if (mirrorBeforeCallback) "SAF mirroring failed" else "post-sync step failed"
                        native.copy(
                            completedAt = System.currentTimeMillis(),
                            success = false,
                            error = SyncStatus.normalizeError("$step: ${t.message}"),
                        )
                    } else {
                        SyncStatus(
                            completedAt = System.currentTimeMillis(),
                            success = false,
                            error = SyncStatus.normalizeError("${t.javaClass.simpleName}: ${t.message}"),
                        )
                    }
                    persistSyncStatus(status)
                    handler.post {
                        Log.e(TAG, "$operation failed", t)
                        callback(false, status.error ?: "sync failed")
                    }
                } finally {
                    executor.shutdown()
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.i(TAG, "$operation cancelled before it started")
            handler.post { callback(false, "sync cancelled") }
        }
    }

    /**
     * Persist the terminal status without letting a storage/broadcast failure
     * escape.
     *
     * The completion callback is the caller's only signal that a pass ended — it
     * is what clears [syncInFlight] in [syncBothAsync] and stops the UI waiting.
     * If persistence threw inside [performSyncAsync]'s try (or, worse, inside its
     * catch), the callback would never be posted and every later sync would be
     * rejected as "already in flight". Persistence failing is not the sync
     * failing, so it is logged and the callback still fires.
     */
    private fun persistSyncStatus(status: SyncStatus) {
        try {
            AWPreferences(appContext).setLastSyncStatus(status)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist sync status", e)
        }
    }

    private fun mirrorSyncFilesToSafDir() {
        copySyncFilesToSafDir()
    }

    /**
     * After each successful sync, mirror the contents of the internal sync directory to the
     * user-chosen SAF directory (if one has been configured via SyncSettingsActivity).
     *
     * aw-sync writes to the app-private [syncDir] which is invisible to Syncthing and other
     * file-sync tools on Android 11+. This method mirrors [syncDir] to the SAF-granted tree
     * URI so that external sync tools can reach the data.
     *
     * The mirror is recursive and structure-preserving, which is required for the copy to
     * contain anything at all and for the result to be usable. aw-sync never writes a regular
     * file at the root of the sync directory: `setup_local_remote` in aw-server-rust
     * (`aw-sync/src/sync.rs`) does `path.join(device_id)` and writes `sync.db` inside it
     * (it was `test.db` before ActivityWatch/aw-server-rust#800, and that legacy name is
     * migrated in place on the next push), and on Android the observed tree is one level
     * deeper still, `<syncDir>/<hostname>/<device_id>/sync.db`. The consuming side requires
     * the same nesting:
     * `find_remotes` (`aw-sync/src/util.rs`) keeps only directories and looks for `*.db` one
     * level inside them, so a flattened copy would be ignored even if it were made.
     *
     * Errors propagate to the caller so a configured directory is never reported as successfully
     * synced when the files could not be mirrored there.
     *
     * Stale legacy hostname directories in the SAF tree are removed only after the mirror
     * succeeds, so a leftover local legacy folder can never be re-mirrored after deletion.
     */
    private fun copySyncFilesToSafDir() {
        val uriStr = AWPreferences(appContext).getSyncDirUri() ?: return
        val safUri = Uri.parse(uriStr)
        val safDir = DocumentFile.fromTreeUri(appContext, safUri)
        if (safDir == null || !safDir.isDirectory) {
            throw IOException("Configured SAF directory is not accessible")
        }

        val counts = intArrayOf(0, 0, 0) // [copied, skipped, unchanged]
        val manifestFile = File(appContext.filesDir, SAF_MIRROR_MANIFEST)
        val previous = loadSafMirrorManifest(manifestFile, uriStr)
        val written = HashMap<String, SafMirrorStamp>()
        val mirroredDirectories = mirrorDirectory(File(syncDir), safDir, "", previous, written, counts)
        // Saved before the error checks below so a partial pass still records what it wrote.
        saveSafMirrorManifest(manifestFile, uriStr, written)
        Log.i(TAG, "SAF mirror: copied=${counts[0]} skipped=${counts[1]} unchanged=${counts[2]} → $uriStr")
        if (cancelRequested) {
            throw IOException("SAF mirror cancelled")
        }
        if (counts[1] > 0) {
            throw IOException("SAF mirror skipped ${counts[1]} item(s)")
        }
        // Stale-SAF cleanup runs only after a fully successful mirror: deleting
        // first would let the mirror re-copy a leftover local legacy folder back
        // into the SAF tree (the fork would persist), and deleting after a
        // partial mirror could drop data the local copy still holds. If the
        // local legacy folder could not be renamed, it is deleted here each run
        // after being mirrored, so the Syncthing-visible fork stays gone.
        val hostname = getDeviceName()
        val hostnameNames = mirroredDirectories.keys.filterTo(mutableSetOf()) { '/' !in it }
        val ownHostnameName = mirroredHostnameName(hostnameNames, hostname) {
            SanitizedHostnameMigration.isCaseFoldedSameDir(File(syncDir), it, hostname)
        } ?: return
        val ownHostnameDir = mirroredDirectories.getValue(ownHostnameName)
        deleteStaleSafDatabaseFiles(mirroredDirectories, ownHostnameName)
        deleteStaleSafHostnameDirs(safDir, ownHostnameDir)
    }

    /**
     * Recursively mirror [sourceDir] into [destDir], creating subdirectories as needed so the
     * `<device_id>/` layout aw-sync produces is reproduced verbatim in the SAF tree.
     * Returns actual destinations keyed by their source-relative directory paths.
     */
    private fun mirrorDirectory(
        sourceDir: File,
        destDir: DocumentFile,
        relativeDir: String,
        previous: Map<String, SafMirrorStamp>,
        written: MutableMap<String, SafMirrorStamp>,
        counts: IntArray,
    ): Map<String, DocumentFile> {
        val entries = sourceDir.listFiles() ?: throw IOException("Could not list ${sourceDir.path}")
        // Single query fetching id, name, MIME type, size, and last-modified for every child.
        // Avoids DocumentFile.findFile() rescans and per-entry isDirectory/length/lastModified IPCs.
        val destEntries = listSafChildren(destDir).associateBy { it.name }
        val matches = SafMirrorCleanup.matchChildren(
            entries.map { it.name },
            destEntries.keys,
            destEntries.filterValues { it.isDirectory }.keys,
            entries.filter { it.isDirectory }.map { it.name },
        )
        val mirroredDirs = mutableMapOf<String, DocumentFile>()

        for (entry in entries) {
            if (cancelRequested) {
                Log.i(TAG, "SAF mirror cancelled; stopping before ${entry.name}")
                return mirroredDirs
            }
            try {
                if (entry.isDirectory) {
                    // Reuse an existing subdirectory if present; otherwise create it. A
                    // non-directory of the same name cannot be mirrored into.
                    // Fall back to a case-only variant: case-insensitive
                    // storage would otherwise uniquify the new name (#402).
                    val existing = matches[entry.name]?.let { destEntries[it] }
                    val subDir = when {
                        existing != null && existing.isDirectory -> existing.doc
                        existing != null -> {
                            Log.w(TAG, "SAF entry ${entry.name} exists but is not a directory")
                            counts[1]++
                            continue
                        }
                        else -> createSafDirectory(destDir, entry.name)
                    }
                    if (subDir == null) {
                        Log.w(TAG, "Could not create SAF directory for ${entry.name}")
                        counts[1]++
                        continue
                    }
                    // Providers may alias a requested name or silently uniquify it.
                    // Fail rather than merge two source trees or report a misleading success.
                    if ((existing == null && subDir.name != entry.name) ||
                        mirroredDirs.values.any { it.uri == subDir.uri } ||
                        matches.any { (source, dest) ->
                            source != entry.name && destEntries[dest]?.doc?.uri == subDir.uri
                        }
                    ) {
                        Log.w(TAG, "SAF cannot represent distinct directory ${entry.name}")
                        // SAF has no atomic delete-if-empty operation. A peer can
                        // populate even a fresh directory after we list it, and
                        // DocumentFile.delete() may recursively delete its files.
                        // Leave rejected directories rather than risk peer data.
                        counts[1]++
                        continue
                    }
                    mirroredDirs[relativeDir + entry.name] = subDir
                    mirroredDirs.putAll(
                        mirrorDirectory(entry, subDir, "$relativeDir${entry.name}/", previous, written, counts)
                    )
                } else {
                    // Reuse an existing file if present; otherwise create a new one. A
                    // same-named DIRECTORY must be rejected rather than written into: an
                    // already-populated tree can contain one, and openOutputStream() on a
                    // directory URI fails, which would silently leave the database
                    // uncopied. The directory branch above rejects the mirror case, so
                    // this keeps the two symmetric.
                    val existingFile = destEntries[entry.name]
                    if (existingFile != null && existingFile.isDirectory) {
                        Log.w(TAG, "SAF entry ${entry.name} is a directory; cannot write a file there")
                        counts[1]++
                        continue
                    }
                    val relativePath = relativeDir + entry.name
                    // Read before copying: a source changed mid-copy then differs next run.
                    val sourceLength = entry.length()
                    val sourceModified = entry.lastModified()
                    if (existingFile != null) {
                        val current = SafMirrorStamp(
                            sourceLength, sourceModified, existingFile.length, existingFile.lastModified
                        )
                        if (safMirrorIsUpToDate(previous[relativePath], current)) {
                            written[relativePath] = current
                            counts[2]++
                            continue
                        }
                    }
                    val dest = existingFile?.doc
                        ?: createSafFile(destDir, "application/octet-stream", entry.name)
                    if (dest == null) {
                        Log.w(TAG, "Could not create SAF file for ${entry.name}")
                        counts[1]++
                        continue
                    }
                    // Providers can silently uniquify or rename created files (e.g. "sync (1).db").
                    // Writing into a renamed file would be deleted immediately by stale-DB cleanup
                    // while falsely reporting success.
                    if (existingFile == null && dest.name != entry.name) {
                        Log.w(TAG, "SAF created '${dest.name}' instead of '${entry.name}'; refusing renamed mirror file")
                        dest.delete()
                        counts[1]++
                        continue
                    }
                    val out = appContext.contentResolver.openOutputStream(dest.uri, "wt")
                    if (out == null) {
                        Log.w(TAG, "Null output stream for ${entry.name} in SAF dir")
                        counts[1]++
                        continue
                    }
                    out.use { FileInputStream(entry).use { inp -> inp.copyTo(it, SAF_COPY_BUFFER_SIZE) } }
                    counts[0]++
                    // Queried again in one IPC: the provider assigns the copy's size and timestamp.
                    val (destLength, destModified) = querySafFileMetadata(dest)
                    written[relativePath] =
                        SafMirrorStamp(sourceLength, sourceModified, destLength, destModified)
                }
            } catch (e: IOException) {
                Log.w(TAG, "Failed to copy ${entry.name} to SAF dir: ${e.message}")
                counts[1]++
            } catch (e: SecurityException) {
                Log.w(TAG, "Permission denied copying ${entry.name} to SAF dir: ${e.message}")
                counts[1]++
            }
        }
        return mirroredDirs
    }

    fun getSyncDirectory(): String = syncDir

    private fun migrateLegacySyncFolders(): SanitizedHostnameMigration.MigrationResult {
        val current = getDeviceName()
        val deviceId = localDeviceId()
        // Same candidates and same non-primary-user guard as the before-server pass:
        // this retry must migrate a profile's own pre-suffix folder, not the
        // primary profile's.
        val androidUserId = androidUserIdForUid(android.os.Process.myUid())
        if (!mayMigrateLegacySyncFolders(deviceId, androidUserId)) {
            return SanitizedHostnameMigration.MigrationResult(0, 0)
        }
        val result =
            SanitizedHostnameMigration.migrateSyncFolders(
                File(syncDir),
                current,
                legacyDeviceHostnames(appContext),
                deviceId,
            )
        if (result.moved > 0) {
            Log.i(TAG, "Migrated ${result.moved} leftover sync-folder entries to '$current'")
        }
        return result
    }

    /**
     * Remove database files that the additive SAF mirror left behind in this device's directory.
     *
     * Use the actual mirrored destination for exactly one locally owned directory,
     * including case-only device-id matches. Peer directories are never cleaned.
     */
    private fun deleteStaleSafDatabaseFiles(
        mirroredDirectories: Map<String, DocumentFile>,
        ownHostnameName: String,
    ) {
        val hostname = getDeviceName()
        val deviceId = localDeviceId()
        if (deviceId == null) {
            Log.w(TAG, "Leaving stale SAF databases; local device id unavailable")
            return
        }
        if (!SanitizedHostnameMigration.isSafeDirName(hostname) ||
            !SanitizedHostnameMigration.isSafeDirName(deviceId)
        ) {
            Log.w(TAG, "Leaving stale SAF databases; unsafe own-device directory name")
            return
        }

        val localDeviceDir = File(File(syncDir, hostname), deviceId)
        if (!localDeviceDir.isDirectory) {
            Log.w(TAG, "Leaving stale SAF databases; local own-device directory unavailable")
            return
        }
        val localEntries =
            localDeviceDir.listFiles()
                ?: throw IOException("Could not list local own-device sync directory")
        val localFileNames = localEntries.filter { it.isFile }.mapTo(mutableSetOf()) { it.name }

        val safDeviceDir = mirroredDeviceDirectory(mirroredDirectories, ownHostnameName, deviceId) {
            SanitizedHostnameMigration.isCaseFoldedSameDir(File(syncDir, ownHostnameName), it, deviceId)
        } ?: return
        if (cancelRequested) throw IOException("SAF mirror cancelled")
        val safFiles = listSafChildren(safDeviceDir).filter { !it.isDirectory }.associateBy { it.name }
        val stale = SafMirrorCleanup.staleDatabaseFiles(localFileNames, safFiles.keys)
        for (name in stale.sorted()) {
            if (cancelRequested) throw IOException("SAF mirror cancelled")
            if (safFiles.getValue(name).doc.delete()) {
                Log.i(TAG, "Removed stale SAF database file '$name'")
            } else {
                throw IOException("Could not remove stale SAF database file '$name'")
            }
        }
    }

    private fun deleteStaleSafHostnameDirs(safDir: DocumentFile, mirroredHostnameDir: DocumentFile) {
        // Same list the folder migration uses, so a non-primary user's pre-suffix
        // `<base>/<device_id>` copy is cleaned too. Deletion stays scoped to this
        // device's id below.
        val legacy = legacyDeviceHostnames(appContext)
        val deviceId = localDeviceId()
        val mirroredName = mirroredHostnameDir.name ?: return
        val staleNames = SafMirrorCleanup.staleSafHostnames(legacy, mirroredName)
        if (staleNames.isEmpty()) return
        // List root directories once rather than calling safDir.findFile() per candidate.
        val rootDirs = listSafChildren(safDir).filter { it.isDirectory }.associateBy { it.name }
        for (name in staleNames) {
            val stale = rootDirs[name]?.doc ?: continue
            if (stale.uri == mirroredHostnameDir.uri) continue
            val removed =
                if (deviceId != null) {
                    // Scoped deletion: only remove this device's subdirectory, and
                    // only drop the hostname dir itself when nothing else remains.
                    // Verify via ContentResolver.query directly so a transient SAF query
                    // failure (which DocumentFile.listFiles() silently maps to emptyArray())
                    // can never trigger recursive deletion of peer data.
                    val children = querySafChildrenCompleteOrNull(stale)
                    if (children == null) {
                        Log.w(TAG, "Leaving stale SAF hostname dir '$name'; could not verify contents")
                        false
                    } else {
                        val deviceDir = children.firstOrNull { it.name == deviceId }
                        val deviceGone = deviceDir == null ||
                            deleteDocumentRecursively(deviceDir.doc, isDirectoryHint = deviceDir.isDirectory)
                        val remainingCount = if (deviceGone) querySafChildCountOrNull(stale) else null
                        deviceGone && remainingCount != null && (remainingCount > 0 || stale.delete())
                    }
                } else {
                    // Without the local device id we cannot tell whether a legacy
                    // hostname dir belongs to this device; deleting it wholesale
                    // could destroy other devices' synced data. Leave it.
                    Log.w(TAG, "Leaving stale SAF hostname dir '$name'; local device id unavailable")
                    false
                }
            if (removed) {
                Log.i(TAG, "Removed stale SAF hostname dir '$name'")
            } else {
                Log.w(TAG, "Could not remove stale SAF hostname dir '$name'")
            }
        }
    }

    private fun createSafDirectory(parent: DocumentFile, name: String): DocumentFile? {
        if (parent.uri.scheme != "content") return parent.createDirectory(name)
        return try {
            val created = DocumentsContract.createDocument(
                appContext.contentResolver,
                parent.uri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                name,
            ) ?: return null
            DocumentFile.fromSingleUri(appContext, created)
        } catch (e: Exception) {
            Log.w(TAG, "Could not create SAF directory '$name': ${e.message}")
            null
        }
    }

    private fun createSafFile(parent: DocumentFile, mimeType: String, name: String): DocumentFile? {
        if (parent.uri.scheme != "content") return parent.createFile(mimeType, name)
        return try {
            val created = DocumentsContract.createDocument(
                appContext.contentResolver,
                parent.uri,
                mimeType,
                name,
            ) ?: return null
            DocumentFile.fromSingleUri(appContext, created)
        } catch (e: Exception) {
            Log.w(TAG, "Could not create SAF file '$name': ${e.message}")
            null
        }
    }

    private fun listSafChildren(dir: DocumentFile): List<SafChild> {
        val uri = dir.uri
        if (uri.scheme == "content") {
            return querySafChildren(dir) ?: emptyList()
        }
        return dir.listFiles().mapNotNull { doc ->
            val name = doc.name ?: return@mapNotNull null
            SafChild(doc, name, doc.isDirectory, doc.length(), doc.lastModified())
        }
    }

    private fun querySafChildren(dir: DocumentFile, requireComplete: Boolean = false): List<SafChild>? {
        return try {
            val uri = dir.uri
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                uri,
                DocumentsContract.getDocumentId(uri),
            )
            val cursor = appContext.contentResolver.query(
                childrenUri,
                SAF_CHILD_PROJECTION,
                null,
                null,
                null,
            ) ?: return null
            cursor.use {
                if (requireComplete && SafMirrorCleanup.completeChildCount(it) == null) {
                    return null
                }
                val idCol = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                val modifiedCol = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val children = ArrayList<SafChild>(it.count.coerceAtLeast(0))
                while (it.moveToNext()) {
                    val docId = it.getString(idCol)
                    val name = it.getString(nameCol)
                    if (docId.isNullOrBlank() || name == null) continue
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(uri, docId)
                    val doc = DocumentFile.fromSingleUri(appContext, childUri) ?: continue
                    val isDirectory = it.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR
                    val length = if (it.isNull(sizeCol)) 0L else it.getLong(sizeCol)
                    val lastModified = if (it.isNull(modifiedCol)) 0L else it.getLong(modifiedCol)
                    children.add(SafChild(doc, name, isDirectory, length, lastModified))
                }
                children
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not list SAF children for ${dir.uri}: ${e.message}")
            null
        }
    }

    private fun querySafChildrenCompleteOrNull(dir: DocumentFile): List<SafChild>? {
        val uri = dir.uri
        if (uri.scheme == "file") {
            val path = uri.path ?: return null
            val files = File(path).listFiles() ?: return null
            val docMap = dir.listFiles().associateBy { it.name }
            return files.mapNotNull { f ->
                val doc = docMap[f.name] ?: return@mapNotNull null
                SafChild(doc, f.name, f.isDirectory, f.length(), f.lastModified())
            }
        }
        return querySafChildren(dir, requireComplete = true)
    }

    private fun querySafFileMetadata(doc: DocumentFile): Pair<Long, Long> {
        val uri = doc.uri
        if (uri.scheme == "content") {
            try {
                val cursor = appContext.contentResolver.query(
                    uri,
                    SAF_METADATA_PROJECTION,
                    null,
                    null,
                    null,
                )
                cursor?.use {
                    if (it.moveToFirst()) {
                        val sizeCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                        val modifiedCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        val length = if (sizeCol >= 0 && !it.isNull(sizeCol)) it.getLong(sizeCol) else 0L
                        val modified = if (modifiedCol >= 0 && !it.isNull(modifiedCol)) it.getLong(modifiedCol) else 0L
                        return length to modified
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not query metadata for ${doc.uri}: ${e.message}")
            }
        }
        return doc.length() to doc.lastModified()
    }

    private fun querySafChildCountOrNull(dir: DocumentFile): Int? {
        return try {
            val uri = dir.uri
            if (uri.scheme == "file") {
                val path = uri.path ?: return null
                return File(path).listFiles()?.size
            }
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                uri,
                DocumentsContract.getDocumentId(uri),
            )
            val cursor = appContext.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null,
            ) ?: return null
            cursor.use { SafMirrorCleanup.completeChildCount(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Could not verify SAF directory children for ${dir.name}: ${e.message}")
            null
        }
    }

    private fun deleteDocumentRecursively(doc: DocumentFile, isDirectoryHint: Boolean? = null): Boolean {
        val isDir = isDirectoryHint ?: doc.isDirectory
        if (isDir) {
            for (child in listSafChildren(doc)) {
                if (!deleteDocumentRecursively(child.doc, isDirectoryHint = child.isDirectory)) return false
            }
        }
        return doc.delete()
    }

    private fun localDeviceId(): String? =
        File(appContext.filesDir, "device_id").takeIf { it.isFile }?.readText()?.trim()?.takeIf {
            it.isNotEmpty()
        }
}

/** Resolve the listed local hostname, but never conflate two real case variants. */
internal fun mirroredHostnameName(
    listed: Set<String>,
    hostname: String,
    isSameLocalDirectory: (String) -> Boolean,
): String? = if (hostname in listed) hostname else listed.singleOrNull(isSameLocalDirectory)

/** Resolve an own-device destination using its listed local directory identity. */
internal fun <T> mirroredDeviceDirectory(
    directories: Map<String, T>,
    hostname: String,
    deviceId: String,
    isSameLocalDirectory: (String) -> Boolean,
): T? {
    val prefix = "$hostname/"
    val deviceNames = directories.keys.filter { it.startsWith(prefix) }
        .map { it.removePrefix(prefix) }.filterTo(mutableSetOf()) { '/' !in it }
    val listedName = mirroredHostnameName(deviceNames, deviceId, isSameLocalDirectory) ?: return null
    return directories[prefix + listedName]
}

private const val SAF_MIRROR_MANIFEST = "saf_mirror_manifest.json"
private const val SAF_COPY_BUFFER_SIZE = 64 * 1024

private val SAF_CHILD_PROJECTION = arrayOf(
    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
    DocumentsContract.Document.COLUMN_MIME_TYPE,
    DocumentsContract.Document.COLUMN_SIZE,
    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
)

private val SAF_METADATA_PROJECTION = arrayOf(
    DocumentsContract.Document.COLUMN_SIZE,
    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
)

private data class SafChild(
    val doc: DocumentFile,
    val name: String,
    val isDirectory: Boolean,
    val length: Long,
    val lastModified: Long,
)

/** Size and modification time of a source file and its SAF copy. */
internal data class SafMirrorStamp(
    val sourceLength: Long,
    val sourceModified: Long,
    val destLength: Long,
    val destModified: Long,
) {
    fun encode(): String = "$sourceLength,$sourceModified,$destLength,$destModified"

    companion object {
        fun decode(value: String): SafMirrorStamp? {
            val parts = value.split(",").mapNotNull { it.toLongOrNull() }
            return if (parts.size == 4) SafMirrorStamp(parts[0], parts[1], parts[2], parts[3]) else null
        }
    }
}

/**
 * Whether a mirrored file can be left alone: neither the source nor the SAF copy has
 * changed since this app wrote that copy ([written], recorded right after the write).
 *
 * A same-sized copy with a newer timestamp is not enough on its own. The SAF folder is
 * shared with other tools, which can put a different file there, so only a copy this app
 * wrote and nothing has modified since is trusted to hold the source's content.
 */
internal fun safMirrorIsUpToDate(written: SafMirrorStamp?, current: SafMirrorStamp): Boolean =
    written != null && current.sourceModified > 0 && current.destModified > 0 && written == current

/** Stamps from the last mirror into [treeUri]; empty if it was for another folder. */
internal fun loadSafMirrorManifest(file: File, treeUri: String): Map<String, SafMirrorStamp> {
    return try {
        if (!file.isFile) return emptyMap()
        val json = JSONObject(file.readText())
        if (json.optString("tree") != treeUri) return emptyMap()
        val files = json.optJSONObject("files") ?: return emptyMap()
        files.keys().asSequence()
            .mapNotNull { path -> SafMirrorStamp.decode(files.optString(path))?.let { path to it } }
            .toMap()
    } catch (e: Exception) {
        // A missing or unreadable manifest only costs one full copy.
        emptyMap()
    }
}

internal fun saveSafMirrorManifest(file: File, treeUri: String, stamps: Map<String, SafMirrorStamp>) {
    val files = JSONObject()
    stamps.forEach { (path, stamp) -> files.put(path, stamp.encode()) }
    try {
        file.writeText(JSONObject().put("tree", treeUri).put("files", files).toString())
    } catch (e: IOException) {
        Log.w(TAG, "Could not save SAF mirror manifest: ${e.message}")
    }
}

internal fun existingAwSyncDirectory(context: Context): File? {
    val preferred = File(context.getExternalFilesDir(null) ?: context.filesDir, "sync")
    if (preferred.isDirectory) return preferred
    val fallback = File(context.filesDir, "sync")
    return fallback.takeIf { it.isDirectory }
}
