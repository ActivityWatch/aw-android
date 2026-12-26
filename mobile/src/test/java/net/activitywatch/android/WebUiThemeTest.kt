package net.activitywatch.android

import androidx.appcompat.app.AppCompatDelegate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebUiThemeTest {
    @Test
    fun forcedDarkIsDarkRegardlessOfSystem() {
        assertTrue(webUiSchemeIsDark("dark", prefersDark = false, darkStylesheetPresent = false))
        assertTrue(webUiSchemeIsDark("DARK", prefersDark = false, darkStylesheetPresent = false))
    }

    @Test
    fun forcedLightIsLightEvenIfSystemAndStylesheetAreDark() {
        assertFalse(webUiSchemeIsDark("light", prefersDark = true, darkStylesheetPresent = true))
    }

    @Test
    fun autoFollowsStylesheetOrSystemPreference() {
        assertTrue(webUiSchemeIsDark("auto", prefersDark = true, darkStylesheetPresent = false))
        assertTrue(webUiSchemeIsDark("auto", prefersDark = false, darkStylesheetPresent = true))
        assertFalse(webUiSchemeIsDark("auto", prefersDark = false, darkStylesheetPresent = false))
        assertTrue(webUiSchemeIsDark(null, prefersDark = true, darkStylesheetPresent = false))
    }

    @Test
    fun themeHookReportsResolvedSchemeAndWatchesStorage() {
        val executableLines = ANDROID_THEME_HOOK_JS
            .lineSequence()
            .map { it.trim() }
            .filterNot { it.startsWith("//") }
            .joinToString("\n")
        assertTrue(executableLines.contains("Android.reportColorScheme"))
        assertTrue(executableLines.contains("Android.reportThemeSetting"))
        assertTrue(executableLines.contains("localStorage.getItem('theme')"))
        assertTrue(executableLines.contains("prefers-color-scheme: dark"))
        assertTrue(executableLines.contains("dark.css"))
        assertTrue(executableLines.contains("Storage.prototype.setItem = function"))
        assertTrue(executableLines.contains("origSetItem.call(this, k, v)"))
        assertTrue(executableLines.contains("this === window.localStorage && k === 'theme'"))
        assertFalse(executableLines.contains("localStorage.setItem ="))
    }

    @Test
    fun normalizeWebUiThemeKeepsOnlyAppearanceValues() {
        assertEquals("dark", normalizeWebUiTheme("dark"))
        assertEquals("light", normalizeWebUiTheme("LIGHT"))
        assertEquals("auto", normalizeWebUiTheme("auto"))
        assertEquals("auto", normalizeWebUiTheme(null))
        assertEquals("auto", normalizeWebUiTheme("system"))
    }

    @Test
    fun nightModeForWebUiThemeMapsSettingToAppCompatModes() {
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, nightModeForWebUiTheme("dark"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, nightModeForWebUiTheme("light"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, nightModeForWebUiTheme("auto"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, nightModeForWebUiTheme(null))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, nightModeForWebUiTheme("unknown"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, nightModeForWebUiTheme("DARK"))
    }

    @Test
    fun themeHookUsesTerminalEventsRatherThanDocumentReadiness() {
        // Actual pending/early-error behavior is exercised by RootlessThemeHookTest
        // in a WebView. A complete document does not imply a dynamic link settled.
        assertFalse(ANDROID_THEME_HOOK_JS.contains("__awPresentAtHookInstall"))
        assertTrue(ANDROID_THEME_STYLESHEET_RECORDER_JS.contains("document.addEventListener('error', terminal, true)"))
        assertTrue(ANDROID_THEME_STYLESHEET_RECORDER_JS.contains("document.addEventListener('load', terminal, true)"))
    }

    @Test
    fun themeHookExposesItsSettleStateToTheNativeFailsafe() {
        assertTrue(ANDROID_THEME_HOOK_JS.contains("__awAndroidThemeState"))
        assertTrue(ANDROID_THEME_HOOK_JS.contains("no-bridge"))
        // A document without aw-webui's mount point is not a dashboard and must
        // not keep the failsafe waiting.
        assertTrue(ANDROID_THEME_HOOK_JS.contains("not-dashboard"))
        assertTrue(ANDROID_THEME_HOOK_JS.contains("getElementById('app')"))
        assertTrue(ANDROID_THEME_HOOK_JS.contains("'pending'"))
    }

    @Test
    fun themeHookObservesADocumentWithoutARootElement() {
        // onPageFinished can run this hook in a document that has not parsed its
        // root element yet. Observing a null documentElement threw and aborted
        // the hook, so that document could never report settlement and the
        // WebView stayed hidden (observed as a DashboardThemePaintTest timeout).
        assertTrue(ANDROID_THEME_HOOK_JS.contains("document.documentElement || document"))
    }

    @Test
    fun initialWebViewBackgroundResFollowsSystemNightMode() {
        val dark = android.content.res.Configuration().apply {
            uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        val light = android.content.res.Configuration().apply {
            uiMode = android.content.res.Configuration.UI_MODE_NIGHT_NO
        }
        assertEquals(R.color.chrome_dark, initialWebViewBackgroundRes(dark))
        assertEquals(R.color.chrome_light, initialWebViewBackgroundRes(light))
    }

    @Test
    fun systemNightModeReadsUiModeMask() {
        val dark = android.content.res.Configuration().apply {
            uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        val light = android.content.res.Configuration().apply {
            uiMode = android.content.res.Configuration.UI_MODE_NIGHT_NO
        }
        assertTrue(isSystemNightMode(dark))
        assertFalse(isSystemNightMode(light))
        assertEquals(
            android.content.res.Configuration.UI_MODE_NIGHT_YES,
            dark.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK,
        )
    }
}
