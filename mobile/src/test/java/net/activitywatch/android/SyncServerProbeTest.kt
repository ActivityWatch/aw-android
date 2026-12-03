package net.activitywatch.android

import java.io.IOException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class SyncServerProbeTest {
    @Test fun foreignListenerCannotSkipEmbeddedServerStartup() {
        assertFalse(syncServerReady(serverStarted = false, open = {
            fail("Must not contact a listener before starting the embedded server")
            throw AssertionError()
        }))
    }

    @Test fun probeSendsNoCredentialsToALoopbackListener() {
        ServerSocket(0).use { listener ->
            listener.soTimeout = 2_000
            val executor = Executors.newSingleThreadExecutor()
            try {
                val request = executor.submit<List<String>> {
                    listener.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val reader = socket.getInputStream().bufferedReader()
                        val lines = mutableListOf<String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            lines.add(line)
                        }
                        socket.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
                        )
                        lines
                    }
                }
                assertTrue(syncServerReady(serverStarted = true, open = { url ->
                    assertNull(url.query)
                    assertNull(url.userInfo)
                    URL("http://127.0.0.1:${listener.localPort}${url.path}")
                        .openConnection() as HttpURLConnection
                }))
                val lines = request.get(3, TimeUnit.SECONDS)
                assertEquals("GET /api/0/info HTTP/1.1", lines.first())
                assertFalse(lines.any {
                    it.startsWith("Authorization:", ignoreCase = true) ||
                        it.startsWith("Cookie:", ignoreCase = true) ||
                        it.contains("token=", ignoreCase = true)
                })
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test fun redirectsAreNotFollowedAndDoNotCountAsReady() {
        val connection = ProbeConnection(302)
        assertFalse(syncServerReady(true) { connection })
        assertFalse(connection.instanceFollowRedirects)
        assertEquals(500, connection.connectTimeout)
        assertEquals(500, connection.readTimeout)
        assertTrue(connection.disconnected)
    }

    @Test fun ioFailureIsNotReadyAndDisconnects() {
        val connection = ProbeConnection(200, IOException("not listening"))
        assertFalse(syncServerReady(true) { connection })
        assertTrue(connection.disconnected)
    }

    private class ProbeConnection(
        private val status: Int,
        private val failure: IOException? = null,
    ) : HttpURLConnection(URL("http://127.0.0.1/")) {
        var disconnected = false
        override fun getResponseCode(): Int {
            failure?.let { throw it }
            return status
        }
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun connect() { }
    }
}
