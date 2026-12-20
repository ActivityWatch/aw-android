package net.activitywatch.android.utils

import org.threeten.bp.LocalDate
import org.threeten.bp.LocalTime
import org.threeten.bp.ZoneId
import org.threeten.bp.ZonedDateTime

internal val DEFAULT_START_OF_DAY: LocalTime = LocalTime.of(4, 0) // matches aw-webui default "04:00"

/**
 * Parse the datastore's startOfDay JSON value into a [LocalTime].
 * Accepts quoted "HH:MM" / "HH" strings as well as legacy bare integer hours (e.g. `6`),
 * falling back to [DEFAULT_START_OF_DAY] when unset or invalid.
 */
internal fun parseStartOfDay(response: String): LocalTime {
    val value = response.trim()
    val parts = if (value.startsWith('"') && value.endsWith('"')) {
        value.removeSurrounding("\"").split(':')
    } else {
        listOf(value) // Legacy integer hour
    }
    if (parts.size > 2) return DEFAULT_START_OF_DAY
    val hour = parts[0].toIntOrNull() ?: return DEFAULT_START_OF_DAY
    val minute = if (parts.size == 2) parts[1].toIntOrNull() ?: return DEFAULT_START_OF_DAY else 0
    return if (hour in 0..23 && minute in 0..59) LocalTime.of(hour, minute) else DEFAULT_START_OF_DAY
}

/** The logical day [now] belongs to, using the same resolved boundary as [logicalDayWindow]. */
internal fun logicalDate(now: ZonedDateTime, startOfDay: LocalTime): LocalDate {
    val date = now.toLocalDate()
    val boundary = date.atTime(startOfDay).atZone(now.zone)
    return if (now.isBefore(boundary)) date.minusDays(1) else date
}

/**
 * The [start, end) window of logical day [date] in [zone].
 *
 * Both ends sit at wall-clock [startOfDay], so a DST day lasts 23 or 25 hours and adjacent days
 * share their boundary. Adding hours to midnight instead would shift the boundary by the DST
 * offset when the transition falls between midnight and [startOfDay].
 */
internal fun logicalDayWindow(
    date: LocalDate,
    startOfDay: LocalTime,
    zone: ZoneId,
): Pair<ZonedDateTime, ZonedDateTime> =
    date.atTime(startOfDay).atZone(zone) to date.plusDays(1).atTime(startOfDay).atZone(zone)
