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
// Matches an api_key assignment whatever its value, so a value form not parsed below is
// still replaced or removed rather than left beside a new key.
private val apiKeyAssignmentPattern = Regex("""^\s*(?:api_key|"api_key"|'api_key')\s*=\s*(.*)$""")
private val basicStringValue = Regex("""^"((?:[^"\\]|\\.)*)"\s*(?:#.*)?$""")
private val literalStringValue = Regex("""^'([^']*)'\s*(?:#.*)?$""")
private const val MULTILINE_BASIC = "\"\"\""
private const val MULTILINE_LITERAL = "'''"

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

/**
 * An api_key assignment covering [lastLine] - [firstLine] + 1 lines of a config, with its
 * string value, or a null [value] when it isn't a TOML string this parser reads.
 */
private class ApiKeyAssignment(val firstLine: Int, val lastLine: Int, val value: String?)

/** The api_key assignment starting at `lines[index]`, or null if that line isn't one. */
private fun apiKeyAssignmentAt(lines: List<String>, index: Int): ApiKeyAssignment? {
    val match = apiKeyAssignmentPattern.matchEntire(lines[index]) ?: return null
    val rest = match.groupValues[1].trim()

    for (delimiter in listOf(MULTILINE_BASIC, MULTILINE_LITERAL)) {
        if (!rest.startsWith(delimiter)) continue
        // A multi-line string can run over several lines; the assignment covers all of them.
        val body = StringBuilder()
        var text = rest.substring(delimiter.length)
        var last = index
        while (true) {
            val close = text.indexOf(delimiter)
            if (close >= 0) {
                body.append(text, 0, close)
                break
            }
            if (last + 1 >= lines.size) {
                // Unterminated: claim only this line, so nothing after it is ever removed.
                return ApiKeyAssignment(index, index, null)
            }
            body.append(text).append('\n')
            last++
            text = lines[last]
        }
        // TOML drops a newline that directly follows the opening delimiter.
        val raw = body.toString().removePrefix("\n")
        val value = if (delimiter == MULTILINE_BASIC) unescapeTomlString(raw) else raw
        return ApiKeyAssignment(index, last, value)
    }

    val value = basicStringValue.matchEntire(rest)?.groupValues?.get(1)?.let(::unescapeTomlString)
        ?: literalStringValue.matchEntire(rest)?.groupValues?.get(1)
    return ApiKeyAssignment(index, index, value)
}

/**
 * Walks [config] line by line. Each api_key assignment in the [auth] section, which may span
 * several lines, goes to [onAssignment]; every other line goes to [onLine] with its section
 * header name, if it is one. Lines inside a multi-line value are never read as headers.
 */
private fun walkAuthConfig(
    config: String,
    onLine: (line: String, sectionName: String?) -> Unit,
    onAssignment: (ApiKeyAssignment) -> Unit,
) {
    val lines = config.lines()
    var inAuthSection = false
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        if (!trimmed.startsWith("#")) {
            val sectionName = parseSectionName(trimmed)
            if (sectionName != null) {
                inAuthSection = sectionName == AUTH_SECTION
                onLine(line, sectionName)
                i++
                continue
            }
            if (inAuthSection) {
                val assignment = apiKeyAssignmentAt(lines, i)
                if (assignment != null) {
                    onAssignment(assignment)
                    i = assignment.lastLine + 1
                    continue
                }
            }
            // Any other value that opens a multi-line string: pass its lines through as they
            // are, so text inside it is never taken for a header or an api_key.
            val lastLine = multiLineValueEnd(lines, i)
            if (lastLine != null) {
                for (j in i..lastLine) onLine(lines[j], null)
                i = lastLine + 1
                continue
            }
        }
        onLine(line, null)
        i++
    }
}

private val assignmentPattern = Regex("""^\s*[^=#\[\s][^=]*=\s*(.*)$""")

/** The last line of a multi-line string value that opens on `lines[index]` and closes later. */
private fun multiLineValueEnd(lines: List<String>, index: Int): Int? {
    val rest = assignmentPattern.matchEntire(lines[index])?.groupValues?.get(1)?.trim() ?: return null
    val delimiter = listOf(MULTILINE_BASIC, MULTILINE_LITERAL).firstOrNull { rest.startsWith(it) }
        ?: return null
    if (rest.indexOf(delimiter, delimiter.length) >= 0) return null
    for (j in index + 1 until lines.size) {
        if (lines[j].contains(delimiter)) return j
    }
    // Unterminated: leave the following lines to be read normally.
    return null
}

internal fun extractApiKey(config: String): String? {
    var apiKey: String? = null
    walkAuthConfig(
        config,
        onLine = { _, _ -> },
        onAssignment = { assignment ->
            if (apiKey == null) {
                apiKey = assignment.value?.trim()?.takeIf { it.isNotEmpty() }
            }
        },
    )
    return apiKey
}

/** [config] without its [auth] api_key assignments. Every other line is kept as it was. */
internal fun removeApiKey(config: String): String {
    val result = mutableListOf<String>()
    walkAuthConfig(config, onLine = { line, _ -> result.add(line) }, onAssignment = {})
    return result.joinToString("\n")
}

internal fun upsertApiKey(config: String, apiKey: String): String {
    val escapedApiKey = escapeTomlString(apiKey)
    val renderedApiKey = """api_key = "$escapedApiKey""""
    val result = mutableListOf<String>()
    var inAuthSection = false
    var insertedApiKey = false

    walkAuthConfig(
        config,
        onLine = { line, sectionName ->
            if (sectionName != null) {
                if (inAuthSection && !insertedApiKey) {
                    result.add(renderedApiKey)
                    insertedApiKey = true
                }
                inAuthSection = sectionName == AUTH_SECTION
            }
            result.add(line)
        },
        onAssignment = {
            if (!insertedApiKey) {
                result.add(renderedApiKey)
                insertedApiKey = true
            }
        },
    )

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
