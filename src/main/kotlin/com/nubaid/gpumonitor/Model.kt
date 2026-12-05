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
)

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
)
