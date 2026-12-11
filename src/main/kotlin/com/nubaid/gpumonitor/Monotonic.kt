package com.nubaid.gpumonitor

/** Milliseconds from an arbitrary start that never go back, unlike the wall clock. */
internal object Monotonic {
    fun millis(): Long = System.nanoTime() / 1_000_000
}
