package com.nubaid.gpumonitor

/**
 * What the status-bar widget and the dashboard say about a snapshot.
 * Platform-free so it can be tested without an IDE.
 */
internal object GpuStatusText {

    const val NO_GPU_LABEL = "GPU: none found"
    const val READ_ERROR_LABEL = "GPU: n/a (could not read adapters)"
    const val READ_ERROR_DETAIL = "The collector could not read the list of display adapters."
    const val ASLEEP_DETAIL = "Asleep: sensors are not read, so the GPU is not woken."
    const val PAUSED_DETAIL = "Idle: sensors are paused so the GPU can sleep."
    const val NO_LOAD_DETAIL = "Load not available: the GPU performance counters could not be read."
    const val NO_LOAD_PAUSED_DETAIL =
        "Sensors paused: without the GPU performance counters it is not known whether the GPU is working."
    const val NO_PROCESSES_DETAIL = "Per-process figures are not available: the GPU performance counters could not be read."
    const val NO_GPU_DETAIL =
        "No GPU found. Software and virtual display adapters (Basic Display, Remote Display, Hyper-V Video) are not listed."

    /**
     * The Windows collector ran and found no GPU. Only that source can say so:
     * the Linux and macOS poller reports an empty list too when nvidia-smi is
     * missing or failed, and [SnapshotHub.NO_READING] means nothing is known.
     */
    fun noGpuFound(snap: GpuSnapshot): Boolean =
        snap.platform == "windows" && snap.adapters.isEmpty() && snap.error == null

    /** The Windows collector ran but could not read the adapter list. */
    private fun readError(snap: GpuSnapshot): Boolean = snap.adapters.isEmpty() && snap.error != null

    private fun shortLabel(a: GpuAdapter): String = when {
        a.integrated -> "iGPU"
        a.vendor == "nvidia" || a.vendor == "amd" -> "dGPU"
        else -> "GPU"
    }

    fun label(snap: GpuSnapshot): String {
        if (noGpuFound(snap)) return NO_GPU_LABEL
        if (readError(snap)) return READ_ERROR_LABEL
        if (snap.adapters.isEmpty()) return "GPU: n/a"
        return snap.adapters.joinToString(" · ") { a ->
            buildString {
                append(shortLabel(a)).append(' ')
                if (a.sensors == GpuAdapter.SENSORS_ASLEEP) {
                    append("asleep")
                } else if (a.noLoad) {
                    append("n/a")
                    a.tempC?.let { append(' ').append(it.toInt()).append('°') }
                } else {
                    append(a.util.toInt()).append('%')
                    a.tempC?.let { append(' ').append(it.toInt()).append('°') }
                }
            }
        }
    }

    /** Why an NVIDIA GPU shows no sensor values, or null. */
    fun sensorNote(a: GpuAdapter): String? = when (a.sensors) {
        GpuAdapter.SENSORS_ASLEEP -> ASLEEP_DETAIL
        // The sensor rule saw no load, which without the counters says nothing.
        GpuAdapter.SENSORS_PAUSED -> if (a.noLoad) NO_LOAD_PAUSED_DETAIL else PAUSED_DETAIL
        else -> null
    }

    /** The notes under a dashboard card's sensor values, one per line, or "". */
    fun cardNotes(a: GpuAdapter): String =
        listOfNotNull(sensorNote(a), NO_LOAD_DETAIL.takeIf { a.noLoad }).joinToString("<br>")

    /** Why the process table is empty, when that is known, or null. */
    fun processNote(snap: GpuSnapshot): String? = NO_PROCESSES_DETAIL.takeIf { snap.noCounters }

    /**
     * The dashboard's engine line: the five busiest engines, or "" for none.
     * Engine names come from the GPU counters' instance names, so they are
     * sanitised like adapter names before they go into the `<html>` label.
     */
    fun engines(a: GpuAdapter): String {
        val eng = a.engines.entries.sortedByDescending { it.value }.take(5)
        if (eng.isEmpty()) return ""
        return "<html><small>" +
            eng.joinToString(" &nbsp; ") { "${safeText(it.key)}: ${String.format("%.1f%%", it.value)}" } +
            "</small></html>"
    }

    fun tooltip(snap: GpuSnapshot): String = buildString {
        append("<html>")
        if (noGpuFound(snap)) append(NO_GPU_DETAIL).append("<br><br>")
        if (readError(snap)) append(READ_ERROR_DETAIL).append("<br><br>")
        for (a in snap.adapters) {
            // Same sanitizer the tool window applies: Swing renders this string
            // as HTML, and adapter names are external input.
            append("<b>").append(safeText(a.name)).append("</b> (")
                .append(if (a.integrated) "integrated" else "discrete").append(")<br>")
            if (a.noLoad) {
                append("Utilization: not available (the GPU performance counters could not be read)<br>")
            } else {
                append("Utilization: ").append(a.util).append("%<br>")
            }
            sensorNote(a)?.let { append(it).append("<br>") }
            a.memUsedMB?.let {
                append("VRAM: ").append(it.toInt()).append(" MB")
                a.memTotalMB?.let { t -> append(" / ").append(t.toInt()).append(" MB") }
                append("<br>")
            }
            a.tempC?.let { append("Temp: ").append(it.toInt()).append("°C<br>") }
            a.powerW?.let { append("Power: ").append(it.toInt()).append(" W<br>") }
            a.coreClockMHz?.let { append("Core: ").append(it.toInt()).append(" MHz<br>") }
            a.memClockMHz?.let { append("Mem: ").append(it.toInt()).append(" MHz<br>") }
            append("<br>")
        }
        append("Click to open dashboard</html>")
    }
}
