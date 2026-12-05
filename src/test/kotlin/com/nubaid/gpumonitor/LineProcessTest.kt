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
