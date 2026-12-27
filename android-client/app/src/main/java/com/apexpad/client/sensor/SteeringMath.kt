package com.apexpad.client.sensor

import com.apexpad.client.protocol.Protocol
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Built-in one-tap F1 / Racing steering presets (Part 1.2).
 */
enum class SteeringPreset(
    val displayName: String,
    val maxLockAngleDeg: Float,
    val deadzoneDeg: Float,
    val gamma: Float,
    val gain: Float,
    val oneEuroMinCutoff: Float,
    val oneEuroBeta: Float
) {
    F1_FAST(
        displayName = "F1 Fast (±30°)",
        maxLockAngleDeg = 30.0f,
        deadzoneDeg = 1.0f,
        gamma = 0.85f,
        gain = 1.30f,
        oneEuroMinCutoff = 1.8f,
        oneEuroBeta = 0.12f
    ),
    BALANCED(
        displayName = "Balanced (±45°)",
        maxLockAngleDeg = 45.0f,
        deadzoneDeg = 1.5f,
        gamma = 0.95f,
        gain = 1.15f,
        oneEuroMinCutoff = 1.5f,
        oneEuroBeta = 0.09f
    ),
    SIM_PRECISION(
        displayName = "Sim Precision (±70°)",
        maxLockAngleDeg = 70.0f,
        deadzoneDeg = 1.5f,
        gamma = 1.15f,
        gain = 1.00f,
        oneEuroMinCutoff = 1.3f,
        oneEuroBeta = 0.07f
    )
}

/**
 * Pure Kotlin, zero-allocation quaternion steering processor for F1 / Sim-Arcade Racing Mode.
 *
 * v2 Upgrades:
 *  - Faster default F1 lock: maxLockAngleDeg = 35° (range 15°..90°), gamma = 0.95 (0.5..2.0),
 *    and steeringGain multiplier = 1.2x (1.0x..2.5x) for crisp full-lock response.
 *  - Clockwise wheel rotation (turning RIGHT)       => positive angle (+deg) => +lx (+32767 at lock)
 *  - Counter-clockwise wheel rotation (turning LEFT) => negative angle (-deg) => -lx (-32768 at lock)
 *  - Pitch-independent and Gimbal-lock-free across all upright & flat-stand holding poses.
 */
class SteeringMathProcessor {
    // Tunable profile parameters (updated atomically from UI / profile load)
    @Volatile var maxLockAngleDeg: Float = 35.0f
    @Volatile var deadzoneDeg: Float = 1.5f
    @Volatile var gamma: Float = 0.95f
    @Volatile var steeringGain: Float = 1.20f
    @Volatile var pauseWhenLaidFlat: Boolean = true
    @Volatile var isFlipped180: Boolean = false
        private set

    private val filter = OneEuroFilter(minCutoff = 1.5f, beta = 0.09f, dCutoff = 1.0f)

    // Calibrated neutral reference pose
    private var calibrated: Boolean = false
    private var calibratedFlat: Boolean = false
    private var q0x: Float = 0.0f
    private var q0y: Float = 0.0f
    private var q0z: Float = 0.0f
    private var q0w: Float = 1.0f
    private var neutralRollRad: Float = 0.0f

    // Latest normalized quaternion for instant recenter()
    private var lastQx: Float = 0.0f
    private var lastQy: Float = 0.0f
    private var lastQz: Float = 0.0f
    private var lastQw: Float = 1.0f
    private var hasSample: Boolean = false
    private var lastTimestampNs: Long = 0L

    // Latest telemetry outputs (primitive volatile fields -> zero allocation reads)
    @Volatile var rawAngleDeg: Float = 0.0f
        private set
    @Volatile var filteredAngleDeg: Float = 0.0f
        private set
    @Volatile var normalizedSteering: Float = 0.0f
        private set
    @Volatile var axisLx: Short = 0
        private set
    @Volatile var isPausedFlat: Boolean = false
        private set
    @Volatile var tiltFromFlatDeg: Float = 90.0f
        private set

    fun configure(
        maxLockAngleDeg: Float,
        deadzoneDeg: Float,
        gamma: Float,
        oneEuroMinCutoff: Float,
        oneEuroBeta: Float,
        pauseWhenLaidFlat: Boolean,
        steeringGain: Float = 1.20f
    ) {
        this.maxLockAngleDeg = maxLockAngleDeg.coerceIn(15.0f, 90.0f)
        this.deadzoneDeg = deadzoneDeg.coerceIn(0.0f, 5.0f)
        this.gamma = gamma.coerceIn(0.5f, 2.0f)
        this.steeringGain = steeringGain.coerceIn(1.0f, 2.5f)
        this.pauseWhenLaidFlat = pauseWhenLaidFlat
        filter.updateParams(oneEuroMinCutoff, oneEuroBeta)
    }

    fun applyPreset(preset: SteeringPreset) {
        configure(
            maxLockAngleDeg = preset.maxLockAngleDeg,
            deadzoneDeg = preset.deadzoneDeg,
            gamma = preset.gamma,
            oneEuroMinCutoff = preset.oneEuroMinCutoff,
            oneEuroBeta = preset.oneEuroBeta,
            pauseWhenLaidFlat = pauseWhenLaidFlat,
            steeringGain = preset.gain
        )
    }

    fun setFlipped180(flipped: Boolean) {
        if (this.isFlipped180 != flipped) {
            this.isFlipped180 = flipped
            requestRecenter()
        }
    }

    fun requestRecenter() {
        if (hasSample) {
            calibrateFromQuaternion(lastQx, lastQy, lastQz, lastQw)
        } else {
            calibrated = false
        }
        filter.reset()
        rawAngleDeg = 0.0f
        filteredAngleDeg = 0.0f
        normalizedSteering = 0.0f
        axisLx = 0
    }

    fun resetAll() {
        calibrated = false
        calibratedFlat = false
        hasSample = false
        lastTimestampNs = 0L
        filter.reset()
        rawAngleDeg = 0.0f
        filteredAngleDeg = 0.0f
        normalizedSteering = 0.0f
        axisLx = 0
        isPausedFlat = false
        tiltFromFlatDeg = 90.0f
    }

    fun processQuaternion(
        qxIn: Float,
        qyIn: Float,
        qzIn: Float,
        qwIn: Float,
        timestampNs: Long
    ): Short {
        val normSq = qxIn * qxIn + qyIn * qyIn + qzIn * qzIn + qwIn * qwIn
        if (normSq < 1e-8f) return axisLx
        val invNorm = 1.0f / sqrt(normSq)
        val qx = qxIn * invNorm
        val qy = qyIn * invNorm
        val qz = qzIn * invNorm
        val qw = qwIn * invNorm

        lastQx = qx
        lastQy = qy
        lastQz = qz
        lastQw = qw
        hasSample = true

        if (!calibrated) {
            calibrateFromQuaternion(qx, qy, qz, qw)
            lastTimestampNs = timestampNs
            return 0
        }

        val dtSeconds = if (lastTimestampNs > 0L && timestampNs > lastTimestampNs) {
            ((timestampNs - lastTimestampNs) * 1e-9).toFloat()
        } else {
            0.005f
        }
        lastTimestampNs = timestampNs

        // World UP (0,0,+1) projected into device frame: u_D = R(q)^T * (0,0,1)
        val ux = 2.0f * (qx * qz - qw * qy)
        val uy = 2.0f * (qy * qz + qw * qx)
        val uz = 1.0f - 2.0f * (qx * qx + qy * qy)

        val absUz = abs(uz).coerceIn(0.0f, 1.0f)
        val tiltDeg = acos(absUz) * RAD_TO_DEG
        tiltFromFlatDeg = tiltDeg

        val angleDeg: Float
        val flatAttenuation: Float

        if (pauseWhenLaidFlat) {
            flatAttenuation = when {
                tiltDeg <= FLAT_PAUSE_FULL_DEG -> 0.0f
                tiltDeg >= FLAT_PAUSE_CLEAR_DEG -> 1.0f
                else -> (tiltDeg - FLAT_PAUSE_FULL_DEG) / (FLAT_PAUSE_CLEAR_DEG - FLAT_PAUSE_FULL_DEG)
            }
            isPausedFlat = (tiltDeg <= FLAT_PAUSE_FULL_DEG)
            angleDeg = if (tiltDeg > 5.0f) computeGravitySteeringDeg(ux, uy) else 0.0f
        } else {
            flatAttenuation = 1.0f
            isPausedFlat = false
            angleDeg = if (calibratedFlat || tiltDeg <= FLAT_TWIST_FULL_DEG) {
                computeQuaternionTwistDeg(qx, qy, qz, qw)
            } else if (tiltDeg < FLAT_TWIST_BLEND_DEG) {
                val wGrav = (tiltDeg - FLAT_TWIST_FULL_DEG) / (FLAT_TWIST_BLEND_DEG - FLAT_TWIST_FULL_DEG)
                val twist = computeQuaternionTwistDeg(qx, qy, qz, qw)
                val grav = computeGravitySteeringDeg(ux, uy)
                twist + wGrav * wrapAngleDeg(grav - twist)
            } else {
                computeGravitySteeringDeg(ux, uy)
            }
        }

        rawAngleDeg = angleDeg

        val filtered = filter.filter(angleDeg, dtSeconds)
        filteredAngleDeg = filtered

        val shaped = applyDeadzoneAndGamma(filtered, deadzoneDeg, maxLockAngleDeg, gamma, steeringGain) * flatAttenuation
        normalizedSteering = shaped

        val packed = Protocol.packAxis16(shaped)
        axisLx = packed
        return packed
    }

    private fun calibrateFromQuaternion(qx: Float, qy: Float, qz: Float, qw: Float) {
        q0x = qx
        q0y = qy
        q0z = qz
        q0w = qw

        val ux = 2.0f * (qx * qz - qw * qy)
        val uy = 2.0f * (qy * qz + qw * qx)
        val uz = 1.0f - 2.0f * (qx * qx + qy * qy)

        val absUz = abs(uz).coerceIn(0.0f, 1.0f)
        val tiltDeg = acos(absUz) * RAD_TO_DEG
        calibratedFlat = (!pauseWhenLaidFlat) && (tiltDeg < FLAT_CALIBRATION_DEG)

        neutralRollRad = if (isFlipped180) atan2(-uy, -ux) else atan2(uy, ux)
        calibrated = true
    }

    private fun computeGravitySteeringDeg(ux: Float, uy: Float): Float {
        val currentRollRad = if (isFlipped180) atan2(-uy, -ux) else atan2(uy, ux)
        return wrapAngleRad(currentRollRad - neutralRollRad) * RAD_TO_DEG
    }

    fun computeQuaternionTwistDeg(qx: Float, qy: Float, qz: Float, qw: Float): Float {
        var rw = q0w * qw + q0x * qx + q0y * qy + q0z * qz
        var rz = q0w * qz - q0x * qy + q0y * qx - q0z * qw
        if (rw < 0.0f) {
            rw = -rw
            rz = -rz
        }
        return -2.0f * atan2(rz, rw) * RAD_TO_DEG
    }

    companion object {
        private const val PI_F: Float = PI.toFloat()
        private const val TWO_PI_F: Float = (2.0 * PI).toFloat()
        private const val RAD_TO_DEG: Float = (180.0 / PI).toFloat()

        const val FLAT_PAUSE_FULL_DEG: Float = 15.0f
        const val FLAT_PAUSE_CLEAR_DEG: Float = 22.0f

        private const val FLAT_CALIBRATION_DEG: Float = 20.0f
        private const val FLAT_TWIST_FULL_DEG: Float = 18.0f
        private const val FLAT_TWIST_BLEND_DEG: Float = 24.0f

        fun wrapAngleRad(rad: Float): Float {
            var a = rad
            while (a > PI_F) a -= TWO_PI_F
            while (a < -PI_F) a += TWO_PI_F
            return a
        }

        fun wrapAngleDeg(deg: Float): Float {
            var a = deg
            while (a > 180.0f) a -= 360.0f
            while (a < -180.0f) a += 360.0f
            return a
        }

        /**
         * Pure deadzone + max-lock normalization + gamma curve + gain multiplier:
         *   y = sign(x) * clamp((( (|x| - dz) / (maxLock - dz) ) ^ gamma) * gain, 0, 1)
         * Continuous at deadzone boundary (zero jump); gain defaults to 1.0 for pure gamma math.
         */
        fun applyDeadzoneAndGamma(
            angleDeg: Float,
            deadzoneDeg: Float,
            maxLockAngleDeg: Float,
            gamma: Float,
            steeringGain: Float = 1.0f
        ): Float {
            val absAngle = abs(angleDeg)
            if (absAngle <= deadzoneDeg) return 0.0f

            val span = (maxLockAngleDeg - deadzoneDeg).coerceAtLeast(1.0f)
            val linear = ((absAngle - deadzoneDeg) / span).coerceIn(0.0f, 1.0f)
            val curved = if (gamma == 1.0f) linear else linear.pow(gamma)
            val gained = (curved * steeringGain.coerceIn(1.0f, 2.5f)).coerceIn(0.0f, 1.0f)
            return if (angleDeg >= 0.0f) gained else -gained
        }
    }
}
