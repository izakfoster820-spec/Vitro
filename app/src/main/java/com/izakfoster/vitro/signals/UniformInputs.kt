package com.izakfoster.vitro.signals

/**
 * Immutable per-frame snapshot of live engine signal uniforms written from
 * UI/service threads and read lock-free via an `@Volatile` reference on the
 * render thread.
 */
data class UniformInputs(
    val gyroX: Float = 0f,
    val gyroY: Float = 0f,
    val scroll: Float = 0.5f,
    val lockState: Float = 1f,
    val unlockPulse: Float = 0f,
    val screenOnTime: Float = 0f,
    val physicsX: Float = 0f,
    val physicsY: Float = 0f,
) {
    companion object {
        val Neutral = UniformInputs()
    }
}
