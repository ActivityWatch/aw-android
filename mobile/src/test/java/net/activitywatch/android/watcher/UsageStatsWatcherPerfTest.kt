package net.activitywatch.android.watcher

import android.app.Activity
import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Process
import com.jakewharton.threetenabp.AndroidThreeTen
import net.activitywatch.android.models.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplicationPackageManager
import org.robolectric.shadows.ShadowUsageStatsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class UsageStatsWatcherPerfTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        AndroidThreeTen.init(app)
        CountingPackageManagerShadow.calls = 0
        CountingPackageManagerShadow.flags.clear()
    }

    @Test
    @Config(shadows = [CountingPackageManagerShadow::class])
    fun `isUsageAllowed checks AppOps without querying PackageManager`() {
        val appOps = app.getSystemService(AppOpsManager::class.java)
        shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            app.packageName,
            AppOpsManager.MODE_ALLOWED,
        )
        CountingPackageManagerShadow.calls = 0

        assertTrue(UsageStatsWatcher.isUsageAllowed(app))
        assertEquals("isUsageAllowed must not call PackageManager.getApplicationInfo", 0, CountingPackageManagerShadow.calls)
    }

    @Test
    fun `UsageStatsWatcher and SessionEventWatcher normalize Activity context to applicationContext`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertNotSame(app, activity)

        val usageWatcher = UsageStatsWatcher(activity)
        val sessionWatcher = SessionEventWatcher(activity)

        assertSame(app, usageWatcher.context)
        assertSame(app, sessionWatcher.context)
    }

    @Test
    @Config(shadows = [CountingPackageManagerShadow::class])
    fun `Event fromUsageEvent caches resolved labels across a batch and omits GET_META_DATA`() {
        val pkg = "org.example.reader"
        shadowOf(app.packageManager).installPackage(
            PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().apply {
                    packageName = pkg
                    nonLocalizedLabel = "Reader"
                }
            }
        )
        val usageEvent = ShadowUsageStatsManager.EventBuilder.buildEvent()
            .setPackage(pkg)
            .setClass("$pkg.MainActivity")
            .setTimeStamp(1_700_000_000_000L)
            .setEventType(UsageEvents.Event.ACTIVITY_RESUMED)
            .build()

        CountingPackageManagerShadow.calls = 0
        CountingPackageManagerShadow.flags.clear()
        val cache = HashMap<String, String>()

        val first = Event.fromUsageEvent(usageEvent, app, appLabelCache = cache)
        val second = Event.fromUsageEvent(usageEvent, app, appLabelCache = cache)

        assertEquals("Reader", first.data.getString("app"))
        assertEquals("Reader", second.data.getString("app"))
        assertEquals(1, CountingPackageManagerShadow.calls)
        assertEquals(
            listOf(PackageManager.MATCH_UNINSTALLED_PACKAGES),
            CountingPackageManagerShadow.flags,
        )
    }

    @Test
    @Config(shadows = [CountingPackageManagerShadow::class])
    fun `Event fromUsageEvent caches fallback label for missing packages`() {
        val pkg = "org.example.missing"
        val usageEvent = ShadowUsageStatsManager.EventBuilder.buildEvent()
            .setPackage(pkg)
            .setClass("$pkg.MainActivity")
            .setTimeStamp(1_700_000_000_000L)
            .setEventType(UsageEvents.Event.ACTIVITY_RESUMED)
            .build()

        CountingPackageManagerShadow.calls = 0
        CountingPackageManagerShadow.flags.clear()
        val cache = HashMap<String, String>()

        val first = Event.fromUsageEvent(usageEvent, app, appLabelCache = cache)
        val second = Event.fromUsageEvent(usageEvent, app, appLabelCache = cache)

        assertEquals("Unknown ($pkg)", first.data.getString("app"))
        assertEquals("Unknown ($pkg)", second.data.getString("app"))
        assertEquals(1, CountingPackageManagerShadow.calls)
    }

    @Test
    fun `MainActivity onResume skips overlapping import when prior resume import is active`() {
        net.activitywatch.android.AWPreferences(app).setFirstTimeRunFlag()
        net.activitywatch.android.AWPreferences(app).setDashboardAuthEnabled(false)
        val appOps = app.getSystemService(AppOpsManager::class.java)
        shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            app.packageName,
            AppOpsManager.MODE_ALLOWED,
        )

        val controller = Robolectric.buildActivity(net.activitywatch.android.MainActivity::class.java).setup()
        val activity = controller.get()
        val jobField = net.activitywatch.android.MainActivity::class.java
            .getDeclaredField("resumeImportJob")
            .apply { isAccessible = true }

        val activeJob = kotlinx.coroutines.Job()
        try {
            jobField.set(activity, activeJob)
            controller.pause().resume()
            assertSame(
                "onResume must keep the active import job instead of launching an overlapping one",
                activeJob,
                jobField.get(activity),
            )
        } finally {
            activeJob.cancel()
        }
    }

    @Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    class CountingPackageManagerShadow : ShadowApplicationPackageManager() {
        companion object {
            var calls = 0
            val flags = mutableListOf<Int>()
        }

        @Implementation
        public override fun getApplicationInfo(packageName: String, flags: Int): ApplicationInfo {
            calls++
            Companion.flags += flags
            return super.getApplicationInfo(packageName, flags)
        }
    }
}
