package net.activitywatch.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceHostnameTest {
    @Test
    fun sanitizeDeviceHostname_fallsBackToUnknown() {
        assertEquals("unknown", sanitizeDeviceHostname(null))
        assertEquals("unknown", sanitizeDeviceHostname(""))
        assertEquals("unknown", sanitizeDeviceHostname("   "))
        assertEquals("unknown", sanitizeDeviceHostname("***"))
    }

    @Test
    fun sanitizeDeviceHostname_lowercasesAndCollapses() {
        assertEquals("pixel_8", sanitizeDeviceHostname("Pixel 8"))
        assertEquals("my-phone_1", sanitizeDeviceHostname("My-Phone_1"))
        assertEquals("pixel_8", sanitizeDeviceHostname("  Pixel  8  "))
        assertEquals("poco_f8_ultra", sanitizeDeviceHostname("POCO F8 Ultra"))
    }

    // ActivityWatch/aw-android#402: a device name with no Latin letters or digits
    // sanitizes to the "unknown" sentinel; fall back to Build.DEVICE instead.
    @Test
    fun resolveDeviceHostname_fallsBackToBuildDeviceWhenNameSanitizesToUnknown() {
        assertEquals("cepheus", resolveDeviceHostname("小米手机", "cepheus"))
        assertEquals("husky", resolveDeviceHostname("Телефон", "husky"))
        assertEquals("shiba", resolveDeviceHostname("📱", "shiba"))
        assertEquals("shiba", resolveDeviceHostname(null, "shiba"))
    }

    @Test
    fun resolveDeviceHostname_keepsSanitizableNameAndUnknownAsLastResort() {
        assertEquals("pixel_8", resolveDeviceHostname("Pixel 8", "shiba"))
        assertEquals("unknown", resolveDeviceHostname("小米手机", null))
        assertEquals("unknown", resolveDeviceHostname("📱", "📱"))
    }

    @Test
    fun legacyHostnames_carryTheOldUnknownSentinelAfterTheFallback() {
        // Devices that were stored as "unknown" before the fallback must have it
        // as a legacy candidate, so buckets and the sync folder migrate.
        val legacy = SanitizedHostnameMigration.legacyHostnames("cepheus", "小米手机", "MI 9")
        assertTrue("unknown" in legacy)
    }

    // ActivityWatch/aw-android#68: profiles on one phone share the device name but
    // must not share a sync identity.
    @Test
    fun profileScopedHostname_keepsUserZeroAndSuffixesOtherUsers() {
        assertEquals("pixel_8", profileScopedHostname("pixel_8", 0))
        assertEquals("pixel_8-user-10", profileScopedHostname("pixel_8", 10))
        assertEquals("pixel_8-user-11", profileScopedHostname("pixel_8", 11))
        assertEquals(
            profileScopedHostname("pixel_8", 10),
            sanitizeDeviceHostname(profileScopedHostname("pixel_8", 10)),
        )
    }

    @Test
    fun profileScopedHostname_leavesUnknownSentinelUnsuffixed() {
        assertEquals("unknown", profileScopedHostname("unknown", 10))
    }

    @Test
    fun androidUserIdForUid_dividesByPerUserRange() {
        assertEquals(0, androidUserIdForUid(10_123))
        assertEquals(10, androidUserIdForUid(1_010_123))
    }

    @Test
    fun profileLegacyHostnames_listsUnsuffixedBaseForNonPrimaryUser() {
        assertEquals(
            listOf("pixel_8", "Pixel 8", "unknown"),
            profileLegacyHostnames("pixel_8", "pixel_8-user-10", listOf("Pixel 8", "unknown")),
        )
    }

    // The in-sync retry and the before-server pass must agree: a non-primary user
    // without its own device id may not migrate folders at all.
    @Test
    fun mayMigrateLegacySyncFolders_blocksNonPrimaryUserWithoutDeviceId() {
        assertEquals(true, mayMigrateLegacySyncFolders("device-id", 0))
        assertEquals(true, mayMigrateLegacySyncFolders("device-id", 10))
        assertEquals(true, mayMigrateLegacySyncFolders(null, 0))
        assertEquals(false, mayMigrateLegacySyncFolders(null, 10))
    }

    @Test
    fun profileLegacyHostnames_unchangedForUserZero() {
        assertEquals(
            listOf("Pixel 8", "unknown"),
            profileLegacyHostnames("pixel_8", "pixel_8", listOf("Pixel 8", "unknown")),
        )
    }
}
