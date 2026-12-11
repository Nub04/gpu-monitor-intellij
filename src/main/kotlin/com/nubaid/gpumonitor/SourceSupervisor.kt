package com.nubaid.gpumonitor

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Owns the lifetime of the sampling source: the Windows collector process,
 * or the Linux/macOS poller.
 *
 * - The source runs only while [hasDemand] is true. When the last listener
 *   goes away (every project closed, IDE left on the welcome screen) it is
 *   stopped after [idleStopMs]; before, the collector kept sampling for the
 *   rest of the session with nobody to show the numbers to.
 * - A source that ends on its own is restarted with exponential backoff, and
 *   given up on after [maxRestarts] consecutive failures. A run that lasted
 *   [healthyRunMs] counts as healthy, so the count starts over. (Previously
 *   any single snapshot reset the count, so a collector that printed one
 *   line and died was retried every 5 s forever.) When demand drops to zero
 *   (every project closed) the count and a give-up are forgotten, so
 *   reopening a project tries again.
 * - [onStopped] runs whenever no source is running and none is about to be
 *   restarted: idle stop, dispose, a crash with nobody listening, giving up.
 * - Every start gets a generation number. Exit callbacks and late launches
 *   from an older generation are ignored or closed, so a stop or dispose can
 *   never be followed by a source nobody will close.
 *
 * Platform-free so the lifecycle can be tested with a plain scheduler.
 */
internal class SourceSupervisor(
    private val scheduler: ScheduledExecutorService,
    private val hasDemand: () -> Boolean,
    /** Start a source. It must call `exited` if it ends by itself. Null means it failed to start. */
    private val launch: (exited: (livedMs: Long) -> Unit) -> AutoCloseable?,
    private val onStopped: () -> Unit = {},
    private val log: (String) -> Unit = {},
    private val idleStopMs: Long = IDLE_STOP_MS,
    private val maxRestarts: Int = MAX_RESTARTS,
    private val healthyRunMs: Long = HEALTHY_RUN_MS,
    private val restartDelay: (attempt: Int) -> Long = { restartDelayMs(it) },
) {
    companion object {
        const val IDLE_STOP_MS = 60_000L
        const val MAX_RESTARTS = 8
        const val HEALTHY_RUN_MS = 5 * 60_000L

        /** 5 s, 10 s, 20 s ... capped at 5 minutes. */
        fun restartDelayMs(attempt: Int): Long =
            minOf(5_000L shl (attempt - 1).coerceIn(0, 16), 300_000L)
    }

    private val lock = Any()
    private var generation = 0
    private var running: AutoCloseable? = null
    private var starting = false
    private var startFuture: ScheduledFuture<*>? = null
    private var idleFuture: ScheduledFuture<*>? = null
    private var failures = 0
    private var gaveUp = false
    private var disposed = false

    /** True while a source is running or about to be started. For tests and diagnostics. */
    val isActive: Boolean get() = synchronized(lock) { running != null || starting }

    /**
     * Call after every listener change. [hasDemand] is read under the lock,
     * so whichever change is processed last decides; two racing calls cannot
     * leave the source stopped while someone is listening.
     */
    fun demandChanged() {
        synchronized(lock) {
            if (disposed) return
            if (hasDemand()) {
                idleFuture?.cancel(false)
                idleFuture = null
                if (running == null && !starting && !gaveUp) scheduleStartLocked(0)
            } else {
                // Nobody is listening: whoever comes next has asked afresh.
                failures = 0
                gaveUp = false
                if (idleFuture == null && (running != null || starting)) {
                    idleFuture = scheduler.schedule({ stopAll(dispose = false) }, idleStopMs, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    private fun scheduleStartLocked(delayMs: Long) {
        starting = true
        val gen = ++generation
        startFuture = scheduler.schedule({ start(gen) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun start(gen: Int) {
        synchronized(lock) {
            if (gen != generation) return
            if (disposed || !hasDemand()) {
                starting = false
                return
            }
        }
        val handle = try {
            launch { lived -> exited(gen, lived) }
        } catch (e: Exception) {
            log("GPU source failed to start: $e")
            null
        }
        var discard: AutoCloseable? = null
        var failed = false
        synchronized(lock) {
            if (disposed || gen != generation) {
                // Stopped, disposed, or already exited and rescheduled while launching.
                discard = handle
            } else {
                starting = false
                if (handle == null) failed = true else running = handle
            }
        }
        discard?.let { runCatching { it.close() } }
        if (failed) exited(gen, 0)
    }

    private fun exited(gen: Int, livedMs: Long) {
        synchronized(lock) {
            if (disposed || gen != generation) return
            running = null
            failures = if (livedMs >= healthyRunMs) 1 else failures + 1
            if (failures <= maxRestarts && hasDemand()) {
                val delay = restartDelay(failures)
                log("GPU source exited; retrying in ${delay / 1000}s (attempt $failures)")
                scheduleStartLocked(delay)
                return
            }
            if (failures > maxRestarts) {
                gaveUp = true
                log("GPU source exited $failures times in a row; giving up until every project is closed")
            }
            starting = false
            // Invalidate this run: a launch that has not returned yet (the
            // source died inside it) must discard its handle rather than keep
            // a dead source as the running one, which would block every
            // later start.
            generation++
            idleFuture?.cancel(false)
            idleFuture = null
        }
        // Nothing runs and nothing is pending: drop the last reading.
        onStopped()
    }

    private fun stopAll(dispose: Boolean) {
        val h: AutoCloseable?
        synchronized(lock) {
            if (dispose) disposed = true
            idleFuture?.cancel(false)
            idleFuture = null
            if (!dispose && (disposed || hasDemand())) return
            h = running
            running = null
            starting = false
            generation++ // invalidates a queued start and the old run's exit callback
            startFuture?.cancel(false)
            startFuture = null
        }
        h?.let { runCatching { it.close() } }
        // Also when nothing was running: a crashed run whose restart was still
        // pending leaves its last reading behind too.
        onStopped()
    }

    /** Stop for good. Blocks until the running source (if any) has been closed. */
    fun dispose() = stopAll(dispose = true)

    /**
     * Stop for good without waiting: nothing starts any more, a queued start
     * and the running source's exit report are ignored, and the running
     * source (null if none) is returned for the caller to close on a thread
     * where waiting is allowed.
     */
    fun detach(): AutoCloseable? {
        val h: AutoCloseable?
        synchronized(lock) {
            disposed = true
            idleFuture?.cancel(false)
            idleFuture = null
            h = running
            running = null
            starting = false
            generation++
            startFuture?.cancel(false)
            startFuture = null
        }
        onStopped()
        return h
    }
}
