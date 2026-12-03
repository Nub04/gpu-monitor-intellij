package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Runs the real collector once (-Once) with one failure injected into a copy
 * of the script. Needs Windows PowerShell: on Windows itself, or from WSL
 * through powershell.exe. Skipped everywhere else. Each run takes 10-15 s,
 * most of it opening the GPU counter query.
 */
class CollectorWindowsTest {

    companion object {
        private var powershell: String? = null
        private var wsl = false

        @BeforeClass
        @JvmStatic
        fun findPowerShell() {
            val isWindows = System.getProperty("os.name").startsWith("Windows")
            wsl = !isWindows && File("/proc/sys/fs/binfmt_misc/WSLInterop").exists()
            val candidates = if (isWindows) listOf("powershell.exe")
            else listOf("/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe")
            powershell = candidates.firstOrNull { isWindows || File(it).canExecute() }
        }
    }

    private val script: String =
        javaClass.getResourceAsStream("/gpu-collector.ps1")!!.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun winPath(f: File): String {
        if (!wsl) return f.absolutePath
        val p = ProcessBuilder("wslpath", "-w", f.absolutePath).start()
        return p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
    }

    /** Applies [from] -> [to] to a copy of the script, runs it with -Once and returns the snapshot. */
    private fun runMutated(from: String, to: String): GpuSnapshot {
        assumeTrue("Windows PowerShell not available", powershell != null)
        assertTrue("mutation target not found in the script: $from", script.contains(from))
        val dir = File("build/tmp/collector-test").apply { mkdirs() }
        val f = Files.createTempFile(dir.toPath(), "collector-", ".ps1").toFile()
        val outFile = File(f.path + ".out")
        var p: Process? = null
        try {
            f.writeText(script.replace(from, to))
            // Output goes to a file so waitFor's deadline actually applies.
            p = ProcessBuilder(
                powershell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-File", winPath(f), "-Once",
            ).redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(outFile).start()
            assertTrue("collector did not finish within 90 s", p.waitFor(90, TimeUnit.SECONDS))
            val out = outFile.readText()
            val snap = out.lines().firstNotNullOfOrNull { SnapshotParser.parse(it) }
            assertNotNull("no snapshot from the collector; output was: $out", snap)
            return snap!!
        } finally {
            p?.let { if (it.isAlive) it.destroyForcibly() }
            f.delete()
            outFile.delete()
        }
    }

    private fun nvidiaAdapter(s: GpuSnapshot): GpuAdapter {
        val nv = s.adapters.firstOrNull { it.vendor == "nvidia" }
        assumeTrue("no NVIDIA adapter on this machine", nv != null)
        return nv!!
    }

    private val getCountImport =
        """[DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetCount_v2")] static extern int GetCount(out uint n);"""
    private val getHandleImport =
        """[DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetHandleByIndex_v2")] static extern int GetHandle(uint i, out IntPtr dev);"""

    @Test(timeout = 120_000)
    fun `NVML returning an error code falls back to nvidia-smi`() {
        // NVML_ERROR_UNKNOWN (999) from the device count, as after a driver
        // update. Sample() used to return no rows without throwing, so the
        // NVIDIA temperature, power and clocks vanished until a restart.
        val s = runMutated(getCountImport, "static int GetCount(out uint n) { n = 0; return 999; }")
        val nv = nvidiaAdapter(s)
        assertTrue("source was ${nv.source}", nv.source!!.contains("nvidia-smi"))
        assertNotNull("temperature missing", nv.tempC)
    }

    @Test(timeout = 120_000)
    fun `a GPU that NVML lists but cannot reach falls back to nvidia-smi`() {
        // NVML_ERROR_GPU_IS_LOST (15) for every device handle.
        val s = runMutated(getHandleImport, "static int GetHandle(uint i, out IntPtr dev) { dev = IntPtr.Zero; return 15; }")
        val nv = nvidiaAdapter(s)
        assertTrue("source was ${nv.source}", nv.source!!.contains("nvidia-smi"))
        assertNotNull("temperature missing", nv.tempC)
    }

    @Test(timeout = 120_000)
    fun `adapters are kept when no DXGI LUID matches the counters`() {
        // The counter-less filter used to drop every adapter in that case.
        val s = runMutated("luidKey = ('{0:x}_{1:x}' -f", "luidKey = ('x{0:x}_{1:x}' -f")
        assertTrue("no adapters reported", s.adapters.isNotEmpty())
    }

    @Test(timeout = 120_000)
    fun `unmodified collector reports NVIDIA figures from NVML`() {
        val s = runMutated("# GPU Monitor - shared Windows collector", "# GPU Monitor - shared Windows collector")
        val nv = nvidiaAdapter(s)
        assertEquals("dxgi+nvml+perf-counters", nv.source)
        assertNotNull(nv.tempC)
    }
}
