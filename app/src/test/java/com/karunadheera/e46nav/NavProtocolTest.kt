package com.karunadheera.e46nav

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class NavProtocolTest {
    @Test
    fun stateLayout() {
        val b = NavProtocol.encodeState(true, 0x1234, "300 m", "Turn left", "ETA 14:32")
        assertEquals(2, b[0].toInt())          // version
        assertEquals(0x03, b[1].toInt())       // ACTIVE | ICON
        assertEquals(0x34, b[2].toInt())       // icon id, little-endian
        assertEquals(0x12, b[3].toInt())
        assertEquals(5, b[4].toInt())
        assertEquals("300 m", String(b, 5, 5, Charsets.US_ASCII))
        assertEquals(9, b[10].toInt())
        assertEquals(9, b[20].toInt())
        assertEquals(21 + 9, b.size)
    }

    @Test
    fun inactiveHasNoIcon() {
        val b = NavProtocol.encodeState(false, null, "", "", "")
        assertArrayEquals(byteArrayOf(2, 0, 0, 0, 0, 0, 0), b)
    }

    @Test
    fun textIsLimited() {
        val b = NavProtocol.encodeState(true, null, "x".repeat(100), "", "")
        assertEquals(NavProtocol.MAX_DISTANCE, b[4].toInt())
    }

    @Test
    fun ascii() {
        assertEquals("Muller Strasse", NavProtocol.toAscii("Müller Straße"))
        assertEquals("12 min - 5.1 km - 14:32", NavProtocol.toAscii("12 min · 5.1 km · 14:32"))
        assertEquals("Rue de l'Eglise", NavProtocol.toAscii("Rue de l’Église"))
        assertEquals("300 m", NavProtocol.toAscii("300 m"))
    }

    @Test
    fun iconChunks() {
        val image = ByteArray(NavProtocol.ICON_BYTES) { it.toByte() }
        val chunks = NavProtocol.iconChunks(7, image, 240)
        assertEquals((NavProtocol.ICON_BYTES + 239) / 240, chunks.size)
        var offset = 0
        for (c in chunks) {
            assertEquals(7, c[0].toInt())
            assertEquals(offset, (c[2].toInt() and 0xFF) or ((c[3].toInt() and 0xFF) shl 8))
            for (i in 4 until c.size) assertEquals(image[offset + i - 4], c[i])
            offset += c.size - 4
        }
        assertEquals(NavProtocol.ICON_BYTES, offset)
    }

    @Test
    fun routeBarJoinsAndScales() {
        val r = NavProtocol.routeBar(
            250, 0,
            listOf(400 to 0x1A73E8, 100 to 0x1A73E8, 100 to 0xF9AB00, 400 to 0x1A73E8),
            listOf(1000 to 0xFF0000),
        )!!
        assertEquals(250, r.progress)
        assertEquals(listOf(500 to 0x1A73E8, 600 to 0xF9AB00, 1000 to 0x1A73E8), r.segments)
        assertEquals(listOf(1000 to 0xFF0000), r.points)
    }

    @Test
    fun routeBarKeepsTinySegments() {
        // As Google Maps sends it: the driven stretch first, as a short grey segment.
        val r = NavProtocol.routeBar(
            30, 0,
            listOf(30 to 0xC9C9D8, 47770 to 0x0F53FF, 1100 to 0xFFA000, 51100 to 0x0F53FF),
            emptyList(),
        )!!
        assertEquals(1, r.progress)
        assertEquals(1 to 0xC9C9D8, r.segments[0])
        assertEquals(1000, r.segments.last().first)
        for (i in 1 until r.segments.size) assert(r.segments[i].first > r.segments[i - 1].first)
    }

    @Test
    fun routeBarPlainProgress() {
        val r = NavProtocol.routeBar(30, 120, emptyList(), emptyList())!!
        assertEquals(250, r.progress)
        assertEquals(listOf(1000 to NavProtocol.DEFAULT_ROUTE_RGB), r.segments)
    }

    @Test
    fun routeBlockLayout() {
        val route = NavProtocol.RouteBar(250, listOf(600 to 0x1A73E8, 1000 to 0xF9AB00), listOf(1000 to 0xFF0000))
        val b = NavProtocol.encodeState(true, null, "", "", "", route)
        val r = b.copyOfRange(7, b.size)  // after the header and three empty texts
        assertEquals(1, r[0].toInt())
        assertEquals(250, (r[1].toInt() and 0xFF) or ((r[2].toInt() and 0xFF) shl 8))
        assertEquals(2, r[3].toInt())
        assertEquals(600, (r[4].toInt() and 0xFF) or ((r[5].toInt() and 0xFF) shl 8))
        assertEquals(0x1A, r[6].toInt() and 0xFF)
        assertEquals(0xE8, r[8].toInt() and 0xFF)
        assertEquals(1, r[14].toInt())
        assertEquals(1 + 2 + 1 + 2 * 5 + 1 + 5, r.size)
    }

    @Test
    fun infoVersion() {
        assertEquals(2, NavProtocol.infoVersion("EAM-NAV 2 icon=96x96x4 bond"))
        assertEquals(null, NavProtocol.infoVersion("something else"))
    }

    @Test
    fun encodesClock() {
        val b = NavProtocol.encodeClock(2026, 12, 26, 13, 5, 59)
        assertArrayEquals(byteArrayOf(1, 0xEA.toByte(), 0x07, 12, 26, 13, 5, 59), b)
    }
}
