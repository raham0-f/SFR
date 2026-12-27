package com.apexpad.client.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.apexpad.client.protocol.Protocol
import kotlin.math.PI
import kotlin.math.sqrt

/**
 * Hardware sensor driver feeding SteeringMathProcessor and optional 6-axis DSU IMU fields.
 *
 * Uses Sensor.TYPE_GAME_ROTATION_VECTOR (gyro + accel fusion, NO magnetometer interference near laptops)
 * on a dedicated high-priority HandlerThread so sensor callbacks never contend with the UI thread.
 *
 * Hot-path contract: onSensorChanged performs ZERO heap allocations.
 */
class SteeringSensorEngine(context: Context) : SensorEventListener {

    interface SteeringOutputListener {
        /** Invoked directly on the high-priority sensor thread with zero allocations. */
        fun onSteeringUpdated(
            lx: Short,
            gyroX: Short,
            gyroY: Short,
            gyroZ: Short,
            accelX: Short,
            accelY: Short,
            accelZ: Short
        )
    }

    interface ControllerImuListener {
        /** Invoked directly on the sensor thread in PS5 Controller Mode for Gyro Aiming + DSU. */
        fun onControllerImuUpdated(
            gyroX: Short,
            gyroY: Short,
            gyroZ: Short,
            accelX: Short,
            accelY: Short,
            accelZ: Short
        )
    }

    private val sensorManager: SensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val gameRotSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) // Graceful fallback on rare devices
    private val gyroSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    val math: SteeringMathProcessor = SteeringMathProcessor()
    val gyroAim: GyroAimController = GyroAimController()

    @Volatile var outputListener: SteeringOutputListener? = null
    @Volatile var controllerImuListener: ControllerImuListener? = null
    @Volatile private var running: Boolean = false
    @Volatile private var steeringFusionActive: Boolean = false
    @Volatile private var streamRawImu: Boolean = true
    @Volatile private var latestButtonsForGyro: Int = 0
    @Volatile private var latestL2ForGyro: Int = 0

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    // Packed 6-axis IMU snapshot for Cemuhook DSU (updated in-place, zero allocations)
    @Volatile var packedGyroX: Short = 0
        private set
    @Volatile var packedGyroY: Short = 0
        private set
    @Volatile var packedGyroZ: Short = 0
        private set
    @Volatile var packedAccelX: Short = 0
        private set
    @Volatile var packedAccelY: Short = 0
        private set
    @Volatile var packedAccelZ: Short = 0
        private set

    // Cap sensor processing to <= 250 Hz (4 ms interval) on ultra-high-rate 500-1000 Hz IMUs
    private var lastProcessedRotNs: Long = 0L
    private var lastProcessedGyroNs: Long = 0L

    val hasGameRotationSensor: Boolean
        get() = gameRotSensor != null

    val hasGyroscope: Boolean
        get() = gyroSensor != null

    fun updateControllerTriggerState(buttonsBitmask: Int, l2: Int) {
        latestButtonsForGyro = buttonsBitmask
        latestL2ForGyro = l2
    }

    fun start(enableRawImuForDsu: Boolean = true, enableSteeringFusion: Boolean = true) {
        if (running && steeringFusionActive == enableSteeringFusion && streamRawImu == enableRawImuForDsu) {
            return
        }
        if (running) {
            stop()
        }
        steeringFusionActive = enableSteeringFusion
        streamRawImu = enableRawImuForDsu
        lastProcessedRotNs = 0L
        lastProcessedGyroNs = 0L
        math.resetAll()
        gyroAim.reset()

        val thread = HandlerThread("ApexPad-Sensor", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        val handler = Handler(thread.looper)
        sensorThread = thread
        sensorHandler = handler
        running = true

        // Request 4000 us (250 Hz) sampling period with zero batch latency (maxReportLatencyUs = 0)
        if (enableSteeringFusion) {
            gameRotSensor?.let { sensor ->
                val ok = sensorManager.registerListener(this, sensor, TARGET_SAMPLING_US, 0, handler)
                if (!ok) {
                    sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, handler)
                }
            }
        }

        if (enableRawImuForDsu) {
            gyroSensor?.let {
                sensorManager.registerListener(this, it, TARGET_SAMPLING_US, 0, handler)
            }
            accelSensor?.let {
                sensorManager.registerListener(this, it, TARGET_SAMPLING_US, 0, handler)
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        steeringFusionActive = false
        sensorManager.unregisterListener(this)
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        math.resetAll()
        gyroAim.reset()
    }

    fun recenter() {
        math.requestRecenter()
    }

    fun setFlipped180(flipped: Boolean) {
        math.setFlipped180(flipped)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // No-op on hot path
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        val values = event.values

        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> {
                val ts = event.timestamp
                if (lastProcessedRotNs != 0L && (ts - lastProcessedRotNs) < MIN_ROT_INTERVAL_NS) {
                    return
                }
                lastProcessedRotNs = ts

                val qx = values[0]
                val qy = values[1]
                val qz = values[2]
                val qw = if (values.size >= 4) {
                    values[3]
                } else {
                    val t = 1.0f - (qx * qx + qy * qy + qz * qz)
                    if (t > 0.0f) sqrt(t) else 0.0f
                }

                val lx = math.processQuaternion(qx, qy, qz, qw, ts)
                outputListener?.onSteeringUpdated(
                    lx = lx,
                    gyroX = packedGyroX,
                    gyroY = packedGyroY,
                    gyroZ = packedGyroZ,
                    accelX = packedAccelX,
                    accelY = packedAccelY,
                    accelZ = packedAccelZ
                )
            }

            Sensor.TYPE_GYROSCOPE -> {
                if (!streamRawImu) return
                // Convert Android rad/s -> deg/s and remap to landscape controller frame for DSU
                val flipped = math.isFlipped180
                val sign = if (flipped) -1.0f else 1.0f
                val gxDps = values[1] * RAD_TO_DEG * sign
                val gyDps = -values[0] * RAD_TO_DEG * sign
                val gzDps = values[2] * RAD_TO_DEG
                packedGyroX = Protocol.packGyroDps(gxDps)
                packedGyroY = Protocol.packGyroDps(gyDps)
                packedGyroZ = Protocol.packGyroDps(gzDps)

                // In PS5 Controller Mode (non-steering), drive Shooter Gyro Aiming + DSU on the SAME thread!
                if (!steeringFusionActive) {
                    val ts = event.timestamp
                    if (lastProcessedGyroNs != 0L && (ts - lastProcessedGyroNs) < MIN_ROT_INTERVAL_NS) {
                        return
                    }
                    lastProcessedGyroNs = ts
                    val active = gyroAim.isActive(latestButtonsForGyro, latestL2ForGyro)
                    gyroAim.processGyroRadPerSec(values[0], values[1], values[2], flipped, active)
                    controllerImuListener?.onControllerImuUpdated(
                        gyroX = packedGyroX,
                        gyroY = packedGyroY,
                        gyroZ = packedGyroZ,
                        accelX = packedAccelX,
                        accelY = packedAccelY,
                        accelZ = packedAccelZ
                    )
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (!streamRawImu) return
                // Convert Android m/s^2 -> g and remap to landscape controller frame
                val sign = if (math.isFlipped180) -1.0f else 1.0f
                val axG = (values[1] * INV_STANDARD_GRAVITY) * sign
                val ayG = (-values[0] * INV_STANDARD_GRAVITY) * sign
                val azG = values[2] * INV_STANDARD_GRAVITY
                packedAccelX = Protocol.packAccelG(axG)
                packedAccelY = Protocol.packAccelG(ayG)
                packedAccelZ = Protocol.packAccelG(azG)
            }
        }
    }

    companion object {
        private const val TARGET_SAMPLING_US: Int = 4_000       // 250 Hz target
        private const val MIN_ROT_INTERVAL_NS: Long = 3_500_000L // ~285 Hz cap (keeps CPU lean)
        private const val RAD_TO_DEG: Float = (180.0 / PI).toFloat()
        private const val INV_STANDARD_GRAVITY: Float = 1.0f / 9.80665f
    }
}
