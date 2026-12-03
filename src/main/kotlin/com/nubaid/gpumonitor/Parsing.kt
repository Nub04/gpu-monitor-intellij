package com.nubaid.gpumonitor

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import java.io.File

// Pure parsing helpers. Nothing here touches the IntelliJ Platform, so it can
// be unit-tested without an IDE.

private val NUMBER = Regex("^[0-9]+(\\.[0-9]+)?$")
private val DIGITS = Regex("\\d+")

/** A plain non-negative decimal, or null for "[N/A]", "[Not Supported]", blanks and the like. */
internal fun parseNumber(s: String?): Double? =
    s?.trim()?.takeIf { NUMBER.matches(it) }?.toDouble()

internal object SnapshotParser {
    private val gson = Gson()

    /** One collector line to a snapshot, or null if the line is not a snapshot. */
    fun parse(line: String): GpuSnapshot? = try {
        val el = JsonParser.parseString(line).asJsonObject
        // ConvertTo-Json may collapse single-element arrays; normalize.
        for (key in listOf("adapters", "processes")) {
            if (el.has(key) && !el.get(key).isJsonArray) {
                val arr = JsonArray()
                if (!el.get(key).isJsonNull) arr.add(el.get(key))
                el.add(key, arr)
            }
        }
        gson.fromJson(el, GpuSnapshot::class.java)
    } catch (_: Exception) {
        null
    }
}

internal object NvidiaSmiCsv {
    const val GPU_QUERY =
        "index,name,utilization.gpu,utilization.memory,memory.used,memory.total," +
            "temperature.gpu,power.draw,power.limit,clocks.sm,clocks.mem,fan.speed"

    /** Output of `nvidia-smi --query-gpu=GPU_QUERY --format=csv,noheader,nounits`. */
    fun parseGpus(out: String, firstId: Int = 0): List<GpuAdapter> {
        val adapters = mutableListOf<GpuAdapter>()
        for (line in out.lineSequence()) {
            val f = line.split(",").map { it.trim() }
            if (f.size < 12) continue
            adapters += GpuAdapter(
                id = firstId + adapters.size, name = f[1], vendor = "nvidia", integrated = false,
                util = parseNumber(f[2]) ?: 0.0, memUtil = parseNumber(f[3]),
                memUsedMB = parseNumber(f[4]), memTotalMB = parseNumber(f[5]),
                tempC = parseNumber(f[6]), powerW = parseNumber(f[7]), powerLimitW = parseNumber(f[8]),
                coreClockMHz = parseNumber(f[9]), memClockMHz = parseNumber(f[10]), fanPct = parseNumber(f[11]),
                source = "nvidia-smi"
            )
        }
        return adapters
    }

    /** Output of `nvidia-smi --query-compute-apps=pid,process_name,used_memory --format=csv,noheader,nounits`. */
    fun parseApps(out: String): List<GpuProcessInfo> {
        val processes = mutableListOf<GpuProcessInfo>()
        for (line in out.lineSequence()) {
            val f = line.split(",").map { it.trim() }
            if (f.size < 3 || !DIGITS.matches(f[0])) continue
            val pid = f[0].toIntOrNull() ?: continue
            processes += GpuProcessInfo(
                pid = pid, name = File(f[1]).name,
                util = 0.0, memMB = parseNumber(f[2]) ?: 0.0
            )
        }
        return processes
    }
}
