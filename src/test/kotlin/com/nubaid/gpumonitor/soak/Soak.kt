package com.nubaid.gpumonitor.soak

import com.google.gson.Gson
import com.nubaid.gpumonitor.Monotonic
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/*
 * The simulated-day soak: `./gradlew soak`, or `./gradlew soak --args="--runs 5"`
 * for the median of five runs. Not a test; `test` does not run it. Linux
 * only (bash stand-ins, /proc).
 *
 * Each run is three fresh JVMs: the heap right after activation, after the
 * first use and after everything is closed, once for the helper path and
 * once for the poller path; then the day. The day runs a Windows IDE (the
 * helper, with the collector script as fallback) and a Linux IDE (the
 * poller) side by side, each with SoakService, in rounds: projects opened
 * and closed, the dashboard shown and hidden, every project closed so the
 * collector stops when idle and starts again, the plugin unloaded and loaded
 * again every 10 rounds with the helper failing in a different way each
 * time, and the NVIDIA gate pausing and resuming over hours of simulated
 * time. After each round it forces GC and records every measure in [M].
 *
 * Options: --runs N, --rounds N (ordinary use, 200), --idle-rounds N (100),
 * --plant-leak (a self-check: a listener holding 16 KB is added every round
 * and never removed, so the soak must fail). Diagnostics, not for the
 * reported numbers: --reload-every N (10), and the environment variables
 * SOAK_HISTO (class histograms after unload and over the idle pass; they
 * change the heap figures), SOAK_SERIES (the heap in every round) and
 * SOAK_JVM_ARGS (more options for the runs' JVMs).
 */

private const val RESULT = "@soak-result "
private const val MAIN = "com.nubaid.gpumonitor.soak.SoakKt"

fun main(args: Array<String>) {
    val o = Options.parse(args)
    val code = when (o.part) {
        null -> Driver(o).run()
        "day" -> Day(o).run()
        "first-use" -> FirstUse(o).run()
        else -> error("unknown part ${o.part}")
    }
    exitProcess(code)
}

internal class Options(
    val dir: Path,
    val part: String?,
    val platform: Platform,
    val runs: Int,
    val rounds: Int,
    val idleRounds: Int,
    val reloadEvery: Int,
    val plantLeak: Boolean,
) {
    /** The arguments a child JVM gets for [part]. */
    fun childArgs(part: String, platform: Platform? = null): List<String> = buildList {
        add("--dir"); add(dir.toString())
        add("--part"); add(part)
        if (platform != null) { add("--platform"); add(platform.name.lowercase()) }
        add("--rounds"); add(rounds.toString())
        add("--idle-rounds"); add(idleRounds.toString())
        add("--reload-every"); add(reloadEvery.toString())
        if (plantLeak) add("--plant-leak")
    }

    companion object {
        fun parse(args: Array<String>): Options {
            var dir = Path.of("build/tmp/soak")
            var part: String? = null
            var platform = Platform.WINDOWS
            var runs = 1
            var rounds = 200
            var idleRounds = 100
            var reloadEvery = 10
            var plantLeak = false
            var i = 0
            fun next(): String = args.getOrNull(++i) ?: error("${args[i - 1]} needs a value")
            while (i < args.size) {
                when (args[i]) {
                    "--dir" -> dir = Path.of(next())
                    "--part" -> part = next()
                    "--platform" -> platform = Platform.valueOf(next().uppercase())
                    "--runs" -> runs = next().toInt()
                    "--rounds" -> rounds = next().toInt()
                    "--idle-rounds" -> idleRounds = next().toInt()
                    // Plugin unload and load every N rounds (a diagnostic; the reported runs use 10).
                    "--reload-every" -> reloadEvery = next().toInt()
                    // Self-check: a listener registered every round and never removed.
                    "--plant-leak" -> plantLeak = true
                    else -> error("unknown argument ${args[i]}")
                }
                i++
            }
            // Fewer rounds make the slopes too uncertain for the thresholds.
            require(runs >= 1 && rounds >= 100 && idleRounds >= 20 && reloadEvery >= 2) {
                "--runs 1 or more, --rounds 100 or more, --idle-rounds 20 or more, --reload-every 2 or more"
            }
            return Options(dir.toAbsolutePath(), part, platform, runs, rounds, idleRounds, reloadEvery, plantLeak)
        }
    }
}

/**
 * The measures, each with the slope per round above which it counts as
 * growing: [live] in the ordinary pass, which measures while the collectors
 * run (how many processes, pipes and threads are up at that moment varies),
 * [rest] in the idle pass, which measures with everything stopped.
 */
internal enum class M(val label: String, val live: Double, val rest: Double = live) {
    HEAP("heap used after GC (KB)", 1.0),
    DIRECT("direct buffer memory (KB)", 1.0),
    // The JDK makes a method-handle class now and then (a few in 100 rounds);
    // a class made per snapshot or per start would be 1 or more per round.
    CLASSES("loaded classes", 0.1),
    THREADS("threads, without the JDK's process reapers", COUNT_LIVE, COUNT_REST),
    REAPERS("JDK process reaper threads (not judged)", Double.POSITIVE_INFINITY),
    GPU_THREADS("GpuMonitor-* threads", COUNT_LIVE, COUNT_REST),
    QUEUE("tasks on the IDE's scheduler", COUNT_LIVE, COUNT_REST),
    LIVE("futures in ScheduledTasks", COUNT_LIVE, COUNT_REST),
    FDS("open file descriptors", FDS_LIVE, COUNT_REST),
    CHILDREN("child processes", COUNT_LIVE, COUNT_REST),
    LISTENERS("listeners on the services", COUNT_LIVE, COUNT_REST),
    REGISTRATIONS("listener registrations not undone", COUNT_LIVE, COUNT_REST),
    FOLDERS("private folders", COUNT_LIVE, COUNT_REST),
    COPY_USERS("runs using a private copy", COUNT_LIVE, COUNT_REST),
    SMI_ROWS("rows in nvidia-smi's per-GPU table", COUNT_LIVE, COUNT_REST),
    RETAINED("unloaded services not yet collected", COUNT_LIVE, COUNT_REST),
    ;

    fun threshold(idle: Boolean): Double = if (idle) rest else live
}

/** One more every 20 rounds while the collectors run; every 50 at rest. */
private const val COUNT_LIVE = 0.05
private const val COUNT_REST = 0.02

/** Open files and pipes while the collectors run: 3 to 4 per running program, sampled at a moment that varies. */
private const val FDS_LIVE = 0.1

/** What must be gone once an unloaded service has finished closing. */
internal enum class Left(val label: String) {
    GPU_THREADS("GpuMonitor-* threads"),
    QUEUE("tasks on the IDE's scheduler"),
    LIVE("futures in ScheduledTasks"),
    CHILDREN("child processes"),
    FOLDERS("private folders"),
    LISTENERS("listeners"),
    COPY_USERS("runs using a private copy"),
    POOL("tasks on the IDE's pool"),
}

internal data class Stat(val key: String, val first: Double, val median: Double, val last: Double, val slope: Double, val max: Double)

internal data class PassResult(
    val name: String,
    val idle: Boolean,
    val rounds: Int,
    val stats: List<Stat>,
    val loads: Int,
    val leftover: Map<String, Long>,
    val settleMsMax: Long,
    val slowRounds: Int,
    val idleStopFailures: Int,
)

internal data class DayResult(
    val jvm: String,
    val passes: List<PassResult>,
    val helperSnapshots: Long,
    val pollerSnapshots: Long,
    val events: Map<String, Long>,
    val retainedAtEnd: Long,
    val finalLeftover: Map<String, Long>,
    val seconds: Double,
)

internal data class FirstUseResult(
    val platform: String,
    val heapKB: List<Long>,
    val directKB: List<Long>,
    val classes: List<Long>,
    val threads: List<Long>,
)

internal object Stats {
    fun median(v: DoubleArray): Double {
        if (v.isEmpty()) return Double.NaN
        val s = v.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    /** Least squares slope of [v] against its index, over the second half. */
    fun slope(v: DoubleArray): Double {
        val from = v.size / 2
        val n = v.size - from
        var sx = 0.0; var sy = 0.0
        for (i in from until v.size) { sx += i; sy += v[i] }
        val mx = sx / n; val my = sy / n
        var num = 0.0; var den = 0.0
        for (i in from until v.size) { num += (i - mx) * (v[i] - my); den += (i - mx) * (i - mx) }
        return if (den == 0.0) 0.0 else num / den
    }

    fun stat(m: M, v: LongArray): Stat {
        val d = DoubleArray(v.size) { v[it].toDouble() }
        return Stat(m.name, d.first(), median(d), d.last(), slope(d), d.max())
    }

    fun verdict(m: M, slope: Double, idle: Boolean): String = when {
        m.threshold(idle).isInfinite() -> "not judged"
        slope > m.threshold(idle) -> String.format(Locale.ROOT, "GROWS by %.3f per round (threshold %s)", slope, num(m.threshold(idle)))
        else -> "flat"
    }

    fun num(d: Double): String =
        if (d == Math.rint(d) && Math.abs(d) < 1e12) String.format(Locale.ROOT, "%d", d.toLong()) else String.format(Locale.ROOT, "%.3f", d)
}

private fun daemonThreads(name: String): ThreadFactory {
    val n = AtomicInteger()
    return ThreadFactory { r -> Thread(r, "$name-${n.incrementAndGet()}").apply { isDaemon = true } }
}

private fun waitUntil(ms: Long, cond: () -> Boolean): Boolean {
    val end = System.nanoTime() + ms * 1_000_000
    while (true) {
        if (cond()) return true
        if (System.nanoTime() > end) return false
        Thread.sleep(5)
    }
}

private fun jvmLine(): String =
    "JVM ${System.getProperty("java.runtime.version")} (${System.getProperty("java.vm.name")}), " +
        "${System.getProperty("os.name")} ${System.getProperty("os.arch")}, " +
        "${Runtime.getRuntime().availableProcessors()} CPUs, max heap ${Runtime.getRuntime().maxMemory() / 1048576} MB, " +
        java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().joinToString("+") { it.name }

/** The IDE's executors, the stand-ins, the clock and the probe, for one JVM. */
internal class Rig(dir: Path, helperStart: String) {
    val root: Path = Files.createDirectories(dir.resolve("run-${ProcessHandle.current().pid()}"))
    val events = Events()
    val standIns = StandIns(Files.createDirectories(root.resolve("stand-ins")), helperStart)
    val scheduler = ScheduledThreadPoolExecutor(4, daemonThreads("soak-scheduler")).apply {
        removeOnCancelPolicy = true
        prestartAllCoreThreads()
    }
    val pool = ThreadPoolExecutor(8, 8, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), daemonThreads("soak-pool")).apply {
        prestartAllCoreThreads()
    }
    val edt: ExecutorService = Executors.newSingleThreadExecutor(daemonThreads("soak-edt")).also { it.submit {}.get() }
    val env = SoakEnv(scheduler, pool, Files.createDirectories(root.resolve("ide-temp")), standIns, events::log)
    val clock = SimClock()
    val probe = Probe(env.tempRoot)

    fun leftovers(old: List<SoakService>): LongArray {
        val v = LongArray(Left.entries.size)
        v[Left.GPU_THREADS.ordinal] = probe.gpuMonitorThreads()
        v[Left.QUEUE.ordinal] = scheduler.queue.size.toLong()
        v[Left.LIVE.ordinal] = old.sumOf { liveFutures(it) }.toLong()
        v[Left.CHILDREN.ordinal] = probe.children()
        v[Left.FOLDERS.ordinal] = probe.privateFolders()
        v[Left.LISTENERS.ordinal] = old.sumOf { Peek.listeners(it.hub) }.toLong()
        v[Left.COPY_USERS.ordinal] = old.sumOf { Peek.users(it.helperCopy) + Peek.users(it.script) }.toLong()
        v[Left.POOL.ordinal] = (pool.activeCount + pool.queue.size).toLong()
        return v
    }

    /**
     * Uses the JDK the way an IDE has long done before the plugin starts: a
     * program started and read, SHA-256, private folders and file channels.
     * Their one-time cost is then not counted as the plugin's.
     */
    fun warmJdk() {
        val p = ProcessBuilder("/bin/sh", "-c", "echo warm").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        p.inputStream.bufferedReader(Charsets.UTF_8).useLines { it.count() }
        p.waitFor()
        p.outputStream.close()
        java.security.MessageDigest.getInstance("SHA-256").digest(ByteArray(64))
        val d = Files.createTempDirectory(root, "warm-")
        Files.setPosixFilePermissions(d, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        Files.getFileAttributeView(d, java.nio.file.attribute.AclFileAttributeView::class.java)
        Files.getPosixFilePermissions(d)
        val f = d.resolve("f")
        Files.newOutputStream(f, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { it.write(1) }
        Files.newByteChannel(f, setOf(java.nio.file.StandardOpenOption.READ)).use { it.read(java.nio.ByteBuffer.allocate(64 * 1024)) }
        Files.list(d).use { it.count() }
        Files.newDirectoryStream(d, "f*").use { it.count() }
        Files.walk(d).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
    }

    fun liveFutures(s: SoakService): Int =
        Peek.live(s.pollTasks) + (if (s.helperLazy.isInitialized()) Peek.live(Peek.tasksOf(s.helperLazy.value)) else 0)

    fun close() {
        scheduler.shutdownNow()
        pool.shutdownNow()
        edt.shutdownNow()
        root.toFile().deleteRecursively()
    }
}

// ---------------------------------------------------------------- the day

internal class Day(private val o: Options) {
    private val rig = Rig(o.dir, "random")
    private val probe = rig.probe
    private val clock = rig.clock

    private inner class Ide(val platform: Platform) {
        var current: SoakService? = null
        val service: SoakService get() = current!!
        val projects = ArrayList<Project>(4)

        /** Snapshots delivered to the first project's widget: every snapshot the service published. */
        val snapshots = AtomicLong()

        fun load(mode: HelperMode) {
            val windows = platform == Platform.WINDOWS
            current = SoakService(
                rig.env, platform,
                bundle = if (windows) rig.standIns.bundle(mode) else null,
                pollerSmi = if (!windows && mode == HelperMode.MISSING) null else rig.standIns.nvidiaSmi.toString(),
                // A stalled helper is ended at a limit that runs on real time; on
                // simulated time that limit would look late and wait once more.
                clock = if (windows && mode == HelperMode.STALL) Monotonic::millis else clock::millis,
            )
        }

        fun open(): Project = Project(service, if (projects.isEmpty()) snapshots else null).also { projects += it }

        fun closeAll() {
            for (p in projects) p.close()
            projects.clear()
        }
    }

    private inner class Project(private val service: SoakService, counter: AtomicLong?) {
        val widget = Widget(service, rig.edt, counter)
        var dashboard: Dashboard? = null

        /** Shown or hidden; the dashboard's content is made the first time it is shown, as a tool window's is. */
        fun show(on: Boolean) {
            if (on && dashboard == null) dashboard = Dashboard(service, rig.edt)
            dashboard?.showing = on
        }

        fun close() {
            dashboard?.dispose()
            dashboard = null
            widget.dispose()
        }
    }

    private val ides = listOf(Ide(Platform.WINDOWS), Ide(Platform.LINUX))
    private val modes = listOf(
        HelperMode.OK, HelperMode.CRASH, HelperMode.EXIT_EARLY, HelperMode.OK, HelperMode.STALL,
        HelperMode.NO_DXGI, HelperMode.OK, HelperMode.BAD_HASH, HelperMode.MISSING,
    )
    private var loads = 0
    private val unloaded = arrayOfNulls<WeakReference<SoakService>>(2 * (o.rounds + o.idleRounds) / o.reloadEvery + 64)
    private var unloadedN = 0
    private val leaked = ArrayList<Parent>(o.rounds + o.idleRounds + 64)
    private val leakedBlobs = ArrayList<ByteArray>(o.rounds + o.idleRounds + 64)

    private fun load() {
        val mode = modes[loads++ % modes.size]
        for (ide in ides) ide.load(mode)
    }

    private class Unload(val settleMs: Long, val left: LongArray)

    /**
     * Plugin unload and load: on alternate unloads the projects' widgets and
     * dashboards go first, or the service does. Waits until everything the
     * old services ran has ended before the new ones start, since a new
     * helper copy removes the old folders it finds.
     */
    private fun reload(): Unload {
        val parentsFirst = loads % 2 == 0
        val open = ides.map { it.projects.size }
        val old = ides.map { it.service }
        for (ide in ides) {
            if (parentsFirst) ide.closeAll()
            ide.service.dispose()
            if (!parentsFirst) ide.closeAll()
        }
        val t0 = System.nanoTime()
        waitUntil(SETTLE_MS) { rig.leftovers(old).all { it == 0L } }
        val settle = (System.nanoTime() - t0) / 1_000_000
        val left = rig.leftovers(old)
        for (s in old) unloaded[unloadedN++] = WeakReference(s)
        load()
        for ((i, ide) in ides.withIndex()) repeat(open[i]) { ide.open() }
        return Unload(settle, left)
    }

    /** Every project closed: the collectors stop after the idle delay. False if they did not. */
    private fun closeAllAndWaitIdle(): Boolean {
        for (ide in ides) ide.closeAll()
        return waitUntil(SETTLE_MS) {
            ides.none { it.service.supervisor.isActive } && probe.children() == 0L && probe.gpuMonitorThreads() == 0L
        }
    }

    private fun waitQuota(n: Long): Boolean {
        val start = LongArray(ides.size) { ides[it].snapshots.get() }
        return waitUntil(QUOTA_WAIT_MS) { ides.indices.all { ides[it].snapshots.get() - start[it] >= n } }
    }

    private var histoMid: Map<String, LongArray>? = null

    private fun plantLeak() {
        // A widget that is never disposed, holding 16 KB.
        val p = Parent()
        val blob = ByteArray(16 * 1024)
        leaked += p
        leakedBlobs += blob
        ides[0].service.addListener(p) { blob[0] = 1 }
    }

    private fun measure(v: Array<LongArray>, r: Int) {
        probe.gc()
        v[M.HEAP.ordinal][r] = probe.heapKB()
        v[M.DIRECT.ordinal][r] = probe.directKB()
        v[M.CLASSES.ordinal][r] = probe.classes()
        val reapers = probe.threadsNamed("process reaper")
        v[M.THREADS.ordinal][r] = probe.threads() - reapers
        v[M.REAPERS.ordinal][r] = reapers
        v[M.GPU_THREADS.ordinal][r] = probe.gpuMonitorThreads()
        v[M.QUEUE.ordinal][r] = rig.scheduler.queue.size.toLong()
        v[M.LIVE.ordinal][r] = ides.sumOf { rig.liveFutures(it.service) }.toLong()
        v[M.FDS.ordinal][r] = probe.openFds()
        v[M.CHILDREN.ordinal][r] = probe.children()
        v[M.LISTENERS.ordinal][r] = ides.sumOf { Peek.listeners(it.service.hub) }.toLong()
        v[M.REGISTRATIONS.ordinal][r] = Registrations.live.get().toLong()
        v[M.FOLDERS.ordinal][r] = probe.privateFolders()
        v[M.COPY_USERS.ordinal][r] = ides.sumOf { Peek.users(it.service.helperCopy) + Peek.users(it.service.script) }.toLong()
        v[M.SMI_ROWS.ordinal][r] = ides.sumOf { ide -> ide.service.lastReader.get()?.let { Peek.rows(it) } ?: 0 }.toLong()
        v[M.RETAINED.ordinal][r] = (0 until unloadedN).count { unloaded[it]!!.get() != null }.toLong()
    }

    /** One pass of [rounds] rounds; [idle]: every round ends with every project closed and an idle gap. */
    private fun pass(name: String, rounds: Int, idle: Boolean): PassResult {
        val v = Array(M.entries.size) { LongArray(rounds) }
        var loadsHere = 0
        var settleMax = 0L
        val leftMax = LongArray(Left.entries.size)
        var slow = 0
        var idleFailures = 0
        for (r in 0 until rounds) {
            if (r > 0 && r % o.reloadEvery == 0) {
                val u = reload()
                loadsHere++
                settleMax = maxOf(settleMax, u.settleMs)
                for (i in leftMax.indices) leftMax[i] = maxOf(leftMax[i], u.left[i])
            }
            if (!idle) {
                if (r % 10 == 5 && !closeAllAndWaitIdle()) idleFailures++
                for (ide in ides) {
                    if (ide.projects.isEmpty()) ide.open()
                    val second = (r / 4) % 2 == 1
                    if (second && ide.projects.size < 2) ide.open()
                    if (!second && ide.projects.size > 1) ide.projects.removeAt(1).close()
                    ide.projects[0].show(r % 3 == 0)
                    ide.projects.getOrNull(1)?.show(r % 5 == 0)
                }
                if (o.plantLeak) plantLeak()
                clock.resume()
                if (!waitQuota(QUOTA)) slow++
                clock.freeze()
            } else {
                for (ide in ides) ide.open().show(r % 2 == 0)
                if (o.plantLeak) plantLeak()
                clock.resume()
                if (!waitQuota(QUOTA_IDLE_PASS)) slow++
                if (!closeAllAndWaitIdle()) idleFailures++
                clock.advance(GAP_MS)
                clock.freeze()
            }
            measure(v, r)
            if (Histo.on && idle && r == rounds / 2) histoMid = Histo.take()
        }
        histoMid?.let { Histo.printDiff("over the second half of pass '$name'", it, Histo.take()) }
        // SOAK_SERIES (a diagnostic): the heap after GC in every round.
        if (System.getenv("SOAK_SERIES") != null) println("series '$name' heap KB: " + v[M.HEAP.ordinal].joinToString(" "))
        histoMid = null
        val stats = M.entries.map { Stats.stat(it, v[it.ordinal]) }
        return PassResult(name, idle, rounds, stats, loadsHere, Left.entries.associate { it.label to leftMax[it.ordinal] }, settleMax, slow, idleFailures)
    }

    /** Every helper mode once, with dashboards and an idle stop, so that no code is first used in the measured passes. */
    private fun warmUp() {
        repeat(modes.size) {
            for (ide in ides) ide.open().show(true)
            clock.resume()
            waitQuota(QUOTA)
            for (ide in ides) ide.projects[0].show(false)
            waitQuota(QUOTA)
            closeAllAndWaitIdle()
            clock.advance(GAP_MS)
            for (ide in ides) ide.open()
            waitQuota(QUOTA)
            reload()
        }
        for (ide in ides) ide.closeAll()
        clock.freeze()
    }

    fun run(): Int {
        val t0 = System.nanoTime()
        rig.warmJdk()
        load()
        warmUp()
        val passes = listOf(
            pass("ordinary use", o.rounds, idle = false),
            pass("idle gaps", o.idleRounds, idle = true),
        )
        val finalLeft = unloadForGood()
        val snapshots = ides.map { it.snapshots.get() }
        val helperSnapshots = snapshots[0]
        val pollerSnapshots = snapshots[1]
        val events = rig.events.snapshot()
        probe.gc()
        val retained = forgetServicesAndCount()
        val result = DayResult(
            jvm = jvmLine(),
            passes = passes,
            helperSnapshots = helperSnapshots,
            pollerSnapshots = pollerSnapshots,
            events = events,
            retainedAtEnd = retained,
            finalLeftover = Left.entries.associate { it.label to finalLeft[it.ordinal] },
            seconds = (System.nanoTime() - t0) / 1e9,
        )
        Report.day(result, o.plantLeak)
        if (Report.dayFails(result).isNotEmpty()) {
            println("Last log lines:")
            rig.events.recent().forEach { println("  $it") }
        }
        println(RESULT + Gson().toJson(result))
        rig.close()
        return if (Report.dayFails(result).isEmpty()) 0 else 1
    }

    /** Unload for good; what is left once everything had time to end. */
    private fun unloadForGood(): LongArray {
        for (ide in ides) ide.closeAll()
        val old = ides.map { it.service }
        old.forEach { it.dispose() }
        waitUntil(SETTLE_MS) { rig.leftovers(old).all { it == 0L } }
        for (s in old) unloaded[unloadedN++] = WeakReference(s)
        return rig.leftovers(old)
    }

    /** Unloaded services still reachable once the harness has let go of the last ones (and of a planted leak). */
    private fun forgetServicesAndCount(): Long {
        for (ide in ides) {
            ide.projects.clear()
            ide.current = null
        }
        leaked.clear()
        leakedBlobs.clear()
        probe.gc()
        return (0 until unloadedN).count { unloaded[it]!!.get() != null }.toLong()
    }

    companion object {
        const val QUOTA = 80L
        const val QUOTA_IDLE_PASS = 60L
        const val QUOTA_WAIT_MS = 20_000L
        const val SETTLE_MS = 10_000L

        /** Simulated time skipped while every project is closed. */
        const val GAP_MS = 20 * 60_000L
    }
}

// ---------------------------------------------------------------- first use

/**
 * The heap after GC, loaded classes and threads, as differences from the
 * harness alone: right after activation (the service made), after the
 * first use (a widget and a shown dashboard, [SNAPSHOTS] snapshots, about a
 * minute of the service's samples), after every project is closed and the
 * collector has stopped when idle, and after the plugin is unloaded.
 */
internal class FirstUse(private val o: Options) {
    private val rig = Rig(o.dir, "0")
    private val probe = rig.probe

    private fun stage(): LongArray {
        probe.gc()
        return longArrayOf(probe.heapKB(), probe.directKB(), probe.classes(), probe.threads())
    }

    /** Everything that holds the service, in its own frame, so nothing in [run] keeps it. */
    private fun use(stages: MutableList<LongArray>): WeakReference<SoakService> {
        val windows = o.platform == Platform.WINDOWS
        val service = SoakService(
            rig.env, o.platform,
            bundle = if (windows) rig.standIns.bundle(HelperMode.OK) else null,
            pollerSmi = rig.standIns.nvidiaSmi.toString(),
            clock = rig.clock::millis,
        )
        stages += stage()
        val counter = AtomicLong()
        val widget = Widget(service, rig.edt, counter)
        val dashboard = Dashboard(service, rig.edt).apply { showing = true }
        check(waitUntil(30_000) { counter.get() >= SNAPSHOTS }) { "no first use: ${counter.get()} snapshots" }
        rig.clock.freeze()
        stages += stage()
        rig.clock.resume()
        dashboard.dispose()
        widget.dispose()
        check(waitUntil(10_000) { !service.supervisor.isActive && probe.children() == 0L && probe.gpuMonitorThreads() == 0L }) { "no idle stop" }
        stages += stage()
        service.dispose()
        check(waitUntil(10_000) { rig.leftovers(listOf(service)).all { it == 0L } }) { "not closed after unload" }
        return WeakReference(service)
    }

    fun run(): Int {
        // The harness's own classes and objects first, and what an IDE has
        // long done before the plugin starts, so that they are in the baseline.
        for (c in listOf(Widget::class, Dashboard::class, Parent::class, SoakService::class, Peek::class)) Class.forName(c.java.name)
        rig.leftovers(emptyList())
        rig.warmJdk()
        val histo = Histo.on
        if (histo) histogram()
        repeat(2) { stage() }
        val stages = mutableListOf(stage())
        val before = if (histo) histogram() else emptyMap()
        val threadsBefore = if (histo) threadNames() else emptyMap()
        val ref = use(stages)
        stages += stage()
        if (histo) {
            val now = threadNames()
            println("Threads after unload that were not there before: " +
                (now.keys + threadsBefore.keys).associateWith { (now[it] ?: 0) - (threadsBefore[it] ?: 0) }.filterValues { it != 0 })
        }
        if (histo) printHistogramDiff(before, histogram())
        check(ref.get() == null) { "the unloaded service was not collected" }
        val r = FirstUseResult(o.platform.name.lowercase(), stages.map { it[0] }, stages.map { it[1] }, stages.map { it[2] }, stages.map { it[3] })
        if (histo) {
            // What the IDE's own threads hold (the JDK's per-thread caches): end them and look again.
            rig.scheduler.shutdownNow(); rig.pool.shutdownNow(); rig.edt.shutdownNow()
            rig.scheduler.awaitTermination(5, TimeUnit.SECONDS); rig.pool.awaitTermination(5, TimeUnit.SECONDS); rig.edt.awaitTermination(5, TimeUnit.SECONDS)
            val s = stage()
            println("After the IDE's threads end too: heap ${s[0] - stages[0][0]} KB, direct ${s[1] - stages[0][1]} KB over the harness alone")
            printHistogramDiff(before, histogram())
        }
        Report.firstUse(listOf(r))
        println(RESULT + Gson().toJson(r))
        rig.close()
        return 0
    }

    private fun histogram() = Histo.take()

    /** Live threads by name, without the numbers the JDK and the pools add. */
    private fun threadNames(): Map<String, Int> =
        Thread.getAllStackTraces().keys.groupingBy { it.name.replace(Regex("[-#]?\\d+$"), "") }.eachCount()

    private fun printHistogramDiff(before: Map<String, LongArray>, after: Map<String, LongArray>) =
        Histo.printDiff("after unload", before, after)

    companion object {
        const val SNAPSHOTS = 30L
        val STAGES = listOf("harness alone", "after activation", "after first use", "after closing, idle stop done", "after unload")
    }
}

/**
 * SOAK_HISTO (a diagnostic, not for the reported numbers): the JVM's class
 * histogram, which collects first, as instances and bytes per class.
 */
internal object Histo {
    val on = System.getenv("SOAK_HISTO") != null
    private val ours = listOf("com.nubaid.", "com.google.gson.", "kotlin.")

    fun take(): Map<String, LongArray> {
        val server = java.lang.management.ManagementFactory.getPlatformMBeanServer()
        val name = javax.management.ObjectName("com.sun.management:type=DiagnosticCommand")
        val text = server.invoke(name, "gcClassHistogram", arrayOf<Any>(arrayOf<String>()), arrayOf("[Ljava.lang.String;")) as String
        val row = Regex("""^\s*\d+:\s+(\d+)\s+(\d+)\s+(\S+)""")
        return text.lineSequence().mapNotNull { row.find(it) }
            .associate { it.groupValues[3] to longArrayOf(it.groupValues[1].toLong(), it.groupValues[2].toLong()) }
    }

    /** What the heap holds at [after] that it did not at [before]: the largest rows, every row of the plugin's, gson's and Kotlin's classes, and totals. */
    fun printDiff(title: String, before: Map<String, LongArray>, after: Map<String, LongArray>) {
        val diff = (before.keys + after.keys).associateWith { k ->
            val a = after[k] ?: longArrayOf(0, 0)
            val b = before[k] ?: longArrayOf(0, 0)
            longArrayOf(a[0] - b[0], a[1] - b[1])
        }.filterValues { it[0] != 0L || it[1] != 0L }
        fun row(k: String, v: LongArray) = println(String.format(Locale.ROOT, "  %+8d instances %+9d bytes  %s", v[0], v[1], k))
        println("Heap differences $title, by class (largest 25):")
        diff.entries.sortedByDescending { it.value[1] }.take(25).forEach { row(it.key, it.value) }
        val mine = diff.filterKeys { k -> ours.any { k.startsWith(it) || k.startsWith("[L$it") } }
        println("  rows for the plugin's, gson's and Kotlin's classes:")
        mine.entries.sortedByDescending { it.value[1] }.forEach { row(it.key, it.value) }
        println("  total ${diff.values.sumOf { it[1] }} bytes, of which ${mine.values.sumOf { it[1] }} in the plugin's, gson's and Kotlin's classes")
    }
}

// ---------------------------------------------------------------- driver

internal class Driver(private val o: Options) {
    private val gson = Gson()

    private fun child(args: List<String>, onResult: (String) -> Unit): Int {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val tmp = Files.createDirectories(o.dir.resolve("jvm-tmp"))
        // SOAK_JVM_ARGS: more options for the runs' JVMs, for example -Xlog:class+load.
        val extra = System.getenv("SOAK_JVM_ARGS")?.split(' ')?.filter { it.isNotBlank() } ?: emptyList()
        val cmd = listOf(java, "-XX:+UseSerialGC", "-Xms64m", "-Xmx256m", "-Djava.awt.headless=true", "-Djava.io.tmpdir=$tmp") +
            extra + listOf("-cp", System.getProperty("java.class.path"), MAIN) + args
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        p.outputStream.close()
        p.inputStream.bufferedReader().forEachLine { line ->
            if (line.startsWith(RESULT)) onResult(line.removePrefix(RESULT)) else println(line)
        }
        return p.waitFor()
    }

    fun run(): Int {
        Files.createDirectories(o.dir)
        println("GPU Monitor soak: ${o.runs} run(s); ${o.rounds} rounds of ordinary use, then ${o.idleRounds} rounds with idle gaps")
        val days = ArrayList<DayResult>()
        val uses = ArrayList<FirstUseResult>()
        var failed = false
        for (i in 1..o.runs) {
            println()
            println("==================== run $i of ${o.runs}")
            for (p in Platform.entries) {
                val code = child(o.childArgs("first-use", p)) { uses += gson.fromJson(it, FirstUseResult::class.java) }
                if (code != 0) { println("first-use ($p) exited with $code"); failed = true }
            }
            val code = child(o.childArgs("day")) { days += gson.fromJson(it, DayResult::class.java) }
            if (code !in 0..1) { println("day exited with $code"); failed = true }
            if (o.runs == 1 && code != 0) failed = true
        }
        if (days.size != o.runs) failed = true
        if (o.runs > 1 && days.isNotEmpty()) {
            println()
            println("==================== median of ${days.size} runs")
            val median = Report.medianDay(days)
            Report.day(median, o.plantLeak)
            Report.slopes(days)
            Report.firstUse(Report.medianFirstUse(uses))
            val fails = Report.dayFails(median) + days.flatMap { d -> Report.leftoverFails(d) }.distinct()
            if (fails.isNotEmpty()) failed = true
        }
        println()
        println(if (failed) "SOAK: FAILED" else "SOAK: passed")
        return if (failed) 1 else 0
    }
}

// ---------------------------------------------------------------- report

internal object Report {
    private fun f(d: Double): String = Stats.num(d)

    fun day(d: DayResult, plantLeak: Boolean) {
        println(d.jvm)
        if (plantLeak) println("PLANTED LEAK: a listener registered every round and never removed (self-check of the script)")
        println(
            "Snapshots delivered: ${d.helperSnapshots} through the helper path (or the collector script after a hand-over), " +
                "${d.pollerSnapshots} through the poller; ${String.format(Locale.ROOT, "%.0f", d.seconds)} s"
        )
        println("Events:")
        for ((k, v) in d.events) println(String.format(Locale.ROOT, "  %-40s %8d", k, v))
        for (p in d.passes) {
            println()
            println("Pass '${p.name}': ${p.rounds} rounds, ${p.loads} unloads and loads, ${p.slowRounds} rounds short of their snapshots, ${p.idleStopFailures} idle stops not done in time")
            println(String.format(Locale.ROOT, "  %-46s %10s %10s %10s %10s %12s  %s", "measure", "first", "median", "last", "max", "slope/round", "verdict"))
            for (s in p.stats) {
                val m = M.valueOf(s.key)
                println(
                    String.format(
                        Locale.ROOT, "  %-46s %10s %10s %10s %10s %12s  %s",
                        m.label, f(s.first), f(s.median), f(s.last), f(s.max), String.format(Locale.ROOT, "%.4f", s.slope), Stats.verdict(m, s.slope, p.idle),
                    )
                )
            }
            println("  after each unload (worst of ${p.loads}, waited up to ${p.settleMsMax} ms): " + p.leftover.entries.joinToString(", ") { "${it.key} ${it.value}" })
        }
        println()
        println("After the last unload: " + d.finalLeftover.entries.joinToString(", ") { "${it.key} ${it.value}" } + "; unloaded services not collected: ${d.retainedAtEnd}")
        val fails = dayFails(d)
        println(if (fails.isEmpty()) "Verdict: nothing grows, nothing is left after unload." else "Verdict: " + fails.joinToString("; "))
    }

    fun leftoverFails(d: DayResult): List<String> =
        d.passes.flatMap { p -> p.leftover.filterValues { it > 0 }.map { "${p.name}: ${it.key} left after unload (${it.value})" } } +
            d.finalLeftover.filterValues { it > 0 }.map { "${it.key} left after the last unload (${it.value})" } +
            (if (d.retainedAtEnd > 0) listOf("${d.retainedAtEnd} unloaded services not collected") else emptyList())

    fun dayFails(d: DayResult): List<String> =
        d.passes.flatMap { p ->
            p.stats.filter { s -> s.slope > M.valueOf(s.key).threshold(p.idle) }.map { "${p.name}: ${M.valueOf(it.key).label} grows" } +
                (if (p.idleStopFailures > 0) listOf("${p.name}: ${p.idleStopFailures} idle stops not done within ${Day.SETTLE_MS / 1000} s") else emptyList())
        } + leftoverFails(d)

    /** Each run's slope per measure, and the threshold, so the noise between runs can be seen. */
    fun slopes(ds: List<DayResult>) {
        for ((pi, p) in ds[0].passes.withIndex()) {
            println()
            println("Slope per round in each run, pass '${p.name}':")
            for ((si, s) in p.stats.withIndex()) {
                val m = M.valueOf(s.key)
                val each = ds.joinToString(" ") { String.format(Locale.ROOT, "%8.4f", it.passes[pi].stats[si].slope) }
                println(String.format(Locale.ROOT, "  %-46s %s   threshold %s", m.label, each, f(m.threshold(p.idle))))
            }
        }
    }

    fun firstUse(rs: List<FirstUseResult>) {
        for (r in rs) {
            println()
            println("Heap after GC, ${r.platform} path (differences from the harness alone):")
            println(String.format(Locale.ROOT, "  %-32s %10s %10s %10s %8s", "stage", "heap KB", "direct KB", "classes", "threads"))
            for ((i, name) in FirstUse.STAGES.withIndex()) {
                val dh = r.heapKB[i] - r.heapKB[0]
                val dd = r.directKB[i] - r.directKB[0]
                val dc = r.classes[i] - r.classes[0]
                val dt = r.threads[i] - r.threads[0]
                if (i == 0) println(String.format(Locale.ROOT, "  %-32s %10d %10d %10d %8d", name, r.heapKB[0], r.directKB[0], r.classes[0], r.threads[0]))
                else println(String.format(Locale.ROOT, "  %-32s %+10d %+10d %+10d %+8d", name, dh, dd, dc, dt))
            }
        }
    }

    private fun med(xs: List<Double>): Double = Stats.median(xs.toDoubleArray())
    private fun medL(xs: List<Long>): Long = Math.round(med(xs.map { it.toDouble() }))

    fun medianDay(ds: List<DayResult>): DayResult {
        val passes = ds[0].passes.indices.map { pi ->
            val ps = ds.map { it.passes[pi] }
            PassResult(
                name = ps[0].name,
                idle = ps[0].idle,
                rounds = ps[0].rounds,
                stats = ps[0].stats.indices.map { si ->
                    val ss = ps.map { it.stats[si] }
                    Stat(ss[0].key, med(ss.map { it.first }), med(ss.map { it.median }), med(ss.map { it.last }), med(ss.map { it.slope }), ss.maxOf { it.max })
                },
                loads = ps[0].loads,
                leftover = ps[0].leftover.keys.associateWith { k -> ps.maxOf { it.leftover.getValue(k) } },
                settleMsMax = ps.maxOf { it.settleMsMax },
                slowRounds = medL(ps.map { it.slowRounds.toLong() }).toInt(),
                idleStopFailures = ps.maxOf { it.idleStopFailures },
            )
        }
        return DayResult(
            jvm = ds[0].jvm,
            passes = passes,
            helperSnapshots = medL(ds.map { it.helperSnapshots }),
            pollerSnapshots = medL(ds.map { it.pollerSnapshots }),
            events = ds[0].events.keys.associateWith { k -> medL(ds.map { it.events.getValue(k) }) },
            retainedAtEnd = ds.maxOf { it.retainedAtEnd },
            finalLeftover = ds[0].finalLeftover.keys.associateWith { k -> ds.maxOf { it.finalLeftover.getValue(k) } },
            seconds = med(ds.map { it.seconds }),
        )
    }

    fun medianFirstUse(rs: List<FirstUseResult>): List<FirstUseResult> =
        rs.groupBy { it.platform }.map { (platform, xs) ->
            // Medians of the differences, with the median baseline as the first row.
            val n = xs[0].heapKB.size
            fun col(sel: (FirstUseResult) -> List<Long>): List<Long> {
                val base = medL(xs.map { sel(it)[0] })
                return List(n) { i -> if (i == 0) base else base + medL(xs.map { sel(it)[i] - sel(it)[0] }) }
            }
            FirstUseResult(platform, col { it.heapKB }, col { it.directKB }, col { it.classes }, col { it.threads })
        }
}
