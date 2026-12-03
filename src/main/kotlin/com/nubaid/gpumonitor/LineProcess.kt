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
 */
internal class LineProcess(
    command: List<String>,
    threadName: String,
    private val onLine: (String) -> Unit,
    private val onExit: (livedMs: Long) -> Unit,
) {
    private val startedAt = System.nanoTime()

    @Volatile
    private var stopped = false

    val process: Process = ProcessBuilder(command)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()

    init {
        val t = Thread({ pump() }, threadName)
        t.isDaemon = true
        t.start()
    }

    private fun pump() {
        runCatching {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (stopped) break
                    runCatching { onLine(line) }
                }
            }
        }
        // Close our end of stdin too; otherwise each run leaks a pipe handle.
        runCatching { process.outputStream.close() }
        if (!stopped) onExit(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt))
    }

    /** Terminate the child. Safe to call more than once and from any thread. */
    fun stop(graceMs: Long = 2000) {
        stopped = true
        runCatching { process.destroy() }
        runCatching {
            if (!process.waitFor(graceMs, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        }
    }
}
