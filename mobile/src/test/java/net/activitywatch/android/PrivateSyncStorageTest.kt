package net.activitywatch.android

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PrivateSyncStorageTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val external get() = File(context.getExternalFilesDir(null), "sync")
    private val privateDir get() = File(context.filesDir, "sync")

    @Before
    fun cleanDirectories() {
        external.deleteRecursively()
        privateDir.deleteRecursively()
        File(context.filesDir, ".private-sync-migration-complete").delete()
        File(context.filesDir, ".private-sync-migration-copy").delete()
        File(context.filesDir, ".private-sync-migration-approved").delete()
        AWPreferences(context).setSyncDirUri(null)
        val storage = context.getSystemService(android.os.storage.StorageManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(storage)
        shadow.resetStorageVolumeList()
        shadow.addStorageVolume(
            org.robolectric.shadows.StorageVolumeBuilder(
                "primary", context.getExternalFilesDir(null)!!, "Primary storage",
                android.os.Process.myUserHandle(), android.os.Environment.MEDIA_MOUNTED,
            ).setIsPrimary(true).build(),
        )
    }

    @Test
    fun unavailableExternalStorageMustNotPermitNativeSyncBeforeMigration() {
        val unavailable = object : android.content.ContextWrapper(context) {
            override fun getExternalFilesDir(type: String?): File? = null
        }
        try {
            migratePrivateSyncStorage(unavailable)
            org.junit.Assert.fail("Cannot start a private staging fork before inspecting legacy data")
        } catch (_: java.io.IOException) {
            assertFalse(File(context.filesDir, ".private-sync-migration-complete").exists())
        }
        migratePrivateSyncStorage(context)
        // A completed installation no longer depends on the legacy volume.
        migratePrivateSyncStorage(unavailable)
    }

    @Test
    fun existingTreeRequiresUserToPauseExternalWritersBeforeCopying() {
        external.mkdirs()
        File(external, "sync.db").writeText("staging")
        File(context.filesDir, ".private-sync-migration-approved").delete()
        try {
            migratePrivateSyncStorage(context)
            org.junit.Assert.fail("Must not snapshot databases while external writers may be active")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("Pause"))
            assertFalse(File(privateDir, "sync.db").exists())
        }
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        assertEquals("staging", File(privateDir, "sync.db").readText())
    }

    @Test
    fun persistedApprovalDoesNotAuthorizeALaterBackgroundCopy() {
        external.mkdirs()
        File(external, "sync.db").writeText("changed after tools resumed")
        // A marker from an earlier app version or interrupted attempt is not
        // evidence that external writers are paused for this invocation.
        File(context.filesDir, ".private-sync-migration-approved").writeText("")
        try {
            migratePrivateSyncStorage(context)
            org.junit.Assert.fail("A later background run needs fresh user confirmation")
        } catch (_: java.io.IOException) {
            assertFalse(File(privateDir, "sync.db").exists())
            assertFalse(File(context.filesDir, ".private-sync-migration-complete").exists())
        }
    }

    @Test
    fun failedConfirmedAttemptDoesNotAuthorizeAutomaticRetry() {
        external.mkdirs()
        privateDir.mkdirs()
        File(external, "sync.db").writeText("external")
        File(privateDir, "sync.db").writeText("conflict")
        try {
            migratePrivateSyncStorage(context, externalWritersPaused = true)
            org.junit.Assert.fail("Conflicting copies must fail the confirmed attempt")
        } catch (_: java.io.IOException) {
            assertFalse(File(context.filesDir, ".private-sync-migration-complete").exists())
        }
        File(privateDir, "sync.db").delete()
        try {
            migratePrivateSyncStorage(context)
            org.junit.Assert.fail("A failed attempt must not authorize a later background retry")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("Pause"))
            assertFalse(File(privateDir, "sync.db").exists())
        }
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        assertEquals("external", File(privateDir, "sync.db").readText())
    }

    @Test
    fun android8And9NeverAdvertiseTheExternalSyncDirectory() {
        external.mkdirs()
        privateDir.mkdirs()
        assertEquals(privateDir, existingAwSyncDirectory(context))
    }

    @Test
    fun migrationPreservesDeviceTreeAndLeavesExternalCopyForManualCleanup() {
        val database = File(external, "phone/device-id/sync.db")
        database.parentFile!!.mkdirs()
        database.writeText("staging-data")
        File(database.parentFile, "sync.db-wal").writeText("journal")
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        assertEquals("staging-data", File(privateDir, "phone/device-id/sync.db").readText())
        assertEquals("journal", File(privateDir, "phone/device-id/sync.db-wal").readText())
        assertEquals("staging-data", database.readText())
        assertEquals("journal", File(database.parentFile, "sync.db-wal").readText())
        migratePrivateSyncStorage(context)
    }

    @Test
    fun retryAcceptsIdenticalCopies() {
        external.mkdirs()
        privateDir.mkdirs()
        File(external, "same").writeText("identical")
        File(privateDir, "same").writeText("identical")
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        assertEquals("identical", File(external, "same").readText())
    }

    @Test
    fun initialConflictsNeverOverwriteEitherCopy() {
        external.mkdirs()
        privateDir.mkdirs()
        File(external, "conflict").writeText("legacy")
        File(privateDir, "conflict").writeText("private")
        try {
            migratePrivateSyncStorage(context, externalWritersPaused = true)
            org.junit.Assert.fail("Conflicting data must stop migration")
        } catch (_: java.io.IOException) {
            assertEquals("legacy", File(external, "conflict").readText())
            assertEquals("private", File(privateDir, "conflict").readText())
        }
    }

    @Test
    fun completedMigrationIgnoresRecreatedExternalFiles() {
        external.mkdirs()
        File(external, "sync.db").writeText("original")
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        File(privateDir, "sync.db").writeText("new private data")
        external.mkdirs()
        File(external, "sync.db").writeText("downloaded by Syncthing")
        migratePrivateSyncStorage(context)
        assertEquals("new private data", File(privateDir, "sync.db").readText())
        assertEquals("downloaded by Syncthing", File(external, "sync.db").readText())
    }

    @Test
    fun savedLegacyMirrorIsPreservedWithActionableError() {
        external.mkdirs()
        File(external, "sync.db").writeText("staging")
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AAndroid%2Fdata%2F${context.packageName}%2Ffiles%2Fsync"
        AWPreferences(context).setSyncDirUri(uri)
        try {
            migratePrivateSyncStorage(context)
            org.junit.Assert.fail("Must ask for a different mirror before deleting it")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("Choose Directory"))
            assertEquals(uri, AWPreferences(context).getSyncDirUri())
            assertEquals("staging", File(external, "sync.db").readText())
            assertFalse(File(context.filesDir, ".private-sync-migration-complete").exists())
        }
        AWPreferences(context).setSyncDirUri(null)
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        assertEquals("staging", File(privateDir, "sync.db").readText())
    }

    @Test
    fun legacyMirrorOverlapUsesVolumeAndPathBoundaries() {
        fun tree(id: String) = "content://com.android.externalstorage.documents/tree/${android.net.Uri.encode(id)}"
        val legacy = "Android/data/${context.packageName}/files/sync"
        assertTrue(legacySyncMirrorNeedsReselection(context, tree("primary:$legacy")))
        assertTrue(legacySyncMirrorNeedsReselection(context, tree("primary:$legacy/phone")))
        assertTrue(legacySyncMirrorNeedsReselection(context, tree("primary:${legacy.uppercase()}")))
        assertTrue(legacySyncMirrorNeedsReselection(context, tree("primary:Android/data")))
        assertTrue(legacySyncMirrorNeedsReselection(context, tree("primary:")))
        assertFalse(legacySyncMirrorNeedsReselection(context, tree("primary:${legacy}-shared")))
        assertFalse(legacySyncMirrorNeedsReselection(context, tree("primary:Documents/aw-sync")))
        assertFalse(legacySyncMirrorNeedsReselection(context, tree("1234-5678:$legacy")))
        assertFalse(legacySyncMirrorNeedsReselection(context, null))
    }

    @Test
    fun unrelatedSavedMirrorRemainsConfiguredAfterMigration() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2Faw-sync"
        AWPreferences(context).setSyncDirUri(uri)
        external.mkdirs()
        File(external, "sync.db").writeText("staging")
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        assertEquals(uri, AWPreferences(context).getSyncDirUri())
        assertEquals("staging", File(privateDir, "sync.db").readText())
    }

    @Test
    fun interruptedCopyIsReusedOutsideTheMirroredTree() {
        File(context.filesDir, ".private-sync-migration-copy").writeText("interrupted")
        external.mkdirs()
        File(external, "sync.db").writeText("complete data")
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        assertEquals("complete data", File(privateDir, "sync.db").readText())
        assertFalse(File(context.filesDir, ".private-sync-migration-copy").exists())
        assertEquals(listOf("sync.db"), privateDir.listFiles()!!.map { it.name })
    }

    @Test
    fun serverStartupToleratesMigrationFailureWithoutMarkingItComplete() {
        external.mkdirs()
        privateDir.mkdirs()
        File(external, "conflict").writeText("legacy")
        File(privateDir, "conflict").writeText("private")
        migrateSyncFoldersBeforeServer(context)
        assertFalse(File(context.filesDir, ".private-sync-migration-complete").exists())
        try {
            migratePrivateSyncStorage(context)
            org.junit.Assert.fail("Sync itself must still fail before native IO")
        } catch (_: java.io.IOException) {
            assertEquals("legacy", File(external, "conflict").readText())
        }
    }

    @Test
    fun pendingCaseRenameIsRecoveredBeforeRelocatingItsTree() {
        val pending = File(external, ".aw-rename-pending/device-id")
        pending.mkdirs()
        File(pending, "sync.db").writeText("staging")
        java.io.DataOutputStream(SanitizedHostnameMigration.caseRenameJournal(external).outputStream()).use {
            it.writeUTF("PHONE")
            it.writeUTF(".aw-rename-pending")
            it.writeUTF("phone")
        }
        migratePrivateSyncStorage(context, externalWritersPaused = true)
        assertEquals("staging", File(privateDir, "phone/device-id/sync.db").readText())
        assertFalse(SanitizedHostnameMigration.caseRenameJournal(external).exists())
        assertFalse(File(privateDir, ".aw-rename-pending").exists())
    }

    @Test
    fun symlinkCannotCopyFilesOutsideTheLegacyTree() {
        external.mkdirs()
        val outside = File(context.filesDir, "outside")
        outside.writeText("not-sync-data")
        java.nio.file.Files.createSymbolicLink(File(external, "link").toPath(), outside.toPath())
        try {
            migratePrivateSyncStorage(context, externalWritersPaused = true)
            org.junit.Assert.fail("Symbolic links must stop migration")
        } catch (_: java.io.IOException) {
            assertTrue(outside.isFile)
            assertFalse(File(privateDir, "link").exists())
        }
    }

    @Test
    @Config(sdk = [26])
    fun android8UsesPrivateStorageEvenBeforeItExists() {
        external.mkdirs()
        assertEquals(privateDir, preferredSyncDirectory(context))
        assertEquals(null, existingAwSyncDirectory(context))
    }

    @Test
    @Config(sdk = [29])
    fun android10KeepsPrivateStorageAfterAnAndroid9Migration() {
        external.mkdirs()
        privateDir.mkdirs()
        File(privateDir, "sync.db").writeText("authoritative")
        File(context.filesDir, ".private-sync-migration-complete").writeText("")
        assertEquals(privateDir, preferredSyncDirectory(context))
        assertEquals(privateDir, existingAwSyncDirectory(context))
    }

    @Test
    @Config(sdk = [29])
    fun android10RetainsTheExistingExternalLocation() {
        external.mkdirs()
        privateDir.mkdirs()
        assertEquals(external, existingAwSyncDirectory(context))
    }
}
