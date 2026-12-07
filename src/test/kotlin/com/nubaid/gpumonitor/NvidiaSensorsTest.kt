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
    fun `a GPU held awake for 5 minutes while paused gets its sensors back for 5 minutes, then the idle pause again`() {
        // Something else keeps it awake, so the pause gains nothing for now.
        val g = gate()
        g.update(listOf("D0"), listOf(0.0), 0)
        assertFalse(g.update(listOf("D0"), listOf(0.0), 30 * s))
        assertFalse(g.update(listOf("D0"), listOf(0.0), 329 * s))
        assertTrue(g.update(listOf("D0"), listOf(0.0), 330 * s))
        assertTrue(g.update(listOf("D0"), listOf(0.0), 629 * s))
        // Read for 5 minutes, then paused again to see whether the GPU sleeps without them.
        assertFalse(g.update(listOf("D0"), listOf(0.0), 630 * s))
    }

    @Test
    fun `on battery a GPU held awake is never read while idle`() {
        val g = gate()
        for (t in 0L..29L) assertTrue(g.update(listOf("D0"), listOf(0.0), t * s, onBattery = true))
        for (t in 30L..7200L step 2) assertFalse("at $t s", g.update(listOf("D0"), listOf(0.0), t * s, onBattery = true))
        // Work still resumes them, and on battery they pause 30 s after it ends.
        assertTrue(g.update(listOf("D0"), listOf(9.0), 7202 * s, onBattery = true))
        for (t in 7204L..7232L step 2) assertTrue(g.update(listOf("D0"), listOf(0.0), t * s, onBattery = true))
        assertFalse(g.update(listOf("D0"), listOf(0.0), 7234 * s, onBattery = true))
    }

    @Test
    fun `a held-awake read in progress ends when the computer goes on battery`() {
        val g = gate()
        g.update(listOf("D0"), listOf(0.0), 0)
        g.update(listOf("D0"), listOf(0.0), 30 * s)
        assertTrue(g.update(listOf("D0"), listOf(0.0), 330 * s))
        assertTrue(g.update(listOf("D0"), listOf(0.0), 400 * s))
        assertFalse(g.update(listOf("D0"), listOf(0.0), 402 * s, onBattery = true))
    }

    @Test
    fun `without a power state the sensors follow the load`() {
        // Nothing tells whether the GPU could sleep, so nvidia-smi must not be what keeps it awake.
        val g = gate()
        for (t in 0L..29L) assertTrue(g.update(listOf(null), listOf(0.0), t * s))
        for (t in 30L..3600L step 2) assertFalse("at $t s", g.update(listOf(null), listOf(0.0), t * s))
        assertTrue(g.update(listOf(null), listOf(5.0), 3602 * s))
        for (t in 3604L..3632L step 2) assertTrue(g.update(listOf(null), listOf(0.0), t * s))
        assertFalse(g.update(listOf(null), listOf(0.0), 3634 * s))
    }

    /**
     * A discrete GPU as Windows runs it: awake while any client holds it
     * (another program, or the plugin's nvidia-smi while the gate reads) and
     * for [sleepDelayMs] after the last one lets go, asleep otherwise. Steps
     * of one 2 s sample for [hours]. Returns, per absence of the other
     * program, the time the GPU was awake only because of the plugin: awake
     * while the other program had not held it within [sleepDelayMs].
     */
    private fun simulate(hours: Int, other: (Long) -> Boolean, onBattery: Boolean? = false, sleepDelayMs: Long = 60 * s): List<Long> {
        val g = gate()
        var smi = false
        var lastHeld = Long.MIN_VALUE / 2
        var lastOther = Long.MIN_VALUE / 2
        val caused = mutableListOf<Long>()
        var current = 0L
        var t = 0L
        while (t < hours * 3600 * s) {
            if (other(t)) {
                lastOther = t
                if (current > 0) { caused += current; current = 0 }
            }
            if (other(t) || smi) lastHeld = t
            val awake = t - lastHeld < sleepDelayMs
            g.update(listOf(if (awake) "D0" else "D3"), listOf(0.0), t, onBattery)
            smi = g.reading
            if (awake && t - lastOther >= sleepDelayMs) current += 2 * s
            t += 2 * s
        }
        caused += current
        return caused
    }

    @Test
    fun `when the other program leaves, the plugin keeps the GPU awake for at most 5 minutes`() {
        // Another program holds the GPU idle for 40 minutes, then leaves for good.
        val caused = simulate(hours = 3, other = { it < 40 * 60 * s })
        assertTrue("awake because of the plugin: ${caused.map { it / s }} s", caused.all { it <= 300 * s })
    }

    @Test
    fun `repeated visits of another program each cost at most 5 minutes of plugin-caused awake time`() {
        // Present for 20 minutes, away for 25, for 8 hours.
        val caused = simulate(hours = 8, other = { it % (45 * 60 * s) < 20 * 60 * s })
        assertTrue("awake because of the plugin, per absence: ${caused.map { it / s }} s", caused.all { it <= 300 * s })
    }

    @Test
    fun `on battery the plugin never keeps an idle GPU awake once another program has left`() {
        val caused = simulate(hours = 2, other = { it < 30 * 60 * s }, onBattery = true)
        assertTrue("awake because of the plugin: ${caused.map { it / s }} s", caused.all { it == 0L })
    }

    @Test
    fun `with nobody else using it the GPU sleeps 30 s after the start and stays asleep`() {
        val caused = simulate(hours = 4, other = { false })
        assertEquals(1, caused.size)
        // 30 s of reads at the start, then Windows' own delay before it sleeps.
        assertTrue("awake because of the plugin: ${caused[0] / s} s", caused[0] <= 90 * s)
    }

    @Test
    fun `while another program holds the GPU, its sensors are read part of the time`() {
        val g = gate()
        var reads = 0
        for (t in 0L until 3600L step 2) if (g.update(listOf("D0"), listOf(0.0), t * s)) reads++
        assertTrue("read on $reads of 1800 samples", reads in 600..1000)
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
