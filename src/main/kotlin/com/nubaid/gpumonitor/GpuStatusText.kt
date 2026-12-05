package com.nubaid.gpumonitor

/**
 * What the status-bar widget and the dashboard say about a snapshot.
 * Platform-free so it can be tested without an IDE.
 */
internal object GpuStatusText {

    const val NO_GPU_LABEL = "GPU: none found"
    const val READ_ERROR_LABEL = "GPU: n/a (could not read adapters)"
    const val READ_ERROR_DETAIL = "The collector could not read the list of display adapters."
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
                append(shortLabel(a)).append(' ').append(a.util.toInt()).append('%')
                a.tempC?.let { append(' ').append(it.toInt()).append('°') }
            }
        }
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
            append("Utilization: ").append(a.util).append("%<br>")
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
