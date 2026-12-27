package com.apexpad.client.haptics

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlin.math.roundToInt

/**
 * Pure JVM-testable Smart Racing Haptic Decision Engine (v2.5 Part 2.2) + Android Vibrator driver.
 *
 * Distinct rate-limited tactile signatures (prevents motor saturation & blends cleanly with ViGEm rumble):
 *  1. Gear Shift Tick: Crisp 12ms high-amplitude tap when `SHIFT_POINT` triggers once per gear.
 *  2. Wheel Lock / Brake Lockup: Rapid pulsed shudder while braking with `wheelLockIntensity > threshold`.
 *  3. Kerb / Rumble Strip: Textured rhythmic vibration proportional to `kerbIntensity`.
 */
class SmartRacingHapticPolicy {

    enum class PulseKind {
        NONE,
        GEAR_SHIFT_TICK,
        WHEEL_LOCK_SHUDDER,
        KERB_RUMBLE
    }

    class PulseDecision(
        var kind: PulseKind = PulseKind.NONE,
        var durationMs: Long = 0L,
        var amplitude: Int = 0
    )

    var masterIntensity: Float = 0.85f // 0.0..1.0
    var shiftTickEnabled: Boolean = true
    var wheelLockEnabled: Boolean = true
    var kerbRumbleEnabled: Boolean = true

    private var lastGear: Int = -99
    private var shiftTriggeredForCurrentGear: Boolean = false
    private var lastShiftPulseMs: Long = 0L
    private var lastWheelLockPulseMs: Long = 0L
    private var lastKerbPulseMs: Long = 0L

    fun reset() {
        lastGear = -99
        shiftTriggeredForCurrentGear = false
        lastShiftPulseMs = 0L
        lastWheelLockPulseMs = 0L
        lastKerbPulseMs = 0L
    }

    /**
     * Evaluates incoming racing telemetry frame into zero-allocation `out` tactile decision.
     * Priority order: Gear Shift Tick > Wheel Lock Shudder > Kerb Rumble.
     */
    fun evaluate(
        telemetryActive: Boolean,
        gear: Int,
        isShiftPoint: Boolean,
        wheelLockIntensity: Int,
        kerbIntensity: Int,
        nowMs: Long,
        out: PulseDecision
    ): Boolean {
        out.kind = PulseKind.NONE
        out.durationMs = 0L
        out.amplitude = 0

        if (!telemetryActive || masterIntensity <= 0.02f) return false

        // Reset one-shot shift flag whenever gear changes or RPM drops below shift point
        if (gear != lastGear) {
            lastGear = gear
            shiftTriggeredForCurrentGear = false
        } else if (!isShiftPoint) {
            shiftTriggeredForCurrentGear = false
        }

        // 1. Gear Shift Tick (12ms crisp tap, strictly once per gear + 180ms anti-chatter cooldown)
        if (shiftTickEnabled && isShiftPoint && gear >= 1 && !shiftTriggeredForCurrentGear &&
            (nowMs - lastShiftPulseMs) >= SHIFT_COOLDOWN_MS
        ) {
            shiftTriggeredForCurrentGear = true
            lastShiftPulseMs = nowMs
            out.kind = PulseKind.GEAR_SHIFT_TICK
            out.durationMs = 12L
            out.amplitude = (235f * masterIntensity).roundToInt().coerceIn(24, 255)
            return true
        }

        // 2. Wheel Lock / Brake Lockup Shudder (rapid 22ms pulse every 55ms above threshold)
        if (wheelLockEnabled && wheelLockIntensity >= WHEEL_LOCK_THRESHOLD &&
            (nowMs - lastWheelLockPulseMs) >= WHEEL_LOCK_COOLDOWN_MS
        ) {
            lastWheelLockPulseMs = nowMs
            val norm = ((wheelLockIntensity - WHEEL_LOCK_THRESHOLD).toFloat() / (255 - WHEEL_LOCK_THRESHOLD).toFloat())
                .coerceIn(0.25f, 1.0f)
            out.kind = PulseKind.WHEEL_LOCK_SHUDDER
            out.durationMs = 22L
            out.amplitude = (norm * 220f * masterIntensity).roundToInt().coerceIn(28, 255)
            return true
        }

        // 3. Kerb / Rumble Strip (textured 26ms pulse every 70ms proportional to kerbIntensity)
        if (kerbRumbleEnabled && kerbIntensity >= KERB_THRESHOLD &&
            (nowMs - lastKerbPulseMs) >= KERB_COOLDOWN_MS
        ) {
            lastKerbPulseMs = nowMs
            val norm = (kerbIntensity.toFloat() / 255f).coerceIn(0.2f, 1.0f)
            out.kind = PulseKind.KERB_RUMBLE
            out.durationMs = 26L
            out.amplitude = (norm * 185f * masterIntensity).roundToInt().coerceIn(20, 255)
            return true
        }

        return false
    }

    companion object {
        const val SHIFT_COOLDOWN_MS: Long = 180L
        const val WHEEL_LOCK_COOLDOWN_MS: Long = 55L
        const val KERB_COOLDOWN_MS: Long = 70L
        const val WHEEL_LOCK_THRESHOLD: Int = 55
        const val KERB_THRESHOLD: Int = 45
    }
}

/**
 * Android Vibrator wrapper for Smart Racing Haptics (blends cleanly without blocking sensor/UI loops).
 */
class HapticTelemetryEngine(context: Context) {

    val policy = SmartRacingHapticPolicy()
    private val decision = SmartRacingHapticPolicy.PulseDecision()

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    private val hasAmplitudeControl: Boolean = vibrator?.hasAmplitudeControl() == true

    fun reset() {
        policy.reset()
    }

    fun onRacingTelemetry(
        telemetryActive: Boolean,
        gear: Int,
        isShiftPoint: Boolean,
        wheelLockIntensity: Int,
        kerbIntensity: Int,
        nowMs: Long
    ) {
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        if (!policy.evaluate(telemetryActive, gear, isShiftPoint, wheelLockIntensity, kerbIntensity, nowMs, decision)) {
            return
        }
        try {
            val amp = if (hasAmplitudeControl) decision.amplitude else VibrationEffect.DEFAULT_AMPLITUDE
            vib.vibrate(VibrationEffect.createOneShot(decision.durationMs, amp))
        } catch (_: Throwable) {
        }
    }
}
