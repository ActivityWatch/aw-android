package net.activitywatch.android.sync

import net.activitywatch.android.sync.RemoteImportTransportTest.FakeConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import javax.net.ssl.SSLHandshakeException

class RemoteUsageUploadTest {
    private val window = 900_000L
    private val payload = """{"buckets":{}}""".toByteArray()
    private var disk = JSONObject().put("start", 0L).toString()
    private var version = "v0.14.2 (rust)"
    private var status = 200
    private var elapsed = 0L
    private var active = true
    private val requests = mutableListOf<FakeConnection>()
    private val transport = RemoteImportTransport("https://example.org") { url ->
        if (url.path.endsWith("/info")) {
            FakeConnection(url, 200, """{"version":"$version"}""".toByteArray())
        } else {
            object : FakeConnection(url, status) {
                override fun getResponseCode(): Int {
                    if (status == -1) throw IOException("lost response")
                    return super.getResponseCode()
                }
            }.also { requests.add(it) }
        }
    }

    private fun run(
        through: Long = window,
        server: RemoteImportTransport = transport,
        batch: (Long, Long) -> ByteArray? = { _, _ -> payload },
    ) = uploadClosedWindows(
        JSONObject(disk), through, batch, server, "fixture-token",
        current = { active },
        save = { disk = it.toString(); true },
        elapsedMs = { elapsed },
    )

    @Test fun skipsEmptyWindowsButStopsAfterEightUploads() {
        assertNull(run(100 * window) { start, _ -> if (start < 80 * window) null else payload })
        assertEquals(8, requests.size)
        assertEquals(88 * window, JSONObject(disk).getLong("start"))
        assertTrue(JSONObject(disk).getLong("lastUpload") > 0)
    }

    @Test fun allEmptyWorkAndOpenWindowsAreBounded() {
        assertNull(run(500 * window) { _, _ -> null })
        assertEquals(192 * window, JSONObject(disk).getLong("start"))
        assertNull(run(193 * window - 1) { _, _ -> error("still open") })
        assertTrue(requests.isEmpty())
    }

    @Test fun stopsBeforeSendingIfTimeExpiresOrSessionIsCancelled() {
        assertNull(run { _, _ -> elapsed = 120_000; payload })
        elapsed = 0
        val server = RemoteImportTransport("https://example.org") {
            active = false
            FakeConnection(it, 200, """{"version":"v0.14 (rust)"}""".toByteArray())
        }
        assertNull(run(server = server) { _, _ -> error("pending batch") })
        assertTrue(requests.isEmpty())
        assertEquals(0L, JSONObject(disk).getLong("start"))
    }

    @Test fun noKeyOrImportSentToPythonOrUntrustedServer() {
        version = "v0.14.3"
        assertEquals(UploadError.SERVER, run())
        val tls = RemoteImportTransport("https://example.org") { throw SSLHandshakeException("private detail") }
        assertEquals(UploadError.TLS, run(server = tls))
        assertTrue(requests.isEmpty())
        assertFalse(disk.contains("fixture-token"))
        assertFalse(disk.contains("private detail"))
        assertEquals(0L, JSONObject(disk).getLong("start"))
    }

    @Test fun rejectedAndOversizedBatchesBlockLaterWindows() {
        val oversized = ByteArray(RemoteImportTransport.MAX_BATCH_BYTES + 1)
        assertEquals(UploadError.TOO_LARGE, run(2 * window) { _, _ -> oversized })
        assertEquals(0L, JSONObject(disk).getLong("start"))
        assertTrue(requests.isEmpty())

        status = 400
        assertEquals(UploadError.REJECTED, run(2 * window))
        assertEquals(UploadError.REJECTED, run(2 * window) { _, _ -> error("must retry the same batch") })
        assertEquals(0L, JSONObject(disk).getLong("start"))
        assertEquals(2, requests.size)
        requests.forEach { assertArrayEquals(payload, it.written.toByteArray()) }
    }

    @Test fun preservesTheExactBatchUntilAcknowledgedAcrossRestarts() {
        status = -1
        assertEquals(UploadError.NETWORK, run())
        assertEquals(0L, JSONObject(disk).getLong("start"))
        assertFalse(JSONObject(disk).has("lastUpload"))
        status = 401
        assertEquals(UploadError.KEY, run { _, _ -> error("must not re-query") })
        assertEquals(0L, JSONObject(disk).getLong("start"))
        disk = JSONObject(disk).put("lastError", UploadError.KEY.name).toString()
        status = 200
        assertNull(run { _, _ -> error("must replay") })
        assertNull(run { _, _ -> error("already acknowledged") })
        assertEquals(3, requests.size)
        requests.forEach { assertArrayEquals(payload, it.written.toByteArray()) }
        val state = JSONObject(disk)
        assertEquals(window, state.getLong("start"))
        assertFalse(state.has("batch"))
        assertFalse(state.has("lastError"))
        assertTrue(state.getLong("lastUpload") > 0L)
    }
}
