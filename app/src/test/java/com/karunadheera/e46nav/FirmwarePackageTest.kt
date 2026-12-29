package com.karunadheera.e46nav

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class FirmwarePackageTest {
    /** A release laid out like scripts/make_release.py's, with a fake signature. */
    private fun release(images: Map<String, ByteArray>, version: String = "2.1.0", number: Int = 2001000): ByteArray {
        val count = images.size
        val headerLen = 60 + 64 * count
        val sig = ByteArray(70) { 0x30 }
        var offset = (headerLen + 4 + sig.size + 15) / 16 * 16
        val head = ByteBuffer.allocate(headerLen).order(ByteOrder.LITTLE_ENDIAN)
        head.put(byteArrayOf('E'.code.toByte(), 'A'.code.toByte(), 'M'.code.toByte(), 'F'.code.toByte(), 'W'.code.toByte(), 0, 1, 0))
        head.putInt(headerLen).putInt(number)
        head.put(version.toByteArray().copyOf(24)).put("abc1234".toByteArray().copyOf(16)).putInt(count)
        val layout = mutableListOf<Pair<Int, ByteArray>>()
        for ((name, img) in images) {
            head.put(name.toByteArray().copyOf(24)).putInt(offset).putInt(img.size)
            head.put(MessageDigest.getInstance("SHA-256").digest(img))
            layout += offset to img
            offset = (offset + img.size + 15) / 16 * 16
        }
        val out = ByteArray(offset)
        System.arraycopy(head.array(), 0, out, 0, headerLen)
        ByteBuffer.wrap(out, headerLen, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(sig.size)
        System.arraycopy(sig, 0, out, headerLen + 4, sig.size)
        for ((at, img) in layout) System.arraycopy(img, 0, out, at, img.size)
        return out
    }

    @Test
    fun parsesAndPicksTheImage() {
        val a = ByteArray(1000) { it.toByte() }
        val b = ByteArray(777) { (it * 3).toByte() }
        val r = FirmwarePackage.parse(release(mapOf("e46-ashtray-p4" to a, "e46-ashtray-p4-r3" to b)))
        assertEquals("2.1.0", r.version)
        assertEquals(2001000L, r.number)
        assertEquals("abc1234", r.git)
        assertEquals(60 + 128 + 4 + 70, r.header.size)
        val e = r.entry("e46-ashtray-p4-r3")!!
        assertArrayEquals(b, r.image(e))
        assertNull(r.entry("nope"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun damagedImageIsRefused() {
        val file = release(mapOf("x" to ByteArray(100) { 1 }))
        val offset = FirmwarePackage.parse(file).entry("x")!!.offset
        file[offset] = 2  // one byte of the image changed
        FirmwarePackage.parse(file).let { it.image(it.entry("x")!!) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun notAFirmwareFile() {
        FirmwarePackage.parse(ByteArray(200))
    }

    @Test
    fun beginAndData() {
        assertArrayEquals(byteArrayOf(1, 0x0A, 0x01, 0x40, 0x42, 0x0F, 0x00), FirmwarePackage.begin(0x10A, 1_000_000))
        val stream = ByteArray(10) { it.toByte() }
        val d = FirmwarePackage.data(stream, 8, 240, withCrc = false)
        assertArrayEquals(byteArrayOf(8, 0, 0, 0, 8, 9), d)
        // With the checksum: CRC-32 of offset + bytes, little-endian.
        val c = FirmwarePackage.data(stream, 8, 240)
        val crc = java.util.zip.CRC32().apply { update(byteArrayOf(8, 0, 0, 0, 8, 9)) }.value
        assertEquals(10, c.size)
        assertEquals(crc, ByteBuffer.wrap(c, 6, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL)
        assertEquals(2, FirmwarePackage.pieceBytes(c, true))
        assertArrayEquals(byteArrayOf(2), FirmwarePackage.abort())
    }

    @Test
    fun status() {
        val s = FirmwarePackage.status(byteArrayOf(1, 1, 42, 0x00, 0x10, 0, 0))!!
        assertEquals(FirmwarePackage.Phase.RECEIVING, s.phase)
        assertTrue(s.resend)
        assertEquals(42, s.percent)
        assertEquals(4096L, s.next)
        val f = FirmwarePackage.status(byteArrayOf(3, 0, 0, 0, 0, 0, 0) + "Flash write error".toByteArray())!!
        assertEquals(FirmwarePackage.Phase.FAILED, f.phase)
        assertFalse(f.resend)
        assertEquals("Flash write error", f.error)
        assertNull(FirmwarePackage.status(byteArrayOf(1, 0)))
    }

    @Test
    fun dashboardFromInfo() {
        val d = FirmwarePackage.dashboardFirmware(
            "EAM-NAV 2 icon=96x96x4 bond fw=2.0.6-dev.3 fwnum=2000006 var=e46-ashtray-p4-r3 fwup=2 panel=340")!!
        assertEquals(2, d.updateProtocol)
        assertEquals("2.0.6-dev.3", d.version)
        assertEquals(2000006L, d.number)
        assertEquals("e46-ashtray-p4-r3", d.variant)
        assertEquals(340, d.panel)
        assertTrue(d.updatable)
        assertFalse(d.custom)
        val c = FirmwarePackage.dashboardFirmware(
            "EAM-NAV 2 icon=96x96x4 bond fw=2.0.24-dev.2 fwnum=2000024 var=e46-ashtray-p4-r3 fwup=0 panel=340 clock=1 diag=2 build=custom")!!
        assertTrue(c.custom)
        assertFalse(c.updatable)
        assertEquals("3.4\" display", FirmwarePackage.describeDisplay(d))
        assertEquals("3.99\" display", FirmwarePackage.describeDisplay(d.copy(panel = 399)))
        assertEquals("e46-ashtray-p4", FirmwarePackage.describeDisplay(d.copy(variant = "e46-ashtray-p4", panel = null)))
        assertNull(FirmwarePackage.dashboardFirmware("EAM-NAV 2 icon=96x96x4 bond"))
        assertEquals(2, NavProtocol.infoVersion("EAM-NAV 2 icon=96x96x4 bond fw=2.0.6 fwnum=2000006 var=x fwup=1"))
    }
}
