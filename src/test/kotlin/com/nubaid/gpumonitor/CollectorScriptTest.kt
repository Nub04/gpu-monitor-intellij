package com.nubaid.gpumonitor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Static guards for the Windows collector. The script itself can only run on
 * Windows; these keep the fixes from silently regressing. Behaviour and cost
 * were measured on a Windows machine with tools/measure-collector.ps1.
 */
class CollectorScriptTest {

    private val script: String =
        javaClass.getResourceAsStream("/gpu-collector.ps1").use {
            assertNotNull("gpu-collector.ps1 missing from the resources", it)
            it!!.readBytes().toString(Charsets.UTF_8)
        }

    @Test
    fun `Add-Type does not treat compiler warnings as errors`() {
        val addType = script.lines().single { it.trimStart().startsWith("try { Add-Type") }
        assertTrue(addType, addType.contains("-IgnoreWarnings"))
    }

    @Test
    fun `no per-sample process lookups by id`() {
        // Get-Process -Id walks the whole process list on every call.
        assertFalse(script.contains("Get-Process -Id \$procId"))
    }

    @Test
    fun `nvidia figures come from NVML before nvidia-smi`() {
        assertTrue(script.contains("[NvmlReader]::Sample()"))
    }

    @Test
    fun `an NVML error is thrown so the collector falls back to nvidia-smi`() {
        // Returning an empty row list left UseNvml on with no NVIDIA figures.
        // CollectorWindowsTest checks the fallback for real where it can.
        assertFalse(script.contains("if (GetCount(out n) != 0) return rows;"))
        assertTrue(script.contains("throw new InvalidOperationException(\"nvmlDeviceGetCount failed"))
        assertTrue(script.contains("none answers"))
    }

    @Test
    fun `the working set is trimmed once after the startup garbage is collected`() {
        val gc = script.indexOf("[System.GC]::WaitForPendingFinalizers()")
        val trim = script.indexOf("[WsTrim]::Run()")
        assertTrue("trim missing or before the GC", gc > 0 && trim > gc)
    }

    @Test
    fun `libraries called through DllImport are loaded from System32 only`() {
        // nvml.dll is not in System32 on every driver; a bare-name load then
        // searched the current directory and PATH.
        assertTrue(script.contains("[assembly: DefaultDllImportSearchPaths(DllImportSearchPath.System32)]"))
    }

    @Test
    fun `NVML is started only when DXGI listed an NVIDIA adapter`() {
        val start = script.lines().filter { it.contains("[NvmlReader]::Start()") }
        assertTrue("expected one call: $start", start.size == 1 && start[0].contains("\$script:DxgiHasNvidia"))
        assertTrue(script.contains("if (\$vid -eq 0x10DE) { \$script:DxgiHasNvidia = \$true }"))
    }

    @Test
    fun `nvidia-smi is looked for at its install paths only, System32 first`() {
        assertFalse("PATH lookup", script.contains("Get-Command nvidia-smi"))
        val sys32 = script.indexOf("\"\$env:SystemRoot\\System32\\nvidia-smi.exe\"")
        val nvsmi = script.indexOf("\"\$env:ProgramFiles\\NVIDIA Corporation\\NVSMI\\nvidia-smi.exe\"")
        assertTrue("System32 $sys32, NVSMI $nvsmi", sys32 > 0 && nvsmi > sys32)
    }

    @Test
    fun `the watcher for the IDE going away starts before any device is queried`() {
        val watch = script.indexOf("[ParentWatch]::Start(")
        assertTrue("watcher not started", watch > 0)
        for (q in listOf("[KmtEnum]::GetAdapterTypes(", "Get-CimInstance Win32_VideoController", "[DxgiEnum]::GetAdapters()", "[NvmlReader]::Start()", "Get-Counter -Counter \$paths")) {
            val at = script.indexOf(q)
            assertTrue("$q at $at, watcher at $watch", at > watch)
        }
    }

    @Test
    fun `no wording left from the VS Code extension`() {
        assertFalse(script.contains("extension host", ignoreCase = true))
        assertFalse(script.contains("extension's", ignoreCase = true))
    }

    @Test
    fun `script is plain ASCII outside comments`() {
        // Windows PowerShell 5.1 reads a BOM-less script as the ANSI code page.
        val bad = script.lines().withIndex().filter { (_, l) ->
            !l.trimStart().startsWith("#") && l.any { it.code > 127 }
        }
        assertTrue("non-ASCII outside comments: $bad", bad.isEmpty())
    }
}
