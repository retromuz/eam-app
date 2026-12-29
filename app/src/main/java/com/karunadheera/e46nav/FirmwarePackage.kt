package com.karunadheera.e46nav

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Dashboard firmware updates over Bluetooth - the "Firmware update" part of
 * docs/nav_ble_protocol.md. Pure Kotlin, no Android types, so it is unit-tested on the JVM.
 *
 * A release from cnest.io is one .eamfw file: a signed header listing an image for every
 * kind of unit (board revision x display), then the images. The app sends a unit only the
 * signed header and that unit's own image; the unit checks the signature and the image's
 * SHA-256 itself before it switches to the new firmware.
 */
object FirmwarePackage {
    private val MAGIC = byteArrayOf('E'.code.toByte(), 'A'.code.toByte(), 'M'.code.toByte(),
        'F'.code.toByte(), 'W'.code.toByte(), 0, 1, 0)
    private const val HEAD_SIZE = 60
    private const val ENTRY_SIZE = 64
    private const val MAX_IMAGES = 16
    private const val MAX_SIG = 80

    // FW_CTRL writes and the status notifications.
    const val OP_BEGIN = 1
    const val OP_ABORT = 2
    const val FLAG_RESEND = 0x01

    enum class Phase { IDLE, RECEIVING, DONE, FAILED }

    data class Entry(val name: String, val offset: Int, val size: Int, val sha256: ByteArray)

    /** A parsed .eamfw file. [header] is the signed part: the header and the signature. */
    class Release(val version: String, val number: Long, val git: String, val header: ByteArray,
                  val entries: List<Entry>, private val file: ByteArray) {
        fun entry(variant: String): Entry? = entries.firstOrNull { it.name == variant }

        /** The image for [entry], checked against the SHA-256 in the header. */
        fun image(entry: Entry): ByteArray {
            val img = file.copyOfRange(entry.offset, entry.offset + entry.size)
            require(MessageDigest.getInstance("SHA-256").digest(img).contentEquals(entry.sha256)) {
                "The firmware file is damaged (image check failed)"
            }
            return img
        }
    }

    /** Parses a .eamfw file's layout (scripts/make_release.py). The signature is the unit's to check. */
    fun parse(file: ByteArray): Release {
        require(file.size >= HEAD_SIZE + 4 && file.copyOfRange(0, 8).contentEquals(MAGIC)) {
            "Not an EAM firmware file"
        }
        val b = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)
        val headerLen = b.getInt(8)
        val number = b.getInt(12).toLong() and 0xFFFFFFFFL
        val version = cString(file, 16, 24)
        val git = cString(file, 40, 16)
        val count = b.getInt(56)
        require(count in 1..MAX_IMAGES && headerLen == HEAD_SIZE + ENTRY_SIZE * count) { "Unknown firmware file format" }
        require(file.size >= headerLen + 4) { "Firmware file too short" }
        val sigLen = b.getInt(headerLen)
        require(sigLen in 1..MAX_SIG && file.size >= headerLen + 4 + sigLen) { "Firmware file has no signature" }
        val signed = headerLen + 4 + sigLen
        val entries = (0 until count).map { i ->
            val e = HEAD_SIZE + i * ENTRY_SIZE
            val offset = b.getInt(e + 24)
            val size = b.getInt(e + 28)
            require(size > 0 && offset >= signed && offset.toLong() + size <= file.size) { "Firmware file truncated" }
            Entry(cString(file, e, 24), offset, size, file.copyOfRange(e + 32, e + 64))
        }
        return Release(version, number, git, file.copyOfRange(0, signed), entries, file)
    }

    private fun cString(b: ByteArray, at: Int, max: Int): String {
        var n = 0
        while (n < max && b[at + n] != 0.toByte()) n++
        return String(b, at, n, Charsets.US_ASCII)
    }

    /** FW_CTRL BEGIN: the signed header's length (u16) and the image's size (u32). */
    fun begin(headerLen: Int, imageSize: Int): ByteArray =
        ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .put(OP_BEGIN.toByte()).putShort(headerLen.toShort()).putInt(imageSize).array()

    fun abort(): ByteArray = byteArrayOf(OP_ABORT.toByte())

    /**
     * FW_DATA: u32 offset in the stream (signed header, then image), then the bytes, then -
     * with [withCrc] (update protocol 2) - a CRC-32 of everything before it.
     */
    fun data(stream: ByteArray, offset: Int, maxBytes: Int, withCrc: Boolean = true): ByteArray {
        val n = minOf(maxBytes, stream.size - offset)
        val out = ByteArray(4 + n + if (withCrc) 4 else 0)
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(offset)
        System.arraycopy(stream, offset, out, 4, n)
        if (withCrc) {
            val crc = java.util.zip.CRC32()
            crc.update(out, 0, 4 + n)
            b.putInt(4 + n, crc.value.toInt())
        }
        return out
    }

    /** Stream bytes in a piece (offset, bytes, checksum). */
    fun pieceBytes(piece: ByteArray, withCrc: Boolean): Int = piece.size - 4 - if (withCrc) 4 else 0

    /** A FW_CTRL notification: where the unit is. */
    data class Status(val phase: Phase, val resend: Boolean, val percent: Int, val next: Long, val error: String)

    fun status(value: ByteArray): Status? {
        if (value.size < 7) return null
        val phase = Phase.values().getOrNull(value[0].toInt() and 0xFF) ?: return null
        val next = ByteBuffer.wrap(value, 3, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        val error = String(value, 7, value.size - 7, Charsets.US_ASCII)
        return Status(phase, (value[1].toInt() and FLAG_RESEND) != 0, value[2].toInt() and 0xFF, next, error)
    }

    /**
     * What the dashboard runs, from INFO (`fw=2.0.5 fwnum=2000005 var=... fwup=2 panel=340`).
     * [updateProtocol]: 0 none, 1 pieces without a checksum, 2 pieces with a CRC-32.
     * [panel]: the display set in the dashboard's flash (340 or 399), null if not reported.
     * [custom]: `build=custom`, a firmware someone built themselves rather than CNEST's
     * release; it takes no updates from the phone (it reports `fwup=0` too).
     */
    data class DashboardFirmware(
        val version: String, val number: Long, val variant: String, val updateProtocol: Int,
        val panel: Int? = null, val custom: Boolean = false,
    ) {
        val updatable: Boolean get() = updateProtocol in 1..2
    }

    fun dashboardFirmware(info: String): DashboardFirmware? {
        val fields = info.split(' ').mapNotNull { f ->
            val i = f.indexOf('=')
            if (i > 0) f.substring(0, i) to f.substring(i + 1) else null
        }.toMap()
        val version = fields["fw"] ?: return null
        val number = fields["fwnum"]?.toLongOrNull() ?: return null
        val variant = fields["var"] ?: return null
        return DashboardFirmware(version, number, variant, fields["fwup"]?.toIntOrNull() ?: 0,
            fields["panel"]?.toIntOrNull(), fields["build"] == "custom")
    }

    /** The dashboard's display, for people: from `panel=` (the build name no longer says). */
    fun describeDisplay(dash: DashboardFirmware): String = when (dash.panel) {
        340 -> "3.4\" display"
        399 -> "3.99\" display"
        else -> dash.variant
    }
}
