package com.nubaid.gpumonitor

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Service(Service.Level.APP)
class GpuMonitorService : Disposable {

    companion object {
        const val INTERVAL_MS = 2000L
        private const val NV_QUERY =
            "index,name,utilization.gpu,utilization.memory,memory.used,memory.total," +
                "temperature.gpu,power.draw,power.limit,clocks.sm,clocks.mem,fan.speed"

        /** Give up respawning the collector after this many consecutive failures. */
        private const val MAX_RESTARTS = 8

        private val LOG = logger<GpuMonitorService>()

        fun getInstance(): GpuMonitorService =
            ApplicationManager.getApplication().getService(GpuMonitorService::class.java)
    }

    private val gson = Gson()
    private val listeners = CopyOnWriteArrayList<(GpuSnapshot) -> Unit>()

    @Volatile
    var latest: GpuSnapshot? = null
        private set

    @Volatile
    private var disposed = false

    /**
     * Written by whichever thread last (re)started the collector, read by
     * [dispose] on the shutdown thread. Without `@Volatile` there is no
     * happens-before edge, so `dispose()` could legally observe `null`, skip
     * `destroy()`, and leave a `powershell.exe` sampling GPU counters forever.
     */
    @Volatile
    private var process: Process? = null

    @Volatile
    private var poller: ScheduledFuture<*>? = null

    /** Guards the check-disposed / store-handle pair against a racing dispose. */
    private val processLock = Any()

    /** The extracted script, written once per session rather than per restart. */
    @Volatile
    private var scriptPath: Path? = null

    private val restarts = AtomicInteger(0)

    /** Set once `nvidia-smi` is known to be absent, so it is not re-spawned every tick. */
    @Volatile
    private var nvidiaSmiMissing = false

    init {
        // Service construction happens on whatever thread first calls
        // getInstance(), and both call sites (the status-bar widget and the
        // tool window) are on the EDT. Extracting an 18 KB resource and cold-
        // starting powershell.exe takes 200-800 ms on Windows, far worse with
        // on-access AV scanning, so none of it may happen inline here.
        AppExecutorUtil.getAppExecutorService().execute {
            if (!disposed) runCatching { start() }.onFailure { LOG.warn("GPU monitor failed to start", it) }
        }
    }

    /** Listener is auto-removed when [parent] is disposed. Called on a background thread. */
    fun addListener(parent: Disposable, listener: (GpuSnapshot) -> Unit) {
        listeners.add(listener)
        Disposer.register(parent, Disposable { listeners.remove(listener) })
        latest?.let(listener)
    }

    private fun start() {
        if (SystemInfo.isWindows) {
            startWindowsCollector()
        } else {
            poller = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
                { runCatching { publish(pollFallback()) } },
                0, INTERVAL_MS, TimeUnit.MILLISECONDS
            )
        }
    }

    private fun publish(snap: GpuSnapshot) {
        latest = snap
        for (l in listeners) {
            runCatching { l(snap) }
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

    private fun startWindowsCollector() {
        if (disposed) return
        val p: Process
        try {
            val script = extractScript()
            p = ProcessBuilder(
                "powershell.exe", "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "Bypass",
                "-File", script.toString(),
                "-IntervalMs", INTERVAL_MS.toString(),
                // Exit if this IDE dies without destroying us. The collector's
                // loop is `while ($true)` with SilentlyContinue, so without this
                // it outlives an IDE crash and samples counters forever.
                "-ParentPid", ProcessHandle.current().pid().toString(),
                // The tool window shows a per-process table.
                "-Processes"
            ).redirectErrorStream(false).start()
        } catch (e: Exception) {
            // powershell.exe missing, resource absent from the jar, temp dir not
            // writable. Previously swallowed entirely, which made a packaging
            // regression indistinguishable from "this machine has no GPU".
            LOG.warn("GPU collector failed to start; the widget will show n/a", e)
            return
        }

        // Close the window between "not disposed" and "handle stored". dispose()
        // takes the same lock, so it can no longer destroy a stale handle and
        // then have this line install a brand-new, never-destroyed process.
        synchronized(processLock) {
            if (disposed) {
                runCatching { p.destroy() }
                return
            }
            process = p
        }

        val t = Thread({
            runCatching {
                BufferedReader(InputStreamReader(p.inputStream, StandardCharsets.UTF_8)).useLines { lines ->
                    for (line in lines) {
                        if (disposed) break
                        parseSnapshot(line)?.let {
                            restarts.set(0) // a snapshot arrived, so this collector is healthy
                            publish(it)
                        }
                    }
                }
            }
            if (disposed) return@Thread
            val n = restarts.incrementAndGet()
            if (n > MAX_RESTARTS) {
                LOG.warn("GPU collector exited $n times; giving up until the IDE restarts")
                return@Thread
            }
            // 5s, 10s, 20s ... capped at 5 min, instead of a flat 5 s forever.
            val delaySec = minOf(5L shl (n - 1), 300L)
            LOG.info("GPU collector exited; retrying in ${delaySec}s (attempt $n)")
            AppExecutorUtil.getAppScheduledExecutorService()
                .schedule({ if (!disposed) startWindowsCollector() }, delaySec, TimeUnit.SECONDS)
        }, "GpuMonitor-reader")
        t.isDaemon = true
        t.start()
    }

    private fun parseSnapshot(line: String): GpuSnapshot? = try {
        val el = JsonParser.parseString(line).asJsonObject
        // ConvertTo-Json may collapse single-element arrays; normalize.
        for (key in listOf("adapters", "processes")) {
            if (el.has(key) && !el.get(key).isJsonArray) {
                val arr = JsonArray()
                if (!el.get(key).isJsonNull) arr.add(el.get(key))
                el.add(key, arr)
            }
        }
        gson.fromJson(el, GpuSnapshot::class.java)
    } catch (_: Exception) {
        null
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
    private fun runCmd(vararg cmd: String): String? {
        var p: Process? = null
        return try {
            p = ProcessBuilder(*cmd)
                .redirectErrorStream(false)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            val proc = p
            // Drain stdout on another thread so waitFor can enforce a real deadline.
            val reader = AppExecutorUtil.getAppExecutorService().submit<String> {
                proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            }
            if (!proc.waitFor(8, TimeUnit.SECONDS)) {
                LOG.warn("`${cmd.joinToString(" ")}` timed out after 8s; killing it")
                reader.cancel(true)
                return null
            }
            val out = runCatching { reader.get(2, TimeUnit.SECONDS) }.getOrNull()
            if (proc.exitValue() == 0) out else null
        } catch (_: Exception) {
            null
        } finally {
            // Covers both the timeout branch and any exception above.
            p?.let { if (it.isAlive) runCatching { it.destroyForcibly() } }
        }
    }

    private fun num(s: String?): Double? =
        s?.trim()?.takeIf { it.matches(Regex("^[0-9]+(\\.[0-9]+)?$")) }?.toDouble()

    private fun pollFallback(): GpuSnapshot {
        val adapters = mutableListOf<GpuAdapter>()
        val processes = mutableListOf<GpuProcessInfo>()

        // NVIDIA via nvidia-smi (Linux). Latched off once it is known to be
        // absent: this runs every 2 s, so on an AMD-only box or a Mac the
        // original was ~43,000 failed process spawns a day.
        val nvOut = if (nvidiaSmiMissing) null
        else runCmd("nvidia-smi", "--query-gpu=$NV_QUERY", "--format=csv,noheader,nounits")
            .also { if (it == null) nvidiaSmiMissing = true }
        nvOut?.let { out ->
            for (line in out.lines()) {
                val f = line.split(",").map { it.trim() }
                if (f.size < 12) continue
                adapters += GpuAdapter(
                    id = adapters.size, name = f[1], vendor = "nvidia", integrated = false,
                    util = num(f[2]) ?: 0.0, memUtil = num(f[3]),
                    memUsedMB = num(f[4]), memTotalMB = num(f[5]),
                    tempC = num(f[6]), powerW = num(f[7]), powerLimitW = num(f[8]),
                    coreClockMHz = num(f[9]), memClockMHz = num(f[10]), fanPct = num(f[11]),
                    source = "nvidia-smi"
                )
            }
            runCmd("nvidia-smi", "--query-compute-apps=pid,process_name,used_memory", "--format=csv,noheader,nounits")
                ?.let { pout ->
                    for (line in pout.lines()) {
                        val f = line.split(",").map { it.trim() }
                        if (f.size < 3 || !f[0].matches(Regex("\\d+"))) continue
                        processes += GpuProcessInfo(
                            pid = f[0].toInt(), name = File(f[1]).name,
                            util = 0.0, memMB = num(f[2]) ?: 0.0
                        )
                    }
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
        val cards = drm.listFiles { f -> f.name.matches(Regex("card\\d+")) } ?: return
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
                Regex("(\\d+)\\s*Mhz", RegexOption.IGNORE_CASE).find(it)?.let { m ->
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
        val out = runCmd("ioreg", "-r", "-d", "1", "-c", "IOAccelerator") ?: return
        var i = 0
        for (block in out.split("+-o ").drop(1)) {
            val util = Regex("\"Device Utilization %\"\\s*=\\s*(\\d+)").find(block)
                ?: Regex("\"GPU Activity\\(%\\)\"\\s*=\\s*(\\d+)").find(block)
            val mem = Regex("\"In use system memory\"\\s*=\\s*(\\d+)").find(block)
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
        disposed = true
        poller?.cancel(true)
        poller = null
        // Same lock as startWindowsCollector, so a collector cannot be installed
        // after this point without being destroyed.
        val p = synchronized(processLock) {
            val current = process
            process = null
            current
        }
        p?.let {
            runCatching { it.destroy() }
            // The collector is a `while ($true)` loop; if it ignores the polite
            // termination, insist.
            runCatching { if (!it.waitFor(2, TimeUnit.SECONDS)) it.destroyForcibly() }
        }
        // deleteOnExit never fires if the IDE is killed, so clean up eagerly.
        scriptPath?.let { runCatching { Files.deleteIfExists(it) } }
        scriptPath = null
        listeners.clear()
    }
}
