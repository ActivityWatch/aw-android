package net.activitywatch.android

import android.content.Context
import android.provider.Settings
import java.util.Locale

/**
 * Hostname used for Android buckets, sync, and the Activity webui route.
 *
 * Sentinel `"unknown"` is a valid stored hostname (stopwatch, unsynced rows) but a
 * terrible default: `/#/activity/unknown/` loads desktop visualizations for a host
 * that has no `aw-watcher-android_*` buckets.
 */
internal fun sanitizeDeviceHostname(raw: String?): String {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return "unknown"
    return value
        .lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9_-]+"), "_")
        .trim('_')
        .ifEmpty { "unknown" }
}

internal fun rawDeviceName(context: Context): String? =
    Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

/**
 * Sanitized [deviceName], or the sanitized [buildDevice] when the name is missing or
 * has nothing that survives sanitization (`小米手机`, `Телефон`, `📱`). `"unknown"` only
 * when both are unusable (ActivityWatch/aw-android#402).
 *
 * Devices previously stored as `"unknown"` migrate through the existing one-shot
 * paths: `"unknown"` is always a [SanitizedHostnameMigration.legacyHostnames] candidate.
 */
internal fun resolveDeviceHostname(deviceName: String?, buildDevice: String?): String =
    sanitizeDeviceHostname(deviceName).takeIf { it != "unknown" }
        ?: sanitizeDeviceHostname(buildDevice)

/** Android user id of [uid] (`android.os.UserHandle.PER_USER_RANGE`). */
internal fun androidUserIdForUid(uid: Int): Int = uid / 100_000

/**
 * Whether the legacy sync-folder migration may run for this profile.
 *
 * A non-primary user shares its legacy hostname candidates with user 0 but migrates
 * to its own hostname, so without a local device id the planner may rename a whole
 * legacy folder that belongs to the primary profile. Such a profile has never run
 * its server, so it has nothing to move; the next start with a device id migrates it.
 */
internal fun mayMigrateLegacySyncFolders(deviceId: String?, androidUserId: Int): Boolean =
    deviceId != null || androidUserId == 0

/**
 * Hostname for the Android user [userId] running this install.
 *
 * Each Android user (a work profile or a secondary user) has its own datastore and
 * device id, but the global device name is shared. Without a discriminator, two
 * profiles on one phone push the same `aw-watcher-android*` buckets under the same
 * hostname, and a sync destination imports both into one
 * `…-synced-from-<hostname>` bucket (ActivityWatch/aw-android#68).
 *
 * User 0 keeps [base] unchanged, so existing single-profile installs and their sync
 * peers see no change. Other users get `-user-<id>`, which already survives
 * [sanitizeDeviceHostname]. The `"unknown"` sentinel is not suffixed: aw-sync
 * refuses to pull it for lack of provenance, and a suffix would hide that.
 */
internal fun profileScopedHostname(base: String, userId: Int): String =
    if (userId == 0 || base == "unknown") base else "$base-user-$userId"

/**
 * Legacy hostname candidates for a non-primary user: the unsuffixed [base] plus the
 * existing candidates. Installs that predate the suffix stored [base] in their bucket
 * rows and sync folder; listing it lets the existing one-shot migrations relabel this
 * profile's own rows and move its own device-id folder.
 */
internal fun profileLegacyHostnames(base: String, current: String, existing: List<String>): List<String> =
    (if (current != base) listOf(base) + existing else existing).distinct().filter { it != current }

private fun baseDeviceHostname(context: Context): String =
    resolveDeviceHostname(rawDeviceName(context), android.os.Build.DEVICE)

internal fun deviceHostname(context: Context): String =
    profileScopedHostname(baseDeviceHostname(context), androidUserIdForUid(android.os.Process.myUid()))

internal fun legacyDeviceHostnames(context: Context): List<String> {
    val current = deviceHostname(context)
    return profileLegacyHostnames(
        base = baseDeviceHostname(context),
        current = current,
        existing = SanitizedHostnameMigration.legacyHostnames(
            current = current,
            deviceName = rawDeviceName(context),
            model = android.os.Build.MODEL,
        ),
    )
}
