package com.apexpad.client.haptics

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/**
 * Bidirectional PC Game Rumble & Tactile UI Detent Controller.
 *
 * - Supports Android 12+ VibratorManager and API 26-30 Vibrator seamlessly.
 * - Maps ViGEmBus (largeMotor, smallMotor) [0..255] to dynamic amplitude-controlled
 *   VibrationEffect.createOneShot pulses with graceful fallback on motors lacking
 *   amplitude control.
 * - Strictly prioritizes active PC game rumble over minor pedal percentage detents and
 *   button tap haptics so game force feedback is never interrupted.
 */
class HapticsController(context: Context) {

    private val vibrator: Vibrator? = resolveVibrator(context.applicationContext)
    private val hasVibrator: Boolean = vibrator?.hasVibrator() == true
    private val supportsAmplitude: Boolean = hasVibrator && (vibrator?.hasAmplitudeControl() == true)

    @Volatile var enabled: Boolean = true

    // Priority arbitration & HAL rate-limiting state (primitive fields, zero GC)
    @Volatile private var activeRumbleAmplitude: Int = 0
    @Volatile private var lastActiveRumbleMs: Long = 0L
    private var lastAppliedAmplitude: Int = 0
    private var lastAppliedUpdateMs: Long = 0L

    /** Returns true while PC game rumble is actively driving the vibration motor. */
    fun isGameRumbleActive(nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        return activeRumbleAmplitude > 0 || (nowMs - lastActiveRumbleMs) < RUMBLE_HOLD_GUARD_MS
    }

    /**
     * Applies incoming ViGEmBus dual-motor rumble (callable from the network thread).
     */
    fun applyGameRumble(largeMotor: Int, smallMotor: Int) {
        if (!hasVibrator || !enabled) return
        val vib = vibrator ?: return

        val lg = largeMotor.coerceIn(0, 255)
        val sm = smallMotor.coerceIn(0, 255)
        val nowMs = SystemClock.elapsedRealtime()

        // Weighted blend: low-frequency motor dominates heavy impacts; high-frequency motor adds crisp curb buzz
        val blended = if (lg == 0 && sm == 0) {
            0
        } else {
            val sumWeighted = (lg * 0.78f + sm * 0.52f).toInt()
            max(max(lg, (sm * 0.85f).toInt()), sumWeighted).coerceIn(1, 255)
        }

        if (blended == 0) {
            activeRumbleAmplitude = 0
            if (lastAppliedAmplitude != 0) {
                lastAppliedAmplitude = 0
                lastAppliedUpdateMs = nowMs
                try {
                    vib.cancel()
                } catch (_: SecurityException) {
                }
            }
            return
        }

        activeRumbleAmplitude = blended
        lastActiveRumbleMs = nowMs

        // Throttle redundant HAL calls if amplitude barely changed within refresh window
        val elapsed = nowMs - lastAppliedUpdateMs
        val delta = abs(blended - lastAppliedAmplitude)
        if (elapsed < MIN_HAL_UPDATE_INTERVAL_MS && delta < AMPLITUDE_CHANGE_BYPASS) {
            return
        }
        // Refresh continuous pulse before the 180ms one-shot expires
        if (delta < 8 && elapsed < CONTINUOUS_REFRESH_MS) {
            return
        }

        lastAppliedAmplitude = blended
        lastAppliedUpdateMs = nowMs

        try {
            if (supportsAmplitude) {
                // 180ms continuous window refreshed smoothly while game keeps rumble active;
                // stops immediately when game sends (0, 0) via vib.cancel().
                val amp = blended.coerceIn(12, 255)
                vib.vibrate(VibrationEffect.createOneShot(RUMBLE_PULSE_MS, amp))
            } else {
                // Fallback for legacy motors without amplitude control: duty-cycle duration scaling
                val durationMs = (20L + (blended * 100L) / 255L).coerceIn(20L, 120L)
                vib.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: SecurityException) {
            // Missing VIBRATE permission
        }
    }

    /**
     * Crisp micro-haptic detent when thumb crosses a graduated pedal percentage mark
     * (25%, 50%, 75%, 100% or 10% ticks). Automatically suppressed while PC game rumble is active.
     */
    fun playPedalDetent(hostView: View?) {
        if (!enabled) return
        if (isGameRumbleActive()) return

        if (hostView != null) {
            val handled = performViewHaptic(hostView, HapticFeedbackConstants.CLOCK_TICK)
            if (handled) return
        }

        if (hasVibrator) {
            try {
                val amp = if (supportsAmplitude) 48 else VibrationEffect.DEFAULT_AMPLITUDE
                vibrator?.vibrate(VibrationEffect.createOneShot(10L, amp))
            } catch (_: SecurityException) {
            }
        }
    }

    /**
     * Subtle tactile click for virtual DualSense buttons, paddle shifters, and D-Pad.
     * Automatically suppressed while PC game rumble is active.
     */
    fun playButtonClick(hostView: View?) {
        if (!enabled) return
        if (isGameRumbleActive()) return

        if (hostView != null) {
            val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                HapticFeedbackConstants.KEYBOARD_PRESS
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
            performViewHaptic(hostView, constant)
        }
    }

    @Suppress("DEPRECATION")
    private fun performViewHaptic(view: View, constant: Int): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            view.performHapticFeedback(constant)
        } else {
            view.performHapticFeedback(constant, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        }
    }

    /** Immediately halts any ongoing vibration (called on onPause / disconnect). */
    fun stopAll() {
        activeRumbleAmplitude = 0
        lastAppliedAmplitude = 0
        lastActiveRumbleMs = 0L
        if (hasVibrator) {
            try {
                vibrator?.cancel()
            } catch (_: SecurityException) {
            }
        }
    }

    companion object {
        private const val RUMBLE_PULSE_MS: Long = 180L
        private const val CONTINUOUS_REFRESH_MS: Long = 120L
        private const val MIN_HAL_UPDATE_INTERVAL_MS: Long = 16L
        private const val AMPLITUDE_CHANGE_BYPASS: Int = 20
        private const val RUMBLE_HOLD_GUARD_MS: Long = 60L

        @Suppress("DEPRECATION")
        private fun resolveVibrator(appContext: Context): Vibrator? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }
    }
}
