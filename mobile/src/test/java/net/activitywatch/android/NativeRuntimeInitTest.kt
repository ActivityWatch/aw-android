package net.activitywatch.android

import android.app.Application
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = Application::class,
    shadows = [ConfigureNativeTempDirsTest.RecordingOs::class],
)
class NativeRuntimeInitTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ConfigureNativeTempDirsTest.RecordingOs.assignments.clear()
    }

    @Test
    fun initProcessEnvAndConcurrentInit_setEnvAndMetadataOnce() {
        val runtime = NativeRuntimeInit()
        runtime.initProcessEnv(app)

        val serverLoad = AtomicInteger()
        val serverInit = AtomicInteger()
        val serverDataDir = AtomicInteger()
        val serverVersion = AtomicInteger()
        val serverHostname = AtomicInteger()
        val syncResolve = AtomicInteger()
        val syncLoad = AtomicInteger()
        val syncDataDir = AtomicInteger()

        val threads = 6
        val startGate = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    try {
                        startGate.await()
                        runtime.ensureServerInitialized(
                            context = app,
                            loadLib = { serverLoad.incrementAndGet() },
                            initNative = { serverInit.incrementAndGet() },
                            setDataDir = { serverDataDir.incrementAndGet() },
                            setVersionOverride = { serverVersion.incrementAndGet() },
                            setHostnameOverride = { serverHostname.incrementAndGet() },
                        )
                        val dir = runtime.ensureSyncInitialized(
                            context = app,
                            resolveSyncDir = {
                                syncResolve.incrementAndGet()
                                "${it.filesDir.absolutePath}/sync"
                            },
                            loadLib = { syncLoad.incrementAndGet() },
                            setDataDir = { syncDataDir.incrementAndGet() },
                        )
                        assertEquals("${app.filesDir.absolutePath}/sync", dir)
                    } finally {
                        done.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        val envCounts = ConfigureNativeTempDirsTest.RecordingOs.assignments.groupingBy { it.first }.eachCount()
        assertEquals(
            mapOf(
                "RUST_BACKTRACE" to 1,
                "TMPDIR" to 1,
                "SQLITE_TMPDIR" to 1,
                "XDG_CACHE_HOME" to 1,
                "XDG_CONFIG_HOME" to 1,
                "XDG_DATA_HOME" to 1,
                "AW_SYNC_DIR" to 1,
            ),
            envCounts,
        )
        assertEquals(1, serverLoad.get())
        assertEquals(1, serverInit.get())
        assertEquals(1, serverDataDir.get())
        assertEquals(1, serverHostname.get())
        assertTrue(serverVersion.get() <= 1)
        assertEquals(1, syncResolve.get())
        assertEquals(1, syncLoad.get())
        assertEquals(1, syncDataDir.get())
    }

    @Test
    fun ensureServerInitialized_nullContextThenAppContext_appliesMetadataOnce() {
        val runtime = NativeRuntimeInit()
        val dataDirs = mutableListOf<String>()
        val hostnames = mutableListOf<String>()
        val loads = AtomicInteger()
        val inits = AtomicInteger()

        runtime.ensureServerInitialized(
            context = null,
            loadLib = { loads.incrementAndGet() },
            initNative = { inits.incrementAndGet() },
            setDataDir = { dataDirs.add(it) },
            setVersionOverride = {},
            setHostnameOverride = { hostnames.add(it) },
        )
        assertEquals(1, loads.get())
        assertEquals(1, inits.get())
        assertTrue(dataDirs.isEmpty())
        assertTrue(hostnames.isEmpty())

        runtime.ensureServerInitialized(
            context = app,
            loadLib = { loads.incrementAndGet() },
            initNative = { inits.incrementAndGet() },
            setDataDir = { dataDirs.add(it) },
            setVersionOverride = {},
            setHostnameOverride = { hostnames.add(it) },
        )
        runtime.ensureServerInitialized(
            context = app,
            loadLib = { loads.incrementAndGet() },
            initNative = { inits.incrementAndGet() },
            setDataDir = { dataDirs.add(it) },
            setVersionOverride = {},
            setHostnameOverride = { hostnames.add(it) },
        )

        assertEquals(1, loads.get())
        assertEquals(1, inits.get())
        assertEquals(listOf(app.filesDir.absolutePath), dataDirs)
        assertEquals(1, hostnames.size)
    }

    @Test
    fun failedLoadLibrary_doesNotPoisonRetryForServerOrSync() {
        val runtime = NativeRuntimeInit()
        var failServer = true
        val serverInits = AtomicInteger()
        try {
            runtime.ensureServerInitialized(
                context = app,
                loadLib = { if (failServer) throw UnsatisfiedLinkError("missing aw_server") },
                initNative = { serverInits.incrementAndGet() },
                setDataDir = {},
                setVersionOverride = {},
                setHostnameOverride = {},
            )
            fail("Expected UnsatisfiedLinkError")
        } catch (_: UnsatisfiedLinkError) {
        }
        assertEquals(0, serverInits.get())

        failServer = false
        runtime.ensureServerInitialized(
            context = app,
            loadLib = {},
            initNative = { serverInits.incrementAndGet() },
            setDataDir = {},
            setVersionOverride = {},
            setHostnameOverride = {},
        )
        assertEquals(1, serverInits.get())

        var failSync = true
        val syncDataDirs = AtomicInteger()
        try {
            runtime.ensureSyncInitialized(
                context = app,
                resolveSyncDir = { "${it.filesDir.absolutePath}/sync" },
                loadLib = { if (failSync) throw UnsatisfiedLinkError("missing aw_sync") },
                setDataDir = { syncDataDirs.incrementAndGet() },
            )
            fail("Expected UnsatisfiedLinkError")
        } catch (_: UnsatisfiedLinkError) {
        }
        assertEquals(0, syncDataDirs.get())

        failSync = false
        runtime.ensureSyncInitialized(
            context = app,
            resolveSyncDir = { "${it.filesDir.absolutePath}/sync" },
            loadLib = {},
            setDataDir = { syncDataDirs.incrementAndGet() },
        )
        assertEquals(1, syncDataDirs.get())
    }
}
