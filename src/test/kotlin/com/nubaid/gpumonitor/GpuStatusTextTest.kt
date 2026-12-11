package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuStatusTextTest {

    private val noGpu = GpuSnapshot(ts = 1, platform = "windows", adapters = emptyList())

    @Test
    fun `a reading with no adapters says no GPU was found`() {
        assertTrue(GpuStatusText.noGpuFound(noGpu))
        assertEquals("GPU: none found", GpuStatusText.label(noGpu))
        val tip = GpuStatusText.tooltip(noGpu)
        assertTrue(tip, tip.contains("No GPU found"))
        assertTrue(tip, tip.contains("Basic Display"))
    }

    @Test
    fun `no reading at all is not reported as no GPU`() {
        // What the hub sends when a source stops: nothing is known.
        assertFalse(GpuStatusText.noGpuFound(SnapshotHub.NO_READING))
        assertEquals("GPU: n/a", GpuStatusText.label(SnapshotHub.NO_READING))
        assertFalse(GpuStatusText.tooltip(SnapshotHub.NO_READING).contains("No GPU found"))
    }

    @Test
    fun `an empty Linux or macOS poll is not reported as no GPU`() {
        // The fallback poller stamps its platform on every poll, also when
        // nvidia-smi is missing or failed, so an empty list proves nothing.
        for (platform in listOf("linux", "darwin")) {
            val snap = GpuSnapshot(ts = 1, platform = platform)
            assertFalse(platform, GpuStatusText.noGpuFound(snap))
            assertEquals("GPU: n/a", GpuStatusText.label(snap))
            assertFalse(GpuStatusText.tooltip(snap).contains("No GPU found"))
        }
    }

    @Test
    fun `a collector that could not read the adapters is not reported as no GPU`() {
        val snap = GpuSnapshot(ts = 1, platform = "windows", error = "could not read adapters")
        assertFalse(GpuStatusText.noGpuFound(snap))
        assertEquals("GPU: n/a (could not read adapters)", GpuStatusText.label(snap))
        assertTrue(GpuStatusText.tooltip(snap).contains("could not read"))
    }

    @Test
    fun `adapters are labelled iGPU and dGPU with utilisation and temperature`() {
        val snap = GpuSnapshot(
            ts = 1, platform = "windows",
            adapters = listOf(
                GpuAdapter(id = 0, name = "Intel iGPU", vendor = "intel", integrated = true, util = 12.4),
                GpuAdapter(id = 1, name = "NVIDIA dGPU", vendor = "nvidia", util = 34.0, tempC = 61.0),
            ),
        )
        assertFalse(GpuStatusText.noGpuFound(snap))
        assertEquals("iGPU 12% · dGPU 34% 61°", GpuStatusText.label(snap))
    }

    @Test
    fun `adapter names are sanitised in the tooltip`() {
        val snap = GpuSnapshot(platform = "windows", adapters = listOf(GpuAdapter(name = "<b>x</b>")))
        assertFalse(GpuStatusText.tooltip(snap).contains("<b>x"))
    }

    @Test
    fun `engine names are sanitised in the dashboard`() {
        // Engine names come from the GPU counters' instance names; the
        // dashboard puts them into an <html> label.
        val a = GpuAdapter(engines = mapOf("<img src=x>" to 50.0, "3d" to 10.0))
        val html = GpuStatusText.engines(a)
        assertFalse(html, html.contains("<img"))
        assertTrue(html, html.startsWith("<html>"))
        // The number is formatted for the user's locale.
        assertTrue(html, html.contains("3d: 10"))
    }

    @Test
    fun `no engines give no engine line`() {
        assertEquals("", GpuStatusText.engines(GpuAdapter()))
    }

    @Test
    fun `a sleeping NVIDIA GPU says so instead of showing sensor values`() {
        val snap = GpuSnapshot(
            ts = 1, platform = "windows",
            adapters = listOf(
                GpuAdapter(id = 0, name = "iGPU", vendor = "intel", integrated = true, util = 3.0),
                GpuAdapter(id = 1, name = "dGPU", vendor = "nvidia", util = 0.0, sensors = GpuAdapter.SENSORS_ASLEEP),
            ),
        )
        assertEquals("iGPU 3% · dGPU asleep", GpuStatusText.label(snap))
        val tip = GpuStatusText.tooltip(snap)
        assertTrue(tip, tip.contains("Asleep"))
        assertEquals(GpuStatusText.ASLEEP_DETAIL, GpuStatusText.sensorNote(snap.adapters[1]))
    }

    @Test
    fun `paused sensors are explained but the label keeps the load`() {
        val a = GpuAdapter(name = "dGPU", vendor = "nvidia", util = 0.0, sensors = GpuAdapter.SENSORS_PAUSED)
        val snap = GpuSnapshot(ts = 1, platform = "windows", adapters = listOf(a))
        assertEquals("dGPU 0%", GpuStatusText.label(snap))
        assertTrue(GpuStatusText.tooltip(snap).contains(GpuStatusText.PAUSED_DETAIL))
        assertEquals(GpuStatusText.PAUSED_DETAIL, GpuStatusText.sensorNote(a))
        assertEquals(null, GpuStatusText.sensorNote(GpuAdapter()))
    }

    @Test
    fun `paused sensors on a GPU whose load is not known do not say it is idle`() {
        // Without the GPU counters the sensor rule is fed no load, so the GPU
        // may be working while its sensors are paused.
        val a = GpuAdapter(name = "NVIDIA GPU", vendor = "nvidia", noLoad = true, sensors = GpuAdapter.SENSORS_PAUSED)
        val note = GpuStatusText.sensorNote(a)!!
        assertFalse(note, note.contains("Idle"))
        assertTrue(note, note.contains("not known"))
        val tip = GpuStatusText.tooltip(GpuSnapshot(platform = "windows", adapters = listOf(a)))
        assertFalse(tip, tip.contains("Idle"))
    }

    @Test
    fun `the dashboard card's notes are separated`() {
        val a = GpuAdapter(name = "NVIDIA GPU", vendor = "nvidia", noLoad = true, sensors = GpuAdapter.SENSORS_PAUSED, tempC = 50.0)
        val notes = GpuStatusText.cardNotes(a)
        assertTrue(notes, notes.contains(GpuStatusText.sensorNote(a)!! + "<br>" + GpuStatusText.NO_LOAD_DETAIL))
        assertEquals(GpuStatusText.NO_LOAD_DETAIL, GpuStatusText.cardNotes(a.copy(sensors = null)))
        assertEquals("", GpuStatusText.cardNotes(a.copy(sensors = null, noLoad = false)))
    }
}
