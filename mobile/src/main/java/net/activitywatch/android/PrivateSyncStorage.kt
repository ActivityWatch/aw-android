package net.activitywatch.android

import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Scoped storage protects the external app directory only on Android 10+. */
internal fun preferredSyncDirectory(context: Context): File = File(
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) context.filesDir
    else context.getExternalFilesDir(null) ?: context.filesDir,
    "sync",
)

/**
 * Run off the main thread, before native sync opens any staging database. Never fall
 * back to external storage on Android 8–9, even when migration fails. A partial copy
 * is retryable: each file is published atomically, and its source is removed only
 * after publication. Conflicting files stop migration rather than lose either copy.
 */
internal fun migratePrivateSyncStorage(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
    val external = context.getExternalFilesDir(null) ?: return
    synchronized(privateSyncMigrationLock) {
        val source = File(external, "sync")
        // Its journal lives beside sync/, not inside it. Resolve the old rename
        // before moving the tree so a stranded temporary never loses its identity.
        if (Files.isSymbolicLink(source.toPath()) ||
            !SanitizedHostnameMigration.recoverCaseRename(source)) {
            throw IOException("Legacy sync rename recovery incomplete")
        }
        migrateSyncStorage(source, File(context.filesDir, "sync"))
    }
}

private val privateSyncMigrationLock = Any()

internal fun migrateSyncStorage(source: File, destination: File) {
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
            migrateSyncStorage(child, target)
        } else if (child.isFile) {
            if (target.exists()) {
                if (!target.isFile || !sameSyncFile(child, target)) {
                    throw IOException("Legacy and private sync files differ")
                }
            } else {
                val temporary = File.createTempFile(".sync-migration-", ".tmp", destination)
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
            if (!child.delete()) throw IOException("Cannot remove migrated legacy sync file")
        } else {
            throw IOException("Unsupported legacy sync entry")
        }
    }
    // Nonrecursive rmdir: a concurrent writer must not have its new file deleted.
    if (!source.delete()) throw IOException("Cannot remove migrated legacy sync directory")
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
