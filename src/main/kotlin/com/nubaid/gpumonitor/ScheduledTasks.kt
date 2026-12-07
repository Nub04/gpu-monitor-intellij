package com.nubaid.gpumonitor

import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Tasks the plugin puts on a scheduler it does not own (the IDE's shared
 * one), kept so that [cancelAll] can cancel every one still pending when the
 * plugin is disposed. Nothing is scheduled after that, so no task of the
 * plugin's is left on the scheduler, holding its classes, once it is
 * unloaded. Platform-free.
 */
internal class ScheduledTasks(private val scheduler: ScheduledExecutorService) {
    private val lock = Any()

    /** Each pending task, and whether cancelling it interrupts a run under way. */
    private val live = HashMap<Future<*>, Boolean>()
    private var closed = false

    /** [task] once, after [delayMs]. Closing the result cancels it. Does nothing after [cancelAll]. */
    fun once(delayMs: Long, task: () -> Unit): AutoCloseable =
        add(interrupt = false) { scheduler.schedule(Runnable { task() }, delayMs, TimeUnit.MILLISECONDS) }

    /**
     * [task] now, then [periodMs] after each run ends. Closing the result
     * cancels it and interrupts a run under way. Does nothing after [cancelAll].
     */
    fun repeat(periodMs: Long, task: () -> Unit): AutoCloseable =
        add(interrupt = true) { scheduler.scheduleWithFixedDelay({ task() }, 0, periodMs, TimeUnit.MILLISECONDS) }

    private fun add(interrupt: Boolean, schedule: () -> Future<*>): AutoCloseable {
        val f = synchronized(lock) {
            if (closed) return AutoCloseable {}
            live.keys.removeIf { it.isDone }
            // The IDE's scheduler refuses work only while the IDE shuts down.
            val f = try { schedule() } catch (_: RejectedExecutionException) { return AutoCloseable {} }
            live[f] = interrupt
            f
        }
        return AutoCloseable {
            f.cancel(interrupt)
            synchronized(lock) { live.remove(f) }
        }
    }

    /** Cancel every pending task; nothing is scheduled from now on. */
    fun cancelAll() {
        val all = synchronized(lock) {
            closed = true
            HashMap(live).also { live.clear() }
        }
        for ((f, interrupt) in all) f.cancel(interrupt)
    }
}
