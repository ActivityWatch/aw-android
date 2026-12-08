package net.activitywatch.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Scoped storage protects the external app directory only on Android 10+. */
internal fun preferredSyncDirectory(context: Context): File = File(
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
        File(context.filesDir, ".private-sync-migration-complete").isFile) context.filesDir
    else context.getExternalFilesDir(null) ?: context.filesDir,
    "sync",
)

/**
 * Run off the main thread, before native sync opens any staging database. Never fall
 * back to external storage on Android 8–9, even when migration fails. A partial copy
 * is retryable: each file is published atomically. Legacy sources are preserved:
 * another app can replace a source between comparison and deletion, so automatic
 * cleanup cannot be safe. Conflicts stop migration rather than lose either copy.
 */
internal fun migratePrivateSyncStorage(context: Context, externalWritersPaused: Boolean = false) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
    synchronized(privateSyncMigrationLock) {
        if (legacySyncMirrorNeedsReselection(context, AWPreferences(context).getSyncDirUri())) {
            throw IOException(LEGACY_SYNC_MIRROR_HELP)
        }
        val complete = File(context.filesDir, ".private-sync-migration-complete")
        // External sync tools may recreate the old tree. Once relocated, private
        // staging is authoritative; never re-import or delete the recreated data.
        if (complete.isFile) return
        val external = context.getExternalFilesDir(null)
            ?: throw IOException("Legacy sync storage is unavailable; retry when external storage is mounted")
        val source = File(external, "sync")
        // Confirmation belongs to this copy attempt, never to a later service
        // start or retry. A persisted approval cannot prove writers are paused.
        if (source.exists() && !externalWritersPaused) {
            throw IOException(PRIVATE_SYNC_MIGRATION_HELP)
        }
        // Its journal lives beside sync/, not inside it. Resolve the old rename
        // before moving the tree so a stranded temporary never loses its identity.
        if (Files.isSymbolicLink(source.toPath()) ||
            !SanitizedHostnameMigration.recoverCaseRename(source)) {
            throw IOException("Legacy sync rename recovery incomplete")
        }
        migrateSyncStorage(source, File(context.filesDir, "sync"))
        complete.outputStream().use { it.fd.sync() }
    }
}

internal const val PRIVATE_SYNC_MIGRATION_HELP =
    "Pause Syncthing and any other tool using the old Android/data sync folder. " +
        "In Sync Settings, tap Prepare Private Storage, then keep those tools paused until sync succeeds."

internal const val LEGACY_SYNC_MIRROR_HELP =
    "In Sync Settings, tap Choose Directory and select a shared folder outside Android/data, " +
        "then point Syncthing or your file-sync tool there. The old sync folder is no longer used."

/** ExternalStorageProvider document IDs identify a volume and a volume-relative path. */
internal fun legacySyncMirrorNeedsReselection(context: Context, uriString: String?): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || uriString == null) return false
    val uri = Uri.parse(uriString)
    if (uri.authority != "com.android.externalstorage.documents") return false
    val id = try {
        DocumentsContract.getTreeDocumentId(uri)
    } catch (_: IllegalArgumentException) {
        return false
    }
    val parts = id.split(':', limit = 2)
    if (parts.size != 2) return false
    val external = context.getExternalFilesDir(null) ?: return false
    val volume = context.getSystemService(StorageManager::class.java).getStorageVolume(external)
        ?: return false
    val volumeId = if (volume.isPrimary) "primary" else volume.uuid ?: return false
    if (!parts[0].equals(volumeId, ignoreCase = true)) return false
    // Shared external storage is case-insensitive, including emulated storage.
    val mirror = File("/", parts[1]).canonicalPath.trimEnd('/').lowercase(java.util.Locale.ROOT)
    val legacy = "/Android/data/${context.packageName}/files/sync".lowercase(java.util.Locale.ROOT)
    return mirror == legacy || mirror.startsWith("$legacy/") || legacy.startsWith("$mirror/")
}

private val privateSyncMigrationLock = Any()

internal fun migrateSyncStorage(source: File, destination: File) {
    // One bounded scratch file, outside sync/ so neither native sync nor the SAF
    // mirror can publish a partial copy after process death. Retry reclaims it.
    val temporary = File(destination.parentFile, ".private-sync-migration-copy")
    if (temporary.exists() && !temporary.delete()) throw IOException("Cannot clean interrupted sync copy")
    migrateSyncStorageEntries(source, destination, temporary)
}

private fun migrateSyncStorageEntries(source: File, destination: File, temporary: File) {
    // Do not follow symlinks in a directory previously stored outside the sandbox.
    if (Files.isSymbolicLink(source.toPath())) throw IOException("Sync source is a symbolic link")
    if (!source.exists()) return
    if (!source.isDirectory) throw IOException("Sync source is not a directory")
    if (Files.isSymbolicLink(destination.toPath())) throw IOException("Sync destination is a symbolic link")
    if (!destination.isDirectory && !destination.mkdirs()) throw IOException("Cannot create private sync directory")
    val children = source.listFiles() ?: throw IOException("Cannot read legacy sync directory")
    for (child in children) {
        val target = File(destination, child.name)
        if (Files.isSymbolicLink(child.toPath()) || Files.isSymbolicLink(target.toPath())) {
            throw IOException("Sync entry is a symbolic link")
        }
        if (child.isDirectory) {
            migrateSyncStorageEntries(child, target, temporary)
        } else if (child.isFile) {
            if (target.exists()) {
                if (!target.isFile || !sameSyncFile(child, target)) {
                    throw IOException("Legacy and private sync files differ")
                }
            } else {
                try {
                    child.inputStream().use { input ->
                        temporary.outputStream().use { output ->
                            input.copyTo(output)
                            output.fd.sync()
                        }
                    }
                    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    temporary.delete()
                }
            }
            // Do not delete: external writers do not participate in our lock.
        } else {
            throw IOException("Unsupported legacy sync entry")
        }
    }
    // Leave the entire external tree for explicit cleanup after verifying sync.
}

private fun sameSyncFile(first: File, second: File): Boolean {
    if (first.length() != second.length()) return false
    first.inputStream().buffered().use { left ->
        second.inputStream().buffered().use { right ->
            val leftBytes = ByteArray(DEFAULT_BUFFER_SIZE)
            val rightBytes = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val size = left.read(leftBytes)
                if (size == -1) return right.read() == -1
                var received = 0
                while (received < size) {
                    val count = right.read(rightBytes, received, size - received)
                    if (count == -1) return false
                    received += count
                }
                for (index in 0 until size) {
                    if (leftBytes[index] != rightBytes[index]) return false
                }
            }
        }
    }
}
