package net.activitywatch.android

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

internal fun syncServerInfoUrl(): URL =
    URL("http://127.0.0.1:${ServerPort.value}/api/0/info")

internal fun syncServerReady(
    serverStarted: Boolean,
    open: (URL) -> HttpURLConnection = {
        it.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
    },
): Boolean {
    // An arbitrary listener must not prevent us from starting our own server.
    if (!serverStarted) return false
    val connection = open(syncServerInfoUrl())
    return try {
        // /api/0/info is public, even with dashboard auth enabled. Never send
        // the key to a loopback listener or follow its redirects elsewhere.
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 500
        connection.readTimeout = 500
        connection.responseCode == HttpURLConnection.HTTP_OK
    } catch (_: java.io.IOException) {
        false
    } finally {
        connection.disconnect()
    }
}

/** Run on the sync executor, whose lifetime is owned by WorkManager on cold starts. */
internal fun ensureSyncServer(context: Context) {
    // Match the foreground path: configure auth before Rust reads config.toml.
    synchronized(BackgroundService.sanitizedMigrationLock) {
        ensureDashboardApiKey(context)
    }
    awaitSyncServer(
        start = {
            val rust = RustInterface(context)
            synchronized(BackgroundService.sanitizedMigrationLock) {
                migrateSyncFoldersBeforeServer(context)
                rust.startServerTask()
                if (!RustInterface.serverStarted) {
                    throw java.io.IOException("Local ActivityWatch server could not start on port ${ServerPort.value}")
                }
            }
        },
        ready = { syncServerReady(RustInterface.serverStarted) },
    )
    Log.i("SyncInterface", "Local server ready for sync on port ${ServerPort.value}")
}

/** Called under the same lock on both foreground and worker startup paths. */
internal fun migrateSyncFoldersBeforeServer(context: Context) {
    val syncDir = existingAwSyncDirectory(context) ?: return
    val deviceId = File(context.filesDir, "device_id")
        .takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    // A non-primary user shares its legacy hostname candidates with user 0, but now
    // migrates to a different hostname. Without its own device id the planner may
    // rename a whole legacy folder, which here could be the main profile's. A
    // profile with no device id has never run its server, so it has nothing to move.
    if (deviceId == null && androidUserIdForUid(android.os.Process.myUid()) != 0) return
    val result = SanitizedHostnameMigration.migrateSyncFolders(
        syncDir, deviceHostname(context), legacyDeviceHostnames(context), deviceId,
    )
    if (result.failed > 0) {
        Log.w("SyncInterface", "${result.failed} sync-folder migration action(s) failed; retry on next start")
    }
}
