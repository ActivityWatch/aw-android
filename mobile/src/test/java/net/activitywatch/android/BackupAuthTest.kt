package net.activitywatch.android

import android.app.Application
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BackupAuthTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val config get() = File(context.filesDir, "config.toml")

    @Before
    fun reset() {
        config.delete()
        AWPreferences(context).setDashboardAuthEnabled(true)
    }

    @Test
    fun backupRulesExcludeTheApiKeyAndItsAtomicWriteTemporary() {
        for (resource in listOf(R.xml.backup_rules, R.xml.data_extraction_rules)) {
            val parser = context.resources.getXml(resource)
            val sections = if (resource == R.xml.backup_rules) {
                listOf("full-backup-content")
            } else {
                listOf("cloud-backup", "device-transfer")
            }
            val excludes = sections.associateWith { mutableListOf<String>() }
            var section: String? = null
            parser.use {
                while (it.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (it.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) {
                        if (it.name in sections) section = it.name
                        if (it.name == "exclude" && it.getAttributeValue(null, "domain") == "file") {
                            excludes[section]?.add(it.getAttributeValue(null, "path"))
                        }
                    } else if (it.eventType == org.xmlpull.v1.XmlPullParser.END_TAG && it.name == section) {
                        section = null
                    }
                }
            }
            for ((name, paths) in excludes) {
                for (path in listOf("device_id", "config.toml", "config.toml.tmp")) {
                    assertEquals("$name must exclude $path exactly once", 1, paths.count { it == path })
                }
            }
        }
    }

    @Test
    fun absentConfigRegeneratesAKeyWhenRestoredAuthIsEnabled() {
        assertTrue(ensureDashboardApiKey(context).isNotBlank())
        assertEquals(ensureDashboardApiKey(context), ConfigManager(context).readAuthConfig().apiKey)
    }

    @Test
    fun explicitlyDisabledAuthStaysDisabledWithoutConfig() {
        AWPreferences(context).setDashboardAuthEnabled(false)
        assertEquals("", ensureDashboardApiKey(context))
        assertFalse(config.exists())
    }
}
