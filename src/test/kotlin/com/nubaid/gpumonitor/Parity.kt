package com.nubaid.gpumonitor

import java.io.File

/**
 * The cases on which the helper path and the PowerShell path must give the
 * same model: every adapter fixture in src/test/resources/adapters, and
 * three where DXGI lists nothing (with and without WMI, with and without
 * GPU counters).
 *
 * For each case src/test/resources/parity holds
 * - `<case>.gpumon.jsonl`: what gpumon.exe prints for it ([GpumonSim]);
 * - `<case>.model.txt`: the model the PowerShell collector gives for it
 *   ([summary]), checked against the real script by CollectorWindowsTest.
 */
internal object Parity {

    class Case(val name: String, val fixture: String, val noDxgi: Boolean = false, val noWmi: Boolean = false)

    val cases: List<Case> by lazy {
        val dir = File("src/test/resources/adapters")
        val fixtures = (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).map { it.name }.sorted()
        fixtures.map { Case(it.removeSuffix(".json"), it) } + listOf(
            // DXGI lists nothing; WMI still lists the GPU-PV adapters.
            Case("recorded-sandbox-gpupv+no-dxgi", "recorded-sandbox-gpupv.json", noDxgi = true),
            // Neither lists anything: "could not read adapters".
            Case("recorded-sandbox-gpupv+no-dxgi-no-wmi", "recorded-sandbox-gpupv.json", noDxgi = true, noWmi = true),
            // DXGI lists nothing and there are no GPU counters, so gpumon prints no diag line.
            Case("derived-vm-gpupv-twins-copy-first-no-counters+no-dxgi", "derived-vm-gpupv-twins-copy-first-no-counters.json", noDxgi = true),
        )
    }

    /**
     * The parts of a snapshot both paths must agree on: the state, then per
     * listed adapter, in order, its LUID key, name, vendor, the integrated
     * flag and memory. Load, sensors and processes are left out.
     */
    fun summary(s: GpuSnapshot): String {
        val state = when {
            s.error != null -> s.error
            s.adapters.isEmpty() -> "none found"
            else -> "listed"
        }
        fun mb(v: Double?) = v?.let { Math.round(it).toString() } ?: "-"
        return (listOf("state: $state") + s.adapters.map { a ->
            "${a.luid} | ${a.name} | ${a.vendor} | ${if (a.integrated) "integrated" else "discrete"} | " +
                "total ${mb(a.memTotalMB)} | used ${mb(a.memUsedMB)} | shared ${mb(a.memSharedMB)}"
        }).joinToString("\n")
    }

    fun file(case: Case, suffix: String) = File("src/test/resources/parity/${case.name}.$suffix")
}
