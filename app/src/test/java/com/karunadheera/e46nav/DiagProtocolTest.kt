package com.karunadheera.e46nav

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DiagProtocolTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** A DS2 reply: address, length, data, XOR checksum. */
    private fun ds2(address: Int, vararg data: Int): ByteArray {
        val f = b(address, data.size + 3, *data)
        var cs = 0
        for (x in f) cs = cs xor (x.toInt() and 0xFF)
        return f + b(cs)
    }

    private val table = DiagProtocol.FaultTable(
        faults = mapOf(
            0x07 to DiagProtocol.FaultDef("EVANOS1-Hallgeber", "Intake VANOS 1 Hall sensor", listOf(0x00, 0x11, 0x02, 0x03)),
        ),
        unknownFault = DiagProtocol.FaultDef("unbekannter Fehlerort", "Unknown fault", listOf(0xFF, 0xFF, 0xFF, 0xFF)),
        types = mapOf(0x01 to "Stored after debouncing", 0x02 to "Present now", 0x03 to "Not present now",
            0x04 to "Static fault", 0x05 to "Intermittent fault", 0x08 to "0100 - Open circuit or no value"),
        typeMatrix = emptyMap(),
        defaultMatrix = listOf(0x00, 0x06, 0x00, 0x07, 0x00, 0x08, 0x00, 0x09, 0x00, 0x0A, 0x00, 0x01, 0x03, 0x02, 0x04, 0x05),
        env = mapOf(
            0x00 to DiagProtocol.EnvDef("Motordrehzahl", "Engine speed", "rpm", 40.0, 0.0),
            0x11 to DiagProtocol.EnvDef("Oeltemperatur TOG", "Oil temperature", "°C", 1.0, -48.0),
        ),
    )

    @Test
    fun requestLayout() {
        assertArrayEquals(b(1, 7, 0x12, 0x04, 0x01), DiagProtocol.encodeRequest(7, 0x12, DiagProtocol.READ_FAULTS))
    }

    @Test
    fun assemblesParts() {
        val a = DiagProtocol.Assembler()
        assertNull(a.add(b(9, 0, 0, 2, 0x12, 0x05)))
        val r = a.add(b(9, 0, 1, 2, 0xA0, 0xB7))
        assertNotNull(r)
        assertEquals(9, r!!.seq)
        assertArrayEquals(b(0x12, 0x05, 0xA0, 0xB7), r.data)
    }

    @Test
    fun dropsAReplyWithAPartMissing() {
        val a = DiagProtocol.Assembler()
        assertNull(a.add(b(3, 0, 0, 3, 1)))
        assertNull(a.add(b(3, 0, 2, 3, 3)))  // part 1 never came
        assertNull(a.add(b(3, 0, 1, 3, 2)))
    }

    @Test
    fun emptyReply() {
        val r = DiagProtocol.Assembler().add(b(4, DiagProtocol.NO_ANSWER, 0, 1))
        assertEquals(DiagProtocol.NO_ANSWER, r!!.result)
        assertEquals(0, r.data.size)
    }

    @Test
    fun dmeFaultRecord() {
        val record = intArrayOf(
            0x07, 0x24, 3, 1,
            0x1E, 151, 0x80, 140, 0x44, 90,  // 1200 rpm, oil 103 C, coolant 80 C, 14.0 V, 1.0 h ago
            0x28, 160, 0x88, 138, 0x44, 95,
            0, 0, 0, 0, 0, 0,
        )
        val reply = ds2(0x12, 0xA0, 1, *record)
        val faults = DiagProtocol.parseDmeFaults(reply, table)!!
        assertEquals(1, faults.size)
        val f = faults[0]
        assertEquals(7, f.code)
        assertEquals(3, f.frequency)
        val first = f.sets[0]
        assertEquals(listOf(0x00, 0x11, 0x02, 0x03), first.values.map { it.id })
        assertEquals(1200.0, table.env[0x00]!!.value(first.values[0].raw), 1e-9)
        assertEquals(103.0, table.env[0x11]!!.value(first.values[1].raw), 1e-9)
        assertEquals(1.0, first.hoursAgo, 1e-9)
        assertEquals(listOf("0100 - Open circuit or no value", "Stored after debouncing", "Not present now", "Static fault"),
            table.typeTexts(7, f.status))
    }

    @Test
    fun noFaults() {
        assertEquals(0, DiagProtocol.parseDmeFaults(ds2(0x12, 0xA0, 0), table)!!.size)
    }

    @Test
    fun notAFaultReply() {
        assertNull(DiagProtocol.parseDmeFaults(ds2(0x12, 0xA2), table))
        assertNull(DiagProtocol.parseDmeFaults(ds2(0x12, 0xA0, 2, 0x07), table))  // count says more than came
    }

    @Test
    fun unknownCodeUsesTheDefaultRow() {
        assertEquals("Unknown fault", table.fault(0x99)!!.en)
    }

    @Test
    fun identText() {
        assertEquals("1430844", DiagProtocol.identText(ds2(0x12, 0xA0, '1'.code, '4'.code, '3'.code, '0'.code, '8'.code, '4'.code, '4'.code)))
    }

    @Test
    fun supported() {
        assertEquals(true, DiagProtocol.supported("EAM-NAV 2 fw=2.0.24 clock=1 diag=1"))
        assertEquals(false, DiagProtocol.supported("EAM-NAV 2 fw=2.0.23 clock=1"))
    }

    private val smgTable = DiagProtocol.FaultTable(
        faults = mapOf(0x30 to DiagProtocol.FaultDef("Gang nicht einlegbar", "Gear cannot be engaged", listOf(0x17, 0x1C, 0x36, 0x26, 0x0B, 0x09, 0, 0, 0, 0))),
        unknownFault = null,
        types = mapOf(0x04 to "Implausible value", 0x07 to "Present now"),
        typeMatrix = emptyMap(),
        defaultMatrix = listOf(0x00, 0x01, 0x00, 0x02, 0x00, 0x03, 0x00, 0x04, 0x00, 0x05, 0x00, 0x07, 0x00, 0x08),
        env = mapOf(
            0x17 to DiagProtocol.EnvDef("Kilometerstand", "Mileage", "km", 10.0, 0.0, "ushort"),
            0x1C to DiagProtocol.EnvDef("Umgebungstemperatur", "Ambient temperature", "°C", 1.0, -48.0, "ubyte"),
            0x36 to DiagProtocol.EnvDef("Spannungsversorgung Ubatt", "Supply voltage", "V", 0.025, 0.0, "ushort"),
            0x26 to DiagProtocol.EnvDef("Kupplungsposition Istwert", "Clutch position actual", "steps", 1.0, 0.0, "sshort"),
            0x0B to DiagProtocol.EnvDef("Aktueller Gang", "Current gear", "", 1.0, 0.0, "ubyte", 0, "FUMWELTTEXTE1"),
            0x09 to DiagProtocol.EnvDef("Motorhaubenkontakte", "Bonnet contacts", "", 1.0, 0.0, "ushort", 0xC000, "FUMWELTTEXTE15"),
        ),
        enums = mapOf(
            "FUMWELTTEXTE1" to mapOf("02" to "2nd", "XY" to "Not defined"),
            "FUMWELTTEXTE15" to mapOf("0000" to "Closed", "4000" to "(1) left open"),
        ),
    )

    @Test
    fun smgFaultRecord() {
        val record = IntArray(DiagProtocol.SMG_RECORD_BYTES)
        record[0] = 2; record[1] = 0x30; record[2] = 0x28; record[3] = 43   // 2 faults, code 30, bits 3+5, 3 times
        val set1 = intArrayOf(0x3039, 0x0080, 0x0230, 0xFFF6, 0x0002, 0x4001)  // 123450 km, 80 C, 14 V, -10, 2nd, left open
        for (j in set1.indices) { record[4 + j * 2] = set1[j] shr 8; record[5 + j * 2] = set1[j] and 0xFF }
        val reply = ds2(0x32, 0xA0, *record)
        assertEquals(2, DiagProtocol.smgFaultCount(reply))
        val f = DiagProtocol.parseSmgFault(reply)!!
        assertEquals(0x30, f.code)
        assertEquals(3, f.frequency)
        assertEquals(listOf("Implausible value", "Present now"), smgTable.typeTexts(f.code, f.status))
        val ids = smgTable.fault(0x30)!!.env
        val shown = f.sets[0].mapIndexedNotNull { j, raw -> smgTable.describeSmg(ids[j], raw)?.second }
        assertEquals(listOf("123450 km", "80 °C", "14 V", "-10 steps", "2nd", "(1) left open"), shown)
    }

    @Test
    fun smgFrequencyBelow40IsOnce() {
        val record = IntArray(DiagProtocol.SMG_RECORD_BYTES).also { it[0] = 1; it[1] = 0x30; it[3] = 5 }
        assertEquals(1, DiagProtocol.parseSmgFault(ds2(0x32, 0xA0, *record))!!.frequency)
    }

    @Test
    fun smgNoFaults() {
        assertEquals(0, DiagProtocol.smgFaultCount(ds2(0x32, 0xA0, 0)))
        assertNull(DiagProtocol.parseSmgFault(ds2(0x32, 0xA0, 0)))
    }

    @Test
    fun ewsFaults() {
        val count = ds2(0x44, 0xA0, 2)
        val list = ds2(0x44, 0xA0, 0x00, 0x92, 0x23, 0x1E, 0x01)  // key 9 wrong rolling code: static, 3x; DME code lost: 1x
        val faults = DiagProtocol.parseEws3(count, list)!!
        assertEquals(listOf(DiagProtocol.EwsFault(0x92, 3, true), DiagProtocol.EwsFault(0x1E, 1, false)), faults)
    }

    @Test
    fun ewsNoFaults() {
        assertEquals(0, DiagProtocol.parseEws3(ds2(0x44, 0xA0, 0), null)!!.size)
    }

    /** A KWP2000 reply: B8 F1 address n data xor. */
    private fun kwp(address: Int, vararg data: Int): ByteArray {
        val f = b(0xB8, 0xF1, address, data.size, *data)
        var cs = 0
        for (x in f) cs = cs xor (x.toInt() and 0xFF)
        return f + b(cs)
    }

    @Test
    fun kwpRequestIsVersion2() {
        assertArrayEquals(b(2, 5, 0x29, 1, 0x18, 0x02, 0xFF, 0xFF),
            DiagProtocol.encodeRequest(5, 0x29, DiagProtocol.KWP_LIST, kwp = true))
        assertArrayEquals(b(2, 6, 0x29, 1, 0x17, 0x5E, 0x1F),
            DiagProtocol.encodeRequest(6, 0x29, DiagProtocol.kwpDetail(0x5E1F), kwp = true))
    }

    @Test
    fun diagVersion() {
        assertEquals(2, DiagProtocol.diagVersion("EAM-NAV 2 clock=1 diag=2"))
        assertEquals(0, DiagProtocol.diagVersion("EAM-NAV 2 clock=1"))
    }

    @Test
    fun dscListAndDetail() {
        val list = kwp(0x29, 0x58, 2, 0x5E, 0x1F, 0x60, 0x5E, 0x5D, 0x20)
        assertEquals(listOf(0x5E1F, 0x5E5D), DiagProtocol.parseDscList(list))
        val detail = kwp(0x29, 0x57, 0x01, 0x5E, 0x1F, 0xE0, 4, 2, 0x30, 0x39, 50, 0x09, 0x00, 0x04)
        val f = DiagProtocol.parseDscDetail(detail)!!
        assertEquals(0x5E1F, f.code)
        assertEquals(true, f.present)
        assertEquals(true, f.warningLamp)
        assertEquals(4, f.frequency)
        assertEquals(123450, f.odometerKm)
        assertEquals(50, f.speedKmh)
        assertEquals(listOf(0x09, 0x00, 0x04), f.flags)
    }

    @Test
    fun dscUnknownOdometer() {
        val detail = kwp(0x29, 0x57, 0x01, 0x5E, 0x16, 0x20, 1, 1, 0xFF, 0xFF, 0, 0, 0, 0)
        assertNull(DiagProtocol.parseDscDetail(detail)!!.odometerKm)
    }

    @Test
    fun dscIdentText() {
        assertEquals("MK60", DiagProtocol.identText(kwp(0x29, 0x5A, 0x80, 'M'.code, 'K'.code, '6'.code, '0'.code), kwp = true))
    }

    @Test
    fun dscStatusAndSwitches() {
        assertEquals(listOf("No signal or value", "Present now and stored", "Test conditions met", "Would light a warning lamp"),
            DiagProtocol.dscStatusTexts(0xE4))
        assertEquals(listOf("Brake light switch", "ASC/DSC on (button)", "ABS intervention", "RTA active"),
            DiagProtocol.dscActiveSwitches(listOf(0x09, 0x01, 0x04)))
    }

    @Test
    fun smgStatusAsInpa() {
        // 88 on this car: INPA says "unplausibler Wert, sporadischer Fehler" (A4 = bit 3, A7 = bit 7).
        val t = DiagProtocol.FaultTable(emptyMap(), null,
            types = mapOf(0x04 to "Implausible value", 0x05 to "Control unit specific", 0x07 to "Present now", 0x08 to "Intermittent fault"),
            typeMatrix = emptyMap(),
            defaultMatrix = listOf(0x00, 0x01, 0x00, 0x02, 0x00, 0x03, 0x00, 0x04, 0x00, 0x05, 0x00, 0x07, 0x00, 0x08),
            env = emptyMap(), typeMasks = listOf(0x01, 0x02, 0x04, 0x08, 0x30, 0x40, 0x80))
        assertEquals(listOf("Implausible value", "Intermittent fault"), t.typeTexts(0x99, 0x88))
        assertEquals(listOf("Control unit specific", "Present now"), t.typeTexts(0x99, 0x60))
    }

    @Test
    fun dscStatusAsInpa() {
        // 5E16 on this car: 20.
        assertEquals(listOf("No matching symptom", "Not present now, but stored", "Test conditions met", "Would not light a warning lamp"),
            DiagProtocol.dscStatusTexts(0x20))
    }

    @Test
    fun twoDecimalsAsInpa() {
        assertEquals("11.93", DiagProtocol.formatNumber(477 * 0.025))
        assertEquals("24.53", DiagProtocol.formatNumber(24.528))
        assertEquals("14", DiagProtocol.formatNumber(14.0))
    }

    @Test
    fun binaryIdentShowsNothing() {
        assertEquals("", DiagProtocol.identText(kwp(0x29, 0x5A, 0x80, 0x28, 0x50, 0x00, 0x01, 0x8F, 0x24, 0x24, 0x03, 0x11), kwp = true))
    }

    @Test
    fun mrs4FaultAsInpa() {
        // This car's airbag, 04 01: INPA "80 Versorgungsspannung, Error frequency 7,
        // Fehler nicht vorhanden, Unterspannung, Fehler sporadisch".
        val f = DiagProtocol.parseMrs4Fault(b(0xA4, 0x0E, 0xA0, 0x02, 0x50, 0xA0, 0x07, 0x90, 0x55, 0x0A, 0x90, 0xFF, 0xAB, 0xF4))!!
        assertEquals(80, f.code)
        assertEquals(0xA0, f.status)
        assertEquals(7, f.frequency)
        assertEquals(9458954L, f.clockStart)
        assertEquals(9502635L, f.clockEnd)
        // mrs4.json's row for 50, numbers +1 (0 = nothing shown).
        val t = DiagProtocol.FaultTable(emptyMap(), null,
            types = mapOf(0x02 to "Not present now", 0x03 to "Present now", 0x0A to "Intermittent", 0x20 to "Undervoltage"),
            typeMatrix = mapOf(0x50 to listOf(0, 1, 2, 3, 0, 0, 0, 0, 0, 0, 0, 0x20, 0, 0, 9, 10)),
            defaultMatrix = null, env = emptyMap())
        assertEquals(listOf("Not present now", "Undervoltage", "Intermittent"), t.typeTexts(0x50, 0xA0))
        assertEquals(2, DiagProtocol.smgFaultCount(b(0xA4, 0x05, 0xA0, 0x02, 0x03)))
    }

    @Test
    fun airbagVariantFromIdent() {
        val airbag = DiagProtocol.UNITS.first { it.address == 0xA4 }
        val ident = ByteArray(16).also { it[0] = 0xA4.toByte(); it[2] = 0xA0.toByte(); it[9] = 9 }
        assertEquals(DiagProtocol.Reader.MRS4, DiagProtocol.variantOf(airbag, ident).reader)
        ident[9] = 0x10  // MRS4RD: other tables, not decoded
        assertNull(DiagProtocol.variantOf(airbag, ident).reader)
        assertNull(DiagProtocol.variantOf(airbag, null).reader)
    }

    @Test
    fun zke5FaultsAsInpa() {
        // This car's GM5 (ZKE5_S12), 04 00: INPA "48 ... Gateway, frequency 4, sporadic;
        // 13 ... Fahrertuer, 3, sporadic; 14 ... Beifahrertuer, 4, static".
        val r = b(0x00, 0x0D, 0xA0, 0x03, 0x00, 0x00, 0x30, 0x04, 0x0D, 0x03, 0x0E, 0x24, 0xBE)
        assertEquals(listOf(DiagProtocol.EwsFault(48, 4, false), DiagProtocol.EwsFault(13, 3, false), DiagProtocol.EwsFault(14, 4, true)),
            DiagProtocol.parseZke5(r, null, s12 = true))
        assertEquals(emptyList<DiagProtocol.EwsFault>(), DiagProtocol.parseZke5(b(0x00, 0x07, 0xA0, 0x00, 0x00, 0x00, 0xA7), null, s12 = true))
        // An intermittent "energy saving mode set" is left out on ZKE5_S12, as INPA does.
        val sleep = b(0x00, 0x09, 0xA0, 0x01, 0x00, 0x00, 0x04, 0x02, 0x00)
        assertEquals(emptyList<DiagProtocol.EwsFault>(), DiagProtocol.parseZke5(sleep, null, s12 = true))
        assertEquals(1, DiagProtocol.parseZke5(sleep, null, s12 = false)!!.size)
    }

    @Test
    fun bodyModuleVariantFromIdent() {
        val gm = DiagProtocol.UNITS.first { it.address == 0x00 }
        val ident = b(0x00, 0x10, 0xA0, 0x86, 0x94, 0x48, 0x42, 0x20, 0x05, 0x45, 0x13, 0x17, 0x04, 0x19, 0x41, 0x90)
        val v = DiagProtocol.variantOf(gm, ident)
        assertEquals(DiagProtocol.Reader.ZKE5_S12, v.reader)
        assertArrayEquals(b(0x05, 0x00, 0x00), DiagProtocol.clearRequest(v))
    }

    @Test
    fun cvmFaultsAsInpa() {
        // This car's soft top (CVM_II): INPA "96 ... Timeout, 1, 13.00 Grad C, sporadic;
        // 19 'Schliessen' permanent aktiv, 1, 16.00; 68 Offene Last beim Verriegeln, 1, 17.00".
        val count = b(0x9C, 0x07, 0xA0, 0x03, 0x1F, 0x1A, 0x3D)
        val list = b(0x9C, 0x0E, 0xA0, 0x03, 0x60, 0x01, 0x0D, 0x13, 0x01, 0x10, 0x44, 0x01, 0x11, 0x0B)
        assertEquals(listOf(DiagProtocol.CvmFault(96, 1, false, 13), DiagProtocol.CvmFault(19, 1, false, 16),
            DiagProtocol.CvmFault(68, 1, false, 17)), DiagProtocol.parseCvm(count, listOf(list)))
        assertEquals(-27, DiagProtocol.cvmTemperature(0x64))  // (0x64 and 7F) - 127, as INPA
        val top = DiagProtocol.UNITS.first { it.address == 0x9C }
        val ident = b(0x9C, 0x10, 0xA0, 0x88, 0x37, 0x54, 0x44, 0xD1, 0x03, 0x01, 0x11, 0x20, 0x04, 0x07, 0x21, 0x43)
        assertEquals(DiagProtocol.Reader.CVM_II, DiagProtocol.variantOf(top, ident).reader)
    }

    @Test
    fun kombiAsInpa() {
        // This car's cluster (KOMBI46R): INPA "No errors found".
        assertEquals(emptyList<DiagProtocol.KombiFault>(), DiagProtocol.parseKombi(
            b(0x80, 0x14, 0xA0, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x34)))
        val one = DiagProtocol.parseKombi(b(0x80, 0x14, 0xA0, 0x01, 0xCE, 0x41, 0x03, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x00))!!
        assertEquals(listOf(DiagProtocol.KombiFault(0xCE, 0x41, 3)), one)
        val t = DiagProtocol.FaultTable(emptyMap(), null,
            types = mapOf(1 to "Short to battery voltage", 5 to "Present now", 6 to "Intermittent fault", 7 to "Unknown fault type"),
            typeMatrix = emptyMap(), defaultMatrix = listOf(0, 1, 0, 2, 0, 3, 0, 4, 0, 5, 0, 6, 0, 7),
            env = emptyMap(), typeMasks = listOf(0x01, 0x02, 0x04, 0x08, 0x40, 0x80, 0x10))
        assertEquals(listOf("Short to battery voltage", "Present now"), t.typeTexts(0xCE, 0x41))
        val ike = DiagProtocol.UNITS.first { it.address == 0x80 }
        val ident = b(0x80, 0x12, 0xA0, 0xF7, 0x83, 0x44, 0x16, 0x17, 0x24, 0x54, 0x13, 0x16, 0x04, 0x08, 0x15, 0x07, 0x35, 0x5D)
        assertEquals("kombi46r", DiagProtocol.variantOf(ike, ident).sgbd)
    }

    @Test
    fun lszBlocks() {
        // This car's light module (LSZ_2): 4 faults, all in block 3. INPA shows 30, 31
        // (31 times), 34, 36, all not present now.
        val empty = b(0xD0, 0x23, 0xA0, 0x00, *IntArray(30), 0x53)
        val block3 = b(0xD0, 0x23, 0xA0, 0x04, 0x1E, 0x01, 0x1F, 0x1F, 0x22, 0x02, 0x24, 0x02, *IntArray(22), 0x4E)
        assertEquals(listOf(DiagProtocol.EwsFault(30, 1, false), DiagProtocol.EwsFault(31, 31, false),
            DiagProtocol.EwsFault(34, 2, false), DiagProtocol.EwsFault(36, 2, false)),
            DiagProtocol.parseLsz(listOf(empty, empty, block3)))
        val lm = DiagProtocol.UNITS.first { it.address == 0xD0 }
        val ident = b(0xD0, 0x10, 0xA0, 0x06, 0x93, 0x68, 0x26, 0x25, 0x35, 0x30, 0x14, 0x20, 0x04, 0x09, 0x36, 0x94)
        val v = DiagProtocol.variantOf(lm, ident)
        assertEquals(DiagProtocol.Reader.LSZ_2, v.reader)
        assertEquals(8, DiagProtocol.clearRequests(v).size)
        assertArrayEquals(b(0x05, 0x03), DiagProtocol.clearRequests(v)[2])
    }

    @Test
    fun ihkaAsInpa() {
        // This car's climate control (IHKA46_3): INPA "No errors found".
        assertEquals(emptyList<DiagProtocol.KombiFault>(), DiagProtocol.parseIhka(listOf(b(0x5B, 0x05, 0xA0, 0x00, 0xFE))))
        val two = b(0x5B, 0x19, 0xA0, 0x02, 0x0B, 0x82, 0x04, 0, 0, 0, 0, 0, 0, 0, 0x21, 0x41, 0x01, 0, 0, 0, 0, 0, 0, 0, 0x00)
        assertEquals(listOf(DiagProtocol.KombiFault(0x0B, 0x82, 4), DiagProtocol.KombiFault(0x21, 0x41, 1)),
            DiagProtocol.parseIhka(listOf(two)))
        val ih = DiagProtocol.UNITS.first { it.address == 0x5B }
        val ident = b(0x5B, 0x10, 0xA0, 0x86, 0x95, 0x63, 0x19, 0x37, 0x17, 0x33, 0x14, 0x46, 0x04, 0x55, 0x19, 0x8B)
        assertEquals(DiagProtocol.Reader.IHKA46_3, DiagProtocol.variantOf(ih, ident).reader)
    }

    @Test
    fun pdcAsInpa() {
        // This car's PDC (PDCACT), 04 01: INPA "No errors found" (count 0; slots with frequency 0).
        val block1 = b(0x60, 0x20, 0xA0, 0x00, 0x00, 0x0B, 0x00, 0x00, 0x0A, 0x00, 0x00, 0x09, 0x00, 0x00, 0x08, 0x00,
            0x00, 0x0B, 0x00, 0x00, 0x0A, 0x00, 0x00, 0x09, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x00, 0xE0)
        assertEquals(emptyList<DiagProtocol.KombiFault>(), DiagProtocol.parsePdc(listOf(block1)))
        // A made-up fault: sensor rear centre left (slot 2 of block 1), present now and intermittent.
        val withFault = block1.copyOf().also { it[3] = 1; it[11] = 0xC4.toByte(); it[12] = 3 }
        assertEquals(listOf(DiagProtocol.KombiFault(0x12, 0x44, 3)), DiagProtocol.parsePdc(listOf(withFault)))
        val pdc = DiagProtocol.UNITS.first { it.address == 0x60 }
        val ident = b(0x60, 0x10, 0xA0, 0x86, 0x92, 0x14, 0x15, 0x02, 0x03, 0x01, 0x01, 0x20, 0x04, 0x11, 0x17, 0xE6)
        assertEquals(DiagProtocol.Reader.PDCACT, DiagProtocol.variantOf(pdc, ident).reader)
    }

    @Test
    fun seatMemoryAsInpa() {
        // This car's driver's seat (SM46C_5M): INPA "No errors found".
        assertEquals(emptyList<DiagProtocol.EwsFault>(), DiagProtocol.parseSm46c(b(0x72, 0x05, 0xA0, 0x00, 0xD7), emptyList()))
        val list = b(0x72, 0x08, 0xA0, 0x02, 0x0A, 0x02, 0x13, 0x21, 0x00)
        assertEquals(listOf(DiagProtocol.EwsFault(0x0A, 2, false), DiagProtocol.EwsFault(0x13, 1, true)),
            DiagProtocol.parseSm46c(b(0x72, 0x05, 0xA0, 0x02, 0x00), listOf(list)))
        val seat = DiagProtocol.UNITS.first { it.address == 0x72 }
        val ident = b(0x72, 0x10, 0xA0, 0x87, 0x06, 0x78, 0x01, 0x06, 0x01, 0x10, 0x01, 0x19, 0x04, 0x02, 0x0A, 0x39)
        assertEquals(DiagProtocol.Reader.SM46C, DiagProtocol.variantOf(seat, ident).reader)
    }

    @Test
    fun navComputerAsInpa() {
        // This car's navigation computer (NAVMK4_2): INPA "No errors found".
        assertEquals(emptyList<DiagProtocol.KombiFault>(), DiagProtocol.parseNavmk(b(0x7F, 0x05, 0xA0, 0x00, 0xDA)))
        assertEquals(listOf(DiagProtocol.KombiFault(0x02, 0x40, 3)),
            DiagProtocol.parseNavmk(b(0x7F, 0x08, 0xA0, 0x01, 0x02, 0x40, 0x03, 0x00)))
        val nav = DiagProtocol.UNITS.first { it.address == 0x7F }
        val ident = ("7F 23 A0 36 39 34 32 39 30 38 31 30 30 38 30 36 31 34 31 39 30 34 30 31 34 35 30 36 37 2E 31 30 30 30 DC")
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(DiagProtocol.Reader.NAVMK, DiagProtocol.variantOf(nav, ident).reader)
    }

    @Test
    fun radioCodes() {
        // This car's radio, 04 01: no faults.
        assertEquals(emptyList<DiagProtocol.EwsFault>(), DiagProtocol.parseRadio(b(0x68, 0x05, 0xA0, 0x00, 0xCD)))
        // INPA's numbering: raw 0 with top bits 10 = 2 (aerial supply), raw 3 = 5 (CD read error).
        assertEquals(listOf(DiagProtocol.EwsFault(2, 3, true), DiagProtocol.EwsFault(5, 1, false)),
            DiagProtocol.parseRadio(b(0x68, 0x09, 0xA0, 0x02, 0x00, 0xA3, 0x03, 0x01, 0x00)))
        val radio = DiagProtocol.UNITS.first { it.address == 0x68 }
        val ident = b(0x68, 0x12, 0xA0, 0x86, 0x96, 0x43, 0x98, 0x03, 0x02, 0x32, 0x12, 0x45, 0x04, 0x20, 0x95, 0x30, 0x31, 0xC5)
        assertEquals(DiagProtocol.Reader.RADIO, DiagProtocol.variantOf(radio, ident).reader)
    }

    @Test
    fun rainSensorAsInpa() {
        // This car's rain / light sensor (RLS_DS2): INPA "No errors found".
        assertEquals(emptyList<DiagProtocol.EwsFault>(), DiagProtocol.parseRls(b(0xE8, 0x08, 0xA0, 0x00, 0x00, 0x00, 0x00, 0x40)))
        assertEquals(listOf(DiagProtocol.EwsFault(0x40, 3, false)),
            DiagProtocol.parseRls(b(0xE8, 0x08, 0xA0, 0x00, 0x40, 0x03, 0x00, 0x00)))
        assertEquals(listOf(DiagProtocol.EwsFault(0xC0, 1, false)),
            DiagProtocol.parseRls(b(0xE8, 0x08, 0xA0, 0x00, 0xC0, 0x23, 0x00, 0x00)))
        val rls = DiagProtocol.UNITS.first { it.address == 0xE8 }
        val ident = b(0xE8, 0x10, 0xA0, 0x06, 0x92, 0x39, 0x54, 0x40, 0x02, 0x10, 0x00, 0x18, 0x04, 0x02, 0x32, 0xDF)
        assertEquals(DiagProtocol.Reader.RLS_DS2, DiagProtocol.variantOf(rls, ident).reader)
    }

    @Test
    fun videoModuleVm5() {
        // This car's video module (VM5IBUS): no faults.
        assertEquals(emptyList<DiagProtocol.EwsFault>(), DiagProtocol.parseVm5(b(0xED, 0x05, 0xA0, 0x00, 0x48)))
        assertEquals(listOf(DiagProtocol.EwsFault(0x02, 4, false)), DiagProtocol.parseVm5(b(0xED, 0x07, 0xA0, 0x01, 0x02, 0x04, 0x00)))
        val vm = DiagProtocol.UNITS.first { it.address == 0xED }
        val ident = b(0xED, 0x10, 0xA0, 0x86, 0x96, 0x66, 0x15, 0x03, 0x02, 0x05, 0x13, 0x46, 0x04, 0x09, 0x14, 0x76)
        assertEquals(DiagProtocol.Reader.VM5IBUS, DiagProtocol.variantOf(vm, ident).reader)
    }

    @Test
    fun onBoardMonitorIsScanned() {
        val bm = DiagProtocol.UNITS.first { it.address == 0xF0 }
        assertEquals(DiagProtocol.Reader.BM46WIDE, bm.reader)
        // This car's on-board monitor: INPA "1 Watchdog Reset 31; 3 Radio Status Telegramm
        // Timeout 31; 20 Temperatursensor Fehler 15".
        assertEquals(listOf(DiagProtocol.EwsFault(1, 31, false), DiagProtocol.EwsFault(3, 31, false), DiagProtocol.EwsFault(20, 15, false)),
            DiagProtocol.parseVm5(b(0xF0, 0x0B, 0xA0, 0x03, 0x01, 0x1F, 0x03, 0x1F, 0x14, 0x0F, 0x41), DiagProtocol.BM46_MAX_FAULTS))
    }
}
