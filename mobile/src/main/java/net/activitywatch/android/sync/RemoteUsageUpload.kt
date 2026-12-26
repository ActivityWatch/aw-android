package net.activitywatch.android.sync

import net.activitywatch.android.R
import net.activitywatch.android.sync.RemoteImportTransport.Result
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Only these codes go into the status display. Never store server text or exception messages. */
internal enum class UploadError(val message: Int, val retry: Boolean = false) {
    SERVER(R.string.remote_usage_server),
    KEY(R.string.remote_usage_auth),
    TLS(R.string.remote_usage_tls),
    NETWORK(R.string.remote_usage_network, true),
    REJECTED(R.string.remote_usage_rejected),
    LOCAL(R.string.remote_usage_local, true),
    TOO_LARGE(R.string.remote_usage_large),
}

internal fun Result.uploadError(probe: Boolean = false): UploadError? = when (this) {
    Result.Accepted -> null
    Result.UntrustedTls -> UploadError.TLS
    Result.Offline, is Result.Retry -> UploadError.NETWORK
    Result.UnsupportedServer -> UploadError.SERVER
    Result.UnexpectedReply -> if (probe) UploadError.SERVER else UploadError.REJECTED
    is Result.Rejected -> when {
        probe -> UploadError.SERVER
        status == 401 || status == 403 -> UploadError.KEY
        else -> UploadError.REJECTED
    }
}

private const val MAX_UPLOADS = 8
private const val MAX_WINDOWS = 192 // Up to two days of empty windows per run.

/** Persist a nonempty batch before POST. Only advance past it with an explicit acknowledgement. */
internal fun uploadClosedWindows(
    state: JSONObject,
    closedThrough: Long,
    batch: (Long, Long) -> ByteArray?,
    transport: RemoteImportTransport,
    key: String,
    current: () -> Boolean,
    save: (JSONObject) -> Boolean,
    elapsedMs: () -> Long,
): UploadError? {
    fun canContinue() = elapsedMs() < TimeUnit.MINUTES.toMillis(2) && current()
    var uploads = 0
    repeat(MAX_WINDOWS) {
        val start = state.getLong("start")
        val end = start + TimeUnit.MINUTES.toMillis(15)
        if (end > closedThrough || !canContinue()) return null
        val pending = if (state.has("batch")) state.getString("batch").toByteArray() else batch(start, end)
        if (pending != null && pending.isNotEmpty()) {
            if (pending.size > RemoteImportTransport.MAX_BATCH_BYTES) return UploadError.TOO_LARGE
            if (!state.has("batch") && !save(state.put("batch", pending.decodeToString()))) return null
            // Check once per run, including configurations saved before the server check existed.
            if (uploads == 0) {
                if (!canContinue()) return null
                transport.checkServer().uploadError(probe = true)?.let { return it }
            }
            if (!canContinue()) return null
            transport.send(key, pending).uploadError()?.let { return it }
            state.put("lastUpload", System.currentTimeMillis())
            state.remove("lastError")
            uploads++
        }
        state.remove("batch")
        if (!save(state.put("start", end)) || uploads == MAX_UPLOADS) return null
    }
    return null
}
