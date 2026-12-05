package com.nubaid.gpumonitor

import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * One run of a child process that streams text lines on stdout.
 *
 * Platform-free so it can be tested against fake children.
 *
 * - stderr is discarded. Nothing ever read it, so a child that wrote more
 *   than the pipe buffer to stderr (a few KB on Windows)
 *   blocked forever on that write: no more snapshots, and since the process
 *   was still alive, no restart either.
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
) {
    private val startedAt = System.nanoTime()

    @Volatile
    private var stopped = false

    val process: Process = ProcessBuilder(command)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()

    @Volatile
    private var sawLine = false

    init {
        val t = Thread({ pump() }, threadName)
        t.isDaemon = true
        t.start()
        if (firstLineTimeoutMs > 0) {
            val w = Thread({
                runCatching { Thread.sleep(firstLineTimeoutMs) }
                if (!sawLine && !stopped) terminate(2000)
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
                    if (stopped) break
                    runCatching { onLine(line) }
                }
            }
        }
        // Close our end of stdin too; otherwise each run leaks a pipe handle.
        runCatching { process.outputStream.close() }
        if (stopped) return
        val livedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        // End of stdout is not always the end of the child: one that closed
        // its stdout, or a read that failed, leaves it running with nobody
        // reading it. The supervisor takes onExit to mean the source is gone,
        // starts a replacement and never stops this run, so end it here.
        runCatching { if (!process.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) terminate(2000) }
        if (!stopped) onExit(livedMs)
    }

    /** Terminate the child. Safe to call more than once and from any thread. */
    fun stop(graceMs: Long = 2000) {
        stopped = true
        terminate(graceMs)
    }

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
