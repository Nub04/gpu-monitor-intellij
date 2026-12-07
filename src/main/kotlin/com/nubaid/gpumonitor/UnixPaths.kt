package com.nubaid.gpumonitor

import java.io.File

/**
 * Where the Linux and macOS programs this plugin starts live. They are
 * started by absolute path from a fixed list, never looked up on PATH, where
 * any user-writable folder could hold another program of the same name.
 * Missing ones are simply not used: without nvidia-smi there are no NVIDIA
 * sensors, without ioreg no macOS readings.
 */
internal object UnixPaths {
    /** In the order to look. */
    val NVIDIA_SMI = listOf(
        // Distribution packages and NVIDIA's own installer.
        "/usr/bin/nvidia-smi",
        // WSL: the Windows driver's copy, not always on PATH.
        "/usr/lib/wsl/lib/nvidia-smi",
        // NVIDIA's container runtime.
        "/usr/local/nvidia/bin/nvidia-smi",
        // NixOS.
        "/run/current-system/sw/bin/nvidia-smi",
    )

    const val IOREG = "/usr/sbin/ioreg"

    fun nvidiaSmi(isFile: (String) -> Boolean = { File(it).isFile }): String? = NVIDIA_SMI.firstOrNull(isFile)

    fun ioreg(isFile: (String) -> Boolean = { File(it).isFile }): String? = IOREG.takeIf(isFile)
}
