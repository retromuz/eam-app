package com.karunadheera.e46nav

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Diagnosis screen's state: what the K-Line scan found, the fault memory last read and
 * what is happening. BleLink's DiagClient fills it in; listeners run on the main thread.
 */
object DiagRepository {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** [raw]: the identification reply as received (empty if there wasn't a usable one). */
    data class Found(val unit: DiagProtocol.ControlUnit, val ident: String, val raw: ByteArray = ByteArray(0))

    /**
     * A fault memory read: the raw DS2 replies (one for the DME; one per fault for the SMG,
     * none when it has no faults) and when it finished.
     */
    /** [labels]: for a unit not decoded yet, what was asked for each reply ("04 00 -> "). */
    data class Faults(
        val unit: DiagProtocol.ControlUnit, val replies: List<ByteArray>, val atMs: Long,
        val labels: List<String> = emptyList(),
    )

    /** The connected dashboard has DIAG (null: not connected / not known yet). */
    @Volatile var supported: Boolean? = null
        private set

    /** Scanning, reading or clearing. */
    @Volatile var busy = false
        private set

    @Volatile var status: String = ""
        private set

    /** Null until a scan has finished. */
    @Volatile var found: List<Found>? = null
        private set

    @Volatile var faults: Faults? = null
        private set

    /** The dashboard's DIAG version (2: KWP2000 too, for the DSC); 0 when not known. */
    @Volatile var version: Int = 0
        private set

    fun setVersion(v: Int) {
        version = v
    }

    fun setSupported(s: Boolean?) {
        supported = s
        changed()
    }

    fun setStatus(text: String, busy: Boolean) {
        status = text
        this.busy = busy
        changed()
    }

    fun setFound(list: List<Found>?) {
        found = list
        changed()
    }

    fun setFaults(f: Faults?) {
        faults = f
        changed()
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    private fun changed() {
        main.post { listeners.forEach { it() } }
    }
}
