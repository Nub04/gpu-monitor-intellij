package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The helper's start-up limits, with a fake clock and scheduler. */
class HelperWatchdogTest {

    private class Fake {
        var now = 1_000_000L
        private class Task(val due: Long, val run: () -> Unit) { var cancelled = false }
        private val tasks = mutableListOf<Task>()

        val schedule: (Long, () -> Unit) -> AutoCloseable = { ms, run ->
            val t = Task(now + ms, run)
            tasks += t
            AutoCloseable { t.cancelled = true }
        }

        /** Moves the clock to [to] and runs what is due by then, as a scheduler that woke at [to] would. */
        fun runUntil(to: Long) {
            now = to
            while (true) {
                val t = tasks.filter { !it.cancelled && it.due <= to }.minByOrNull { it.due } ?: return
                tasks -= t
                t.run()
            }
        }

        fun advance(ms: Long) = runUntil(now + ms)

        val pending: Int get() = tasks.count { !it.cancelled }
    }

    private val f = Fake()
    private val ended = mutableListOf<String>()
    private val logged = mutableListOf<String>()

    private fun watchdog(firstMs: Long = 30_000, readingMs: Long = 30_000) =
        HelperWatchdog(firstMs, readingMs, clock = { f.now }, schedule = f.schedule, log = { logged += it }) { ended += it }

    @Test
    fun `a helper that prints nothing is ended at the first-snapshot limit`() {
        val w = watchdog()
        w.started()
        f.advance(29_999)
        assertEquals(emptyList<String>(), ended)
        f.advance(1)
        assertEquals(listOf("sent no snapshot within 30 s and was ended"), ended)
    }

    @Test
    fun `after the counter-free first line the counter reading must come within the reading limit`() {
        val w = watchdog()
        w.started()
        f.advance(200)
        w.firstSnapshot()
        // From the start, 30 s for the first line and 30 s more for a reading.
        f.advance(59_799)
        assertEquals(emptyList<String>(), ended)
        f.advance(1)
        assertEquals(listOf("sent no second snapshot within 60 s and was ended"), ended)
    }

    @Test
    fun `the reading limit counts from the start, and is never less than 30 s from the first line`() {
        val w = watchdog()
        w.started()
        f.advance(29_000)
        w.firstSnapshot()
        // 60 s from the start is 31 s from now.
        f.advance(30_999)
        assertEquals(emptyList<String>(), ended)
        f.advance(1)
        assertEquals(1, ended.size)
    }

    @Test
    fun `the reading limit is two intervals when that is longer than 30 s`() {
        val readingMs = HelperCollector.readingLimitMs(intervalMs = 20_000)
        assertEquals(40_000, readingMs)
        assertEquals(30_000, HelperCollector.readingLimitMs(intervalMs = 2_000))
        val w = watchdog(readingMs = readingMs)
        w.started()
        w.firstSnapshot()
        f.advance(69_999)
        assertEquals(emptyList<String>(), ended)
        f.advance(1)
        assertEquals(1, ended.size)
    }

    @Test
    fun `once the helper works no limit is left`() {
        val w = watchdog()
        w.started()
        w.firstSnapshot()
        w.working()
        assertEquals(0, f.pending)
        f.advance(10 * 60_000)
        assertEquals(emptyList<String>(), ended)
    }

    @Test
    fun `a limit that fires more than 5 s late waits once more`() {
        val w = watchdog()
        w.started()
        // The computer slept: the timer runs 10 minutes after it was due.
        f.runUntil(f.now + 30_000 + 600_000)
        assertEquals(emptyList<String>(), ended)
        assertTrue(logged.single(), logged.single().contains("late"))
        // The helper now gets its full limit again, and no more than that.
        w.firstSnapshot()
        f.advance(29_999)
        assertEquals(emptyList<String>(), ended)
        f.advance(1)
        assertEquals(1, ended.size)
    }

    @Test
    fun `a limit waits once more only once`() {
        val w = watchdog()
        w.started()
        f.runUntil(f.now + 30_000 + 600_000)
        f.runUntil(f.now + 30_000 + 600_000)
        assertEquals(listOf("sent no snapshot within 30 s and was ended"), ended)
    }

    @Test
    fun `a limit up to 5 s late still ends the helper`() {
        val w = watchdog()
        w.started()
        f.runUntil(f.now + 30_000 + 5_000)
        assertEquals(1, ended.size)
    }

    @Test
    fun `a helper that ended has no limit left`() {
        val w = watchdog()
        w.started()
        w.ended()
        f.advance(120_000)
        assertEquals(emptyList<String>(), ended)
        assertEquals(0, f.pending)
    }
}
