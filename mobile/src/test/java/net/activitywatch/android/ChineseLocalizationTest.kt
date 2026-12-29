package net.activitywatch.android

import android.app.Application
import android.content.res.Configuration
import android.widget.Button
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN")
class ChineseLocalizationTest {
    @After
    fun drainAuthActions() {
        awaitMain { !AuthSettingsActivity.AUTH_ACTION_MUTEX.isLocked }
    }

    private fun awaitMain(condition: () -> Boolean) {
        ShadowLooper.idleMainLooper()
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for UI update" }
            Thread.sleep(10)
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun resourcesResolveSimplifiedChineseStrings() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals("首页", context.getString(R.string.nav_home))
        assertEquals("活动", context.getString(R.string.nav_activity))
        assertEquals("原始数据", context.getString(R.string.nav_raw_data))
        assertEquals("正在后台运行", context.getString(R.string.background_notification_text))
        assertEquals("已达成目标！", context.getString(R.string.notify_title_goal_reached))
    }

    @Test
    fun syncStatusStringsFormatInSimplifiedChinese() {
        val context = RuntimeEnvironment.getApplication()
        val strings = SyncStatusStrings.from(context)
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val neverText = formatSyncStatus(null, dateFormat, isPushOnlyDevice = true, strings = strings)
        assertTrue(neverText.startsWith("上次同步：从未"))
        assertTrue(neverText.contains("此设备当前仅推送数据"))

        val reportText = formatSyncStatus(
            SyncStatus(
                completedAt = 1_788_226_200_000L,
                success = true,
                hasReport = true,
                eventsPulled = 0,
                eventsPushed = 12,
                peersImported = 1,
                peersSkipped = 2,
            ),
            dateFormat,
            strings = strings,
        )
        assertTrue(reportText.contains("上次同步成功于 2026-09-01 01:30"))
        assertTrue(reportText.contains("已拉取 0，已推送 12"))
        assertTrue(reportText.contains("已导入 1/3 台设备，跳过 2 台"))

        assertEquals(
            "下次同步：同步已关闭",
            formatNextSyncStatus(enabled = false, lastStatus = null, dateFormat = dateFormat, strings = strings),
        )
    }

    @Test
    fun authSettingsActivityRendersSimplifiedChinese() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        File(context.filesDir, "config.toml").delete()
        AWPreferences(context).setDashboardAuthEnabled(false)

        val controller = Robolectric.buildActivity(AuthSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            awaitMain {
                activity.findViewById<TextView>(R.id.tv_status).text.toString() == "认证已停用"
            }
            assertEquals("（无——认证已停用）", activity.findViewById<TextView>(R.id.tv_api_key).text.toString())
            val helpText = activity.findViewById<TextView>(R.id.tv_help).text.toString()
            assertTrue(helpText.contains("启用后，ActivityWatch 客户端"))
            assertTrue(helpText.contains("http://localhost:${ServerPort.value}/?token=YOUR_KEY"))
            assertEquals("复制密钥", activity.findViewById<Button>(R.id.btn_copy_key).text.toString())
            assertEquals("重新生成密钥", activity.findViewById<Button>(R.id.btn_regenerate_key).text.toString())

            activity.findViewById<Button>(R.id.btn_regenerate_key).performClick()
            awaitMain {
                activity.findViewById<TextView>(R.id.tv_status).text.toString() == "认证已启用（重启应用后生效）"
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun authHelpUrlKeepsAsciiDigitsInNonAsciiDigitLocales() {
        val base = RuntimeEnvironment.getApplication()
        val config = Configuration(base.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("ar-EG"))
        }
        val arabicContext = base.createConfigurationContext(config)

        val helpText = arabicContext.getString(R.string.auth_help_text_format, ServerPort.value.toString())
        assertTrue(helpText.contains("http://localhost:${ServerPort.value}/?token=YOUR_KEY"))
    }
}
