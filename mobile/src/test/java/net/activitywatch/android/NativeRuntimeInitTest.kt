package net.activitywatch.android

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import java.io.File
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
        val expectedSyncDir = resolveSyncDirectory(app).absolutePath
        val runtime = NativeRuntimeInit()
        runtime.initProcessEnv(app)

        val serverLoad = AtomicInteger()
        val serverInit = AtomicInteger()
        val serverDataDir = AtomicInteger()
        val serverVersion = AtomicInteger()
        val serverHostname = AtomicInteger()
        val syncLoad = AtomicInteger()
        val syncDataDir = AtomicInteger()

        val threads = 6
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map {
                pool.submit {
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
                            fail("AW_SYNC_DIR must already be resolved by initProcessEnv")
                            ""
                        },
                        loadLib = { syncLoad.incrementAndGet() },
                        setDataDir = { syncDataDir.incrementAndGet() },
                    )
                    assertEquals(expectedSyncDir, dir)
                }
            }
            startGate.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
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
        assertEquals(1, syncLoad.get())
        assertEquals(1, syncDataDir.get())
    }

    @Test
    fun ensureServerInitialized_setsSyncDirBeforeLoad_andLateSyncInitDoesNotCallSetenv() {
        val runtime = NativeRuntimeInit()
        val expectedSyncDir = resolveSyncDirectory(app).absolutePath
        val assignmentsAtLoad = mutableListOf<Triple<String, String, Boolean>>()

        runtime.ensureServerInitialized(
            context = app,
            loadLib = { assignmentsAtLoad.addAll(ConfigureNativeTempDirsTest.RecordingOs.assignments) },
            initNative = {},
            setDataDir = {},
            setVersionOverride = {},
            setHostnameOverride = {},
        )

        assertTrue(
            "AW_SYNC_DIR must be set before native server library loads",
            assignmentsAtLoad.any { it.first == "AW_SYNC_DIR" && it.second == expectedSyncDir },
        )
        val envCountBeforeSync = ConfigureNativeTempDirsTest.RecordingOs.assignments.size

        val syncDir = runtime.ensureSyncInitialized(
            context = app,
            loadLib = {},
            setDataDir = {},
        )

        assertEquals(expectedSyncDir, syncDir)
        assertEquals(
            "Late sync initialization must not mutate process environment",
            envCountBeforeSync,
            ConfigureNativeTempDirsTest.RecordingOs.assignments.size,
        )
    }

    @Test
    fun ensureServerInitialized_refreshesHostnameOverrideWhenDeviceNameChanges() {
        val runtime = NativeRuntimeInit()
        val dataDirs = mutableListOf<String>()
        val hostnames = mutableListOf<String>()
        try {
            Settings.Global.putString(app.contentResolver, "device_name", "Pixel 8")
            runtime.ensureServerInitialized(
                context = app,
                loadLib = {},
                initNative = {},
                setDataDir = { dataDirs.add(it) },
                setVersionOverride = {},
                setHostnameOverride = { hostnames.add(it) },
            )
            // Unchanged name must not repeat the JNI call.
            runtime.ensureServerInitialized(
                context = app,
                loadLib = {},
                initNative = {},
                setDataDir = { dataDirs.add(it) },
                setVersionOverride = {},
                setHostnameOverride = { hostnames.add(it) },
            )

            Settings.Global.putString(app.contentResolver, "device_name", "Pixel 9")
            runtime.ensureServerInitialized(
                context = app,
                loadLib = {},
                initNative = {},
                setDataDir = { dataDirs.add(it) },
                setVersionOverride = {},
                setHostnameOverride = { hostnames.add(it) },
            )

            assertEquals(listOf(app.filesDir.absolutePath), dataDirs)
            assertEquals(listOf("pixel_8", "pixel_9"), hostnames)
        } finally {
            Settings.Global.putString(app.contentResolver, "device_name", null)
        }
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

    @Test
    fun datastoreStartupGate_initializesProcessEnvOffCallerThreadBeforeReady() {
        val runtime = NativeRuntimeInit()
        val gate = DatastoreStartupGate(runtime)
        var syncDirThread: Thread? = null
        val wrapped = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getExternalFilesDir(type: String?): File? {
                syncDirThread = Thread.currentThread()
                return super.getExternalFilesDir(type)
            }
        }
        val expectedSyncDir = resolveSyncDirectory(app).absolutePath

        gate.start(wrapped)
        gate.awaitReady()

        assertTrue(
            "AW_SYNC_DIR resolution must run off the caller thread",
            syncDirThread != null && syncDirThread !== Thread.currentThread(),
        )
        assertTrue(
            "AW_SYNC_DIR must be configured before DatastoreStartupGate releases Rust startup",
            ConfigureNativeTempDirsTest.RecordingOs.assignments.any {
                it.first == "AW_SYNC_DIR" && it.second == expectedSyncDir
            },
        )
    }
}
