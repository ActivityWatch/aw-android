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
    }

    @Test
    fun android8And9NeverAdvertiseTheExternalSyncDirectory() {
        external.mkdirs()
        privateDir.mkdirs()
        assertEquals(privateDir, existingAwSyncDirectory(context))
    }

    @Test
    fun migrationPreservesDeviceTreeAndRemovesExternalCopy() {
        val database = File(external, "phone/device-id/sync.db")
        database.parentFile!!.mkdirs()
        database.writeText("staging-data")
        File(database.parentFile, "sync.db-wal").writeText("journal")
        migratePrivateSyncStorage(context)
        assertEquals("staging-data", File(privateDir, "phone/device-id/sync.db").readText())
        assertEquals("journal", File(privateDir, "phone/device-id/sync.db-wal").readText())
        assertFalse(external.exists())
        migratePrivateSyncStorage(context)
    }

    @Test
    fun retryAcceptsIdenticalCopiesButNeverOverwritesDifferentData() {
        external.mkdirs()
        privateDir.mkdirs()
        File(external, "same").writeText("identical")
        File(privateDir, "same").writeText("identical")
        migratePrivateSyncStorage(context)
        assertFalse(external.exists())
        external.mkdirs()
        File(external, "conflict").writeText("legacy")
        File(privateDir, "conflict").writeText("private")
        try {
            migratePrivateSyncStorage(context)
            org.junit.Assert.fail("Conflicting data must stop migration")
        } catch (_: java.io.IOException) {
            assertEquals("legacy", File(external, "conflict").readText())
            assertEquals("private", File(privateDir, "conflict").readText())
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
        migratePrivateSyncStorage(context)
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
            migratePrivateSyncStorage(context)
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
    fun android10RetainsTheExistingExternalLocation() {
        external.mkdirs()
        privateDir.mkdirs()
        assertEquals(external, existingAwSyncDirectory(context))
    }
}
