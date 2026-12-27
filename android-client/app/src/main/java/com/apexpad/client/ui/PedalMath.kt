package com.apexpad.client.ui

/**
 * Pure Kotlin, zero-allocation math for Graduated Percentage Pedals
 * (Throttle R2, Brake L2, and optional 3rd analog Clutch/Handbrake slider).
 *
 * - Enforces an 8% clamp margin at both the bottom and top of the pedal bar so reaching
 *   exact 0% and exact 100% with a sliding thumb is effortless.
 * - Provides symmetric ~1.5% Schmitt-trigger hysteresis on percentage detent crossings
 *   (25/50/75/100% or 10% fine grid) so thumb micro-jitter on a boundary never triggers
 *   repeated haptic chatter.
 */
object PedalMath {
    const val CLAMP_MARGIN_FRACTION: Float = 0.08f
    const val HYSTERESIS_BAND_PCT: Float = 1.5f
    const val HYSTERESIS_HALF_PCT: Float = HYSTERESIS_BAND_PCT * 0.5f // 0.75% each side

    /**
     * Maps vertical touch coordinate `touchY` inside `[top, bottom]` to normalized `[0.0f, 1.0f]`.
     * - When `analogEnabled == false` (Digital Mode): returns `1.0f` anywhere inside the zone.
     * - When `analogEnabled == true`: applies 8% top/bottom clamp margins and optional step snapping.
     */
    fun computePedalValue(
        touchY: Float,
        top: Float,
        bottom: Float,
        analogEnabled: Boolean,
        stepPercent: Int = 25,
        snapToSteps: Boolean = false
    ): Float {
        if (!analogEnabled) return 1.0f

        val height = bottom - top
        if (height <= 1.0f) return 0.0f

        val marginPx = height * CLAMP_MARGIN_FRACTION
        val yTop100 = top + marginPx
        val yBottom0 = bottom - marginPx
        val activeSpan = yBottom0 - yTop100
        if (activeSpan <= 1.0f) return 0.0f

        val continuous = ((yBottom0 - touchY) / activeSpan).coerceIn(0.0f, 1.0f)
        if (!snapToSteps) return continuous

        val steps = if (stepPercent == 10) 10 else 4
        val snappedIdx = (continuous * steps + 0.5f).toInt().coerceIn(0, steps)
        return snappedIdx.toFloat() / steps.toFloat()
    }

    /**
     * Pre-computes exact screen Y coordinates for each major percentage tick mark into
     * caller-owned arrays `outTickY` and `outTickPct` (ZERO allocations on hot path).
     * Returns number of ticks written (4 for 25% grid, 10 for 10% grid).
     */
    fun computeTickCoordinates(
        top: Float,
        bottom: Float,
        stepPercent: Int,
        outTickY: FloatArray,
        outTickPct: IntArray
    ): Int {
        val height = bottom - top
        val marginPx = height * CLAMP_MARGIN_FRACTION
        val yTop100 = top + marginPx
        val yBottom0 = bottom - marginPx
        val activeSpan = yBottom0 - yTop100

        val step = if (stepPercent == 10) 10 else 25
        var count = 0
        var pct = step
        while (pct <= 100 && count < outTickY.size && count < outTickPct.size) {
            val frac = pct / 100.0f
            outTickY[count] = yBottom0 - frac * activeSpan
            outTickPct[count] = pct
            count++
            pct += step
        }
        return count
    }

    /** Converts normalized pedal value [0..1] to 8-bit trigger byte [0..255]. */
    fun toTriggerByte(value: Float): Int =
        (value.coerceIn(0.0f, 1.0f) * 255.0f + 0.5f).toInt().coerceIn(0, 255)

    /** Converts normalized clutch/handbrake value [0..1] to positive 16-bit half-axis [0..32767]. */
    fun toPositiveAxis16(value: Float): Short =
        (value.coerceIn(0.0f, 1.0f) * 32767.0f + 0.5f).toInt().coerceIn(0, 32767).toShort()

    /** Converts normalized pedal value [0..1] to integer percentage [0..100] for PERCENT_LABELS lookup. */
    fun toPercentInt(value: Float): Int =
        (value.coerceIn(0.0f, 1.0f) * 100.0f + 0.5f).toInt().coerceIn(0, 100)
}

/**
 * Stateful Schmitt-trigger detent detector for one graduated pedal.
 * Pre-allocated inside each CompiledControl slot (ZERO allocations during gameplay).
 *
 * Prevents repeated haptic chatter when the player's thumb rests or trembles on a
 * tick boundary (e.g. 25%, 50%, 75%, 100%) by enforcing a 1.5% hysteresis band.
 */
class PedalDetentState {
    var currentBand: Int = 0
        private set

    fun reset() {
        currentBand = 0
    }

    /** Initializes band on touchdown without firing a spurious slide crossing. */
    fun onTouchDown(percent: Float, stepPercent: Int) {
        val step = if (stepPercent == 10) 10 else 25
        val maxBand = 100 / step
        val p = percent.coerceIn(0.0f, 100.0f)
        currentBand = if (p >= 99.5f) {
            maxBand
        } else {
            (p / step.toFloat()).toInt().coerceIn(0, maxBand - 1)
        }
    }

    /**
     * Advances band state as thumb slides to `percent` [0..100].
     * Returns `true` if a major threshold was cleanly crossed beyond hysteresis.
     */
    fun update(percent: Float, stepPercent: Int): Boolean {
        val step = if (stepPercent == 10) 10 else 25
        val maxBand = 100 / step
        val p = percent.coerceIn(0.0f, 100.0f)
        var crossed = false

        // Rising crossings: advance band when crossing (nextThreshold + 0.75%) or >= 99.5% for 100%
        while (currentBand < maxBand) {
            val nextThreshold = (currentBand + 1) * step
            val upTrigger = if (nextThreshold >= 100) {
                99.5f
            } else {
                nextThreshold.toFloat() + PedalMath.HYSTERESIS_HALF_PCT
            }
            if (p >= upTrigger) {
                currentBand++
                crossed = true
            } else {
                break
            }
        }

        // Falling crossings: drop band only when falling cleanly below (threshold - hysteresis)
        while (currentBand > 0) {
            val curThreshold = currentBand * step
            val downTrigger = if (curThreshold >= 100) {
                99.5f - PedalMath.HYSTERESIS_BAND_PCT // 98.0% -> full 1.5% hysteresis below 99.5%
            } else {
                curThreshold.toFloat() - PedalMath.HYSTERESIS_HALF_PCT
            }
            if (p <= downTrigger) {
                currentBand--
                crossed = true
            } else {
                break
            }
        }

        return crossed
    }
}
