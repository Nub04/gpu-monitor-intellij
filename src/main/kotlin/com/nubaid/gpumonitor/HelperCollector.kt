package com.nubaid.gpumonitor

import java.io.InputStream
import java.nio.file.OpenOption
import java.nio.file.Path

/** Which bundled helper suits this IDE, by the JVM's CPU type. */
internal object HelperRid {
    /**
     * In the order to try. An arm64 IDE can fall back to the x64 helper, which
     * Windows on Arm runs emulated; an x64 IDE on an Arm machine gets the x64
     * helper for the same reason.
     */
    fun candidates(osArch: String): List<String> = when (osArch.lowercase()) {
        "aarch64", "arm64" -> listOf("win-arm64", "win-x64")
        "amd64", "x86_64" -> listOf("win-x64")
        else -> emptyList()
    }
}

/** What child processes do not inherit from the IDE's environment. */
internal object ChildEnvironment {
    // The same list as GPU Monitor for VS Code: variables through which a .NET
    // runtime loads a profiler, startup hook or other code into a process.
    private val PREFIXES = listOf("COMPLUS_", "COR_", "CORECLR_", "DOTNET_", "APPDOMAIN_MANAGER_", "MSBUILD", "NUGET_")

    fun clean(env: MutableMap<String, String>) {
        env.keys.removeIf { k -> PREFIXES.any { k.uppercase().startsWith(it) } }
    }
}

/**
 * gpumon.exe, the helper bundled with the plugin, run as GPU Monitor for VS
 * Code runs it.
 *
 * - Copied once per session into a fresh private folder under the IDE's temp
 *   folder ([PrivateCopy]); before every start the copy is opened so that no
 *   one can change it, checked against the SHA-256 compiled into the plugin
 *   ([HelperHashes]), and held open until the process has ended.
 * - Started by absolute path, in its own folder, with `--interval`, `--rows`,
 *   `--processes` (when a view wants the process table) and `--eco`, and
 *   without the variables [ChildEnvironment] removes. Process detail is then
 *   switched over stdin (`processes 0|1`) without a restart, and the helper
 *   exits when stdin closes, which is how it is stopped.
 * - A helper that is missing, fails its check, cannot be copied or started,
 *   or exits before its first snapshot is not used again this session
 *   ([unusable] says why); the caller runs the PowerShell collector instead.
 *   One that exits later is restarted with back-off like any collector.
 *
 * Platform-free so it can be tested with a stand-in program.
 */
internal class HelperCollector(
    private val bundle: Bundle?,
    private val folderRoot: Path,
    private val lockOptions: Set<OpenOption>,
    private val environment: (MutableMap<String, String>) -> Unit,
    private val intervalMs: Long,
    private val firstLineTimeoutMs: Long,
    private val log: (String) -> Unit,
    private val rows: Int = 15,
    private val eco: Boolean = true,
    /** nvidia-smi for one run, told how to report each process it starts; null without NVIDIA sensors. */
    private val nvidiaSmi: (onSpawn: (Long) -> Unit) -> NvidiaSmiReader? = { null },
) {
    /** The helper for this CPU: its rid, compiled-in SHA-256 and bytes in the plugin. */
    class Bundle(val rid: String, val sha256: String, val open: () -> InputStream?)

    /** Why the helper is not used this session; null while it is. */
    @Volatile
    var unusable: String? = if (bundle == null) "no gpumon.exe is bundled for this CPU" else null
        private set

    val description: String
        get() = "gpumon.exe (${bundle?.rid}), checked against the SHA-256 compiled into the plugin before each start"

    private var copy: PrivateCopy? = null

    /** One helper process. */
    class Run internal constructor(
        val command: List<String>,
        private val lp: LineProcess,
        private val stopSensors: () -> Unit,
        private val release: () -> Unit,
    ) : AutoCloseable {
        val process: Process get() = lp.process

        /**
         * End nvidia-smi, then close the helper's stdin, wait up to 2 s for it
         * to exit by itself and end it otherwise. The file stays held open
         * until the helper has gone.
         */
        override fun close() {
            stopSensors()
            lp.stop()
            release()
        }
    }

    private fun giveUp(reason: String): Run? {
        unusable = reason
        return null
    }

    /**
     * Start the helper. Null, with [unusable] set, when it may not be used;
     * start the PowerShell collector then. [noSnapshot] is called instead of
     * [exited] when the helper ends before its first snapshot, after
     * [unusable] is set.
     */
    fun start(
        publish: (GpuSnapshot) -> Unit,
        wantsProcesses: () -> Boolean,
        exited: (livedMs: Long) -> Unit,
        noSnapshot: () -> Unit,
    ): Run? {
        if (unusable != null) return null
        val b = bundle ?: return null
        val c = synchronized(this) {
            copy ?: try {
                PrivateCopy.deleteStale(folderRoot, PREFIX)
                val made = b.open()?.use { PrivateCopy.create(folderRoot, PREFIX, "gpumon.exe", it, b.sha256, lockOptions) }
                    ?: return giveUp("gpumon.exe for ${b.rid} is missing from the plugin")
                made.also { copy = it }
            } catch (e: Exception) {
                return giveUp("gpumon.exe could not be copied ($e)")
            }
        }
        val checked = c.check()
        val lock = checked.lock ?: return giveUp("gpumon.exe failed its check: ${checked.problem}")

        var lp: LineProcess? = null
        var smi: NvidiaSmiReader? = null
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        val release = {
            if (released.compareAndSet(false, true)) {
                runCatching { smi?.close() }
                runCatching { lock.close() }
            }
        }
        // gpumon ends the nvidia-smi it is told about when its own stdin closes.
        smi = runCatching { nvidiaSmi { pid -> lp?.send("guard $pid") } }.getOrNull()
        val stream = HelperStream(smi?.let { NvidiaSensors(it, intervalMs, log) }, log = log)
        var sentProcesses = wantsProcesses()
        val command = buildList {
            add(c.file.toString())
            add("--interval"); add(intervalMs.toString())
            add("--rows"); add(rows.toString())
            if (sentProcesses) add("--processes")
            if (eco) add("--eco")
        }
        lp = try {
            LineProcess(
                command,
                "GpuMonitor-gpumon",
                onLine = { line ->
                    val snap = stream.accept(line)
                    val want = runCatching { wantsProcesses() }.getOrDefault(false)
                    if (want != sentProcesses) {
                        lp?.let { sentProcesses = want; it.send("processes ${if (want) 1 else 0}") }
                    }
                    snap?.let(publish)
                },
                onExit = { lived ->
                    release()
                    if (stream.sawSnapshot) {
                        exited(lived)
                    } else {
                        val code = runCatching { lp?.process?.exitValue() }.getOrNull()
                        unusable = "gpumon.exe exited before its first snapshot (exit code ${code ?: "unknown"})"
                        noSnapshot()
                    }
                },
                firstLineTimeoutMs = firstLineTimeoutMs,
                directory = c.dir.toFile(),
                environment = environment,
                stopByClosingStdin = true,
            )
        } catch (e: Exception) {
            release()
            return giveUp("gpumon.exe could not be started ($e)")
        }
        return Run(command, lp, { runCatching { smi?.close() } }, release)
    }

    /** Remove the private copy. Call after every run has been closed. */
    fun dispose() {
        synchronized(this) {
            copy?.delete()
            copy = null
        }
    }

    companion object {
        const val PREFIX = "gpu-monitor-helper-"
    }
}

/**
 * The Windows collector for one launch: the helper, or the PowerShell
 * collector when the helper may not be used. When the helper exits before
 * its first snapshot, PowerShell is started in the same launch, so the
 * supervisor sees no failure and there is no restart loop. Logs which
 * collector runs and why whenever that changes. Platform-free.
 */
internal class WindowsCollector(
    private val helper: HelperCollector,
    private val powerShell: (publish: (GpuSnapshot) -> Unit, exited: (livedMs: Long) -> Unit) -> AutoCloseable?,
    private val log: (String) -> Unit,
) {
    private var lastChoice: String? = null

    private fun choose(what: String) {
        synchronized(this) {
            if (what == lastChoice) return
            lastChoice = what
        }
        log("GPU collector: $what")
    }

    private fun startPowerShell(publish: (GpuSnapshot) -> Unit, exited: (Long) -> Unit): AutoCloseable? {
        choose("PowerShell script, because ${helper.unusable}")
        return powerShell(publish, exited)
    }

    fun launch(publish: (GpuSnapshot) -> Unit, wantsProcesses: () -> Boolean, exited: (livedMs: Long) -> Unit): AutoCloseable? {
        val switch = Switch()
        val run = helper.start(publish, wantsProcesses, exited, noSnapshot = {
            switch.replace {
                startPowerShell(publish, exited) ?: run {
                    // Counted as a failed start: the supervisor retries with back-off.
                    exited(0)
                    null
                }
            }
        }) ?: return startPowerShell(publish, exited)
        // Logged only if the helper is still the collector of this launch, and
        // under the switch's lock, so a fallback is always logged after it.
        switch.first(run) { choose(helper.description) }
        return switch
    }

    /** The running collector of one launch, replaced at most once. */
    private class Switch : AutoCloseable {
        private val lock = Any()
        private var closed = false
        private var replaced = false
        private var current: AutoCloseable? = null

        fun first(c: AutoCloseable, installed: () -> Unit) {
            synchronized(lock) {
                if (!closed && !replaced) {
                    current = c
                    installed()
                    return
                }
            }
            // Already replaced or stopped: this run has ended or must end.
            if (!replaced) runCatching { c.close() }
        }

        fun replace(start: () -> AutoCloseable?) {
            synchronized(lock) {
                if (closed) return
                replaced = true
                current = null
            }
            val next = start()
            synchronized(lock) {
                if (!closed) {
                    current = next
                    return
                }
            }
            runCatching { next?.close() }
        }

        override fun close() {
            val c = synchronized(lock) {
                closed = true
                current.also { current = null }
            }
            runCatching { c?.close() }
        }
    }
}
