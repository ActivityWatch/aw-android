package net.activitywatch.android.fragments

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.webkit.WebView
import androidx.fragment.app.FragmentActivity
import net.activitywatch.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class WebUIFragmentExportLifecycleTest {

    class HostActivity : FragmentActivity(), WebUIFragment.OnFragmentInteractionListener {
        override fun onFragmentInteraction(uri: Uri) {}
    }

    @Test
    fun `an export that finishes in the background opens the picker when the app returns`() {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        val activity = controller.get()
        val fragment = WebUIFragment.newInstance("http://127.0.0.1:5600/")
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()

        controller.pause().stop()
        val cache = File.createTempFile("export", ".json").apply { writeText("{}") }
        val pending = PendingExport("export.json", "application/json", cache)
        fragment.exportQueue.enqueue(pending)
        fragment.launchNextExportPicker()

        // Stopped: launching would be dropped by background activity launch limits.
        assertNull(fragment.exportQueue.inFlight)
        assertNull(shadowOf(activity).nextStartedActivityForResult)

        controller.start().resume()

        assertEquals(pending, fragment.exportQueue.inFlight)
        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("returning to the app must open the save picker", started)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
    }

    @Test
    fun `an export that finishes after its page was replaced opens the picker on the new page`() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        HeldExportServer("200 OK", "{}").use { server ->
            val old = show(activity)
            startExport(old, server)
            val new = show(activity)

            server.release()
            val started = waitFor { shadowOf(activity).nextStartedActivityForResult }

            assertNotNull("the page on screen must open the save picker", started)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, started!!.intent.action)
            val export = new.exportQueue.inFlight!!
            assertEquals("aw-buckets-export.json", export.filename)
            assertEquals("{}", export.cacheFile.readText())
        }
    }

    @Test
    fun `an export that finishes between two pages opens the picker on the next one`() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        HeldExportServer("200 OK", "{}").use { server ->
            val old = show(activity)
            startExport(old, server)
            activity.supportFragmentManager.beginTransaction().remove(old).commitNow()

            server.release()
            assertNull(waitFor(timeoutMs = 500) { shadowOf(activity).nextStartedActivityForResult })

            val new = show(activity)
            assertNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertEquals("aw-buckets-export.json", new.exportQueue.inFlight?.filename)
        }
    }

    @Test
    fun `an export that finishes after the state was saved survives a recreated activity`() {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        HeldExportServer("200 OK", "{}").use { server ->
            startExport(show(controller.get()), server)
            val state = Bundle()
            controller.pause().stop().saveInstanceState(state)

            server.release()
            assertNull(waitFor(timeoutMs = 500) { shadowOf(controller.get()).nextStartedActivityForResult })
            controller.destroy()

            val recreated = Robolectric.buildActivity(HostActivity::class.java).setup(state).get()
            val started = shadowOf(recreated).nextStartedActivityForResult
            assertNotNull("the recreated page must open the save picker", started)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
        }
    }

    @Test
    fun `an export that fails after its page was replaced says so`() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        HeldExportServer("500 Internal Server Error", "").use { server ->
            val old = show(activity)
            startExport(old, server)
            show(activity)

            server.release()

            assertEquals(
                activity.getString(R.string.export_save_failed),
                waitFor { ShadowToast.getTextOfLatestToast() },
            )
        }
    }

    private fun show(activity: HostActivity): WebUIFragment {
        val fragment = WebUIFragment.newInstance("http://127.0.0.1:5600/")
        activity.supportFragmentManager.beginTransaction()
            .replace(android.R.id.content, fragment)
            .commitNow()
        return fragment
    }

    private fun startExport(page: WebUIFragment, server: HeldExportServer) {
        val webView = page.requireView().findViewById<WebView>(R.id.webview)
        val bridge = shadowOf(webView).getJavascriptInterface("Android") as WebAppInterface
        bridge.exportFromUrl(server.url, "aw-buckets-export.json")
        server.awaitRequest()
    }

    /** Runs the main looper until [value] gives something; the export is fetched on a thread. */
    private fun <T> waitFor(timeoutMs: Long = 5_000, value: () -> T?): T? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            value()?.let { return it }
            if (System.nanoTime() > deadline) return null
            Thread.sleep(10)
        }
    }

    /** Answers one request, but only once [release] is called. */
    private class HeldExportServer(status: String, body: String) : AutoCloseable {
        private val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val requested = CountDownLatch(1)
        private val released = CountDownLatch(1)
        val url = "http://127.0.0.1:${socket.localPort}/api/0/export"

        init {
            thread(isDaemon = true) {
                runCatching {
                    socket.accept().use { client ->
                        val request = client.getInputStream().bufferedReader()
                        while (!request.readLine().isNullOrEmpty()) Unit
                        requested.countDown()
                        released.await()
                        client.getOutputStream().write(
                            "HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                                .toByteArray(),
                        )
                    }
                }
            }
        }

        fun awaitRequest() = check(requested.await(5, TimeUnit.SECONDS)) { "no export request" }

        fun release() = released.countDown()

        override fun close() {
            release()
            socket.close()
        }
    }
}
