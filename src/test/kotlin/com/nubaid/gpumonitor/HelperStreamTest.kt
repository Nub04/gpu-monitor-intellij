package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * gpumon.exe's output lines, recorded and derived (see
 * src/test/resources/gpumon/README.md), mapped to the plugin's model. What
 * the widget and dashboard show must match what the PowerShell collector
 * gives for the same machines (CollectorWindowsTest).
 */
class HelperStreamTest {

    private val arc = "Intel(R) Arc(TM) Graphics"
    private val rtx = "NVIDIA GeForce RTX Laptop GPU"

    private fun lines(name: String): List<String> =
        javaClass.getResourceAsStream("/gpumon/$name")!!.bufferedReader().readLines().filter { it.isNotBlank() }

    private fun play(name: String): Pair<HelperStream, List<GpuSnapshot>> {
        val s = HelperStream(nvidia = null)
        return s to lines(name).mapNotNull { s.accept(it) }
    }

    @Test
    fun `the counter-free first line is not shown, every later snapshot is`() {
        val (s, out) = play("recorded-host-laptop.jsonl")
        // Eight lines: the counter-free one, six snapshots and one diag line.
        assertEquals(6, out.size)
        assertTrue(s.working)
    }

    @Test
    fun `the laptop lists its iGPU and dGPU but not the USB display copy`() {
        for (snap in play("recorded-host-laptop.jsonl").second) {
            assertEquals(listOf(arc, rtx), snap.adapters.map { it.name })
            assertEquals(listOf("0_111d2", "0_116e4"), snap.adapters.map { it.luid })
            assertEquals(listOf(true, false), snap.adapters.map { it.integrated })
            assertEquals(listOf(0, 1), snap.adapters.map { it.id })
            assertEquals("windows", snap.platform)
            assertNull(snap.error)
        }
    }

    @Test
    fun `the first line alone is mapped the same way`() {
        // Before its counters are open gpumon still lists the copy.
        val first = lines("recorded-host-laptop.jsonl").first()
        val r = HelperJson.parseLine(first) as HelperJson.Reading
        assertFalse(r.counters)
        assertEquals(3, r.adapters.size)
        val snap = HelperJson.toSnapshot(r, dxgiListedNothing = false)
        assertEquals(listOf("0_111d2", "0_116e4"), snap.adapters.map { it.luid })
    }

    @Test
    fun `readings map to the model the widget and dashboard use`() {
        val snap = play("recorded-host-laptop.jsonl").second.first()
        val (igpu, dgpu) = snap.adapters
        assertEquals(1.7, igpu.util, 0.0)
        assertEquals(0.1, dgpu.util, 0.0)
        // Lower case, as the PowerShell collector names them.
        assertEquals(mapOf("3d" to 1.7), igpu.engines)
        assertEquals(0.0, igpu.memUsedMB!!, 0.0)
        assertEquals(1443.0, igpu.memSharedMB!!, 0.0)
        assertNull(igpu.memTotalMB)
        assertEquals(307.0, dgpu.memUsedMB!!, 0.0)
        assertEquals(8192.0, dgpu.memTotalMB!!, 0.0)
        assertEquals("intel", igpu.vendor)
        assertEquals("nvidia", dgpu.vendor)
        assertEquals("gpumon", dgpu.source)
        assertNull(dgpu.tempC)
        assertEquals(12, snap.processes.size)
        assertEquals("app1", snap.processes[0].name)
        assertEquals(4100, snap.processes[0].pid)
        assertEquals(0.5, snap.processes[0].util, 0.0)
        assertEquals(569.0, snap.processes[1].memMB, 0.0)
        assertEquals("iGPU 1% · dGPU 0%", GpuStatusText.label(snap))
    }

    @Test
    fun `in Windows Sandbox the iGPU is listed once, with the LUID the PowerShell collector gives it`() {
        val out = play("derived-sandbox-gpupv.jsonl").second
        assertEquals(3, out.size)
        for (snap in out) {
            assertEquals(listOf(arc, rtx), snap.adapters.map { it.name })
            assertEquals(listOf("0_2b384", "0_2f9b1"), snap.adapters.map { it.luid })
            assertEquals(listOf(true, false), snap.adapters.map { it.integrated })
        }
    }

    @Test
    fun `without GPU counters the copy is still listed once`() {
        val out = play("derived-no-counters.jsonl").second
        // Every line is counter-free; only the first is held back.
        assertEquals(2, out.size)
        for (snap in out) assertEquals(listOf("0_111d2", "0_116e4"), snap.adapters.map { it.luid })
    }

    @Test
    fun `a machine without a GPU says none found`() {
        val (s, out) = play("derived-runner-no-gpu.jsonl")
        assertTrue(s.working)
        assertEquals(2, out.size)
        for (snap in out) assertEquals(GpuStatusText.NO_GPU_LABEL, GpuStatusText.label(snap))
    }

    @Test
    fun `DXGI listing nothing at all hands over to PowerShell, and nothing is shown`() {
        // The diag line lists no adapter, hidden ones included: DXGI failed.
        // The helper cannot list a GPU then, while PowerShell can still read
        // WMI, so the stream asks for it and publishes nothing, also not the
        // empty snapshot held before the diag line.
        val (s, out) = play("derived-dxgi-failed.jsonl")
        assertTrue(s.dxgiListedNothing)
        assertEquals(emptyList<GpuSnapshot>(), out)
    }

    @Test
    fun `a diag line that lists adapters, hidden ones included, does not hand over`() {
        assertFalse(play("recorded-host-laptop.jsonl").first.dxgiListedNothing)
        // No diag line at all (no counter names a LUID): no hand-over either.
        assertFalse(play("derived-runner-no-gpu.jsonl").first.dxgiListedNothing)
    }

    @Test
    fun `an empty snapshot is not held back when no diag line follows`() {
        // Counters open but naming no LUID: gpumon prints no diag line.
        val s = HelperStream(nvidia = null)
        val empty = lines("derived-runner-no-gpu.jsonl")[1]
        assertNull(s.accept(lines("derived-runner-no-gpu.jsonl")[0]))
        assertNull(s.accept(empty))
        val next = s.accept(empty)
        assertEquals(GpuStatusText.NO_GPU_LABEL, GpuStatusText.label(next!!))
    }

    @Test
    fun `the helper counts as working from its second adapter line, the first with counter data`() {
        val s = HelperStream(nvidia = null)
        val l = lines("derived-runner-no-gpu.jsonl")
        assertNull(s.accept(l[0]))
        assertEquals(1, s.snapshots)
        assertFalse(s.working)
        s.accept(l[1])
        assertTrue(s.working)
    }

    @Test
    fun `without GPU counters the GPUs are listed with load not available, and the log says why once`() {
        // gpumon prints every line with source "dxgi" when its GPU counter
        // query could not be opened (gpumon.cs: HasCounters). Nothing measured
        // a load then, so none is shown.
        val logged = mutableListOf<String>()
        val s = HelperStream(nvidia = null, log = { logged += it })
        val out = lines("derived-no-counters.jsonl").mapNotNull { s.accept(it) }
        assertEquals(2, out.size)
        for (snap in out) {
            assertEquals("iGPU n/a · dGPU n/a", GpuStatusText.label(snap))
            assertTrue(GpuStatusText.tooltip(snap), GpuStatusText.tooltip(snap).contains("Utilization: not available"))
        }
        assertEquals(logged.toString(), 1, logged.count { it.contains("GPU performance counters could not be read") })
        // The process table says why it is empty.
        for (snap in out) assertEquals(GpuStatusText.NO_PROCESSES_DETAIL, GpuStatusText.processNote(snap))
        // The helper is kept: it still lists the GPUs, and a restart would change nothing.
        assertTrue(s.working)
    }

    @Test
    fun `a counter line after counter-free ones shows the load again`() {
        val s = HelperStream(nvidia = null)
        for (l in lines("derived-no-counters.jsonl")) s.accept(l)
        val snap = s.accept(lines("recorded-host-laptop.jsonl")[1])!!
        assertEquals("iGPU 1% · dGPU 0%", GpuStatusText.label(snap))
        assertNull(GpuStatusText.processNote(snap))
    }

    @Test
    fun `lines that are not snapshots are ignored`() {
        val s = HelperStream(nvidia = null)
        for (l in listOf("", "garbage", "[1,2]", """{"killed":5,"error":null}""", """{"adapters":{"id":0}}""")) {
            assertNull(l, s.accept(l))
        }
        assertEquals(0, s.snapshots)
    }

    @Test
    fun `LUIDs are written as unsigned high and low parts, as the PowerShell collector keys them`() {
        assertEquals("0_111d2", HelperJson.luidKey("0x111d2"))
        assertEquals("1_2", HelperJson.luidKey("0x100000002"))
        assertEquals("ffffffff_1", HelperJson.luidKey("0xffffffff00000001"))
        assertEquals("junk", HelperJson.luidKey("junk"))
    }

    private fun line(vararg adapters: String) =
        """{"v":2,"ts":1,"platform":"windows","source":"pdh","sampleMs":1,"procDetail":false,"onBattery":null,""" +
            """"adapters":[${adapters.joinToString(",")}],"processes":[]}"""

    private fun adapter(id: Int, name: String, integrated: Boolean, luid: String, util: String) =
        """{"id":$id,"name":"$name","vendor":"other","integrated":$integrated,"luid":"$luid","util":$util,"engines":{},""" +
            """"memUsedMB":null,"memSharedMB":null,"memTotalMB":null,"memSharedTotalMB":null,"power":null,"top":null}"""

    @Test
    fun `same-named rows the counters do not know are listed once, the first`() {
        // Windows Sandbox on an NVIDIA-only host: the GPU, then its display-only and
        // Remote Display copies, and no counters for any of them. Two identical GPUs
        // without counters look the same and are listed once too (HelperParityTest).
        val r = HelperJson.parseLine(
            line(adapter(0, "Card", false, "0x1", "null"), adapter(1, "Card", false, "0x2", "null"), adapter(2, "Card", false, "0x3", "null")),
        ) as HelperJson.Reading
        assertEquals(listOf("0_1"), HelperJson.toSnapshot(r, false).adapters.map { it.luid })
    }

    @Test
    fun `when the counters know any adapter, only those they know are listed`() {
        val r = HelperJson.parseLine(
            line(adapter(0, "Card", false, "0x1", "0"), adapter(1, "Card", false, "0x2", "null"), adapter(2, "Other", false, "0x3", "null")),
        ) as HelperJson.Reading
        assertEquals(listOf("0_1"), HelperJson.toSnapshot(r, false).adapters.map { it.luid })
    }

    @Test
    fun `an integrated copy listed first gives way to its twin the counters know`() {
        val r = HelperJson.parseLine(
            line(adapter(0, "iGPU", true, "0x9", "null"), adapter(1, "iGPU", true, "0x5", "2.5"), adapter(2, "dGPU", false, "0x6", "0")),
        ) as HelperJson.Reading
        val snap = HelperJson.toSnapshot(r, false)
        assertEquals(listOf("0_5", "0_6"), snap.adapters.map { it.luid })
        assertEquals(listOf(0, 1), snap.adapters.map { it.id })
    }
}
