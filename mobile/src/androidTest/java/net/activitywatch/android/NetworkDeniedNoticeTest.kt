package net.activitywatch.android

import android.content.Context
import android.os.ParcelFileDescriptor
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.activitywatch.android.fragments.WebUIFragment
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/** GrapheneOS with the Network permission off: no dashboard, but the reason for it. */
@RunWith(AndroidJUnit4::class)
class NetworkDeniedNoticeTest {
    @Test
    fun saysWhyThereIsNoDashboardUntilSocketsAreAllowed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val packageName = context.packageName
        val preferences = context.getSharedPreferences(AWPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val wasFirstRun = preferences.getBoolean("isFirstTime", true)
        val hadRequestedPermission = preferences.getBoolean("hasRequestedNotificationPermission", false)
        val originalUsageMode = Regex("GET_USAGE_STATS: (\\w+)")
            .find(shell("appops get $packageName GET_USAGE_STATS"))?.groupValues?.get(1) ?: "default"
        val realCheck = isNetworkDenied
        try {
            shell("appops set $packageName GET_USAGE_STATS allow")
            preferences.edit().putBoolean("isFirstTime", false)
                .putBoolean("hasRequestedNotificationPermission", true).commit()
            // Nothing listens there: every load fails, as it does without a server.
            val url = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}/"
            isNetworkDenied = { false }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var first: MainActivity
                fun noticeVisibility(): Int {
                    var visibility = -1
                    scenario.onActivity { visibility = it.findViewById<View>(R.id.networkDeniedNotice).visibility }
                    return visibility
                }
                scenario.onActivity { activity ->
                    first = activity
                    activity.supportFragmentManager.beginTransaction()
                        .replace(R.id.fragment_container, WebUIFragment.newInstance(url))
                        .commitNow()
                }
                // A server that is only slow to start must not be blamed on the permission.
                Thread.sleep(2000)
                assertEquals(View.GONE, noticeVisibility())

                isNetworkDenied = { true }
                await { noticeVisibility() == View.VISIBLE }

                isNetworkDenied = { false }
                await {
                    var startedOver = false
                    scenario.onActivity { startedOver = it !== first }
                    startedOver && noticeVisibility() == View.GONE
                }
            }
        } finally {
            isNetworkDenied = realCheck
            preferences.edit().putBoolean("isFirstTime", wasFirstRun)
                .putBoolean("hasRequestedNotificationPermission", hadRequestedPermission).commit()
            shell("appops set $packageName GET_USAGE_STATS $originalUsageMode")
        }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        throw AssertionError("Timed out")
    }
}
