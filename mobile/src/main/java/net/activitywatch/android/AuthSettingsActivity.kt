package net.activitywatch.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.Process
import android.util.Log
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.activitywatch.android.watcher.MediaWatcher

/**
 * Ends this process and opens the dashboard in a new one.
 *
 * Swiping the app away does not end the process, because the foreground service keeps it
 * (and the server in it) alive.
 */
internal fun restartApp(context: Context) {
    context.startActivity(
        Intent.makeRestartActivityTask(ComponentName(context, MainActivity::class.java))
    )
    Process.killProcess(Process.myPid())
}

class AuthSettingsActivity : AppCompatActivity() {

    private lateinit var configManager: ConfigManager

    private lateinit var tvApiKey: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvHelp: TextView
    private lateinit var groupRestart: View
    private lateinit var tvRestartHint: TextView
    private lateinit var btnRestart: Button
    private lateinit var btnCopy: Button
    private lateinit var btnRegenerate: Button
    private lateinit var switchAuthEnabled: SwitchCompat

    // Guards against the switch listener firing when we set isChecked programmatically
    private var isUpdatingSwitch = false

    // Serialize complete actions (IO and UI) in click order. Cancelling a coroutine
    // does not stop a synchronous config write already running on Dispatchers.IO.
    private val authActionMutex = AUTH_ACTION_MUTEX

    // A settings write is what the user asked for, so it must finish even when the
    // screen that started it goes away: on lifecycleScope a toggle still queued behind
    // a regenerate was cancelled by Back while the regenerate itself completed, which
    // left auth on after restart. Process-lifetime, not activity-lifetime.
    private val authScope = AUTH_SCOPE

    // Bumped on every user toggle or regeneration. An action that had to wait for the
    // mutex must not write the switch back if a newer action expressed another intent.
    private var toggleGeneration = 0

    private val isScreenGone: Boolean
        get() = isFinishing || isDestroyed

    override fun onCreate(savedInstanceState: Bundle?) {
        applyPersistedWebUiNightMode()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_auth_settings)
        applySafeWindowInsets(followNightMode = true)

        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            title = "API Authentication"
        }

        configManager = ConfigManager(this)

        tvApiKey = findViewById(R.id.tv_api_key)
        tvStatus = findViewById(R.id.tv_status)
        tvHelp = findViewById(R.id.tv_help)
        groupRestart = findViewById(R.id.group_restart)
        tvRestartHint = findViewById(R.id.tv_restart_hint)
        btnRestart = findViewById(R.id.btn_restart_app)
        tvHelp.text = (
            "When enabled, ActivityWatch clients (browser, desktop app) must include " +
            "this key to access data. Use the key in the URL:\n\n" +
            "http://localhost:${ServerPort.value}/?token=YOUR_KEY\n\n" +
            "A new key or setting applies once ActivityWatch has restarted."
        )
        btnCopy = findViewById(R.id.btn_copy_key)
        btnRegenerate = findViewById(R.id.btn_regenerate_key)
        switchAuthEnabled = findViewById(R.id.switch_auth_enabled)
        // The saved state is not on screen yet: a tap now would be overwritten by the
        // queued refresh, which reads the pre-tap state. Enable it once that lands.
        switchAuthEnabled.isEnabled = false
        if (restarting) lockForRestart()

        scheduleRefreshUI()

        btnCopy.setOnClickListener {
            lifecycleScope.launch {
                val key = withContext(Dispatchers.IO) { configManager.readAuthConfig().apiKey }
                    ?: return@launch
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("API key", key)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().also {
                        it.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                clipboard.setPrimaryClip(clip)
                Toast.makeText(this@AuthSettingsActivity, "API key copied to clipboard", Toast.LENGTH_SHORT).show()
            }
        }

        // Queued behind saves that are still running, so the new process reads the last one.
        btnRestart.setOnClickListener {
            // Nothing may be queued behind the restart: the process would end before it runs.
            restarting = true
            lockForRestart()
            // The application context outlives this screen, which may be recreated meanwhile.
            val appContext = applicationContext
            launchAuthAction {
                // A commit that hangs or fails must not keep the user from restarting. The
                // blocking call can't be cancelled, so only the wait for it is limited.
                val commit = authScope.async(Dispatchers.IO) {
                    try {
                        commitEvents(appContext)
                    } catch (e: Throwable) {
                        // Throwable: a missing native library is an UnsatisfiedLinkError.
                        Log.w(TAG, "Restarting without committing events", e)
                    }
                }
                withTimeoutOrNull(COMMIT_TIMEOUT_MS) { commit.await() }
                restartApp(appContext)
            }
        }

        btnRegenerate.setOnClickListener {
            val generation = ++toggleGeneration
            launchAuthAction {
                // A new key also re-enables auth: the server enforces whatever key is in
                // config.toml, so the preference must agree or the dashboard loads
                // without a token after restart.
                val newKey = withContext(Dispatchers.IO) {
                    synchronized(AUTH_CONFIG_LOCK) {
                        val key = configManager.generateAndSetApiKey()
                        if (key != null) AWPreferences(this@AuthSettingsActivity).setDashboardAuthEnabled(true)
                        key
                    }
                }
                if (newKey == null) {
                    if (!isScreenGone) {
                        scheduleRefreshUI()
                        Toast.makeText(this@AuthSettingsActivity, "Failed to save API key", Toast.LENGTH_LONG).show()
                    }
                    return@launchAuthAction
                }
                if (isScreenGone) return@launchAuthAction
                // The key describes the completed save, even if a newer action is
                // queued. A later enable may reuse it without generating another key.
                tvApiKey.text = newKey
                btnCopy.visibility = View.VISIBLE
                if (generation != toggleGeneration) return@launchAuthAction
                isUpdatingSwitch = true
                switchAuthEnabled.isChecked = true
                isUpdatingSwitch = false
                showStatus(newKey)
                Toast.makeText(this@AuthSettingsActivity, "New API key generated", Toast.LENGTH_SHORT).show()
            }
        }

        switchAuthEnabled.setOnCheckedChangeListener { _: CompoundButton, isChecked: Boolean ->
            if (isUpdatingSwitch) return@setOnCheckedChangeListener
            val generation = ++toggleGeneration
            launchAuthAction {
                val savedKey: String?
                if (isChecked) {
                    val current = withContext(Dispatchers.IO) { configManager.readAuthConfig() }
                    if (!current.isEnabled) {
                        // Key generation and preference write are in one IO block so
                        // a lifecycle cancel between them cannot leave the preference
                        // at true with no key in config.toml.
                        val newKey = withContext(Dispatchers.IO) {
                            synchronized(AUTH_CONFIG_LOCK) {
                                val key = configManager.generateAndSetApiKey()
                                if (key != null) AWPreferences(this@AuthSettingsActivity).setDashboardAuthEnabled(true)
                                key
                            }
                        }
                        if (newKey == null) {
                            if (!isScreenGone) {
                                scheduleRefreshUI()
                                Toast.makeText(this@AuthSettingsActivity, "Failed to save API key", Toast.LENGTH_LONG).show()
                            }
                            return@launchAuthAction
                        }
                        if (isScreenGone) return@launchAuthAction
                        tvApiKey.text = newKey
                        savedKey = newKey
                        // Only show the toast when a write actually happened
                        Toast.makeText(this@AuthSettingsActivity, "Setting saved", Toast.LENGTH_SHORT).show()
                    } else {
                        savedKey = current.apiKey
                        withContext(Dispatchers.IO) {
                            synchronized(AUTH_CONFIG_LOCK) {
                                AWPreferences(this@AuthSettingsActivity).setDashboardAuthEnabled(true)
                            }
                        }
                    }
                    if (isScreenGone) return@launchAuthAction
                    btnCopy.visibility = View.VISIBLE
                } else {
                    // Key clear and preference write are in one IO block so a lifecycle
                    // cancel between clearApiKey() and the preference write cannot leave
                    // config.toml empty while the preference still reads true.
                    val success = withContext(Dispatchers.IO) {
                        synchronized(AUTH_CONFIG_LOCK) {
                            val cleared = configManager.clearApiKey()
                            if (cleared) AWPreferences(this@AuthSettingsActivity).setDashboardAuthEnabled(false)
                            cleared
                        }
                    }
                    if (!success) {
                        if (!isScreenGone) {
                            scheduleRefreshUI()
                            Toast.makeText(this@AuthSettingsActivity, "Failed to save API key setting", Toast.LENGTH_LONG).show()
                        }
                        return@launchAuthAction
                    }
                    if (isScreenGone) return@launchAuthAction
                    tvApiKey.text = "(none)"
                    btnCopy.visibility = View.GONE
                    savedKey = null
                    Toast.makeText(this@AuthSettingsActivity, "Setting saved", Toast.LENGTH_SHORT).show()
                }
                showStatus(savedKey)
                // Only the newest toggle owns the switch: an older save finishing late
                // must not flip it back to an intent the user has already replaced.
                if (generation == toggleGeneration && !isScreenGone) {
                    isUpdatingSwitch = true
                    switchAuthEnabled.isChecked = isChecked
                    isUpdatingSwitch = false
                }
            }
        }
    }

    private fun lockForRestart() {
        btnRestart.isEnabled = false
        btnRegenerate.isEnabled = false
        switchAuthEnabled.isEnabled = false
        tvStatus.text = "Restarting ActivityWatch…"
    }

    private fun launchAuthAction(action: suspend () -> Unit) {
        authScope.launch {
            authActionMutex.withLock { action() }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::configManager.isInitialized) {
            scheduleRefreshUI()
        }
    }

    // Queue refreshes with writes so a stale read cannot overwrite a newer action.
    private fun scheduleRefreshUI() {
        if (isScreenGone) return
        val generation = toggleGeneration
        launchAuthAction {
            val auth = withContext(Dispatchers.IO) { configManager.readAuthConfig() }
            if (isScreenGone) return@launchAuthAction
            // A queued Regenerate can supersede the initial read before the switch
            // is enabled. The state has loaded, even when its rendering is stale.
            switchAuthEnabled.isEnabled = !restarting
            if (generation == toggleGeneration) applyAuthToUI(auth)
        }
    }

    /** Says whether [savedKey] is in effect, and offers a restart when it isn't yet. */
    private fun showStatus(savedKey: String?) {
        // A refresh queued before Restart was tapped still lands afterwards.
        if (restarting) {
            tvStatus.text = "Restarting ActivityWatch…"
            return
        }
        val state = if (savedKey.isNullOrEmpty()) "disabled" else "enabled"
        val restartNeeded = RustInterface.isRestartNeededFor(savedKey)
        tvStatus.text =
            if (restartNeeded) "Authentication $state (restart app to apply)"
            else "Authentication is $state"
        groupRestart.visibility = if (restartNeeded) View.VISIBLE else View.GONE
        // A server started without a key accepts every request, so nothing fails; the
        // new key just isn't enforced yet.
        tvRestartHint.text =
            if (RustInterface.serverApiKey == null) {
                "Until ActivityWatch restarts, the server does not ask for a key, so other apps can still read your data without one. Swiping the app away does not restart it."
            } else {
                "Until ActivityWatch restarts, sync and export will fail. Swiping the app away does not restart it."
            }
    }

    private fun applyAuthToUI(auth: ConfigManager.AuthConfig) {
        // The first applied state is the saved one; from here taps are meaningful.
        switchAuthEnabled.isEnabled = !restarting
        showStatus(auth.apiKey)
        if (auth.isEnabled) {
            tvApiKey.text = auth.apiKey
            isUpdatingSwitch = true
            switchAuthEnabled.isChecked = true
            isUpdatingSwitch = false
            btnCopy.visibility = View.VISIBLE
        } else {
            tvApiKey.text = "(none — authentication disabled)"
            isUpdatingSwitch = true
            switchAuthEnabled.isChecked = false
            isUpdatingSwitch = false
            btnCopy.visibility = View.GONE
        }
    }

    companion object {
        private const val TAG = "AuthSettingsActivity"
        private const val COMMIT_TIMEOUT_MS = 5_000L

        // Set once Restart is tapped. Process scope, like the queue it guards: a recreated
        // screen (dark mode, locale or font size changes recreate it) must not offer edits
        // that the restart will drop. The process ends soon after, so it is only reset in tests.
        @Volatile
        @VisibleForTesting
        internal var restarting = false

        @VisibleForTesting
        internal var commitEvents: (Context) -> Unit = {
            MediaWatcher.saveOpenPlayback()
            RustInterface(it).commitEvents()
        }

        // One queue and one scope for the whole process: the state they protect
        // (config.toml plus the dashboard preference) is shared, and a save started by
        // a closed screen must not interleave with a save from a reopened one. Two
        // per-activity locks let a pending disable from the old screen land after the
        // new screen turned auth back on, which leaves the server running without a key.
        // Tests read it to drain the queue: it outlives each test's main looper.
        @VisibleForTesting
        internal val AUTH_ACTION_MUTEX = Mutex()
        private val AUTH_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                onBackPressedDispatcher.onBackPressed()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }
}
