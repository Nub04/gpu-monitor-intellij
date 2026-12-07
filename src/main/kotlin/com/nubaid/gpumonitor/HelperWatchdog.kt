package com.nubaid.gpumonitor

/**
 * The helper's start-up limits, as GPU Monitor for VS Code sets them.
 *
 * gpumon prints a counter-free first line before it reads any counter, then
 * its first snapshot with counter data; only from then on does it count as
 * working. Later counter-free lines, which it sends when its GPU counter query
 * could not be opened, do not count. Until then a limit is armed:
 * - from the start, [firstMs] for the first line;
 * - after it, [readingMs] more for the first counter reading, counted from
 *   the start ([firstMs] + [readingMs]) but never less than [readingMs]
 *   from the first line.
 * A helper that reaches a limit is ended through [onLimit] with the reason;
 * at the counter-reading limit, after [counterFree], the reason says that
 * its GPU performance counters could not be read.
 * A limit that fires more than 5 s after it was due (the computer was asleep
 * or busy) is given one more full wait instead, since the helper had no time
 * to run. Times come from [clock], monotonic milliseconds. Platform-free.
 */
internal class HelperWatchdog(
    private val firstMs: Long,
    private val readingMs: Long,
    private val clock: () -> Long,
    private val schedule: (delayMs: Long, task: () -> Unit) -> AutoCloseable,
    private val log: (String) -> Unit,
    private val onLimit: (reason: String) -> Unit,
) {
    private val lock = Any()
    private var startedAt = 0L
    private var over = false
    private var armed: AutoCloseable? = null
    private var token = 0
    private var counterFree = false

    fun started() = synchronized(lock) {
        startedAt = clock()
        arm(firstMs, "sent no snapshot within ${secs(firstMs)} and was ended", "first-snapshot", again = false)
    }

    /** The counter-free first line came. */
    fun firstSnapshot() {
        synchronized(lock) {
            if (over) return
            val ms = maxOf(readingMs, startedAt + firstMs + readingMs - clock())
            arm(ms, "sent no counter reading within ${secs(firstMs + readingMs)} and was ended", "counter-reading", again = false)
        }
    }

    /** A line after the first came without counter data; the limit still runs. */
    fun counterFree() = synchronized(lock) { counterFree = true }

    /** The first snapshot with counter data came: no limit from now on. */
    fun working() = stop()

    /** The helper ended or was stopped. */
    fun ended() = stop()

    private fun stop() = synchronized(lock) {
        over = true
        token++
        armed?.close()
        armed = null
    }

    private fun arm(ms: Long, reason: String, kind: String, again: Boolean) {
        armed?.close()
        val mine = ++token
        val due = clock() + ms
        armed = schedule(ms) { fired(mine, due, ms, reason, kind, again) }
    }

    private fun fired(mine: Int, due: Long, ms: Long, reason: String, kind: String, again: Boolean) {
        val why = synchronized(lock) {
            if (over || mine != token) return
            val late = clock() - due
            if (!again && late > LATE_MS) {
                log("gpumon.exe $kind limit fired ${late / 1000} s late (the computer was asleep or busy); waiting once more")
                arm(ms, reason, kind, again = true)
                return
            }
            over = true
            armed = null
            if (kind == "counter-reading" && counterFree) {
                "sent snapshots but no GPU counter reading within ${secs(firstMs + readingMs)} and was ended: its GPU performance counters could not be read"
            } else {
                reason
            }
        }
        onLimit(why)
    }

    private fun secs(ms: Long) = "${(ms + 500) / 1000} s"

    companion object {
        const val LATE_MS = 5_000L
    }
}
