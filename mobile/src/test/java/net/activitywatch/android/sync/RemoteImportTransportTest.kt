package net.activitywatch.android.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteImportTransportTest {
    private val body = """{"buckets":{}}""".toByteArray()

    internal open class FakeConnection(
        url: URL,
        private val status: Int,
        private val reply: ByteArray = byteArrayOf(),
    ) : HttpURLConnection(url) {
        val written = ByteArrayOutputStream()
        var disconnected = false

        override fun getOutputStream() = written
        override fun getResponseCode() = status
        override fun getInputStream() = ByteArrayInputStream(reply)
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun connect() = Unit
    }

    @Test fun checksRustVersionWithoutCredentialsOrRedirects() {
        for (version in listOf("v0.14.2 (rust)", "v(unknown) (rust)", "v0.15.0-dev+123 (Rust)  ")) {
            lateinit var request: FakeConnection
            val transport = RemoteImportTransport("https://alpha.example/aw/") {
                request = FakeConnection(it, 200, """{"version":"$version"}""".toByteArray())
                request
            }
            assertEquals(RemoteImportTransport.Result.Accepted, transport.checkServer())
            assertEquals("https://alpha.example/aw/api/0/info", request.url.toString())
            assertEquals("GET", request.requestMethod)
            assertEquals(null, request.getRequestProperty("Authorization"))
            assertFalse(request.instanceFollowRedirects)
            assertFalse(request.useCaches)
            assertEquals(0, request.written.size())
            assertTrue(request.disconnected)
        }
    }

    @Test fun rejectsPythonLoginPagesMissingVersionAndRedirects() {
        for (reply in listOf("""{"version":"v0.14.3"}""", """{"hostname":"(rust)"}""",
            """{"version":"rust proxy"}""", "<html>sign in</html>", "x".repeat(20000))) {
            val transport = RemoteImportTransport("https://alpha.example") {
                FakeConnection(it, 200, reply.toByteArray())
            }
            assertEquals(UploadError.SERVER, transport.checkServer().uploadError(probe = true))
        }
        val redirect = RemoteImportTransport("https://alpha.example") { FakeConnection(it, 302) }
        assertEquals(UploadError.SERVER, redirect.checkServer().uploadError(probe = true))
    }

    @Test fun sendsBearerOnlyToTheConfiguredImportEndpoint() {
        lateinit var request: FakeConnection
        val transport = RemoteImportTransport("https://alpha.example/aw/") {
            FakeConnection(it, 200).also { request = it }
        }
        assertEquals(RemoteImportTransport.Result.Accepted, transport.send("fixture-token", body))
        assertEquals("https://alpha.example/aw/api/0/import", request.url.toString())
        assertEquals("POST", request.requestMethod)
        assertEquals("Bearer fixture-token", request.getRequestProperty("Authorization"))
        assertEquals("application/json", request.getRequestProperty("Content-Type"))
        assertArrayEquals(body, request.written.toByteArray())
        assertFalse(request.instanceFollowRedirects)
        assertTrue(request.disconnected)
    }

    @Test fun rejectsCleartextAndUrlsWithCredentialsOrExtraParametersWithoutEchoingInput() {
        for (url in listOf(
            "http://alpha.example",
            "https://user:fixture-password@alpha.example",
            "https://alpha.example?token=fixture-password",
            "https://alpha.example/#fixture-password",
            "https://alpha .example/fixture-password",
            "https://alpha.example:0",
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) { RemoteImportTransport(url) }
            assertFalse(failure.toString().contains("fixture-password"))
        }
    }

    @Test fun distinguishesBackpressureFromRejectedAuthOrRedirects() {
        for (status in listOf(301, 307, 401, 403, 429, 503)) {
            var calls = 0
            val transport = RemoteImportTransport("https://alpha.example") {
                calls++
                FakeConnection(it, status)
            }
            val expected = if (status == 429 || status == 503) {
                RemoteImportTransport.Result.Retry(status)
            } else {
                RemoteImportTransport.Result.Rejected(status)
            }
            assertEquals(expected, transport.send("fixture-token", body))
            assertEquals(1, calls)
        }
    }

    @Test fun doesNotAcknowledgeLoginPageReturnedAsHttp200() {
        val transport = RemoteImportTransport("https://alpha.example") {
            FakeConnection(it, 200, "<html>Sign in</html>".toByteArray())
        }
        assertEquals(RemoteImportTransport.Result.UnexpectedReply, transport.send("fixture-token", body))
    }

    @Test fun treatsNetworkAndTlsFailuresDifferently() {
        val offline = RemoteImportTransport("https://alpha.example") { throw IOException("network unavailable") }
        val tls = RemoteImportTransport("https://alpha.example") { throw SSLHandshakeException("invalid certificate") }
        assertEquals(RemoteImportTransport.Result.Offline, offline.send("fixture-token", body))
        assertEquals(RemoteImportTransport.Result.UntrustedTls, tls.send("fixture-token", body))
    }

    @Test fun rejectsInvalidBatchOrHeaderBeforeOpeningAConnection() {
        val transport = RemoteImportTransport("https://alpha.example") { error("must not connect") }
        assertThrows(IllegalArgumentException::class.java) { transport.send("fixture-token", byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { transport.send("fixture-token", ByteArray(256 * 1024 + 1)) }
        assertThrows(IllegalArgumentException::class.java) { transport.send("bad\r\nkey", body) }
    }
}
