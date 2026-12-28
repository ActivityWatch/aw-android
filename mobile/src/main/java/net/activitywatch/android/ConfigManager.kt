package net.activitywatch.android

import android.content.Context
import android.util.Log
import java.io.File
import java.util.UUID

private const val TAG = "ConfigManager"

/**
 * Manages reading and writing the embedded aw-server config.toml stored in
 * the app's filesDir. The config format is TOML; we only need the [auth]
 * section, so we handle it with simple string operations rather than pulling
 * in a full TOML library.
 *
 * Changes take effect after the server restarts, which takes a new app process
 * (see [restartApp]).
 */
class ConfigManager(context: Context) {

    private val configFile = File(context.filesDir, "config.toml")

    data class AuthConfig(
        val apiKey: String? = null
    ) {
        val isEnabled: Boolean get() = !apiKey.isNullOrEmpty()
    }

    fun readAuthConfig(): AuthConfig = synchronized(AUTH_CONFIG_LOCK) {
        if (!configFile.exists()) {
            Log.d(TAG, "config.toml not found, returning defaults")
            return@synchronized AuthConfig()
        }
        try {
            val content = configFile.readText()
            val apiKey = parseApiKey(content)
            AuthConfig(apiKey = apiKey)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read config.toml: ${e.message}")
            AuthConfig()
        }
    }

    fun setApiKey(key: String?): Boolean = synchronized(AUTH_CONFIG_LOCK) {
        try {
            val current = if (configFile.exists()) configFile.readText() else ""
            val updated = writeApiKey(current, key)
            writeConfigAtomically(configFile, updated)
            Log.d(TAG, "API key updated in config.toml")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write config.toml: ${e.message}")
            false
        }
    }

    fun generateAndSetApiKey(): String? {
        val key = UUID.randomUUID().toString().replace("-", "")
        return if (setApiKey(key)) key else null
    }

    fun clearApiKey() = setApiKey(null)

    // ---- internal TOML manipulation (shared with DashboardAuth) ----

    internal fun parseApiKey(content: String): String? = extractApiKey(content)

    internal fun writeApiKey(content: String, key: String?): String =
        if (key.isNullOrEmpty()) removeApiKey(content) else upsertApiKey(content, key)
}
