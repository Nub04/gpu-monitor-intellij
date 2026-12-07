package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * The long-running nvidia-smi next to the helper, driven with a bash script
 * standing in for nvidia-smi: it records its arguments and prints a row per
 * GPU every 200 ms, as `nvidia-smi --query-gpu=... -lms 200` does.
 */
class NvidiaSmiReaderTest {

    private val root: Path = Files.createDirectories(Path.of("build/tmp/nvidia-smi-reader-test")).toAbsolutePath()
    private lateinit var dir: File

    @Before
    fun setUp() {
        assumeFalse("bash stands in for nvidia-smi", System.getProperty("os.name").startsWith("Windows"))
        dir = Files.createTempDirectory(root, "t-").toFile()
    }

    private val rows = listOf(
        "0, NVIDIA GeForce RTX Laptop GPU, 3, 1, 320, 8188, 52, 7.60, 80.00, 180, 405, [N/A]",
        "1, NVIDIA RTX A2000, 0, 0, 10, 6138, 60, 5.10, 70.00, 210, 405, 30",
    )

    private fun script(body: String): String {
        val f = File(dir, "nvidia-smi")
        f.writeText("#!/bin/bash\nprintf '%s\\n' \"\$@\" > '${dir.absolutePath}/args'\n$body\n")
        f.setExecutable(true)
        return f.absolutePath
    }

    private fun looping() = script(
        "while true; do\n" + rows.joinToString("\n") { "  printf '%s\\n' '$it'" } + "\n  sleep 0.2\ndone",
    )

    private val pids: MutableList<Long> = Collections.synchronizedList(mutableListOf())

    private fun reader(exe: String?, clock: () -> Long = System::currentTimeMillis, backoff: NvidiaSmiBackoff = NvidiaSmiBackoff()) =
        NvidiaSmiReader(exe, dir, null, intervalMs = 200, backoff = backoff, onSpawn = { pids += it }, clock = clock)

    private fun waitUntil(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20)
        return cond()
    }

    private fun gone(pid: Long) = waitUntil(3000) { ProcessHandle.of(pid).map { !it.isAlive }.orElse(true) }

    @Test
    fun `one nvidia-smi loop runs, its rows come back in GPU order`() {
        val r = reader(looping())
        try {
            r.request()
            r.request()
            assertTrue(waitUntil { r.latest(5000).size == 2 })
            r.request()
            assertEquals("started once", 1, pids.size)
            val got = r.latest(5000)
            assertEquals(listOf("NVIDIA GeForce RTX Laptop GPU", "NVIDIA RTX A2000"), got.map { it.name })
            assertEquals(listOf(0, 1), got.map { it.id })
            assertEquals(52.0, got[0].tempC!!, 0.0)
            assertEquals(7.6, got[0].powerW!!, 0.0)
            assertEquals(null, got[0].fanPct)
            assertEquals(30.0, got[1].fanPct!!, 0.0)
            assertEquals(
                listOf("--query-gpu=${NvidiaSmiCsv.GPU_QUERY}", "--format=csv,noheader,nounits", "-lms", "200"),
                File(dir, "args").readLines(),
            )
        } finally {
            r.close()
        }
    }

    @Test
    fun `clear ends nvidia-smi and forgets its rows`() {
        val r = reader(looping())
        r.request()
        assertTrue(waitUntil { r.latest(5000).isNotEmpty() })
        r.clear()
        assertEquals(emptyList<GpuAdapter>(), r.latest(5000))
        assertTrue(gone(pids.single()))
        // The next request starts a fresh one.
        r.request()
        assertTrue(waitUntil { r.latest(5000).isNotEmpty() })
        assertEquals(2, pids.size)
        r.close()
        assertTrue(gone(pids[1]))
        r.request()
        assertEquals("nothing starts after close", 2, pids.size)
    }

    @Test
    fun `rows older than the given age are not returned`() {
        val now = AtomicLong(0)
        val r = reader(looping(), clock = { now.get() })
        try {
            r.request()
            assertTrue(waitUntil { r.latest(5000).isNotEmpty() })
            now.set(10_000)
            assertEquals(emptyList<GpuAdapter>(), r.latest(5000))
        } finally {
            r.close()
        }
    }

    @Test
    fun `a silent nvidia-smi is ended after the stall window and backed off`() {
        val now = AtomicLong(0)
        val r = reader(script("exec sleep 30"), clock = { now.get() })
        r.request()
        assertEquals(1, pids.size)
        now.set(200 * 3 + 5000 - 1)
        r.request()
        assertTrue("still running inside the window", ProcessHandle.of(pids[0]).map { it.isAlive }.orElse(false))
        now.set(200 * 3 + 5000)
        r.request()
        assertTrue(gone(pids[0]))
        r.request()
        assertEquals("not restarted during the back-off", 1, pids.size)
        now.set(200 * 3 + 5000 + NvidiaSmiBackoff.MIN_MS)
        r.request()
        assertEquals("restarted after it", 2, pids.size)
        r.close()
    }

    @Test
    fun `an nvidia-smi that exits starts the back-off`() {
        val r = reader(script("exit 1"), clock = { 0L })
        r.request()
        assertEquals(1, pids.size)
        assertTrue(gone(pids[0]))
        Thread.sleep(700)
        r.request()
        assertEquals(1, pids.size)
        r.close()
    }

    @Test
    fun `without nvidia-smi nothing is available or started`() {
        val r = reader(null)
        assertFalse(r.available)
        r.request()
        assertEquals(emptyList<Long>(), pids)
    }

    @Test
    fun `a request that may not start nvidia-smi starts none but keeps a running one`() {
        val r = reader(looping())
        try {
            r.request(mayStart = false)
            Thread.sleep(300)
            assertFalse(File(dir, "args").exists())
            assertNull(r.runningForMs())
            r.request()
            assertTrue(waitUntil { r.latest(5000).size == 2 })
            assertNotNull(r.runningForMs())
            r.request(mayStart = false)
            assertEquals(1, pids.size)
            assertTrue(r.latest(5000).isNotEmpty())
            r.clear()
            assertNull(r.runningForMs())
        } finally {
            r.close()
        }
    }
}
