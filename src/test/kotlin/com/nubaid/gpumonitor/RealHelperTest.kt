package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The real gpumon.exe, bundled by the build (helpers/<rid>/gpumon.exe),
 * started through the plugin's own launch code: the private copy, the
 * SHA-256 check, the launch and the JSON mapping. Runs on Windows, and in
 * WSL through Windows interop. CI sets GPUMON_REQUIRE_HELPER_TEST=1 on its
 * Windows runners, where a missing helper is a failure instead of a skip.
 */
class RealHelperTest {

    private val isWindows = System.getProperty("os.name").startsWith("Windows")
    private val isWsl = !isWindows && File("/proc/sys/fs/binfmt_misc/WSLInterop").exists()
    private val required = System.getenv("GPUMON_REQUIRE_HELPER_TEST") == "1"

    @Test
    fun `the bundled helper starts through the plugin's launch code and gives a snapshot`() {
        if (!isWindows && !isWsl) {
            if (required) fail("GPUMON_REQUIRE_HELPER_TEST is set, but this is not Windows")
            assumeTrue("Windows only", false)
        }
        val rid = HelperRid.candidates(System.getProperty("os.arch")).firstOrNull {
            HelperHashes.forRid(it).isNotEmpty() && javaClass.getResource("/helpers/$it/gpumon.exe") != null
        }
        if (rid == null) {
            if (required) fail("GPUMON_REQUIRE_HELPER_TEST is set, but the build bundled no gpumon.exe for ${System.getProperty("os.arch")}")
            assumeTrue("no gpumon.exe bundled in this build", false)
        }
        rid!!
        val root = Files.createDirectories(Path.of("build/tmp/real-helper")).toAbsolutePath()
        val logged = Collections.synchronizedList(mutableListOf<String>())
        fun pluginThreads() = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("GpuMonitor") }.toSet()
        val before = pluginThreads()
        // Stands in for the IDE's shared scheduler; cancelled tasks leave its queue.
        val sched = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        val c = HelperCollector(
            bundle = HelperCollector.Bundle(rid, HelperHashes.forRid(rid)) { javaClass.getResourceAsStream("/helpers/$rid/gpumon.exe") },
            folderRoot = root,
            lockOptions = PrivateCopy.openOptions(),
            environment = ChildEnvironment::clean,
            intervalMs = 1000,
            firstLineTimeoutMs = 15_000,
            log = { logged += it },
            rows = 5,
            scheduler = sched,
        )
        val snaps = Collections.synchronizedList(mutableListOf<GpuSnapshot>())
        val run = c.start(publish = { snaps += it }, wantsProcesses = { true }, exited = {}, noSnapshot = {})
        assertNotNull("not started: ${c.unusable}", run)
        run!!
        // A failure in the checks is reported after cleanup, never hidden by it.
        val failure = runCatching {
            val end = System.currentTimeMillis() + 15_000
            while (snaps.isEmpty() && run.process.isAlive && System.currentTimeMillis() < end) Thread.sleep(50)
            assertTrue("no snapshot within 15 s (${c.unusable}; $logged)", snaps.isNotEmpty())
            val snap = snaps.first()
            assertEquals("windows", snap.platform)
            assertTrue(snap.ts > 0)
            for (a in snap.adapters) {
                assertTrue(a.name, a.luid!!.matches(Regex("[0-9a-f]+_[0-9a-f]+")))
                assertEquals("gpumon", a.source)
            }
            assertTrue(run.command.containsAll(listOf("--interval", "1000", "--rows", "5", "--processes")))
            if (isWindows) {
                // Held open since the check: it cannot be replaced while it runs.
                assertTrue("deleted while running", runCatching { Files.delete(Path.of(run.command[0])) }.isFailure)
                assertTrue("written while running", runCatching { Files.write(Path.of(run.command[0]), byteArrayOf(0)) }.isFailure)
            }
        }.exceptionOrNull()
        val t0 = System.nanoTime()
        run.close()
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        val dir = File(run.command[0]).parentFile
        c.dispose()
        val scheduled = sched.queue.size
        val end = System.currentTimeMillis() + 10_000
        while ((pluginThreads() - before).isNotEmpty() && System.currentTimeMillis() < end) Thread.sleep(50)
        val left = pluginThreads() - before
        sched.shutdownNow()
        failure?.let { throw it }
        assertEquals("tasks still scheduled after dispose", 0, scheduled)
        assertEquals("threads left after the run closed", emptySet<Thread>(), left)
        assertFalse(run.process.isAlive)
        assertEquals("exit code after stdin closed (took $ms ms)", 0, run.process.exitValue())
        assertTrue("took $ms ms to exit after stdin closed", ms < 2500)
        assertFalse("private folder left behind, holding ${dir.list()?.toList()}", dir.exists())
    }
}
