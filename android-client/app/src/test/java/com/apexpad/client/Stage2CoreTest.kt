package com.apexpad.client

import com.apexpad.client.network.TcpStreamFramer
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.sensor.OneEuroFilter
import com.apexpad.client.sensor.SteeringMathProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Comprehensive JVM unit test suite for Stage 2 core systems:
 *  - One-Euro adaptive low-pass filter
 *  - Pitch-independent, Gimbal-lock-free Quaternion steering math (standard & 180° flipped & flat-stand)
 *  - Deadzone & Gamma curve shaping
 *  - Exact binary protocol serialization & ADB TCP stream framing (fragmentation + coalescing + desync)
 *
 * Designed with zero external test-runner dependencies so it runs both via Gradle/JUnit
 * and directly via `java -cp ... com.apexpad.client.Stage2CoreTestKt`.
 */
object Stage2CoreTestRunner {
    private var passed = 0
    private var failed = 0

    private data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
        operator fun times(o: Quat): Quat = Quat(
            x = w * o.x + x * o.w + y * o.z - z * o.y,
            y = w * o.y - x * o.z + y * o.w + z * o.x,
            z = w * o.z + x * o.y - y * o.x + z * o.w,
            w = w * o.w - x * o.x - y * o.y - z * o.z
        )
    }

    private fun axisAngle(ax: Float, ay: Float, az: Float, deg: Float): Quat {
        val halfRad = (deg * PI / 360.0).toFloat()
        val s = sin(halfRad)
        val c = cos(halfRad)
        return Quat(ax * s, ay * s, az * s, c)
    }

    // Constructs a realistic handheld phone quaternion:
    //  1. World yaw around +Z_W (user turning their swivel chair)
    //  2. Pitch from flat desk toward user's face (tiltFromFlatDeg: 0°=flat, 90°=vertical F1 pose)
    //  3. Steering rotation clockwise by `steerRightDeg` (+deg = right turn = -deg around +Z_D)
    private fun makePhonePose(
        tiltFromFlatDeg: Float,
        steerRightDeg: Float,
        chairYawDeg: Float = 0f,
        flipped180: Boolean = false
    ): Quat {
        // Start flat face-up in landscape (ROTATION_90): +X_D is screen TOP, +Y_D is screen LEFT, +Z_D is UP.
        // Rotating around +Y_D by (-tiltFromFlatDeg) lifts screen TOP (+X_D) upward toward +Z_W.
        // In reverse landscape (ROTATION_270), phone is rotated 180° around +Z_D first.
        val qYaw = axisAngle(0f, 0f, 1f, chairYawDeg)
        val qFlip = if (flipped180) axisAngle(0f, 0f, 1f, 180f) else Quat(0f, 0f, 0f, 1f)
        val qPitch = axisAngle(0f, 1f, 0f, -tiltFromFlatDeg)
        val qSteer = axisAngle(0f, 0f, 1f, -steerRightDeg) // Clockwise = negative right-hand around +Z_D
        return qYaw * qPitch * qFlip * qSteer
    }

    private fun check(condition: Boolean, name: String, detail: String = "") {
        if (condition) {
            passed++
            println("[PASS] $name")
        } else {
            failed++
            System.err.println("[FAIL] $name" + if (detail.isNotEmpty()) " -> $detail" else "")
        }
    }

    private fun checkNear(actual: Float, expected: Float, tol: Float, name: String) {
        val ok = abs(actual - expected) <= tol
        check(ok, name, "expected=$expected ±$tol, actual=$actual")
    }

    fun runAll(): Int {
        testOneEuroFilter()
        testDeadzoneAndGammaCurve()
        testQuaternionSteeringVerticalAndPitchInvariance()
        testQuaternionYawDriftImmunity()
        testReverseLandscape180Flip()
        testFlatSurfaceAutoPauseAndFlatStandTwist()
        testProtocolAndTcpFraming()

        println("\nStage 2 Unit Tests Summary: $passed passed, $failed failed")
        return failed
    }

    private fun testOneEuroFilter() {
        val filter = OneEuroFilter(minCutoff = 1.5f, beta = 0.08f, dCutoff = 1.0f)
        val dt = 0.005f // 200 Hz

        // 1. Tremor damping: 20 Hz ±2.0° sine micro-jitter on a straight should be strongly damped
        var maxFiltered = 0f
        filter.filter(0f, dt)
        for (i in 1..200) {
            val t = i * dt
            val tremor = (2.0 * sin(2.0 * PI * 20.0 * t)).toFloat()
            val out = filter.filter(tremor, dt)
            if (i > 40) maxFiltered = maxOf(maxFiltered, abs(out))
        }
        check(
            maxFiltered < 0.45f,
            "OneEuro suppresses 20Hz straight-line hand tremor (<0.45° from ±2.0°)",
            "maxFiltered=$maxFiltered"
        )

        // 2. Fast counter-steering response: step from 0° to +60° should converge rapidly
        filter.reset()
        filter.filter(0f, dt)
        var outAfter25ms = 0f
        for (i in 1..5) { // 5 * 5ms = 25ms
            outAfter25ms = filter.filter(60f, dt)
        }
        check(
            outAfter25ms > 50f,
            "OneEuro reacts fast to 60° counter-steer (>50° within 25ms)",
            "outAfter25ms=$outAfter25ms"
        )

        // 3. Numerical stability on degenerate dt (0 and huge)
        val safe0 = filter.filter(45f, 0.0f)
        val safeHuge = filter.filter(45f, 100.0f)
        check(!safe0.isNaN() && !safeHuge.isNaN(), "OneEuro guards against dt=0 and huge dt")
    }

    private fun testDeadzoneAndGammaCurve() {
        // Inside deadzone -> exact 0
        checkNear(
            SteeringMathProcessor.applyDeadzoneAndGamma(1.2f, 1.5f, 65f, 1.3f),
            0.0f, 1e-6f, "Gamma: inside +deadzone == 0"
        )
        checkNear(
            SteeringMathProcessor.applyDeadzoneAndGamma(-1.5f, 1.5f, 65f, 1.3f),
            0.0f, 1e-6f, "Gamma: at -deadzone boundary == 0"
        )

        // Continuity right outside deadzone (zero jump!)
        val justOutside = SteeringMathProcessor.applyDeadzoneAndGamma(1.6f, 1.5f, 65f, 1.3f)
        check(justOutside > 0f && justOutside < 0.005f, "Gamma: continuous ramp outside deadzone", "val=$justOutside")

        // Midpoint check: angle = 1.5 + 0.5*(65 - 1.5) = 33.25° -> linear = 0.5 -> 0.5^1.3 = 0.406126
        val expectedMid = 0.5f.pow(1.3f)
        val posMid = SteeringMathProcessor.applyDeadzoneAndGamma(33.25f, 1.5f, 65f, 1.3f)
        val negMid = SteeringMathProcessor.applyDeadzoneAndGamma(-33.25f, 1.5f, 65f, 1.3f)
        checkNear(posMid, expectedMid, 1e-4f, "Gamma: +50% deflection == 0.5^1.3")
        checkNear(negMid, -expectedMid, 1e-4f, "Gamma: odd symmetry at -50% deflection")

        // Clamping beyond max lock
        checkNear(
            SteeringMathProcessor.applyDeadzoneAndGamma(95f, 1.5f, 65f, 1.3f),
            1.0f, 1e-6f, "Gamma: clamps at +1.0 beyond max lock"
        )
        checkNear(
            SteeringMathProcessor.applyDeadzoneAndGamma(-95f, 1.5f, 65f, 1.3f),
            -1.0f, 1e-6f, "Gamma: clamps at -1.0 beyond max lock"
        )
    }

    private fun testQuaternionSteeringVerticalAndPitchInvariance() {
        val proc = SteeringMathProcessor()
        proc.configure(
            maxLockAngleDeg = 65f,
            deadzoneDeg = 1.5f,
            gamma = 1.0f,
            oneEuroMinCutoff = 100f, // High cutoff for steady-state exactness check
            oneEuroBeta = 1.0f,
            pauseWhenLaidFlat = true
        )

        var ts = 1_000_000L
        fun feed(q: Quat, steps: Int = 15): Short {
            var lx: Short = 0
            for (i in 0 until steps) {
                ts += 5_000_000L
                lx = proc.processQuaternion(q.x, q.y, q.z, q.w, ts)
            }
            return lx
        }

        // Calibrate at 90° completely vertical F1 wheel pose (classic Euler Gimbal Lock point!)
        proc.configure(
            maxLockAngleDeg = 65f,
            deadzoneDeg = 1.5f,
            gamma = 1.0f,
            oneEuroMinCutoff = 100f, // High cutoff for steady-state exactness check
            oneEuroBeta = 1.0f,
            pauseWhenLaidFlat = true,
            steeringGain = 1.0f
        )
        val neutralVertical = makePhonePose(tiltFromFlatDeg = 90f, steerRightDeg = 0f)
        feed(neutralVertical, steps = 2)
        checkNear(proc.rawAngleDeg, 0f, 0.05f, "Vertical 90° neutral calibration == 0° (no gimbal lock)")

        // Clockwise +32.5° right turn at 90° vertical -> POSITIVE +32.5° and POSITIVE +lx
        val rightTurn90 = makePhonePose(tiltFromFlatDeg = 90f, steerRightDeg = 32.5f)
        val lxRight = feed(rightTurn90)
        checkNear(proc.rawAngleDeg, 32.5f, 0.05f, "Vertical 90° clockwise +32.5° => +32.5°")
        check(lxRight > 15000, "Clockwise right turn produces positive +lx", "lx=$lxRight")

        // Counter-clockwise -32.5° left turn at 90° vertical -> NEGATIVE -32.5° and NEGATIVE -lx
        val leftTurn90 = makePhonePose(tiltFromFlatDeg = 90f, steerRightDeg = -32.5f)
        val lxLeft = feed(leftTurn90)
        checkNear(proc.rawAngleDeg, -32.5f, 0.05f, "Vertical 90° counter-clockwise -32.5° => -32.5°")
        check(lxLeft < -15000, "Counter-clockwise left turn produces negative -lx", "lx=$lxLeft")

        // Full right & left lock => exact 16-bit XInput saturation (+32767 / -32768)
        val lxFullRight = feed(makePhonePose(tiltFromFlatDeg = 90f, steerRightDeg = 68f))
        val lxFullLeft = feed(makePhonePose(tiltFromFlatDeg = 90f, steerRightDeg = -68f))
        check(lxFullRight == Short.MAX_VALUE, "Full clockwise lock == +32767", "lx=$lxFullRight")
        check(lxFullLeft == Short.MIN_VALUE, "Full counter-clockwise lock == -32768", "lx=$lxFullLeft")

        // Pitch-invariance test: pitch phone wildly (35°, 60°, 90°, 115° tilted forward)
        // while maintaining +30° right steering -> angle must remain +30.0° throughout!
        for (pitch in floatArrayOf(35f, 60f, 90f, 115f)) {
            feed(makePhonePose(tiltFromFlatDeg = pitch, steerRightDeg = 30f), steps = 5)
            checkNear(
                proc.rawAngleDeg, 30f, 0.08f,
                "Pitch invariance at pitch=${pitch.toInt()}° holding +30° right turn"
            )
        }
    }

    private fun testQuaternionYawDriftImmunity() {
        val proc = SteeringMathProcessor()
        proc.configure(65f, 1.5f, 1.3f, 50f, 0.5f, pauseWhenLaidFlat = true)

        var ts = 1_000_000L
        val q0 = makePhonePose(tiltFromFlatDeg = 70f, steerRightDeg = 0f, chairYawDeg = 0f)
        proc.processQuaternion(q0.x, q0.y, q0.z, q0.w, ts)

        // Rotate swivel chair / simulate 50° magnetometer-free yaw drift while driving straight
        ts += 5_000_000L
        val qYawed = makePhonePose(tiltFromFlatDeg = 70f, steerRightDeg = 0f, chairYawDeg = 50f)
        proc.processQuaternion(qYawed.x, qYawed.y, qYawed.z, qYawed.w, ts)
        checkNear(proc.rawAngleDeg, 0f, 0.05f, "Zero steering drift under +50° world yaw / chair turn")
    }

    private fun testReverseLandscape180Flip() {
        val proc = SteeringMathProcessor()
        proc.configure(65f, 1.5f, 1.0f, 100f, 1.0f, pauseWhenLaidFlat = true)
        proc.setFlipped180(true)

        var ts = 1_000_000L
        val neutralFlipped = makePhonePose(tiltFromFlatDeg = 75f, steerRightDeg = 0f, flipped180 = true)
        proc.processQuaternion(neutralFlipped.x, neutralFlipped.y, neutralFlipped.z, neutralFlipped.w, ts)

        var lx: Short = 0
        val rightFlipped = makePhonePose(tiltFromFlatDeg = 75f, steerRightDeg = 35f, flipped180 = true)
        for (i in 0 until 15) {
            ts += 5_000_000L
            lx = proc.processQuaternion(rightFlipped.x, rightFlipped.y, rightFlipped.z, rightFlipped.w, ts)
        }
        checkNear(proc.rawAngleDeg, 35f, 0.08f, "180° flipped landscape clockwise +35° => +35°")
        check(lx > 16000, "180° flipped landscape clockwise turn still yields positive +lx", "lx=$lx")
    }

    private fun testFlatSurfaceAutoPauseAndFlatStandTwist() {
        // Case A: pauseWhenLaidFlat = true -> lying nearly flat (tilt 5°) zeroes lx
        val procPause = SteeringMathProcessor()
        procPause.configure(65f, 1.5f, 1.0f, 100f, 1.0f, pauseWhenLaidFlat = true)
        var ts = 1_000_000L
        val upright = makePhonePose(tiltFromFlatDeg = 75f, steerRightDeg = 0f)
        procPause.processQuaternion(upright.x, upright.y, upright.z, upright.w, ts)

        val laidFlat = makePhonePose(tiltFromFlatDeg = 5f, steerRightDeg = 45f)
        var lxFlat: Short = 123
        for (i in 0 until 10) {
            ts += 5_000_000L
            lxFlat = procPause.processQuaternion(laidFlat.x, laidFlat.y, laidFlat.z, laidFlat.w, ts)
        }
        check(procPause.isPausedFlat && lxFlat == 0.toShort(), "Flat-surface auto-pause zeroes lx when laid flat")

        // Case B: pauseWhenLaidFlat = false (flat desk swivel mount) -> Swing-Twist steers cleanly at 0° tilt!
        val procFlatStand = SteeringMathProcessor()
        procFlatStand.configure(65f, 1.5f, 1.0f, 100f, 1.0f, pauseWhenLaidFlat = false)
        ts = 1_000_000L
        val flatNeutral = makePhonePose(tiltFromFlatDeg = 0f, steerRightDeg = 0f)
        procFlatStand.processQuaternion(flatNeutral.x, flatNeutral.y, flatNeutral.z, flatNeutral.w, ts)

        val flatRight40 = makePhonePose(tiltFromFlatDeg = 0f, steerRightDeg = 40f)
        var lxStand: Short = 0
        for (i in 0 until 15) {
            ts += 5_000_000L
            lxStand = procFlatStand.processQuaternion(flatRight40.x, flatRight40.y, flatRight40.z, flatRight40.w, ts)
        }
        check(!procFlatStand.isPausedFlat, "Flat-stand mode does not auto-pause")
        checkNear(procFlatStand.rawAngleDeg, 40f, 0.08f, "Flat-stand Swing-Twist clockwise +40° => +40°")
        check(lxStand > 18000, "Flat-stand clockwise turn yields positive +lx", "lx=$lxStand")
    }

    private fun testProtocolAndTcpFraming() {
        // 1. Verify exact byte counts & little-endian encoding
        val ctrlBuf = Protocol.allocateDirectLittleEndian(32)
        Protocol.encodeControllerState(
            dst = ctrlBuf, clientId = 42, seqNum = 0x1234,
            buttonsBitmask = Protocol.BTN_CROSS or Protocol.BTN_R1,
            lx = 32767, ly = -32768, rx = 1000, ry = -1000,
            l2 = 128, r2 = 255,
            gyroX = 160, gyroY = -160, gyroZ = 320,
            accelX = 0, accelY = 0, accelZ = 4096,
            timestampMs = 0x01020304
        )
        check(ctrlBuf.remaining() == 32, "Protocol ControllerStatePacket exact size == 32 bytes")
        check(ctrlBuf.get(0) == Protocol.PACKET_TYPE_CONTROLLER && ctrlBuf.get(1) == 42.toByte(), "Controller header matches")
        check(ctrlBuf.getShort(6) == 32767.toShort() && ctrlBuf.getShort(8) == (-32768).toShort(), "Controller LE int16 axes match")

        val mouseBuf = Protocol.allocateDirectLittleEndian(16)
        Protocol.encodeMouseTrackpad(mouseBuf, 42, 7, -12, 34, -2, 1, Protocol.MOUSE_BTN_LEFT, 9999)
        check(mouseBuf.remaining() == 16, "Protocol MouseTrackpadPacket exact size == 16 bytes")

        // 2. Build raw TCP stream: [8B Haptic] + [16B v2 Heartbeat] + [8B Haptic] + [16B v2 Heartbeat] = 48B
        val wire = ByteArray(48)
        val wb = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        // Frame 0: Haptic (slot=2, large=200, small=50, rgb=255,35,35, flags=1)
        wb.put(0x03).put(2).put(200.toByte()).put(50).put(255.toByte()).put(35).put(35).put(1)
        // Frame 1: v2 Heartbeat 16B (clientId=42, seq=11, mode=2, slot=2, loss=15, ts=55555, rtt=16, bat=84% chg, usb=1)
        wb.put(0x04).put(42).putShort(11).put(2).put(2).putShort(15).putInt(55555)
            .putShort(16).put(Protocol.packBatteryInfo(84, true)).put(Protocol.TRANSPORT_FLAG_USB.toByte())
        // Frame 2: Haptic (slot=2, large=0, small=0, rgb=0,110,255, flags=0)
        wb.put(0x03).put(2).put(0).put(0).put(0).put(110).put(255.toByte()).put(0)
        // Frame 3: v2 Heartbeat 16B (clientId=42, seq=12, mode=1, slot=2, loss=0, ts=56055, rtt=32, bat=15% dis, wifi=0)
        wb.put(0x04).put(42).putShort(12).put(1).put(2).putShort(0).putInt(56055)
            .putShort(32).put(Protocol.packBatteryInfo(15, false)).put(0)

        // Feed in adversarial fragmented + coalesced chunks: 3B, 14B, 16B, 1B, 14B (total 48B)
        val rxBuf = Protocol.allocateDirectLittleEndian(256)
        val framer = TcpStreamFramer()
        val hapticResults = mutableListOf<String>()
        val hbResults = mutableListOf<String>()
        val consumer = object : TcpStreamFramer.FrameConsumer {
            override fun onHapticFrame(haptic: Protocol.HapticFeedback) {
                hapticResults.add("${haptic.assignedSlot}:${haptic.largeMotor}:${haptic.smallMotor}:${haptic.isXbox360Mode}")
            }
            override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {
                hbResults.add("${heartbeat.seqNum}:${heartbeat.assignedSlot}:${heartbeat.packetLossPerMille}:${heartbeat.echoedTimestampMs}:${heartbeat.activeEmulationMode}:${heartbeat.clientRttMsX10}:${Protocol.unpackBatteryPercent(heartbeat.batteryInfo)}:${Protocol.unpackBatteryCharging(heartbeat.batteryInfo)}")
            }
        }

        val chunkSizes = intArrayOf(3, 14, 16, 1, 14)
        var offset = 0
        var allOk = true
        for (sz in chunkSizes) {
            rxBuf.put(wire, offset, sz)
            offset += sz
            if (framer.drainCompleteFrames(rxBuf, consumer) != TcpStreamFramer.Result.OK) {
                allOk = false
            }
        }
        check(allOk && rxBuf.position() == 0, "TCP framer handles v2 16B fragmented + coalesced chunks cleanly")
        check(
            hapticResults == listOf("2:200:50:true", "2:0:0:false"),
            "TCP framer decoded both Haptic frames accurately",
            "got=$hapticResults"
        )
        check(
            hbResults == listOf("11:2:15:55555:2:16:84:true", "12:2:0:56055:1:32:15:false"),
            "TCP framer decoded both 16B v2 Heartbeat frames (with RTT + battery) accurately",
            "got=$hbResults"
        )

        // 3. Desync detection on invalid frame discriminator
        rxBuf.clear()
        rxBuf.put(0x99.toByte()).put(0x00)
        val desyncRes = framer.drainCompleteFrames(rxBuf, consumer)
        check(desyncRes == TcpStreamFramer.Result.DESYNC, "TCP framer detects desync byte (0x99)")
    }
}

fun main() {
    val failures = Stage2CoreTestRunner.runAll()
    if (failures != 0) kotlin.system.exitProcess(1)
}
