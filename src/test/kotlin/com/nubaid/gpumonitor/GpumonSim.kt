package com.nubaid.gpumonitor

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * What gpumon.exe prints for one of the adapter fixtures in
 * src/test/resources/adapters, by gpumon's own rules (collector/gpumon.cs):
 *
 * - Dxgi.Enumerate: DXGI rows in order, a repeated LUID dropped, the id is
 *   the position in that list. A row with the software flag (2) or
 *   Microsoft's vendor id (0x1414) is hidden: never shown, but its counters
 *   are claimed. Integrated means not NVIDIA and at most 2048 MB of VRAM.
 * - Main: the first line comes before any counter read (source "dxgi", no
 *   readings). Then one Collect, then per sample a Collect, a snapshot line
 *   and, when something new was noted, a diag line.
 * - Collect: an adapter is seen when an engine or adapter-memory counter
 *   instance names its LUID. On the first Collect with any counter LUID,
 *   Map runs: an adapter not seen that has the name of one that is seen is
 *   hidden as a duplicate; if exactly one adapter is then still not seen and
 *   exactly one counter LUID with a 3D engine belongs to no adapter, the two
 *   are taken as one. With no counter LUID at all Map never runs and no diag
 *   line is printed.
 * - Fill: an adapter is live when seen (or it has memory or load); util,
 *   engines and memory use only then. memTotalMB above 512 MB.
 *
 * The fixtures carry no power states, so power is null, as in Windows
 * Sandbox. Re-enumeration starts at sample 30, so these four lines never
 * reach it. [noDxgi]: DXGI listed nothing.
 */
internal object GpumonSim {

    private class Adapter(
        val id: Int, val name: String, val vendor: String, val luid: Long,
        val vramMB: Long, val sharedMB: Long, var hidden: Boolean, val integrated: Boolean,
    ) {
        var seenGen = -1
        var ghost = false
        var hasMem = false
        var util = 0.0
        var ded = 0.0
        var shared = 0.0
        val engines = LinkedHashMap<String, Double>()
    }

    private class Engine(val luid: Long, val type: String) {
        var gen = -1
        var sum = 0.0
    }

    private class Sample(val kind: Char, val luid: Long, val key: String, val type: String, val value: Double)

    private const val MB = 1048576.0

    fun lines(fixtureJson: String, noDxgi: Boolean = false): List<String> {
        val fx = JsonParser.parseString(fixtureJson).asJsonObject
        val adapters = if (noDxgi) mutableListOf() else enumerate(fx)
        val byLuid = LinkedHashMap<Long, Adapter>()
        adapters.forEach { byLuid[it.luid] = it }
        val samples = samples(fx)
        val engines = LinkedHashMap<String, Engine>()
        val seen = LinkedHashSet<Long>()
        val notes = mutableListOf<String>()
        var gen = 0
        var mapped = false
        var diagPending = false

        fun collect() {
            gen++
            seen.clear()
            adapters.forEach { it.util = 0.0; it.ded = 0.0; it.shared = 0.0; it.hasMem = false; it.engines.clear() }
            for (s in samples) {
                when (s.kind) {
                    'e' -> {
                        val e = engines.getOrPut(s.key) { Engine(s.luid, s.type) }
                        if (e.gen != gen) { e.gen = gen; e.sum = 0.0 }
                        if (s.value > 0) e.sum += s.value
                    }
                    'd', 's' -> {
                        seen += s.luid
                        val a = byLuid[s.luid] ?: continue
                        a.seenGen = gen
                        a.hasMem = true
                        if (s.kind == 's') a.shared += s.value else a.ded += s.value
                    }
                }
            }
            for (e in engines.values) {
                if (e.gen != gen) continue
                seen += e.luid
                val a = byLuid[e.luid] ?: continue
                a.seenGen = gen
                val v = minOf(100.0, e.sum)
                if (v > a.util) a.util = v
                if ((a.engines[e.type] ?: -1.0) < v) a.engines[e.type] = v
            }
            for (a in adapters) {
                if (a.ghost && a.seenGen == gen) {
                    a.ghost = false; a.hidden = false
                    notes += "showing ${a.name} ${hex(a.luid)} again: its counters appeared"; diagPending = true
                }
            }
            if (seen.isNotEmpty() && !mapped) {
                diagPending = true
                mapped = true
                val missing = adapters.filter { !it.hidden && it.seenGen != gen }.toMutableList()
                for (i in missing.indices.reversed()) {
                    val m = missing[i]
                    if (adapters.any { it !== m && !it.hidden && it.name == m.name && it.seenGen == gen }) {
                        m.hidden = true; m.ghost = true
                        notes += "hid duplicate ${m.name} ${hex(m.luid)}"
                        missing.removeAt(i)
                    }
                }
                if (missing.size == 1) {
                    val unknown = seen.filter { l ->
                        !byLuid.containsKey(l) && engines.values.any { it.gen == gen && it.luid == l && it.type.startsWith("3D", ignoreCase = true) }
                    }
                    if (unknown.size == 1) {
                        byLuid[unknown[0]] = missing[0]
                        notes += "mapped counter LUID ${hex(unknown[0])} to ${missing[0].name} ${hex(missing[0].luid)}"
                    }
                }
            }
        }

        fun fill(ts: Long, counters: Boolean): String {
            val sb = StringBuilder()
            sb.append("{\"v\":2,\"ts\":").append(ts).append(",\"platform\":\"windows\",\"source\":\"").append(if (counters) "pdh" else "dxgi").append('"')
            sb.append(",\"sampleMs\":").append(if (counters) 1 else 0)
            sb.append(",\"procDetail\":false,\"onBattery\":null,\"adapters\":[")
            var first = true
            for (a in adapters) {
                if (a.hidden) continue
                if (!first) sb.append(',')
                first = false
                val live = counters && (a.seenGen == gen || a.hasMem || a.util > 0)
                sb.append("{\"id\":").append(a.id).append(",\"name\":").append(str(a.name)).append(",\"vendor\":").append(str(a.vendor))
                sb.append(",\"integrated\":").append(a.integrated).append(",\"luid\":\"").append(hex(a.luid)).append('"')
                sb.append(",\"util\":").append(if (live) num(a.util) else "null")
                sb.append(",\"engines\":{")
                if (live) sb.append(a.engines.filter { it.value >= 0.05 }.entries.joinToString(",") { "${str(it.key)}:${num(it.value)}" })
                sb.append('}')
                sb.append(",\"memUsedMB\":").append(if (live && a.hasMem) Math.round(a.ded / MB).toString() else "null")
                sb.append(",\"memSharedMB\":").append(if (live && a.hasMem) Math.round(a.shared / MB).toString() else "null")
                sb.append(",\"memTotalMB\":").append(if (a.vramMB > 512) a.vramMB.toString() else "null")
                sb.append(",\"memSharedTotalMB\":").append(if (a.sharedMB > 0) a.sharedMB.toString() else "null")
                sb.append(",\"power\":null,\"top\":null}")
            }
            sb.append("],\"processes\":[]}")
            return sb.toString()
        }

        fun diag(): String {
            diagPending = false
            val dx = adapters.joinToString(",") {
                "{\"id\":${it.id},\"name\":${str(it.name)},\"luid\":\"${hex(it.luid)}\",\"vramMB\":${it.vramMB}," +
                    "\"hidden\":${it.hidden},\"inCounters\":${it.seenGen == gen}}"
            }
            return "{\"diag\":{\"dxgi\":[$dx],\"counterLuids\":[${seen.joinToString(",") { "\"${hex(it)}\"" }}]," +
                "\"notes\":[${notes.joinToString(",") { str(it) }}]}}"
        }

        val out = mutableListOf<String>()
        val t0 = 1_700_000_000_000L
        out += fill(t0, counters = false)
        collect()
        for (i in 1..2) {
            collect()
            out += fill(t0 + i * 2000L, counters = true)
            if (diagPending) out += diag()
        }
        return out
    }

    private fun enumerate(fx: JsonObject): MutableList<Adapter> {
        val list = mutableListOf<Adapter>()
        for (e in fx.getAsJsonArray("dxgi") ?: return list) {
            val d = e.asJsonObject
            val luid = luid(d.get("luidKey").asString)
            if (list.any { it.luid == luid }) continue
            val vid = hexOrNum(d, "vendorId")
            val vram = d.get("dedicatedMB").asLong
            val vendor = when (vid) {
                0x10DEL -> "nvidia"
                0x8086L -> "intel"
                0x1002L, 0x1022L -> "amd"
                0x5143L -> "qualcomm"
                else -> "other"
            }
            list += Adapter(
                id = list.size, name = d.get("name").asString.trim(), vendor = vendor, luid = luid,
                vramMB = vram, sharedMB = d.get("sharedMB").asLong,
                hidden = (hexOrNum(d, "flags") and 2L) != 0L || vid == 0x1414L,
                integrated = vendor != "nvidia" && vram <= 2048,
            )
        }
        return list
    }

    private val ENGINE = Regex("^pid_\\d+_luid_0x([0-9a-f]+)_0x([0-9a-f]+)_phys_(\\d+)_eng_(\\d+)_engtype_(.*)$", RegexOption.IGNORE_CASE)
    private val ADAPTER_MEM = Regex("^luid_0x([0-9a-f]+)_0x([0-9a-f]+)_phys_(\\d+)$", RegexOption.IGNORE_CASE)

    private fun samples(fx: JsonObject): List<Sample> {
        val out = mutableListOf<Sample>()
        val arr = fx.get("samples")?.takeIf { it.isJsonArray }?.asJsonArray ?: return out
        for (e in arr) {
            val s = e.asJsonObject
            val path = s.get("path").asString.lowercase()
            val inst = s.get("instance").asString
            val v = s.get("value").asDouble
            when {
                path.contains("\\gpu engine(") -> ENGINE.find(inst)?.let { m ->
                    val l = luid(m.groupValues[1], m.groupValues[2])
                    out += Sample('e', l, "$l/${m.groupValues[3]}/${m.groupValues[4]}", m.groupValues[5], v)
                }
                path.contains("\\gpu adapter memory(") -> ADAPTER_MEM.find(inst)?.let { m ->
                    val l = luid(m.groupValues[1], m.groupValues[2])
                    when {
                        path.endsWith("dedicated usage") -> out += Sample('d', l, "", "", v)
                        path.endsWith("shared usage") -> out += Sample('s', l, "", "", v)
                    }
                }
            }
        }
        return out
    }

    private fun hexOrNum(o: JsonObject, k: String): Long {
        val p = o.get(k).asJsonPrimitive
        return if (p.isString) java.lang.Long.decode(p.asString) else p.asLong
    }

    private fun luid(key: String): Long {
        val (hi, lo) = key.split('_')
        return luid(hi, lo)
    }

    private fun luid(hi: String, lo: String): Long = (java.lang.Long.parseLong(hi, 16) shl 32) or java.lang.Long.parseLong(lo, 16)

    private fun hex(l: Long): String = "0x" + java.lang.Long.toHexString(l)

    private val gson = Gson()

    private fun str(s: String): String = gson.toJson(s)

    /** gpumon's Json.Num: one decimal, dropped when it is 0. */
    private fun num(v: Double): String {
        val t = Math.round(v * 10.0)
        return if (t % 10 == 0L) (t / 10).toString() else "${t / 10}.${Math.abs(t % 10)}"
    }
}
