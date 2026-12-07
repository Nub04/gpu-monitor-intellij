package com.nubaid.gpumonitor

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * gpumon.exe's output, one JSON object per line, mapped to the plugin's model.
 *
 * Platform-free so it can be tested without an IDE or Windows.
 *
 * gpumon reads adapters, GPU counters, processes and each GPU's power state;
 * NVIDIA temperature, power, clocks and fan come from nvidia-smi
 * ([NvidiaSensors]). Its format differs from the PowerShell collector's in
 * these ways, and the mapping evens them out:
 * - LUIDs are written as one hex number ("0x111d2"); the model keys them as
 *   unsigned high and low parts ("0_111d2"), as the PowerShell collector does.
 * - Counter instance names keep their case ("3D"); the PowerShell collector
 *   gets them in lower case, which is what the dashboard showed.
 * - Adapter ids are DXGI positions with hidden adapters left out; the model
 *   numbers the listed adapters from 0.
 * - An adapter the counters did not see in this sample has util null.
 */
internal object HelperJson {

    sealed interface Line

    class Adapter(val model: GpuAdapter, val live: Boolean, val power: String?)

    /** One snapshot. [counters] is false for the counter-free first line and on a machine without GPU counters. */
    class Reading(val ts: Long, val counters: Boolean, val adapters: List<Adapter>, val processes: List<GpuProcessInfo>) : Line

    /** gpumon's adapter-mapping report: how many adapters DXGI listed, hidden ones included. */
    class Diag(val dxgiCount: Int, val text: String) : Line

    /** A snapshot, a diag report, or null for anything else (kill replies, noise). */
    fun parseLine(line: String): Line? = try {
        val o = JsonParser.parseString(line).asJsonObject
        when {
            o.has("diag") && o.get("diag").isJsonObject -> {
                val dxgi = o.getAsJsonObject("diag").get("dxgi")
                Diag(if (dxgi != null && dxgi.isJsonArray) dxgi.asJsonArray.size() else -1, line.take(2000))
            }
            o.has("adapters") && o.get("adapters").isJsonArray -> Reading(
                ts = num(o, "ts")?.toLong() ?: System.currentTimeMillis(),
                counters = str(o, "source") == "pdh",
                adapters = o.getAsJsonArray("adapters").filter { it.isJsonObject }.map { adapter(it.asJsonObject) },
                processes = (o.get("processes")?.takeIf { it.isJsonArray }?.asJsonArray ?: emptyList<JsonElement>())
                    .filter { it.isJsonObject }.map { process(it.asJsonObject) },
            )
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    private fun adapter(o: JsonObject): Adapter {
        val util = num(o, "util")
        val engines = LinkedHashMap<String, Double>()
        o.get("engines")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
            val d = runCatching { v.asDouble }.getOrNull() ?: return@forEach
            val key = k.lowercase()
            engines[key] = maxOf(engines[key] ?: 0.0, d)
        }
        val model = GpuAdapter(
            id = num(o, "id")?.toInt() ?: 0,
            name = str(o, "name") ?: "GPU",
            vendor = str(o, "vendor") ?: "other",
            integrated = o.get("integrated")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
            util = util ?: 0.0,
            engines = engines,
            memUsedMB = num(o, "memUsedMB"),
            memSharedMB = num(o, "memSharedMB"),
            memTotalMB = num(o, "memTotalMB"),
            source = "gpumon",
            luid = str(o, "luid")?.let(::luidKey),
        )
        return Adapter(model, live = util != null, power = str(o, "power"))
    }

    private fun process(o: JsonObject) = GpuProcessInfo(
        pid = num(o, "pid")?.toInt() ?: 0,
        name = str(o, "name") ?: "?",
        util = num(o, "util") ?: 0.0,
        memMB = num(o, "memMB") ?: 0.0,
    )

    private fun str(o: JsonObject, k: String): String? =
        o.get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun num(o: JsonObject, k: String): Double? =
        o.get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble

    /** "0x<hex>" to "high_low" with both parts as unsigned 32-bit hex; anything else is kept as it is. */
    fun luidKey(raw: String): String {
        if (!raw.startsWith("0x")) return raw
        val v = runCatching { java.lang.Long.parseUnsignedLong(raw.substring(2), 16) }.getOrNull() ?: return raw
        return "%x_%x".format(v ushr 32, v and 0xFFFFFFFFL)
    }

    /**
     * The adapters to list. gpumon hides a second registration of a GPU (a USB
     * display adapter or Remote Display listed under the iGPU's name) once its
     * counters show which one is real. When the counters know none of them,
     * as on the counter-free first line, on a machine without GPU counters or
     * in Windows Sandbox, every copy is still there. An integrated GPU is never
     * fitted twice, so integrated rows that share a name are listed once: the
     * ones the counters know, or else the first. The PowerShell collector
     * applies the same rule when nothing better tells the copies apart.
     */
    fun listed(adapters: List<Adapter>): List<Adapter> = adapters.filter { a ->
        if (!a.model.integrated) return@filter true
        val twins = adapters.filter { it.model.integrated && it.model.name == a.model.name }
        if (twins.size == 1) return@filter true
        if (twins.any { it.live }) a.live else twins.first() === a
    }

    /**
     * The model's snapshot for [r], without NVIDIA sensors. [dxgiListedNothing]:
     * gpumon's diag report said DXGI listed no adapter at all, not even the
     * Basic Render Driver every Windows has, so an empty list means the
     * adapters could not be read rather than that there is no GPU.
     */
    fun toSnapshot(r: Reading, dxgiListedNothing: Boolean, adapters: List<GpuAdapter> = listed(r.adapters).map { it.model }): GpuSnapshot {
        val numbered = adapters.mapIndexed { i, a -> a.copy(id = i) }
        return GpuSnapshot(
            ts = r.ts,
            platform = "windows",
            adapters = numbered,
            processes = r.processes,
            error = if (numbered.isEmpty() && dxgiListedNothing) "could not read adapters" else null,
        )
    }
}

/**
 * One run of the helper: its output lines in, snapshots to publish out.
 * Platform-free; [HelperCollector] feeds it from the process.
 */
internal class HelperStream(
    private val nvidia: NvidiaSensors?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    /** Set by the first line that carries an adapter list, also an empty one. */
    @Volatile
    var sawSnapshot = false
        private set

    private var dxgiListedNothing = false
    private var diagLogged = false

    /** The snapshot to publish for [line], or null. */
    fun accept(line: String): GpuSnapshot? {
        when (val l = HelperJson.parseLine(line)) {
            is HelperJson.Diag -> {
                dxgiListedNothing = l.dxgiCount == 0
                if (!diagLogged) {
                    diagLogged = true
                    log("gpumon adapter mapping: ${oneLine(l.text)}")
                }
                return null
            }
            is HelperJson.Reading -> {
                val first = !sawSnapshot
                sawSnapshot = true
                // The first line comes before the counters are open: adapters and
                // power states only, no readings, so nothing is shown from it.
                if (first && !l.counters) return null
                val listed = HelperJson.listed(l.adapters)
                val models = nvidia?.apply(listed.map { it.model }, listed.map { it.power }, clock()) ?: listed.map { it.model }
                return HelperJson.toSnapshot(l, dxgiListedNothing, models)
            }
            null -> return null
        }
    }

    private fun oneLine(s: String): String = s.replace(Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u2028\\u2029]+"), " ")
}
