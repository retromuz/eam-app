package com.karunadheera.e46nav

import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatterBuilder
import java.time.format.TextStyle
import java.util.Locale

/**
 * Splits Google Maps' notification lines into what the dashboard shows: the distance to
 * the next manoeuvre, the instruction, and the trip line (arrival / time / distance left).
 * Pure Kotlin, unit-tested (NavTextTest), since Maps words its notification differently
 * across versions, for example:
 *
 *   title "170 m Turn right onto Parkland Dr", text "Arrive 12:25"   (Android 16)
 *   title "170 m", text "Turn right onto Parkland Dr"                (older)
 *   title "Turn right onto Parkland Dr", text "170 m"
 *   title "300 m - Turn left", sub text "12 min - 5.1 km - 14:32"
 *   title "Head towards Parkland Dr", text "Arrive 12:25"           (no distance yet)
 */
object NavText {
    data class Parts(val distance: String, val instruction: String, val trip: String)

    private const val UNITS = "km|m|mi|ft|yd|metres|meters|kilometres|kilometers|miles|feet|yards"

    /** A distance at the start of a line, and whatever follows it. */
    private val LEADING_DISTANCE = Regex(
        """^\s*(?:in\s+)?(\d+(?:[.,]\d+)?\s*(?:$UNITS))(?![\p{L}])\s*[-·•,:–—]?\s*(.*)$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /** A distance at the end of a line ("Turn left in 300 m"). */
    private val TRAILING_DISTANCE = Regex(
        """^(.*?)\s*[-·•,:–—]?\s*(?:(?:in|for)\s+)?(\d+(?:[.,]\d+)?\s*(?:$UNITS))\s*$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /** Arrival time, time left or "ETA": the trip line rather than an instruction. */
    private val TRIP_LIKE = Regex(
        """\b(arrive|arrival|eta)\b|\b\d{1,2}[:.]\d{2}\b|\b\d+\s*(min|mins|hr|hrs|h)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun looksLikeTrip(line: String): Boolean = TRIP_LIKE.containsMatchIn(line)

    /** A clock time in the trip line: "Arrive 13:57", "1:57 pm", "13.57 ETA". */
    private val CLOCK = Regex("""\b(\d{1,2})[:.](\d{2})\s*([ap])?\.?\s*m?\b""", RegexOption.IGNORE_CASE)
    /** The trip line already says how long is left ("12 min", "2 hr"). */
    private val HAS_DURATION = Regex("""\b\d+\s*(min|mins|hr|hrs|h)\b""", RegexOption.IGNORE_CASE)
    /** ... or how far ("5.1 km", "3 mi"). */
    private val HAS_DISTANCE = Regex("""\b\d+([.,]\d+)?\s*(km|mi|m|ft)\b""", RegexOption.IGNORE_CASE)

    /** A time zone right after the arrival time: "AEDT", "GMT+11", "UTC+5:30". */
    private val ZONE_AFTER = Regex("""^\s*((?:GMT|UTC)[+-]\d{1,2}(?::?\d{2})?|[A-Z]{3,5})\b""")

    /**
     * Zones by abbreviation. Maps names the zone when the destination is in another one
     * ("Arrive 02:10 AEDT" from Brisbane). An abbreviation fixes the offset, daylight
     * saving or not, so these are plain offsets. Others go to java.time's zone names.
     */
    private val ZONES = mapOf(
        "AEST" to ZoneOffset.ofHours(10), "AEDT" to ZoneOffset.ofHours(11),
        "ACST" to ZoneOffset.ofHoursMinutes(9, 30), "ACDT" to ZoneOffset.ofHoursMinutes(10, 30),
        "AWST" to ZoneOffset.ofHours(8), "NZST" to ZoneOffset.ofHours(12), "NZDT" to ZoneOffset.ofHours(13),
        "UTC" to ZoneOffset.UTC, "GMT" to ZoneOffset.UTC,
    )

    fun zoneFor(name: String): ZoneId? {
        ZONES[name]?.let { return it }
        Regex("""^(?:GMT|UTC)([+-])(\d{1,2})(?::?(\d{2}))?$""").matchEntire(name)?.let { m ->
            val sign = if (m.groupValues[1] == "-") -1 else 1
            val h = m.groupValues[2].toInt()
            val min = m.groupValues[3].toIntOrNull() ?: 0
            return runCatching { ZoneOffset.ofHoursMinutes(sign * h, sign * min) }.getOrNull()
        }
        if (name == "ETA") return null
        return runCatching {
            val f = DateTimeFormatterBuilder().appendZoneText(TextStyle.SHORT).toFormatter(Locale.ENGLISH)
            ZoneId.from(f.parse(name))
        }.getOrNull()
    }

    /**
     * Android 16's Google Maps notification only gives the arrival time ("Arrive 13:57").
     * Adds the time left, worked out from the arrival time (in its own time zone, if it
     * names one) and [now], and the distance left in metres, if known - unless the line
     * already has them: "Arrive 13:57 - 2 hr 5 min - 162 km". [twelveHour]: the phone shows
     * 12-hour times (only then can "1:57" without am/pm mean 13:57).
     */
    fun withTimeAndDistanceLeft(
        trip: String,
        now: ZonedDateTime,
        twelveHour: Boolean,
        metresLeft: Long?,
        imperial: Boolean,
    ): String {
        val parts = ArrayList<String>()
        if (trip.isNotBlank()) parts.add(trip.trim())
        if (!HAS_DURATION.containsMatchIn(trip)) {
            minutesUntil(trip, now, twelveHour)?.let { parts.add(formatDuration(it)) }
        }
        if (metresLeft != null && metresLeft >= 0 && !HAS_DISTANCE.containsMatchIn(trip)) {
            parts.add(formatDistance(metresLeft, imperial))
        }
        return parts.joinToString(" - ")
    }

    /**
     * Minutes from [now] to the first clock time in [text]: the next time that clock reads
     * so, in the zone named after it ("02:10 AEDT") or else the phone's own.
     */
    fun minutesUntil(text: String, now: ZonedDateTime, twelveHour: Boolean): Int? {
        val m = CLOCK.find(text) ?: return null
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        val ap = m.groupValues[3].lowercase()
        if (h > 23 || min > 59) return null
        if (ap == "p" && h < 12) h += 12
        if (ap == "a" && h == 12) h = 0
        val named = ZONE_AFTER.find(text.substring(m.range.last + 1))?.let { zoneFor(it.groupValues[1]) }
        val zone = named ?: now.zone
        // "02:10" (zero-padded) is a 24-hour time, whatever the phone's setting.
        val padded = m.groupValues[1].length == 2 && m.groupValues[1][0] == '0'

        val here = now.withZoneSameInstant(zone).withSecond(0).withNano(0)
        fun minutesTo(hour: Int): Long {
            var t = here.with(LocalTime.of(hour, min))
            if (t.isBefore(here)) t = t.plusDays(1)
            return Duration.between(now.withSecond(0).withNano(0), t).toMinutes()
        }
        var minutes = minutesTo(h)
        // A 12-hour phone without am/pm ("1:57", no zone named): the nearer of the two readings.
        if (twelveHour && ap.isEmpty() && h < 12 && !padded && named == null) {
            minutes = minOf(minutes, minutesTo(h + 12))
        }
        return minutes.coerceAtLeast(0).toInt()
    }

    fun formatDuration(minutes: Int): String = when {
        minutes < 1 -> "<1 min"
        minutes < 60 -> "$minutes min"
        minutes % 60 == 0 -> "${minutes / 60} hr"
        else -> "${minutes / 60} hr ${minutes % 60} min"
    }

    fun formatDistance(metres: Long, imperial: Boolean): String {
        if (imperial) {
            val miles = metres / 1609.344
            return when {
                miles < 0.1 -> "${(metres * 3.28084 / 10).toLong() * 10} ft"
                miles < 10 -> String.format(java.util.Locale.US, "%.1f mi", miles)
                else -> "${Math.round(miles)} mi"
            }
        }
        return when {
            metres < 1000 -> "${(metres + 5) / 10 * 10} m"
            metres < 10_000 -> String.format(java.util.Locale.US, "%.1f km", metres / 1000.0)
            else -> "${Math.round(metres / 1000.0)} km"
        }
    }

    /** (distance, rest of the line) if the line starts with a distance. */
    fun leadingDistance(line: String): Pair<String, String>? =
        LEADING_DISTANCE.matchEntire(line)?.let { it.groupValues[1].trim() to it.groupValues[2].trim() }

    fun split(title: String, text: String, subText: String = "", infoText: String = ""): Parts {
        val lines = listOf(title, text).map { it.trim() }.filter { it.isNotEmpty() }
        var distance = ""
        val instructionParts = ArrayList<String>()
        val tripParts = ArrayList<String>()

        for (line in lines) {
            val lead = if (distance.isEmpty()) leadingDistance(line) else null
            when {
                lead != null -> {
                    distance = lead.first
                    if (lead.second.isNotEmpty()) instructionParts.add(lead.second)
                }
                // Trip lines go to the trip, unless there's nothing else to be the instruction.
                looksLikeTrip(line) && lines.size > 1 -> tripParts.add(line)
                else -> instructionParts.add(line)
            }
        }
        // "Turn left in 300 m": the distance at the end of the instruction.
        if (distance.isEmpty() && instructionParts.size == 1) {
            TRAILING_DISTANCE.matchEntire(instructionParts[0])?.let { m ->
                if (m.groupValues[1].isNotBlank()) {
                    distance = m.groupValues[2].trim()
                    instructionParts[0] = m.groupValues[1].trim()
                }
            }
        }
        for (extra in listOf(subText.trim(), infoText.trim())) {
            if (extra.isNotEmpty() && extra !in tripParts && extra !in instructionParts) tripParts.add(extra)
        }
        // Nothing but a trip line (e.g. "Arrive 12:25" alone): show it as the instruction.
        if (instructionParts.isEmpty() && tripParts.size > 1) instructionParts.add(tripParts.removeAt(0))
        return Parts(distance, instructionParts.joinToString(" - "), tripParts.joinToString(" - "))
    }
}
