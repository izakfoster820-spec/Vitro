package com.izakfoster.vitro.core

/**
 * Pure time source abstraction for deterministic testing of frame pacing,
 * watchdogs, signals, and context recovery.
 */
interface Clock {
    fun monotonicNanos(): Long
    fun currentTimeMillis(): Long
}

object SystemClock : Clock {
    override fun monotonicNanos(): Long = System.nanoTime()
    override fun currentTimeMillis(): Long = System.currentTimeMillis()
}
