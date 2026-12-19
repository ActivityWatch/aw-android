package net.activitywatch.android.sync

import android.content.Context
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
import org.json.JSONArray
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
        transfer()
    } catch (_: IOException) {
        Result.retry()
    } catch (_: org.json.JSONException) {
        Result.retry()
    } catch (_: IllegalArgumentException) {
        Result.failure()
    }

    private fun transfer(): Result {
        val configFile = remoteUsageConfig(applicationContext)
        val config = readRemoteUsageConfig(configFile) ?: return Result.success()
        val transport = RemoteImportTransport(config.getString("url"))
        val session = config.getString("session")
        val cursor = remoteUsageProgress(applicationContext)
        val state = readRemoteUsageConfig(cursor)?.takeIf { it.optString("session") == session }
            ?: JSONObject().put("session", session).put("start", config.getLong("start"))
        val ri = RustInterface(applicationContext)
        if (!ri.getBucketsJSON().has(SESSION_BUCKET_ID)) return Result.success()
        val localEvents = ri.getEventsJSON(SESSION_BUCKET_ID, 1)
        // The local watcher can extend the most recent event. Don't export a
        // slice until a newer event proves everything before its start is closed.
        if (localEvents.length() == 0) return Result.success()
        val closedThrough = Instant.parse(localEvents.getJSONObject(0).getString("timestamp")).toEpochMilli()
        val host = deviceHostname(applicationContext)

        repeat(8) {
            if (isStopped || readRemoteUsageConfig(configFile)?.optString("session") != session) {
                return Result.success()
            }
            val start = state.getLong("start")
            val end = start + TimeUnit.MINUTES.toMillis(15)
            if (end > closedThrough) return Result.success()
            var pending = state.optString("batch")
            if (!state.has("batch")) {
                val periods = JSONArray().put("${Instant.ofEpochMilli(start)}/${Instant.ofEpochMilli(end)}")
                val events = JSONArray(ri.query("RETURN = query_bucket(\"$SESSION_BUCKET_ID\");", periods.toString()))
                    .getJSONArray(0)
                pending = remoteUsageBatch(host, events)?.decodeToString().orEmpty()
                if (pending.toByteArray().size > RemoteImportTransport.MAX_BATCH_BYTES) return Result.failure()
                // Store the exact payload before sending. A lost response or a
                // process restart replays the same import, not newly queried rows.
                if (!persistIfCurrent(configFile, cursor, session, state.put("batch", pending))) return Result.success()
            }
            if (pending.isNotEmpty()) {
                if (isStopped || readRemoteUsageConfig(configFile)?.optString("session") != session) {
                    return Result.success()
                }
                when (transport.send(config.getString("key"), pending.toByteArray())) {
                    RemoteImportTransport.Result.Accepted -> Unit
                    RemoteImportTransport.Result.Offline, is RemoteImportTransport.Result.Retry -> return Result.retry()
                    else -> return Result.failure()
                }
            }
            state.remove("batch")
            if (!persistIfCurrent(configFile, cursor, session, state.put("start", end))) return Result.success()
        }
        return Result.success()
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
            RemoteImportTransport(url)
            require(key.isNotEmpty() && key.all { it in '!'..'~' }) { "Enter a valid server API key" }
            val file = remoteUsageConfig(context)
            val previous = readRemoteUsageConfig(file)
            val sameDestination = previous?.optString("url") == url
            val current = if (sameDestination) previous!! else JSONObject()
                .put("session", UUID.randomUUID().toString())
                .put("start", System.currentTimeMillis())
                .put("url", url)
            writeRemoteUsageConfig(file, current.put("key", key))
            if (!sameDestination) remoteUsageProgress(context).delete()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK,
                if (sameDestination) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
                PeriodicWorkRequestBuilder<RemoteUsageWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
            Unit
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

private fun remoteUsageProgress(context: Context) =
    AtomicFile(File(context.noBackupFilesDir, "remote-usage-progress.json"))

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
