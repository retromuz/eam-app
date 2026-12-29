package com.karunadheera.e46nav

import android.os.Handler
import android.util.Log

/**
 * Runs the Diagnosis screen's jobs over DIAG (docs/nav_ble_protocol.md): one DS2 request
 * at a time, each waiting for its reply (or REQUEST_TIMEOUT_MS). [write] queues a DIAG
 * write on the link. Main thread only.
 */
class DiagClient(private val main: Handler, private val write: (ByteArray) -> Unit) {
    private var seq = 0
    private var pendingSeq = -1
    private var pending: ((DiagProtocol.Reply?) -> Unit)? = null
    private val assembler = DiagProtocol.Assembler()
    private var job = 0  // bumped to stop the job that is running
    private val timeout = Runnable { finish(null) }

    fun onNotify(value: ByteArray) {
        val r = assembler.add(value) ?: return
        if (r.seq == pendingSeq) finish(r)
    }

    /** The link went away: whatever was running stops. */
    fun reset() {
        val wasBusy = pending != null || DiagRepository.busy
        job++
        main.removeCallbacks(timeout)
        pending = null
        pendingSeq = -1
        if (wasBusy) DiagRepository.setStatus("Connection to the dashboard lost", false)
    }

    private fun finish(r: DiagProtocol.Reply?) {
        main.removeCallbacks(timeout)
        val cb = pending ?: return
        pending = null
        pendingSeq = -1
        cb(r)
    }

    /** Sends one request; a busy dashboard is asked again shortly. [cb] gets null on a timeout. */
    private fun request(
        myJob: Int, address: Int, req: ByteArray, cb: (DiagProtocol.Reply?) -> Unit,
        tries: Int = 0, kwp: Boolean = false,
    ) {
        if (myJob != job) return
        seq = (seq + 1) and 0xFF
        pendingSeq = seq
        pending = { r ->
            if (myJob == job) {
                if (r?.result == DiagProtocol.BUSY && tries < 5) {
                    main.postDelayed({ request(myJob, address, req, cb, tries + 1, kwp) }, 500)
                } else {
                    cb(r)
                }
            }
        }
        write(DiagProtocol.encodeRequest(seq, address, req, kwp))
        main.postDelayed(timeout, REQUEST_TIMEOUT_MS)
    }

    /** Asks every known address to identify itself; the ones that answer are listed. */
    fun scan() {
        val myJob = ++job
        val found = ArrayList<DiagRepository.Found>()
        DiagRepository.setFaults(null)
        var silentInRow = 0
        fun step(i: Int) {
            val units = DiagProtocol.UNITS.filter { !it.kwp || DiagRepository.version >= 2 }
            if (i >= units.size) {
                DiagRepository.setFound(found.toList())
                DiagRepository.setStatus(
                    if (found.isEmpty()) "Nothing answered. Is the ignition on?"
                    else "${found.size} control unit${if (found.size == 1) "" else "s"} answered", false)
                return
            }
            val unit = units[i]
            DiagRepository.setStatus("Asking ${unit.name} (${i + 1}/${units.size})...", true)
            // The answer to the identification (or, for a KWP2000 unit that ignored it, to the
            // fault list: what the DSC is known to answer).
            fun handle(r: DiagProtocol.Reply?, ident: Boolean) {
                when (r?.result) {
                    DiagProtocol.OK -> found.add(DiagRepository.Found(unit,
                        if (ident) DiagProtocol.identText(r?.data ?: ByteArray(0), unit.kwp) else "",
                        if (ident) r?.data ?: ByteArray(0) else ByteArray(0)))
                    DiagProtocol.REJECTED, DiagProtocol.CHECKSUM ->
                        found.add(DiagRepository.Found(unit, ""))  // something is there
                    DiagProtocol.NO_ECHO, DiagProtocol.LINK_OFF, DiagProtocol.NOT_ALLOWED -> {
                        DiagRepository.setFound(found.toList())
                        DiagRepository.setStatus(DiagProtocol.resultText(r?.result ?: 0), false)
                        return
                    }
                }
                if (r == null) {
                    if (++silentInRow >= 3) {
                        DiagRepository.setFound(found.toList())
                        DiagRepository.setStatus("The dashboard isn't answering - is the app connected?", false)
                        return
                    }
                } else {
                    silentInRow = 0
                }
                Log.i(TAG, "Diag: %02X %s -> %s".format(unit.address, unit.name, r?.let { DiagProtocol.resultText(it.result) } ?: "timeout"))
                step(i + 1)
            }
            request(myJob, unit.address, if (unit.kwp) DiagProtocol.KWP_IDENT else DiagProtocol.IDENT, { r ->
                if (unit.kwp && r?.result == DiagProtocol.NO_ANSWER) {
                    request(myJob, unit.address, DiagProtocol.KWP_LIST, { r2 -> handle(r2, ident = false) }, kwp = true)
                } else {
                    handle(r, ident = true)
                }
            }, kwp = unit.kwp)
        }
        step(0)
    }

    /** Reads [unit]'s fault memory. */
    fun read(scanned: DiagProtocol.ControlUnit, after: String? = null) {
        val myJob = ++job
        val unit = DiagProtocol.variantOf(scanned,
            DiagRepository.found?.firstOrNull { it.unit.address == scanned.address }?.raw)
        DiagRepository.setStatus("Reading the ${unit.name} fault memory...", true)
        if (unit.reader == DiagProtocol.Reader.SMG2) {
            readSmg(myJob, unit, after)
            return
        }
        if (unit.reader == DiagProtocol.Reader.EWS3) {
            readEws(myJob, unit, after)
            return
        }
        if (unit.reader == DiagProtocol.Reader.ZKE5 || unit.reader == DiagProtocol.Reader.ZKE5_S12) {
            readZke5(myJob, unit, after)
            return
        }
        if (unit.reader == DiagProtocol.Reader.IHKA46_3) {
            readIhka(myJob, unit, after)
            return
        }
        if (unit.reader == DiagProtocol.Reader.LSZ_2) {
            readLsz(myJob, unit, after)
            return
        }
        if (unit.reader == DiagProtocol.Reader.NAVMK) {
            fun ask(n: Int) {
                request(myJob, unit.address, byteArrayOf(0x04, 0x01), { r ->
                    when {
                        r != null && r.result == DiagProtocol.OK -> {
                            DiagRepository.setFaults(DiagRepository.Faults(unit, listOf(r.data), System.currentTimeMillis()))
                            DiagRepository.setStatus(after ?: "", false)
                        }
                        r?.result == DiagProtocol.REJECTED && DiagProtocol.status(r.data) == STATUS_BUSY &&
                            n < DiagProtocol.NAVMK_TRIES -> main.postDelayed({ if (myJob == job) ask(n + 1) }, NAVMK_RETRY_MS)
                        else -> DiagRepository.setStatus(failure(r), false)
                    }
                })
            }
            ask(1)
            return
        }
        if (unit.reader == DiagProtocol.Reader.SM46C) {
            request(myJob, unit.address, byteArrayOf(0x04, 0x00), { r ->
                val count = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.smgFaultCount(it.data) }
                if (r == null || count == null) {
                    DiagRepository.setStatus(failure(r), false)
                    return@request
                }
                val asks = when {
                    count == 0 -> emptyList()
                    count <= DiagProtocol.SM46C_BLOCK -> listOf(0x01)
                    else -> listOf(0x01, 0x07)
                }
                val replies = arrayListOf(r.data)
                fun next(i: Int) {
                    if (i >= asks.size) {
                        DiagRepository.setFaults(DiagRepository.Faults(unit, replies.toList(), System.currentTimeMillis()))
                        DiagRepository.setStatus(after ?: "", false)
                        return
                    }
                    request(myJob, unit.address, byteArrayOf(0x04, asks[i].toByte()), { r2 ->
                        if (r2 == null || r2.result != DiagProtocol.OK) {
                            DiagRepository.setStatus(failure(r2), false)
                            return@request
                        }
                        replies.add(r2.data)
                        next(i + 1)
                    })
                }
                next(0)
            })
            return
        }
        if (unit.reader == DiagProtocol.Reader.PDCACT) {
            request(myJob, unit.address, byteArrayOf(0x04, 0x01), { r ->
                if (r == null || r.result != DiagProtocol.OK) {
                    DiagRepository.setStatus(failure(r), false)
                    return@request
                }
                request(myJob, unit.address, byteArrayOf(0x04, 0x02), { r2 ->
                    if (r2 != null && r2.result == DiagProtocol.OK) {
                        DiagRepository.setFaults(DiagRepository.Faults(unit, listOf(r.data, r2.data), System.currentTimeMillis()))
                        DiagRepository.setStatus(after ?: "", false)
                    } else {
                        DiagRepository.setStatus(failure(r2), false)
                    }
                })
            })
            return
        }
        if (unit.reader == DiagProtocol.Reader.KOMBI46 || unit.reader == DiagProtocol.Reader.RADIO ||
            unit.reader == DiagProtocol.Reader.RLS_DS2 || unit.reader == DiagProtocol.Reader.VM5IBUS ||
            unit.reader == DiagProtocol.Reader.BM46WIDE) {
            val ask = if (unit.reader == DiagProtocol.Reader.RLS_DS2) DiagProtocol.RLS_READ else byteArrayOf(0x04, 0x01)
            request(myJob, unit.address, ask, { r ->
                if (r != null && r.result == DiagProtocol.OK) {
                    DiagRepository.setFaults(DiagRepository.Faults(unit, listOf(r.data), System.currentTimeMillis()))
                    DiagRepository.setStatus(after ?: "", false)
                } else {
                    DiagRepository.setStatus(failure(r), false)
                }
            })
            return
        }
        if (unit.reader == DiagProtocol.Reader.CVM_II) {
            readCvm(myJob, unit, after)
            return
        }
        if (unit.reader == DiagProtocol.Reader.MRS4) {
            readMrs4(myJob, unit, after)
            return
        }
        if (unit.reader == DiagProtocol.Reader.DSC_MK60) {
            readDsc(myJob, unit, after)
            return
        }
        readRaw(myJob, unit, after)
    }

    /**
     * A unit not decoded yet: asks for its fault memory both ways the BMW units use
     * (04 00: the count, or the first block; 04 01: the first faults, or the next block)
     * and keeps every reply, refusals included, so they can be decoded against INPA.
     */
    private fun readRaw(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        val asks = listOf(byteArrayOf(0x04, 0x00), byteArrayOf(0x04, 0x01))
        val replies = ArrayList<ByteArray>()
        val labels = ArrayList<String>()
        var firstFailure: DiagProtocol.Reply? = null
        var anyReply = false
        fun step(i: Int) {
            if (i >= asks.size) {
                if (!anyReply && replies.all { it.isEmpty() }) {
                    DiagRepository.setStatus(failure(firstFailure), false)
                    return
                }
                DiagRepository.setFaults(DiagRepository.Faults(unit, replies.toList(), System.currentTimeMillis(), labels.toList()))
                DiagRepository.setStatus(after ?: "", false)
                return
            }
            request(myJob, unit.address, asks[i], { r ->
                val ask = DiagProtocol.hex(asks[i])
                when {
                    r != null && r.result == DiagProtocol.OK -> anyReply = true
                    firstFailure == null -> firstFailure = r
                }
                if (r != null && r.data.isNotEmpty()) {
                    replies.add(r.data)
                    labels.add(if (r.result == DiagProtocol.OK) "$ask -> " else "$ask -> refused: ")
                } else if (r != null) {
                    replies.add(ByteArray(0))
                    labels.add("$ask -> ${DiagProtocol.resultText(r.result)}")
                }
                step(i + 1)
            })
        }
        step(0)
    }

    /** The DSC MK60 (KWP2000), as INPA reads it: the list of faults, then each one's details. */
    private fun readDsc(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        request(myJob, unit.address, DiagProtocol.KWP_LIST, { r ->
            val codes = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.parseDscList(it.data) }
            if (r == null || codes == null) {
                DiagRepository.setStatus(failure(r), false)
                return@request
            }
            val replies = arrayListOf(r.data)
            val wanted = codes.take(DiagProtocol.DSC_MAX_DETAILS)
            fun next(i: Int) {
                if (i >= wanted.size) {
                    DiagRepository.setFaults(DiagRepository.Faults(unit, replies.toList(), System.currentTimeMillis()))
                    DiagRepository.setStatus(after ?: "", false)
                    return
                }
                DiagRepository.setStatus("Reading the ${unit.name} fault memory (${i + 1} of ${wanted.size})...", true)
                request(myJob, unit.address, DiagProtocol.kwpDetail(wanted[i]), { d ->
                    if (d != null && d.result == DiagProtocol.OK) replies.add(d.data)
                    next(i + 1)
                }, kwp = true)
            }
            next(0)
        }, kwp = true)
    }

        /** The EWS, as INPA reads it: 04 00 says how many faults, 04 01 lists them. */
    private fun readEws(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        request(myJob, unit.address, byteArrayOf(0x04, 0x00), { r ->
            val count = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.smgFaultCount(it.data) }
            if (r == null || count == null) {
                DiagRepository.setStatus(failure(r), false)
                return@request
            }
            if (count == 0) {
                DiagRepository.setFaults(DiagRepository.Faults(unit, listOf(r.data), System.currentTimeMillis()))
                DiagRepository.setStatus(after ?: "", false)
                return@request
            }
            val first = r.data
            request(myJob, unit.address, byteArrayOf(0x04, 0x01), { r2 ->
                if (r2 != null && r2.result == DiagProtocol.OK) {
                    DiagRepository.setFaults(DiagRepository.Faults(unit, listOf(first, r2.data), System.currentTimeMillis()))
                    DiagRepository.setStatus(after ?: "", false)
                } else {
                    DiagRepository.setStatus(failure(r2), false)
                }
            })
        })
    }

    /** The climate control (IHKA46_3), as INPA reads it: 04 01, then 04 03 and 04 05 for faults 3-6. */
    private fun readIhka(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        val replies = ArrayList<ByteArray>()
        var count = 0
        fun next(i: Int) {
            if (i >= DiagProtocol.IHKA_REQUESTS.size || (i > 0 && count <= 2 * i)) {
                DiagRepository.setFaults(DiagRepository.Faults(unit, replies.toList(), System.currentTimeMillis()))
                DiagRepository.setStatus(after ?: "", false)
                return
            }
            request(myJob, unit.address, byteArrayOf(0x04, DiagProtocol.IHKA_REQUESTS[i].toByte()), { r ->
                val n = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.smgFaultCount(it.data) }
                if (r == null || n == null) {
                    DiagRepository.setStatus(failure(r), false)
                    return@request
                }
                if (i == 0) count = n
                replies.add(r.data)
                next(i + 1)
            })
        }
        next(0)
    }

    /** The light module (LSZ_2), as INPA reads it: 04 00 for the count, then the blocks 04 01 ... until all are in. */
    private fun readLsz(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        request(myJob, unit.address, byteArrayOf(0x04, 0x00), { r ->
            val count = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.smgFaultCount(it.data) }
            if (r == null || count == null) {
                DiagRepository.setStatus(failure(r), false)
                return@request
            }
            val replies = arrayListOf(r.data)
            var found = 0
            fun done() {
                DiagRepository.setFaults(DiagRepository.Faults(unit, replies.toList(), System.currentTimeMillis()))
                DiagRepository.setStatus(after ?: "", false)
            }
            fun next(b: Int) {
                if (found >= count || b > DiagProtocol.LSZ_BLOCKS) {
                    done()
                    return
                }
                request(myJob, unit.address, byteArrayOf(0x04, b.toByte()), { r2 ->
                    if (r2 == null || r2.result != DiagProtocol.OK) {
                        DiagRepository.setStatus(failure(r2), false)
                        return@request
                    }
                    replies.add(r2.data)
                    found += DiagProtocol.smgFaultCount(r2.data) ?: 0
                    next(b + 1)
                })
            }
            next(1)
        })
    }

    /** The soft top (CVM_II), as INPA reads it: 04 00 for the count, then 04 01 (and 04 02). */
    private fun readCvm(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        request(myJob, unit.address, byteArrayOf(0x04, 0x00), { r ->
            val count = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.smgFaultCount(it.data) }
            if (r == null || count == null) {
                DiagRepository.setStatus(failure(r), false)
                return@request
            }
            val blocks = minOf((count + DiagProtocol.CVM_BLOCK - 1) / DiagProtocol.CVM_BLOCK, 2)
            val replies = arrayListOf(r.data)
            fun next(b: Int) {
                if (b > blocks) {
                    DiagRepository.setFaults(DiagRepository.Faults(unit, replies.toList(), System.currentTimeMillis()))
                    DiagRepository.setStatus(after ?: "", false)
                    return
                }
                request(myJob, unit.address, byteArrayOf(0x04, b.toByte()), { r2 ->
                    if (r2 == null || r2.result != DiagProtocol.OK) {
                        DiagRepository.setStatus(failure(r2), false)
                        return@request
                    }
                    replies.add(r2.data)
                    next(b + 1)
                })
            }
            next(1)
        })
    }

    /** The body module (ZKE5), as INPA reads it: 04 00, and 04 01 only for more than 14 faults. */
    private fun readZke5(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        request(myJob, unit.address, byteArrayOf(0x04, 0x00), { r ->
            val count = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.smgFaultCount(it.data) }
            if (r == null || count == null) {
                DiagRepository.setStatus(failure(r), false)
                return@request
            }
            if (count <= DiagProtocol.ZKE5_FIRST_BLOCK) {
                DiagRepository.setFaults(DiagRepository.Faults(unit, listOf(r.data), System.currentTimeMillis()))
                DiagRepository.setStatus(after ?: "", false)
                return@request
            }
            request(myJob, unit.address, byteArrayOf(0x04, 0x01), { r2 ->
                if (r2 != null && r2.result == DiagProtocol.OK) {
                    DiagRepository.setFaults(DiagRepository.Faults(unit, listOf(r.data, r2.data), System.currentTimeMillis()))
                    DiagRepository.setStatus(after ?: "", false)
                } else {
                    DiagRepository.setStatus(failure(r2), false)
                }
            })
        })
    }

    /** The airbag (MRS4), as INPA reads it: 04 00 says how many faults, then 04 nn, last first. */
    private fun readMrs4(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        request(myJob, unit.address, byteArrayOf(0x04, 0x00), { r ->
            val count = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.smgFaultCount(it.data) }
            if (r == null || count == null) {
                DiagRepository.setStatus(failure(r), false)
                return@request
            }
            if (count > DiagProtocol.MRS4_MAX_FAULTS) {
                DiagRepository.setStatus("The airbag reports $count faults, more than it can store", false)
                return@request
            }
            val replies = arrayListOf(r.data)
            fun next(n: Int) {
                if (n < 1) {
                    DiagRepository.setFaults(DiagRepository.Faults(unit, replies.toList(), System.currentTimeMillis()))
                    DiagRepository.setStatus(after ?: "", false)
                    return
                }
                request(myJob, unit.address, byteArrayOf(0x04, n.toByte()), { r2 ->
                    if (r2 == null || r2.result != DiagProtocol.OK) {
                        DiagRepository.setStatus(failure(r2), false)
                        return@request
                    }
                    replies.add(r2.data)
                    next(n - 1)
                })
            }
            next(count)
        })
    }

    /** The SMG, as INPA reads it: 04 01, 04 02, ... one fault per reply, each saying how many there are. */
    private fun readSmg(myJob: Int, unit: DiagProtocol.ControlUnit, after: String?) {
        val replies = ArrayList<ByteArray>()
        fun next(n: Int) {
            request(myJob, unit.address, byteArrayOf(0x04, n.toByte()), { r ->
                val count = r?.takeIf { it.result == DiagProtocol.OK }?.let { DiagProtocol.smgFaultCount(it.data) }
                if (r == null || count == null) {
                    DiagRepository.setStatus(failure(r), false)
                    return@request
                }
                if (count > 0) replies.add(r.data)
                if (count > 0 && n < minOf(count, SMG_MAX_FAULTS)) {
                    DiagRepository.setStatus("Reading the ${unit.name} fault memory ($n of $count)...", true)
                    next(n + 1)
                } else {
                    DiagRepository.setFaults(DiagRepository.Faults(unit, replies.toList(), System.currentTimeMillis()))
                    DiagRepository.setStatus(after ?: "", false)
                }
            })
        }
        next(1)
    }

    /** Clears [unit]'s fault memory (the dashboard refuses with the engine running), then reads it again. */
    fun clear(scanned: DiagProtocol.ControlUnit) {
        val myJob = ++job
        val unit = DiagProtocol.variantOf(scanned,
            DiagRepository.found?.firstOrNull { it.unit.address == scanned.address }?.raw)
        DiagRepository.setStatus("Clearing the ${unit.name} fault memory...", true)
        val requests = DiagProtocol.clearRequests(unit)
        fun attempt(step: Int, n: Int) {
            request(myJob, unit.address, requests[step], { r ->
                when {
                    r?.result == DiagProtocol.OK && step + 1 < requests.size -> attempt(step + 1, 1)
                    r?.result == DiagProtocol.OK -> {
                        Log.i(TAG, "Diag: %02X fault memory cleared".format(unit.address))
                        main.postDelayed({ if (myJob == job) read(unit, "Fault memory cleared") }, 1000)
                    }
                    // A1 = busy: the airbag (MRS4) answers that at first. INPA's FS_LOESCHEN
                    // waits a second and asks again, up to ten times.
                    !unit.kwp && r?.result == DiagProtocol.REJECTED && DiagProtocol.status(r.data) == STATUS_BUSY &&
                        n < CLEAR_TRIES -> {
                        DiagRepository.setStatus("Clearing the ${unit.name} fault memory (busy, trying again)...", true)
                        main.postDelayed({ if (myJob == job) attempt(step, n + 1) }, CLEAR_RETRY_MS)
                    }
                    else -> DiagRepository.setStatus("Not cleared: ${failure(r)}", false)
                }
            }, kwp = unit.kwp)
        }
        attempt(0, 1)
    }

    private fun failure(r: DiagProtocol.Reply?): String = when {
        r == null -> "No reply from the dashboard"
        r.result == DiagProtocol.REJECTED && r.data.size > 6 && (r.data[0].toInt() and 0xFF) == 0xB8 ->
            "The control unit refused (code %02X)".format(r.data[6].toInt() and 0xFF)  // KWP2000: 7F <service> <code>
        r.result == DiagProtocol.REJECTED -> "The control unit refused (status %02X)".format(DiagProtocol.status(r.data))
        else -> DiagProtocol.resultText(r.result)
    }

    companion object {
        private const val TAG = "E46Nav"
        private const val REQUEST_TIMEOUT_MS = 5000L
        private const val SMG_MAX_FAULTS = 16  // as INPA's FS_LESEN
        private const val STATUS_BUSY = 0xA1
        private const val CLEAR_TRIES = 10       // as INPA's FS_LOESCHEN (MRS4)
        private const val CLEAR_RETRY_MS = 1000L
        private const val NAVMK_RETRY_MS = 200L
    }
}
