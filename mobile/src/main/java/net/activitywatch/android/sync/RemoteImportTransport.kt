package net.activitywatch.android.sync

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

    sealed interface Result {
        data object Accepted : Result
        data object Offline : Result
        data object UntrustedTls : Result
        data object UnexpectedReply : Result
        data class Retry(val status: Int) : Result
        data class Rejected(val status: Int) : Result
    }

    fun send(apiKey: String, exportJson: ByteArray): Result {
        require(apiKey.isNotEmpty() && apiKey.all { it in '!'..'~' }) { "Invalid API key" }
        require(exportJson.size in 1..MAX_BATCH_BYTES) { "Invalid import batch size" }

        var connection: HttpURLConnection? = null
        return try {
            val request = connect(endpoint)
            connection = request
            request.instanceFollowRedirects = false
            request.requestMethod = "POST"
            request.connectTimeout = TIMEOUT_MS
            request.readTimeout = TIMEOUT_MS
            request.doOutput = true
            request.setRequestProperty("Authorization", "Bearer $apiKey")
            request.setRequestProperty("Content-Type", "application/json")
            request.setFixedLengthStreamingMode(exportJson.size)
            request.outputStream.use { it.write(exportJson) }
            when (val status = request.responseCode) {
                // The Rust import handler returns an empty 200, not a JSON body.
                // Do not acknowledge a reverse proxy's HTML sign-in page as an import.
                200 -> if (request.inputStream.use { it.read() == -1 }) {
                    Result.Accepted
                } else {
                    Result.UnexpectedReply
                }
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
