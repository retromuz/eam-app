package com.karunadheera.e46nav

import java.text.Normalizer
import java.util.UUID

/**
 * The dashboard's GATT protocol, v2 - see docs/nav_ble_protocol.md (the same file is in
 * eam-firmware). Pure Kotlin, no Android types, so it is unit-tested on the JVM.
 */
object NavProtocol {
    const val VERSION = 2
    val SERVICE: UUID = UUID.fromString("e46a0001-5b1f-4c3a-9d7e-2f8b6c1a9e40")
    val STATE: UUID = UUID.fromString("e46a0002-5b1f-4c3a-9d7e-2f8b6c1a9e40")
    val ICON: UUID = UUID.fromString("e46a0003-5b1f-4c3a-9d7e-2f8b6c1a9e40")
    val INFO: UUID = UUID.fromString("e46a0004-5b1f-4c3a-9d7e-2f8b6c1a9e40")
    /** Firmware update: control + status notifications, and the data (FirmwarePackage). */
    val FW_CTRL: UUID = UUID.fromString("e46a0005-5b1f-4c3a-9d7e-2f8b6c1a9e40")
    val FW_DATA: UUID = UUID.fromString("e46a0006-5b1f-4c3a-9d7e-2f8b6c1a9e40")
    /** The phone's date and time, for the car's clock (dashboard firmware with `clock=1`). */
    val CLOCK: UUID = UUID.fromString("e46a0007-5b1f-4c3a-9d7e-2f8b6c1a9e40")
    /** Fault memory over the car's K-Line (DiagProtocol). */
    val DIAG: UUID = UUID.fromString("e46a0008-5b1f-4c3a-9d7e-2f8b6c1a9e40")

    const val ICON_W = 96
    const val ICON_H = 96
    const val ICON_BYTES = ICON_W * ICON_H / 2  // 4-bit alpha, two pixels per byte

    const val MAX_DISTANCE = 24
    const val MAX_INSTRUCTION = 120
    const val MAX_TRIP = 60

    /** Route bar positions go from 0 (start) to this (destination). */
    const val ROUTE_SCALE = 1000
    const val MAX_SEGMENTS = 12
    const val MAX_POINTS = 6
    /** Google Maps' blue, for segments that come without a colour. */
    const val DEFAULT_ROUTE_RGB = 0x1A73E8

    /**
     * Google Maps' route bar, condensed for the dashboard: [progress] and positions are
     * 0..ROUTE_SCALE; [segments] are (end position, 0xRRGGBB) in order, the last ending at
     * ROUTE_SCALE; [points] are (position, 0xRRGGBB).
     */
    data class RouteBar(
        val progress: Int,
        val segments: List<Pair<Int, Int>>,
        val points: List<Pair<Int, Int>> = emptyList(),
    )

    /**
     * Builds a RouteBar from the notification's progress style: [segments] as (length,
     * colour) and [points] as (position, colour), in the same units as [progress] and
     * [max] (max <= 0: the sum of the segment lengths). Neighbouring segments of the same
     * colour are joined, and very long lists are cut down to what the dashboard takes.
     */
    fun routeBar(progress: Int, max: Int, segments: List<Pair<Int, Int>>, points: List<Pair<Int, Int>>): RouteBar? {
        val segs = segments.filter { it.first > 0 }
            .map { (len, color) -> len to (if (color == 0) DEFAULT_ROUTE_RGB else color and 0xFFFFFF) }
        val total = if (segs.isNotEmpty()) segs.sumOf { it.first } else max
        if (total <= 0) return null
        val list = if (segs.isEmpty()) listOf(total to DEFAULT_ROUTE_RGB) else segs
        // Join neighbours of one colour.
        val joined = ArrayList<Pair<Int, Int>>()
        for (s in list) {
            if (joined.isNotEmpty() && joined.last().second == s.second) {
                joined[joined.size - 1] = (joined.last().first + s.first) to s.second
            } else {
                joined.add(s)
            }
        }
        // Too many: fold the tail into the last one kept.
        while (joined.size > MAX_SEGMENTS) {
            val last = joined.removeAt(joined.size - 1)
            joined[joined.size - 1] = (joined.last().first + last.first) to joined.last().second
        }
        // Scaled ends, rounded - but every segment keeps at least 1 unit, so a short one
        // (Google Maps sends the stretch already driven as its own grey segment, often
        // well under 0.1 % early in a trip) never rounds away to nothing.
        var sum = 0L
        var prevEnd = 0
        val ends = joined.mapIndexed { i, (len, color) ->
            sum += len
            val end = if (i == joined.size - 1) {
                ROUTE_SCALE
            } else {
                val room = ROUTE_SCALE - (joined.size - 1 - i)  // leave 1 unit for each one after
                ((sum * ROUTE_SCALE + total / 2) / total).toInt().coerceIn(prevEnd + 1, room)
            }
            prevEnd = end
            end to color
        }
        // A progress above 0 stays above 0, for the same reason.
        val scale = { v: Int ->
            val s = ((v.toLong() * ROUTE_SCALE + total / 2) / total).toInt().coerceIn(0, ROUTE_SCALE)
            if (v > 0 && s == 0) 1 else s
        }
        val pts = points.take(MAX_POINTS)
            .map { (pos, color) -> scale(pos) to (if (color == 0) DEFAULT_ROUTE_RGB else color and 0xFFFFFF) }
        return RouteBar(scale(progress), ends, pts)
    }

    private const val FLAG_ACTIVE = 0x01
    private const val FLAG_ICON = 0x02

    /** NAV_STATE payload. [iconId] null = no icon for this manoeuvre. */
    fun encodeState(
        active: Boolean,
        iconId: Int?,
        distance: String,
        instruction: String,
        trip: String,
        route: RouteBar? = null,
    ): ByteArray {
        val out = ArrayList<Byte>(8 + MAX_DISTANCE + MAX_INSTRUCTION + MAX_TRIP)
        out.add(VERSION.toByte())
        var flags = 0
        if (active) flags = flags or FLAG_ACTIVE
        if (iconId != null) flags = flags or FLAG_ICON
        out.add(flags.toByte())
        val id = iconId ?: 0
        out.add((id and 0xFF).toByte())
        out.add(((id shr 8) and 0xFF).toByte())
        for ((text, max) in listOf(distance to MAX_DISTANCE, instruction to MAX_INSTRUCTION, trip to MAX_TRIP)) {
            val bytes = toAscii(text).take(max).toByteArray(Charsets.US_ASCII)
            out.add(bytes.size.toByte())
            bytes.forEach { out.add(it) }
        }
        if (route != null) {
            // Route block: 1, u16 progress, u8 n, n x (u16 end, r, g, b), u8 m, m x (u16 pos, r, g, b)
            fun u16(v: Int) { out.add((v and 0xFF).toByte()); out.add(((v shr 8) and 0xFF).toByte()) }
            fun rgb(c: Int) { out.add((c shr 16).toByte()); out.add((c shr 8).toByte()); out.add(c.toByte()) }
            out.add(1)
            u16(route.progress.coerceIn(0, ROUTE_SCALE))
            val segs = route.segments.take(MAX_SEGMENTS)
            out.add(segs.size.toByte())
            segs.forEach { (end, color) -> u16(end); rgb(color) }
            val pts = route.points.take(MAX_POINTS)
            out.add(pts.size.toByte())
            pts.forEach { (pos, color) -> u16(pos); rgb(color) }
        }
        return out.toByteArray()
    }

    /** CLOCK payload: version 1, year (u16), month, day, hour, minute, second - local time. */
    fun encodeClock(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): ByteArray =
        byteArrayOf(
            1, (year and 0xFF).toByte(), ((year shr 8) and 0xFF).toByte(), month.toByte(),
            day.toByte(), hour.toByte(), minute.toByte(), second.toByte(),
        )

    /** NAV_ICON writes for one image: [id u16][offset u16][up to chunkData bytes]. */
    fun iconChunks(iconId: Int, image: ByteArray, chunkData: Int): List<ByteArray> {
        require(image.size == ICON_BYTES) { "icon must be $ICON_BYTES bytes" }
        require(chunkData > 0)
        val chunks = ArrayList<ByteArray>()
        var offset = 0
        while (offset < image.size) {
            val n = minOf(chunkData, image.size - offset)
            val chunk = ByteArray(4 + n)
            chunk[0] = (iconId and 0xFF).toByte()
            chunk[1] = ((iconId shr 8) and 0xFF).toByte()
            chunk[2] = (offset and 0xFF).toByte()
            chunk[3] = ((offset shr 8) and 0xFF).toByte()
            System.arraycopy(image, offset, chunk, 4, n)
            chunks.add(chunk)
            offset += n
        }
        return chunks
    }

    /**
     * The dashboard's fonts are printable ASCII only: accents come off (é -> e), the
     * separators Google Maps uses become plain ones, anything else is dropped. Runs of
     * spaces collapse to one.
     */
    fun toAscii(text: String): String {
        val mapped = StringBuilder()
        for (ch in text) {
            when (ch) {
                '·', '•', '–', '—', '‒' -> mapped.append(" - ")
                '‘', '’', '‛' -> mapped.append('\'')
                '“', '”' -> mapped.append('"')
                ' ', ' ', ' ', ' ', '\n', '\t' -> mapped.append(' ')
                'ß' -> mapped.append("ss")
                'æ' -> mapped.append("ae")
                'Æ' -> mapped.append("AE")
                'ø' -> mapped.append('o')
                'Ø' -> mapped.append('O')
                'ł' -> mapped.append('l')
                'Ł' -> mapped.append('L')
                else -> mapped.append(ch)
            }
        }
        val stripped = Normalizer.normalize(mapped, Normalizer.Form.NFD)
        val out = StringBuilder()
        for (ch in stripped) {
            if (ch in ' '..'~') out.append(ch)
        }
        return out.toString().replace(Regex(" {2,}"), " ").replace(" - - ", " - ").trim()
    }

    /** Protocol version from the INFO text ("EAM-NAV 1 icon=96x96x4"), or null. */
    fun infoVersion(info: String): Int? =
        Regex("""^EAM-NAV (\d+)""").find(info)?.groupValues?.get(1)?.toIntOrNull()
}
