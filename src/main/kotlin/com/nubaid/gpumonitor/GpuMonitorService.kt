package com.nubaid.gpumonitor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@Service(Service.Level.APP)
class GpuMonitorService : Disposable {

    companion object {
        const val INTERVAL_MS = 2000L

        private val LOG = logger<GpuMonitorService>()

        private val CARD_DIR = Regex("card\\d+")
        private val SCLK_MHZ = Regex("(\\d+)\\s*Mhz", RegexOption.IGNORE_CASE)
        private val IOREG_UTIL = Regex("\"Device Utilization %\"\\s*=\\s*(\\d+)")
        private val IOREG_ACTIVITY = Regex("\"GPU Activity\\(%\\)\"\\s*=\\s*(\\d+)")
        private val IOREG_MEM = Regex("\"In use system memory\"\\s*=\\s*(\\d+)")

        fun getInstance(): GpuMonitorService =
            ApplicationManager.getApplication().getService(GpuMonitorService::class.java)
    }

    private class Listener(val wantsProcesses: Boolean, val onSnapshot: (GpuSnapshot) -> Unit)

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var latest: GpuSnapshot? = null
        private set

    /** The extracted script, written once per session rather than per restart. */
    @Volatile
    private var scriptPath: Path? = null

    /** Set once `nvidia-smi` is known to be absent, so it is not re-spawned every tick. */
    @Volatile
    private var nvidiaSmiMissing = false

    /**
     * Nothing is started here. Construction happens on whatever thread first
     * calls getInstance(), which is the EDT for both callers, and the source
     * is only started (on a pooled thread) once a listener registers.
     */
    private val supervisor = SourceSupervisor(
        scheduler = AppExecutorUtil.getAppScheduledExecutorService(),
        hasDemand = { listeners.isNotEmpty() },
        launch = { exited -> if (SystemInfo.isWindows) launchWindowsCollector(exited) else launchPoller() },
        // A stopped source must not leave its last reading on display as if current.
        onStopped = { latest = null },
        log = { LOG.info(it) },
    )

    /**
     * [listener] is called on a background thread and removed when [parent] is
     * disposed. [wantsProcesses] marks a consumer of the per-process table; on
     * Linux the extra `nvidia-smi --query-compute-apps` spawn is skipped while
     * no such consumer exists.
     */
    fun addListener(parent: Disposable, wantsProcesses: Boolean = false, listener: (GpuSnapshot) -> Unit) {
        val l = Listener(wantsProcesses, listener)
        listeners.add(l)
        val registered = Disposer.tryRegister(parent, Disposable {
            listeners.remove(l)
            supervisor.demandChanged()
        })
        if (!registered) {
            // Parent already disposed: registering would have thrown, and the
            // listener would have been kept (and the source kept running) forever.
            listeners.remove(l)
            return
        }
        supervisor.demandChanged()
        latest?.let { runCatching { listener(it) } }
    }

    private fun publish(snap: GpuSnapshot) {
        latest = snap
        for (l in listeners) {
            runCatching { l.onSnapshot(snap) }
        }
    }

    // ---------- Windows: long-running PowerShell collector ----------

    /**
     * Extract the collector once and reuse it.
     *
     * The original extracted a fresh `gpu-monitor-<nanoTime>.ps1` on every
     * restart attempt and registered each one with `File.deleteOnExit()`. A
     * script that exits immediately — execution policy forced to AllSigned by
     * GPO, Constrained Language Mode, AV quarantine — therefore leaked one
     * 18 KB temp file and one permanently-retained `DeleteOnExitHook` entry
     * every five seconds for the whole IDE session.
     */
    private fun extractScript(): Path {
        scriptPath?.let { if (Files.exists(it)) return it }
        // Randomized filename: avoids another local process pre-staging a
        // malicious file at a predictable path before we write/execute the real one.
        val target = Path.of(PathManager.getTempPath(), "gpu-monitor-${System.nanoTime()}.ps1")
        javaClass.getResourceAsStream("/gpu-collector.ps1").use { ins ->
            requireNotNull(ins) { "gpu-collector.ps1 missing from the plugin jar" }
            Files.copy(ins, target, StandardCopyOption.REPLACE_EXISTING)
        }
        scriptPath = target
        return target
    }

    private fun launchWindowsCollector(exited: (Long) -> Unit): AutoCloseable? {
        val lp = try {
            LineProcess(
                listOf(
                    "powershell.exe", "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-File", extractScript().toString(),
                    "-IntervalMs", INTERVAL_MS.toString(),
                    // Exit if this IDE dies without destroying us.
                    "-ParentPid", ProcessHandle.current().pid().toString(),
                    // Always on: switching it would mean restarting the collector,
                    // and reopening the counter query costs several CPU-seconds,
                    // far more than the per-process table costs per sample.
                    "-Processes"
                ),
                "GpuMonitor-reader",
                onLine = { line -> SnapshotParser.parse(line)?.let(::publish) },
                onExit = exited,
            )
        } catch (e: Exception) {
            // powershell.exe missing, resource absent from the jar, temp dir not
            // writable. Logged, so a packaging regression is distinguishable
            // from "this machine has no GPU".
            LOG.warn("GPU collector failed to start; the widget will show n/a", e)
            return null
        }
        return AutoCloseable { lp.stop() }
    }

    private fun launchPoller(): AutoCloseable {
        val future = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
            { runCatching { publish(pollFallback(listeners.any { it.wantsProcesses })) } },
            0, INTERVAL_MS, TimeUnit.MILLISECONDS
        )
        return AutoCloseable { future.cancel(true) }
    }

    // ---------- Linux / macOS fallbacks ----------

    /**
     * Run a command with a timeout that actually bites.
     *
     * The original did `readText()` first and only then `waitFor(8, SECONDS)`.
     * `readText()` blocks until the child closes stdout, so by the time the
     * timeout was evaluated the process had already exited — it offered zero
     * protection against a hung child, and on the timeout branch it returned
     * without destroying the process. `nvidia-smi` blocks indefinitely when the
     * driver is wedged or an Xid/ECC error is pending, and this runs on the
     * shared application scheduler, so one wedged child permanently consumed a
     * pool thread and silently killed all further polling.
     *
     * stderr is discarded rather than left undrained: nothing read `errorStream`,
     * so a child that chattered more than the pipe buffer (~4-64 KB) blocked
     * forever on write.
     */
    private class CmdResult(val out: String?, val notFound: Boolean = false)

    private fun runCmd(vararg cmd: String): CmdResult {
        val p = try {
            ProcessBuilder(*cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (_: IOException) {
            // The executable is not there (or not runnable): a fact about this
            // machine, unlike a timeout or a non-zero exit.
            return CmdResult(null, notFound = true)
        }
        return try {
            // Drain stdout on another thread so waitFor can enforce a real deadline.
            val reader = AppExecutorUtil.getAppExecutorService().submit<String> {
                p.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            }
            if (!p.waitFor(8, TimeUnit.SECONDS)) {
                LOG.warn("`${cmd.joinToString(" ")}` timed out after 8s; killing it")
                reader.cancel(true)
                return CmdResult(null)
            }
            val out = runCatching { reader.get(2, TimeUnit.SECONDS) }.getOrNull()
            CmdResult(if (p.exitValue() == 0) out else null)
        } catch (_: Exception) {
            CmdResult(null)
        } finally {
            // Covers both the timeout branch and any exception above.
            if (p.isAlive) runCatching { p.destroyForcibly() }
        }
    }

    /** When nvidia-smi failed, the earliest time to try it again, and the current back-off. */
    @Volatile
    private var nvidiaSmiRetryAt = 0L
    private var nvidiaSmiBackoffMs = 0L

    private fun queryNvidiaSmi(now: Long): String? {
        if (nvidiaSmiMissing || now < nvidiaSmiRetryAt) return null
        val r = runCmd("nvidia-smi", "--query-gpu=${NvidiaSmiCsv.GPU_QUERY}", "--format=csv,noheader,nounits")
        when {
            // Absent (AMD/Intel-only Linux, every Mac): stop trying for the session.
            r.notFound -> nvidiaSmiMissing = true
            // Present but failing (driver not loaded, wedged GPU): back off
            // 30 s, 1 min, ... 10 min, instead of giving up on the first hiccup
            // as before, when one 8 s timeout disabled NVIDIA readings until restart.
            r.out == null -> {
                nvidiaSmiBackoffMs = (nvidiaSmiBackoffMs * 2).coerceIn(30_000L, 600_000L)
                nvidiaSmiRetryAt = now + nvidiaSmiBackoffMs
            }
            else -> nvidiaSmiBackoffMs = 0L
        }
        return r.out
    }

    private fun pollFallback(wantProcesses: Boolean): GpuSnapshot {
        val adapters = mutableListOf<GpuAdapter>()
        var processes: List<GpuProcessInfo> = emptyList()

        queryNvidiaSmi(System.currentTimeMillis())?.let { out ->
            adapters += NvidiaSmiCsv.parseGpus(out)
            // A second spawn every 2 s, only worth paying while the dashboard is open.
            if (wantProcesses && adapters.isNotEmpty()) {
                runCmd("nvidia-smi", "--query-compute-apps=pid,process_name,used_memory", "--format=csv,noheader,nounits")
                    .out?.let { processes = NvidiaSmiCsv.parseApps(it) }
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
        val out = runCmd("ioreg", "-r", "-d", "1", "-c", "IOAccelerator").out ?: return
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

    override fun dispose() {
        // Stops the collector or poller and waits (at most 2 s) for the
        // collector process to go. No new one can be started afterwards.
        supervisor.dispose()
        // deleteOnExit never fires if the IDE is killed, so clean up eagerly.
        scriptPath?.let { runCatching { Files.deleteIfExists(it) } }
        scriptPath = null
        listeners.clear()
    }
}
