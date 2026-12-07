package com.nubaid.gpumonitor

data class GpuAdapter(
    val id: Int = 0,
    val name: String = "GPU",
    val vendor: String = "other",
    val integrated: Boolean = false,
    val util: Double = 0.0,
    val engines: Map<String, Double> = emptyMap(),
    val memUsedMB: Double? = null,
    val memSharedMB: Double? = null,
    val memTotalMB: Double? = null,
    val memUtil: Double? = null,
    val tempC: Double? = null,
    val powerW: Double? = null,
    val powerLimitW: Double? = null,
    val coreClockMHz: Double? = null,
    val memClockMHz: Double? = null,
    val fanPct: Double? = null,
    val driver: String? = null,
    val source: String? = null,
    /** The adapter's LUID as the Windows collector keys it ("high_low", hex); null elsewhere. */
    val luid: String? = null,
    /**
     * Why there are no NVIDIA sensor values: [SENSORS_ASLEEP] (the GPU sleeps and
     * nvidia-smi is not run, so it is not woken) or [SENSORS_PAUSED] (awake but idle,
     * nvidia-smi paused so it can sleep). Null when sensors are read or do not apply.
     */
    val sensors: String? = null,
    /**
     * True when nothing measured this GPU's load: the helper's GPU counter
     * query could not be opened and nvidia-smi does not read the GPU. [util]
     * is 0 then and is not shown.
     */
    val noLoad: Boolean = false,
) {
    companion object {
        const val SENSORS_ASLEEP = "asleep"
        const val SENSORS_PAUSED = "paused"
    }
}

data class GpuProcessInfo(
    val pid: Int = 0,
    val name: String = "?",
    val util: Double = 0.0,
    val memMB: Double = 0.0,
)

data class GpuSnapshot(
    val ts: Long = 0,
    val platform: String = "",
    val adapters: List<GpuAdapter> = emptyList(),
    val processes: List<GpuProcessInfo> = emptyList(),
    /** Set when the source ran but could not read the adapter list, so an empty list proves nothing. */
    val error: String? = null,
    /** The helper's GPU performance counters could not be read: no load and no per-process figures from them. */
    val noCounters: Boolean = false,
)
