package com.nubaid.gpumonitor

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.atomic.AtomicBoolean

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

    /**
     * One snapshot. [counters] is false when gpumon marks the line counter-free
     * (source "dxgi"): its first line, and every line when its GPU counter
     * query could not be opened. [onBattery] is null when not known.
     */
    class Reading(
        val ts: Long,
        val counters: Boolean,
        val adapters: List<Adapter>,
        val processes: List<GpuProcessInfo>,
        val onBattery: Boolean? = null,
    ) : Line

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
                counters = str(o, "source") != "dxgi",
                adapters = o.getAsJsonArray("adapters").filter { it.isJsonObject }.map { adapter(it.asJsonObject) },
                processes = (o.get("processes")?.takeIf { it.isJsonArray }?.asJsonArray ?: emptyList<JsonElement>())
                    .filter { it.isJsonObject }.map { process(it.asJsonObject) },
                onBattery = o.get("onBattery")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean,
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
     * The adapters to list, as the PowerShell collector chooses them when the
     * kernel's adapter type is not known (gpumon does not report it).
     *
     * DXGI also lists copies of a GPU: a display-only adapter, Remote Display
     * in Windows Sandbox or a USB display adapter, each under the name of the
     * GPU that renders for it. A copy has no engines and no memory of its
     * own, so the GPU counters never name it.
     * - When the counters name any listed adapter, only the adapters they
     *   name are listed. gpumon already hides a copy the counters do not
     *   name next to a same-named adapter they do; this also drops one whose
     *   name differs slightly.
     * - When they name none (Windows Sandbox, a machine without GPU counters),
     *   rows that share a name are listed once, the first in DXGI order. In
     *   Windows Sandbox that is the GPU itself; two identical GPUs without
     *   counters are listed once (see HelperParityTest for both cases).
     */
    fun listed(adapters: List<Adapter>): List<Adapter> {
        if (adapters.any { it.live }) return adapters.filter { it.live }
        val names = HashSet<String>()
        return adapters.filter { names.add(it.model.name) }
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
            noCounters = !r.counters,
        )
    }
}

/**
 * One run of the helper: its output lines in, snapshots to publish out.
 * Platform-free; [HelperCollector] feeds it from the process.
 */
internal class HelperStream(
    private val nvidia: NvidiaSensors?,
    private val clock: () -> Long = Monotonic::millis,
    private val log: (String) -> Unit = {},
    /** Set once the log has said that the GPU counters could not be read; shared by the helper runs of one session. */
    private val noCountersLogged: AtomicBoolean = AtomicBoolean(false),
) {
    /**
     * Adapter lines so far, counted up to 2. The first is the counter-free
     * line gpumon prints before it reads any counter.
     */
    @Volatile
    var snapshots = 0
        private set

    /**
     * True from the second adapter line on. When gpumon opened its GPU counter
     * query, that line and every later one has counter data, whatever the
     * GPUs are doing. When the query could not be opened, every line is
     * counter-free (source "dxgi"): the helper still counts as working and is
     * kept, since it lists the GPUs and the PowerShell collector reads the
     * same counter sets. Its snapshots then carry [GpuSnapshot.noCounters]
     * and [GpuAdapter.noLoad], and the log says so once per plugin load.
     */
    val working: Boolean get() = snapshots >= 2

    /** How many adapters DXGI listed, hidden ones included, from the latest diag line; null before the first. */
    private var dxgiCount: Int? = null

    /**
     * True once a diag line says DXGI listed no adapter at all, hidden ones
     * included. Windows always lists its Basic Render adapter, so this means
     * DXGI failed; the helper cannot list any GPU, while the PowerShell
     * collector can still read them from WMI. [HelperCollector] ends the
     * helper then, and nothing is published from this point on. gpumon keeps
     * its first adapter list when a later reading of it comes back empty, so
     * this can only follow its start.
     */
    @Volatile
    var dxgiListedNothing = false
        private set
    private var held: HelperJson.Reading? = null
    private var holdTried = false
    private var diagLogged = false

    /**
     * The snapshot to publish for [line], or null.
     *
     * An empty adapter list means "none found", or that DXGI listed nothing
     * ([dxgiListedNothing]), which only the diag line says, and gpumon prints
     * it after the first snapshot with counters. An empty snapshot that comes
     * before any diag line is therefore held until the next line: published
     * as "none found" after a diag line that lists adapters, dropped when DXGI
     * listed nothing, or dropped for the next snapshot. Only the first is
     * held: without a GPU counter that names a LUID gpumon prints no diag
     * line, and an empty list then counts as "none found".
     */
    fun accept(line: String): GpuSnapshot? {
        if (dxgiListedNothing) return null
        when (val l = HelperJson.parseLine(line)) {
            is HelperJson.Diag -> {
                if (l.dxgiCount >= 0) dxgiCount = l.dxgiCount
                if (l.dxgiCount == 0) {
                    dxgiListedNothing = true
                    held = null
                    log("gpumon: DXGI listed no adapter: ${oneLine(l.text)}")
                    return null
                }
                if (!diagLogged) {
                    diagLogged = true
                    log("gpumon adapter mapping: ${oneLine(l.text)}")
                }
                val h = held ?: return null
                held = null
                return snapshot(h)
            }
            is HelperJson.Reading -> {
                val first = snapshots == 0
                if (snapshots < 2) snapshots++
                // The first line comes before the counters are open: adapters and
                // power states only, no readings, so nothing is shown from it.
                if (first) return null
                if (!l.counters && noCountersLogged.compareAndSet(false, true)) {
                    log(
                        "gpumon.exe: the GPU performance counters could not be read, so they give no GPU load and no " +
                            "per-process figures. The GPUs are still listed; an NVIDIA GPU's load is shown only while " +
                            "nvidia-smi reads it. Said once until the plugin is next loaded.",
                    )
                }
                held = null
                if (!holdTried && dxgiCount == null && l.counters && HelperJson.listed(l.adapters).isEmpty()) {
                    holdTried = true
                    held = l
                    return null
                }
                return snapshot(l)
            }
            null -> return null
        }
    }

    private fun snapshot(r: HelperJson.Reading): GpuSnapshot {
        val listed = HelperJson.listed(r.adapters)
        val base = listed.map { if (r.counters) it.model else it.model.copy(noLoad = true) }
        val models = nvidia?.apply(base, listed.map { it.power }, clock(), r.onBattery) ?: base
        return HelperJson.toSnapshot(r, dxgiCount == 0, models)
    }

    private fun oneLine(s: String): String = s.replace(Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u2028\\u2029]+"), " ")
}
