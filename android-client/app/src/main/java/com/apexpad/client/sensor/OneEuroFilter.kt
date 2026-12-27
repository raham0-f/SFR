package com.apexpad.client.sensor

import kotlin.math.PI
import kotlin.math.abs

/**
 * Zero-allocation implementation of the 1€ (One-Euro) adaptive low-pass filter
 * (Casiez, Roussel, Vogel — CHI 2012).
 *
 * Smoothly suppresses hand micro-tremors on F1 straights (low velocity -> cutoff ~ minCutoff)
 * while raising cutoff frequency dynamically during fast counter-steering (high velocity ->
 * minimal phase lag).
 */
class OneEuroFilter(
    minCutoff: Float = 1.5f,
    beta: Float = 0.08f,
    dCutoff: Float = 1.0f
) {
    var minCutoff: Float = minCutoff.coerceAtLeast(0.01f)
        private set
    var beta: Float = beta.coerceAtLeast(0.0f)
        private set
    var dCutoff: Float = dCutoff.coerceAtLeast(0.01f)
        private set

    private var initialized: Boolean = false
    private var xPrev: Float = 0.0f
    private var dxPrev: Float = 0.0f

    fun updateParams(minCutoff: Float, beta: Float, dCutoff: Float = 1.0f) {
        this.minCutoff = minCutoff.coerceAtLeast(0.01f)
        this.beta = beta.coerceAtLeast(0.0f)
        this.dCutoff = dCutoff.coerceAtLeast(0.01f)
    }

    fun reset() {
        initialized = false
        xPrev = 0.0f
        dxPrev = 0.0f
    }

    /**
     * Filters a new sample `x` arriving `dtSeconds` after the previous sample.
     * Performs ZERO heap allocations.
     */
    fun filter(x: Float, dtSeconds: Float): Float {
        if (!initialized) {
            xPrev = x
            dxPrev = 0.0f
            initialized = true
            return x
        }

        // Guard against duplicate timestamps or long pauses without NaN/Infinity
        val dt = dtSeconds.coerceIn(0.0002f, 0.25f)

        val rawDx = (x - xPrev) / dt
        val alphaD = smoothingFactor(dt, dCutoff)
        val dxHat = alphaD * rawDx + (1.0f - alphaD) * dxPrev

        val adaptiveCutoff = minCutoff + beta * abs(dxHat)
        val alphaX = smoothingFactor(dt, adaptiveCutoff)
        val xHat = alphaX * x + (1.0f - alphaX) * xPrev

        xPrev = xHat
        dxPrev = dxHat
        return xHat
    }

    private fun smoothingFactor(dt: Float, cutoffHz: Float): Float {
        val tau = 1.0f / (TWO_PI * cutoffHz)
        return dt / (dt + tau)
    }

    companion object {
        private const val TWO_PI: Float = (2.0 * PI).toFloat()
    }
}
