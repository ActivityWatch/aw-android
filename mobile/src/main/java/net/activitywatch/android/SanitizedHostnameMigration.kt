package net.activitywatch.android

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/**
 * One-shot repair for ActivityWatch/aw-android#272: sanitizing the device hostname
 * (PR #183) forked already-syncing devices onto a new folder name without moving
 * the old folder or rewriting bucket `hostname` rows.
 *
 * The sanitization itself stays. This migrates leftover identity so peers see one
 * device, not `POCO F8 Ultra/` plus `poco_f8_ultra/`.
 */
object SanitizedHostnameMigration {
    private const val TAG = "SanitizedHostnameMigration"

    sealed class FolderAction {
        data class RenameHostnameDir(val from: String, val to: String) : FolderAction()

        data class MoveDeviceDir(
            val fromHostname: String,
            val toHostname: String,
            val deviceId: String,
        ) : FolderAction()

        data class DeleteStaleDeviceDir(val hostname: String, val deviceId: String) : FolderAction()

        data class DeleteHostnameDir(val hostname: String) : FolderAction()
    }

    fun isSafeDirName(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == "..") return false
        if (name.contains('\u0000')) return false
        return !name.contains('/') && !name.contains('\\')
    }

    fun legacyHostnames(current: String, deviceName: String?, model: String?): List<String> {
        val candidates =
            listOfNotNull(
                deviceName?.trim()?.takeIf { it.isNotEmpty() },
                model?.trim()?.takeIf { it.isNotEmpty() },
                "Unknown",
                "unknown",
            )
        return candidates.distinct().filter { it != current && isSafeDirName(it) }
    }

    fun hostnamesToRewrite(
        existingHostnames: Iterable<String>,
        current: String,
        legacy: Collection<String>,
    ): List<String> {
        val wanted = legacy.toSet()
        return existingHostnames.distinct().filter { it != current && it in wanted }
    }

    fun planFolderMigration(
        existingHostnameDirs: Set<String>,
        deviceIdsByHostname: Map<String, Set<String>>,
        currentHostname: String,
        legacyHostnames: Collection<String>,
        localDeviceId: String?,
        // Hostname dirs holding entries the planner cannot account for (regular
        // files, or directories it will not treat as device ids).
        // applyFolderMigration refuses to delete a non-empty hostname dir, so
        // planning a delete for one of these would be rejected, counted as
        // failed, and retried on every sync forever.
        hostnameDirsWithUnmanagedEntries: Set<String> = emptySet(),
    ): List<FolderAction> {
        if (!isSafeDirName(currentHostname)) return emptyList()
        val actions = mutableListOf<FolderAction>()
        var destExists = currentHostname in existingHostnameDirs
        val destIds = deviceIdsByHostname[currentHostname].orEmpty().toMutableSet()
        val scopedId = localDeviceId?.takeIf { isSafeDirName(it) }

        val presentLegacy =
            legacyHostnames
                .distinct()
                .filter { it != currentHostname && isSafeDirName(it) && it in existingHostnameDirs }

        for (legacy in legacyHostnames.distinct()) {
            if (legacy == currentHostname || !isSafeDirName(legacy)) continue
            if (legacy !in existingHostnameDirs) continue
            val legacyIds = deviceIdsByHostname[legacy].orEmpty()

            if (scopedId != null) {
                if (scopedId !in legacyIds) {
                    if (legacyIds.isEmpty() && legacy !in hostnameDirsWithUnmanagedEntries) {
                        actions.add(FolderAction.DeleteHostnameDir(legacy))
                    }
                    continue
                }
                when {
                    scopedId !in destIds -> {
                        if (legacyIds == setOf(scopedId) && !destExists) {
                            actions.add(FolderAction.RenameHostnameDir(legacy, currentHostname))
                            destExists = true
                            destIds.addAll(legacyIds)
                        } else {
                            actions.add(
                                FolderAction.MoveDeviceDir(
                                    fromHostname = legacy,
                                    toHostname = currentHostname,
                                    deviceId = scopedId,
                                )
                            )
                            destExists = true
                            destIds.add(scopedId)
                            if (legacyIds == setOf(scopedId) &&
                                legacy !in hostnameDirsWithUnmanagedEntries
                            ) {
                                actions.add(FolderAction.DeleteHostnameDir(legacy))
                            }
                        }
                    }
                    else -> {
                        actions.add(FolderAction.DeleteStaleDeviceDir(legacy, scopedId))
                        if (legacyIds == setOf(scopedId) &&
                            legacy !in hostnameDirsWithUnmanagedEntries
                        ) {
                            actions.add(FolderAction.DeleteHostnameDir(legacy))
                        }
                    }
                }
            } else {
                // No local device id: a legacy dir cannot be attributed to this
                // device, so renaming every candidate could fold another device's
                // data under the current hostname. Only fold a single unambiguous
                // candidate (nothing else could claim it); leave the rest for a
                // start where the device id is available.
                val legacyDeviceIds = deviceIdsByHostname[legacy].orEmpty()
                when {
                    // A wholesale rename is only safe when the legacy dir cannot
                    // carry other devices' data: at most one device-id subdir.
                    // A dir holding several device ids could belong to more than
                    // one device, and renaming it would fold all of them under
                    // the current hostname.
                    !destExists && presentLegacy.size == 1 && legacyDeviceIds.size <= 1 -> {
                        actions.add(FolderAction.RenameHostnameDir(legacy, currentHostname))
                        destExists = true
                        destIds.addAll(legacyDeviceIds)
                    }
                    // Delete only when the dir is empty (no device-id subdirs remain).
                    // If it has device-id subdirs that can't be attributed without the
                    // local device id, skip rather than planning a delete that
                    // applyFolderMigration will reject: a rejected delete counts as
                    // "failed" and prevents ensureLegacyFoldersMigrated from marking
                    // the per-instance migration done, causing it to retry every sync.
                    destExists &&
                        legacyDeviceIds.isEmpty() &&
                        legacy !in hostnameDirsWithUnmanagedEntries ->
                        actions.add(FolderAction.DeleteHostnameDir(legacy))
                    else ->
                        info(
                            "Leaving legacy dir '$legacy' in place; local device id " +
                                "unavailable or dir holds unattributable device entries"
                        )
                }
            }
        }
        return actions
    }

    fun applyFolderMigration(syncDir: File, actions: List<FolderAction>): Int {
        var applied = 0
        var moveOrRenameFailed = false
        var plannedDestinationHostname: String? = null
        val failedHostnames = mutableSetOf<String>()
        for (action in actions) {
            val ok =
                when (action) {
                    is FolderAction.RenameHostnameDir -> {
                        plannedDestinationHostname = action.to
                        renameDir(File(syncDir, action.from), File(syncDir, action.to)).also { renamed ->
                            if (!renamed) {
                                moveOrRenameFailed = true
                                failedHostnames.add(action.from)
                            }
                        }
                    }
                    is FolderAction.MoveDeviceDir -> {
                        plannedDestinationHostname = action.toHostname
                        val destHost = File(syncDir, action.toHostname)
                        val moved = if (isCaseFoldedSameDir(syncDir, action.fromHostname, action.toHostname)) {
                            // Case-insensitive storage: the legacy dir already is the
                            // current hostname dir, so the device dir is in place (#402).
                            true
                        } else if (!destHost.exists() && !destHost.mkdirs()) {
                            warn("Could not create ${destHost.path}")
                            false
                        } else {
                            renameDir(
                                File(File(syncDir, action.fromHostname), action.deviceId),
                                File(destHost, action.deviceId),
                            )
                        }
                        if (!moved) {
                            moveOrRenameFailed = true
                            failedHostnames.add(action.fromHostname)
                        }
                        moved
                    }
                    is FolderAction.DeleteStaleDeviceDir -> {
                        val hasDestinationCopy = if (plannedDestinationHostname != null) {
                            File(File(syncDir, plannedDestinationHostname), action.deviceId).isDirectory
                        } else {
                            syncDir.listFiles()?.any { other ->
                                other.isDirectory &&
                                    isSafeDirName(other.name) &&
                                    other.name != action.hostname &&
                                    File(other, action.deviceId).isDirectory
                            } == true
                        }
                        if (moveOrRenameFailed || !hasDestinationCopy) {
                            warn(
                                "Skipping stale device dir deletion for ${action.hostname}/${action.deviceId}; " +
                                    "destination copy is not in place"
                            )
                            failedHostnames.add(action.hostname)
                            false
                        } else {
                            deleteRecursively(File(File(syncDir, action.hostname), action.deviceId)).also { deleted ->
                                if (!deleted) failedHostnames.add(action.hostname)
                            }
                        }
                    }
                    is FolderAction.DeleteHostnameDir -> {
                        if (action.hostname in failedHostnames) {
                            false
                        } else {
                            deleteEmptyHostnameDir(File(syncDir, action.hostname))
                        }
                    }
                }
            if (ok) applied++
        }
        return applied
    }

    internal fun deleteEmptyHostnameDir(dir: File): Boolean {
        if (!dir.exists()) return true
        val entries = dir.listFiles()
        return when {
            entries == null -> {
                warn("Could not list ${dir.path}; refusing to delete")
                false
            }
            entries.isNotEmpty() -> {
                info("Leaving ${dir.path}; it still has other entries")
                false
            }
            else -> {
                // Atomic rmdir: refuses deletion if an entry appeared after listFiles().
                dir.delete().also { deleted ->
                    if (!deleted && dir.exists()) {
                        warn("Could not delete empty directory ${dir.path}")
                    }
                }
            }
        }
    }

    fun migrateSyncFolders(
        syncDir: File,
        currentHostname: String,
        legacyHostnames: Collection<String>,
        localDeviceId: String?,
    ): MigrationResult {
        // Serialize folder migration process-wide: BackgroundService (service
        // start) and SyncInterface (first sync) can run this concurrently, and
        // both would plan from and mutate the same on-disk directories.
        synchronized(folderMigrationLock) {
            return migrateSyncFoldersLocked(syncDir, currentHostname, legacyHostnames, localDeviceId)
        }
    }

    private val folderMigrationLock = Any()

    private fun migrateSyncFoldersLocked(
        syncDir: File,
        currentHostname: String,
        legacyHostnames: Collection<String>,
        localDeviceId: String?,
    ): MigrationResult {
        if (!syncDir.isDirectory) return MigrationResult(0, 0)
        // Only the separate journal identifies a temporary we created. Raw legacy
        // hostnames may themselves be named .<hostname>.aw-rename.
        if (!recoverCaseRename(syncDir)) return MigrationResult(0, 1, recoveryPending = true)
        val deviceIdsByHostname = linkedMapOf<String, Set<String>>()
        val hostnameDirs = mutableSetOf<String>()
        val unmanagedEntryDirs = mutableSetOf<String>()
        val children = syncDir.listFiles() ?: return MigrationResult(0, 0)
        for (child in children) {
            if (!child.isDirectory || !isSafeDirName(child.name)) continue
            hostnameDirs.add(child.name)
            val kids = child.listFiles()
            val ids =
                kids
                    ?.filter { it.isDirectory && isSafeDirName(it.name) }
                    ?.map { it.name }
                    ?.toSet()
                    .orEmpty()
            deviceIdsByHostname[child.name] = ids
            // A failed listing (kids == null) means we cannot tell whether the dir
            // is empty; treat it as holding unmanaged entries rather than planning
            // a delete the applier would reject.
            if (kids == null || kids.any { !(it.isDirectory && isSafeDirName(it.name)) }) {
                unmanagedEntryDirs.add(child.name)
            }
        }
        val actions =
            planFolderMigration(
                existingHostnameDirs = hostnameDirs,
                deviceIdsByHostname = deviceIdsByHostname,
                currentHostname = currentHostname,
                legacyHostnames = legacyHostnames,
                localDeviceId = localDeviceId,
                hostnameDirsWithUnmanagedEntries = unmanagedEntryDirs,
            )
        if (actions.isEmpty()) return MigrationResult(0, 0)
        info("Applying ${actions.size} sync-folder migration action(s) under ${syncDir.path}")
        val applied = applyFolderMigration(syncDir, actions)
        return MigrationResult(applied, actions.size - applied, caseRenameJournal(syncDir).exists())
    }

    /**
     * Outcome of one [migrateSyncFolders] pass. [failed] counts planned actions
     * that could not be applied (rename/delete rejected by the filesystem);
     * callers that record "migration complete" must treat [failed] > 0 as
     * not-done so the pass is retried on the next sync.
     */
    data class MigrationResult(
        val moved: Int,
        val failed: Int,
        // Only an unfinished journaled rename must block native sync/mirroring.
        val recoveryPending: Boolean = false,
    )

    fun rewriteBucketHostnamesInDatabase(
        dbFile: File,
        currentHostname: String,
        fromHostnames: Collection<String>,
    ): Int {
        if (!dbFile.isFile || currentHostname.isEmpty()) return 0
        val from = fromHostnames.filter { it.isNotEmpty() && it != currentHostname }.distinct()
        if (from.isEmpty()) return 0
        val db =
            try {
                SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READWRITE,
                )
            } catch (e: SQLiteException) {
                warn("Could not open ${dbFile.path} to rewrite hostnames: ${e.message}")
                return -1
            }
        try {
            db.beginTransaction()
            try {
                var updated = 0
                for (legacy in from) {
                    // Only locally-owned buckets may be relabeled: this device's
                    // legacy hostname candidates (device name, model, "Unknown")
                    // can collide with a synced peer's hostname, and rewriting a
                    // peer's bucket rows would corrupt its identity on the next
                    // sync. `-synced-from-` is a reserved token in aw-sync's ID
                    // grammar and marks remote-origin buckets (aw-server-rust
                    // aw-sync `is_synced_bucket` / `get_or_create_sync_bucket`).
                    // That public bucket ID is stored in `name`; `id` is only
                    // the numeric SQLite row key.
                    val stmt =
                        db.compileStatement(
                            "UPDATE buckets SET hostname = ? " +
                                "WHERE hostname = ? AND name NOT LIKE '%-synced-from-%'"
                        )
                    try {
                        stmt.bindString(1, currentHostname)
                        stmt.bindString(2, legacy)
                        updated += stmt.executeUpdateDelete()
                    } finally {
                        stmt.close()
                    }
                }
                db.setTransactionSuccessful()
                if (updated > 0) {
                    info("Rewrote hostname on $updated bucket(s) to '$currentHostname'")
                }
                return updated
            } finally {
                db.endTransaction()
            }
        } catch (e: SQLiteException) {
            warn("Bucket hostname rewrite failed on ${dbFile.path}: ${e.message}")
            return -1
        } finally {
            db.close()
        }
    }

    /**
     * True when [to] "exists" only because the filesystem folds case: the names
     * differ only in case and the parent holds no entry named exactly [to].
     * Android external storage is case-insensitive, so `PIXEL8` -> `pixel8`
     * (ActivityWatch/aw-android#402) sees its own source as the target.
     */
    internal fun isCaseFoldedSameDir(parent: File, from: String, to: String): Boolean {
        if (from == to || !from.equals(to, ignoreCase = true)) return false
        if (!File(parent, from).isDirectory || !File(parent, to).isDirectory) return false
        val names = parent.list() ?: return false
        return to !in names
    }

    // Outside the mirrored sync tree, in the app-owned parent directory.
    internal fun caseRenameJournal(syncDir: File): File =
        File(syncDir.parentFile, ".${syncDir.name}.aw-case-rename")

    private fun recoverCaseRename(syncDir: File): Boolean {
        val journal = caseRenameJournal(syncDir)
        if (!journal.exists()) return true
        try {
            val names = DataInputStream(FileInputStream(journal)).use {
                listOf(it.readUTF(), it.readUTF(), it.readUTF())
            }
            val (fromName, tempName, toName) = names
            if (names.any { !isSafeDirName(it) } ||
                fromName == toName || !fromName.equals(toName, ignoreCase = true) ||
                tempName == fromName || tempName == toName
            ) return false
            val pending = File(syncDir, tempName)
            val target = File(syncDir, toName)
            if (pending.exists()) {
                // Never overwrite a separately created target or source.
                if (!pending.isDirectory || target.exists() || File(syncDir, fromName).exists() ||
                    !pending.renameTo(target)
                ) return false
            } else if (!target.isDirectory && !File(syncDir, fromName).isDirectory &&
                (target.exists() || File(syncDir, fromName).exists())
            ) {
                return false
            }
            // Covers a crash before the first rename or after the second rename,
            // and an obsolete journal after the user cleared all three paths.
            // Keep malformed journals fail-closed: without their names we cannot
            // prove that a stranded temporary is safe to publish as a hostname.
            return journal.delete()
        } catch (e: IOException) {
            warn("Could not recover case rename: ${e.message}")
            return false
        }
    }

    /**
     * Rename via a journaled temporary so case-only renames apply on storage
     * that folds case. Undo the first step if the second fails; if the process
     * stops between steps, recover only the exact temporary named by the journal.
     */
    internal fun renameCaseOnly(from: File, to: File): Boolean {
        val parent = from.parentFile ?: return false
        if (parent != to.parentFile || !from.isDirectory || from.name == to.name ||
            !from.name.equals(to.name, ignoreCase = true)
        ) return false
        if (to.exists() && !isCaseFoldedSameDir(parent, from.name, to.name)) return false
        val journal = caseRenameJournal(parent)
        if (journal.exists()) return false
        val tmp = File(parent, ".aw-rename-${UUID.randomUUID()}")
        val journalTemp = File(journal.parentFile, "${journal.name}.tmp")
        try {
            // Publish a complete journal atomically before moving any data. A
            // crash while writing leaves only an unused .tmp outside the tree.
            FileOutputStream(journalTemp).use { file ->
                val output = DataOutputStream(file)
                output.writeUTF(from.name)
                output.writeUTF(tmp.name)
                output.writeUTF(to.name)
                output.flush()
                file.fd.sync()
            }
            if (!journalTemp.renameTo(journal)) return false
        } catch (e: IOException) {
            warn("Could not record case rename: ${e.message}")
            return false
        }
        if (!from.renameTo(tmp)) {
            journal.delete()
            warn("renameTo failed for ${from.path} → ${tmp.path}")
            return false
        }
        if (tmp.renameTo(to)) return journal.delete()
        warn("renameTo failed for ${tmp.path} → ${to.path}; restoring ${from.name}")
        if (tmp.renameTo(from)) journal.delete()
        else warn("Could not restore ${tmp.path} → ${from.path}")
        return false
    }

    private fun renameDir(from: File, to: File): Boolean {
        if (!from.exists()) return false
        val parent = from.parentFile
        if (parent != null && parent == to.parentFile &&
            isCaseFoldedSameDir(parent, from.name, to.name)
        ) {
            return renameCaseOnly(from, to)
        }
        if (to.exists()) {
            warn("Refusing to rename ${from.path} onto existing ${to.path}")
            return false
        }
        if (from.renameTo(to)) return true
        warn("renameTo failed for ${from.path} → ${to.path}")
        return false
    }

    private fun deleteRecursively(file: File): Boolean {
        if (!file.exists()) return false
        val deleted = file.deleteRecursively()
        if (!deleted) {
            warn("Failed to delete ${file.path}")
        }
        return deleted
    }

    // android.util.Log throws on the JVM unit-test stub.
    private fun info(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: RuntimeException) {
        }
    }

    private fun warn(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: RuntimeException) {
        }
    }
}
