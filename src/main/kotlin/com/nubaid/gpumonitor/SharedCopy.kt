package com.nubaid.gpumonitor

/**
 * The [PrivateCopy] that the runs of one program share in a session: made on
 * first use, removed when the session ends and no run still uses it. A run
 * that started while the session was ending therefore never has its file
 * removed under it, and never leaves it behind.
 *
 * Safe from any thread. The lock is held only for bookkeeping, never while
 * a file is written or removed, so [dispose] does not wait and may be
 * called on the event dispatch thread; removing is left to [delete], which
 * the IDE runs on a pooled thread.
 */
internal class SharedCopy(private val delete: (PrivateCopy) -> Unit = { it.delete() }) {
    private val lock = Any()
    private var copy: PrivateCopy? = null
    private var users = 0

    @Volatile
    private var disposed = false

    /**
     * The copy for one more run (call [release] when it ends), made by [make]
     * if there is none yet; null once disposed. Throws what [make] throws.
     */
    fun acquire(make: () -> PrivateCopy): PrivateCopy? {
        synchronized(lock) {
            if (disposed) return null
            copy?.let {
                users++
                return it
            }
        }
        val made = make()
        var extra: PrivateCopy? = null
        val got = synchronized(lock) {
            when {
                disposed -> { extra = made; null }
                copy != null -> { extra = made; users++; copy }
                else -> { copy = made; users++; made }
            }
        }
        extra?.let(delete)
        return got
    }

    /** A run no longer uses the copy. */
    fun release() {
        val gone = synchronized(lock) {
            users--
            if (disposed && users == 0) copy.also { copy = null } else null
        }
        gone?.let(delete)
    }

    /** No new runs; the copy is removed now, or when the last run ends. */
    fun dispose() {
        disposed = true
        val gone = synchronized(lock) { if (users == 0) copy.also { copy = null } else null }
        gone?.let(delete)
    }
}
