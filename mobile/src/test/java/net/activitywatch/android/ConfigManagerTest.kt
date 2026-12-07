package net.activitywatch.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the shared TOML API-key parsing/writing logic used by
 * [ConfigManager] and [ensureDashboardApiKey].
 */
class ConfigManagerTest {

    private fun parseApiKey(content: String): String? = extractApiKey(content)

    private fun writeApiKey(content: String, key: String?): String =
        if (key.isNullOrEmpty()) removeApiKey(content) else upsertApiKey(content, key)

    @Test
    fun `parseApiKey returns null on empty config`() {
        assertNull(parseApiKey(""))
    }

    @Test
    fun `parseApiKey returns null when no auth section`() {
        val config = "address = \"127.0.0.1\"\nport = 5600"
        assertNull(parseApiKey(config))
    }

    @Test
    fun `parseApiKey reads key from auth section`() {
        val config = "address = \"127.0.0.1\"\n\n[auth]\napi_key = \"abc123\"\n"
        assertEquals("abc123", parseApiKey(config))
    }

    @Test
    fun `parseApiKey returns null for empty api_key`() {
        val config = "[auth]\napi_key = \"\"\n"
        assertNull(parseApiKey(config))
    }

    @Test
    fun `writeApiKey appends auth section when absent`() {
        val config = "address = \"127.0.0.1\"\nport = 5600"
        val result = writeApiKey(config, "mykey")
        assertTrue(result.contains("[auth]"))
        assertTrue(result.contains("""api_key = "mykey""""))
    }

    @Test
    fun `writeApiKey updates existing key`() {
        val config = "[auth]\napi_key = \"oldkey\"\n"
        val result = writeApiKey(config, "newkey")
        assertTrue(result.contains("""api_key = "newkey""""))
        assertFalse(result.contains("oldkey"))
    }

    @Test
    fun `writeApiKey clears key when null`() {
        val config = "[auth]\napi_key = \"oldkey\"\n"
        val result = writeApiKey(config, null)
        assertFalse(result.contains("oldkey"))
    }

    @Test
    fun `writeApiKey leaves config unchanged when no auth and key is null`() {
        val config = "address = \"127.0.0.1\"\n"
        val result = writeApiKey(config, null)
        assertFalse(result.contains("[auth]"))
    }

    @Test
    fun `writeApiKey inserts key when auth section exists but no api_key line`() {
        val config = "address = \"127.0.0.1\"\n\n[auth]\n"
        val result = writeApiKey(config, "inserted-key")
        assertEquals("inserted-key", parseApiKey(result))
    }

    @Test
    fun `writeApiKey inserts key when auth section has no trailing newline`() {
        val config = "address = \"127.0.0.1\"\n\n[auth]"
        val result = writeApiKey(config, "inserted-key")
        assertEquals("inserted-key", parseApiKey(result))
        assertEquals("address = \"127.0.0.1\"\n\n[auth]\napi_key = \"inserted-key\"\n", result)
    }

    @Test
    fun `roundtrip write then read returns same key`() {
        val config = "address = \"127.0.0.1\"\n"
        val written = writeApiKey(config, "roundtrip-key")
        assertEquals("roundtrip-key", parseApiKey(written))
    }

    @Test
    fun `roundtrip double write returns new key`() {
        val config = "address = \"127.0.0.1\"\n"
        val first = writeApiKey(config, "first-key")
        val second = writeApiKey(first, "second-key")
        assertEquals("second-key", parseApiKey(second))
        assertFalse(second.contains("first-key"))
    }

    @Test
    fun `writeApiKey does not overwrite api_key in other sections`() {
        // Another section also has an api_key field — must not be touched
        val config = "[logging]\napi_key = \"log-key\"\n\n[auth]\napi_key = \"auth-key\"\n"
        val result = writeApiKey(config, "new-auth-key")
        assertEquals("new-auth-key", parseApiKey(result))
        assertTrue(result.contains("""api_key = "log-key""""))
    }

    @Test
    fun `parseApiKey ignores commented api_key inside auth section`() {
        val config = "[auth]\n# api_key = \"commented\"\n"
        assertNull(parseApiKey(config))
    }

    @Test
    fun `writeApiKey replaces indented and single-quoted keys without duplicating`() {
        val indented = "[auth]\n  api_key = \"old-indented\"\n"
        val updatedIndented = writeApiKey(indented, "new-key")
        assertEquals("new-key", parseApiKey(updatedIndented))
        assertEquals(1, Regex("""api_key\s*=""").findAll(updatedIndented).count())
        assertNull(parseApiKey(writeApiKey(indented, null)))

        val singleQuoted = "[auth]\napi_key = 'old-single' # note\n"
        val updatedSingle = writeApiKey(singleQuoted, "new-key")
        assertEquals("new-key", parseApiKey(updatedSingle))
        assertEquals(1, Regex("""api_key\s*=""").findAll(updatedSingle).count())
        assertNull(parseApiKey(writeApiKey(singleQuoted, null)))
    }

    @Test
    fun `triple-quoted keys are read, cleared and replaced`() {
        val q = "\"\"\""
        for (config in listOf(
            "[auth]\napi_key = ${q}secret$q\n",
            "[auth]\napi_key = '''secret'''\n",
            // A multi-line string, including a line that would otherwise look like a header.
            "[auth]\napi_key = $q\nsecret$q\n",
            "[auth]\napi_key = '''\nsecret'''\n",
        )) {
            assertEquals(config, "secret", parseApiKey(config))

            val cleared = writeApiKey(config, null)
            assertFalse(config, cleared.contains("secret"))
            assertEquals(config, 0, Regex("""api_key\s*=""").findAll(cleared).count())

            val replaced = writeApiKey(config, "new-key")
            assertEquals(config, "new-key", parseApiKey(replaced))
            assertFalse(config, replaced.contains("secret"))
            assertEquals(config, 1, Regex("""api_key\s*=""").findAll(replaced).count())
        }
    }

    @Test
    fun `an unparsed api_key value is still replaced, not duplicated`() {
        val config = "[auth]\napi_key = 12345\n"
        assertNull(parseApiKey(config))
        val replaced = writeApiKey(config, "new-key")
        assertEquals("new-key", parseApiKey(replaced))
        assertEquals(1, Regex("""api_key\s*=""").findAll(replaced).count())
    }

    @Test
    fun `a multi-line value elsewhere isn't read as part of the auth section`() {
        val q = "\"\"\""
        val config = "[notes]\ntext = $q\n[auth]\napi_key = \"fake\"\n$q\n"
        assertNull(parseApiKey(config))
        assertEquals(config, writeApiKey(config, null))
    }

    @Test
    fun `clearing the key keeps every other line, blank lines included`() {
        val q = "\"\"\""
        val config = "address = \"127.0.0.1\"\n\n\n\n[notes]\ntext = $q\na\n\n\n\nb$q\n\n[auth]\napi_key = \"k\"\n"
        assertEquals(
            "address = \"127.0.0.1\"\n\n\n\n[notes]\ntext = $q\na\n\n\n\nb$q\n\n[auth]\n",
            writeApiKey(config, null),
        )
        val noKey = "address = \"127.0.0.1\"\n\n\n\nport = 5600\n"
        assertEquals(noKey, writeApiKey(noKey, null))
    }

    @Test
    fun `roundtrip preserves special regex and TOML characters in key`() {
        val special = """key${'$'}1\with"quotes"""
        val written = writeApiKey("[auth]\napi_key = \"old\"\n", special)
        assertEquals(special, parseApiKey(written))
    }
}
