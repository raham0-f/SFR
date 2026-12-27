package com.apexpad.client.sensor

import com.apexpad.client.protocol.Protocol
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sign

enum class GyroAimMode(val wireName: String, val shortLabel: String, val displayName: String) {
    OFF("OFF", "Off", "Off"),
    ALWAYS_ON("ALWAYS_ON", "On", "Always On"),
    ADS_HOLD_L2("ADS_HOLD_L2", "L2 ADS", "ADS Hold (L2 / LT)"),
    ADS_HOLD_R1("ADS_HOLD_R1", "R1 Hold", "Hold R1 / RB");

    companion object {
        fun fromWireName(s: String?): GyroAimMode =
            entries.firstOrNull { it.wireName == s } ?: OFF

        /** Fast 1-tap cycle for the Controller Mode top-bar pill. */
        fun nextQuickMode(current: GyroAimMode): GyroAimMode = when (current) {
            OFF -> ADS_HOLD_L2
            ADS_HOLD_L2 -> ALWAYS_ON
            ALWAYS_ON -> OFF
            ADS_HOLD_R1 -> OFF
        }
    }
}

/**
 * Pure Kotlin, zero-GC Shooter Gyro Aiming engine.
 *
 * Converts calibrated Android gyroscope angular velocity (rad/s, respecting flipped180 landscape)
 * through a smooth deadzone + exponential low-pass filter + X/Y sensitivity + optional Invert-Y,
 * and additively blends the result onto the virtual right stick (`rx`, `ry`, clamped to -32768..32767)
 * so players can combine coarse thumbstick turns with pixel-precise gyro aiming simultaneously.
 */
class GyroAimController {

    @Volatile var mode: GyroAimMode = GyroAimMode.OFF
    @Volatile var sensitivityX: Float = 1.0f
    @Volatile var sensitivityY: Float = 1.0f
    @Volatile var deadzoneDps: Float = 1.5f
    @Volatile var invertY: Boolean = false

    // Filtered angular velocity (deg/s) — mutated in-place, zero GC
    private var smoothYawDps: Float = 0f
    private var smoothPitchDps: Float = 0f

    // Latest zero-GC right-stick gyro offset & blended outputs
    @Volatile var aimOffsetRx: Int = 0
        private set
    @Volatile var aimOffsetRy: Int = 0
        private set
    @Volatile var blendedRx: Short = 0
        private set
    @Volatile var blendedRy: Short = 0
        private set

    fun configure(
        mode: GyroAimMode,
        sensitivityX: Float,
        sensitivityY: Float,
        deadzoneDps: Float,
        invertY: Boolean
    ) {
        this.mode = mode
        this.sensitivityX = sensitivityX.coerceIn(0.2f, 3.0f)
        this.sensitivityY = sensitivityY.coerceIn(0.2f, 3.0f)
        this.deadzoneDps = deadzoneDps.coerceIn(0.5f, 8.0f)
        this.invertY = invertY
        if (mode == GyroAimMode.OFF) {
            reset()
        }
    }

    fun reset() {
        smoothYawDps = 0f
        smoothPitchDps = 0f
        aimOffsetRx = 0
        aimOffsetRy = 0
        blendedRx = 0
        blendedRy = 0
    }

    /** Evaluates whether gyro aiming should currently inject right-stick aim based on activation mode. */
    fun isActive(buttonsBitmask: Int, l2: Int): Boolean = when (mode) {
        GyroAimMode.OFF -> false
        GyroAimMode.ALWAYS_ON -> true
        GyroAimMode.ADS_HOLD_L2 -> l2 >= L2_ADS_THRESHOLD
        GyroAimMode.ADS_HOLD_R1 -> (buttonsBitmask and Protocol.BTN_R1) != 0
    }

    /**
     * Processes one gyroscope sample in Android sensor frame (`rad/s`).
     *
     * Handheld landscape mapping (`SCREEN_ORIENTATION_LANDSCAPE`):
     *  - Turning phone RIGHT around vertical axis -> negative gx -> positive `+rx` (aim right).
     *  - Tilting back camera UP -> positive gy -> positive `+ry` (aim up; negated if `invertY == true`).
     *  - When `flipped180 == true` (`REVERSE_LANDSCAPE`), both axes flip sign cleanly.
     */
    fun processGyroRadPerSec(
        gxRad: Float,
        gyRad: Float,
        @Suppress("UNUSED_PARAMETER") gzRad: Float,
        flipped180: Boolean,
        active: Boolean
    ) {
        if (!active || mode == GyroAimMode.OFF) {
            smoothYawDps = 0f
            smoothPitchDps = 0f
            aimOffsetRx = 0
            aimOffsetRy = 0
            return
        }

        val flipSign = if (flipped180) -1.0f else 1.0f
        val rawYawDps = -gxRad * RAD_TO_DEG * flipSign
        val rawPitchDps = gyRad * RAD_TO_DEG * flipSign * (if (invertY) -1.0f else 1.0f)

        // Crisp low-lag exponential smoothing (alpha = 0.45) to filter sensor noise without sluggishness
        smoothYawDps += (rawYawDps - smoothYawDps) * SMOOTH_ALPHA
        smoothPitchDps += (rawPitchDps - smoothPitchDps) * SMOOTH_ALPHA

        val dz = deadzoneDps
        val effYaw = applySoftDeadzone(smoothYawDps, dz)
        val effPitch = applySoftDeadzone(smoothPitchDps, dz)

        val normX = ((effYaw / BASE_DPS_FULL_DEFLECTION) * sensitivityX).coerceIn(-1.0f, 1.0f)
        val normY = ((effPitch / BASE_DPS_FULL_DEFLECTION) * sensitivityY).coerceIn(-1.0f, 1.0f)

        aimOffsetRx = Protocol.packAxis16(normX).toInt()
        aimOffsetRy = Protocol.packAxis16(normY).toInt()
    }

    /**
     * Additively blends the current gyro aim offset onto the virtual right thumbstick `(baseRx, baseRy)`,
     * clamped safely to signed 16-bit XInput range (`-32768..32767`) with ZERO heap allocations.
     */
    fun blendOntoRightStick(baseRx: Short, baseRy: Short) {
        val sumX = baseRx.toInt() + aimOffsetRx
        val sumY = baseRy.toInt() + aimOffsetRy
        blendedRx = sumX.coerceIn(-32768, 32767).toShort()
        blendedRy = sumY.coerceIn(-32768, 32767).toShort()
    }

    private fun applySoftDeadzone(value: Float, deadzone: Float): Float {
        val mag = abs(value)
        return if (mag <= deadzone) 0f else sign(value) * (mag - deadzone)
    }

    companion object {
        private const val RAD_TO_DEG: Float = (180.0 / PI).toFloat()
        private const val SMOOTH_ALPHA: Float = 0.45f
        private const val BASE_DPS_FULL_DEFLECTION: Float = 150.0f
        const val L2_ADS_THRESHOLD: Int = 24
    }
}
