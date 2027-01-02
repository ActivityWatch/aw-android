package net.activitywatch.android

import android.content.Context
import android.content.pm.PackageManager
import android.system.Os
import android.util.Log
import java.io.File

private const val TAG = "NativeRuntimeInit"

/**
 * Serializes and deduplicates process-global native environment setup (`Os.setenv`),
 * `System.loadLibrary`, and one-time JNI metadata overrides across concurrent
 * `RustInterface` and `SyncInterface` constructions.
 *
 * POSIX `setenv()` is not thread-safe alongside concurrent Rust/SQLite `getenv()`
 * calls; running it once during application startup (or once under [lock] on first
 * use in components/tests that skip `AWApplication.onCreate()`) avoids that race and
 * removes redundant Binder/JNI metadata calls on every instance construction.
 */
internal open class NativeRuntimeInit {
    private val lock = Any()

    private var backtraceEnvSet = false
    private var tempDirsEnvSet = false
    private var xdgEnvSet = false
    private var syncDirEnvSet = false
    private var cachedSyncDir: String? = null

    private var serverLibInitialized = false
    private var serverContextConfigured = false
    private var lastHostnameOverride: String? = null
    private var syncLibInitialized = false

    fun initProcessEnv(context: Context) {
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            ensureProcessEnvLocked(appContext)
        }
    }

    fun ensureServerInitialized(
        context: Context?,
        loadLib: () -> Unit,
        initNative: () -> Unit,
        setDataDir: (String) -> Unit,
        setVersionOverride: (String) -> Unit,
        setHostnameOverride: (String) -> Unit,
    ) {
        val appContext = context?.let { it.applicationContext ?: it }
        synchronized(lock) {
            if (appContext != null) {
                ensureProcessEnvLocked(appContext)
            } else {
                // NOTE: This doesn't work in stripped release builds, kept for debug diagnostics.
                ensureBacktraceEnvLocked()
            }
            if (!serverLibInitialized) {
                loadLib()
                initNative()
                serverLibInitialized = true
            }
            if (appContext != null) {
                if (!serverContextConfigured) {
                    setDataDir(appContext.filesDir.absolutePath)
                    readAppVersionString(appContext)?.let(setVersionOverride)
                    serverContextConfigured = true
                }
                // OS gethostname() is localhost on Android; buckets already use
                // deviceHostname(). Without this, /api/0/info never matches the
                // webui "this device" badge (ActivityWatch/aw-android#368).
                // Refresh if the device is renamed while the process is running.
                val hostname = deviceHostname(appContext)
                if (hostname != lastHostnameOverride) {
                    setHostnameOverride(hostname)
                    lastHostnameOverride = hostname
                }
            }
        }
    }

    fun ensureSyncInitialized(
        context: Context,
        resolveSyncDir: (Context) -> String = { resolveSyncDirectory(it).absolutePath },
        loadLib: () -> Unit,
        setDataDir: (String) -> Unit,
    ): String {
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            val resolvedSyncDir = ensureProcessEnvLocked(appContext, resolveSyncDir)
            if (!syncLibInitialized) {
                loadLib()
                // libaw_sync.so has its own ANDROID_DATA_DIR static; RustInterface.setDataDir
                // only updates libaw_server.so. Point this copy at filesDir so sync reads
                // the same config.toml as the embedded server (ActivityWatch/aw-server-rust#666).
                setDataDir(appContext.filesDir.absolutePath)
                syncLibInitialized = true
            }
            return resolvedSyncDir
        }
    }

    private fun ensureProcessEnvLocked(
        context: Context,
        resolveSyncDir: (Context) -> String = { resolveSyncDirectory(it).absolutePath },
    ): String {
        ensureBacktraceEnvLocked()
        ensureTempDirsEnvLocked(context)
        ensureXdgEnvLocked(context)
        return ensureSyncDirEnvLocked(context, resolveSyncDir)
    }

    private fun ensureSyncDirEnvLocked(
        context: Context,
        resolveSyncDir: (Context) -> String,
    ): String {
        val resolvedSyncDir = cachedSyncDir ?: resolveSyncDir(context).also { cachedSyncDir = it }
        if (!syncDirEnvSet) {
            Os.setenv("AW_SYNC_DIR", resolvedSyncDir, true)
            syncDirEnvSet = true
        }
        return resolvedSyncDir
    }

    private fun ensureBacktraceEnvLocked() {
        if (backtraceEnvSet) return
        Os.setenv("RUST_BACKTRACE", "1", true)
        backtraceEnvSet = true
    }

    private fun ensureTempDirsEnvLocked(context: Context) {
        if (tempDirsEnvSet) return
        configureNativeTempDirs(context)
        tempDirsEnvSet = true
    }

    private fun ensureXdgEnvLocked(context: Context) {
        if (xdgEnvSet) return
        val cacheDir = context.cacheDir.absolutePath
        val filesDir = context.filesDir.absolutePath
        Os.setenv("XDG_CACHE_HOME", cacheDir, true)
        Os.setenv("XDG_CONFIG_HOME", "$filesDir/config", true)
        Os.setenv("XDG_DATA_HOME", "$filesDir/data", true)
        xdgEnvSet = true
    }

    /**
     * The version to report from `GET /api/0/info`, which the webui footer shows.
     *
     * Without an override the server reports the aw-server-rust package version,
     * which is the version of a component rather than of the app the user
     * installed: the footer read `v0.14.0 (rust)` on a `v0.14.0b2` install.
     *
     * The `(rust)` suffix is kept deliberately — aw-webui checks the version
     * string for it to decide whether to offer the API browser link, which
     * aw-server-rust does not serve.
     *
     * Returns null if the version can't be read, leaving the server's default.
     */
    private fun readAppVersionString(context: Context): String? {
        return try {
            val versionName =
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
                    ?: return null
            "v$versionName (rust)"
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w(TAG, "Could not read the app's own version, reporting the server's", e)
            null
        }
    }
}

internal object NativeRuntime : NativeRuntimeInit()

internal fun resolveSyncDirectory(context: Context): File {
    val preferredDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "sync")
    if (preferredDir.exists() || preferredDir.mkdirs()) {
        return preferredDir
    }

    val fallbackDir = File(context.filesDir, "sync")
    if (!fallbackDir.exists() && !fallbackDir.mkdirs()) {
        Log.e(TAG, "Failed to create sync directory: ${fallbackDir.absolutePath}")
    }
    return fallbackDir
}
