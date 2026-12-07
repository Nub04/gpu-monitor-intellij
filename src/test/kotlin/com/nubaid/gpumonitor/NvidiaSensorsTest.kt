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
        // nvidia-smi has run for 12 s, past the 10 s in which a sleep state is not trusted.
        assertFalse(g.update(listOf("D3"), listOf(0.0), 12 * s, readerAgeMs = 12 * s))
        // Woken by something else but idle: still left alone.
        assertFalse(g.update(listOf("D0"), listOf(0.0), 14 * s))
        assertTrue(g.update(listOf("D0"), listOf(3.0), 16 * s))
    }

    @Test
    fun `a sleep state reported while busy, 10 s or more after nvidia-smi started, means no query on that sample`() {
        val g = gate()
        assertTrue(g.update(listOf("D0"), listOf(5.0), 0))
        assertFalse(g.update(listOf("D3"), listOf(5.0), 10 * s, readerAgeMs = 10 * s))
        assertTrue(g.reading)
        assertTrue(g.update(listOf("D0"), listOf(5.0), 12 * s))
    }

    @Test
    fun `a sleep state read in the first 10 s after nvidia-smi starts does not stop it`() {
        // The power state read right after a start is not reliable.
        val g = gate()
        assertTrue(g.update(listOf("D0"), listOf(5.0), 0))
        assertTrue(g.update(listOf("D3"), listOf(5.0), 2 * s, readerAgeMs = 2 * s))
        assertTrue(g.update(listOf("D3"), listOf(0.0), 4 * s, readerAgeMs = 4 * s))
        assertTrue(g.update(listOf("D3"), listOf(0.0), 9 * s, readerAgeMs = 9_999))
        assertTrue(g.reading)
        assertNull(g.lastChange)
        // From 10 s on a sleep state counts again: idle, so the sensors pause.
        assertFalse(g.update(listOf("D3"), listOf(0.0), 10 * s, readerAgeMs = 10 * s))
        assertFalse(g.reading)
        assertEquals("NVIDIA GPU is asleep; sensors left off", g.lastChange)
    }

    @Test
    fun `without a running nvidia-smi a sleep state is never passed over`() {
        val g = gate()
        assertTrue(g.update(listOf("D0"), listOf(5.0), 0))
        // nvidia-smi is not running (it exited or was never started): nothing to keep.
        assertFalse(g.update(listOf("D3"), listOf(5.0), 2 * s, readerAgeMs = null))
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
     * while the other program had not held it within [sleepDelayMs]. The GPU
     * sleeps that long again after the plugin's last read.
     */
    private fun simulate(hours: Int, other: (Long) -> Boolean, onBattery: Boolean? = false, sleepDelayMs: Long = 60 * s): List<Long> {
        val g = gate()
        var smi = false
        var smiSince = 0L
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
            val read = g.update(listOf(if (awake) "D0" else "D3"), listOf(0.0), t, onBattery, readerAgeMs = if (smi) t - smiSince else null)
            if (read && !smi) smiSince = t
            smi = read
            if (awake && t - lastOther >= sleepDelayMs) current += 2 * s
            t += 2 * s
        }
        caused += current
        return caused
    }

    @Test
    fun `when the other program leaves, the plugin keeps the GPU awake at most 5 minutes plus its sleep delay longer`() {
        // Another program holds the GPU idle for 40 minutes, then leaves for good.
        val caused = simulate(hours = 3, other = { it < 40 * 60 * s })
        assertTrue("awake because of the plugin: ${caused.map { it / s }} s", caused.all { it <= 360 * s })
    }

    /**
     * Another program holds the GPU, idle, from the start until [leaveMs] and
     * then leaves for good; the GPU is modelled as in [simulate]. Returns the
     * time from [leaveMs] until the GPU is asleep.
     */
    private fun untilAsleep(leaveMs: Long, sleepDelayMs: Long): Long {
        val g = gate()
        var smi = false
        var smiSince = 0L
        var lastHeld = Long.MIN_VALUE / 2
        var t = 0L
        while (true) {
            if (t < leaveMs || smi) lastHeld = t
            val awake = t - lastHeld < sleepDelayMs
            if (t >= leaveMs && !awake) return t - leaveMs
            val read = g.update(listOf(if (awake) "D0" else "D3"), listOf(0.0), t, false, readerAgeMs = if (smi) t - smiSince else null)
            if (read && !smi) smiSince = t
            smi = read
            t += 2 * s
            check(t < leaveMs + 3600 * s) { "still awake an hour after the other program left" }
        }
    }

    @Test
    fun `at the worst moment the plugin keeps the GPU awake 5 minutes plus its sleep delay longer than the other program did`() {
        // Every leave time in the first 20 minutes, in 2 s steps, for GPUs
        // that sleep 10, 30 and 60 s after their last reader. Worst when the
        // other program leaves less than one sleep delay before the GPU has
        // been awake for 5 minutes with the sensors paused: the GPU is still
        // awake, so a 5-minute read starts, and then it waits its delay once
        // more. Without
        // the plugin it would sleep one delay after the other program left.
        for (delay in listOf(10L, 30L, 60L)) {
            val worst = (0L until 1200L step 2L).maxOf { untilAsleep(it * s, delay * s) }
            val longer = worst - delay * s
            assertTrue("sleep delay $delay s: asleep ${worst / s} s after the other program left", longer > 300 * s && longer <= (300 + delay) * s)
        }
    }

    @Test
    fun `at the worst moment the GPU sleeps 316, 356 and 416 s after the other program left, for sleep delays of 10, 30 and 60 s`() {
        // The same sweep, pinned to the figures the README, the changelog and
        // NvidiaGate's comment give: 306, 326 and 356 s later than the GPU
        // would have slept without the plugin.
        val worst = listOf(10L, 30L, 60L).associateWith { delay ->
            (0L until 1200L step 2L).maxOf { untilAsleep(it * s, delay * s) } / s
        }
        assertEquals(mapOf(10L to 316L, 30L to 356L, 60L to 416L), worst)
        assertEquals(mapOf(10L to 306L, 30L to 326L, 60L to 356L), worst.mapValues { (delay, asleep) -> asleep - delay })
    }

    @Test
    fun `repeated visits of another program over 8 hours each cost at most 5 minutes plus the sleep delay of plugin-caused awake time`() {
        // Present for 20 minutes, away for 25, for 8 hours.
        val caused = simulate(hours = 8, other = { it % (45 * 60 * s) < 20 * 60 * s })
        assertTrue("awake because of the plugin, per absence: ${caused.map { it / s }} s", caused.all { it <= 360 * s })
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

    private class FakeSmi(
        override val available: Boolean = true,
        var rows: List<GpuAdapter> = emptyList(),
        val clock: () -> Long = { 0L },
    ) : NvidiaSmiSource {
        var requests = 0
        var clears = 0
        var starts = 0

        /** When the running nvidia-smi started; null when none runs. */
        var startedAt: Long? = null
        override fun request(mayStart: Boolean) {
            requests++
            if (startedAt == null && mayStart) {
                starts++
                startedAt = clock()
            }
        }
        var endAfterAgeQuery = false
        override fun runningForMs(): Long? = startedAt?.let { clock() - it }.also { if (endAfterAgeQuery) startedAt = null }
        override fun latest(maxAgeMs: Long): List<GpuAdapter> = rows
        override fun clear() { clears++; rows = emptyList(); startedAt = null }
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
    fun `a busy GPU whose power state reads asleep just after each start keeps one nvidia-smi`() {
        // Before, each such reading stopped nvidia-smi and the next sample
        // started it again: a start every few seconds for as long as the GPU worked.
        var now = 0L
        val smi = FakeSmi(rows = listOf(row), clock = { now })
        val n = NvidiaSensors(smi, intervalMs = 2000)
        val busy = dgpu.copy(util = 40.0)
        while (now <= 3600 * s) {
            // Asleep on the two samples after a start, awake otherwise.
            val age = smi.runningForMs()
            val power = if (age != null && age in 1..4 * s) "D3" else "D0"
            val out = n.apply(listOf(busy), listOf(power), now)
            assertNull("at ${now / s} s", out[0].sensors)
            now += 2 * s
        }
        assertEquals(1, smi.starts)
        assertEquals(0, smi.clears)
    }

    @Test
    fun `a sleep state just after a start never starts a new nvidia-smi`() {
        var now = 0L
        val smi = FakeSmi(rows = listOf(row), clock = { now })
        val n = NvidiaSensors(smi, intervalMs = 2000)
        val busy = dgpu.copy(util = 40.0)
        n.apply(listOf(busy), listOf("D0"), now)
        assertEquals(1, smi.starts)
        // It exits at once; the next sample reads asleep.
        smi.startedAt = null
        now = 2 * s
        val out = n.apply(listOf(busy), listOf("D3"), now)
        assertEquals(1, smi.starts)
        assertEquals(GpuAdapter.SENSORS_ASLEEP, out[0].sensors)
        now = 4 * s
        n.apply(listOf(busy), listOf("D0"), now)
        assertEquals(2, smi.starts)
        // Read asleep 2 s after that start: kept. Here it ends between the
        // age check and the request, and the request starts none.
        now = 6 * s
        smi.endAfterAgeQuery = true
        val requests = smi.requests
        n.apply(listOf(busy), listOf("D3"), now)
        assertEquals(requests + 1, smi.requests)
        assertEquals(2, smi.starts)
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

    @Test
    fun `nvidia-smi's load is shown for a GPU whose counters could not be read`() {
        val out = NvidiaMerge.merge(listOf(dgpu.copy(util = 0.0, noLoad = true), igpu.copy(util = 0.0, noLoad = true)), listOf(row))
        assertEquals(7.0, out[0].util, 0.0)
        assertFalse(out[0].noLoad)
        assertTrue(out[1].noLoad)
        assertEquals("dGPU 7% 52° · iGPU n/a", GpuStatusText.label(GpuSnapshot(platform = "windows", adapters = out)))
    }

    @Test
    fun `without GPU counters a load figure is published only while nvidia-smi reads one`() {
        // The helper's counter-free lines: no load from the counters, so the
        // rule sees an idle GPU. Read for 30 s, then paused; on AC, a GPU that
        // stays awake for 5 minutes while paused is read again for 5 minutes.
        var now = 0L
        val smi = FakeSmi(clock = { now })
        val n = NvidiaSensors(smi, intervalMs = 2000)
        val nv = dgpu.copy(util = 0.0, noLoad = true, memUsedMB = null)
        val shown = mutableListOf<Pair<Long, GpuAdapter>>()
        while (now <= 400 * s) {
            val a = n.apply(listOf(nv), listOf("D0"), now, onBattery = false).single()
            shown += now to a
            // nvidia-smi delivers its first row a sample after it starts.
            smi.rows = if (smi.startedAt != null) listOf(row) else emptyList()
            now += 2 * s
        }
        for ((t, a) in shown) {
            val label = GpuStatusText.label(GpuSnapshot(platform = "windows", adapters = listOf(a)))
            if (a.noLoad) {
                assertEquals("at ${t / s} s: $a", 0.0, a.util, 0.0)
                assertTrue("at ${t / s} s: $label", label.startsWith("dGPU n/a"))
            } else {
                assertEquals("at ${t / s} s", 7.0, a.util, 0.0)
                assertEquals("at ${t / s} s", "dGPU 7% 52°", label)
            }
        }
        // Read: the first sample has no row yet, then nvidia-smi's figure.
        assertTrue(shown.first().second.noLoad)
        assertFalse(shown.first { it.first == 10 * s }.second.noLoad)
        // Paused after 30 s: no figure, and the note does not call the GPU idle.
        val paused = shown.first { it.first == 60 * s }.second
        assertTrue(paused.noLoad)
        assertEquals(GpuAdapter.SENSORS_PAUSED, paused.sensors)
        assertFalse(GpuStatusText.sensorNote(paused)!!.contains("Idle"))
        // Held read after 5 minutes awake while paused: a figure again.
        val held = shown.filter { it.first > 60 * s && !it.second.noLoad }
        assertTrue("no held read in ${shown.size} samples", held.isNotEmpty())
        assertTrue(held.first().first >= 330 * s)
    }
}
