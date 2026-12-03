package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class SnapshotHubTest {

    private fun snap(ts: Long) = GpuSnapshot(ts = ts, platform = "linux", adapters = emptyList(), processes = emptyList())

    @Test
    fun `the process table is wanted only while a consumer wants it now`() {
        // The dashboard stays registered while its tool window is hidden; it
        // must stop asking for the table without being disposed.
        val hub = SnapshotHub()
        val dashboardShowing = AtomicBoolean(true)
        hub.add(SnapshotHub.Listener({ false }) {}) // status-bar widget
        hub.add(SnapshotHub.Listener(dashboardShowing::get) {})
        assertTrue(hub.wantsProcesses())
        dashboardShowing.set(false)
        assertFalse(hub.wantsProcesses())
        assertTrue("hiding is not leaving", hub.hasListeners())
    }

    @Test
    fun `a closed run publishes nothing, so a cleared reading stays cleared`() {
        val hub = SnapshotHub()
        val got = CopyOnWriteArrayList<GpuSnapshot>()
        hub.add(SnapshotHub.Listener({ false }) { got.add(it) })
        val run = hub.newRun()
        val first = snap(1)
        run.publish(first)
        assertSame(first, hub.latest)

        // Stop: close the run, then the supervisor's onStopped clears.
        run.close()
        hub.clear()
        // A poll that was already in flight finishes afterwards.
        run.publish(snap(2))
        assertNull(hub.latest)
        assertEquals("the in-flight reading reached a listener", listOf(first, SnapshotHub.NO_READING), got.toList())

        // The next run publishes normally.
        val next = hub.newRun()
        val third = snap(3)
        next.publish(third)
        assertSame(third, hub.latest)
    }

    @Test
    fun `a listener that throws does not stop delivery to the others`() {
        val hub = SnapshotHub()
        val got = CopyOnWriteArrayList<Long>()
        hub.add(SnapshotHub.Listener({ throw IllegalStateException("boom") }) { throw IllegalStateException("boom") })
        hub.add(SnapshotHub.Listener({ false }) { got.add(it.ts) })
        hub.newRun().publish(snap(7))
        assertEquals(listOf(7L), got.toList())
        assertFalse(hub.wantsProcesses())
    }

    @Test
    fun `clearing tells the current listeners that there is no reading`() {
        // The supervisor clears when the source has stopped for good (it gave up
        // after repeated crashes, or never started). Only latest was reset, so an
        // open status bar and dashboard kept showing the last figures as if live.
        val hub = SnapshotHub()
        val got = CopyOnWriteArrayList<GpuSnapshot>()
        hub.add(SnapshotHub.Listener({ false }) { got.add(it) })
        val run = hub.newRun()
        run.publish(GpuSnapshot(ts = 1, platform = "linux", adapters = listOf(GpuAdapter(name = "GPU 0", util = 40.0))))
        run.close()
        hub.clear()
        assertEquals(2, got.size)
        assertTrue("last delivery still carries adapters", got.last().adapters.isEmpty())
        assertTrue(got.last().processes.isEmpty())
        assertNull(hub.latest)
    }
}
