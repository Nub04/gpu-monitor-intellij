package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The helper's launch, run and fallback, driven with a bash script standing
 * in for gpumon.exe: it records its arguments, folder and stdin, prints
 * fixture lines and exits at end of stdin as gpumon does. RealHelperTest
 * runs the real program on Windows.
 */
class HelperCollectorTest {

    private val root: Path = Files.createDirectories(Path.of("build/tmp/helper-collector-test")).toAbsolutePath()
    private lateinit var marks: File
    private val lines = javaClass.getResourceAsStream("/gpumon/recorded-host-laptop.jsonl")!!.bufferedReader().readLines().filter { it.isNotBlank() }

    @Before
    fun setUp() {
        assumeFalse("bash stands in for gpumon.exe", System.getProperty("os.name").startsWith("Windows"))
        marks = Files.createTempDirectory(root, "marks-").toFile()
    }

    /**
     * Stands in for the IDE's shared scheduler and counts what is put on it.
     * Cancelled tasks leave its queue, so the queue holds what is still armed.
     * The limits in these tests are long; a test that needs one to fire runs
     * it itself.
     */
    private val scheduled = AtomicInteger()
    private val scheduler = object : ScheduledThreadPoolExecutor(1, { r -> Thread(r, "test-scheduler").apply { isDaemon = true } }) {
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            scheduled.incrementAndGet()
            return super.schedule(command, delay, unit)
        }
    }.apply { removeOnCancelPolicy = true }

    @After
    fun tearDown() {
        scheduler.shutdownNow()
    }

    /** Run the one armed limit now, as the scheduler would at its time. */
    private fun fireArmed() {
        val task = scheduler.queue.single()
        scheduler.remove(task)
        task.run()
    }

    /** A fake helper that prints [out] lines (all fixture lines by default), then [then]. */
    private fun fake(out: List<String> = lines, then: String = "loop", pre: String = ""): ByteArray {
        val m = marks.absolutePath
        val body = when (then) {
            // Reads commands until end of input, as gpumon does, then exits 0.
            // A plain blocking read: macOS's bash 3.2 returns 1, not more than
            // 128, when `read -t` times out, which looked like end of input.
            "loop" -> """
                while read -r cmd; do echo "${'$'}cmd" >> '$m/stdin'; done
                echo eof > '$m/eof'
                exit 0
            """.trimIndent()
            else -> then
        }
        val printed = out.joinToString("\n") { "printf '%s\\n' '" + it.replace("'", "'\\''") + "'" }
        return """
            |#!/bin/bash
            |printf '%s\n' "${'$'}@" > '$m/args'
            |pwd -P > '$m/cwd'
            |env > '$m/env'
            |$printed
            |$pre
            |$body
            |""".trimMargin().toByteArray()
    }

    private fun bundle(bytes: ByteArray, sha: String = PrivateCopy.sha256(bytes)) =
        HelperCollector.Bundle("win-x64", sha) { ByteArrayInputStream(bytes) }

    private val logged: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun collector(
        b: HelperCollector.Bundle?,
        firstLineTimeoutMs: Long = 10_000,
        readingLimitMs: Long = 10_000,
        nvidiaSmi: (onSpawn: (Long) -> Unit) -> NvidiaSmiReader? = { null },
    ) = HelperCollector(
        bundle = b,
        folderRoot = root,
        lockOptions = PrivateCopy.openOptions(),
        environment = ChildEnvironment::clean,
        intervalMs = 2000,
        firstLineTimeoutMs = firstLineTimeoutMs,
        readingLimitMs = readingLimitMs,
        log = { logged += it },
        nvidiaSmi = nvidiaSmi,
        scheduler = scheduler,
    )

    private class Sink {
        val snaps: MutableList<GpuSnapshot> = Collections.synchronizedList(mutableListOf())
        val exited = CountDownLatch(1)
        val exitedCalls = AtomicInteger()
        val noSnapshot = CountDownLatch(1)
        val wantsProcesses = AtomicBoolean(false)
        fun waitFor(n: Int, ms: Long = 10_000): Boolean {
            val end = System.currentTimeMillis() + ms
            while (snaps.size < n && System.currentTimeMillis() < end) Thread.sleep(20)
            return snaps.size >= n
        }
    }

    private fun HelperCollector.start(s: Sink) = start(
        publish = { s.snaps += it },
        wantsProcesses = { s.wantsProcesses.get() },
        exited = { s.exitedCalls.incrementAndGet(); s.exited.countDown() },
        noSnapshot = { s.noSnapshot.countDown() },
    )

    private fun waitForFile(f: File, ms: Long = 5000): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!f.exists() && System.currentTimeMillis() < end) Thread.sleep(20)
        return f.exists()
    }

    @Test
    fun `the helper runs from its private copy, by absolute path, in its own folder`() {
        val c = collector(bundle(fake()))
        val s = Sink()
        val run = c.start(s)!!
        try {
            assertTrue(s.waitFor(6))
            val dir = File(run.command[0]).parentFile
            assertTrue(File(run.command[0]).isAbsolute)
            assertEquals("gpumon.exe", File(run.command[0]).name)
            assertEquals(listOf("gpumon.exe"), dir.list()!!.toList())
            assertEquals(dir.canonicalPath, File(marks, "cwd").readText().trim())
            assertEquals(listOf("--interval", "2000", "--rows", "15", "--eco"), File(marks, "args").readLines())
            // The first, counter-free line is not shown.
            assertEquals(6, s.snaps.size)
            assertEquals(listOf("0_111d2", "0_116e4"), s.snaps[0].adapters.map { it.luid })
            assertNull(c.unusable)
        } finally {
            run.close()
            c.dispose()
        }
    }

    @Test
    fun `the helper starts with process detail when it is wanted`() {
        val c = collector(bundle(fake()))
        val s = Sink().apply { wantsProcesses.set(true) }
        val run = c.start(s)!!
        try {
            assertTrue(waitForFile(File(marks, "args")))
            assertTrue(File(marks, "args").readLines().contains("--processes"))
        } finally {
            run.close()
            c.dispose()
        }
    }

    @Test
    fun `stop closes stdin and the helper exits by itself`() {
        val c = collector(bundle(fake()))
        val s = Sink()
        val run = c.start(s)!!
        assertTrue(s.waitFor(1))
        val t0 = System.nanoTime()
        run.close()
        assertTrue("took ${(System.nanoTime() - t0) / 1_000_000} ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 2500)
        assertTrue(File(marks, "eof").exists())
        assertEquals(0, run.process.exitValue())
        // A deliberate stop is not an exit to recover from.
        assertEquals(0, s.exitedCalls.get())
        assertEquals(1L, s.noSnapshot.count)
        c.dispose()
    }

    @Test
    fun `process detail is switched over stdin without a restart`() {
        // The fixture lines, then two more after a pause, then commands are read.
        val more = listOf(lines[1], lines[3]).joinToString("\n") { "sleep 0.5; printf '%s\\n' '$it'" }
        val c = collector(bundle(fake(pre = more)))
        val s = Sink()
        val run = c.start(s)!!
        try {
            assertTrue(s.waitFor(1))
            s.wantsProcesses.set(true)
            assertTrue(waitForFile(File(marks, "stdin")))
            Thread.sleep(500)
            assertEquals(listOf("processes 1"), File(marks, "stdin").readLines().take(1))
        } finally {
            run.close()
            c.dispose()
        }
    }

    @Test
    fun `a helper that exits before its first snapshot is not used again this session`() {
        val c = collector(bundle(fake(out = listOf("not json"), then = "exit 3")))
        val s = Sink()
        assertNotNull(c.start(s))
        assertTrue(s.noSnapshot.await(5, TimeUnit.SECONDS))
        assertEquals(0, s.exitedCalls.get())
        assertTrue(c.unusable!!, c.unusable!!.contains("exited before its first counter reading (exit code 3)"))
        File(marks, "args").delete()
        assertNull(c.start(Sink()))
        Thread.sleep(200)
        assertFalse("not started again", File(marks, "args").exists())
        c.dispose()
    }

    @Test
    fun `a helper that prints nothing is ended by the first-line watchdog and not used again`() {
        val c = collector(bundle(fake(out = emptyList(), then = "exec sleep 30")), firstLineTimeoutMs = 500)
        val s = Sink()
        val run = c.start(s)!!
        assertTrue(s.noSnapshot.await(8, TimeUnit.SECONDS))
        assertFalse(run.process.isAlive)
        assertNotNull(c.unusable)
        c.dispose()
    }

    @Test
    fun `a helper that exits after its first counter reading is restarted like any collector`() {
        val c = collector(bundle(fake(then = "exit 1")))
        val s = Sink()
        c.start(s)!!
        assertTrue(s.exited.await(5, TimeUnit.SECONDS))
        assertEquals(1L, s.noSnapshot.count)
        assertNull(c.unusable)
        c.dispose()
    }

    @Test
    fun `a helper that exits after its counter-free first line gives way to PowerShell, not a restart`() {
        // As gpumon does on a machine where it cannot read GPU counters at all.
        val c = collector(bundle(fake(out = listOf(lines[0]), then = "exit 1")))
        val s = Sink()
        assertNotNull(c.start(s))
        assertTrue(s.noSnapshot.await(5, TimeUnit.SECONDS))
        assertEquals(0, s.exitedCalls.get())
        assertTrue(c.unusable!!, c.unusable!!.contains("exited before its first counter reading (exit code 1)"))
        assertNull(c.start(Sink()))
        c.dispose()
    }

    @Test
    fun `a helper stuck after its first line is ended at the counter-reading limit and gives way to PowerShell`() {
        // The IDE's limits. The test fires the counter-reading limit itself, so
        // a slow machine changes nothing but how long the first line takes.
        val c = collector(bundle(fake(out = listOf(lines[0]), then = "exec sleep 30")), firstLineTimeoutMs = 30_000, readingLimitMs = 30_000)
        val s = Sink()
        val run = c.start(s)!!
        // Armed twice: for the first line at the start, then for the first counter reading.
        assertTrue(waitUntil(20_000) { scheduled.get() == 2 })
        fireArmed()
        assertTrue(s.noSnapshot.await(20, TimeUnit.SECONDS))
        assertFalse(run.process.isAlive)
        assertEquals(0, s.exitedCalls.get())
        assertEquals("gpumon.exe sent no counter reading within 60 s and was ended", c.unusable)
        c.dispose()
    }

    private val noCounters = javaClass.getResourceAsStream("/gpumon/derived-no-counters.jsonl")!!.bufferedReader().readLines().filter { it.isNotBlank() }

    @Test
    fun `a helper that sends only counter-free lines is ended at the counter-reading limit and PowerShell takes over`() {
        // gpumon on a machine where its GPU counter query cannot be opened:
        // every line has source "dxgi", and it keeps running.
        val ps = FakePowerShell()
        val shown: MutableList<GpuSnapshot> = Collections.synchronizedList(mutableListOf())
        val c = collector(bundle(fake(out = noCounters, then = "exec sleep 30")), firstLineTimeoutMs = 30_000, readingLimitMs = 30_000)
        val w = WindowsCollector(c, ps::launch) { logged += it }
        val exits = AtomicInteger()
        val h = w.launch({ shown += it }, { false }, { exits.incrementAndGet() })!!
        try {
            // Every line read: the first is not shown, the two after it are.
            assertTrue(waitUntil(20_000) { shown.size == 2 })
            assertEquals("the counter-reading limit is still armed after counter-free lines", 1, scheduler.queue.size)
            assertEquals(2, scheduled.get())
            fireArmed()
            assertTrue(waitUntil(20_000) { ps.starts.get() == 1 })
            assertEquals(0, exits.get())
            assertEquals(
                "gpumon.exe sent snapshots but no GPU counter reading within 60 s and was ended: its GPU performance counters could not be read",
                c.unusable,
            )
            assertTrue(logged.toString(), logged.any { it.contains("PowerShell") && it.contains("GPU performance counters could not be read") })
        } finally {
            h.close()
            w.dispose()
        }
    }

    @Test
    fun `a helper that sends counter-free lines and then a counter reading within the limit is kept`() {
        val go = File(marks, "go")
        val counterLine = "printf '%s\\n' '" + lines[1].replace("'", "'\\''") + "'"
        val c = collector(
            bundle(fake(out = noCounters, pre = "while [ ! -f '${go.absolutePath}' ]; do sleep 0.05; done\n$counterLine")),
            firstLineTimeoutMs = 30_000,
            readingLimitMs = 30_000,
        )
        val s = Sink()
        val run = c.start(s)!!
        try {
            assertTrue(s.waitFor(2, 20_000))
            assertEquals("the counter-reading limit is still armed after counter-free lines", 1, scheduler.queue.size)
            assertTrue(go.createNewFile())
            assertTrue(s.waitFor(3, 20_000))
            assertTrue("still armed: ${scheduler.queue}", waitUntil(10_000) { scheduler.queue.isEmpty() })
            assertEquals(2, scheduled.get())
            assertTrue(run.process.isAlive)
            assertNull(c.unusable)
            assertEquals(1L, s.noSnapshot.count)
        } finally {
            run.close()
            c.dispose()
        }
    }

    @Test
    fun `a helper start removes both kinds of folder left by an earlier session, but not this session's`() {
        fun leftOver(prefix: String) = Files.createTempDirectory(root, prefix).also { Files.writeString(it.resolve("f"), "x") }
        val oldScript = leftOver("gpu-monitor-script-")
        val oldHelper = leftOver("gpu-monitor-helper-")
        val other = leftOver("gpu-monitor-other-")
        // This session's script copy, made before the helper starts.
        val live = PrivateCopy.create(root, "gpu-monitor-script-", "gpu-collector.ps1", ByteArrayInputStream(byteArrayOf(1)), PrivateCopy.sha256(byteArrayOf(1)), PrivateCopy.openOptions())
        val c = collector(bundle(fake()))
        val s = Sink()
        val run = c.start(s)!!
        try {
            assertFalse("script folder from an earlier session", Files.exists(oldScript))
            assertFalse("helper folder from an earlier session", Files.exists(oldHelper))
            assertTrue("not the plugin's", Files.exists(other))
            assertTrue("this session's script copy", Files.exists(live.file))
        } finally {
            run.close()
            c.dispose()
            live.delete()
            Files.delete(other.resolve("f"))
            Files.delete(other)
        }
    }

    @Test
    fun `a helper that prints its first counter reading is not ended by the limits`() {
        val c = collector(bundle(fake()), firstLineTimeoutMs = 30_000, readingLimitMs = 30_000)
        val s = Sink()
        val run = c.start(s)!!
        try {
            assertTrue(s.waitFor(1, 20_000))
            // Both limits were armed, and once the helper works none is left that could end it.
            assertTrue("still armed: ${scheduler.queue}", waitUntil(10_000) { scheduler.queue.isEmpty() })
            assertEquals(2, scheduled.get())
            assertTrue(run.process.isAlive)
            assertNull(c.unusable)
        } finally {
            run.close()
            c.dispose()
        }
    }

    @Test
    fun `messages for the helper sent before it is running are delivered, in order`() {
        // nvidia-smi can start, and ask for a guard, before the helper's process is known.
        val c = collector(bundle(fake()), nvidiaSmi = { onSpawn -> onSpawn(4242); onSpawn(4343); null })
        val s = Sink()
        val run = c.start(s)!!
        try {
            assertTrue(waitForFile(File(marks, "stdin")))
            Thread.sleep(300)
            assertEquals(listOf("guard 4242", "guard 4343"), File(marks, "stdin").readLines().take(2))
        } finally {
            run.close()
            c.dispose()
        }
    }

    @Test
    fun `a helper whose SHA-256 differs from the compiled-in value is never started`() {
        val c = collector(bundle(fake(), sha = "0".repeat(64)))
        assertNull(c.start(Sink()))
        assertTrue(c.unusable!!, c.unusable!!.contains("SHA-256"))
        Thread.sleep(200)
        assertFalse(File(marks, "args").exists())
        c.dispose()
    }

    @Test
    fun `a copy whose folder gained a file is refused at the next start`() {
        val c = collector(bundle(fake()))
        val s = Sink()
        val run = c.start(s)!!
        assertTrue(s.waitFor(1))
        run.close()
        val dir = File(run.command[0]).parentFile
        File(dir, "version.dll").writeText("x")
        assertNull(c.start(Sink()))
        assertTrue(c.unusable!!, c.unusable!!.contains("version.dll"))
        c.dispose()
        assertFalse(dir.exists())
    }

    @Test
    fun `without a helper for this CPU nothing is started`() {
        val c = collector(null)
        assertNull(c.start(Sink()))
        assertNotNull(c.unusable)
    }

    @Test
    fun `a helper that cannot be copied is not used`() {
        // The temp folder is a file, so no folder can be made in it.
        val notADir = Files.createTempFile(root, "file-", ".tmp")
        val c = HelperCollector(bundle(fake()), notADir.resolve("sub"), PrivateCopy.openOptions(), ChildEnvironment::clean, 2000, 10_000, { logged += it }, scheduler = scheduler)
        assertNull(c.start(Sink()))
        assertTrue(c.unusable!!, c.unusable!!.contains("could not be copied"))
        Files.delete(notADir)
    }

    @Test
    fun `runtime variables that load code into a process are not passed on`() {
        val env = mutableMapOf(
            "PATH" to "/usr/bin", "COR_PROFILER" to "x", "cor_enable_profiling" to "1", "COMPLUS_X" to "1",
            "CORECLR_PROFILER_PATH" to "x", "DOTNET_STARTUP_HOOKS" to "x", "APPDOMAIN_MANAGER_ASM" to "x",
            "MSBUILDEXTENSIONSPATH" to "x", "NUGET_PACKAGES" to "x", "TEMP" to "/t",
        )
        ChildEnvironment.clean(env)
        assertEquals(setOf("PATH", "TEMP"), env.keys)
    }

    @Test
    fun `the helper for the CPU`() {
        assertEquals(listOf("win-x64"), HelperRid.candidates("amd64"))
        assertEquals(listOf("win-x64"), HelperRid.candidates("x86_64"))
        // An arm64 IDE falls back to the x64 helper, which Windows runs emulated.
        assertEquals(listOf("win-arm64", "win-x64"), HelperRid.candidates("aarch64"))
        assertEquals(emptyList<String>(), HelperRid.candidates("x86"))
    }

    // ---- WindowsCollector: the helper first, PowerShell as fallback ----

    private class FakePowerShell(val result: Boolean = true) {
        val starts = AtomicInteger()
        val closed = AtomicInteger()
        var exited: ((Long) -> Unit)? = null
        fun launch(publish: (GpuSnapshot) -> Unit, exited: (Long) -> Unit): AutoCloseable? {
            starts.incrementAndGet()
            this.exited = exited
            return if (result) AutoCloseable { closed.incrementAndGet() } else null
        }
    }

    private fun waitUntil(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20)
        return cond()
    }

    @Test
    fun `when the helper exits before its first counter reading PowerShell starts in the same launch`() {
        val ps = FakePowerShell()
        val w = WindowsCollector(collector(bundle(fake(out = emptyList(), then = "exit 2"))), ps::launch) { logged += it }
        val exits = AtomicInteger()
        val h = w.launch({}, { false }, { exits.incrementAndGet() })!!
        assertTrue(waitUntil { ps.starts.get() == 1 })
        assertEquals(0, exits.get())
        h.close()
        assertEquals(1, ps.closed.get())
        assertTrue(logged.toString(), logged.any { it.contains("PowerShell") && it.contains("exited before its first counter reading") })
        // The next launch goes straight to PowerShell and logs nothing new.
        val n = logged.size
        w.launch({}, { false }, {})!!.close()
        assertEquals(2, ps.starts.get())
        assertEquals(n, logged.size)
    }

    private fun pluginThreads() = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("GpuMonitor") }.toSet()

    @Test
    fun `after dispose no limit of the plugin is scheduled and no thread it started is left`() {
        // As at plugin unload: disposed while the helper still waits for its
        // first counter reading, so a limit is armed; the IDE closes the
        // running collector afterwards, on a pooled thread.
        val before = pluginThreads()
        val ps = FakePowerShell()
        val w = WindowsCollector(collector(bundle(fake(out = listOf(lines[0])))), ps::launch) { logged += it }
        val h = w.launch({}, { false }, {})!!
        assertTrue(waitUntil(20_000) { scheduled.get() == 2 })
        assertEquals(1, scheduler.queue.size)
        w.dispose()
        assertTrue("still scheduled after dispose: ${scheduler.queue}", scheduler.queue.isEmpty())
        h.close()
        assertTrue("left: ${pluginThreads() - before}", waitUntil(10_000) { (pluginThreads() - before).isEmpty() })
        assertEquals(0, ps.starts.get())
        assertTrue(scheduler.queue.isEmpty())
    }

    private val dxgiFailed = javaClass.getResourceAsStream("/gpumon/derived-dxgi-failed.jsonl")!!.bufferedReader().readLines().filter { it.isNotBlank() }

    @Test
    fun `a helper whose DXGI lists no adapter is ended and marked unusable, though it already works`() {
        // The fake keeps running after its lines, so the collector has to end it.
        val c = collector(bundle(fake(out = dxgiFailed)))
        val s = Sink()
        val run = c.start(s)!!
        assertTrue(s.noSnapshot.await(8, TimeUnit.SECONDS))
        assertTrue(waitUntil { !run.process.isAlive })
        assertEquals(0, s.exitedCalls.get())
        assertEquals(emptyList<GpuSnapshot>(), s.snaps.toList())
        assertEquals(
            "gpumon.exe found no display adapter through DXGI and was ended; the PowerShell collector can still read them from WMI",
            c.unusable,
        )
        assertNull(c.start(Sink()))
        c.dispose()
    }

    @Test
    fun `when DXGI lists no adapter PowerShell starts once in the same launch and the helper is not tried again`() {
        val ps = FakePowerShell()
        val shown: MutableList<GpuSnapshot> = Collections.synchronizedList(mutableListOf())
        val w = WindowsCollector(collector(bundle(fake(out = dxgiFailed))), ps::launch) { logged += it }
        val exits = AtomicInteger()
        val h = w.launch({ shown += it }, { false }, { exits.incrementAndGet() })!!
        assertTrue(waitUntil { ps.starts.get() == 1 })
        Thread.sleep(300)
        assertEquals(1, ps.starts.get())
        assertEquals(0, exits.get())
        assertEquals("nothing from the helper is shown", emptyList<GpuSnapshot>(), shown.toList())
        assertTrue(logged.toString(), logged.any { it.contains("PowerShell") && it.contains("found no display adapter through DXGI") })
        h.close()
        w.launch({}, { false }, {})!!.close()
        assertEquals(2, ps.starts.get())
        w.dispose()
    }

    @Test
    fun `disposing during a start launches no PowerShell and leaves no copy behind`() {
        val inOpen = CountDownLatch(1)
        val go = CountDownLatch(1)
        val bytes = fake()
        val b = HelperCollector.Bundle("win-x64", PrivateCopy.sha256(bytes)) {
            inOpen.countDown()
            go.await(10, TimeUnit.SECONDS)
            ByteArrayInputStream(bytes)
        }
        val before = helperFolders()
        val ps = FakePowerShell()
        val w = WindowsCollector(collector(b), ps::launch) { logged += it }
        var h: AutoCloseable? = null
        val t = Thread { h = w.launch({}, { false }, {}) }
        t.start()
        assertTrue(inOpen.await(5, TimeUnit.SECONDS))
        w.dispose()
        go.countDown()
        t.join(10_000)
        assertNull(h)
        assertFalse("no fallback is logged", logged.any { it.contains("PowerShell") })
        assertEquals(0, ps.starts.get())
        assertFalse("not started", File(marks, "args").exists())
        assertEquals(emptySet<String>(), helperFolders() - before)
    }

    @Test
    fun `a helper that fails after dispose launches no PowerShell`() {
        val ps = FakePowerShell()
        val w = WindowsCollector(collector(bundle(fake(out = listOf(lines[0]), pre = "sleep 0.5", then = "exit 1"))), ps::launch) { logged += it }
        val exits = AtomicInteger()
        val h = w.launch({}, { false }, { exits.incrementAndGet() })!!
        w.dispose()
        Thread.sleep(1500)
        assertEquals(0, ps.starts.get())
        h.close()
    }

    private fun helperFolders(): Set<String> =
        Files.list(root).use { s -> s.map { it.fileName.toString() }.filter { it.startsWith(HelperCollector.PREFIX) }.toList().toSet() }

    @Test
    fun `the collector in use and why is logged`() {
        val ps = FakePowerShell()
        val c = collector(bundle(fake()))
        val w = WindowsCollector(c, ps::launch) { logged += it }
        val h = w.launch({}, { false }, {})!!
        h.close()
        assertEquals(0, ps.starts.get())
        assertTrue(logged.toString(), logged.any { it.contains("gpumon.exe") && it.contains("SHA-256") })
        c.dispose()
    }

    @Test
    fun `without a helper PowerShell runs and the reason is logged`() {
        val ps = FakePowerShell()
        val w = WindowsCollector(collector(null), ps::launch) { logged += it }
        assertNotNull(w.launch({}, { false }, {}))
        assertEquals(1, ps.starts.get())
        assertTrue(logged.toString(), logged.any { it.contains("PowerShell") && it.contains("no gpumon.exe") })
    }

    @Test
    fun `if PowerShell cannot start after the helper failed, the run counts as exited`() {
        val ps = FakePowerShell(result = false)
        val w = WindowsCollector(collector(bundle(fake(out = emptyList(), then = "exit 2"))), ps::launch) { logged += it }
        val exits = AtomicInteger()
        w.launch({}, { false }, { exits.incrementAndGet() })!!
        assertTrue(waitUntil { exits.get() == 1 })
    }

    @Test
    fun `a launch stopped while the helper is replaced leaves nothing running`() {
        val ps = FakePowerShell()
        val w = WindowsCollector(collector(bundle(fake(out = emptyList(), then = "exit 2"))), ps::launch) { logged += it }
        val h = w.launch({}, { false }, {})!!
        h.close()
        Thread.sleep(500)
        assertEquals(ps.starts.get(), ps.closed.get())
    }
}
