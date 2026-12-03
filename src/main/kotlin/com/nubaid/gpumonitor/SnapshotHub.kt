package com.nubaid.gpumonitor

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Listeners, the latest snapshot, and who may publish it.
 *
 * Platform-free so it can be tested without an IDE.
 *
 * - A listener says through [Listener.wantsProcesses] whether it needs the
 *   per-process table *right now*. The dashboard answers "only while it is
 *   on screen"; before, a dashboard that had been opened once kept asking
 *   for the table until its project closed, so Linux kept paying for a
 *   second `nvidia-smi` spawn every sample.
 * - Every run of a source publishes through its own [Run]. Once the run is
 *   closed nothing it still had in flight (a poll that was mid-`nvidia-smi`,
 *   a line the collector had already written) can reach [latest] or the
 *   listeners, so a stopped source cannot put a reading back after
 *   [clear] removed it.
 */
internal class SnapshotHub {

    companion object {
        /** What [clear] delivers: no adapters, which the widget shows as "n/a". */
        val NO_READING = GpuSnapshot()
    }

    class Listener(val wantsProcesses: () -> Boolean, val onSnapshot: (GpuSnapshot) -> Unit)

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var latest: GpuSnapshot? = null
        private set

    fun add(l: Listener) {
        listeners.add(l)
    }

    fun remove(l: Listener) {
        listeners.remove(l)
    }

    fun hasListeners(): Boolean = listeners.isNotEmpty()

    fun wantsProcesses(): Boolean = listeners.any { runCatching { it.wantsProcesses() }.getOrDefault(false) }

    /**
     * Forget the last reading and tell the listeners there is none; called
     * once a source has stopped. Resetting [latest] alone only helped the next
     * listener: an open status bar and dashboard kept the last figures on
     * screen, as if live, after the supervisor gave up on a crashing collector.
     */
    fun clear() {
        latest = null
        for (l in listeners) runCatching { l.onSnapshot(NO_READING) }
    }

    fun removeAll() {
        listeners.clear()
    }

    fun newRun(): Run = Run()

    inner class Run : AutoCloseable {
        private val lock = Any()
        private var open = true

        fun publish(snap: GpuSnapshot) {
            // Delivered under the lock so close() returns only after the
            // last delivery; listeners just queue an EDT repaint.
            synchronized(lock) {
                if (!open) return
                latest = snap
                for (l in listeners) runCatching { l.onSnapshot(snap) }
            }
        }

        override fun close() {
            synchronized(lock) { open = false }
        }
    }
}
