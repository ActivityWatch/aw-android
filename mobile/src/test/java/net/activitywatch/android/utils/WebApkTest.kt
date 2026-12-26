package net.activitywatch.android.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class WebApkTest {
    private val chrome = "com.android.chrome"
    private val webApk = "org.chromium.webapk.a0123456789abcdef_v2"
    private val webApkActivity = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity"

    @Test
    fun webAppActivityIsAttributedToTheWebApk() {
        assertEquals(webApk, attributedPackage(chrome, webApkActivity) { webApk })
    }

    @Test
    fun webAppActivityWithoutAKnownWebApkStaysWithTheBrowser() {
        // Before API 29, or if the getter becomes unavailable.
        assertEquals(chrome, attributedPackage(chrome, webApkActivity) { null })
        // A home screen shortcut runs in the browser's own task.
        assertEquals(chrome, attributedPackage(chrome, webApkActivity) { chrome })
    }

    @Test
    fun otherActivitiesKeepTheirOwnPackage() {
        assertEquals(
            chrome,
            attributedPackage(chrome, "org.chromium.chrome.browser.ChromeTabbedActivity") { chrome },
        )
        // A custom tab, or another app's activity, inside the web app's task.
        assertEquals(
            chrome,
            attributedPackage(chrome, "org.chromium.chrome.browser.customtabs.CustomTabActivity") { webApk },
        )
        assertEquals("com.example.share", attributedPackage("com.example.share", "com.example.share.Main") { webApk })
    }
}
