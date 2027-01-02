package net.activitywatch.android.fragments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WebUIFragmentTest {
    @Test
    fun `untyped file input uses a generic mime type`() {
        assertEquals(listOf("*/*"), resolvedFileChooserMimeTypes(null))
        assertEquals(listOf("*/*"), resolvedFileChooserMimeTypes(arrayOf()))
        assertEquals(listOf("*/*"), resolvedFileChooserMimeTypes(arrayOf("", "*/*")))
    }

    @Test
    fun `explicit file input accept types are preserved`() {
        assertEquals(
            listOf("application/json"),
            resolvedFileChooserMimeTypes(arrayOf("application/json")),
        )
        assertEquals(
            listOf("text/csv", "application/json"),
            resolvedFileChooserMimeTypes(arrayOf("text/csv", "application/json")),
        )
    }

    @Test
    fun `an accepted file extension opens the picker for every file`() {
        // What category import asks for. Android 9 reports .json files as octet-stream.
        assertEquals(
            listOf("*/*"),
            resolvedFileChooserMimeTypes(arrayOf(".json", "application/json")),
        )
        assertEquals(listOf("*/*"), resolvedFileChooserMimeTypes(arrayOf("application/json", " .json")))
    }

    @Test
    fun `a new export removes files that an earlier one left behind`() {
        val cacheDir = java.nio.file.Files.createTempDirectory("aw-export").toFile()
        try {
            val abandoned = persistExportPayload(cacheDir, "old")
            abandoned.setLastModified(System.currentTimeMillis() - EXPORT_MAX_AGE_MS - 60_000)
            val waiting = persistExportPayload(cacheDir, "waiting")

            persistExportPayload(cacheDir, "new")

            assertFalse(abandoned.exists())
            assertTrue(waiting.exists())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `treats local embedded server hosts as internal`() {
        // http variants
        assertTrue(isEmbeddedActivityWatchUrl("http://127.0.0.1:5600/#/settings/"))
        assertTrue(isEmbeddedActivityWatchUrl("http://localhost:5600/#/settings/"))
        assertTrue(isEmbeddedActivityWatchUrl("http://[::1]:5600/#/settings/"))
        // https variants (function explicitly allows both schemes)
        assertTrue(isEmbeddedActivityWatchUrl("https://127.0.0.1:5600/"))
        assertTrue(isEmbeddedActivityWatchUrl("https://localhost:5600/"))
        assertTrue(isEmbeddedActivityWatchUrl("https://[::1]:5600/"))
        // no-port case
        assertTrue(isEmbeddedActivityWatchUrl("http://localhost/"))
    }

    @Test
    fun `treats non-loopback hosts as external`() {
        assertFalse(isEmbeddedActivityWatchUrl("https://activitywatch.net"))
        assertFalse(isEmbeddedActivityWatchUrl("http://192.168.1.10:5600"))
        assertFalse(isEmbeddedActivityWatchUrl("not a url"))
    }

    @Test
    fun `sanitizeExportFilename strips path components`() {
        assertEquals("aw-bucket-export.json", sanitizeExportFilename("../../aw-bucket-export.json"))
        assertEquals("events.csv", sanitizeExportFilename("C:\\temp\\events.csv"))
        assertEquals("export", sanitizeExportFilename("   "))
        assertEquals("export", sanitizeExportFilename(""))
        assertEquals("aw-bucket-export-foo.json", sanitizeExportFilename("aw-bucket-export-foo.json"))
    }

    @Test
    fun `inferExportMimeType prefers explicit type then filename`() {
        assertEquals("application/json", inferExportMimeType("export.bin", "application/json"))
        assertEquals("text/csv", inferExportMimeType("events.CSV", "application/octet-stream"))
        assertEquals("application/json", inferExportMimeType("bucket.json", null))
        assertEquals("application/octet-stream", inferExportMimeType("export", null))
    }

    @Test
    fun `export hook js intercepts blob downloads and chunks through the bridge`() {
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("URL.createObjectURL"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("URL.revokeObjectURL"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("delete blobs[url]"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("Android.beginExport"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("Android.appendExport"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("Android.finishExport"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("Android.exportFromUrl"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("XMLHttpRequest.prototype"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("var CHUNK = $EXPORT_BRIDGE_CHUNK_SIZE;"))
        assertTrue(EXPORT_BRIDGE_CHUNK_SIZE < 1024 * 1024)
        // A chunk must not end on a high surrogate (#409): each chunk becomes its
        // own Java String, so a split pair would arrive as two U+FFFD.
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("last >= 0xD800 && last <= 0xDBFF) end--"))
        assertTrue(ANDROID_EXPORT_HOOK_JS.contains("/\\.csv$/i"))
    }

    @Test
    fun `blob recovery js quotes hostile filenames`() {
        val js = blobExportRecoveryJs("blob:http://127.0.0.1/abc", "aw-export\".js")
        assertTrue(js.startsWith("window.__awAndroidSendBlob && window.__awAndroidSendBlob("))
        assertTrue(js.contains("blob:http://127.0.0.1/abc"))
        assertTrue(js.contains("\\u0022") || js.contains("\\\""))
        assertFalse(js.contains("aw-export\".js"))
    }

    @Test
    fun `WebAppInterface reassembles chunked exports`() {
        var received: Triple<String, String, String>? = null
        val bridge = WebAppInterface(onExport = { content, filename, mimeType ->
            received = Triple(content, filename, mimeType)
        })

        bridge.beginExport("../aw-bucket-export.json", "application/json")
        bridge.appendExport("{\"buckets\":")
        bridge.appendExport("[1,2,3]}")
        bridge.finishExport()

        assertEquals(Triple("{\"buckets\":[1,2,3]}", "aw-bucket-export.json", "application/json"), received)
    }

    @Test
    fun `WebAppInterface reports color scheme independently of exports`() {
        val schemes = mutableListOf<String>()
        val bridge = WebAppInterface(
            onExport = { _, _, _ -> error("export must not run") },
            onColorScheme = { schemes.add(it) },
        )
        bridge.reportColorScheme("dark")
        bridge.reportColorScheme("light")
        assertEquals(listOf("dark", "light"), schemes)
    }

    @Test
    fun `WebAppInterface reports the stored appearance setting`() {
        val settings = mutableListOf<String>()
        val bridge = WebAppInterface(
            onExport = { _, _, _ -> error("export must not run") },
            onThemeSetting = { settings.add(it) },
        )
        bridge.reportThemeSetting("dark")
        bridge.reportThemeSetting("auto")
        assertEquals(listOf("dark", "auto"), settings)
    }

    @Test
    fun `WebAppInterface download helpers keep explicit mime types`() {
        val received = mutableListOf<Triple<String, String, String>>()
        val bridge = WebAppInterface(onExport = { content, filename, mimeType ->
            received.add(Triple(content, filename, mimeType))
        })

        bridge.downloadJSON("{}", "data.json")
        bridge.downloadCSV("a,b", "data.csv")

        assertEquals(
            listOf(
                Triple("{}", "data.json", "application/json"),
                Triple("a,b", "data.csv", "text/csv"),
            ),
            received,
        )
    }

    @Test
    fun `export queue keeps the first picker payload when a second export arrives`() {
        val dir = createTempDir()
        val first = cachedExport(dir, "first.json", "one")
        val second = cachedExport(dir, "second.json", "two")
        val queue = ExportSaveQueue()

        queue.enqueue(first)
        assertEquals(first, queue.beginNext())
        queue.enqueue(second)
        assertEquals(null, queue.beginNext())
        assertEquals(first, queue.inFlight)

        assertEquals(first, queue.completeInFlight())
        assertEquals(second, queue.beginNext())
        assertEquals(second, queue.completeInFlight())
        assertEquals(null, queue.beginNext())
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `cancelling the first picker still offers the next queued export`() {
        val dir = createTempDir()
        val first = cachedExport(dir, "first.json", "one")
        val second = cachedExport(dir, "second.json", "two")
        val queue = ExportSaveQueue()

        queue.enqueue(first)
        queue.beginNext()
        queue.enqueue(second)
        queue.completeInFlight()

        assertEquals(second, queue.beginNext())
    }

    @Test
    fun `queue snapshot restore keeps the in-flight export first`() {
        val dir = createTempDir()
        val first = cachedExport(dir, "first.json", "one")
        val second = cachedExport(dir, "second.json", "two")
        val original = ExportSaveQueue()
        original.enqueue(first)
        original.beginNext()
        original.enqueue(second)

        val restored = ExportSaveQueue()
        restored.restore(original.snapshot())

        assertEquals(first, restored.inFlight)
        assertEquals(first, restored.completeInFlight())
        assertEquals(second, restored.beginNext())
        assertEquals("one", first.cacheFile.readText())
        assertEquals("two", second.cacheFile.readText())
    }

    @Test
    fun `restoring after the in-flight write started can begin the next waiting export`() {
        val dir = createTempDir()
        val first = cachedExport(dir, "first.json", "one")
        val second = cachedExport(dir, "second.json", "two")
        val original = ExportSaveQueue()
        original.enqueue(first)
        original.beginNext()
        original.enqueue(second)
        original.completeInFlight()

        val restored = ExportSaveQueue()
        restored.restore(original.snapshot())

        assertNull(restored.inFlight)
        assertEquals(second, restored.beginNext())
    }

    @Test
    fun `restore keeps an evicted in-flight export so its document is not given to the next one`() {
        val dir = createTempDir()
        val first = cachedExport(dir, "first.json", "one")
        val second = cachedExport(dir, "second.json", "two")
        val original = ExportSaveQueue()
        original.enqueue(first)
        original.beginNext()
        original.enqueue(second)
        first.cacheFile.delete()

        val restored = ExportSaveQueue()
        restored.restore(original.snapshot())

        // The first export's picker is still open, so the second must wait for its result.
        assertNull(restored.beginNext())
        assertEquals(first, restored.completeInFlight())
        assertEquals(second, restored.beginNext())
        assertEquals(second, restored.completeInFlight())
        assertTrue(restored.isEmpty)
    }

    @Test
    fun `restore drops a waiting export whose cache is missing`() {
        val dir = createTempDir()
        val first = cachedExport(dir, "first.json", "one")
        val second = cachedExport(dir, "second.json", "two")
        val original = ExportSaveQueue()
        original.enqueue(first)
        original.enqueue(second)
        first.cacheFile.delete()

        val restored = ExportSaveQueue()
        restored.restore(original.snapshot())

        assertNull(restored.inFlight)
        assertEquals(second, restored.beginNext())
    }

    @Test
    fun `persistExportPayload writes content that can be read back`() {
        val file = persistExportPayload(createTempDir(), "{\"ok\":true}")
        assertTrue(file.isFile)
        assertEquals("{\"ok\":true}", file.readText())
    }

    @Test
    fun `persistExportStream copies bytes without holding a string`() {
        val payload = ByteArray(64 * 1024) { it.toByte() }
        val file = persistExportStream(createTempDir(), payload.inputStream())
        assertTrue(file.isFile)
        assertEquals(payload.toList(), file.readBytes().toList())
    }

    @Test
    fun `streamed export cache is deleted when it can no longer be queued`() {
        val file = persistExportStream(createTempDir(), "payload".byteInputStream())
        val pending = PendingExport("orphan.json", "application/json", file)
        assertTrue(pending.cacheFile.isFile)
        pending.deleteCache()
        assertFalse(pending.cacheFile.exists())
    }

    @Test
    fun `resolveEmbeddedExportUrl accepts loopback and relative API paths`() {
        assertEquals(
            "http://127.0.0.1:5600/api/0/export",
            resolveEmbeddedExportUrl("/api/0/export", "http://127.0.0.1:5600/#/buckets"),
        )
        assertEquals(
            "http://127.0.0.1:5600/api/0/buckets/aw-watcher/export",
            resolveEmbeddedExportUrl("http://127.0.0.1:5600/api/0/buckets/aw-watcher/export"),
        )
        assertNull(resolveEmbeddedExportUrl("   "))
    }

    @Test
    fun `WebAppInterface exportFromUrl reaches the native downloader`() {
        val received = mutableListOf<Pair<String, String>>()
        val bridge = WebAppInterface(
            onExport = { _, _, _ -> error("string export must not run") },
            onExportUrl = { url, filename -> received.add(url to filename) },
        )
        bridge.exportFromUrl("/api/0/export", "aw-bucket-export.json")
        assertEquals(listOf("/api/0/export" to "aw-bucket-export.json"), received)
    }

    @Test
    fun `shared exports with the same filename don't overwrite each other`() {
        val cache = createTempDir()
        val sharedRoot = File(cache, SHARED_EXPORTS_DIR)
        val first = cachedExport(File(cache, "a").apply { mkdirs() }, "aw-bucket-export.json", "one")
        val second = cachedExport(File(cache, "b").apply { mkdirs() }, "aw-bucket-export.json", "two")

        val firstShared = moveExportForSharing(sharedRoot, first)!!
        val secondShared = moveExportForSharing(sharedRoot, second)!!

        assertEquals("aw-bucket-export.json", firstShared.name)
        assertEquals("one", firstShared.readText())
        assertEquals("two", secondShared.readText())
        assertFalse(first.cacheFile.exists())
    }

    @Test
    fun `sharing an export removes shared exports older than a day`() {
        val cache = createTempDir()
        val sharedRoot = File(cache, SHARED_EXPORTS_DIR)
        val old = File(sharedRoot, "old").apply { mkdirs() }
        File(old, "stale.json").writeText("stale")
        val now = old.lastModified() + EXPORT_MAX_AGE_MS + 1

        moveExportForSharing(sharedRoot, cachedExport(cache, "fresh.json", "fresh"), now)

        assertFalse(old.exists())
    }

    private fun cachedExport(dir: File, name: String, content: String): PendingExport {
        return PendingExport(name, "application/json", File(dir, name).also { it.writeText(content) })
    }

    @Test
    fun reloadBackoffDoublesAndCaps() {
        assertEquals(500L, nextReloadDelayMs(INITIAL_RELOAD_DELAY_MS))
        assertEquals(4000L, nextReloadDelayMs(2000L))
        assertEquals(MAX_RELOAD_DELAY_MS, nextReloadDelayMs(4000L))
        assertEquals(MAX_RELOAD_DELAY_MS, nextReloadDelayMs(MAX_RELOAD_DELAY_MS))
    }

    @Test
    fun `subresource error does not schedule a reload`() {
        val policy = DashboardReloadPolicy()
        assertNull(policy.onReceivedError(isForMainFrame = false))
        assertFalse(policy.currentLoadFailed)
        assertTrue(policy.onPageFinished())
        assertEquals(INITIAL_RELOAD_DELAY_MS, policy.delayMs)
    }

    @Test
    fun `main-frame error keeps the pending retry through the error-page finish`() {
        val policy = DashboardReloadPolicy()
        assertEquals(INITIAL_RELOAD_DELAY_MS, policy.onReceivedError(isForMainFrame = true))
        assertTrue(policy.currentLoadFailed)
        assertFalse(policy.onPageFinished())
        assertEquals(500L, policy.delayMs)
    }

    @Test
    fun `successful load after a retry attempt cancels and resets backoff`() {
        val policy = DashboardReloadPolicy()
        policy.onReceivedError(isForMainFrame = true)
        policy.onPageFinished()
        policy.onPageStarted()
        assertTrue(policy.onPageFinished())
        assertEquals(INITIAL_RELOAD_DELAY_MS, policy.delayMs)
        assertFalse(policy.currentLoadFailed)
    }

    @Test
    fun `consecutive main-frame errors keep doubling the delay`() {
        val policy = DashboardReloadPolicy()
        assertEquals(250L, policy.onReceivedError(isForMainFrame = true))
        policy.onPageFinished()
        policy.onPageStarted()
        assertEquals(500L, policy.onReceivedError(isForMainFrame = true))
        policy.onPageFinished()
        policy.onPageStarted()
        assertEquals(1000L, policy.onReceivedError(isForMainFrame = true))
    }

    @Test
    fun `theme failsafe waits for a dashboard that is still settling`() {
        assertEquals(
            "A pending dashboard must not be revealed before its theme settles",
            ThemeFailsafeAction.WAIT,
            themeFailsafeAction("pending", extensionsLeft = THEME_SETTLE_MAX_EXTENSIONS),
        )
    }

    @Test
    fun `theme failsafe reveals when the document can never report`() {
        assertEquals(ThemeFailsafeAction.REVEAL, themeFailsafeAction("no-bridge", 0))
        assertEquals(ThemeFailsafeAction.REVEAL, themeFailsafeAction("not-dashboard", 0))
        assertEquals(ThemeFailsafeAction.REVEAL, themeFailsafeAction("unknown", 0))
        assertEquals(ThemeFailsafeAction.REVEAL, themeFailsafeAction(null, 0))
        assertEquals(ThemeFailsafeAction.REVEAL, themeFailsafeAction("settled", 0))
    }

    @Test
    fun `theme failsafe keeps a pending dashboard hidden after the polling cap`() {
        assertEquals(
            "Exhausting retries is not evidence that the stylesheet has settled",
            ThemeFailsafeAction.AWAIT_REPORT,
            themeFailsafeAction("pending", extensionsLeft = 0),
        )
    }
}
