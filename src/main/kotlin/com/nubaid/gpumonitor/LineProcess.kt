package com.nubaid.gpumonitor

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One run of a child process that streams text lines on stdout.
 *
 * Platform-free so it can be tested against fake children.
 *
 * - The program is given by absolute path and runs in [directory]. Windows
 *   looks for a bare program name in the current directory first, so an IDE
 *   started inside an untrusted checkout would run that checkout's copy.
 * - stderr is discarded. Nothing ever read it, so a child that wrote more
 *   than the pipe buffer to stderr (a few KB on Windows)
 *   blocked forever on that write: no more snapshots, and since the process
 *   was still alive, no restart either.
 * - stdin stays open for [send]. With [stopByClosingStdin], [stop] closes it
 *   first and gives the child the grace period to exit by itself (the helper
 *   exits at end of input), and only then terminates it. On Windows
 *   Process.destroy() is TerminateProcess, so there is no gentler signal.
 * - [onExit] fires once when stdout reaches end of stream, unless [stop] was
 *   called first; a deliberate stop is not a crash and must not be retried.
 *   By then the child has exited or been ended.
 */
internal class LineProcess(
    command: List<String>,
    threadName: String,
    private val onLine: (String) -> Unit,
    private val onExit: (livedMs: Long) -> Unit,
    /**
     * End the child if it has printed no line by then (0: never). A child
     * stuck before its first line (a driver call that never returns) is
     * alive, so nothing else would notice; ended, it is reported through
     * [onExit] like any other crash and restarted with back-off.
     */
    firstLineTimeoutMs: Long = 0,
    /** The child's working directory; null keeps the IDE's. */
    directory: File? = null,
    /** Called with a copy of the IDE's environment to remove what the child must not inherit. */
    environment: ((MutableMap<String, String>) -> Unit)? = null,
    private val stopByClosingStdin: Boolean = false,
) {
    private val startedAt = System.nanoTime()

    @Volatile
    private var stopped = false

    private val stdinLock = Any()

    val process: Process

    init {
        require(command.isNotEmpty() && File(command[0]).isAbsolute) { "not an absolute program path: ${command.firstOrNull()}" }
        BlockingCheck.check("start")
        val pb = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
        if (directory != null) pb.directory(directory)
        environment?.invoke(pb.environment())
        process = pb.start()
    }

    @Volatile
    private var sawLine = false

    /**
     * Released by the first line, by [stop] and when the output ends, so the
     * first-line watchdog thread ends then instead of at its deadline.
     */
    private val watchdogDone = CountDownLatch(1)

    init {
        val t = Thread({ pump() }, threadName)
        t.isDaemon = true
        t.start()
        if (firstLineTimeoutMs > 0) {
            val w = Thread({
                val released = runCatching { watchdogDone.await(firstLineTimeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(true)
                if (!released && !sawLine && !stopped) terminate(2000)
            }, "$threadName-watchdog")
            w.isDaemon = true
            w.start()
        }
    }

    private fun pump() {
        runCatching {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    sawLine = true
                    watchdogDone.countDown()
                    if (stopped) break
                    runCatching { onLine(line) }
                }
            }
        }
        watchdogDone.countDown()
        // Close our end of stdin too; otherwise each run leaks a pipe handle.
        closeStdin()
        if (stopped) return
        val livedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        // End of stdout is not always the end of the child: one that closed
        // its stdout, or a read that failed, leaves it running with nobody
        // reading it. The supervisor takes onExit to mean the source is gone,
        // starts a replacement and never stops this run, so end it here.
        runCatching { if (!process.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) terminate(2000) }
        if (!stopped) onExit(livedMs)
    }

    /** Write one line to the child's stdin. Ignored once the child or its stdin is gone. */
    fun send(line: String) {
        synchronized(stdinLock) {
            runCatching {
                val out = process.outputStream
                out.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
        }
    }

    private fun closeStdin() {
        synchronized(stdinLock) { runCatching { process.outputStream.close() } }
    }

    /** End the child. Safe to call more than once and from any thread. */
    fun stop(graceMs: Long = 2000) {
        BlockingCheck.check("wait")
        stopped = true
        watchdogDone.countDown()
        if (stopByClosingStdin) {
            // Both waits together stay within graceMs.
            val reapMs = minOf(500L, graceMs / 2)
            closeStdin()
            val exited = runCatching { process.waitFor(graceMs - reapMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!exited) runCatching { process.destroyForcibly().waitFor(reapMs, TimeUnit.MILLISECONDS) }
        } else {
            terminate(graceMs)
        }
    }

    /**
     * End the child as a crash would: [onExit] still fires, unlike after
     * [stop]. For limits that a caller enforces itself.
     */
    fun kill() = terminate(2000)

    private fun terminate(graceMs: Long) {
        runCatching { process.destroy() }
        runCatching {
            if (!process.waitFor(graceMs, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        }
    }

    private companion object {
        /** How long a child that closed stdout may take to exit by itself. */
        const val EXIT_WAIT_MS = 500L
    }
}
