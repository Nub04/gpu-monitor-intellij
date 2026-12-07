package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When nvidia-smi may run next to the helper, and how its rows are merged. */
class NvidiaSensorsTest {

    private val s = 1000L

    private fun gate() = NvidiaGate()

    @Test
    fun `sensors are read from the start while the GPU is awake`() {
        assertTrue(gate().update(listOf("D0"), listOf(0.0), 0))
    }

    @Test
    fun `a GPU that is asleep at the start is never queried`() {
        val g = gate()
        assertFalse(g.update(listOf("D3"), listOf(0.0), 0))
        assertFalse(g.update(listOf("D3"), listOf(0.0), 60 * s))
        assertFalse(g.reading)
    }

    @Test
    fun `an idle GPU has its sensors paused after 30 s so it can sleep`() {
        val g = gate()
        for (t in 0L..29L) assertTrue("at $t s", g.update(listOf("D0"), listOf(0.0), t * s))
        assertFalse(g.update(listOf("D0"), listOf(0.0), 30 * s))
        assertFalse(g.update(listOf("D3"), listOf(0.0), 40 * s))
    }

    @Test
    fun `work resumes the sensors`() {
        val g = gate()
        g.update(listOf("D0"), listOf(0.0), 0)
        assertFalse(g.update(listOf("D0"), listOf(0.0), 30 * s))
        assertTrue(g.update(listOf("D0"), listOf(12.0), 31 * s))
        // Busy keeps them on however long it lasts.
        assertTrue(g.update(listOf("D0"), listOf(40.0), 600 * s))
    }

    @Test
    fun `a GPU that falls asleep while read is not queried again until it works`() {
        val g = gate()
        assertTrue(g.update(listOf("D0"), listOf(5.0), 0))
        assertFalse(g.update(listOf("D3"), listOf(0.0), 1 * s))
        // Woken by something else but idle: still left alone.
        assertFalse(g.update(listOf("D0"), listOf(0.0), 2 * s))
        assertTrue(g.update(listOf("D0"), listOf(3.0), 3 * s))
    }

    @Test
    fun `a sleep state reported while busy still means no query on that sample`() {
        val g = gate()
        assertTrue(g.update(listOf("D0"), listOf(5.0), 0))
        assertFalse(g.update(listOf("D3"), listOf(5.0), 1 * s))
        assertTrue(g.update(listOf("D0"), listOf(5.0), 2 * s))
    }

    @Test
    fun `a GPU held awake for 5 minutes while paused gets its sensors back for 30 minutes`() {
        // Something else keeps it awake, so the pause gains nothing.
        val g = gate()
        g.update(listOf("D0"), listOf(0.0), 0)
        assertFalse(g.update(listOf("D0"), listOf(0.0), 30 * s))
        assertFalse(g.update(listOf("D0"), listOf(0.0), 329 * s))
        assertTrue(g.update(listOf("D0"), listOf(0.0), 330 * s))
        assertTrue(g.update(listOf("D0"), listOf(0.0), (330 + 29 * 60) * s))
        assertFalse(g.update(listOf("D0"), listOf(0.0), (330 + 31 * 60) * s))
    }

    @Test
    fun `without a power state the sensors stay on`() {
        val g = gate()
        for (t in 0L..600L step 10) assertTrue(g.update(listOf(null), listOf(0.0), t * s))
    }

    @Test
    fun `a power state lost while paused resumes the sensors after 10 s`() {
        val g = gate()
        g.update(listOf("D0"), listOf(0.0), 0)
        assertFalse(g.update(listOf("D0"), listOf(0.0), 30 * s))
        assertFalse(g.update(listOf(null), listOf(0.0), 31 * s))
        assertTrue(g.update(listOf(null), listOf(0.0), 41 * s))
    }

    @Test
    fun `with two NVIDIA GPUs, one asleep keeps nvidia-smi from running`() {
        // nvidia-smi queries every GPU, so it would wake the sleeping one.
        assertFalse(gate().update(listOf("D0", "D3"), listOf(0.0, 0.0), 0))
    }

    // ---- NvidiaSensors: the gate, nvidia-smi and the merge together ----

    private class FakeSmi(override val available: Boolean = true, var rows: List<GpuAdapter> = emptyList()) : NvidiaSmiSource {
        var requests = 0
        var clears = 0
        override fun request() { requests++ }
        override fun latest(maxAgeMs: Long): List<GpuAdapter> = rows
        override fun clear() { clears++; rows = emptyList() }
    }

    private val igpu = GpuAdapter(id = 0, name = "iGPU", vendor = "intel", integrated = true, util = 4.0)
    private val dgpu = GpuAdapter(id = 1, name = "NVIDIA GeForce RTX Laptop GPU", vendor = "nvidia", util = 3.0, memUsedMB = 300.0, memTotalMB = 8192.0)
    private val row = GpuAdapter(name = "NVIDIA GeForce RTX Laptop GPU", vendor = "nvidia", util = 7.0, memUsedMB = 320.0, memTotalMB = 8000.0,
        tempC = 52.0, powerW = 7.6, coreClockMHz = 180.0, memClockMHz = 405.0, memUtil = 1.0, source = "nvidia-smi")

    @Test
    fun `while the GPU is awake nvidia-smi figures are merged in`() {
        val smi = FakeSmi(rows = listOf(row))
        val out = NvidiaSensors(smi, intervalMs = 2000).apply(listOf(igpu, dgpu), listOf("D0", "D0"), 0)
        assertEquals(1, smi.requests)
        assertEquals(igpu, out[0])
        val d = out[1]
        assertEquals(52.0, d.tempC!!, 0.0)
        assertEquals(7.6, d.powerW!!, 0.0)
        assertEquals(180.0, d.coreClockMHz!!, 0.0)
        // The busier of the two windows, as the PowerShell collector shows it.
        assertEquals(7.0, d.util, 0.0)
        assertEquals(320.0, d.memUsedMB!!, 0.0)
        assertEquals(8000.0, d.memTotalMB!!, 0.0)
        assertEquals("gpumon+nvidia-smi", d.source)
        assertNull(d.sensors)
    }

    @Test
    fun `a sleeping GPU is not queried and is shown asleep`() {
        val smi = FakeSmi(rows = listOf(row))
        val out = NvidiaSensors(smi, intervalMs = 2000).apply(listOf(igpu, dgpu), listOf("D0", "D3"), 0)
        assertEquals(0, smi.requests)
        assertEquals(GpuAdapter.SENSORS_ASLEEP, out[1].sensors)
        assertNull(out[1].tempC)
        assertNull(out[0].sensors)
    }

    @Test
    fun `paused sensors are shown as paused and their last values are dropped`() {
        val smi = FakeSmi(rows = listOf(row))
        val n = NvidiaSensors(smi, intervalMs = 2000)
        val idle = dgpu.copy(util = 0.0)
        n.apply(listOf(idle), listOf("D0"), 0)
        val out = n.apply(listOf(idle), listOf("D0"), 30 * s)
        assertEquals(GpuAdapter.SENSORS_PAUSED, out[0].sensors)
        assertNull(out[0].tempC)
        assertTrue(smi.clears > 0)
    }

    @Test
    fun `without nvidia-smi a sleeping GPU is still shown asleep, an idle one is not called paused`() {
        val smi = FakeSmi(available = false)
        val n = NvidiaSensors(smi, intervalMs = 2000)
        assertEquals(GpuAdapter.SENSORS_ASLEEP, n.apply(listOf(dgpu), listOf("D3"), 0)[0].sensors)
        val m = NvidiaSensors(smi, intervalMs = 2000)
        m.apply(listOf(dgpu.copy(util = 0.0)), listOf("D0"), 0)
        assertNull(m.apply(listOf(dgpu.copy(util = 0.0)), listOf("D0"), 30 * s)[0].sensors)
    }

    @Test
    fun `rows are matched by name first and then by order`() {
        val a = dgpu.copy(id = 0, name = "NVIDIA GeForce RTX 3090")
        val b = dgpu.copy(id = 1, name = "NVIDIA RTX A2000")
        val rows = listOf(row.copy(name = "NVIDIA RTX A2000", tempC = 40.0), row.copy(name = "Other", tempC = 60.0))
        val out = NvidiaMerge.merge(listOf(a, igpu, b), rows)
        assertEquals(60.0, out[0].tempC!!, 0.0)
        assertEquals(igpu, out[1])
        assertEquals(40.0, out[2].tempC!!, 0.0)
    }
}
