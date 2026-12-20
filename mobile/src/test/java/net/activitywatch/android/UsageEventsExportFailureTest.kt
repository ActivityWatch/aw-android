package net.activitywatch.android

import android.app.Application
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Looper
import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowUsageStatsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class,
    shadows = [UsageEventsExportFailureTest.FailedUsageQuery::class])
class UsageEventsExportFailureTest {
    @Test
    fun queryFailureShowsExportErrorRatherThanEscapingDrawerAction() {
        // Attach the real activity without starting its unrelated server/JNI lifecycle.
        FailedUsageQuery.ranOnMainThread = true
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val appOps = activity.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(),
            activity.packageName, AppOpsManager.MODE_ALLOWED)
        MainActivity::class.java.getDeclaredMethod("shareUsageEventsDump").apply {
            isAccessible = true
        }.invoke(activity)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (ShadowToast.getTextOfLatestToast() == null && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(activity.getString(R.string.export_usage_events_failed), ShadowToast.getTextOfLatestToast())
        assertFalse(FailedUsageQuery.ranOnMainThread)
    }

    @Implements(UsageStatsManager::class)
    class FailedUsageQuery : ShadowUsageStatsManager() {
        companion object {
            @Volatile var ranOnMainThread = true
        }

        @Implementation
        public override fun queryEvents(beginTime: Long, endTime: Long): UsageEvents {
            ranOnMainThread = Looper.myLooper() == Looper.getMainLooper()
            throw IllegalStateException("usage service unavailable")
        }
    }
}
