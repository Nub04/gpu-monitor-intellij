package com.nubaid.gpumonitor.soak

import com.nubaid.gpumonitor.ChildEnvironment
import com.nubaid.gpumonitor.CmdResult
import com.nubaid.gpumonitor.GpuAdapter
import com.nubaid.gpumonitor.GpuProcessInfo
import com.nubaid.gpumonitor.GpuSnapshot
import com.nubaid.gpumonitor.HelperCollector
import com.nubaid.gpumonitor.LineProcess
import com.nubaid.gpumonitor.NvidiaSmiBackoff
import com.nubaid.gpumonitor.NvidiaSmiCsv
import com.nubaid.gpumonitor.NvidiaSmiReader
import com.nubaid.gpumonitor.PrivateCopy
import com.nubaid.gpumonitor.ScheduledTasks
import com.nubaid.gpumonitor.SharedCopy
import com.nubaid.gpumonitor.SnapshotHub
import com.nubaid.gpumonitor.SnapshotParser
import com.nubaid.gpumonitor.SourceSupervisor
import com.nubaid.gpumonitor.WindowsCollector
import com.nubaid.gpumonitor.runCmd
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** What the soak's services share, as an IDE's services share the IDE's. */
internal class SoakEnv(
    /** Stands in for AppExecutorUtil.getAppScheduledExecutorService(), which also drops a cancelled task from its queue. */
    val scheduler: ScheduledThreadPoolExecutor,
    /** Stands in for AppExecutorUtil.getAppExecutorService(). */
    val pool: ExecutorService,
    /** Stands in for PathManager.getTempPath(): where the private copies go. */
    val tempRoot: Path,
    val standIns: StandIns,
    val log: (String) -> Unit,
)

/** The service's timings, shortened so that a day fits in minutes. Real milliseconds unless they say otherwise. */
internal object Timings {
    /** The service's INTERVAL_MS, unchanged; with [SimClock.SPEED] a stand-in line comes about every 1.8 s of simulated time. */
    const val INTERVAL_MS = 2000L

    /** The service: 30 s, and readingLimitMs 30 s. */
    const val HELPER_FIRST_LINE_TIMEOUT_MS = 1500L
    const val HELPER_READING_LIMIT_MS = 1500L

    /** The service: 60 s. */
    const val COLLECTOR_FIRST_LINE_TIMEOUT_MS = 3000L

    /** The service: INTERVAL_MS. A poll still takes as long as its nvidia-smi stand-in. */
    const val POLL_MS = 1L

    /** SourceSupervisor's defaults: 60 s, 5 minutes, 5 s doubling to 5 minutes. */
    const val IDLE_STOP_MS = 40L
    const val HEALTHY_RUN_MS = 500L
    fun restartDelayMs(attempt: Int): Long = minOf(20L shl (attempt - 1).coerceIn(0, 16), 200L)

    const val EXEC_TIMEOUT_MS = 8_000L
}

internal enum class Platform { WINDOWS, LINUX }

/**
 * GpuMonitorService's wiring, copied, for the soak. The service itself
 * cannot run here: its Linux poller starts nvidia-smi from fixed paths (a
 * real one exists under WSL), its Windows branch needs Windows, and it takes
 * the IDE's executors and temp folder from the platform. So this class
 * builds the same parts in the same way, and every part it builds is the
 * plugin's own code. The differences, all at the edges:
 * - the programs are bash stand-ins ([StandIns]); "PowerShell" is /bin/bash
 *   running the collector stand-in from its private copy;
 * - the IDE's scheduler, pool and temp folder are the ones in [SoakEnv];
 * - the timings are those in [Timings];
 * - the helper, its NVIDIA gate and the nvidia-smi reader run on [clock],
 *   simulated time, and the poller's nvidia-smi back-off too (the service
 *   uses the wall clock there);
 * - the poller reads no sysfs or ioreg, only the nvidia-smi stand-in;
 * - listeners register on a [Parent] instead of the platform's Disposer.
 * Keep it in step with GpuMonitorService.
 */
internal class SoakService(
    private val env: SoakEnv,
    private val platform: Platform,
    /** The bundled helper, null when none is bundled for this CPU. */
    private val bundle: HelperCollector.Bundle?,
    /** The poller's nvidia-smi, null when there is none at the fixed paths. */
    private val pollerSmi: String?,
    private val clock: () -> Long,
) {
    val hub = SnapshotHub()

    /** Set first in [dispose]: nothing starts afterwards. */
    @Volatile
    private var disposed = false

    private val log = env.log

    /** Removes a private copy on a pooled thread; one that cannot be removed now goes in the next session. */
    private val deleteLater: (PrivateCopy) -> Unit = { c ->
        runCatching { env.pool.execute { c.delete() } }
    }

    /** The extracted script, written once per session rather than per restart. */
    val script = SharedCopy(deleteLater)

    /** The helper's private copy, likewise. */
    val helperCopy = SharedCopy(deleteLater)

    private val nvidiaSmi = NvidiaSmiBackoff()

    /** The nvidia-smi reader of the helper's latest run, for the soak to count its rows. */
    val lastReader = AtomicReference<NvidiaSmiReader?>()

    val helperLazy = lazy {
        HelperCollector(
            bundle = bundle,
            folderRoot = env.tempRoot,
            lockOptions = PrivateCopy.openOptions(),
            environment = ChildEnvironment::clean,
            intervalMs = Timings.INTERVAL_MS,
            firstLineTimeoutMs = Timings.HELPER_FIRST_LINE_TIMEOUT_MS,
            log = log,
            scheduler = env.scheduler,
            copy = helperCopy,
            nvidiaSmi = { onSpawn ->
                NvidiaSmiReader(
                    exe = env.standIns.nvidiaSmi.toString(),
                    directory = env.standIns.dir.toFile(),
                    environment = ChildEnvironment::clean,
                    intervalMs = Timings.INTERVAL_MS,
                    backoff = nvidiaSmi,
                    onSpawn = onSpawn,
                    log = log,
                    clock = clock,
                ).also { lastReader.set(it) }
            },
            readingLimitMs = Timings.HELPER_READING_LIMIT_MS,
            clock = clock,
        )
    }

    private val windowsLazy = lazy { WindowsCollector(helperLazy.value, ::launchPowerShell, log) }
    private val windows: WindowsCollector by windowsLazy

    val supervisor = SourceSupervisor(
        scheduler = env.scheduler,
        hasDemand = { hub.hasListeners() },
        launch = { exited -> if (platform == Platform.WINDOWS) launchWindowsCollector(exited) else launchPoller() },
        onStopped = { hub.clear() },
        log = log,
        idleStopMs = Timings.IDLE_STOP_MS,
        healthyRunMs = Timings.HEALTHY_RUN_MS,
        restartDelay = Timings::restartDelayMs,
    )

    /** As GpuMonitorService.addListener, with a [Parent] for the Disposable. */
    fun addListener(parent: Parent, wantsProcesses: () -> Boolean = { false }, listener: (GpuSnapshot) -> Unit) {
        val l = SnapshotHub.Listener(wantsProcesses, listener)
        hub.add(l)
        val registered = parent.tryRegister {
            hub.remove(l)
            supervisor.demandChanged()
        }
        if (!registered) {
            hub.remove(l)
            return
        }
        supervisor.demandChanged()
        hub.latest?.let { runCatching { listener(it) } }
    }

    // ---------- Windows: the helper, or the collector script ----------

    private fun launchWindowsCollector(exited: (Long) -> Unit): AutoCloseable? {
        val run = hub.newRun()
        val h = windows.launch(run::publish, hub::wantsProcesses, exited)
        if (h == null) {
            run.close()
            return null
        }
        return AutoCloseable {
            run.close()
            h.close()
        }
    }

    private fun makeScriptCopy(): PrivateCopy {
        val bytes = env.standIns.collectorBytes
        PrivateCopy.deleteStale(env.tempRoot, SCRIPT_PREFIX)
        return PrivateCopy.create(env.tempRoot, SCRIPT_PREFIX, "gpu-collector.ps1", bytes.inputStream(), PrivateCopy.sha256(bytes), PrivateCopy.openOptions())
    }

    private fun launchPowerShell(publish: (GpuSnapshot) -> Unit, exited: (Long) -> Unit): AutoCloseable? {
        if (disposed) return null
        val ps = BASH
        val copy = try {
            script.acquire(::makeScriptCopy) ?: return null
        } catch (e: Exception) {
            log("GPU collector script could not be copied: $e")
            return null
        }
        val released = AtomicBoolean(false)
        val checked = copy.check()
        val lock = checked.lock ?: run {
            script.release()
            log("GPU collector script not started: ${checked.problem}")
            return null
        }
        val release = {
            if (released.compareAndSet(false, true)) {
                runCatching { lock.close() }
                script.release()
            }
        }
        if (disposed) {
            release()
            return null
        }
        val lp = try {
            LineProcess(
                listOf(
                    ps, copy.file.toString(),
                    "-IntervalMs", Timings.INTERVAL_MS.toString(),
                    "-ParentPid", ProcessHandle.current().pid().toString(),
                    "-Processes",
                ),
                "GpuMonitor-reader",
                onLine = { line -> SnapshotParser.parse(line)?.let(publish) },
                onExit = { lived ->
                    release()
                    exited(lived)
                },
                firstLineTimeoutMs = Timings.COLLECTOR_FIRST_LINE_TIMEOUT_MS,
                directory = copy.dir.toFile(),
                environment = ChildEnvironment::clean,
            )
        } catch (e: Exception) {
            release()
            log("the collector stand-in could not be started: $e")
            return null
        }
        return AutoCloseable {
            lp.stop()
            release()
        }
    }

    // ---------- Linux: the poller ----------

    val pollTasks = ScheduledTasks(env.scheduler)

    private fun launchPoller(): AutoCloseable {
        val run = hub.newRun()
        val task = pollTasks.repeat(Timings.POLL_MS) { runCatching { run.publish(pollFallback(hub.wantsProcesses())) } }
        return AutoCloseable {
            run.close()
            task.close()
        }
    }

    private fun exec(vararg cmd: String): CmdResult {
        val r = runCmd(env.pool, Timings.EXEC_TIMEOUT_MS, *cmd)
        if (r.timedOut) log("`${cmd.joinToString(" ")}` timed out; killed it")
        return r
    }

    private fun queryNvidiaSmi(now: Long): String? {
        val smi = pollerSmi ?: return null
        if (!nvidiaSmi.mayRun(now)) return null
        val r = exec(smi, "--query-gpu=${NvidiaSmiCsv.GPU_QUERY}", "--format=csv,noheader,nounits")
        nvidiaSmi.record(r, now)
        return r.out
    }

    private fun pollFallback(wantProcesses: Boolean): GpuSnapshot {
        val adapters = mutableListOf<GpuAdapter>()
        var processes: List<GpuProcessInfo> = emptyList()
        queryNvidiaSmi(clock())?.let { out ->
            adapters += NvidiaSmiCsv.parseGpus(out)
            if (wantProcesses && adapters.isNotEmpty()) {
                pollerSmi?.let { exec(it, "--query-compute-apps=pid,process_name,used_memory", "--format=csv,noheader,nounits") }
                    ?.out?.let { processes = NvidiaSmiCsv.parseApps(it) }
            }
        }
        // The service reads amdgpu sysfs (Linux) or ioreg (macOS) here; the soak does not.
        return GpuSnapshot(ts = System.currentTimeMillis(), platform = "linux", adapters = adapters, processes = processes)
    }

    /** As GpuMonitorService.dispose: does not wait. */
    fun dispose() {
        disposed = true
        val running = supervisor.detach()
        pollTasks.cancelAll()
        if (windowsLazy.isInitialized()) windows.dispose()
        helperCopy.dispose()
        script.dispose()
        hub.removeAll()
        if (running != null) {
            runCatching { env.pool.execute { runCatching { running.close() } } }
                .onFailure { Thread({ runCatching { running.close() } }, "GpuMonitor-dispose").apply { isDaemon = true }.start() }
        }
    }

    companion object {
        const val SCRIPT_PREFIX = "gpu-monitor-script-"
        const val BASH = "/bin/bash"
    }
}
