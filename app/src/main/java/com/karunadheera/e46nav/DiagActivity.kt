package com.karunadheera.e46nav

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Fault memory, as INPA shows it: scan the dashboard's K-Line for control units, read a
 * unit's faults (names from its INPA description file, assets/diag) and clear them.
 */
class DiagActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var scanButton: Button
    private lateinit var unitsBox: LinearLayout
    private lateinit var faultsBox: LinearLayout
    private val listener: () -> Unit = { refresh() }
    private var shownFaults: DiagRepository.Faults? = null
    private var shownFound: List<DiagRepository.Found>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Fault memory"
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(text("Reads the fault memory of the car's control units, like INPA. " +
            "Ignition on (key position 2). Clearing needs the engine off.", 14f))
        scanButton = Button(this).apply {
            text = "Scan the car"
            setOnClickListener { LinkService.diagScan(this@DiagActivity) }
        }
        root.addView(scanButton)
        status = text("", 14f).apply { setTypeface(typeface, Typeface.ITALIC) }
        root.addView(status)
        unitsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(unitsBox)
        faultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(faultsBox)
        val scroll = ScrollView(this).apply {
            clipToPadding = false
            addView(root)
        }
        setContentView(scroll)
        SystemBars.pad(this, scroll)
    }

    override fun onResume() {
        super.onResume()
        DiagRepository.addListener(listener)
        refresh()
    }

    override fun onPause() {
        super.onPause()
        DiagRepository.removeListener(listener)
    }

    private fun refresh() {
        val busy = DiagRepository.busy
        status.text = when {
            DiagRepository.status.isNotEmpty() -> DiagRepository.status
            DiagRepository.supported == false -> "The dashboard's firmware has no fault memory reading yet - update it first"
            DiagRepository.found == null -> "Tap Scan the car to find the control units"
            else -> ""
        }
        scanButton.isEnabled = !busy
        val found = DiagRepository.found
        if (found !== shownFound) {
            shownFound = found
            unitsBox.removeAllViews()
            if (found != null) {
                unitsBox.addView(heading("Control units"))
                for (f in found) {
                    unitsBox.addView(Button(this).apply {
                        isAllCaps = false
                        text = buildString {
                            append(f.unit.name).append("  (%02X)".format(f.unit.address))
                            if (f.ident.isNotEmpty()) append("\n").append(f.ident)
                        }
                        setOnClickListener { LinkService.diagRead(this@DiagActivity, f.unit.address) }
                    })
                }
            }
        }
        for (i in 0 until unitsBox.childCount) unitsBox.getChildAt(i).isEnabled = !busy
        val faults = DiagRepository.faults
        if (faults !== shownFaults) {
            shownFaults = faults
            showFaults(faults)
        }
        for (i in 0 until faultsBox.childCount) {
            val v = faultsBox.getChildAt(i)
            if (v is Button) v.isEnabled = !busy
        }
    }

    private fun showFaults(f: DiagRepository.Faults?) {
        faultsBox.removeAllViews()
        if (f == null) return
        val unit = f.unit
        faultsBox.addView(heading("${unit.name} - fault memory"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "Read again"
            setOnClickListener { LinkService.diagRead(this@DiagActivity, unit.address) }
        })
        row.addView(Button(this).apply {
            text = "Clear faults"
            setOnClickListener { confirmClear(unit) }
        })
        for (i in 0 until row.childCount) {
            row.getChildAt(i).layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_copy)
            contentDescription = "Copy report"
            // A borderless, round touch ripple, as for an action icon.
            val tv = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
            setBackgroundResource(tv.resourceId)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            if (android.os.Build.VERSION.SDK_INT >= 26) tooltipText = "Copy report"
            setOnClickListener { copyReport() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        })
        faultsBox.addView(row)

        val table = DiagTables.get(this, unit.sgbd)
        val raw = f.replies.mapIndexed { i, r -> f.labels.getOrElse(i) { "" } + DiagProtocol.hex(r) }.joinToString("\n")
        val cards: List<View>? = when (unit.reader) {
            DiagProtocol.Reader.MSS54 ->
                f.replies.firstOrNull()?.let { DiagProtocol.parseDmeFaults(it, table) }?.map { faultCard(it, table) }
            DiagProtocol.Reader.SMG2 -> {
                val list = f.replies.map { DiagProtocol.parseSmgFault(it) }
                if (list.any { it == null }) null else list.map { smgCard(it!!, table) }
            }
            DiagProtocol.Reader.EWS3 ->
                f.replies.firstOrNull()?.let { DiagProtocol.parseEws3(it, f.replies.getOrNull(1)) }?.map { ewsCard(it, table) }
            DiagProtocol.Reader.DSC_MK60 -> f.replies.firstOrNull()?.let { DiagProtocol.parseDscList(it) }?.let { codes ->
                val details = f.replies.drop(1).mapNotNull { DiagProtocol.parseDscDetail(it) }.associateBy { it.code }
                codes.map { code -> dscCard(code, details[code], table) }
            }
            DiagProtocol.Reader.ZKE5, DiagProtocol.Reader.ZKE5_S12 ->
                f.replies.firstOrNull()?.let { DiagProtocol.parseZke5(it, f.replies.getOrNull(1), unit.reader == DiagProtocol.Reader.ZKE5_S12) }
                    ?.map { ewsCard(it, table) }
            DiagProtocol.Reader.NAVMK -> f.replies.firstOrNull()?.let { DiagProtocol.parseNavmk(it) }?.map { k ->
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(12), 0, dp(4))
                    val def = table?.fault(k.code)
                    addView(text("${k.code} (${"%02X".format(k.code)})  ${def?.en ?: "Unknown fault"}", 17f).apply {
                        setTypeface(typeface, Typeface.BOLD)
                    })
                    if (def != null) addView(text(def.de, 12f).apply { alpha = 0.6f })
                    addView(text(table?.types?.get(k.status) ?: "Type %02X".format(k.status), 14f))
                    addView(text("Occurred ${k.frequency} time${if (k.frequency == 1) "" else "s"}", 14f))
                }
            }
            DiagProtocol.Reader.RLS_DS2, DiagProtocol.Reader.VM5IBUS, DiagProtocol.Reader.BM46WIDE -> f.replies.firstOrNull()
                ?.let {
                    when (unit.reader) {
                        DiagProtocol.Reader.VM5IBUS -> DiagProtocol.parseVm5(it)
                        DiagProtocol.Reader.BM46WIDE -> DiagProtocol.parseVm5(it, DiagProtocol.BM46_MAX_FAULTS)
                        else -> DiagProtocol.parseRls(it)
                    }
                }
                ?.map { k ->
                    // No type texts for these: the name and how often.
                    LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(12), 0, dp(4))
                        val def = table?.fault(k.code)
                        addView(text("${k.code} (${"%02X".format(k.code)})  ${def?.en ?: "Unknown fault"}", 17f).apply {
                            setTypeface(typeface, Typeface.BOLD)
                        })
                        if (def != null) addView(text(def.de, 12f).apply { alpha = 0.6f })
                        addView(text("Occurred ${k.frequency} time${if (k.frequency == 1) "" else "s"}", 14f))
                    }
                }
            DiagProtocol.Reader.RADIO -> f.replies.firstOrNull()?.let { DiagProtocol.parseRadio(it) }?.map { ewsCard(it, table) }
            DiagProtocol.Reader.SM46C -> f.replies.firstOrNull()?.let { DiagProtocol.parseSm46c(it, f.replies.drop(1)) }
                ?.map { ewsCard(it, table) }
            DiagProtocol.Reader.LSZ_2 -> DiagProtocol.parseLsz(f.replies.drop(1))?.map { ewsCard(it, table) }
            DiagProtocol.Reader.KOMBI46, DiagProtocol.Reader.IHKA46_3, DiagProtocol.Reader.PDCACT -> when (unit.reader) {
                DiagProtocol.Reader.IHKA46_3 -> DiagProtocol.parseIhka(f.replies)
                DiagProtocol.Reader.PDCACT -> DiagProtocol.parsePdc(f.replies)
                else -> f.replies.firstOrNull()?.let { DiagProtocol.parseKombi(it) }
            }?.map { k ->
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(12), 0, dp(4))
                    cardHead(this, k.code, k.status, k.frequency, table)
                }
            }
            DiagProtocol.Reader.CVM_II -> f.replies.firstOrNull()?.let { first ->
                val n = DiagProtocol.smgFaultCount(first)
                if (n != null && n > DiagProtocol.CVM_MAX_FAULTS) null  // shown raw
                else DiagProtocol.parseCvm(first, f.replies.drop(1))?.map { cvmCard(it, table) }
            }
            DiagProtocol.Reader.MRS4 -> {
                val list = f.replies.drop(1).map { DiagProtocol.parseMrs4Fault(it) }
                if (list.any { it == null }) null else list.map { mrsCard(it!!, table) }
            }
            null -> null
        }
        if (cards == null) {
            faultsBox.addView(text("This control unit's replies aren't decoded yet. Its replies:", 14f))
            faultsBox.addView(mono(raw))
            return
        }
        if (cards.isEmpty()) {
            faultsBox.addView(text("No faults stored.", 16f))
            return
        }
        faultsBox.addView(text("${cards.size} fault${if (cards.size == 1) "" else "s"} stored", 14f))
        for (c in cards) faultsBox.addView(c)
        faultsBox.addView(text("Raw reply", 12f))
        faultsBox.addView(mono(raw))
    }

    /** The fault's heading lines: code, name (and INPA's German), type texts, frequency. */
    private fun cardHead(card: LinearLayout, code: Int, status: Int, frequency: Int, table: DiagProtocol.FaultTable?) {
        val def = table?.fault(code)
        card.addView(text("$code (${"%02X".format(code)})  ${def?.en ?: "Unknown fault"}", 17f).apply {
            setTypeface(typeface, Typeface.BOLD)
        })
        if (def != null) card.addView(text(def.de, 12f).apply { alpha = 0.6f })
        for (t in table?.typeTexts(code, status).orEmpty()) card.addView(text(t, 14f))
        card.addView(text("Occurred $frequency time${if (frequency == 1) "" else "s"}  (status ${"%02X".format(status)})", 14f))
    }

    private fun dscCard(code: Int, fault: DiagProtocol.DscFault?, table: DiagProtocol.FaultTable?): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(4))
        }
        val def = table?.faults?.get(code)
        card.addView(text("${"%04X".format(code)}  ${def?.en ?: "Unknown fault"}", 17f).apply {
            setTypeface(typeface, Typeface.BOLD)
        })
        if (def != null && def.de.isNotEmpty()) card.addView(text(def.de, 12f).apply { alpha = 0.6f })
        if (fault == null) {
            card.addView(text("Details not read", 14f))
            return card
        }
        for (t in DiagProtocol.dscStatusTexts(fault.status)) card.addView(text(t, 14f))
        card.addView(text("Occurred ${fault.frequency} time${if (fault.frequency == 1) "" else "s"}  " +
            "(status ${"%02X".format(fault.status)}, logistic counter ${fault.logistic})", 14f))
        card.addView(text("At the time", 14f).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(6), 0, 0)
        })
        card.addView(text("Mileage: ${fault.odometerKm?.let { "$it km" } ?: "not known"}", 14f))
        card.addView(text("Road speed: ${fault.speedKmh} km/h", 14f))
        val on = DiagProtocol.dscActiveSwitches(fault.flags)
        card.addView(text(if (on.isEmpty()) "No switches or interventions active" else on.joinToString("\n"), 14f))
        return card
    }

    private fun cvmCard(fault: DiagProtocol.CvmFault, table: DiagProtocol.FaultTable?): View {
        val card = ewsCard(DiagProtocol.EwsFault(fault.code, fault.frequency, fault.static), table) as LinearLayout
        card.addView(text("Outside temperature: ${fault.outsideC} °C", 14f))
        return card
    }

    private fun mrsCard(fault: DiagProtocol.MrsFault, table: DiagProtocol.FaultTable?): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(4))
        }
        cardHead(card, fault.code, fault.status, fault.frequency, table)
        card.addView(text("Fault clock: ${fault.clockStart} s at start, ${fault.clockEnd} s at end", 14f))
        return card
    }

    private fun ewsCard(fault: DiagProtocol.EwsFault, table: DiagProtocol.FaultTable?): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(4))
        }
        val def = table?.fault(fault.code)
        card.addView(text("${fault.code} (${"%02X".format(fault.code)})  ${def?.en ?: "Unknown fault"}", 17f).apply {
            setTypeface(typeface, Typeface.BOLD)
        })
        if (def != null) card.addView(text(def.de, 12f).apply { alpha = 0.6f })
        card.addView(text(table?.types?.get(if (fault.static) 1 else 0) ?: if (fault.static) "Static fault" else "Intermittent fault", 14f))
        card.addView(text("Occurred ${fault.frequency} time${if (fault.frequency == 1) "" else "s"}", 14f))
        return card
    }

    private fun smgCard(fault: DiagProtocol.SmgFault, table: DiagProtocol.FaultTable?): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(4))
        }
        cardHead(card, fault.code, fault.status, fault.frequency, table)
        val ids = table?.fault(fault.code)?.env.orEmpty()
        fault.sets.forEachIndexed { i, set ->
            if (i > 0 && set.all { it == 0 }) return@forEachIndexed
            card.addView(text(when (i) { 0 -> "First occurrence"; 1 -> "Second"; else -> "Latest" }, 14f).apply {
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(6), 0, 0)
            })
            set.forEachIndexed { j, raw ->
                val id = ids.getOrNull(j)
                val line = when {
                    id == null -> "Value ${j + 1}: ${"%04X".format(raw)}"
                    else -> table?.describeSmg(id, raw)?.let { "${it.first}: ${it.second}" }
                }
                if (line != null) card.addView(text(line, 14f))
            }
        }
        return card
    }

    private fun faultCard(fault: DiagProtocol.DmeFault, table: DiagProtocol.FaultTable?): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(4))
        }
        cardHead(card, fault.code, fault.status, fault.frequency, table)
        card.addView(text("Logistic counter ${fault.logistic}", 12f).apply { alpha = 0.6f })
        fault.sets.forEachIndexed { i, set ->
            if (set.values.all { it.raw == 0 } && set.hoursAgo == 0.0 && i > 0) return@forEachIndexed
            val label = when (i) { 0 -> "First occurrence"; 1 -> "Second"; else -> "Latest" }
            card.addView(text("$label, %.1f operating hours ago".format(set.hoursAgo), 14f).apply {
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(6), 0, 0)
            })
            for (v in set.values) {
                val env = table?.env?.get(v.id)
                card.addView(text(if (env == null) "Condition %02X: raw %d".format(v.id, v.raw)
                    else "${env.en}: ${format(env.value(v.raw))} ${env.unit}".trimEnd(), 14f))
            }
        }
        return card
    }

    private fun format(v: Double): String = DiagProtocol.formatNumber(v)

    /** Everything the fault memory page shows, as plain text (the buttons left out), to the clipboard. */
    private fun copyReport() {
        val lines = ArrayList<String>()
        fun walk(v: View) {
            when (v) {
                is Button -> Unit
                is TextView -> v.text?.toString()?.takeIf { it.isNotBlank() }?.let { lines.add(it) }
                is android.view.ViewGroup -> for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(faultsBox)
        val f = DiagRepository.faults
        val head = buildString {
            append("E46 Nav fault memory report")
            if (f != null) append(" - ").append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(f.atMs)))
            val found = DiagRepository.found?.firstOrNull { it.unit.address == f?.unit?.address }
            found?.ident?.takeIf { it.isNotEmpty() }?.let { append("\nIdentification: ").append(it) }
            // The raw reply too: INPA picks the unit's description file from its bytes.
            found?.raw?.takeIf { it.isNotEmpty() }?.let { append("\nIdentification reply: ").append(DiagProtocol.hex(it)) }
        }
        val report = head + "\n\n" + lines.joinToString("\n")
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Fault memory report", report))
        // Android 13+ shows its own confirmation when something is copied.
        if (android.os.Build.VERSION.SDK_INT < 33) {
            android.widget.Toast.makeText(this, "Report copied", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmClear(unit: DiagProtocol.ControlUnit) {
        AlertDialog.Builder(this)
            .setTitle("Clear the ${unit.name} fault memory?")
            .setMessage("Every stored fault and its recorded conditions are deleted, as INPA's clear does. " +
                "Ignition on, engine off. The faults are read again afterwards: one that is still there comes back.")
            .setPositiveButton("Clear") { _, _ -> LinkService.diagClear(this, unit.address) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float): TextView = TextView(this).apply {
        text = s
        textSize = size
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun heading(s: String): TextView = text(s, 18f).apply {
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(16), 0, dp(4))
    }

    private fun mono(s: String): TextView = text(s, 12f).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
    }
}
