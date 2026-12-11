package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The helper path must list the same adapters as the PowerShell path: the
 * same ones, in the same order, under the same LUID keys and names, with the
 * same memory, and the same "none found" or "could not read adapters" state,
 * on every snapshot it publishes. The PowerShell side of each case is
 * checked against the real script by CollectorWindowsTest.
 *
 * With GPUMON_WRITE_PARITY=1 the gpumon counterparts are written instead of
 * compared.
 */
class HelperParityTest {

    private val write = System.getenv("GPUMON_WRITE_PARITY") == "1"

    /**
     * Cases where the helper path cannot give the PowerShell result, and why.
     * gpumon prints neither the kernel's adapter type nor WMI's device count,
     * and these cases have no GPU counters to tell the copies apart. Each is
     * pinned to what the helper path gives (`<case>.helper-model.txt`), so a
     * change on either side shows here.
     */
    private val knownDifferences = mapOf(
        "derived-sandbox-copy-first" to
            "the three iGPU rows look the same to gpumon; the PowerShell path takes the one the kernel calls Render, the helper path the first",
        "derived-vm-gpupv-twins-copy-first-no-counters" to
            "three identical rows and no counters; the PowerShell path lists as many as WMI has devices (2), the helper path one",
        "derived-vm-gpupv-twins-copy-first-no-counters+no-dxgi" to
            "DXGI lists nothing and no counter names a LUID, so gpumon prints no diag line and the helper path cannot tell " +
                "a failed DXGI from a machine without GPUs; the PowerShell path lists the WMI devices",
    )

    /**
     * Cases where DXGI lists no adapter and gpumon's diag line says so. The
     * plugin then ends the helper and runs the PowerShell collector in the
     * same launch, so the model shown is the PowerShell path's own; the
     * helper path must show nothing before that.
     */
    private val fallsBack = setOf(
        "recorded-sandbox-gpupv+no-dxgi",
        "recorded-sandbox-gpupv+no-dxgi-no-wmi",
    )

    private fun fixture(c: Parity.Case) = File("src/test/resources/adapters/${c.fixture}").readText()

    @Test
    fun `every case has a gpumon counterpart written by gpumon's rules`() {
        for (c in Parity.cases) {
            val expected = GpumonSim.lines(fixture(c), noDxgi = c.noDxgi).joinToString("\n", postfix = "\n")
            val f = Parity.file(c, "gpumon.jsonl")
            if (write) f.also { it.parentFile.mkdirs() }.writeText(expected)
            assertTrue("missing: $f", f.isFile)
            assertEquals("gpumon counterpart of ${c.name}", expected, f.readText())
        }
    }

    private fun helperRun(c: Parity.Case): Pair<HelperStream, List<GpuSnapshot>> {
        val stream = HelperStream(nvidia = null)
        return stream to Parity.file(c, "gpumon.jsonl").readLines().filter { it.isNotBlank() }.mapNotNull { stream.accept(it) }
    }

    @Test
    fun `the helper path gives the PowerShell path's model on every snapshot`() {
        val wrong = mutableListOf<String>()
        for (c in Parity.cases) {
            val model = Parity.file(c, "model.txt")
            assertTrue("missing: $model (written by CollectorWindowsTest with GPUMON_WRITE_PARITY=1)", model.isFile)
            val (stream, snaps) = helperRun(c)
            if (c.name in fallsBack) {
                assertTrue("${c.name}: the helper path should hand over to PowerShell", stream.dxgiListedNothing)
                assertTrue("${c.name}: the helper path showed something before handing over", snaps.isEmpty())
                continue
            }
            assertFalse("${c.name}: the helper path hands over to PowerShell; add it to fallsBack", stream.dxgiListedNothing)
            assertTrue("${c.name}: the helper path published nothing", snaps.isNotEmpty())
            val reason = knownDifferences[c.name]
            val expected = if (reason == null) model.readText().trim() else Parity.file(c, "helper-model.txt").readText().trim()
            snaps.forEachIndexed { i, s ->
                val got = Parity.summary(s)
                if (got != expected) wrong += "${c.name}, snapshot ${i + 1}:\n$got\nexpected:\n$expected"
            }
            if (reason != null) assertNotEquals("${c.name} now matches; remove it from knownDifferences", model.readText().trim(), expected)
        }
        assertTrue(wrong.joinToString("\n\n"), wrong.isEmpty())
    }

    @Test
    fun `every known difference and hand-over names a case that exists`() {
        val names = Parity.cases.map { it.name }.toSet()
        for (k in knownDifferences.keys + fallsBack) assertTrue(k, k in names)
    }
}
