package com.nubaid.gpumonitor

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Tasks on a scheduler the plugin does not own, all cancelled at dispose. */
class ScheduledTasksTest {

    // Stands in for the IDE's shared scheduler; cancelled tasks leave its queue.
    private val sched = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }

    @After
    fun tearDown() {
        sched.shutdownNow()
    }

    @Test
    fun `cancelAll leaves nothing scheduled and nothing is scheduled afterwards`() {
        val t = ScheduledTasks(sched)
        val ran = AtomicInteger()
        t.once(60_000) { ran.incrementAndGet() }
        t.once(120_000) { ran.incrementAndGet() }
        t.repeat(60_000) { }
        // The repeating task runs at once, then waits a minute in the queue.
        assertTrue(waitUntil { sched.completedTaskCount >= 1 && sched.queue.size == 3 })
        t.cancelAll()
        assertTrue(sched.queue.isEmpty())
        t.once(0) { ran.incrementAndGet() }.close()
        t.repeat(10) { ran.incrementAndGet() }
        Thread.sleep(200)
        assertEquals(0, ran.get())
        assertTrue(sched.queue.isEmpty())
    }

    @Test
    fun `a task closed by its owner leaves the scheduler at once`() {
        val t = ScheduledTasks(sched)
        val h = t.once(60_000) { }
        assertEquals(1, sched.queue.size)
        h.close()
        assertTrue(sched.queue.isEmpty())
    }

    @Test
    fun `a task that ran is no longer counted and a repeating one is interrupted when cancelled`() {
        val t = ScheduledTasks(sched)
        val done = CountDownLatch(1)
        t.once(0) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        t.repeat(60_000) {
            started.countDown()
            try {
                Thread.sleep(60_000)
            } catch (_: InterruptedException) {
                interrupted.countDown()
            }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        t.cancelAll()
        assertTrue("a poll under way is interrupted", interrupted.await(5, TimeUnit.SECONDS))
    }

    private fun waitUntil(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20)
        return cond()
    }
}
