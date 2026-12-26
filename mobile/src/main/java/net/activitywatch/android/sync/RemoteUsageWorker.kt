package net.activitywatch.android.sync

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import net.activitywatch.android.RustInterface
import net.activitywatch.android.deviceHostname
import net.activitywatch.android.watcher.SESSION_BUCKET_ID
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

private val remoteUsageLock = Any()

/** Separate from file sync: never starts or depends on the sync-directory worker. */
class RemoteUsageWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = try {
        val config = readRemoteUsageConfig(remoteUsageConfig(applicationContext))
        if (config == null) Result.success() else runUpload(config)
    } catch (_: IOException) {
        Result.retry()
    } catch (_: org.json.JSONException) {
        Result.retry()
    }

    private fun runUpload(config: JSONObject): Result {
        val error = try {
            transfer(config)
        } catch (_: IOException) {
            UploadError.LOCAL
        } catch (_: org.json.JSONException) {
            UploadError.LOCAL
        } catch (_: IllegalArgumentException) {
            UploadError.LOCAL
        } ?: return Result.success()
        recordUploadError(applicationContext, config.optString("session"), error)
        return if (error.retry) Result.retry() else Result.failure()
    }

    private fun transfer(config: JSONObject): UploadError? {
        val started = SystemClock.elapsedRealtime()
        val configFile = remoteUsageConfig(applicationContext)
        val transport = RemoteImportTransport(config.getString("url"))
        val session = config.getString("session")
        val cursor = remoteUsageProgress(applicationContext)
        val state = readRemoteUsageConfig(cursor)?.takeIf { it.optString("session") == session }
            ?: JSONObject().put("session", session).put("start", config.getLong("start"))
        val ri = RustInterface(applicationContext)
        if (!ri.getBucketsJSON().has(SESSION_BUCKET_ID)) return null
        val localEvents = ri.getEventsJSON(SESSION_BUCKET_ID, 1)
        // The local watcher can extend the most recent event. Don't export a
        // slice until a newer event proves everything before its start is closed.
        if (localEvents.length() == 0) return null
        val closedThrough = Instant.parse(localEvents.getJSONObject(0).getString("timestamp")).toEpochMilli()
        val host = deviceHostname(applicationContext)

        return uploadClosedWindows(
            state, closedThrough,
            batch = { start, end -> ri.remoteUsageWindow(SESSION_BUCKET_ID, host, start, end) },
            transport = transport,
            key = config.getString("key"),
            current = { !isStopped && readRemoteUsageConfig(configFile)?.optString("session") == session },
            save = { persistIfCurrent(configFile, cursor, session, it) },
            elapsedMs = { SystemClock.elapsedRealtime() - started },
        )
    }

    companion object {
        private fun persistIfCurrent(config: AtomicFile, cursor: AtomicFile, session: String, state: JSONObject): Boolean =
            synchronized(remoteUsageLock) {
                if (readRemoteUsageConfig(config)?.optString("session") != session) return@synchronized false
                writeRemoteUsageConfig(cursor, state)
                true
            }

        private const val WORK = "activitywatch-remote-app-usage"

        internal fun enable(context: Context, url: String, key: String) = synchronized(remoteUsageLock) {
            val transport = RemoteImportTransport(url)
            require(RemoteImportTransport.validApiKey(key)) { "Enter a valid server API key" }
            val file = remoteUsageConfig(context)
            val previous = readRemoteUsageConfig(file)
            val sameDestination = previous != null && transport.sameDestination(previous.getString("url"))
            val current = if (sameDestination) previous!! else JSONObject()
                .put("session", UUID.randomUUID().toString())
                .put("start", System.currentTimeMillis())
                .put("url", url)
            writeRemoteUsageConfig(file, current.put("key", key))
            if (!sameDestination) remoteUsageProgress(context).delete()
            schedule(
                context,
                if (sameDestination) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
            )
        }

        internal fun restoreIfEnabled(context: Context) = synchronized(remoteUsageLock) {
            // The process can stop after saving the config but before WorkManager persists the request.
            if (remoteUsageConfig(context).baseFile.isFile) schedule(context, ExistingPeriodicWorkPolicy.KEEP)
        }

        private fun schedule(context: Context, policy: ExistingPeriodicWorkPolicy) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK, policy,
                PeriodicWorkRequestBuilder<RemoteUsageWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }

        internal fun disable(context: Context) = synchronized(remoteUsageLock) {
            remoteUsageConfig(context).delete()
            remoteUsageProgress(context).delete()
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
            Unit
        }
    }
}

internal fun remoteUsageConfig(context: Context) =
    AtomicFile(File(context.noBackupFilesDir, "remote-usage-config.json"))

internal fun remoteUsageProgress(context: Context) =
    AtomicFile(File(context.noBackupFilesDir, "remote-usage-progress.json"))

internal fun recordUploadError(context: Context, session: String?, error: UploadError) =
    synchronized(remoteUsageLock) {
        val config = readRemoteUsageConfig(remoteUsageConfig(context))
        if (config?.optString("session") != session) return@synchronized
        val file = remoteUsageProgress(context)
        val state = readRemoteUsageConfig(file) ?: JSONObject()
        writeRemoteUsageConfig(file, state.put("lastError", error.name))
    }

internal fun readRemoteUsageConfig(file: AtomicFile): JSONObject? = synchronized(remoteUsageLock) {
    try {
        JSONObject(file.readFully().decodeToString())
    } catch (_: FileNotFoundException) {
        null
    }
}

private fun writeRemoteUsageConfig(file: AtomicFile, json: JSONObject) {
    val stream = file.startWrite()
    try {
        stream.write(json.toString().toByteArray())
        file.finishWrite(stream)
    } catch (e: IOException) {
        file.failWrite(stream)
        throw e
    }
}
