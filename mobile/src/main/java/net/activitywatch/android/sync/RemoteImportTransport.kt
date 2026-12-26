package net.activitywatch.android.sync

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import javax.net.ssl.SSLException

/** Sends an already-prepared import. This does not schedule sync or read the local datastore. */
internal class RemoteImportTransport(
    serverUrl: String,
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private val endpoint: URL = importEndpoint(serverUrl)

    fun sameDestination(serverUrl: String): Boolean {
        val other = importEndpoint(serverUrl)
        fun URL.effectivePort() = if (port == -1) defaultPort else port
        // URL.equals can resolve different hostnames to the same IP.
        return endpoint.host.equals(other.host, ignoreCase = true) &&
            endpoint.effectivePort() == other.effectivePort() && endpoint.path == other.path
    }

    sealed interface Result {
        data object Accepted : Result
        data object Offline : Result
        data object UntrustedTls : Result
        data object UnsupportedServer : Result
        data object UnexpectedReply : Result
        data class Retry(val status: Int) : Result
        data class Rejected(val status: Int) : Result
    }

    /** Probe without credentials. Server versions include development and unknown builds. */
    fun checkServer(): Result = request(URL(endpoint, "info"), "GET") { response ->
        val bytes = ByteArray(16 * 1024)
        val started = System.nanoTime()
        var size = 0
        response.inputStream.use { stream ->
            while (size < bytes.size) {
                if (System.nanoTime() - started > TIMEOUT_MS * 1_000_000L) return@request Result.Offline
                val count = stream.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
        }
        if (size == bytes.size) return@request Result.UnexpectedReply
        val version = try {
            JSONObject(bytes.decodeToString(0, size)).opt("version") as? String
        } catch (_: JSONException) {
            null
        }
        when {
            version.isNullOrBlank() -> Result.UnexpectedReply
            version.trimEnd().endsWith("(rust)", ignoreCase = true) -> Result.Accepted
            else -> Result.UnsupportedServer
        }
    }

    fun send(apiKey: String, exportJson: ByteArray): Result {
        require(validApiKey(apiKey)) { "Invalid API key" }
        require(exportJson.size in 1..MAX_BATCH_BYTES) { "Invalid import batch size" }

        return request(endpoint, "POST", { request ->
            request.doOutput = true
            request.setRequestProperty("Authorization", "Bearer $apiKey")
            request.setRequestProperty("Content-Type", "application/json")
            request.setFixedLengthStreamingMode(exportJson.size)
            request.outputStream.use { it.write(exportJson) }
        }) { response ->
            // An HTML sign-in page is not an acknowledgement.
            if (response.inputStream.use { it.read() == -1 }) Result.Accepted else Result.UnexpectedReply
        }
    }

    private fun request(
        url: URL,
        method: String,
        prepare: (HttpURLConnection) -> Unit = {},
        success: (HttpURLConnection) -> Result,
    ): Result {
        var connection: HttpURLConnection? = null
        return try {
            val request = connect(url)
            connection = request
            request.instanceFollowRedirects = false
            request.requestMethod = method
            request.useCaches = false
            request.connectTimeout = TIMEOUT_MS
            request.readTimeout = TIMEOUT_MS
            prepare(request)
            when (val status = request.responseCode) {
                200 -> success(request)
                408, 429, in 500..599 -> Result.Retry(status)
                else -> Result.Rejected(status)
            }
        } catch (_: SSLException) {
            Result.UntrustedTls
        } catch (_: IOException) {
            Result.Offline
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000
        const val MAX_BATCH_BYTES = 256 * 1024

        fun validApiKey(key: String) = key.isNotEmpty() && key.all { it in '!'..'~' }

        private fun importEndpoint(serverUrl: String): URL {
            val parsed = try {
                URI(serverUrl.trim())
            } catch (_: java.net.URISyntaxException) {
                // The Invalid URI exception includes the input, which may contain credentials.
                throw IllegalArgumentException("Invalid ActivityWatch server URL")
            }
            require(
                parsed.scheme.equals("https", ignoreCase = true) &&
                    parsed.host != null &&
                    (parsed.port == -1 || parsed.port in 1..65535) &&
                    parsed.rawUserInfo == null &&
                    parsed.rawQuery == null &&
                    parsed.rawFragment == null,
            ) { "Use an HTTPS server URL without credentials, query, or fragment" }
            return URI(parsed.toASCIIString().trimEnd('/') + "/api/0/import").toURL()
        }
    }
}
