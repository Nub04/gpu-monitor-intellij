package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Runs against fake children started with /bin/sh; nothing else is ever signalled. */
class LineProcessTest {

    @Before
    fun needsShell() = assumeTrue(File("/bin/sh").canExecute())

    private fun sh(script: String) = listOf("/bin/sh", "-c", script)

    @Test(timeout = 20_000)
    fun `a child that floods stderr still delivers its stdout lines`() {
        // 1 MB on stderr is far past any pipe buffer. With stderr piped but never
        // read, the child blocks on that write and "hello" never arrives.
        val lines = LinkedBlockingQueue<String>()
        val lp = LineProcess(
            sh("head -c 1048576 /dev/zero | tr '\\000' x >&2; echo hello; exec sleep 30"),
            "test-reader", onLine = { lines.add(it) }, onExit = {},
        )
        try {
            assertEquals("hello", lines.poll(10, TimeUnit.SECONDS))
        } finally {
            lp.stop()
        }
    }

    @Test(timeout = 20_000)
    fun `a child that prints nothing before the first-line deadline is ended and reported`() {
        // A collector stuck before its first snapshot (a hung driver query)
        // used to sit there forever, alive, with the widget on "n/a".
        val exited = LinkedBlockingQueue<Long>()
        val lp = LineProcess(
            sh("exec sleep 60"), "test-reader", onLine = {}, onExit = { exited.add(it) },
            firstLineTimeoutMs = 500,
        )
        assertTrue("onExit not called", exited.poll(10, TimeUnit.SECONDS) != null)
        assertFalse("child still alive", lp.process.isAlive)
    }

    @Test(timeout = 20_000)
    fun `a child that printed its first line is left alone after the deadline`() {
        val exited = LinkedBlockingQueue<Long>()
        val lines = LinkedBlockingQueue<String>()
        val lp = LineProcess(
            sh("echo up; exec sleep 60"), "test-reader", onLine = { lines.add(it) }, onExit = { exited.add(it) },
            firstLineTimeoutMs = 500,
        )
        try {
            assertEquals("up", lines.poll(10, TimeUnit.SECONDS))
            assertEquals(null, exited.poll(1500, TimeUnit.MILLISECONDS))
            assertTrue(lp.process.isAlive)
        } finally {
            lp.stop()
        }
    }

    @Test(timeout = 20_000)
    fun `exit of the child is reported with its lifetime`() {
        val exited = LinkedBlockingQueue<Long>()
        val lines = LinkedBlockingQueue<String>()
        LineProcess(sh("echo a; echo b"), "test-reader", onLine = { lines.add(it) }, onExit = { exited.add(it) })
        val lived = exited.poll(10, TimeUnit.SECONDS)
        assertTrue("onExit not called", lived != null && lived >= 0)
        assertEquals(listOf("a", "b"), listOf(lines.poll(1, TimeUnit.SECONDS), lines.poll(1, TimeUnit.SECONDS)))
    }

    @Test(timeout = 20_000)
    fun `stop ends the child and is not reported as an exit`() {
        val started = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val lp = LineProcess(
            sh("echo up; exec sleep 60"), "test-reader",
            onLine = { started.countDown() }, onExit = { exited.countDown() },
        )
        assertTrue(started.await(10, TimeUnit.SECONDS))
        lp.stop()
        assertFalse("child still alive after stop()", lp.process.isAlive)
        assertFalse("deliberate stop reported as a crash", exited.await(1, TimeUnit.SECONDS))
        lp.stop() // idempotent
    }

    private fun alive(name: String) = Thread.getAllStackTraces().keys.any { it.isAlive && it.name == name }

    private fun waitUntil(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20)
        return cond()
    }

    @Test(timeout = 30_000)
    fun `the first-line watchdog thread ends when the child is stopped, not at its deadline`() {
        // The PowerShell collector's deadline is 60 s; a thread left sleeping
        // that long holds the plugin's classes after it is unloaded.
        val lp = LineProcess(sh("exec sleep 60"), "test-stopped", onLine = {}, onExit = {}, firstLineTimeoutMs = 60_000)
        assertTrue(alive("test-stopped-watchdog"))
        lp.stop(500)
        assertTrue("threads left", waitUntil(10_000) { !alive("test-stopped-watchdog") && !alive("test-stopped") })
    }

    @Test(timeout = 30_000)
    fun `the first-line watchdog thread ends when the first line comes`() {
        val lines = LinkedBlockingQueue<String>()
        val lp = LineProcess(sh("echo up; exec sleep 60"), "test-line", onLine = { lines.add(it) }, onExit = {}, firstLineTimeoutMs = 60_000)
        try {
            assertEquals("up", lines.poll(10, TimeUnit.SECONDS))
            assertTrue("watchdog still waiting", waitUntil(10_000) { !alive("test-line-watchdog") })
            assertTrue(lp.process.isAlive)
        } finally {
            lp.stop()
        }
    }

    @Test
    fun `a program given by bare name is refused`() {
        // Windows looks for a bare name in the current directory before System32.
        val e = runCatching { LineProcess(listOf("sh", "-c", "echo"), "test-reader", onLine = {}, onExit = {}) }
        assertTrue("started anyway", e.exceptionOrNull() is IllegalArgumentException)
    }

    @Test(timeout = 20_000)
    fun `the child runs in the directory it is given`() {
        val dir = File("build/tmp/line-process-cwd").apply { mkdirs() }.canonicalFile
        val lines = LinkedBlockingQueue<String>()
        val lp = LineProcess(sh("pwd -P"), "test-reader", onLine = { lines.add(it) }, onExit = {}, directory = dir)
        try {
            assertEquals(dir.path, lines.poll(10, TimeUnit.SECONDS))
        } finally {
            lp.stop()
        }
    }

    @Test(timeout = 20_000)
    fun `send writes a line to the child's stdin`() {
        val lines = LinkedBlockingQueue<String>()
        val lp = LineProcess(
            sh("echo up; read l; echo \"got \$l\"; exec sleep 30"), "test-reader",
            onLine = { lines.add(it) }, onExit = {},
        )
        try {
            assertEquals("up", lines.poll(10, TimeUnit.SECONDS))
            lp.send("processes 1")
            assertEquals("got processes 1", lines.poll(10, TimeUnit.SECONDS))
        } finally {
            lp.stop()
        }
    }

    @Test(timeout = 20_000)
    fun `stop by end of input lets a child that watches stdin exit by itself`() {
        // The helper exits when its stdin closes; it is only terminated if it
        // is still running after the grace period.
        val marker = File("build/tmp/line-process-eof-${System.nanoTime()}").absoluteFile
        val started = CountDownLatch(1)
        val lp = LineProcess(
            sh("echo up; cat > /dev/null; echo bye > '${marker.path}'; exit 0"), "test-reader",
            onLine = { started.countDown() }, onExit = {}, stopByClosingStdin = true,
        )
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS))
            lp.stop()
            assertFalse("child still alive after stop()", lp.process.isAlive)
            assertEquals("exit code", 0, lp.process.exitValue())
            assertEquals("bye", marker.readText().trim())
        } finally {
            marker.delete()
        }
    }

    @Test(timeout = 20_000)
    fun `stop by end of input still ends a child that ignores stdin`() {
        val started = CountDownLatch(1)
        val lp = LineProcess(
            sh("echo up; exec sleep 60"), "test-reader",
            onLine = { started.countDown() }, onExit = {}, stopByClosingStdin = true,
        )
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        lp.stop(graceMs = 500)
        assertFalse("child still alive after stop()", lp.process.isAlive)
        assertTrue("stop took too long", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 5_000)
    }

    @Test(timeout = 20_000)
    fun `a child that closes its stdout but keeps running is ended before its exit is reported`() {
        // The supervisor treats onExit as "the collector is gone" and never calls
        // stop() on that run, so a child still running here would be left behind
        // beside the replacement it is about to start.
        val exited = CountDownLatch(1)
        val lp = LineProcess(
            sh("echo up; exec >&-; exec sleep 30"), "test-reader",
            onLine = {}, onExit = { exited.countDown() },
        )
        try {
            assertTrue("onExit not called", exited.await(10, TimeUnit.SECONDS))
            assertFalse("child left running after its exit was reported", lp.process.isAlive)
        } finally {
            lp.stop()
        }
    }
}
