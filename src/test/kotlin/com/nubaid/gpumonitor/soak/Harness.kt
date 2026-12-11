package com.nubaid.gpumonitor.soak

import com.nubaid.gpumonitor.GpuSnapshot
import com.nubaid.gpumonitor.GpuStatusText
import com.nubaid.gpumonitor.NvidiaSmiReader
import com.nubaid.gpumonitor.ScheduledTasks
import com.nubaid.gpumonitor.SharedCopy
import com.nubaid.gpumonitor.SnapshotHub
import com.nubaid.gpumonitor.safeText
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Simulated time for the helper, its NVIDIA gate, the nvidia-smi reader and
 * the poller's back-off: [SPEED] simulated milliseconds per real one, so the
 * gate's 30 s and 5-minute rules come round in a fraction of a second. It
 * stands still while the soak measures (forced GCs would otherwise look like
 * long gaps in nvidia-smi's output), and [advance] skips an idle gap.
 */
internal class SimClock {
    private val lock = Any()
    private var base = 0L
    private var since = System.nanoTime()
    private var running = true

    private fun nowLocked(): Long = if (running) base + (System.nanoTime() - since) * SPEED / 1_000_000 else base

    fun millis(): Long = synchronized(lock) { nowLocked() }

    fun freeze() = synchronized(lock) {
        base = nowLocked()
        since = System.nanoTime()
        running = false
    }

    fun resume() = synchronized(lock) {
        base = nowLocked()
        since = System.nanoTime()
        running = true
    }

    fun advance(ms: Long) = synchronized(lock) {
        base = nowLocked() + ms
        since = System.nanoTime()
    }

    companion object {
        /** A stand-in line comes about every 3.6 ms: about 1.8 s of simulated time, near the service's 2 s interval. */
        const val SPEED = 500L
    }
}

/** Listener registrations not yet undone, over every [Parent]. */
internal object Registrations {
    val live = AtomicInteger()
}

/**
 * Stands in for a Disposable that a listener is registered under (the
 * status-bar widget, or the dashboard's content) and for the Disposer's part
 * in addListener: [dispose] runs what was registered.
 */
internal class Parent {
    private val lock = Any()
    private var hooks: ArrayList<() -> Unit>? = ArrayList(2)

    fun tryRegister(hook: () -> Unit): Boolean {
        synchronized(lock) {
            val h = hooks ?: return false
            h += hook
        }
        Registrations.live.incrementAndGet()
        return true
    }

    fun dispose() {
        val h = synchronized(lock) { hooks.also { hooks = null } } ?: return
        for (f in h) {
            try {
                f()
            } catch (_: Exception) {
            }
            Registrations.live.decrementAndGet()
        }
    }
}

/**
 * What GpuStatusBarWidget does with the service: one listener, at most one
 * runnable on the event thread in flight, the newest snapshot wins, and the
 * label and tooltip text are made from it. [counter] counts the snapshots
 * it is given.
 */
internal class Widget(service: SoakService, private val edt: ExecutorService, private val counter: AtomicLong?) {
    val parent = Parent()

    @Volatile
    private var disposed = false
    private val pending = AtomicReference<GpuSnapshot?>(null)

    @Volatile
    var label = ""
        private set

    init {
        service.addListener(parent) { snap ->
            counter?.incrementAndGet()
            if (pending.getAndSet(snap) == null) {
                edt.execute {
                    if (disposed) return@execute
                    val latest = pending.getAndSet(null) ?: return@execute
                    label = GpuStatusText.label(latest)
                    GpuStatusText.tooltip(latest)
                }
            }
        }
    }

    fun dispose() {
        parent.dispose()
        disposed = true
        pending.set(null)
    }
}

/**
 * What GpuDashboardPanel does with the service: one listener that asks for
 * the process table only while the panel is on screen ([showing]), the same
 * coalescing as [Widget], and the panel's text helpers for every adapter and
 * process. Its Swing parts (cards, sparklines, table) are not built: they
 * need the IDE.
 */
internal class Dashboard(service: SoakService, private val edt: ExecutorService) {
    val parent = Parent()

    @Volatile
    var showing = false

    @Volatile
    private var disposed = false
    private val pending = AtomicReference<GpuSnapshot?>(null)

    @Volatile
    var rendered = 0L
        private set

    init {
        service.addListener(parent, wantsProcesses = { showing }) { snap ->
            if (pending.getAndSet(snap) == null) {
                edt.execute {
                    if (disposed) return@execute
                    pending.getAndSet(null)?.let(::render)
                }
            }
        }
    }

    private fun render(snap: GpuSnapshot) {
        GpuStatusText.noGpuFound(snap)
        for (a in snap.adapters) {
            safeText(a.name)
            GpuStatusText.sensorNote(a)
            GpuStatusText.engines(a)
        }
        for (p in snap.processes) safeText(p.name)
        rendered++
    }

    fun dispose() {
        parent.dispose()
        disposed = true
        pending.set(null)
    }
}

/** Private state of the plugin's classes, read by reflection. A read that fails ends the run. */
internal object Peek {
    private fun field(o: Any, name: String): Any? {
        var c: Class<*>? = o.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(o)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        throw IllegalStateException("no field '$name' in ${o.javaClass.name}: the soak is out of step with the plugin")
    }

    private fun <T> locked(o: Any, read: () -> T): T = synchronized(field(o, "lock")!!) { read() }

    fun listeners(h: SnapshotHub): Int = (field(h, "listeners") as List<*>).size

    fun live(t: ScheduledTasks): Int = locked(t) { (field(t, "live") as Map<*, *>).size }

    fun tasksOf(helper: Any): ScheduledTasks = field(helper, "tasks") as ScheduledTasks

    fun users(s: SharedCopy): Int = locked(s) { field(s, "users") as Int }

    fun hasCopy(s: SharedCopy): Boolean = locked(s) { field(s, "copy") != null }

    fun rows(r: NvidiaSmiReader): Int = locked(r) { (field(r, "rows") as Map<*, *>).size }
}

/** Counts the services' log lines by kind, the first that matches. Fixed kinds, so it does not grow with the run. */
internal class Events {
    val kinds = linkedMapOf(
        "helper chosen" to "GPU collector: gpumon.exe",
        "hand-over to the collector script" to "GPU collector: PowerShell",
        "collector restarted after an exit" to "retrying in",
        "collector given up" to "giving up",
        // Before "sensors paused", which its message also contains.
        "gate: 5-minute read, GPU held awake" to "sensors read for 5 minutes",
        "gate: paused, GPU idle" to "sensors paused",
        "gate: left off, GPU asleep" to "asleep; sensors left off",
        "gate: resumed, GPU working" to "sensors resumed",
        "nvidia-smi ended after going silent" to "gave no reading",
        "nvidia-smi exited" to "nvidia-smi exited",
        "helper limit fired late" to "limit fired",
        "DXGI listed no adapter" to "DXGI listed no adapter",
        "other" to "",
    )
    private val counts = kinds.keys.associateWith { AtomicLong() }
    private val last = AtomicReferenceArray<String>(32)
    private val n = AtomicLong()

    fun log(line: String) {
        val kind = kinds.entries.firstOrNull { (_, needle) -> needle.isNotEmpty() && line.contains(needle) }?.key ?: "other"
        counts.getValue(kind).incrementAndGet()
        last.set((n.getAndIncrement() % last.length()).toInt(), line)
    }

    fun snapshot(): Map<String, Long> = counts.mapValues { it.value.get() }

    fun recent(): List<String> = (0 until last.length()).mapNotNull { last.get(it) }
}

/** What the soak measures in its own JVM. */
internal class Probe(private val tempRoot: Path) {
    private val heapPools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
    private val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).first { it.name == "direct" }
    private val classes = ManagementFactory.getClassLoadingMXBean()
    private val threads = ManagementFactory.getThreadMXBean()
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.UnixOperatingSystemMXBean
    private val buf = arrayOfNulls<Thread>(8192)

    /** Several full collections, with time for references to be cleared in between. */
    fun gc() {
        repeat(3) {
            System.gc()
            Thread.sleep(25)
        }
        System.gc()
    }

    /**
     * The heap in use right after the last collection, from each heap pool's
     * figure at that collection, so that what running threads allocate
     * afterwards does not count.
     */
    fun heapKB(): Long = heapPools.sumOf { it.collectionUsage?.used ?: 0L } / 1024
    /** Direct buffers, outside the heap: the JDK caches one per thread that reads a file channel into a heap buffer. */
    fun directKB(): Long = direct.memoryUsed / 1024
    fun classes(): Long = classes.loadedClassCount.toLong()
    fun threads(): Long = threads.threadCount.toLong()
    fun openFds(): Long = os.openFileDescriptorCount

    fun gpuMonitorThreads(): Long = threadsNamed("GpuMonitor-")

    /** Live threads whose name starts with [prefix]. */
    fun threadsNamed(prefix: String): Long {
        var g = Thread.currentThread().threadGroup
        while (g.parent != null) g = g.parent
        synchronized(buf) {
            val n = g.enumerate(buf, true)
            var c = 0L
            for (i in 0 until n) {
                if (buf[i]!!.name.startsWith(prefix)) c++
                buf[i] = null
            }
            return c
        }
    }

    fun children(): Long = ProcessHandle.current().descendants().filter { it.isAlive }.count()

    fun privateFolders(): Long = Files.newDirectoryStream(tempRoot, "gpu-monitor-*").use { it.count().toLong() }
}
