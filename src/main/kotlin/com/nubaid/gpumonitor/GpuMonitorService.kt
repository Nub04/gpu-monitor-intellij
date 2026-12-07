package com.nubaid.gpumonitor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.ThreadingAssertions
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

@Service(Service.Level.APP)
class GpuMonitorService : Disposable {

    companion object {
        const val INTERVAL_MS = 2000L

        /**
         * A collector that has printed nothing by then is ended and restarted
         * with back-off. Its first sample opens the counter query, measured at
         * about 14 s on a busy machine, so this leaves room for a slow start.
         */
        const val FIRST_LINE_TIMEOUT_MS = 60_000L

        /**
         * The helper prints its first line, the adapter list, before it reads
         * any counter; measured at 0.2 s. One that has printed nothing by then
         * is ended and the PowerShell collector takes over for the session.
         * Its first counter reading then has [HelperCollector.readingLimitMs]
         * more.
         */
        const val HELPER_FIRST_LINE_TIMEOUT_MS = 30_000L

        private const val SCRIPT_PREFIX = "gpu-monitor-script-"

        private val LOG = logger<GpuMonitorService>()

        private val CARD_DIR = Regex("card\\d+")
        private val SCLK_MHZ = Regex("(\\d+)\\s*Mhz", RegexOption.IGNORE_CASE)
        private val IOREG_UTIL = Regex("\"Device Utilization %\"\\s*=\\s*(\\d+)")
        private val IOREG_ACTIVITY = Regex("\"GPU Activity\\(%\\)\"\\s*=\\s*(\\d+)")
        private val IOREG_MEM = Regex("\"In use system memory\"\\s*=\\s*(\\d+)")

        fun getInstance(): GpuMonitorService =
            ApplicationManager.getApplication().getService(GpuMonitorService::class.java)
    }

    private val hub = SnapshotHub()

    val latest: GpuSnapshot? get() = hub.latest

    /** Set first in [dispose]: nothing starts afterwards. */
    @Volatile
    private var disposed = false

    init {
        // Waits, process starts, hashing and file deletes must never run on
        // the EDT. Checked where they happen, in internal and test mode only.
        // LOG.error rather than the assertion's own exception, which a caller
        // that catches would hide.
        val app = ApplicationManager.getApplication()
        if (app != null && (app.isInternal || app.isUnitTestMode)) {
            BlockingCheck.hook = { what ->
                try {
                    ThreadingAssertions.assertBackgroundThread()
                } catch (e: Throwable) {
                    LOG.error("GPU Monitor: $what on the event dispatch thread", e)
                }
            }
        }
    }

    /** Removes a private copy on a pooled thread; one that cannot be removed now goes in the next session. */
    private val deleteLater: (PrivateCopy) -> Unit = { c ->
        runCatching { AppExecutorUtil.getAppExecutorService().execute { c.delete() } }
    }

    /** The extracted script, written once per session rather than per restart. */
    private val script = SharedCopy(deleteLater)

    /** The helper's private copy, likewise. */
    private val helperCopy = SharedCopy(deleteLater)

    private val nvidiaSmi = NvidiaSmiBackoff()

    private val tempRoot: Path get() = Path.of(PathManager.getTempPath())

    /** Made on the first Windows launch, on a pooled thread: it reads the plugin jar. */
    private val windowsLazy = lazy {
        val env = System.getenv()
        val rid = HelperRid.candidates(System.getProperty("os.arch")).firstOrNull {
            HelperHashes.forRid(it).isNotEmpty() && javaClass.getResource("/helpers/$it/gpumon.exe") != null
        }
        val helper = HelperCollector(
            bundle = rid?.let { r -> HelperCollector.Bundle(r, HelperHashes.forRid(r)) { javaClass.getResourceAsStream("/helpers/$r/gpumon.exe") } },
            folderRoot = tempRoot,
            lockOptions = PrivateCopy.openOptions(),
            environment = ChildEnvironment::clean,
            intervalMs = INTERVAL_MS,
            firstLineTimeoutMs = HELPER_FIRST_LINE_TIMEOUT_MS,
            log = { LOG.info(it) },
            scheduler = AppExecutorUtil.getAppScheduledExecutorService(),
            copy = helperCopy,
            nvidiaSmi = { onSpawn ->
                NvidiaSmiReader(
                    exe = WindowsPaths.nvidiaSmiCandidates(env).firstOrNull { File(it).isFile },
                    directory = File(WindowsPaths.system32(env)),
                    environment = ChildEnvironment::clean,
                    intervalMs = INTERVAL_MS,
                    backoff = nvidiaSmi,
                    onSpawn = onSpawn,
                    log = { LOG.info(it) },
                )
            },
        )
        WindowsCollector(helper, ::launchPowerShell) { LOG.info(it) }
    }
    private val windows: WindowsCollector by windowsLazy

    /**
     * Nothing is started here. Construction happens on whatever thread first
     * calls getInstance(), which is the EDT for both callers, and the source
     * is only started (on a pooled thread) once a listener registers.
     */
    private val supervisor = SourceSupervisor(
        scheduler = AppExecutorUtil.getAppScheduledExecutorService(),
        hasDemand = { hub.hasListeners() },
        launch = { exited -> if (SystemInfo.isWindows) launchWindowsCollector(exited) else launchPoller() },
        // A stopped source must not leave its last reading on display as if current.
        onStopped = { hub.clear() },
        log = { LOG.info(it) },
    )

    /**
     * [listener] is called on a background thread and removed when [parent] is
     * disposed. [wantsProcesses] is asked before every sample whether this
     * consumer needs the per-process table right now; on Linux the extra
     * `nvidia-smi --query-compute-apps` spawn is skipped while nobody does,
     * and on Windows the helper's process detail is switched off.
     */
    fun addListener(parent: Disposable, wantsProcesses: () -> Boolean = { false }, listener: (GpuSnapshot) -> Unit) {
        val l = SnapshotHub.Listener(wantsProcesses, listener)
        hub.add(l)
        val registered = Disposer.tryRegister(parent, Disposable {
            hub.remove(l)
            supervisor.demandChanged()
        })
        if (!registered) {
            // Parent already disposed: registering would have thrown, and the
            // listener would have been kept (and the source kept running) forever.
            hub.remove(l)
            return
        }
        supervisor.demandChanged()
        hub.latest?.let { runCatching { listener(it) } }
    }

    // ---------- Windows: the helper, or the PowerShell collector ----------

    private fun launchWindowsCollector(exited: (Long) -> Unit): AutoCloseable? {
        val run = hub.newRun()
        val h = windows.launch(run::publish, hub::wantsProcesses, exited)
        if (h == null) {
            run.close()
            return null
        }
        return AutoCloseable {
            // Closed first: nothing published after the stop.
            run.close()
            h.close()
        }
    }

    /**
     * The collector script, copied once per session into a private folder
     * like the helper and checked before each start against the SHA-256 of
     * the plugin's own copy.
     *
     * Before, it went to a fixed folder with a random file name: a fresh
     * file per restart in the oldest version (one leaked temp file every few
     * seconds when the script could not run), later one per session.
     */
    private fun makeScriptCopy(): PrivateCopy {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/gpu-collector.ps1")) { "gpu-collector.ps1 missing from the plugin jar" }
            .use { it.readBytes() }
        PrivateCopy.deleteStale(tempRoot, SCRIPT_PREFIX)
        return PrivateCopy.create(tempRoot, SCRIPT_PREFIX, "gpu-collector.ps1", bytes.inputStream(), PrivateCopy.sha256(bytes), PrivateCopy.openOptions())
    }

    private fun launchPowerShell(publish: (GpuSnapshot) -> Unit, exited: (Long) -> Unit): AutoCloseable? {
        if (disposed) return null
        val ps = WindowsPaths.powerShell(System.getenv())
        val copy = try {
            script.acquire(::makeScriptCopy) ?: return null // disposed
        } catch (e: Exception) {
            // Resource absent from the jar, temp folder not writable. Logged, so
            // a packaging regression is distinguishable from "no GPU".
            LOG.warn("GPU collector script could not be copied; the widget will show n/a", e)
            return null
        }
        val released = AtomicBoolean(false)
        val checked = copy.check()
        val lock = checked.lock ?: run {
            script.release()
            LOG.warn("GPU collector script not started: ${checked.problem}")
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
                    ps, "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-File", copy.file.toString(),
                    "-IntervalMs", INTERVAL_MS.toString(),
                    // Exit if this IDE dies without destroying us.
                    "-ParentPid", ProcessHandle.current().pid().toString(),
                    // Always on: switching it would mean restarting the collector,
                    // and reopening the counter query costs several CPU-seconds,
                    // far more than the per-process table costs per sample.
                    "-Processes"
                ),
                "GpuMonitor-reader",
                onLine = { line -> SnapshotParser.parse(line)?.let(publish) },
                onExit = { lived ->
                    release()
                    exited(lived)
                },
                firstLineTimeoutMs = FIRST_LINE_TIMEOUT_MS,
                directory = copy.dir.toFile(),
                environment = ChildEnvironment::clean,
            )
        } catch (e: Exception) {
            release()
            LOG.warn("Windows PowerShell could not be started ($ps); the widget will show n/a", e)
            return null
        }
        return AutoCloseable {
            lp.stop()
            release()
        }
    }

    /** The Linux and macOS poller's task on the IDE's scheduler; [dispose] cancels it. */
    private val pollTasks = ScheduledTasks(AppExecutorUtil.getAppScheduledExecutorService())

    private fun launchPoller(): AutoCloseable {
        val run = hub.newRun()
        val task = pollTasks.repeat(INTERVAL_MS) { runCatching { run.publish(pollFallback(hub.wantsProcesses())) } }
        return AutoCloseable {
            // Closed first: a poll that is still running cannot publish any more.
            run.close()
            // Interrupting a poll stuck in nvidia-smi is safe: runCmd reports it
            // as interrupted, which starts no back-off, and kills the child.
            task.close()
        }
    }

    // ---------- Linux / macOS fallbacks ----------

    private fun exec(vararg cmd: String): CmdResult {
        val r = runCmd(AppExecutorUtil.getAppExecutorService(), 8_000, *cmd)
        if (r.timedOut) LOG.warn("`${cmd.joinToString(" ")}` timed out after 8s; killed it")
        return r
    }

    /** nvidia-smi at a fixed path (Linux only; never from PATH), or null: no NVIDIA sensors. */
    private val unixNvidiaSmi: String? by lazy { if (SystemInfo.isLinux) UnixPaths.nvidiaSmi() else null }

    private fun queryNvidiaSmi(now: Long): String? {
        val smi = unixNvidiaSmi ?: return null
        if (!nvidiaSmi.mayRun(now)) return null
        val r = exec(smi, "--query-gpu=${NvidiaSmiCsv.GPU_QUERY}", "--format=csv,noheader,nounits")
        nvidiaSmi.record(r, now)
        return r.out
    }

    private fun pollFallback(wantProcesses: Boolean): GpuSnapshot {
        val adapters = mutableListOf<GpuAdapter>()
        var processes: List<GpuProcessInfo> = emptyList()

        queryNvidiaSmi(System.currentTimeMillis())?.let { out ->
            adapters += NvidiaSmiCsv.parseGpus(out)
            // A second spawn every 2 s, only worth paying while the dashboard is open.
            if (wantProcesses && adapters.isNotEmpty()) {
                unixNvidiaSmi?.let { exec(it, "--query-compute-apps=pid,process_name,used_memory", "--format=csv,noheader,nounits") }
                    ?.out?.let { processes = NvidiaSmiCsv.parseApps(it) }
            }
        }

        if (SystemInfo.isLinux) collectLinuxSysfs(adapters)
        if (SystemInfo.isMac) collectMac(adapters)

        return GpuSnapshot(
            ts = System.currentTimeMillis(),
            platform = if (SystemInfo.isMac) "darwin" else "linux",
            adapters = adapters, processes = processes
        )
    }

    private fun collectLinuxSysfs(adapters: MutableList<GpuAdapter>) {
        val drm = File("/sys/class/drm")
        val cards = drm.listFiles { f -> CARD_DIR.matches(f.name) } ?: return
        for (card in cards.sortedBy { it.name }) {
            val dev = File(card, "device")
            fun read(name: String): String? =
                runCatching { File(dev, name).readText().trim() }.getOrNull()

            val vendorId = read("vendor") ?: continue
            if (vendorId == "0x10de") continue // covered by nvidia-smi
            val isAmd = vendorId == "0x1002"
            val isIntel = vendorId == "0x8086"
            if (!isAmd && !isIntel) continue

            var tempC: Double? = null
            runCatching {
                val hw = File(dev, "hwmon").listFiles()?.firstOrNull()
                if (hw != null) tempC = File(hw, "temp1_input").readText().trim().toDouble() / 1000.0
            }
            var coreClock: Double? = null
            read("pp_dpm_sclk")?.lines()?.firstOrNull { it.contains("*") }?.let {
                SCLK_MHZ.find(it)?.let { m ->
                    coreClock = m.groupValues[1].toDouble()
                }
            }
            adapters += GpuAdapter(
                id = adapters.size,
                name = if (isAmd) "AMD GPU (${card.name})" else "Intel GPU (${card.name})",
                vendor = if (isAmd) "amd" else "intel",
                integrated = isIntel,
                util = read("gpu_busy_percent")?.toDoubleOrNull() ?: 0.0,
                memUsedMB = read("mem_info_vram_used")?.toDoubleOrNull()?.let { it / 1048576.0 },
                memTotalMB = read("mem_info_vram_total")?.toDoubleOrNull()?.let { it / 1048576.0 },
                tempC = tempC, coreClockMHz = coreClock,
                source = "sysfs"
            )
        }
    }

    private fun collectMac(adapters: MutableList<GpuAdapter>) {
        val ioreg = UnixPaths.ioreg() ?: return
        val out = exec(ioreg, "-r", "-d", "1", "-c", "IOAccelerator").out ?: return
        var i = 0
        for (block in out.split("+-o ").drop(1)) {
            val util = IOREG_UTIL.find(block) ?: IOREG_ACTIVITY.find(block)
            val mem = IOREG_MEM.find(block)
            if (util == null && mem == null) continue
            adapters += GpuAdapter(
                id = adapters.size, name = "GPU $i", vendor = "other", integrated = true,
                util = util?.groupValues?.get(1)?.toDouble() ?: 0.0,
                memUsedMB = mem?.groupValues?.get(1)?.toDouble()?.let { it / 1048576.0 },
                source = "ioreg"
            )
            i++
        }
    }

    /**
     * Called at IDE exit or plugin unload, possibly on the EDT, so it does not
     * wait. Everything is first marked stopped, so nothing new starts, also
     * not a start or fallback already under way, and every task of the
     * plugin's on the IDE's scheduler is cancelled. Closing the running
     * collector (nvidia-smi 0.5 s, the helper up to 2 s) and removing the
     * private copies happen on a pooled thread; a copy still in use goes when
     * its run ends. What an IDE exit cuts short is removed in the next
     * session.
     */
    override fun dispose() {
        disposed = true
        val running = supervisor.detach()
        pollTasks.cancelAll()
        if (windowsLazy.isInitialized()) windows.dispose()
        helperCopy.dispose()
        script.dispose()
        hub.removeAll()
        if (running != null) {
            runCatching { AppExecutorUtil.getAppExecutorService().execute { runCatching { running.close() } } }
                .onFailure { Thread({ runCatching { running.close() } }, "GpuMonitor-dispose").apply { isDaemon = true }.start() }
        }
    }
}
