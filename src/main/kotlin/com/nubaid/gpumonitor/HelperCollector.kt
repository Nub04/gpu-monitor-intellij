package com.nubaid.gpumonitor

import java.io.InputStream
import java.nio.file.OpenOption
import java.nio.file.Path
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
 * - It counts as working from its second snapshot, the line after its
 *   counter-free first one ([HelperStream.working]). Until then
 *   [HelperWatchdog] limits apply: [firstLineTimeoutMs] for the first line,
 *   then [readingLimitMs] more for the second. When gpumon's GPU counter
 *   query could not be opened, the second line and every later one has no
 *   counter data either; the helper is kept then, the GPUs are shown with
 *   no load, and the IDE log says so once. The PowerShell collector reads
 *   the same counter sets, so it would exit there without a snapshot.
 * - A helper that is missing, fails its check, cannot be copied or started,
 *   or ends or stalls before it works is not used again this session
 *   ([unusable] says why); the caller runs the PowerShell collector instead,
 *   in the same launch. One that exits after it worked is restarted with
 *   back-off like any collector.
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
    private val readingLimitMs: Long = readingLimitMs(intervalMs),
    /** The IDE's shared scheduler: the start-up limits run on it, and [dispose] cancels those still pending. */
    scheduler: ScheduledExecutorService,
    private val clock: () -> Long = Monotonic::millis,
    /** The session's copy of gpumon.exe; the IDE passes one that removes it on a pooled thread. */
    private val copy: SharedCopy = SharedCopy(),
) {
    /** The helper for this CPU: its rid, compiled-in SHA-256 and bytes in the plugin. */
    class Bundle(val rid: String, val sha256: String, val open: () -> InputStream?)

    private val tasks = ScheduledTasks(scheduler)

    /** Whether the log has said that the GPU counters could not be read: once per plugin load, not per helper start. */
    private val noCountersLogged = AtomicBoolean(false)

    /** Why the helper is not used this session; null while it is. */
    @Volatile
    var unusable: String? = if (bundle == null) "no gpumon.exe is bundled for this CPU" else null
        private set

    val description: String
        get() = "gpumon.exe (${bundle?.rid}), checked against the SHA-256 compiled into the plugin before each start"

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
     * start the PowerShell collector then. Null with [unusable] unset after
     * [dispose]: start nothing. [noSnapshot] is called instead of [exited],
     * after [unusable] is set, when the helper ends before its second
     * snapshot, or when the plugin ended it: at a start-up limit, or because
     * DXGI listed no adapter ([HelperStream.dxgiListedNothing]).
     */
    fun start(
        publish: (GpuSnapshot) -> Unit,
        wantsProcesses: () -> Boolean,
        exited: (livedMs: Long) -> Unit,
        noSnapshot: () -> Unit,
    ): Run? {
        if (unusable != null) return null
        val b = bundle ?: return null
        val c = try {
            copy.acquire {
                // Both kinds: a script folder left by a killed IDE goes here too.
                PrivateCopy.deleteStale(folderRoot, PrivateCopy.PLUGIN_PREFIXES)
                b.open()?.use { PrivateCopy.create(folderRoot, PREFIX, "gpumon.exe", it, b.sha256, lockOptions) }
                    ?: throw MissingFromPlugin()
            }
        } catch (_: MissingFromPlugin) {
            return giveUp("gpumon.exe for ${b.rid} is missing from the plugin")
        } catch (e: Exception) {
            return giveUp("gpumon.exe could not be copied ($e)")
        } ?: return null // Disposed: nothing starts any more.
        val checked = c.check()
        val lock = checked.lock ?: run {
            copy.release()
            return giveUp("gpumon.exe failed its check: ${checked.problem}")
        }

        // Lines for the helper's stdin, kept until its process is known: the
        // reader thread can handle the first lines, and nvidia-smi can start,
        // before the LineProcess constructor has returned.
        val outbox = Outbox()
        val lpRef = AtomicReference<LineProcess?>()
        val limit = AtomicReference<String?>()
        val released = AtomicBoolean(false)
        val smiRef = AtomicReference<NvidiaSmiReader?>()
        val release = {
            if (released.compareAndSet(false, true)) {
                runCatching { smiRef.get()?.close() }
                runCatching { lock.close() }
                copy.release()
            }
        }
        // gpumon ends the nvidia-smi it is told about when its own stdin closes.
        val smi = runCatching { nvidiaSmi { pid -> outbox.send("guard $pid") } }.getOrNull()
        smiRef.set(smi)
        val stream = HelperStream(smi?.let { NvidiaSensors(it, intervalMs, log) }, clock = clock, log = log, noCountersLogged = noCountersLogged)
        val watchdog = HelperWatchdog(
            firstMs = firstLineTimeoutMs,
            readingMs = readingLimitMs,
            clock = clock,
            schedule = tasks::once,
            log = log,
        ) { reason ->
            limit.set(reason)
            lpRef.get()?.kill()
        }
        var sentProcesses = wantsProcesses()
        val command = buildList {
            add(c.file.toString())
            add("--interval"); add(intervalMs.toString())
            add("--rows"); add(rows.toString())
            if (sentProcesses) add("--processes")
            if (eco) add("--eco")
        }
        watchdog.started()
        val lp = try {
            LineProcess(
                command,
                "GpuMonitor-gpumon",
                onLine = { line ->
                    val before = stream.snapshots
                    val snap = stream.accept(line)
                    if (before == 0 && stream.snapshots >= 1) watchdog.firstSnapshot()
                    if (before < 2 && stream.working) watchdog.working()
                    if (stream.dxgiListedNothing && limit.compareAndSet(null, NO_ADAPTERS)) {
                        log("gpumon.exe $NO_ADAPTERS")
                        lpRef.get()?.kill()
                    }
                    val want = runCatching { wantsProcesses() }.getOrDefault(false)
                    if (want != sentProcesses) {
                        sentProcesses = want
                        outbox.send("processes ${if (want) 1 else 0}")
                    }
                    snap?.let(publish)
                },
                onExit = { lived ->
                    watchdog.ended()
                    release()
                    // Ended by the plugin (a limit, or no adapters): PowerShell
                    // takes over, also when the helper already counted as working.
                    if (stream.working && limit.get() == null) {
                        exited(lived)
                    } else {
                        val code = runCatching { lpRef.get()?.process?.exitValue() }.getOrNull()
                        unusable = "gpumon.exe " + (limit.get() ?: "exited before its second snapshot (exit code ${code ?: "unknown"})")
                        noSnapshot()
                    }
                },
                directory = c.dir.toFile(),
                environment = environment,
                stopByClosingStdin = true,
            )
        } catch (e: Exception) {
            watchdog.ended()
            release()
            return giveUp("gpumon.exe could not be started ($e)")
        }
        lpRef.set(lp)
        outbox.attach(lp::send)
        // A limit reached, or no adapters found, while the constructor ran found no process to end.
        if (limit.get() != null) lp.kill()
        return Run(command, lp, { watchdog.ended(); runCatching { smi?.close() } }, release)
    }

    /**
     * Nothing starts after this, and no limit stays scheduled or is scheduled
     * again. The private copy is removed now, or when the last run that uses
     * it ends. Does not wait.
     */
    fun dispose() {
        tasks.cancelAll()
        copy.dispose()
    }

    private class MissingFromPlugin : Exception()

    companion object {
        const val PREFIX = "gpu-monitor-helper-"

        private const val NO_ADAPTERS =
            "found no display adapter through DXGI and was ended; the PowerShell collector can still read them from WMI"

        /** How long after its first line the helper may take to send its second: 30 s, or two intervals if longer. */
        fun readingLimitMs(intervalMs: Long): Long = maxOf(30_000L, 2 * intervalMs)
    }
}

/**
 * Lines for a child's stdin, held until the child is known and then passed
 * on in order. Sends and the hand-over happen under one lock, so the reader
 * thread and nvidia-smi's thread see the child that the starting thread set.
 */
internal class Outbox {
    private val lock = Any()
    private var target: ((String) -> Unit)? = null
    private val pending = ArrayList<String>()

    fun send(line: String) = synchronized(lock) {
        val t = target
        if (t != null) t(line) else if (pending.size < MAX_PENDING) pending += line
    }

    fun attach(t: (String) -> Unit) = synchronized(lock) {
        for (line in pending) t(line)
        pending.clear()
        target = t
    }

    private companion object {
        const val MAX_PENDING = 64
    }
}

/**
 * The Windows collector for one launch: the helper, or the PowerShell
 * collector when the helper may not be used. When the helper ends before its
 * second snapshot, or the plugin ends it (a start-up limit, or DXGI
 * listed no adapter), PowerShell is started in the same launch, so the
 * supervisor sees no failure and there is no restart loop. Logs which
 * collector runs and why whenever that changes. Platform-free.
 */
internal class WindowsCollector(
    private val helper: HelperCollector,
    private val powerShell: (publish: (GpuSnapshot) -> Unit, exited: (livedMs: Long) -> Unit) -> AutoCloseable?,
    private val log: (String) -> Unit,
) {
    private var lastChoice: String? = null

    @Volatile
    private var disposed = false

    /**
     * Nothing starts after this, neither the helper nor PowerShell, also not
     * from a start or a fallback already under way. Does not wait: running
     * collectors are closed by whoever holds them.
     */
    fun dispose() {
        disposed = true
        helper.dispose()
    }

    private fun choose(what: String) {
        synchronized(this) {
            if (what == lastChoice) return
            lastChoice = what
        }
        log("GPU collector: $what")
    }

    private fun startPowerShell(publish: (GpuSnapshot) -> Unit, exited: (Long) -> Unit): AutoCloseable? {
        if (disposed) return null
        choose("PowerShell script, because ${helper.unusable}")
        return powerShell(publish, exited)
    }

    fun launch(publish: (GpuSnapshot) -> Unit, wantsProcesses: () -> Boolean, exited: (livedMs: Long) -> Unit): AutoCloseable? {
        if (disposed) return null
        val switch = Switch()
        val run = helper.start(publish, wantsProcesses, exited, noSnapshot = {
            switch.replace {
                startPowerShell(publish, exited) ?: run {
                    // Counted as a failed start: the supervisor retries with back-off.
                    exited(0)
                    null
                }
            }
        }) ?: return if (helper.unusable == null) null else startPowerShell(publish, exited) // unset: disposed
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
