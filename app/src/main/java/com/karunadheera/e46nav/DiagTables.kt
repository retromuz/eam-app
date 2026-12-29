package com.karunadheera.e46nav

import android.content.Context
import android.util.Log
import org.json.JSONObject

/** Loads a control unit's fault table (assets/diag/<sgbd>.json, made by tools/prg) once. */
object DiagTables {
    private val cache = HashMap<String, DiagProtocol.FaultTable?>()

    @Synchronized
    fun get(context: Context, sgbd: String?): DiagProtocol.FaultTable? {
        if (sgbd == null) return null
        return cache.getOrPut(sgbd) {
            runCatching {
                val text = context.assets.open("diag/$sgbd.json").use { it.readBytes().toString(Charsets.UTF_8) }
                parse(JSONObject(text))
            }.onFailure { Log.w("E46Nav", "Diag: no fault table for $sgbd", it) }.getOrNull()
        }
    }

    private fun key(k: String): Int? = k.toIntOrNull(16)

    private fun ints(a: org.json.JSONArray): List<Int> = (0 until a.length()).map { a.getInt(it) }

    private fun parse(j: JSONObject): DiagProtocol.FaultTable {
        val faults = HashMap<Int, DiagProtocol.FaultDef>()
        var unknown: DiagProtocol.FaultDef? = null
        val jf = j.getJSONObject("faults")
        // SMG: the conditions per fault are in a table of their own ("XY" = any other fault).
        val envMatrix = j.optJSONObject("envMatrix")
        for (k in jf.keys()) {
            val o = jf.getJSONObject(k)
            val envIds = o.optJSONArray("env")?.let { ints(it) }
                ?: envMatrix?.let { m -> (m.optJSONArray(k) ?: m.optJSONArray("XY"))?.let { ints(it) } }
                ?: emptyList()
            val def = DiagProtocol.FaultDef(o.getString("de"), o.getString("en"), envIds)
            val code = key(k)
            if (code == null) unknown = def else faults[code] = def
        }
        val types = HashMap<Int, String>()
        val jt = j.getJSONObject("types")
        for (k in jt.keys()) key(k)?.let { types[it] = jt.getJSONObject(k).getString("en") }
        val matrix = HashMap<Int, List<Int>>()
        var defaultMatrix: List<Int>? = null
        val jm = j.getJSONObject("typeMatrix")
        for (k in jm.keys()) {
            val row = ints(jm.getJSONArray(k))
            val code = key(k)
            if (code == null) defaultMatrix = row else matrix[code] = row
        }
        val env = HashMap<Int, DiagProtocol.EnvDef>()
        val je = j.getJSONObject("env")
        for (k in je.keys()) {
            val o = je.getJSONObject(k)
            key(k)?.let {
                env[it] = if (o.has("mult")) {
                    DiagProtocol.EnvDef(o.getString("de"), o.getString("en"), o.getString("unit"),
                        o.getDouble("mult") / o.getDouble("div"), o.getDouble("add"),
                        o.optString("type"), o.optInt("mask"), o.optString("enum"))
                } else {
                    DiagProtocol.EnvDef(o.getString("de"), o.getString("en"), o.getString("unit"),
                        o.getDouble("a"), o.getDouble("b"))
                }
            }
        }
        val enums = HashMap<String, Map<String, String>>()
        j.optJSONObject("enums")?.let { je2 ->
            for (name in je2.keys()) {
                val o = je2.getJSONObject(name)
                enums[name] = o.keys().asSequence().associateWith { o.getJSONObject(it).getString("en") }
            }
        }
        val masks = j.optJSONArray("typeMasks")?.let { ints(it) }
        return DiagProtocol.FaultTable(faults, unknown, types, matrix, defaultMatrix, env, enums, masks)
    }
}
