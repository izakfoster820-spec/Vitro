package com.izakfoster.vitro.core

/**
 * Pure monotonic timestamp source abstraction (`CLOCK_BOOTTIME`-compatible on Android).
 * Implementations must return timestamps from a single consistent monotonic domain.
 */
fun interface MonotonicClock {
    fun monotonicNanos(): Long
}

/**
 * Pure time source abstraction for deterministic testing of frame pacing,
 * watchdogs, signals, and context recovery.
 */
interface Clock : MonotonicClock {
    override fun monotonicNanos(): Long
    fun currentTimeMillis(): Long
}

object SystemClock : Clock {
    override fun monotonicNanos(): Long = System.nanoTime()
    override fun currentTimeMillis(): Long = System.currentTimeMillis()
}

/**
 * Wrap-safe monotonic timestamp comparisons and conversions using signed subtraction.
 */
object MonotonicTime {
    const val NANOS_PER_MS: Long = 1_000_000L

    fun isAtOrAfter(a: Long, b: Long): Boolean = (a - b) >= 0L
    fun isAfter(a: Long, b: Long): Boolean = (a - b) > 0L
    fun isBefore(a: Long, b: Long): Boolean = (a - b) < 0L
    fun isAtOrBefore(a: Long, b: Long): Boolean = (a - b) <= 0L
    fun elapsedNanos(startNanos: Long, endNanos: Long): Long = endNanos - startNanos
    fun msToNanos(ms: Long): Long = ms * NANOS_PER_MS
}
