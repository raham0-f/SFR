package com.apexpad.client.model

/**
 * Pure Kotlin, JVM-testable controller governing the Dual Presentation Modes of PC Monitor (v2.4 Part 4):
 *
 *  - Mode A (Normal Full-Visual In-App Dashboard — Default):
 *      * Normal user brightness (-1f override), normal display refresh rate, full Light/Dark theme +
 *        procedural micro-textures, smooth exponential lerp gauges, 60-sample sparklines.
 *  - Mode B (Optional Ultra-Low-Power "Eco Desk Stand" / Android DreamService Screen Saver):
 *      * Pure #000000 matte background (zero grain brush), strict 1 Hz event-driven redraw (zero
 *        Choreographer / continuous GPU loop), lowest hardware refresh rate (30Hz/48Hz/60Hz),
 *        ultra-low IPS backlight dim floor (default 0.06f, adjustable 0.02f..0.40f) with 5-second
 *        Double-Tap-to-Peek brightness boost, subtle ±2px anti-burn-in pixel shift every 60 seconds,
 *        and completely disabled motion sensors.
 */
class EcoStandController {

    var isEcoStandMode: Boolean = false
        private set

    var dimBrightnessFloor: Float = DEFAULT_DIM_FLOOR
        set(value) {
            field = value.coerceIn(MIN_DIM_FLOOR, MAX_DIM_FLOOR)
        }

    var peekUntilMs: Long = 0L
        private set

    var isStandTouchLocked: Boolean = false
        private set

    fun enterEcoStandMode(nowMs: Long = 0L) {
        isEcoStandMode = true
        peekUntilMs = 0L
        (nowMs)
    }

    fun exitEcoStandMode() {
        isEcoStandMode = false
        peekUntilMs = 0L
        isStandTouchLocked = false
    }

    fun toggleEcoStandMode(): Boolean {
        if (isEcoStandMode) exitEcoStandMode() else enterEcoStandMode()
        return isEcoStandMode
    }

    fun setStandTouchLocked(locked: Boolean) {
        isStandTouchLocked = isEcoStandMode && locked
    }

    /** Double-tap anywhere in Eco Stand Mode boosts brightness smoothly for 5 seconds, then auto-dims. */
    fun triggerPeek(nowMs: Long): Boolean {
        if (!isEcoStandMode) return false
        peekUntilMs = nowMs + PEEK_DURATION_MS
        return true
    }

    fun isPeekActive(nowMs: Long): Boolean =
        isEcoStandMode && peekUntilMs > 0L && nowMs < peekUntilMs

    /** Strict 1 Hz event-driven redraw in Mode B (zero continuous GPU animation loop!). */
    fun shouldUseStrictEventDriven1HzRedraw(): Boolean = isEcoStandMode

    /** Motion sensors (gyro/accel) are ALWAYS off in Monitor / Desk Stand modes to save power. */
    fun shouldDisableMotionSensors(): Boolean = true

    /** Returns -1f (BRIGHTNESS_OVERRIDE_NONE) in Mode A, peek brightness during 5s peek, or dim floor in Mode B. */
    fun effectiveWindowBrightness(nowMs: Long): Float {
        if (!isEcoStandMode) return -1.0f
        return if (isPeekActive(nowMs)) PEEK_BRIGHTNESS else dimBrightnessFloor
    }

    /** Subtle ±2px pixel shift every 60 seconds in Mode B to protect AMOLED panels against burn-in. */
    fun computeBurnInShiftPx(nowMs: Long): Pair<Int, Int> {
        if (!isEcoStandMode) return 0 to 0
        val step = ((nowMs / BURN_IN_SHIFT_PERIOD_MS) % 8L).toInt()
        return when (step) {
            0 -> 0 to 0
            1 -> 2 to 0
            2 -> 2 to 2
            3 -> 0 to 2
            4 -> -2 to 2
            5 -> -2 to 0
            6 -> -2 to -2
            else -> 0 to -2
        }
    }

    companion object {
        const val MIN_DIM_FLOOR: Float = 0.02f
        const val MAX_DIM_FLOOR: Float = 0.40f
        const val DEFAULT_DIM_FLOOR: Float = 0.06f
        const val PEEK_BRIGHTNESS: Float = 0.55f
        const val PEEK_DURATION_MS: Long = 5_000L
        const val BURN_IN_SHIFT_PERIOD_MS: Long = 60_000L

        /**
         * Selects the display mode index matching the current resolution with the LOWEST supported
         * hardware refresh rate >= 24 Hz (e.g., 30Hz / 48Hz / 60Hz on DynamicSwitch IPS LCDs like Poco X3 GT).
         */
        fun selectLowestRefreshModeIndex(
            widths: IntArray,
            heights: IntArray,
            refreshRatesHz: FloatArray,
            currentWidth: Int,
            currentHeight: Int
        ): Int {
            var bestIdx = -1
            var bestHz = Float.MAX_VALUE
            val n = minOf(widths.size, heights.size, refreshRatesHz.size)
            for (i in 0 until n) {
                if (widths[i] != currentWidth || heights[i] != currentHeight) continue
                val hz = refreshRatesHz[i]
                if (hz >= 24f && hz < bestHz) {
                    bestHz = hz
                    bestIdx = i
                }
            }
            return bestIdx
        }
    }
}
