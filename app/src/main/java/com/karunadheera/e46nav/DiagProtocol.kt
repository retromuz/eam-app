package com.karunadheera.e46nav

/**
 * The DIAG characteristic of docs/nav_ble_protocol.md, and what the app knows about the
 * control units on the car's K-Line: the dashboard only carries DS2 requests and replies.
 *
 * DS2 frames (both ways): address, length (whole frame), data, XOR checksum. A reply's
 * first data byte is its status: A0 = OK, A1 = busy, A2 = rejected, FF = not understood.
 */
object DiagProtocol {
    const val VERSION = 1

    // Reply results (byte 1 of a DIAG notification).
    const val OK = 0
    const val NO_ANSWER = 1
    const val NO_ECHO = 2
    const val BAD_LENGTH = 3
    const val CHECKSUM = 4
    const val REJECTED = 5
    const val BUSY = 0x10
    const val NOT_ALLOWED = 0x11
    const val ENGINE_RUNNING = 0x12
    const val LINK_OFF = 0x13

    // KWP2000 (the DSC MK60): identification, list the faults, clear them; detail: kwpDetail().
    val KWP_IDENT = byteArrayOf(0x1A, 0x80.toByte())
    val KWP_LIST = byteArrayOf(0x18, 0x02, 0xFF.toByte(), 0xFF.toByte())
    val KWP_CLEAR = byteArrayOf(0x14, 0xFF.toByte(), 0xFF.toByte())
    fun kwpDetail(code: Int) = byteArrayOf(0x17, (code shr 8).toByte(), code.toByte())

    val IDENT = byteArrayOf(0x00)
    val READ_FAULTS = byteArrayOf(0x04, 0x01)
    val CLEAR_FAULTS = byteArrayOf(0x05)

    fun resultText(result: Int): String = when (result) {
        OK -> "OK"
        NO_ANSWER -> "No answer"
        NO_ECHO -> "The dashboard's K-Line didn't hear its own request - check the wiring"
        BAD_LENGTH -> "Reply of an unexpected length"
        CHECKSUM -> "Reply checksum wrong"
        REJECTED -> "The control unit refused the request"
        BUSY -> "The dashboard is still busy with the last request"
        NOT_ALLOWED -> "The dashboard doesn't allow that request"
        ENGINE_RUNNING -> "Stop the engine first (ignition on, engine off)"
        LINK_OFF -> "The K-Line is off on the dashboard (Settings > DME link)"
        else -> "Error $result"
    }

    /** True if the dashboard's INFO text says it has DIAG ("diag=1"). */
    fun supported(info: String): Boolean = diagVersion(info) >= 1

    /** The dashboard's DIAG version from INFO ("diag=2": KWP2000 too), 0 without DIAG. */
    fun diagVersion(info: String): Int =
        info.split(' ').firstOrNull { it.startsWith("diag=") }?.substringAfter('=')?.toIntOrNull() ?: 0

    /** A DIAG write: version 1 for a short DS2 request (any firmware), else version 2. */
    fun encodeRequest(seq: Int, address: Int, request: ByteArray, kwp: Boolean = false): ByteArray {
        require(request.size in 1..4)
        if (!kwp && request.size <= 2) return byteArrayOf(VERSION.toByte(), seq.toByte(), address.toByte()) + request
        return byteArrayOf(2, seq.toByte(), address.toByte(), if (kwp) 1 else 0) + request
    }

    class Reply(val seq: Int, val result: Int, val data: ByteArray)

    /** Puts a reply's notifications back together (part numbers in byte 2, count in byte 3). */
    class Assembler {
        private var seq = -1
        private var parts = 0
        private var next = 0
        private var buf = ByteArray(0)

        /** The whole reply once its last part is in, else null. */
        fun add(n: ByteArray): Reply? {
            if (n.size < 4) return null
            val s = n[0].toInt() and 0xFF
            val result = n[1].toInt() and 0xFF
            val part = n[2].toInt() and 0xFF
            val count = n[3].toInt() and 0xFF
            if (part == 0) {
                seq = s
                parts = count
                next = 0
                buf = ByteArray(0)
            }
            if (s != seq || part != next || count != parts) {
                seq = -1  // a part went missing: drop the reply (the request times out)
                return null
            }
            buf += n.copyOfRange(4, n.size)
            next++
            if (next < parts) return null
            seq = -1
            return Reply(s, result, buf)
        }
    }

    /** How a control unit's fault memory is read and decoded (null: shown raw). */
    enum class Reader { MSS54, SMG2, EWS3, DSC_MK60, MRS4, ZKE5, ZKE5_S12, CVM_II, KOMBI46, LSZ_2, IHKA46_3, PDCACT, SM46C, NAVMK, RADIO, RLS_DS2, VM5IBUS, BM46WIDE }

    /**
     * A control unit the scan asks for; [address] is its DS2 address, [sgbd] its INPA
     * description file (assets/diag/<sgbd>.json holds its fault texts).
     */
    data class ControlUnit(
        val address: Int, val name: String, val sgbd: String? = null, val reader: Reader? = null,
        /** Talks BMW KWP2000 rather than DS2 (needs dashboard firmware with diag=2). */
        val kwp: Boolean = false,
    )

    /**
     * Who the scan asks, by DS2 address (E46). Only the units on the dashboard's K-Line wire
     * (OBD pin 7, the DME's) can answer; the rest stay silent.
     */
    /** The MS43's ID_BMW_NR (software families 430037-430069). */
    val MS43_PART_NUMBERS = setOf("7511570", "7519308", "7545150", "7551615")

    val UNITS = listOf(
        ControlUnit(0x12, "Engine (DME)", "mss54ds0", Reader.MSS54),
        ControlUnit(0x32, "Gearbox (SMG)", "smg2", Reader.SMG2),
        ControlUnit(0x44, "Immobiliser (EWS)", "ews3", Reader.EWS3),
        ControlUnit(0x29, "Stability control (DSC)", "dsc_mk60", Reader.DSC_MK60, kwp = true),
        ControlUnit(0x56, "Stability control (older DSC)"),
        ControlUnit(0x57, "Steering angle sensor"),
        ControlUnit(0xA4, "Airbag (MRS)"),
        ControlUnit(0x00, "Body module (GM5)"),
        ControlUnit(0x08, "Sunroof"),
        ControlUnit(0x9C, "Soft top (CVM)"),
        ControlUnit(0x80, "Instrument cluster (IKE)"),
        ControlUnit(0xD0, "Light module (LCM)"),
        ControlUnit(0x5B, "Climate control (IHKA)"),
        ControlUnit(0x60, "Parking sensors (PDC)"),
        ControlUnit(0x70, "Tyre pressure (RDC)"),
        ControlUnit(0x72, "Seat memory (driver)"),
        ControlUnit(0xDA, "Seat memory (passenger)"),
        ControlUnit(0x3B, "Navigation display (GT)"),
        ControlUnit(0xF0, "On-board monitor", "bm46wide", Reader.BM46WIDE),
        ControlUnit(0x7F, "Navigation computer"),
        ControlUnit(0x68, "Radio"),
        ControlUnit(0xC8, "Telephone"),
        ControlUnit(0xE8, "Rain / light sensor"),
        ControlUnit(0xBB, "TV module"),
        ControlUnit(0xED, "Video module (TV)"),
    )

    fun unitAt(address: Int): ControlUnit =
        UNITS.firstOrNull { it.address == address } ?: ControlUnit(address, "Unit %02X".format(address))

    /** A DS2 reply's status byte (A0 = OK), or -1. */
    fun status(reply: ByteArray): Int = if (reply.size >= 4) reply[2].toInt() and 0xFF else -1

    /** The identification text of an ident reply (printable bytes; the rest as '.'). */
    fun identText(reply: ByteArray, kwp: Boolean = false): String {
        val from = if (kwp) 6 else 3  // KWP2000: B8 F1 addr n 5A 80 ...
        if (reply.size < from + 2) return ""
        // Some units (the DSC) identify in binary, not text: show nothing rather than noise.
        val printable = (from until reply.size - 1).count { (reply[it].toInt() and 0xFF) in 0x20..0x7E }
        if (printable * 10 < (reply.size - 1 - from) * 6) return ""
        val sb = StringBuilder()
        for (i in from until reply.size - 1) {
            val c = reply[i].toInt() and 0xFF
            sb.append(if (c in 0x20..0x7E) c.toChar() else '.')
        }
        return sb.toString().trim('.', ' ').replace(Regex("\\.{3,}"), " ")
    }

    fun hex(b: ByteArray, from: Int = 0, to: Int = b.size): String =
        (from until to).joinToString(" ") { "%02X".format(b[it].toInt() and 0xFF) }

    // --- MSS54 (DME) fault memory, checked against INPA's report on this car ----------

    /**
     * A recorded condition: its name, unit and value = raw x [a] + [b]. SMG ones also have
     * a [type] (ubyte / ushort / sshort), a bit [mask] and a table of named values ([enumName]).
     */
    data class EnvDef(
        val de: String, val en: String, val unit: String, val a: Double, val b: Double,
        val type: String = "", val mask: Int = 0, val enumName: String = "",
    ) {
        fun value(raw: Int): Double = if (a == 0.0) raw * b else raw * a + b  // a few rows have the columns swapped
    }

    data class FaultDef(val de: String, val en: String, val env: List<Int>)

    /**
     * A control unit's fault texts, from its INPA description file (assets/diag/<sgbd>.json,
     * made by tools/prg): fault names by code, fault type texts, the table of which type text
     * each status bit means (per code; "XY" = any other code), and the recorded conditions.
     */
    class FaultTable(
        val faults: Map<Int, FaultDef>,
        val unknownFault: FaultDef?,
        val types: Map<Int, String>,
        val typeMatrix: Map<Int, List<Int>>,
        val defaultMatrix: List<Int>?,
        val env: Map<Int, EnvDef>,
        /** Named values ("FUMWELTTEXTE1": "01" -> "1st"; "XY" = any other). */
        val enums: Map<String, Map<String, String>> = emptyMap(),
        /** The status bits each type-matrix column pair stands for (null: bit 0, 1, 2 ...). */
        val typeMasks: List<Int>? = null,
    ) {
        fun fault(code: Int): FaultDef? = faults[code] ?: unknownFault

        /**
         * A stored 16-bit SMG value as INPA shows it: the name of its value, 0/1, or the
         * scaled number with its unit. Null for "not relevant" slots.
         */
        fun describeSmg(id: Int, raw16: Int): Pair<String, String>? {
            if (id == 0) return null
            val d = env[id] ?: return "Condition %02X".format(id) to "%04X".format(raw16)
            var v = when (d.type) {
                "ubyte" -> raw16 and 0xFF
                "sshort" -> raw16.toShort().toInt()
                else -> raw16 and 0xFFFF
            }
            if (d.mask != 0) v = v and d.mask
            val text = when {
                d.enumName.isNotEmpty() -> {
                    val e = enums[d.enumName].orEmpty()
                    e["%02X".format(v)] ?: e["%04X".format(v)] ?: e["XY"] ?: v.toString()
                }
                d.mask != 0 -> if (v != 0) "1" else "0"
                else -> (formatNumber(d.value(v)) + " " + d.unit).trimEnd()
            }
            return d.en to text
        }

        /** INPA's wording of a status byte: one text per column pair (bit 0 first), "--" ones left out. */
        fun typeTexts(code: Int, status: Int): List<String> {
            val m = typeMatrix[code] ?: defaultMatrix ?: return emptyList()
            val masks = typeMasks ?: (0 until 8).map { 1 shl it }
            val out = ArrayList<String>()
            for ((k, mask) in masks.withIndex()) {
                val idx = m.getOrNull(k * 2 + if ((status and mask) != 0) 1 else 0) ?: continue
                if (idx == 0) continue
                out.add(types[idx] ?: "Type %02X".format(idx))
            }
            return out
        }
    }

    /** One recorded condition of a fault: what it is and its value. */
    data class EnvValue(val id: Int, val raw: Int)

    /** One set of conditions stored with a fault (the first occurrence is set 0). */
    data class EnvSet(val values: List<EnvValue>, val hoursAgo: Double)

    data class DmeFault(val code: Int, val status: Int, val frequency: Int, val logistic: Int, val sets: List<EnvSet>)

    /** As INPA shows values: whole numbers plain, the rest to two decimals. */
    fun formatNumber(v: Double): String {
        if (v == Math.rint(v) && Math.abs(v) < 1e9) return v.toLong().toString()
        // Halves up, as INPA (11.925 V -> 11.93): the nudge undoes binary floating point
        // landing just below the half (477 x 0.025 = 11.92499...).
        val r = Math.copySign(Math.floor(Math.abs(v) * 100 + 0.5 + 1e-7) / 100, v)
        return "%.2f".format(java.util.Locale.ROOT, r).trimEnd('0').trimEnd('.')
    }

    const val DME_RECORD_BYTES = 22

    /**
     * The reply to 04 01: 12 len A0 count, then count records of 22 bytes: [0] code (INPA
     * shows it in decimal), [1] status (bits explained by the type table), [2] how often,
     * [3] logistic counter, then three condition sets of 6 bytes, first occurrence first:
     * the fault's four conditions (FaultDef.env), a byte not known yet, and when:
     * (100 - x) x 0.1 operating hours ago. Null if it isn't such a reply.
     */
    fun parseDmeFaults(reply: ByteArray, table: FaultTable?): List<DmeFault>? {
        if (reply.size < 5 || status(reply) != 0xA0 || (reply[1].toInt() and 0xFF) != reply.size) return null
        val count = reply[3].toInt() and 0xFF
        if (4 + count * DME_RECORD_BYTES + 1 > reply.size) return null
        return (0 until count).map { i ->
            val r = 4 + i * DME_RECORD_BYTES
            fun u(k: Int) = reply[r + k].toInt() and 0xFF
            val code = u(0)
            val ids = table?.fault(code)?.env?.takeIf { it.size == 4 } ?: listOf(0x00, 0x01, 0x02, 0x03)
            DmeFault(
                code = code, status = u(1), frequency = u(2), logistic = u(3),
                sets = (0 until 3).map { k ->
                    val e = 4 + k * 6
                    EnvSet(
                        values = (0 until 4).map { j -> EnvValue(ids[j], u(e + j)) },
                        hoursAgo = if (u(e + 5) <= 100) (100 - u(e + 5)) * 0.1 else 0.0,
                    )
                },
            )
        }
    }

    // --- SMG II fault memory, from INPA's FS_LESEN job in SMG2.prg ----------------------

    /** One SMG fault: three sets of ten stored 16-bit values (first occurrence first). */
    data class SmgFault(val code: Int, val status: Int, val frequency: Int, val sets: List<List<Int>>)

    const val SMG_RECORD_BYTES = 64

    /** The fault count byte of a reply (SMG: in every 04 nn reply; EWS: the 04 00 reply), or null. */
    /**
     * The description file INPA would use for [unit], picked from its identification reply
     * the way INPA's group file does (D_00A4 for the airbag: byte 9 of the reply, 9 = MRS4).
     * Units decoded for one variant only get no reader for the others, so their replies
     * are shown raw rather than decoded with the wrong table.
     */
    fun variantOf(unit: ControlUnit, ident: ByteArray?): ControlUnit = when (unit.address) {
        // The DME: the M54 cars' MS43 (by its part number, the ident's first 7 characters)
        // has other fault codes than the M3's MSS54, so its faults are shown raw.
        0x12 -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 &&
            String(ident, 3, 7, Charsets.US_ASCII) in MS43_PART_NUMBERS)
            unit.copy(name = "Engine (DME, MS43)", sgbd = null, reader = null) else unit
        0xA4 -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && (ident[9].toInt() and 0xFF) == 9)
            unit.copy(sgbd = "mrs4", reader = Reader.MRS4) else unit
        // D_0000: byte 9 picks ZKE5_S12 (45 46 55 56) or ZKE5 (40 41 42 50 51 52); both read the
        // same way and share one table (ZKE5's codes are a subset of ZKE5_S12's).
        0x00 -> when (ident?.takeIf { it.size > 10 && status(it) == 0xA0 }?.let { it[9].toInt() and 0xFF }) {
            0x45, 0x46, 0x55, 0x56 -> unit.copy(sgbd = "zke5", reader = Reader.ZKE5_S12)
            0x40, 0x41, 0x42, 0x50, 0x51, 0x52 -> unit.copy(sgbd = "zke5", reader = Reader.ZKE5)
            else -> unit
        }
        // D_0080: byte 9 is the diagnosis index in BCD; 48-53 = KOMBI46, 54-64 = KOMBI46R.
        0x80 -> when (ident?.takeIf { it.size > 10 && status(it) == 0xA0 }?.let { bcd(it[9].toInt() and 0xFF) }) {
            in 48..53 -> unit.copy(sgbd = "kombi46", reader = Reader.KOMBI46)
            in 54..64 -> unit.copy(sgbd = "kombi46r", reader = Reader.KOMBI46)
            else -> unit
        }
        // D_00D0: byte 9 is the diagnosis index; 30 = LSZ_2 (20-2F would be LSZ, not decoded).
        0xD0 -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && (ident[9].toInt() and 0xFF) == 0x30)
            unit.copy(sgbd = "lsz_2", reader = Reader.LSZ_2) else unit
        // D_005B: byte 9 = 51 is IHKA46_3 (48 IHKA46 and 49/50 IHKA46_2 number their faults
        // differently: not decoded).
        0x5B -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && (ident[9].toInt() and 0xFF) == 51)
            unit.copy(sgbd = "ihka46_3", reader = Reader.IHKA46_3) else unit
        // D_0060: byte 9 = 01 is PDCACT (00 would be PDCE38, not decoded).
        0x60 -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && (ident[9].toInt() and 0xFF) == 0x01)
            unit.copy(sgbd = "pdcact", reader = Reader.PDCACT) else unit
        // D_0072: byte 9 = 10-1F is the SM46C family (SM46C_4/4M/5/5M: INPA tells them apart
        // by reading the seat's memory, but their faults read the same way). The passenger
        // seat (DA) is the same unit at its own address.
        0x72, 0xDA -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && (ident[9].toInt() and 0xF0) == 0x10)
            unit.copy(sgbd = "sm46c", reader = Reader.SM46C) else unit
        // D_007F: the identification is text; its characters 11-12 (reply [14..15]) give the
        // generation: 4 NAVMK3, 5 NAVMK4, 6 NAVMK4_2, which share their fault tables.
        0x7F -> if (ident != null && ident.size > 16 && status(ident) == 0xA0 &&
            String(ident, 14, 2, Charsets.US_ASCII).toIntOrNull() in 4..6)
            unit.copy(sgbd = "navmk", reader = Reader.NAVMK) else unit
        // D_0068: byte 9 below 50 (hex) is RADIO, from 50 RAD_83 (not decoded).
        0x68 -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && (ident[9].toInt() and 0xFF) < 0x50)
            unit.copy(sgbd = "radio", reader = Reader.RADIO) else unit
        // D_00E8: byte 9 in BCD; from 10 RLS_DS2, below that AIC (not decoded).
        0xE8 -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && bcd(ident[9].toInt() and 0xFF) >= 10)
            unit.copy(sgbd = "rls_ds2", reader = Reader.RLS_DS2) else unit
        // D_00ED: byte 9 = 05 is VM5IBUS (the other video modules are not decoded).
        0xED -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && (ident[9].toInt() and 0xFF) == 0x05)
            unit.copy(sgbd = "vm5ibus", reader = Reader.VM5IBUS) else unit
        // D_009C: byte 9 is the diagnosis index, 01 = CVM_II.
        0x9C -> if (ident != null && ident.size > 10 && status(ident) == 0xA0 && (ident[9].toInt() and 0xFF) == 0x01)
            unit.copy(sgbd = "cvm_ii", reader = Reader.CVM_II) else unit
        else -> unit
    }

    /** The requests that clear [unit]'s fault memory, in order, as its INPA FS_LOESCHEN sends them. */
    fun clearRequests(unit: ControlUnit): List<ByteArray> =
        if (unit.reader == Reader.LSZ_2) (1..LSZ_BLOCKS).map { byteArrayOf(0x05, it.toByte()) }  // one per block
        else listOf(clearRequest(unit))

    /** The request that clears [unit]'s fault memory, as its INPA FS_LOESCHEN sends it. */
    fun clearRequest(unit: ControlUnit): ByteArray = when {
        unit.kwp -> KWP_CLEAR
        unit.reader == Reader.ZKE5 || unit.reader == Reader.ZKE5_S12 || unit.reader == Reader.CVM_II ->
            byteArrayOf(0x05, 0x00, 0x00)
        else -> CLEAR_FAULTS
    }

    private fun bcd(b: Int): Int = (b shr 4) * 10 + (b and 0x0F)

    // --- Instrument cluster KOMBI46 / KOMBI46R ------------------------------------------

    data class KombiFault(val code: Int, val status: Int, val frequency: Int)

    /** Most faults the cluster reports (INPA caps the count at this). */
    const val KOMBI_MAX_FAULTS = 5

    /**
     * As INPA reads it: 04 01 answers 80 len A0 count, then five records of three bytes
     * from [4]: the code, the status (one type text per bit, the table's typeMasks), the
     * frequency. Null if it isn't such a reply.
     */
    fun parseKombi(reply: ByteArray): List<KombiFault>? {
        val n = minOf(smgFaultCount(reply) ?: return null, KOMBI_MAX_FAULTS)
        if (reply.size < 4 + 3 * n + 1) return null
        return (0 until n).map { i ->
            val at = 4 + 3 * i
            KombiFault(reply[at].toInt() and 0xFF, reply[at + 1].toInt() and 0xFF, reply[at + 2].toInt() and 0xFF)
        }
    }

    // --- Video module VM5IBUS ------------------------------------------------------------

    /** Most faults INPA reads from the video module (FF reads this many too). */
    const val VM5_MAX_FAULTS = 16

    /** As INPA reads it: 04 01 answers ED len A0 count, then two bytes per fault from [4]: the code and the frequency. */
    fun parseVm5(reply: ByteArray, max: Int = VM5_MAX_FAULTS): List<EwsFault>? {
        val n = minOf(smgFaultCount(reply) ?: return null, max)
        if (reply.size < 4 + 2 * n + 1) return null
        return (0 until n).map { i -> EwsFault(reply[4 + 2 * i].toInt() and 0xFF, reply[5 + 2 * i].toInt() and 0xFF, false) }
    }

    /** The on-board monitor (BM46WIDE, address F0) reads like the video module, at most 12 faults. */
    const val BM46_MAX_FAULTS = 12

    // --- Rain / light sensor RLS_DS2 ---------------------------------------------------

    /** INPA reads the rain / light sensor with a plain 04. */
    val RLS_READ = byteArrayOf(0x04)

    /**
     * As INPA reads it: the top four bits of [4] are one fault, named as a combination (10
     * light sensor hardware, 20 not coded, 40 no optical initialisation, 80 hardware); 0 is
     * none. Its frequency: 80 -> [5] high nibble, 40 -> [5] low, 20 -> [6] high, 10 -> [6]
     * low, a combination -> 1. Null if it isn't such a reply.
     */
    fun parseRls(reply: ByteArray): List<EwsFault>? {
        if (reply.size < 8 || status(reply) != 0xA0) return null
        val code = reply[4].toInt() and 0xF0
        if (code == 0) return emptyList()
        val b5 = reply[5].toInt() and 0xFF
        val b6 = reply[6].toInt() and 0xFF
        val freq = when (code) {
            0x80 -> b5 shr 4
            0x40 -> b5 and 0x0F
            0x20 -> b6 shr 4
            0x10 -> b6 and 0x0F
            else -> 1
        }
        return listOf(EwsFault(code, freq, false))
    }

    // --- Radio RADIO -----------------------------------------------------------------------

    /** Most faults INPA reads from the radio. */
    const val RADIO_MAX_FAULTS = 15

    /**
     * As INPA reads it: 04 01 answers 68 len A0 count (FF: INPA reads 15), then two bytes per fault
     * from [4]: a raw code and the info byte (frequency in the low five bits, bit 5 present
     * now). INPA's fault number: raw 0 is 2 (aerial supply) when the info's top bits are
     * 10, else 0 (energy saving mode); any other raw code is raw + 2.
     */
    fun parseRadio(reply: ByteArray): List<EwsFault>? {
        val count = minOf(smgFaultCount(reply) ?: return null, RADIO_MAX_FAULTS)  // FF too
        if (reply.size < 4 + 2 * count + 1) return null
        return (0 until count).map { i ->
            val raw = reply[4 + 2 * i].toInt() and 0xFF
            val info = reply[5 + 2 * i].toInt() and 0xFF
            val code = if (raw == 0) (if ((info and 0xC0) == 0x80) 2 else 0) else raw + 2
            EwsFault(code, info and 0x1F, (info and 0x20) != 0)
        }
    }

    // --- Navigation computer NAVMK3 / NAVMK4 / NAVMK4_2 -------------------------------

    /** INPA asks 04 01 again while the unit answers busy (A1), up to this many times. */
    const val NAVMK_TRIES = 50

    /**
     * As INPA reads it: 04 01 answers 7F len A0 count (FF: read 5), then three bytes per
     * fault from [4]: the code, the type (00 not present now, 40 present now: KombiFault
     * status, looked up as is), the frequency.
     */
    fun parseNavmk(reply: ByteArray): List<KombiFault>? {
        var n = smgFaultCount(reply) ?: return null
        if (n == 0xFF) n = 5
        if (reply.size < 4 + 3 * n + 1) return null
        return (0 until n).map { i ->
            val at = 4 + 3 * i
            KombiFault(reply[at].toInt() and 0xFF, reply[at + 1].toInt() and 0xFF, reply[at + 2].toInt() and 0xFF)
        }
    }

    // --- Seat memory SM46C ---------------------------------------------------------------

    /** Faults per reply: 04 01 has the first six, 04 07 the next six. */
    const val SM46C_BLOCK = 6
    const val SM46C_MAX_FAULTS = 12

    /**
     * As INPA reads it: 04 00 answers 72 len A0 count (INPA caps it at 12); with faults,
     * 04 01 (and 04 07 for 7-12) has two bytes per fault from [4]: the code, then the
     * frequency (low five bits) with bit 5 = static.
     */
    fun parseSm46c(count: ByteArray, blocks: List<ByteArray>): List<EwsFault>? {
        val n = minOf(smgFaultCount(count) ?: return null, SM46C_MAX_FAULTS)
        return (0 until n).map { i ->
            val b = blocks.getOrNull(i / SM46C_BLOCK) ?: return null
            val at = 4 + 2 * (i % SM46C_BLOCK)
            if (status(b) != 0xA0 || b.size < at + 2 + 1) return null
            val info = b[at + 1].toInt() and 0xFF
            EwsFault(b[at].toInt() and 0xFF, info and 0x1F, (info and 0x20) != 0)
        }
    }

    // --- Park distance control PDCACT, checked against INPA's PDCACT report -----------

    /**
     * As INPA reads it: 04 01 answers 60 len A0 count, then a slot of three bytes per part
     * from [4] (x, status, frequency); 04 02 the same for the second group. Slot k of
     * block b (from 1) is fault code 16 x b + k; a slot whose frequency is 0 holds no fault,
     * and with count 0 there are none. INPA shows "intermittent" (bit 80) only without
     * "present now" (bit 40), so 80 is dropped when 40 is set. Null if it isn't such a reply.
     */
    fun parsePdc(blocks: List<ByteArray>): List<KombiFault>? {
        val first = blocks.firstOrNull() ?: return null
        if ((smgFaultCount(first) ?: return null) == 0) return emptyList()
        val out = ArrayList<KombiFault>()
        for ((b, r) in blocks.withIndex()) {
            if (status(r) != 0xA0) return null
            var at = 4
            while (at + 2 < r.size - 1) {
                val freq = r[at + 2].toInt() and 0xFF
                if (freq > 0) {
                    var st = r[at + 1].toInt() and 0xFF
                    if ((st and 0x40) != 0) st = st and 0x80.inv()
                    out.add(KombiFault(16 * (b + 1) + (at - 4) / 3, st, freq))
                }
                at += 3
            }
        }
        return out
    }

    // --- Climate control IHKA46_3 --------------------------------------------------------

    /** Most faults the climate control keeps: two per reply, in 04 01, 04 03 and 04 05. */
    const val IHKA_MAX_FAULTS = 6
    val IHKA_REQUESTS = listOf(0x01, 0x03, 0x05)

    /**
     * As INPA reads it: 04 01 answers 5B len A0 count, then up to two 10-byte records from
     * [4] and [14]: [0] the code, [1] status (one type text per bit, the table's typeMasks),
     * [2] the frequency. Faults 3-4 come in 04 03 and 5-6 in 04 05, laid out the same way.
     */
    fun parseIhka(blocks: List<ByteArray>): List<KombiFault>? {
        val first = blocks.firstOrNull() ?: return null
        val n = minOf(smgFaultCount(first) ?: return null, IHKA_MAX_FAULTS)
        return (0 until n).map { i ->
            val b = blocks.getOrNull(i / 2) ?: return null
            val at = 4 + 10 * (i % 2)
            if (status(b) != 0xA0 || b.size < at + 10 + 1) return null
            KombiFault(b[at].toInt() and 0xFF, b[at + 1].toInt() and 0xFF, b[at + 2].toInt() and 0xFF)
        }
    }

    // --- Light module LSZ_2, checked against INPA's LSZ_2 report -------------------------

    /** The light module keeps its faults in eight blocks, read with 04 01 ... 04 08. */
    const val LSZ_BLOCKS = 8

    /**
     * As INPA reads it: 04 00 answers D0 len A0 count (all blocks); each block's reply is
     * D0 len A0 n, then n faults of two bytes from [4]: the code, then the frequency (low
     * five bits) with bit 5 = present now (EwsFault.static). Null if a block doesn't add up.
     */
    fun parseLsz(blocks: List<ByteArray>): List<EwsFault>? {
        val out = ArrayList<EwsFault>()
        for (b in blocks) {
            val n = smgFaultCount(b) ?: return null
            if (b.size < 4 + 2 * n + 1) return null
            for (i in 0 until n) {
                val info = b[5 + 2 * i].toInt() and 0xFF
                out.add(EwsFault(b[4 + 2 * i].toInt() and 0xFF, info and 0x1F, (info and 0x20) != 0))
            }
        }
        return out
    }

    // --- Soft top CVM_II, checked against INPA's CVM_II report --------------------------

    /** [outsideC]: the outside temperature when the fault was stored. */
    data class CvmFault(val code: Int, val frequency: Int, val static: Boolean, val outsideC: Int)

    /** Faults per reply: 04 01 has the first ten, 04 02 the next ten. */
    const val CVM_BLOCK = 10
    const val CVM_MAX_FAULTS = 2 * CVM_BLOCK

    /** INPA's outside temperature: the byte as is below 64, else (byte and 7F) - 127. */
    fun cvmTemperature(b: Int): Int = if ((b shr 6) != 0) (b and 0x7F) - 127 else b

    /**
     * As INPA reads it: 04 00 answers 9C len A0 count, [4] week and [5] year the memory was
     * last cleared; 04 01 (and 04 02 for faults 11-20) then have three bytes per fault from
     * [4]: the code, the frequency (low five bits) with bit 5 = static, the temperature.
     */
    fun parseCvm(count: ByteArray, blocks: List<ByteArray>): List<CvmFault>? {
        val n = smgFaultCount(count) ?: return null
        val out = ArrayList<CvmFault>()
        for (i in 0 until n) {
            val block = blocks.getOrNull(i / CVM_BLOCK) ?: return null
            val at = 4 + 3 * (i % CVM_BLOCK)
            if (status(block) != 0xA0 || at + 2 >= block.size - 1) return null
            val info = block[at + 1].toInt() and 0xFF
            out.add(CvmFault(block[at].toInt() and 0xFF, info and 0x1F, (info and 0x20) != 0,
                cvmTemperature(block[at + 2].toInt() and 0xFF)))
        }
        return out
    }

    // --- Body module ZKE5 / ZKE5_S12 (GM5), checked against INPA's ZKE5_S12 report -------

    /** Faults in the reply to 04 00 itself; any more come in the reply to 04 01. */
    const val ZKE5_FIRST_BLOCK = 14

    /**
     * As INPA reads it: 04 00 answers 00 len A0 count, [4] week and [5] year the memory was
     * last cleared, then two bytes per fault from [6] (the code, then the frequency in the
     * low five bits and bit 5 for static), up to 14. More than 14: the rest come in the
     * reply to 04 01, from [3]. ZKE5_S12 leaves out an intermittent "energy saving mode
     * set" (code 04), as INPA does. Null if the replies don't add up.
     */
    fun parseZke5(first: ByteArray, more: ByteArray?, s12: Boolean): List<EwsFault>? {
        val n = smgFaultCount(first) ?: return null
        val out = ArrayList<EwsFault>()
        for (i in 0 until n) {
            val (src, at) = if (i < ZKE5_FIRST_BLOCK) first to 6 + 2 * i else (more ?: return null) to 3 + 2 * (i - ZKE5_FIRST_BLOCK)
            if (at + 1 >= src.size - 1) return null  // the last byte is the checksum
            val code = src[at].toInt() and 0xFF
            val info = src[at + 1].toInt() and 0xFF
            val static = (info and 0x20) != 0
            if (s12 && code == 0x04 && !static) continue
            out.add(EwsFault(code, info and 0x1F, static))
        }
        return out
    }

    // --- Airbag MRS4, checked against INPA's MRS4 report ---------------------------------

    /** [clockStart]/[clockEnd]: the airbag's fault clock (seconds) when it started / ended. */
    data class MrsFault(val code: Int, val status: Int, val frequency: Int, val clockStart: Long, val clockEnd: Long)

    /** Most faults INPA reads (more is an ERROR_COUNTER). */
    const val MRS4_MAX_FAULTS = 10

    /**
     * The reply to 04 nn (fault nn, from 1): A4 len A0 x, then [4] code (INPA shows it in
     * decimal), [5] status (bit n -> type text, FARTMATRIX), [6] frequency, [7..9] and
     * [10..12] the fault clock at start and end, 24-bit big-endian. The count comes from
     * 04 00 (A4 05 A0 count xor, as smgFaultCount).
     */
    fun parseMrs4Fault(reply: ByteArray): MrsFault? {
        if (reply.size < 14 || status(reply) != 0xA0) return null
        fun u(i: Int) = reply[i].toInt() and 0xFF
        fun u24(i: Int) = (u(i).toLong() shl 16) or (u(i + 1).toLong() shl 8) or u(i + 2).toLong()
        return MrsFault(u(4), u(5), u(6), u24(7), u24(10))
    }

    fun smgFaultCount(reply: ByteArray): Int? =
        if (reply.size >= 5 && status(reply) == 0xA0) reply[3].toInt() and 0xFF else null

    /**
     * The reply to 04 nn (fault nn, from 1): 32 len A0, then a 64-byte record: [0] number of
     * faults, [1] fault code, [2] status (bit n -> type text, FARTMATRIX), [3] frequency
     * (+40 when above 40: INPA shows x - 40, else 1), then three sets of ten values, two
     * bytes each, high byte first (one-byte values in the low byte). Null if it isn't one.
     */
    fun parseSmgFault(reply: ByteArray): SmgFault? {
        // Exactly one record: an automatic's gearbox unit (EGS) answers at the same address differently.
        if (reply.size != 3 + SMG_RECORD_BYTES + 1 || status(reply) != 0xA0) return null
        fun u(k: Int) = reply[3 + k].toInt() and 0xFF
        val hfk = u(3)
        return SmgFault(
            code = u(1), status = u(2), frequency = if (hfk > 40) hfk - 40 else 1,
            sets = (0 until 3).map { s -> (0 until 10).map { j -> (u(4 + s * 20 + j * 2) shl 8) or u(5 + s * 20 + j * 2) } },
        )
    }

    // --- EWS3 fault memory, from INPA's FS_LESEN job in EWS3.prg / EWS3D.prg -----------

    /** One EWS fault: code, how often, and static (true) or intermittent. */
    data class EwsFault(val code: Int, val frequency: Int, val static: Boolean)

    /**
     * As INPA reads it: 04 00 answers 44 len A0 <number of faults> ..., then 04 01 answers
     * 44 len A0 x, followed by two bytes per fault: the code, then the frequency (low five
     * bits) and bit 5 set for a static fault. [list] is null when there are no faults.
     */
    fun parseEws3(count: ByteArray, list: ByteArray?): List<EwsFault>? {
        val n = smgFaultCount(count) ?: return null
        if (n == 0) return emptyList()
        if (list == null || status(list) != 0xA0 || list.size < 4 + 2 * n + 1) return null
        return (0 until n).map { i ->
            val info = list[5 + 2 * i].toInt() and 0xFF
            EwsFault(code = list[4 + 2 * i].toInt() and 0xFF, frequency = info and 0x1F, static = (info and 0x20) != 0)
        }
    }

    // --- DSC MK60 (KWP2000), checked against INPA's DSC_MK60 report and its traffic ------

    /**
     * One DSC fault from its details (17 hi lo -> B8 F1 29 n 57 01 <11 bytes>): code
     * (INPA shows it in hex), status (KWP2000 statusOfDTC: bit 7 warning lamp, bit 6
     * present now), frequency, logistic counter, odometer (/10 km, FFFF unknown), speed
     * and switches at the time: [0] bit 0 brake light switch, bit 3 DSC on, bit 5 brake
     * pressure; [2] bit 2 RTA, bit 3 run-up mode.
     */
    data class DscFault(
        val code: Int, val status: Int, val frequency: Int, val logistic: Int,
        val odometerKm: Int?, val speedKmh: Int, val flags: List<Int>,
    ) {
        val present: Boolean get() = (status and 0x40) != 0
        val warningLamp: Boolean get() = (status and 0x80) != 0
    }

    const val DSC_MAX_DETAILS = 12

    /** The fault codes in a reply to 18 02 FF FF (B8 F1 29 n 58 count (hi lo status) x count), or null. */
    fun parseDscList(reply: ByteArray): List<Int>? {
        if (reply.size < 7 || (reply[4].toInt() and 0xFF) != 0x58) return null
        val count = reply[5].toInt() and 0xFF
        if (reply.size < 6 + 3 * count + 1) return null
        return (0 until count).map { i -> ((reply[6 + 3 * i].toInt() and 0xFF) shl 8) or (reply[7 + 3 * i].toInt() and 0xFF) }
    }

    /** A fault's details (reply to 17 hi lo), or null. */
    fun parseDscDetail(reply: ByteArray): DscFault? {
        if (reply.size < 6 + 11 + 1 || (reply[4].toInt() and 0xFF) != 0x57) return null
        fun u(k: Int) = reply[6 + k].toInt() and 0xFF
        val km10 = (u(5) shl 8) or u(6)
        return DscFault(
            code = (u(0) shl 8) or u(1), status = u(2), frequency = u(3), logistic = u(4),
            odometerKm = if (km10 == 0xFFFF) null else km10 * 10, speedKmh = u(7),
            flags = listOf(u(8), u(9), u(10)),
        )
    }

    /**
     * A DSC status byte (KWP2000 statusOfDTC) as INPA words it (DSC_MK60.prg FARTTEXTE):
     * the symptom (bits 0-3), whether the test conditions were met (bit 4), whether it is
     * present and stored (bits 5-6), and the warning lamp (bit 7).
     */
    fun dscStatusTexts(status: Int): List<String> {
        val out = ArrayList<String>()
        if ((status and 0x0F) == 0) out.add("No matching symptom")
        if ((status and 0x01) != 0) out.add("Signal or value above threshold")
        if ((status and 0x02) != 0) out.add("Signal or value below threshold")
        if ((status and 0x04) != 0) out.add("No signal or value")
        if ((status and 0x08) != 0) out.add("Implausible signal or value")
        out.add(when ((status shr 5) and 0x03) {
            0 -> "Not occurred so far"
            1 -> "Not present now, but stored"
            2 -> "Present now, not stored yet (debouncing)"
            else -> "Present now and stored"
        })
        out.add(if ((status and 0x10) != 0) "Test conditions not met yet" else "Test conditions met")
        out.add(if ((status and 0x80) != 0) "Would light a warning lamp" else "Would not light a warning lamp")
        return out
    }

    /**
     * The switches and interventions recorded with a DSC fault that were active
     * (DSC_MK60.prg FUMWELTTEXTE: DIGITAL1 in [0], DIGITAL2 in [1..2], high byte first).
     */
    fun dscActiveSwitches(flags: List<Int>): List<String> {
        val d1 = flags.getOrElse(0) { 0 }
        val d2 = (flags.getOrElse(1) { 0 } shl 8) or flags.getOrElse(2) { 0 }
        val one = listOf(0x01 to "Brake light switch", 0x04 to "Brake fluid switch",
            0x08 to "ASC/DSC on (button)", 0x20 to "Brake pressure detected")
        val two = listOf(0x0100 to "ABS intervention", 0x0200 to "ASC intervention (brake)",
            0x0400 to "ASC intervention (engine)", 0x0800 to "GMR intervention (brake)",
            0x1000 to "GMR intervention (engine)", 0x2000 to "CBC intervention", 0x4000 to "MSR intervention",
            0x8000 to "TDR intervention", 0x0001 to "SDR intervention", 0x0002 to "DBC intervention",
            0x0004 to "RTA active", 0x0008 to "Run-up mode")
        return one.filter { (d1 and it.first) != 0 }.map { it.second } + two.filter { (d2 and it.first) != 0 }.map { it.second }
    }
}
