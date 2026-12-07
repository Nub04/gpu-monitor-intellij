package com.nubaid.gpumonitor

/**
 * Marks the places that wait, start a process, hash or delete files, none of
 * which may run on the IDE's event dispatch thread. The service points
 * [hook] at the platform's "not on the EDT" assertion in internal and test
 * mode; otherwise it is null and costs nothing. Platform-free.
 */
internal object BlockingCheck {
    @Volatile
    var hook: ((what: String) -> Unit)? = null

    fun check(what: String) {
        hook?.invoke(what)
    }
}
