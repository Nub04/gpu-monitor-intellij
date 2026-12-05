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
    private fun runMutated(from: String, to: String): GpuSnapshot = runMutated(listOf(from to to))

    /** Applies every from -> to pair to a copy of the script, runs it with -Once and returns the snapshot. */
    private fun runMutated(mutations: List<Pair<String, String>>): GpuSnapshot {
        assumeTrue("Windows PowerShell not available", powershell != null)
        for ((from, _) in mutations) assertTrue("mutation target not found in the script: $from", script.contains(from))
        val dir = File("build/tmp/collector-test").apply { mkdirs() }
        val f = Files.createTempFile(dir.toPath(), "collector-", ".ps1").toFile()
        val outFile = File(f.path + ".out")
        val errFile = File(f.path + ".err")
        var p: Process? = null
        try {
            f.writeText(mutations.fold(script) { s, (from, to) -> s.replace(from, to) })
            // Output goes to a file so waitFor's deadline actually applies.
            p = ProcessBuilder(
                powershell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-File", winPath(f), "-Once",
            ).redirectError(errFile).redirectOutput(outFile).start()
            assertTrue("collector did not finish within 90 s", p.waitFor(90, TimeUnit.SECONDS))
            val out = outFile.readText()
            val snap = out.lines().firstNotNullOfOrNull { SnapshotParser.parse(it) }
            assertNotNull("no snapshot from the collector; output was: $out; errors: ${errFile.readText().take(2000)}", snap)
            return snap!!
        } finally {
            p?.let { if (it.isAlive) it.destroyForcibly() }
            f.delete()
            outFile.delete()
            errFile.delete()
        }
    }

    /**
     * Runs the collector with its DXGI rows, D3DKMT adapter types, WMI video
     * controllers and counter sample taken from a fixture in
     * src/test/resources/adapters instead of the live machine (see replay.ps1
     * there). NVIDIA figures still come from the machine running the test, so
     * these tests check names, order and the integrated flag only.
     */
    private fun replay(
        fixture: String,
        noDxgi: Boolean = false,
        noKmt: Boolean = false,
        noWmi: Boolean = false,
        /** Leave the real D3DKMT query in place (for [extra] mutations of it). */
        liveKmt: Boolean = false,
        extra: List<Pair<String, String>> = emptyList(),
    ): GpuSnapshot {
        assumeTrue("Windows PowerShell not available", powershell != null)
        val seams = listOfNotNull(
            "[DxgiEnum]::GetAdapters()" to "(Get-FxDxgi)",
            if (liveKmt) null else "[KmtEnum]::GetAdapterTypes(\$KmtTimeoutMs)" to "(Get-FxKmt)",
            "Get-CimInstance Win32_VideoController" to "Get-FxWmi",
            "\$c = Get-Counter -Counter \$paths -ErrorAction SilentlyContinue" to "\$c = Get-FxCounter",
        )
        // A seam that matched twice would leave one real call behind and
        // quietly mix the live machine into the fixture.
        for ((from, _) in seams) {
            assertEquals("occurrences of the seam '$from' in the script", 1, script.split(from).size - 1)
        }
        val dir = File("build/tmp/collector-test").apply { mkdirs() }
        val fx = Files.createTempFile(dir.toPath(), "fixture-", ".json").toFile()
        try {
            fx.writeBytes(resource("/adapters/$fixture"))
            val prelude = "\$script:FxPath = '${winPath(fx)}'\n" +
                "\$script:FxNoDxgi = \$$noDxgi; \$script:FxNoKmt = \$$noKmt; \$script:FxNoWmi = \$$noWmi\n" +
                resource("/adapters/replay.ps1").toString(Charsets.UTF_8)
            val anchor = "\$ErrorActionPreference = 'SilentlyContinue'"
            return runMutated(listOf(anchor to "$anchor\n$prelude") + seams + extra)
        } finally {
            fx.delete()
        }
    }

    private fun resource(path: String): ByteArray =
        javaClass.getResourceAsStream(path)!!.use { it.readBytes() }

    private val arc = "Intel(R) Arc(TM) 140T GPU (16GB)"
    private val rtx = "NVIDIA GeForce RTX 5060 Laptop GPU"

    @Test(timeout = 120_000)
    fun `Windows Sandbox lists its two GPU-PV adapters once each`() {
        // 0.1.3 listed four here: the two GPU-PV render adapters, plus a
        // display-only software adapter and the Remote Display Adapter, both of
        // which DXGI names after the iGPU. The guest's counters only know the
        // Basic Render Driver, so the counter filter switched itself off.
        val s = replay("recorded-sandbox-gpupv.json")
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(listOf("0_2b384", "0_2f9b1"), s.adapters.map { it.luid })
        assertEquals(listOf(true, false), s.adapters.map { it.integrated })
    }

    @Test(timeout = 120_000)
    fun `Windows Sandbox without D3DKMT adapter types still lists two`() {
        // Falls back to WMI: one present video controller per name.
        val s = replay("recorded-sandbox-gpupv.json", noKmt = true)
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `Windows Sandbox from WMI alone keeps the GPU-PV adapters and drops Remote Display`() {
        // Both GPU-PV adapters are PCI\VEN_1414&DEV_008E with a Microsoft
        // driver; they are real GPUs and must not be filtered as virtual.
        val s = replay("recorded-sandbox-gpupv.json", noDxgi = true)
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `the laptop host lists its iGPU and dGPU but not the USB display adapter`() {
        val s = replay("recorded-host-laptop.json")
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(listOf(true, false), s.adapters.map { it.integrated })
    }

    @Test(timeout = 120_000)
    fun `the laptop host without D3DKMT adapter types still lists two`() {
        val s = replay("recorded-host-laptop.json", noKmt = true)
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(listOf("0_111de", "0_116ab"), s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `a laptop with an AMD iGPU and an NVIDIA dGPU lists both`() {
        val s = replay("synthetic-laptop-amd-nvidia.json")
        assertEquals(
            listOf("AMD Radeon(TM) 780M Graphics", "NVIDIA GeForce RTX 4060 Laptop GPU"),
            s.adapters.map { it.name },
        )
        assertEquals(listOf(true, false), s.adapters.map { it.integrated })
    }

    @Test(timeout = 120_000)
    fun `a desktop with one NVIDIA GPU lists it alone`() {
        val s = replay("synthetic-desktop-single-nvidia.json")
        assertEquals(listOf("NVIDIA GeForce RTX 4070"), s.adapters.map { it.name })
        assertEquals(listOf(false), s.adapters.map { it.integrated })
    }

    @Test(timeout = 120_000)
    fun `a VM with only Basic Display reports no adapters`() {
        val s = replay("synthetic-vm-basic-display-only.json")
        assertEquals("windows", s.platform)
        assertEquals(emptyList<String>(), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `a VM with only Basic Display reports no adapters without D3DKMT either`() {
        val s = replay("synthetic-vm-basic-display-only.json", noKmt = true)
        assertEquals(emptyList<String>(), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `a VM with only Hyper-V Video, Basic Display and Remote Display in WMI reports no adapters`() {
        val s = replay("synthetic-vm-basic-display-only.json", noDxgi = true)
        assertEquals("windows", s.platform)
        assertEquals(emptyList<String>(), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `the same GPU reported under two LUIDs and spellings is listed once`() {
        val s = replay("synthetic-same-gpu-twice.json")
        assertEquals(
            listOf("Intel(R) UHD Graphics", "NVIDIA GeForce RTX 4050 Laptop GPU"),
            s.adapters.map { it.name },
        )
    }

    @Test(timeout = 120_000)
    fun `two identical GPUs are both listed`() {
        val s = replay("synthetic-two-identical-gpus.json")
        assertEquals(listOf("NVIDIA GeForce RTX 3090", "NVIDIA GeForce RTX 3090"), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `two identical GPUs are both listed when neither D3DKMT nor WMI answers`() {
        val s = replay("synthetic-two-identical-gpus.json", noKmt = true, noWmi = true)
        assertEquals(listOf("NVIDIA GeForce RTX 3090", "NVIDIA GeForce RTX 3090"), s.adapters.map { it.name })
    }

    // ---- D3DKMT adapter types missing, failed, garbage or slow ----

    private val hostLuids = listOf("0_111de", "0_116ab")

    @Test(timeout = 120_000)
    fun `Windows Sandbox with neither D3DKMT nor WMI still lists two`() {
        // Nothing tells the three iGPU rows apart; an integrated GPU is never
        // fitted twice, so identical integrated rows collapse to one.
        val s = replay("recorded-sandbox-gpupv.json", noKmt = true, noWmi = true)
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(listOf("0_2b384", "0_2f9b1"), s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `the laptop host with neither D3DKMT nor WMI still lists two`() {
        val s = replay("recorded-host-laptop.json", noKmt = true, noWmi = true)
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(hostLuids, s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `the host with the USB display copy listed first keeps the real iGPU`() {
        val s = replay("derived-host-copy-first.json")
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(hostLuids, s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `the host with the copy first and no D3DKMT keeps the real iGPU`() {
        // 0.1.4 before this fix listed the RTX alone: the per-name cap let the
        // copy through first, then the counter filter dropped the copy.
        val s = replay("derived-host-copy-first.json", noKmt = true)
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(hostLuids, s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `the host with the copy first and every D3DKMT query failing keeps the real iGPU`() {
        val s = replay("derived-host-copy-first-kmt-failed.json")
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(hostLuids, s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `Windows Sandbox with the Remote Display copy first binds the iGPU to its render LUID`() {
        val s = replay("derived-sandbox-copy-first.json")
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertEquals(listOf("0_2b384", "0_2f9b1"), s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `Windows Sandbox with the copy first and no D3DKMT still lists two`() {
        // No source tells the copies from the iGPU here (the guest counters
        // know none of them), so which LUID the Arc gets is not asserted.
        val s = replay("derived-sandbox-copy-first.json", noKmt = true)
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `two GPU-PV twins with a copy first and failed D3DKMT keep both real LUIDs`() {
        val s = replay("synthetic-vm-gpupv-twins-copy-first.json")
        assertEquals(listOf("0_901", "0_902"), s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `two Render GPUs are both listed when WMI lists only one`() {
        val s = replay("synthetic-two-identical-gpus-wmi-lists-one.json")
        assertEquals(listOf("0_d01c", "0_d4e8"), s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `two GPUs the counters know are both listed when WMI lists one and D3DKMT is missing`() {
        val s = replay("synthetic-two-identical-gpus-wmi-lists-one.json", noKmt = true)
        assertEquals(listOf("0_d01c", "0_d4e8"), s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `two GPUs the counters know are both listed when WMI lists one and D3DKMT fails`() {
        val s = replay("derived-two-identical-gpus-wmi-lists-one-kmt-failed.json")
        assertEquals(listOf("0_d01c", "0_d4e8"), s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `a GPU whose D3DKMT query failed is listed next to its Render twin`() {
        val s = replay("derived-two-identical-gpus-wmi-lists-one-second-failed.json")
        assertEquals(listOf("0_d01c", "0_d4e8"), s.adapters.map { it.luid })
    }

    @Test(timeout = 120_000)
    fun `two GPU-PV twins with a copy first, failed D3DKMT and no counters are listed twice`() {
        // Nothing tells the copy from the real cards here, so only the count
        // is pinned; which two LUIDs are shown is not.
        val s = replay("derived-vm-gpupv-twins-copy-first-no-counters.json")
        assertEquals(listOf("NVIDIA GeForce RTX 3090", "NVIDIA GeForce RTX 3090"), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `a D3DKMT type of 0x0 for every adapter hides no GPU`() {
        val s = replay("derived-laptop-amd-nvidia-kmt-zero.json")
        assertEquals(
            listOf("AMD Radeon(TM) 780M Graphics", "NVIDIA GeForce RTX 4060 Laptop GPU"),
            s.adapters.map { it.name },
        )
    }

    @Test(timeout = 120_000)
    fun `a D3DKMT type of 0xFFFFFFFF for every adapter hides no GPU`() {
        val s = replay("derived-laptop-amd-nvidia-kmt-all-ones.json")
        assertEquals(
            listOf("AMD Radeon(TM) 780M Graphics", "NVIDIA GeForce RTX 4060 Laptop GPU"),
            s.adapters.map { it.name },
        )
    }

    @Test(timeout = 120_000)
    fun `a single NVIDIA GPU with D3DKMT type 0x0 is listed`() {
        val s = replay("derived-desktop-single-nvidia-kmt-zero.json")
        assertEquals(listOf("NVIDIA GeForce RTX 4070"), s.adapters.map { it.name })
    }

    @Test(timeout = 120_000)
    fun `a D3DKMT query that hangs does not stop the snapshot`() {
        // The real query, made to sleep for ten minutes.
        val query = "st = D3DKMTQueryAdapterInfo(ref q);"
        val started = System.nanoTime()
        val s = replay(
            "recorded-host-laptop.json", liveKmt = true,
            extra = listOf(query to "System.Threading.Thread.Sleep(600000); $query"),
        )
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(listOf(arc, rtx), s.adapters.map { it.name })
        assertTrue("snapshot took $tookMs ms", tookMs < 30_000)
    }

    @Test(timeout = 120_000)
    fun `no DXGI rows and no WMI rows is reported as an error, not as no GPU`() {
        val s = replay("recorded-sandbox-gpupv.json", noDxgi = true, noWmi = true)
        assertEquals(emptyList<String>(), s.adapters.map { it.name })
        assertNotNull("error missing", s.error)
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
