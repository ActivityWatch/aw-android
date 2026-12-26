package net.activitywatch.android

import android.content.Context
import android.provider.Settings
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream
import net.activitywatch.android.workers.AutoExportWorker
import java.util.concurrent.TimeUnit

/** How often the scheduled export (aw-android#141) runs. OFF is the default. */
enum class AutoExportInterval(val days: Long) {
    OFF(0),
    DAILY(1),
    WEEKLY(7);

    companion object {
        fun fromName(name: String?): AutoExportInterval =
            values().firstOrNull { it.name == name } ?: OFF
    }
}

/** Number of scheduled export files kept in the folder; older ones are deleted after a new export. */
internal const val AUTO_EXPORT_KEEP = 7

internal const val AUTO_EXPORT_WORK_NAME = "aw-auto-export"

private val EXPORT_DATE = Regex("""\d{4}-\d{2}-\d{2}""")

private fun isExportDate(date: String): Boolean {
    if (!EXPORT_DATE.matches(date)) return false
    return try {
        java.time.LocalDate.parse(date).year > 0
    } catch (_: java.time.format.DateTimeParseException) {
        false
    }
}

internal fun autoExportFilePrefix(hostname: String): String = "aw-export-$hostname-"

internal fun autoExportFilename(hostname: String, date: String): String =
    "${autoExportFilePrefix(hostname)}$date.json"

/**
 * Stable per-device key for the export file namespace.
 * Appends the first 6 chars of ANDROID_ID to the hostname so two devices with
 * the same user-visible name (same model, same configured device name) don't
 * write into each other's export files or retention window.
 */
internal fun stableExportKey(context: Context): String {
    val hostname = deviceHostname(context)
    val androidId = Settings.Secure.getString(
        context.contentResolver, Settings.Secure.ANDROID_ID)
        ?.takeIf { it.isNotEmpty() }
        ?.take(6) ?: return hostname
    return "$hostname-$androidId"
}

/**
 * Names (from [existing]) that should be deleted so only the newest [keep]
 * exports of this host remain. Only files that exactly match our naming scheme
 * are considered, so unrelated files in the user's folder are never touched.
 * ISO dates sort lexicographically, so name order is chronological order.
 */
internal fun exportsToPrune(existing: List<String>, hostname: String, keep: Int = AUTO_EXPORT_KEEP): List<String> {
    val prefix = autoExportFilePrefix(hostname)
    val ours = existing.filter {
        it.startsWith(prefix) && it.endsWith(".json") &&
            isExportDate(it.removePrefix(prefix).removeSuffix(".json"))
    }.sorted()
    return ours.dropLast(keep.coerceAtLeast(1))
}

/**
 * Names from [existing] that are partial-download temp files for this host (any date).
 * A process kill during download leaves `<name>.json.tmp` (or `<name>.json.tmp.json` on
 * providers that append a MIME extension). These are missed by [exportsToPrune] (only
 * handles completed `.json` files) and [recoverInterruptedExports] (only handles `.bak`
 * files), so stale temp files from previous dates accumulate if not cleared explicitly.
 */
internal fun tempExportsToClear(existing: List<String>, hostname: String): List<String> {
    val prefix = autoExportFilePrefix(hostname)
    return existing.filter { name ->
        if (!name.startsWith(prefix)) return@filter false
        val date = when {
            name.endsWith(".json.tmp.json") -> name.removePrefix(prefix).removeSuffix(".json.tmp.json")
            name.endsWith(".json.tmp") -> name.removePrefix(prefix).removeSuffix(".json.tmp")
            else -> return@filter false
        }
        isExportDate(date)
    }
}

/** Restore this device's saved exports before any new download or retention pass. */
internal fun recoverInterruptedExports(
    existing: List<String>,
    hostname: String,
    restore: (backup: String, final: String) -> Boolean,
) {
    val prefix = autoExportFilePrefix(hostname)
    existing.forEach { backup ->
        val final = when {
            backup.endsWith(".json.bak.json") -> backup.removeSuffix(".bak.json")
            backup.endsWith(".json.bak") -> backup.removeSuffix(".bak")
            else -> return@forEach
        }
        if (final.startsWith(prefix) &&
            isExportDate(final.removePrefix(prefix).removeSuffix(".json"))) {
            check(restore(backup, final)) { "could not restore $backup" }
        }
    }
}

/** Apply the keep-final policy separately from selecting recoverable backup names. */
internal fun recoverExportBackup(
    finalExists: Boolean,
    discardBackup: () -> Unit,
    restoreBackup: () -> Boolean,
): Boolean {
    if (finalExists) {
        discardBackup()
        return true
    }
    return restoreBackup()
}

/** Verify the provider used the requested completed filename. */
internal fun checkExportPromotion(expectedName: String, actualName: String?) {
    check(actualName == expectedName) {
        "export folder did not promote to $expectedName (actual: $actualName)"
    }
}

/**
 * Retry a failed export a few times, then fail the run until the next scheduled one.
 * Many failures do not heal on their own (a revoked SAF grant, a provider without
 * rename support, a stale backup that cannot be deleted), and each retry restarts
 * the server and streams the whole export again, so an unbounded `Result.retry()`
 * would wake the device with backoff forever.
 */
internal const val MAX_EXPORT_ATTEMPTS = 3

internal fun shouldRetryExport(attemptCount: Int): Boolean =
    attemptCount < MAX_EXPORT_ATTEMPTS

/**
 * Maximum wall-clock budget for retrying export download startup failures inside a
 * single WorkManager run. WorkManager stops workers after ~10 minutes, so retrying
 * slow read timeouts inside the loop would burn past the limit and cancel the worker
 * before it can record the failure.
 */
internal const val EXPORT_DOWNLOAD_RETRY_BUDGET_MS = 3 * 60_000L

internal fun shouldRetryDownloadAttempt(
    error: java.io.IOException,
    elapsedMs: Long,
    budgetMs: Long = EXPORT_DOWNLOAD_RETRY_BUDGET_MS,
    // The server answered 2xx: what fails after that is writing to the chosen folder
    // (a provider rejecting the mode, a full disk). Retrying would only make the Rust
    // server regenerate the same export, so only connect/response failures are retried.
    responseAccepted: Boolean = false,
): Boolean {
    if (responseAccepted) return false
    if (error is java.net.SocketTimeoutException) return false
    return elapsedMs < budgetMs
}

/** Check before downloading; preservation checks again immediately before rename. */
internal fun checkExportBackupAvailable(name: String, exists: (String) -> Boolean) {
    check(!exists("$name.bak") && !exists("$name.bak.json")) {
        "could not preserve $name: stale backup still exists"
    }
}

/** Roll back a failed export without hiding the original failure. */
internal fun rethrowAfterExportRollback(failure: Exception, rollback: () -> Unit): Nothing {
    try {
        rollback()
    } catch (cleanupFailure: Exception) {
        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
    }
    throw failure
}

/** Preserve today's completed export before promoting its replacement. */
internal fun preserveCompletedExport(
    name: String,
    exists: (String) -> Boolean,
    rename: (String) -> Boolean,
) {
    // Recovery may have kept a stale backup when its deletion failed. Do not let
    // a provider disambiguate a collision into a name recovery cannot recognize.
    checkExportBackupAvailable(name, exists)
    check(rename("$name.bak")) { "could not preserve $name before replacement" }
}

/** Blocking reads remain timeout-bounded; cancellation prevents the next write. */
internal suspend fun copyExportCancellable(input: InputStream, output: OutputStream) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = input.read(buffer)
        currentCoroutineContext().ensureActive()
        if (count < 0) return
        output.write(buffer, 0, count)
    }
}

object AutoExportScheduler {
    /** (Re)apply [interval]: enqueue periodic work, or cancel it for OFF. */
    fun apply(context: Context, interval: AutoExportInterval) {
        val wm = WorkManager.getInstance(context)
        if (interval == AutoExportInterval.OFF) {
            wm.cancelUniqueWork(AUTO_EXPORT_WORK_NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<AutoExportWorker>(interval.days, TimeUnit.DAYS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiresBatteryNotLow(true)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .build()
        // UPDATE so switching daily <-> weekly takes effect without a duplicate chain.
        wm.enqueueUniquePeriodicWork(AUTO_EXPORT_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}
