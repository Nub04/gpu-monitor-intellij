package com.nubaid.gpumonitor

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Outcome of one short-lived command.
 *
 * [notFound]: the program could not be started at all, a fact about this
 * machine. [interrupted]: our own thread was interrupted (the poller was
 * stopped), which says nothing about the command and must not count as a
 * failure of it.
 */
internal class CmdResult(
    val out: String?,
    val notFound: Boolean = false,
    val interrupted: Boolean = false,
    val timedOut: Boolean = false,
)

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
 *
 * Platform-free (the reader runs on [readerPool]) so it can be tested
 * against fake children.
 */
internal fun runCmd(readerPool: ExecutorService, timeoutMs: Long, vararg cmd: String): CmdResult {
    // A bare name would be looked up on PATH (and on Windows in the current directory first).
    require(cmd.isNotEmpty() && java.io.File(cmd[0]).isAbsolute) { "not an absolute program path: ${cmd.firstOrNull()}" }
    BlockingCheck.check("start")
    val p = try {
        ProcessBuilder(*cmd)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    } catch (_: IOException) {
        return CmdResult(null, notFound = true)
    }
    return try {
        // Drain stdout on another thread so waitFor can enforce a real deadline.
        val reader = readerPool.submit<String> {
            p.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        }
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            reader.cancel(true)
            return CmdResult(null, timedOut = true)
        }
        val out = runCatching { reader.get(2, TimeUnit.SECONDS) }.getOrNull()
        CmdResult(if (p.exitValue() == 0) out else null)
    } catch (_: InterruptedException) {
        // The poller is being stopped. Keep the flag for the caller's loop.
        Thread.currentThread().interrupt()
        CmdResult(null, interrupted = true)
    } catch (_: Exception) {
        CmdResult(null)
    } finally {
        // Covers the timeout branch, the interrupt, and any exception above.
        if (p.isAlive) runCatching { p.destroyForcibly() }
    }
}

/**
 * When to run `nvidia-smi` again after it failed.
 *
 * - Absent (AMD/Intel-only Linux, every Mac): never again this session.
 * - Present but failing (driver not loaded, wedged GPU): back off 30 s,
 *   1 min, ... 10 min. One 8 s timeout used to switch NVIDIA readings off
 *   until the IDE restarted.
 * - Interrupted because the poller was stopped: not a failure at all.
 *   Before, an idle stop that landed mid-call started a 30 s back-off, so
 *   NVIDIA readings were missing for up to 30 s after the next start.
 */
internal class NvidiaSmiBackoff {
    @Volatile
    var missing = false
        private set

    @Volatile
    private var retryAt = 0L
    private var backoffMs = 0L

    fun mayRun(now: Long): Boolean = !missing && now >= retryAt

    @Synchronized
    fun record(r: CmdResult, now: Long) {
        when {
            r.notFound -> missing = true
            r.interrupted -> {}
            r.out == null -> {
                backoffMs = (backoffMs * 2).coerceIn(MIN_MS, MAX_MS)
                retryAt = now + backoffMs
            }
            else -> {
                backoffMs = 0L
                retryAt = 0L
            }
        }
    }

    companion object {
        const val MIN_MS = 30_000L
        const val MAX_MS = 600_000L
    }
}
