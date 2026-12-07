package com.nubaid.gpumonitor

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** runCmd against fake /bin/sh children, and the nvidia-smi back-off rules. */
class CommandRunnerTest {

    private val pool = Executors.newCachedThreadPool()

    @Before
    fun needsShell() = assumeTrue(File("/bin/sh").canExecute())

    @After
    fun tearDown() {
        pool.shutdownNow()
    }

    @Test(timeout = 20_000)
    fun `output of a successful command is returned`() {
        val r = runCmd(pool, 5_000, "/bin/sh", "-c", "echo ok")
        assertEquals("ok\n", r.out)
        assertFalse(r.notFound || r.interrupted || r.timedOut)
    }

    @Test(timeout = 20_000)
    fun `a missing program is reported as not found`() {
        val r = runCmd(pool, 5_000, "/nonexistent/definitely-not-here")
        assertTrue(r.notFound)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a bare program name is refused, not looked up on PATH`() {
        runCmd(pool, 5_000, "sh", "-c", "echo ok")
    }

    @Test(timeout = 20_000)
    fun `a hung command times out and is killed`() {
        val r = runCmd(pool, 300, "/bin/sh", "-c", "exec sleep 30")
        assertTrue(r.timedOut)
        assertNull(r.out)
    }

    @Test(timeout = 20_000)
    fun `interrupting the caller is reported as an interruption and kills the child`() {
        val result = AtomicReference<CmdResult>()
        val stillInterrupted = AtomicReference<Boolean>()
        val t = Thread {
            result.set(runCmd(pool, 10_000, "/bin/sh", "-c", "exec sleep 30"))
            stillInterrupted.set(Thread.currentThread().isInterrupted)
        }
        t.start()
        Thread.sleep(300)
        t.interrupt() // what future.cancel(true) does to the poller on an idle stop
        t.join(5_000)
        assertFalse("runCmd did not return", t.isAlive)
        val r = result.get()
        assertTrue("an interruption was reported as a failure of the command", r.interrupted)
        assertFalse(r.timedOut)
        assertEquals(true, stillInterrupted.get())
    }

    @Test
    fun `an interrupted nvidia-smi call starts no back-off`() {
        val b = NvidiaSmiBackoff()
        b.record(CmdResult(null, interrupted = true), now = 1_000)
        assertTrue(b.mayRun(1_001))
    }

    @Test
    fun `a failing nvidia-smi backs off from 30 s and doubles up to 10 min`() {
        val b = NvidiaSmiBackoff()
        var now = 0L
        val waits = mutableListOf<Long>()
        repeat(7) {
            b.record(CmdResult(null), now)
            var t = now
            while (!b.mayRun(t)) t += 1_000
            waits += t - now
            now = t
        }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 600_000L, 600_000L), waits)
        b.record(CmdResult("ok"), now)
        b.record(CmdResult(null, timedOut = true), now)
        assertFalse(b.mayRun(now + 29_000))
        assertTrue("a success resets the back-off", b.mayRun(now + 30_000))
    }

    @Test
    fun `a missing nvidia-smi is not tried again`() {
        val b = NvidiaSmiBackoff()
        b.record(CmdResult(null, notFound = true), 0)
        assertFalse(b.mayRun(TimeUnit.DAYS.toMillis(1)))
        assertTrue(b.missing)
    }
}
