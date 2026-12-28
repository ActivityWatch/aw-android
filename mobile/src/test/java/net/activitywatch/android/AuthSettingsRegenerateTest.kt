package net.activitywatch.android

import android.app.Application
import android.os.Process
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowProcess
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Regenerating a key must re-enable auth everywhere, not only in config.toml. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AuthSettingsRegenerateTest {
    // The settings screen opens from a running app, whose server read its key at start.
    @Before
    fun startServerWithAnotherKey() {
        RustInterface.serverApiKey = "key-the-server-started-with"
        RustInterface.serverStarted = true
    }

    @After
    fun stopServer() {
        AuthSettingsActivity.restarting = false
        RustInterface.serverApiKey = null
        RustInterface.serverStarted = false
    }

    // Auth actions run on a process-lifetime scope and resume on the main looper, which
    // Robolectric resets between tests. A test that returns while an action is still
    // finishing (it observed the IO write, not the main-thread tail) would drop that
    // continuation and leave the shared mutex held, so every later test in the same
    // sandbox times out waiting for it. Drain the queue before the looper is reset.
    @After
    fun drainAuthActions() {
        BlockingConfigManager.release.countDown()
        BlockingConfigManager.clearRelease.countDown()
        BlockingConfigManager.readRelease.countDown()
        awaitMain { !AuthSettingsActivity.AUTH_ACTION_MUTEX.isLocked }
    }

    @Test
    fun regenerateWhileDisabledReenablesDashboardAuth() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        File(context.filesDir, "config.toml").delete()
        AWPreferences(context).setDashboardAuthEnabled(false)

        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val apiKeyView = activity.findViewById<TextView>(R.id.tv_api_key)
            activity.findViewById<Button>(R.id.btn_regenerate_key).performClick()
            awaitMain {
                activity.findViewById<TextView>(R.id.tv_status).text.toString() ==
                    "Authentication enabled (restart app to apply)"
            }
            assertTrue(apiKeyView.text.toString().matches(GENERATED_KEY))

            val configuredKey = ConfigManager(context).readAuthConfig().apiKey
            assertNotNull("regenerate must write a key to config.toml", configuredKey)
            assertTrue(
                "regenerate must turn the dashboard auth preference back on",
                AWPreferences(context).isDashboardAuthEnabled(),
            )
            // The dashboard must load with the key the server will enforce.
            assertEquals(configuredKey, ensureDashboardApiKey(context))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun restartIsOfferedUntilTheServerUsesTheSavedKey() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        RustInterface.serverApiKey = ConfigManager(context).generateAndSetApiKey()
        AWPreferences(context).setDashboardAuthEnabled(true)

        assertEquals("Authentication is enabled" to View.GONE, openScreen())

        // The saved key changes, the server keeps the old one, and the screen is reopened.
        val newKey = ConfigManager(context).generateAndSetApiKey()
        assertEquals("Authentication enabled (restart app to apply)" to View.VISIBLE, openScreen())
        assertTrue(ConfigManager(context).clearApiKey())
        assertEquals("Authentication disabled (restart app to apply)" to View.VISIBLE, openScreen())

        // After the restart.
        RustInterface.serverApiKey = null
        assertEquals("Authentication is disabled" to View.GONE, openScreen())
        assertTrue(ConfigManager(context).setApiKey(newKey))
        RustInterface.serverApiKey = newKey
        assertEquals("Authentication is enabled" to View.GONE, openScreen())

        // Without a server there is nothing to restart: it reads the saved key when it starts.
        RustInterface.serverApiKey = null
        RustInterface.serverStarted = false
        assertEquals("Authentication is enabled" to View.GONE, openScreen())

        // An empty key is no key: the server enforces nothing either way.
        RustInterface.serverStarted = true
        assertTrue(ConfigManager(context).clearApiKey())
        RustInterface.serverApiKey = ""
        assertEquals("Authentication is disabled" to View.GONE, openScreen())
    }

    @Test
    fun restartButtonEndsTheProcessAndOpensTheDashboard() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val commitEvents = AuthSettingsActivity.commitEvents
        val committing = CountDownLatch(1)
        val finishCommit = CountDownLatch(1)
        AuthSettingsActivity.commitEvents = {
            committing.countDown()
            finishCommit.await(4, TimeUnit.SECONDS)
        }
        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            controller.get().findViewById<Button>(R.id.btn_restart_app).performClick()
            awaitMain { committing.count == 0L }
            // A refresh queued behind the restart must not make the screen editable again.
            controller.pause().resume()
            ShadowLooper.idleMainLooper()
            assertEquals(
                "Restarting ActivityWatch…",
                controller.get().findViewById<TextView>(R.id.tv_status).text.toString(),
            )
            for (id in listOf(R.id.btn_regenerate_key, R.id.switch_auth_enabled, R.id.btn_restart_app)) {
                assertFalse(
                    "a change made now would be lost when the process ends",
                    controller.get().findViewById<View>(id).isEnabled,
                )
            }
            assertFalse(
                "events that are not committed yet are lost when the process ends",
                ShadowProcess.wasKilled(Process.myPid()),
            )
            finishCommit.countDown()
            awaitMain { ShadowProcess.wasKilled(Process.myPid()) }
            val started = shadowOf(context).nextStartedActivity
            assertEquals(MainActivity::class.java.name, started.component?.className)
        } finally {
            controller.pause().stop().destroy()
            finishCommit.countDown()
            AuthSettingsActivity.commitEvents = commitEvents
            ShadowProcess.clearKilledProcesses()
        }
    }

    @Test
    fun recreatedScreenStaysLockedWhileTheRestartRuns() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val commitEvents = AuthSettingsActivity.commitEvents
        val committing = CountDownLatch(1)
        val finishCommit = CountDownLatch(1)
        AuthSettingsActivity.commitEvents = {
            committing.countDown()
            finishCommit.await(4, TimeUnit.SECONDS)
        }
        val first = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        var second: org.robolectric.android.controller.ActivityController<AuthSettingsActivity>? = null
        try {
            first.get().findViewById<Button>(R.id.btn_restart_app).performClick()
            awaitMain { committing.count == 0L }
            // What a dark-mode or locale change does during the commit wait.
            first.pause().stop().destroy()
            second = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
            ShadowLooper.idleMainLooper()
            val screen = second.get()
            for (id in listOf(R.id.btn_regenerate_key, R.id.switch_auth_enabled, R.id.btn_restart_app)) {
                assertFalse(
                    "a change made now would be lost when the process ends",
                    screen.findViewById<View>(id).isEnabled,
                )
            }
            assertEquals("Restarting ActivityWatch…", screen.findViewById<TextView>(R.id.tv_status).text.toString())
            finishCommit.countDown()
            awaitMain { ShadowProcess.wasKilled(Process.myPid()) }
            // Started from the application context, not the destroyed first screen.
            assertEquals(MainActivity::class.java.name, shadowOf(context).nextStartedActivity.component?.className)
        } finally {
            finishCommit.countDown()
            second?.pause()?.stop()?.destroy()
            AuthSettingsActivity.commitEvents = commitEvents
            ShadowProcess.clearKilledProcesses()
        }
    }

    @Test
    fun turningAuthOnForAServerWithoutAKeyDoesNotSayThatSyncFails() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        RustInterface.serverApiKey = null
        ConfigManager(context).generateAndSetApiKey()
        AWPreferences(context).setDashboardAuthEnabled(true)
        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val status = activity.findViewById<TextView>(R.id.tv_status)
            awaitMain { status.text.toString().startsWith("Authentication") }
            val hint = activity.findViewById<TextView>(R.id.tv_restart_hint).text.toString()
            assertTrue(hint, hint.contains("without one"))
            assertFalse(hint, hint.contains("will fail"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    /** The status line and the visibility of the restart button once the saved state shows. */
    private fun openScreen(): Pair<String, Int> {
        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val status = activity.findViewById<TextView>(R.id.tv_status)
            awaitMain { status.text.toString().startsWith("Authentication") }
            return status.text.toString() to activity.findViewById<View>(R.id.group_restart).visibility
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun ensureDashboardApiKeyReturnsExistingConfigKeyEvenIfPrefIsOutOfSync() {
        val context = RuntimeEnvironment.getApplication()
        val key = ConfigManager(context).generateAndSetApiKey()!!
        // Simulate a crash between writing config.toml and persisting dashboardAuthEnabled = true.
        AWPreferences(context).setDashboardAuthEnabled(false)

        // aw-server enforces the key in config.toml, so the dashboard must still send it.
        assertEquals(key, ensureDashboardApiKey(context))

        // Once the key is actually cleared, disabled auth stays disabled without regenerating.
        assertTrue(ConfigManager(context).clearApiKey())
        assertEquals("", ensureDashboardApiKey(context))
    }

    @Test
    @Config(
        shadows = [BlockingConfigManager::class],
        instrumentedPackages = ["net.activitywatch.android.ConfigManager"],
    )
    fun disablingDuringRegenerationWaitsForSaveAndStaysDisabled() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        ConfigManager(context).generateAndSetApiKey()
        AWPreferences(context).setDashboardAuthEnabled(true)
        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val authSwitch = activity.findViewById<SwitchCompat>(R.id.switch_auth_enabled)
            awaitMain { authSwitch.isChecked }
            BlockingConfigManager.started = CountDownLatch(1)
            BlockingConfigManager.release = CountDownLatch(1)
            BlockingConfigManager.cleared = CountDownLatch(1)
            BlockingConfigManager.clearRelease = CountDownLatch(1)
            activity.findViewById<Button>(R.id.btn_regenerate_key).performClick()
            // Poll while yielding to the looper: a blocking await on the main thread
            // deadlocks when a queued refresh still holds the action mutex.
            awaitMain { BlockingConfigManager.started.count == 0L }
            authSwitch.isChecked = false
            ShadowLooper.idleMainLooper()
            assertFalse(
                "disable must not clear the key while regeneration is still saving",
                BlockingConfigManager.cleared.await(200, TimeUnit.MILLISECONDS),
            )
            BlockingConfigManager.release.countDown()
            awaitMain { BlockingConfigManager.cleared.count == 0L }
            assertFalse(
                "regeneration must not restore On while a newer Off is still saving",
                authSwitch.isChecked,
            )
            BlockingConfigManager.clearRelease.countDown()
            awaitMain {
                activity.findViewById<TextView>(R.id.tv_status).text.toString() ==
                    "Authentication disabled (restart app to apply)"
            }
            assertFalse(authSwitch.isChecked)
            assertFalse(AWPreferences(context).isDashboardAuthEnabled())
            assertFalse(ConfigManager(context).readAuthConfig().isEnabled)
            assertEquals("", ensureDashboardApiKey(context))
        } finally {
            BlockingConfigManager.release.countDown()
            BlockingConfigManager.clearRelease.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Implements(ConfigManager::class, isInAndroidSdk = false)
    class BlockingConfigManager {
        @RealObject
        private lateinit var real: ConfigManager

        @Implementation
        fun generateAndSetApiKey(): String? {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "test did not release regeneration" }
            return Shadow.directlyOn(real, ConfigManager::class.java, "generateAndSetApiKey")
        }

        @Implementation
        fun readAuthConfig(): ConfigManager.AuthConfig {
            readStarted.countDown()
            check(readRelease.await(5, TimeUnit.SECONDS)) { "test did not release the read" }
            return Shadow.directlyOn(real, ConfigManager::class.java, "readAuthConfig")
        }

        @Implementation
        fun clearApiKey(): Boolean {
            cleared.countDown()
            check(clearRelease.await(5, TimeUnit.SECONDS)) { "test did not release the clear" }
            return Shadow.directlyOn(real, ConfigManager::class.java, "clearApiKey")
        }

        companion object {
            var started = CountDownLatch(0)
            var release = CountDownLatch(0)
            var cleared = CountDownLatch(0)
            var clearRelease = CountDownLatch(0)
            var readStarted = CountDownLatch(0)
            var readRelease = CountDownLatch(0)
        }
    }


    @Test
    @Config(
        shadows = [BlockingConfigManager::class],
        instrumentedPackages = ["net.activitywatch.android.ConfigManager"],
    )
    fun pendingDisableSurvivesBackWhileRegenerationSaves() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        ConfigManager(context).generateAndSetApiKey()
        AWPreferences(context).setDashboardAuthEnabled(true)
        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val authSwitch = activity.findViewById<SwitchCompat>(R.id.switch_auth_enabled)
            awaitMain { authSwitch.isChecked }
            BlockingConfigManager.started = CountDownLatch(1)
            BlockingConfigManager.release = CountDownLatch(1)
            BlockingConfigManager.cleared = CountDownLatch(1)
            activity.findViewById<Button>(R.id.btn_regenerate_key).performClick()
            awaitMain { BlockingConfigManager.started.count == 0L }
            authSwitch.isChecked = false
            ShadowLooper.idleMainLooper()
            // Back while the disable is still queued behind the regeneration.
            controller.pause().stop().destroy()
            BlockingConfigManager.release.countDown()
            awaitMain { !AWPreferences(context).isDashboardAuthEnabled() }
            assertFalse(
                "a disable the user asked for must not be dropped by Back",
                ConfigManager(context).readAuthConfig().isEnabled,
            )
            assertEquals("", ensureDashboardApiKey(context))
        } finally {
            BlockingConfigManager.release.countDown()
            BlockingConfigManager.clearRelease.countDown()
        }
    }

    @Test
    @Config(
        shadows = [BlockingConfigManager::class],
        instrumentedPackages = ["net.activitywatch.android.ConfigManager"],
    )
    fun olderSaveDoesNotResetTheSwitch() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        File(context.filesDir, "config.toml").delete()
        AWPreferences(context).setDashboardAuthEnabled(false)
        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val authSwitch = activity.findViewById<SwitchCompat>(R.id.switch_auth_enabled)
            awaitMain { !authSwitch.isChecked }
            BlockingConfigManager.started = CountDownLatch(1)
            BlockingConfigManager.release = CountDownLatch(1)
            BlockingConfigManager.cleared = CountDownLatch(1)
            BlockingConfigManager.clearRelease = CountDownLatch(1)
            authSwitch.isChecked = true
            awaitMain { BlockingConfigManager.started.count == 0L }
            // Off arrives while On is still saving: the older save must not flip the
            // switch back to On when it finishes.
            authSwitch.isChecked = false
            ShadowLooper.idleMainLooper()
            BlockingConfigManager.release.countDown()
            awaitMain { BlockingConfigManager.cleared.count == 0L }
            ShadowLooper.idleMainLooper()
            assertFalse(
                "an older save must not restore an intent the user already replaced",
                authSwitch.isChecked,
            )
            BlockingConfigManager.clearRelease.countDown()
            awaitMain { !AWPreferences(context).isDashboardAuthEnabled() }
            assertEquals("", ensureDashboardApiKey(context))
        } finally {
            BlockingConfigManager.release.countDown()
            BlockingConfigManager.clearRelease.countDown()
            controller.pause().stop().destroy()
        }
    }


    @Test
    @Config(
        shadows = [BlockingConfigManager::class],
        instrumentedPackages = ["net.activitywatch.android.ConfigManager"],
    )
    fun saveFromClosedScreenBlocksReopenedScreen() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        ConfigManager(context).generateAndSetApiKey()
        AWPreferences(context).setDashboardAuthEnabled(true)
        val first = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        BlockingConfigManager.started = CountDownLatch(1)
        BlockingConfigManager.release = CountDownLatch(1)
        BlockingConfigManager.cleared = CountDownLatch(1)
        BlockingConfigManager.clearRelease = CountDownLatch(1)
        try {
            val firstActivity = first.get()
            val firstSwitch = firstActivity.findViewById<SwitchCompat>(R.id.switch_auth_enabled)
            awaitMain { firstSwitch.isChecked }
            firstSwitch.isChecked = false
            awaitMain { BlockingConfigManager.cleared.count == 0L }
            first.pause().stop().destroy()

            // Reopening settings must not start a second, independent queue: the pending
            // disable from the closed screen has to finish before this screen's save.
            val second = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
            try {
                val secondActivity = second.get()
                val secondSwitch = secondActivity.findViewById<SwitchCompat>(R.id.switch_auth_enabled)
                // Its saved state is not loaded yet, so a tap now would be overwritten by
                // the refresh still queued behind the closed screen's save.
                assertFalse(
                    "the switch must not accept taps before the saved state loads",
                    secondSwitch.isEnabled,
                )
                secondActivity.findViewById<Button>(R.id.btn_regenerate_key).performClick()
                ShadowLooper.idleMainLooper()
                assertEquals(
                    "a save from a closed screen must finish before the reopened screen writes",
                    1L,
                    BlockingConfigManager.started.count,
                )
                BlockingConfigManager.clearRelease.countDown()
                awaitMain { secondSwitch.isEnabled }
                awaitMain { BlockingConfigManager.started.count == 0L }
                BlockingConfigManager.release.countDown()
                awaitMain {
                    secondActivity.findViewById<TextView>(R.id.tv_status).text.toString() ==
                        "Authentication enabled (restart app to apply)"
                }
                assertTrue(AWPreferences(context).isDashboardAuthEnabled())
                assertNotNull(ConfigManager(context).readAuthConfig().apiKey)
            } finally {
                second.pause().stop().destroy()
            }
        } finally {
            BlockingConfigManager.release.countDown()
            BlockingConfigManager.clearRelease.countDown()
        }
    }


    @Test
    @Config(
        shadows = [BlockingConfigManager::class],
        instrumentedPackages = ["net.activitywatch.android.ConfigManager"],
    )
    fun regenerationStillDisplaysKeyWhenANewerEnableIsQueued() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        ConfigManager(context).generateAndSetApiKey()
        AWPreferences(context).setDashboardAuthEnabled(true)
        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val authSwitch = activity.findViewById<SwitchCompat>(R.id.switch_auth_enabled)
            awaitMain { authSwitch.isChecked && !AuthSettingsActivity.AUTH_ACTION_MUTEX.isLocked }
            BlockingConfigManager.cleared = CountDownLatch(1)
            BlockingConfigManager.clearRelease = CountDownLatch(1)
            authSwitch.isChecked = false
            awaitMain { BlockingConfigManager.cleared.count == 0L }
            activity.findViewById<Button>(R.id.btn_regenerate_key).performClick()
            authSwitch.isChecked = true
            BlockingConfigManager.clearRelease.countDown()
            awaitMain { !AuthSettingsActivity.AUTH_ACTION_MUTEX.isLocked }
            assertTrue(authSwitch.isChecked)
            assertEquals(
                ConfigManager(context).readAuthConfig().apiKey,
                activity.findViewById<TextView>(R.id.tv_api_key).text.toString(),
            )
        } finally {
            BlockingConfigManager.clearRelease.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(
        shadows = [BlockingConfigManager::class],
        instrumentedPackages = ["net.activitywatch.android.ConfigManager"],
    )
    fun resumedRefreshDoesNotResetANewerDisable() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        ConfigManager(context).generateAndSetApiKey()
        AWPreferences(context).setDashboardAuthEnabled(true)
        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val authSwitch = controller.get().findViewById<SwitchCompat>(R.id.switch_auth_enabled)
            awaitMain { authSwitch.isChecked && !AuthSettingsActivity.AUTH_ACTION_MUTEX.isLocked }
            controller.pause()
            BlockingConfigManager.readStarted = CountDownLatch(1)
            BlockingConfigManager.readRelease = CountDownLatch(1)
            BlockingConfigManager.cleared = CountDownLatch(1)
            BlockingConfigManager.clearRelease = CountDownLatch(1)
            controller.resume()
            awaitMain { BlockingConfigManager.readStarted.count == 0L }
            authSwitch.isChecked = false
            BlockingConfigManager.readRelease.countDown()
            awaitMain { BlockingConfigManager.cleared.count == 0L }
            assertFalse("a refresh must not replace a newer Off choice", authSwitch.isChecked)
            BlockingConfigManager.clearRelease.countDown()
            awaitMain { !AuthSettingsActivity.AUTH_ACTION_MUTEX.isLocked }
            assertFalse(authSwitch.isChecked)
            assertFalse(AWPreferences(context).isDashboardAuthEnabled())
        } finally {
            BlockingConfigManager.readRelease.countDown()
            BlockingConfigManager.clearRelease.countDown()
            controller.pause().stop().destroy()
        }
    }

    private fun awaitMain(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for UI update" }
            Thread.sleep(10)
            ShadowLooper.idleMainLooper()
        }
    }

    private companion object {
        val GENERATED_KEY = Regex("[0-9a-f]{32}")
    }
}
