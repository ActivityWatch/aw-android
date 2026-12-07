package net.activitywatch.android

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

private const val CONFIG_FILE_NAME = "config.toml"
private const val AUTH_SECTION = "auth"

/** Serializes config.toml and dashboardAuthEnabled updates across startup, sync, and settings UI. */
internal val AUTH_CONFIG_LOCK = Any()

private val sectionHeaderPattern = Regex("""^\s*\[([^\]]+)]\s*(?:#.*)?$""")
private val apiKeyPattern = Regex("""^\s*api_key\s*=\s*(?:"((?:[^"\\]|\\.)*)"|'([^']*)')\s*(?:#.*)?$""")

fun ensureDashboardApiKey(context: Context): String = synchronized(AUTH_CONFIG_LOCK) {
    val configFile = File(context.filesDir, CONFIG_FILE_NAME)
    val currentConfig = if (configFile.isFile) configFile.readText() else ""
    val existingApiKey = extractApiKey(currentConfig)
    if (existingApiKey != null) {
        // aw-server enforces whatever api_key is in config.toml regardless of AWPreferences.
        // Return it even if the preference is out of sync (e.g. crash between saving the key
        // and persisting the preference) so the embedded dashboard is never locked out with 401.
        return@synchronized existingApiKey
    }

    // If the user explicitly disabled auth, respect that across restarts.
    if (!AWPreferences(context).isDashboardAuthEnabled()) {
        return@synchronized ""
    }

    val generatedApiKey = UUID.randomUUID().toString()
    writeConfigAtomically(configFile, upsertApiKey(currentConfig, generatedApiKey))
    generatedApiKey
}

internal fun writeConfigAtomically(configFile: File, content: String) {
    configFile.parentFile?.mkdirs()
    val tmpFile = File(configFile.parentFile, "${configFile.name}.tmp")
    tmpFile.writeText(content)
    if (!tmpFile.renameTo(configFile)) {
        tmpFile.delete()
        throw IOException("Failed to atomically replace ${configFile.name}")
    }
}

internal fun buildDashboardUrl(baseUrl: String, apiKey: String?): String {
    val normalizedApiKey = apiKey?.trim().orEmpty()
    if (normalizedApiKey.isEmpty()) {
        return baseUrl
    }
    val parsedUrl = URI(baseUrl)
    val queryParts = mutableListOf<String>()

    if (!parsedUrl.rawQuery.isNullOrBlank()) {
        queryParts.add(parsedUrl.rawQuery)
    }
    queryParts.add(
        "token=${URLEncoder.encode(normalizedApiKey, StandardCharsets.UTF_8.name())}"
    )

    val normalizedPath = parsedUrl.path?.takeIf { it.isNotEmpty() } ?: "/"
    val rawQuery = queryParts.joinToString("&")
    val rawFragment = parsedUrl.rawFragment
    return buildString {
        append(parsedUrl.scheme).append("://").append(parsedUrl.authority)
        append(normalizedPath).append("?").append(rawQuery)
        if (rawFragment != null) append("#").append(rawFragment)
    }
}

internal fun extractApiKey(config: String): String? {
    var inAuthSection = false

    for (line in config.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.startsWith("#")) {
            continue
        }

        val sectionName = parseSectionName(trimmed)
        if (sectionName != null) {
            inAuthSection = sectionName == AUTH_SECTION
            continue
        }

        if (!inAuthSection) {
            continue
        }

        val apiKeyMatch = apiKeyPattern.matchEntire(trimmed) ?: continue
        val rawValue = apiKeyMatch.groups[1]?.value?.let(::unescapeTomlString)
            ?: apiKeyMatch.groups[2]?.value
            ?: continue
        val apiKey = rawValue.trim()
        if (apiKey.isNotEmpty()) {
            return apiKey
        }
    }

    return null
}

internal fun removeApiKey(config: String): String {
    val result = mutableListOf<String>()
    var inAuthSection = false

    for (line in config.lineSequence()) {
        val trimmed = line.trim()
        if (!trimmed.startsWith("#")) {
            val sectionName = parseSectionName(trimmed)
            if (sectionName != null) {
                inAuthSection = sectionName == AUTH_SECTION
                result.add(line)
                continue
            }
            if (inAuthSection && apiKeyPattern.matchEntire(trimmed) != null) {
                continue
            }
        }
        result.add(line)
    }

    val rendered = result.joinToString("\n").replace(Regex("\n{3,}"), "\n\n")
    return if (config.endsWith("\n") && !rendered.endsWith("\n") && rendered.isNotEmpty()) {
        "$rendered\n"
    } else {
        rendered
    }
}

internal fun upsertApiKey(config: String, apiKey: String): String {
    val escapedApiKey = escapeTomlString(apiKey)
    val renderedApiKey = """api_key = "$escapedApiKey""""
    val result = mutableListOf<String>()
    var inAuthSection = false
    var insertedApiKey = false

    for (line in config.lineSequence()) {
        val trimmed = line.trim()
        if (!trimmed.startsWith("#")) {
            val sectionName = parseSectionName(trimmed)

            if (sectionName != null) {
                if (inAuthSection && !insertedApiKey) {
                    result.add(renderedApiKey)
                    insertedApiKey = true
                }
                inAuthSection = sectionName == AUTH_SECTION
                result.add(line)
                continue
            }

            if (inAuthSection && apiKeyPattern.matchEntire(trimmed) != null) {
                if (!insertedApiKey) {
                    result.add(renderedApiKey)
                    insertedApiKey = true
                }
                continue
            }
        }

        result.add(line)
    }

    if (inAuthSection && !insertedApiKey) {
        result.add(renderedApiKey)
        insertedApiKey = true
    }

    if (!insertedApiKey) {
        if (result.isNotEmpty() && result.last().isNotBlank()) {
            result.add("")
        }
        result.add("[auth]")
        result.add(renderedApiKey)
    }

    return result.joinToString("\n").let { rendered ->
        if (rendered.endsWith("\n")) rendered else "$rendered\n"
    }
}

private fun escapeTomlString(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}

private fun unescapeTomlString(value: String): String {
    val out = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '\\' && i + 1 < value.length) {
            out.append(value[i + 1])
            i += 2
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

private fun parseSectionName(line: String): String? {
    val match = sectionHeaderPattern.matchEntire(line) ?: return null
    return match.groupValues[1].trim().removeSurrounding("\"")
}
