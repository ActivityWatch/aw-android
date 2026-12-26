package net.activitywatch.android.watcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityPermissionMatchTest {
    @Test
    fun `matches only exact package and rejects side-by-side research or debug variants`() {
        val standardPkg = "net.activitywatch.android"

        assertTrue(
            isOwnAccessibilityService(
                servicePackageName = "net.activitywatch.android",
                serviceId = "net.activitywatch.android/.watcher.WebWatcher",
                appPackageName = standardPkg,
            )
        )
        assertTrue(
            isOwnAccessibilityService(
                servicePackageName = null,
                serviceId = "net.activitywatch.android/net.activitywatch.android.watcher.WebWatcher",
                appPackageName = standardPkg,
            )
        )
        assertFalse(
            isOwnAccessibilityService(
                servicePackageName = "net.activitywatch.android.research",
                serviceId = "net.activitywatch.android.research/net.activitywatch.android.watcher.WebWatcher",
                appPackageName = standardPkg,
            )
        )
        assertFalse(
            isOwnAccessibilityService(
                servicePackageName = null,
                serviceId = "net.activitywatch.android.debug/.watcher.WebWatcher",
                appPackageName = standardPkg,
            )
        )
    }
}
