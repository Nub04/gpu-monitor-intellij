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
}
