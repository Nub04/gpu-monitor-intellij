package com.nubaid.gpumonitor

import java.io.File
import java.util.TreeMap

/**
 * Decides, sample by sample, whether nvidia-smi may run next to the helper.
 *
 * Any NVML client, nvidia-smi included, wakes a sleeping NVIDIA GPU and keeps
 * it awake while it runs, and Windows then waits a while before it powers
 * the GPU down. gpumon reads each GPU's power state ("D0" awake, "D1" to
 * "D3" asleep) and its load without waking it. The rule: the plugin's own
 * reads must not be what keeps the GPU awake for long.
 *
 * - nvidia-smi is never started on a sample where an NVIDIA GPU reports a
 *   sleep state. It queries every NVIDIA GPU, so one asleep is enough.
 * - Sensors on: they pause when the GPU is found asleep, or after 30 s
 *   without work (load under 1 %), with or without a power state. The power
 *   state read in the first 10 s after nvidia-smi starts is not reliable, so
 *   a sleep state then neither pauses the sensors nor stops nvidia-smi.
 *   After that a sleep state stops nvidia-smi, also while the GPU works.
 * - Sensors paused: they resume when the GPU works. On AC power (or when the
 *   power source is not known) they also resume when the GPU has stayed
 *   awake for 5 minutes in a row while paused: another program holds it, so
 *   the pause gains nothing for now. Such a read lasts 5 minutes; then the
 *   30 s idle pause applies again, and the GPU is watched without reads to
 *   see whether it sleeps. On battery the sensors are read only while the
 *   GPU works.
 * - Without a power state (older Windows, some VMs, and two identical NVIDIA
 *   cards, which gpumon cannot tell apart) the sensors follow the load.
 *
 * So once another program that kept the GPU awake leaves, the plugin keeps
 * it awake for at most about 5 minutes plus the GPU's own sleep delay longer
 * than it would have stayed awake anyway. That is when the program leaves
 * less than one delay before the GPU has been awake for 5 minutes with the
 * sensors paused: the GPU is still awake, a 5-minute read starts, and after
 * it the GPU waits its delay again. The tests sweep the moment it leaves:
 * 306, 326 and 356 s longer for GPUs that sleep 10, 30 and 60 s after their
 * last reader. With nobody else using it, the plugin reads it for the first
 * 30 s only. This assumes Windows powers an idle GPU down within 5 minutes
 * of the last client leaving; a GPU that never sleeps (most desktops) is
 * read 5 minutes in every 10 while idle. If nvidia-smi's own polling shows
 * as 1 % load or more in the counters, the GPU counts as working and the
 * idle pause never applies.
 *
 * GPU Monitor for VS Code uses the same states, with these differences. After
 * a held-awake resume it turns the idle pause off for 30 minutes, and without
 * a power state it keeps the sensors on; both can let its own reads keep the
 * GPU awake. A sleep state does not stop its nvidia-smi while that delivers
 * readings or in the first 15 s after a start, and stops a silent one once it
 * has lasted 10 s; it counts the GPUs as asleep only when none reports D0;
 * and it starts nvidia-smi on a sample where the GPU works even if a sleep
 * state is reported. Here a sleep state is passed over only in the first
 * 10 s after a start, one GPU asleep is enough, and it never starts
 * nvidia-smi.
 *
 * Load always comes from the Windows counters through gpumon, which is
 * also how a return to work is noticed while paused; memory too, except
 * that the merge takes nvidia-smi's while it runs. Times are
 * monotonic milliseconds. Platform-free.
 */
internal class NvidiaGate {
    /** True while the sensors are on (not paused). */
    var reading = true
        private set

    /** Why the last change happened, for the log. */
    var lastChange: String? = null
        private set

    private var idleSince: Long? = null
    private var awakeSince: Long? = null
    private var pausedAt = 0L

    /** While a held-awake read lasts: the idle pause waits until then. */
    private var heldUntil: Long? = null

    /**
     * [powers] and [utils] hold one entry per NVIDIA GPU; [onBattery] is the
     * helper's power source, null when not known; [readerAgeMs] is how long
     * the running nvidia-smi has run, null when none runs. True when
     * nvidia-smi may be queried on this sample; on a sample with a sleep
     * state that means only that a running one is kept.
     */
    fun update(powers: List<String?>, utils: List<Double>, now: Long, onBattery: Boolean? = null, readerAgeMs: Long? = null): Boolean {
        val known = powers.isNotEmpty() && powers.all { it != null }
        val asleep = powers.any { it != null && it != "D0" }
        val awake = known && !asleep
        val busy = utils.any { it >= 1.0 }
        val battery = onBattery == true
        awakeSince = if (awake) awakeSince ?: now else null
        idleSince = if (busy) null else idleSince ?: now
        lastChange = null

        if (reading) {
            // The power state read in the first 10 s after nvidia-smi starts
            // is not reliable: a sleep state then does not stop it.
            val sleeping = asleep && !(readerAgeMs != null && readerAgeMs < START_GRACE_MS)
            val held = !battery && heldUntil?.let { now < it } == true
            val idle = !held && idleSince?.let { now - it >= IDLE_MS } == true
            if (!busy && (sleeping || idle)) {
                reading = false
                pausedAt = now
                heldUntil = null
                lastChange = when {
                    sleeping -> "NVIDIA GPU is asleep; sensors left off"
                    battery -> "NVIDIA GPU idle for 30 s on battery; sensors paused so it can sleep"
                    else -> "NVIDIA GPU idle for 30 s; sensors paused so it can sleep"
                }
                return false
            }
            return !sleeping
        }
        val heldAwake = !battery && awakeSince?.let { now - maxOf(it, pausedAt) >= HELD_AWAKE_MS } == true
        if (busy || heldAwake) {
            reading = true
            heldUntil = if (busy) null else now + HELD_READ_MS
            lastChange = if (busy) "NVIDIA GPU is working; sensors resumed"
            else "NVIDIA GPU has been awake for 5 minutes with the sensors paused; something else is using it, sensors read for 5 minutes"
            return !asleep
        }
        return false
    }

    companion object {
        const val IDLE_MS = 30_000L
        const val START_GRACE_MS = 10_000L
        const val HELD_AWAKE_MS = 300_000L
        const val HELD_READ_MS = 300_000L
    }
}

/** Where NVIDIA sensor rows come from: in the plugin, a long-running nvidia-smi. */
internal interface NvidiaSmiSource {
    /** False when nvidia-smi is not installed. */
    val available: Boolean

    /**
     * Called on every sample the gate allows: keep the readings coming. A
     * new nvidia-smi is started only when [mayStart].
     */
    fun request(mayStart: Boolean = true)

    /** How long the running nvidia-smi has run, by the source's clock; null when none runs. */
    fun runningForMs(): Long?

    /** Rows read within the last [maxAgeMs], in GPU index order. */
    fun latest(maxAgeMs: Long): List<GpuAdapter>

    /** The gate closed: stop reading and forget the last rows. */
    fun clear()
}

/** The gate, nvidia-smi and the merge, applied to each helper snapshot. Platform-free. */
internal class NvidiaSensors(
    private val smi: NvidiaSmiSource,
    private val intervalMs: Long,
    private val log: (String) -> Unit = {},
) {
    private val gate = NvidiaGate()

    /**
     * [adapters] as listed, with [powers] (gpumon's power state for each) in
     * the same order. Returns the adapters with NVIDIA sensor values merged in,
     * or marked asleep or paused.
     */
    fun apply(adapters: List<GpuAdapter>, powers: List<String?>, now: Long, onBattery: Boolean? = null): List<GpuAdapter> {
        val nv = adapters.indices.filter { adapters[it].vendor == "nvidia" }
        if (nv.isEmpty()) return adapters
        val nvPowers = nv.map { powers.getOrNull(it) }
        if (!smi.available) {
            // Nothing is queried; still say why there are no sensor values.
            return adapters.mapIndexed { i, a ->
                val p = powers.getOrNull(i)
                if (a.vendor == "nvidia" && p != null && p != "D0") a.copy(sensors = GpuAdapter.SENSORS_ASLEEP) else a
            }
        }
        val read = gate.update(nvPowers, nv.map { adapters[it].util }, now, onBattery, smi.runningForMs())
        gate.lastChange?.let(log)
        if (read) {
            // On a sample with a GPU reported asleep a running nvidia-smi may
            // be kept, just after its start, but none is started.
            smi.request(mayStart = nvPowers.none { it != null && it != "D0" })
            return NvidiaMerge.merge(adapters, smi.latest(intervalMs * 3 + 5000))
        }
        smi.clear()
        return adapters.mapIndexed { i, a ->
            if (a.vendor != "nvidia") return@mapIndexed a
            val p = powers.getOrNull(i)
            a.copy(sensors = if (p == null || p == "D0") GpuAdapter.SENSORS_PAUSED else GpuAdapter.SENSORS_ASLEEP)
        }
    }
}

/** nvidia-smi rows onto NVIDIA adapters, as the PowerShell collector merges them. */
internal object NvidiaMerge {
    private fun norm(s: String) = s.lowercase().replace(Regex("\\s+"), " ").trim()

    /**
     * Rows are matched by the same name first, then by one name containing
     * the other, then in order. Load is the busier of the two figures (the
     * counters and nvidia-smi sample different windows), or nvidia-smi's
     * alone when the counters gave none; memory is taken from nvidia-smi
     * when it has it.
     */
    fun merge(adapters: List<GpuAdapter>, rows: List<GpuAdapter>): List<GpuAdapter> {
        if (rows.isEmpty()) return adapters
        val nv = adapters.indices.filter { adapters[it].vendor == "nvidia" }
        val match = HashMap<Int, GpuAdapter>()
        val free = rows.toMutableList()
        val passes: List<(String, String) -> Boolean> = listOf(
            { a, r -> a == r },
            { a, r -> a.contains(r) || r.contains(a) },
            { _, _ -> true },
        )
        for (pass in passes) {
            for (i in nv) {
                if (i in match) continue
                val n = norm(adapters[i].name)
                val r = free.firstOrNull { pass(n, norm(it.name)) } ?: continue
                free.remove(r)
                match[i] = r
            }
        }
        return adapters.mapIndexed { i, a ->
            val r = match[i] ?: return@mapIndexed a
            a.copy(
                util = if (a.noLoad) r.util else maxOf(a.util, r.util),
                noLoad = false,
                memUtil = r.memUtil, tempC = r.tempC, powerW = r.powerW, powerLimitW = r.powerLimitW,
                coreClockMHz = r.coreClockMHz, memClockMHz = r.memClockMHz, fanPct = r.fanPct,
                memUsedMB = r.memUsedMB ?: a.memUsedMB,
                memTotalMB = r.memTotalMB ?: a.memTotalMB,
                source = "gpumon+nvidia-smi",
                sensors = null,
            )
        }
    }
}

/**
 * nvidia-smi as one long-running process that prints a row per GPU every
 * interval (`-lms`), started while the gate allows and stopped when it
 * closes. One process for the whole stretch costs far less CPU than one per
 * sample. Started by absolute path only (see [WindowsPaths]), in [directory].
 * A run that ends or goes quiet counts as a failure for [backoff].
 * [onSpawn] gets each new process ID, so the helper can end that nvidia-smi
 * if the IDE dies (gpumon's `guard` command). Platform-free.
 */
internal class NvidiaSmiReader(
    private val exe: String?,
    private val directory: File?,
    private val environment: ((MutableMap<String, String>) -> Unit)?,
    private val intervalMs: Long,
    private val backoff: NvidiaSmiBackoff,
    private val onSpawn: (Long) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = Monotonic::millis,
) : NvidiaSmiSource, AutoCloseable {

    override val available: Boolean get() = exe != null && !backoff.missing

    private val lock = Any()
    private var lp: LineProcess? = null
    private var startedAt = 0L
    private var lastLineAt = 0L
    private var closed = false
    private val rows = TreeMap<Int, Pair<Long, GpuAdapter>>()

    override fun request(mayStart: Boolean) {
        val now = clock()
        val stale: LineProcess?
        synchronized(lock) {
            val cur = lp
            if (closed) return
            if (cur == null) {
                if (mayStart && exe != null && backoff.mayRun(now)) startLocked(exe, now)
                return
            }
            if (now - maxOf(startedAt, lastLineAt) < intervalMs * 3 + 5000) return
            // Running but silent: a wedged driver. Ended and backed off.
            lp = null
            rows.clear()
            stale = cur
            backoff.record(CmdResult(null), now)
        }
        log("nvidia-smi gave no reading for ${(intervalMs * 3 + 5000) / 1000} s; ended it")
        stale?.stop(500)
    }

    private fun startLocked(exe: String, now: Long) {
        var me: LineProcess? = null
        val p = try {
            LineProcess(
                listOf(exe, "--query-gpu=${NvidiaSmiCsv.GPU_QUERY}", "--format=csv,noheader,nounits", "-lms", intervalMs.toString()),
                "GpuMonitor-nvidia-smi",
                onLine = { line -> onLine(me, line) },
                onExit = { lived -> exited(me, lived) },
                directory = directory,
                environment = environment,
            )
        } catch (e: Exception) {
            backoff.record(CmdResult(null), now)
            log("nvidia-smi could not be started: $e")
            return
        }
        me = p
        lp = p
        startedAt = now
        lastLineAt = 0L
        runCatching { onSpawn(p.process.pid()) }
    }

    private fun onLine(from: LineProcess?, line: String) {
        val index = line.substringBefore(',').trim().toIntOrNull() ?: return
        val row = NvidiaSmiCsv.parseGpus(line).firstOrNull() ?: return
        synchronized(lock) {
            // A line read before startLocked stored the process is still ours.
            if (from != null && from !== lp) return
            val now = clock()
            lastLineAt = now
            rows[index] = now to row.copy(id = index)
            backoff.record(CmdResult(line), now)
        }
    }

    private fun exited(from: LineProcess?, livedMs: Long) {
        synchronized(lock) {
            // As in onLine: null only while startLocked, which holds the lock, runs.
            if (from != null && from !== lp) return
            lp = null
            rows.clear()
            backoff.record(CmdResult(null), clock())
        }
        log("nvidia-smi exited after ${livedMs / 1000} s")
    }

    override fun runningForMs(): Long? = synchronized(lock) { if (lp == null) null else clock() - startedAt }

    override fun latest(maxAgeMs: Long): List<GpuAdapter> {
        val now = clock()
        synchronized(lock) {
            return rows.values.filter { now - it.first <= maxAgeMs }.map { it.second }
        }
    }

    override fun clear() {
        val p: LineProcess?
        synchronized(lock) {
            p = lp
            lp = null
            rows.clear()
        }
        p?.stop(500)
    }

    override fun close() {
        synchronized(lock) { closed = true }
        clear()
    }
}
