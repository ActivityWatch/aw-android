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
import java.io.IOException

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
    fun backupRulesExcludeTheWebViewProfileFromEveryTransport() {
        for (resource in listOf(R.xml.backup_rules, R.xml.data_extraction_rules)) {
            val sections = if (resource == R.xml.backup_rules) {
                setOf("full-backup-content")
            } else {
                setOf("cloud-backup", "device-transfer")
            }
            val excluded = mutableSetOf<String>()
            var section: String? = null
            context.resources.getXml(resource).use { parser ->
                while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) {
                        if (parser.name in sections) section = parser.name
                        if (parser.name == "exclude" &&
                            parser.getAttributeValue(null, "domain") == "root" &&
                            parser.getAttributeValue(null, "path") == "app_webview"
                        ) {
                            section?.let { excluded.add(it) }
                        }
                    } else if (parser.eventType == org.xmlpull.v1.XmlPullParser.END_TAG &&
                        parser.name == section
                    ) {
                        section = null
                    }
                }
            }
            assertEquals("Exclude the whole WebView profile under the app data root", sections, excluded)
        }
    }

    // The sync folder is a copy of the database under the old device_id, so a restored phone
    // would pull it as another device and show every event twice (aw-android#542).
    @Test
    fun backupRulesExcludeTheSyncFolderFromEveryTransport() {
        val sections = setOf("full-backup-content", "cloud-backup", "device-transfer")
        val excluded = mutableSetOf<Pair<String, String>>()
        for (resource in listOf(R.xml.backup_rules, R.xml.data_extraction_rules)) {
            var section = ""
            context.resources.getXml(resource).use { parser ->
                while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType != org.xmlpull.v1.XmlPullParser.START_TAG) continue
                    if (parser.name in sections) section = parser.name
                    if (parser.name == "exclude" && parser.getAttributeValue(null, "path") == "sync") {
                        excluded.add(section to parser.getAttributeValue(null, "domain"))
                    }
                }
            }
        }
        assertEquals(sections.flatMap { listOf(it to "external", it to "file") }.toSet(), excluded)
    }

    @Test
    fun absentConfigRegeneratesAKeyWhenRestoredAuthIsEnabled() {
        val key = ensureDashboardApiKey(context)
        assertTrue(key.isNotBlank())
        assertEquals(key, ConfigManager(context).readAuthConfig().apiKey)
        // The excluded path has to be where the key really is.
        assertEquals(key, extractApiKey(config.readText()))
    }

    @Test
    fun theKeyIsWrittenThroughTheExcludedTemporaryFile() {
        val temporary = File(context.filesDir, "config.toml.tmp")
        // A directory in its place makes the write fail, if that is the file being written.
        assertTrue(temporary.mkdir())
        try {
            assertThrows(IOException::class.java) { ensureDashboardApiKey(context) }
        } finally {
            temporary.delete()
        }
    }

    @Test
    fun explicitlyDisabledAuthStaysDisabledWithoutConfig() {
        AWPreferences(context).setDashboardAuthEnabled(false)
        assertEquals("", ensureDashboardApiKey(context))
        assertFalse(config.exists())
    }
}
