package com.nubaid.gpumonitor

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SourceSupervisorTest {

    private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2)

    @After
    fun tearDown() {
        scheduler.shutdownNow()
    }

    /** A fake source: records launches and closes, and lets the test make it "crash". */
    private class FakeSources {
        val launches = AtomicInteger()
        val closes = AtomicInteger()
        val exits = CopyOnWriteArrayList<(Long) -> Unit>()

        fun launch(exited: (Long) -> Unit): AutoCloseable {
            launches.incrementAndGet()
            exits.add(exited)
            return AutoCloseable { closes.incrementAndGet() }
        }
    }

    private fun waitFor(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!cond()) {
            if (System.nanoTime() > end) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(5)
        }
    }

    @Test
    fun `nothing starts without a listener`() {
        val fake = FakeSources()
        val sup = SourceSupervisor(scheduler, hasDemand = { false }, launch = fake::launch)
        sup.demandChanged()
        Thread.sleep(100)
        assertEquals(0, fake.launches.get())
        assertFalse(sup.isActive)
    }

    @Test
    fun `starts once on demand however often demand is signalled`() {
        val fake = FakeSources()
        val sup = SourceSupervisor(scheduler, hasDemand = { true }, launch = fake::launch)
        repeat(5) { sup.demandChanged() }
        waitFor("launch") { fake.launches.get() == 1 }
        repeat(5) { sup.demandChanged() }
        Thread.sleep(100)
        assertEquals(1, fake.launches.get())
        sup.dispose()
        assertEquals(1, fake.closes.get())
    }

    @Test
    fun `stops after the idle grace period once the last listener leaves`() {
        val fake = FakeSources()
        val demand = AtomicBoolean(true)
        val stopped = AtomicInteger()
        val sup = SourceSupervisor(
            scheduler, hasDemand = demand::get, launch = fake::launch,
            onStopped = { stopped.incrementAndGet() }, idleStopMs = 100,
        )
        sup.demandChanged()
        waitFor("launch") { fake.launches.get() == 1 }

        demand.set(false)
        sup.demandChanged()
        assertEquals("closed before the grace period", 0, fake.closes.get())
        waitFor("idle stop") { fake.closes.get() == 1 }
        assertEquals(1, stopped.get())
        assertFalse(sup.isActive)

        // Demand returns: a fresh source is started.
        demand.set(true)
        sup.demandChanged()
        waitFor("relaunch") { fake.launches.get() == 2 }
        sup.dispose()
    }

    @Test
    fun `a listener returning within the grace period keeps the source running`() {
        val fake = FakeSources()
        val demand = AtomicBoolean(true)
        val sup = SourceSupervisor(scheduler, hasDemand = demand::get, launch = fake::launch, idleStopMs = 200)
        sup.demandChanged()
        waitFor("launch") { fake.launches.get() == 1 }
        demand.set(false); sup.demandChanged()
        demand.set(true); sup.demandChanged()
        Thread.sleep(400)
        assertEquals(0, fake.closes.get())
        assertEquals(1, fake.launches.get())
        sup.dispose()
    }

    @Test
    fun `a crashed source is restarted, and given up on after maxRestarts quick failures`() {
        val fake = FakeSources()
        val sup = SourceSupervisor(
            scheduler, hasDemand = { true }, launch = fake::launch,
            maxRestarts = 3, restartDelay = { 10L },
        )
        sup.demandChanged()
        waitFor("launch") { fake.launches.get() == 1 }
        // Each run "crashes" immediately, even if it had printed something first.
        for (i in 1..3) {
            fake.exits[i - 1](0L)
            waitFor("restart $i") { fake.launches.get() == i + 1 }
        }
        fake.exits[3](0L)
        Thread.sleep(150)
        assertEquals("kept restarting past maxRestarts", 4, fake.launches.get())
        assertFalse(sup.isActive)
        sup.dispose()
    }

    @Test
    fun `a run that lasted long enough resets the failure count`() {
        val fake = FakeSources()
        val sup = SourceSupervisor(
            scheduler, hasDemand = { true }, launch = fake::launch,
            maxRestarts = 1, healthyRunMs = 1_000, restartDelay = { 10L },
        )
        sup.demandChanged()
        waitFor("launch") { fake.launches.get() == 1 }
        for (i in 1..5) {
            fake.exits[i - 1](5_000L) // healthy run, then exit
            waitFor("restart $i") { fake.launches.get() == i + 1 }
        }
        sup.dispose()
    }

    @Test
    fun `a failed launch is retried with backoff`() {
        val attempts = AtomicInteger()
        val sup = SourceSupervisor(
            scheduler, hasDemand = { true },
            launch = { attempts.incrementAndGet(); null },
            maxRestarts = 2, restartDelay = { 10L },
        )
        sup.demandChanged()
        waitFor("three attempts") { attempts.get() == 3 }
        Thread.sleep(100)
        assertEquals(3, attempts.get())
        sup.dispose()
    }

    @Test
    fun `dispose during a slow launch closes the late source`() {
        val inLaunch = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicInteger()
        val sup = SourceSupervisor(
            scheduler, hasDemand = { true },
            launch = {
                inLaunch.countDown()
                release.await(5, TimeUnit.SECONDS)
                AutoCloseable { closed.incrementAndGet() }
            },
        )
        sup.demandChanged()
        assertTrue(inLaunch.await(5, TimeUnit.SECONDS))
        sup.dispose()
        release.countDown()
        waitFor("late source closed") { closed.get() == 1 }
    }

    @Test
    fun `exit callback of a stopped run does not trigger a restart`() {
        val fake = FakeSources()
        val demand = AtomicBoolean(true)
        val sup = SourceSupervisor(
            scheduler, hasDemand = demand::get, launch = fake::launch,
            idleStopMs = 10, restartDelay = { 10L },
        )
        sup.demandChanged()
        waitFor("launch") { fake.launches.get() == 1 }
        demand.set(false); sup.demandChanged()
        waitFor("idle stop") { fake.closes.get() == 1 }
        demand.set(true)
        fake.exits[0](0L) // the old process's reader thread finishing late
        Thread.sleep(100)
        assertEquals(1, fake.launches.get())
        sup.dispose()
    }

    @Test
    fun `restart delay doubles from 5 s and caps at 5 min`() {
        assertEquals(5_000L, SourceSupervisor.restartDelayMs(1))
        assertEquals(10_000L, SourceSupervisor.restartDelayMs(2))
        assertEquals(20_000L, SourceSupervisor.restartDelayMs(3))
        assertEquals(300_000L, SourceSupervisor.restartDelayMs(8))
        assertEquals(300_000L, SourceSupervisor.restartDelayMs(40))
    }
}
