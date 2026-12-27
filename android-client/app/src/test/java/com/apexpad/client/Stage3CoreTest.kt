package com.apexpad.client

import com.apexpad.client.model.AnalogAxis
import com.apexpad.client.model.ControlItem
import com.apexpad.client.model.ControlType
import com.apexpad.client.model.DefaultProfiles
import com.apexpad.client.model.OperatingMode
import com.apexpad.client.model.ProfileManager
import com.apexpad.client.model.ProfileTuning
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.ui.PedalDetentState
import com.apexpad.client.ui.PedalMath
import com.apexpad.client.ui.TouchIsolationEngine
import com.apexpad.client.ui.TrackpadTouchProcessor
import java.io.File
import java.nio.file.Files
import kotlin.math.abs

/**
 * Comprehensive JVM unit test suite for Stage 3:
 *  - ProfileManager & ControlLayoutModel (org.json persistence & CRUD)
 *  - PedalMath (8% clamp margins, Digital vs Graduated, Snap-to-Steps, 1.5% hysteresis detents)
 *  - TouchIsolationEngine (6+ simultaneous touches, pointerId isolation, ACTION_POINTER_UP,
 *    single + combo button OR recomputation, analog stick Y-up XInput sign, ACTION_CANCEL reset)
 *  - TrackpadTouchProcessor (zero-jump ACTION_DOWN, 2-finger scroll, 2->1 finger re-anchoring,
 *    1-tap Left Click, 2-tap Right Click, double-tap Click & Drag, independent click zones)
 */
object Stage3CoreTestRunner {
    private var passed = 0
    private var failed = 0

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
        check(abs(actual - expected) <= tol, name, "expected=$expected ±$tol, actual=$actual")
    }

    fun runAll(): Int {
        testProfileManagerJsonRoundTrip()
        testPedalMathAndHysteresis()
        testMultiTouchIsolationAndComboOr()
        testTrackpadRelativeAndReAnchoring()

        println("\nStage 3 Unit Tests Summary: $passed passed, $failed failed")
        return failed
    }

    private fun testProfileManagerJsonRoundTrip() {
        val tempDir: File = Files.createTempDirectory("apexpad_profiles_test").toFile()
        try {
            val pm = ProfileManager(tempDir)
            val initial = pm.listProfiles()
            check(initial.size == 4, "ProfileManager initializes all 4 built-in presets", "size=${initial.size}")

            val f1 = initial.first { it.name == "F1 Sim" }
            check(
                f1.racingControls.none { it.controlType == ControlType.ANALOG_STICK },
                "F1 Racing layout has NO on-screen steering wheel or left thumbstick"
            )
            val clutchPreset = initial.first { it.name == "Manual Clutch Sim" }
            val clutchCtrl = clutchPreset.racingControls.first { it.mappedAnalogAxis == AnalogAxis.CLUTCH_RY_POS }
            check(clutchCtrl.visible && clutchPreset.tuning.clutchAnalogEnabled, "Manual Clutch Sim enables 3rd analog clutch slider")

            // Create custom profile, tweak controls + combo + tuning, save, and reload in a fresh ProfileManager
            val custom = pm.duplicateProfile(f1.id, "Monza Wet Setup")!!
            custom.tuning.maxLockAngleDeg = 82.5f
            custom.tuning.steeringGamma = 1.65f
            custom.tuning.pedalGridStepPercent = 10
            custom.tuning.pedalSnapToSteps = true
            custom.tuning.amoledDimMode = true
            custom.tuning.volumeUpButtonMask = Protocol.BTN_R1 or Protocol.BTN_TRIANGLE
            custom.racingControls.add(
                ControlItem(
                    id = "custom_combo_pit",
                    controlType = ControlType.BUTTON,
                    xPercent = 0.45f,
                    yPercent = 0.62f,
                    widthScale = 1.2f,
                    heightScale = 0.9f,
                    opacity = 0.75f,
                    visible = true,
                    mappedButtonMask = Protocol.BTN_L1 or Protocol.BTN_R1 or Protocol.BTN_CROSS,
                    customLabel = "PIT+ERS"
                )
            )
            pm.saveProfile(custom)
            pm.setActiveProfile(custom.id)

            // Rename & reload from disk using a fresh ProfileManager instance
            pm.renameProfile(custom.id, "Monza Wet v2")
            val reloadedPm = ProfileManager(tempDir)
            val loaded = reloadedPm.getActiveProfile()
            check(loaded.name == "Monza Wet v2", "Renamed active profile persisted across reload")
            checkNear(loaded.tuning.maxLockAngleDeg, 82.5f, 1e-4f, "JSON persisted maxLockAngleDeg")
            checkNear(loaded.tuning.steeringGamma, 1.65f, 1e-4f, "JSON persisted steeringGamma")
            check(
                loaded.tuning.pedalGridStepPercent == 10 &&
                    loaded.tuning.pedalSnapToSteps &&
                    loaded.tuning.amoledDimMode,
                "JSON persisted pedal & AMOLED tuning flags"
            )
            check(
                loaded.tuning.volumeUpButtonMask == (Protocol.BTN_R1 or Protocol.BTN_TRIANGLE),
                "JSON persisted multi-bit hardware Volume key mapping"
            )
            val loadedCombo = loaded.racingControls.firstOrNull { it.id == "custom_combo_pit" }
            check(
                loadedCombo != null &&
                    loadedCombo.mappedButtonMask == (Protocol.BTN_L1 or Protocol.BTN_R1 or Protocol.BTN_CROSS) &&
                    loadedCombo.customLabel == "PIT+ERS",
                "JSON persisted custom multi-button Combo control"
            )

            // Delete custom profile cleanly
            check(reloadedPm.deleteProfile(custom.id), "deleteProfile removes custom profile")
            check(reloadedPm.listProfiles().size == 4, "Remaining profile count == 4 after delete")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun testPedalMathAndHysteresis() {
        val top = 100f
        val bottom = 600f // height = 500px; 8% margin = 40px -> y100 = 140, y0 = 560, activeSpan = 420

        // 1. 8% bottom & top clamp margins
        checkNear(PedalMath.computePedalValue(590f, top, bottom, true), 0.0f, 1e-5f, "Pedal bottom 8% clamps to exact 0%")
        checkNear(PedalMath.computePedalValue(560f, top, bottom, true), 0.0f, 1e-5f, "Pedal at y0 boundary == exact 0%")
        checkNear(PedalMath.computePedalValue(140f, top, bottom, true), 1.0f, 1e-5f, "Pedal at y100 boundary == exact 100%")
        checkNear(PedalMath.computePedalValue(110f, top, bottom, true), 1.0f, 1e-5f, "Pedal top 8% clamps to exact 100%")
        checkNear(PedalMath.computePedalValue(350f, top, bottom, true), 0.5f, 1e-5f, "Pedal center == exact 50%")

        // 2. Digital mode outputs 100% anywhere inside zone
        checkNear(PedalMath.computePedalValue(580f, top, bottom, analogEnabled = false), 1.0f, 1e-5f, "Digital pedal outputs 100% anywhere")

        // 3. Snap-to-steps (25% and 10%)
        checkNear(PedalMath.computePedalValue(350f + 20f, top, bottom, true, 25, snapToSteps = true), 0.50f, 1e-5f, "Snap-to-25% snaps 45% -> 50%")
        checkNear(PedalMath.computePedalValue(560f - 420f * 0.68f, top, bottom, true, 10, snapToSteps = true), 0.70f, 1e-5f, "Snap-to-10% snaps 68% -> 70%")

        // 4. Pre-computed tick Y coordinates align pixel-for-pixel with computePedalValue
        val tickY = FloatArray(10)
        val tickPct = IntArray(10)
        val cnt25 = PedalMath.computeTickCoordinates(top, bottom, 25, tickY, tickPct)
        check(cnt25 == 4 && tickPct[0] == 25 && tickPct[3] == 100, "25% grid produces 4 ticks (25..100%)")
        checkNear(PedalMath.computePedalValue(tickY[1], top, bottom, true), 0.50f, 1e-5f, "50% tick Y maps back to exact 0.50")

        // 5. Schmitt-trigger ~1.5% Hysteresis anti-chatter test on 25/50/75/100% thresholds
        val det = PedalDetentState()
        det.onTouchDown(10f, 25)
        check(det.currentBand == 0, "Detent starts in band 0 at 10%")
        check(!det.update(25.2f, 25), "Detent does NOT prematurely fire at 25.2% (inside +0.75% margin)")
        check(det.update(25.8f, 25), "Detent fires cleanly upon crossing 25.75% into band 1")

        // Oscillate thumb rapidly across 25% boundary (within ±0.65% -> total 1.3% < 1.5% hysteresis band)
        var chatterCount = 0
        for (p in floatArrayOf(25.4f, 24.6f, 25.5f, 24.4f, 25.2f, 24.5f, 25.6f)) {
            if (det.update(p, 25)) chatterCount++
        }
        check(chatterCount == 0, "Zero haptic chatter during ±0.65% thumb tremor across 25% boundary", "chatter=$chatterCount")

        // Intentional drop below 24.25% fires downward crossing cleanly
        check(det.update(24.0f, 25) && det.currentBand == 0, "Intentional drop to 24.0% triggers downward crossing to band 0")

        // 100% top detent hysteresis (fires >= 99.5%, re-arms <= 98.0%)
        det.onTouchDown(80f, 25)
        check(det.update(99.6f, 25) && det.currentBand == 4, "100% detent fires at 99.6%")
        check(!det.update(98.4f, 25) && !det.update(99.9f, 25), "Zero chatter near 100% boundary (98.4%..99.9%)")
        check(det.update(97.9f, 25) && det.currentBand == 3, "Dropping to 97.9% cleanly exits 100% band")
    }

    private fun testMultiTouchIsolationAndComboOr() {
        val engine = TouchIsolationEngine()
        val controls = DefaultProfiles.defaultRacingControls(showClutch = true).apply {
            // Add a Combo button overlapping L1 + R1 to verify OR-from-zero recomputation
            add(
                ControlItem(
                    id = "combo_l1r1",
                    controlType = ControlType.BUTTON,
                    xPercent = 0.50f,
                    yPercent = 0.60f,
                    widthScale = 1.0f,
                    heightScale = 0.8f,
                    opacity = 0.9f,
                    visible = true,
                    mappedButtonMask = Protocol.BTN_L1 or Protocol.BTN_R1,
                    customLabel = "L1+R1"
                )
            )
        }
        val tuning = ProfileTuning(
            throttleAnalogEnabled = true,
            brakeAnalogEnabled = true,
            clutchAnalogEnabled = true,
            pedalGridStepPercent = 25,
            pedalHapticDetents = true
        )
        engine.compileLayout(controls, tuning, widthPx = 2400, heightPx = 1080, topBarInsetPx = 80f, density = 2.5f)

        fun findSlot(id: String) = (0 until engine.compiledCount).map { engine.compiled[it] }.first { it.id == id }
        val brake = findSlot("race_brake")
        val throttle = findSlot("race_throttle")
        val clutch = findSlot("race_clutch")
        val shiftDn = findSlot("race_shift_dn")   // L1
        val drs = findSlot("race_drs")            // Triangle
        val ers = findSlot("race_ers")            // Cross
        val combo = findSlot("combo_l1r1")        // L1 | R1

        fun yForPedalFrac(c: TouchIsolationEngine.CompiledControl, frac: Float): Float {
            val h = c.bottom - c.top
            val m = h * PedalMath.CLAMP_MARGIN_FRACTION
            val y0 = c.bottom - m
            val y100 = c.top + m
            return y0 - frac * (y0 - y100)
        }

        // Simulate 6 simultaneous fingers pressing independently!
        val pids = IntArray(16)
        val xs = FloatArray(16)
        val ys = FloatArray(16)

        // Finger 0: Throttle 75%
        pids[0] = 0; xs[0] = throttle.cx; ys[0] = yForPedalFrac(throttle, 0.75f)
        engine.processTouchEvent(TouchIsolationEngine.ACTION_DOWN, 0, 1, pids, xs, ys)
        // Finger 1: Brake 50%
        pids[1] = 1; xs[1] = brake.cx; ys[1] = yForPedalFrac(brake, 0.50f)
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_DOWN, 1, 2, pids, xs, ys)
        // Finger 2: Clutch 60%
        pids[2] = 2; xs[2] = clutch.cx; ys[2] = yForPedalFrac(clutch, 0.60f)
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_DOWN, 2, 3, pids, xs, ys)
        // Finger 3: L1 Downshift
        pids[3] = 3; xs[3] = shiftDn.cx; ys[3] = shiftDn.cy
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_DOWN, 3, 4, pids, xs, ys)
        // Finger 4: DRS (Triangle)
        pids[4] = 4; xs[4] = drs.cx; ys[4] = drs.cy
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_DOWN, 4, 5, pids, xs, ys)
        // Finger 5: ERS (Cross)
        pids[5] = 5; xs[5] = ers.cx; ys[5] = ers.cy
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_DOWN, 5, 6, pids, xs, ys)

        check(abs(engine.r2 - 191) <= 1, "6-touch: Throttle R2 == 75% (~191)", "r2=${engine.r2}")
        check(abs(engine.l2 - 128) <= 1, "6-touch: Brake L2 == 50% (~128)", "l2=${engine.l2}")
        check(abs(engine.ry - 19660) <= 50, "6-touch: Clutch RY == 60% (~19660)", "ry=${engine.ry}")
        val expectedMask6 = Protocol.BTN_L1 or Protocol.BTN_TRIANGLE or Protocol.BTN_CROSS
        check(engine.buttonsBitmask == expectedMask6, "6-touch: L1|Triangle|Cross active simultaneously")

        // Exclusive owner protection: Finger 6 taps Throttle at 10% while Finger 0 still owns Throttle at 75%!
        pids[6] = 6; xs[6] = throttle.cx; ys[6] = yForPedalFrac(throttle, 0.10f)
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_DOWN, 6, 7, pids, xs, ys)
        check(
            abs(engine.r2 - 191) <= 1 && engine.getCapturedControlForPointer(6) == -1,
            "Second finger cannot hijack or jump an already-owned Graduated Pedal"
        )
        // Release Finger 6 (non-owner)
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_UP, 6, 7, pids, xs, ys)

        // Release ONLY actionIndex=3 (Finger 3 = L1) while other 5 fingers stay down!
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_UP, 3, 6, pids, xs, ys)
        check(
            engine.buttonsBitmask == (Protocol.BTN_TRIANGLE or Protocol.BTN_CROSS) &&
                abs(engine.r2 - 191) <= 1 && abs(engine.l2 - 128) <= 1 && abs(engine.ry - 19660) <= 50,
            "ACTION_POINTER_UP releases ONLY actionIndex without disturbing held pedals/buttons"
        )

        // ACTION_CANCEL clears ALL touches and outputs to neutral zero immediately!
        engine.processTouchEvent(TouchIsolationEngine.ACTION_CANCEL, 0, 5, pids, xs, ys)
        check(
            engine.buttonsBitmask == 0 && engine.r2 == 0 && engine.l2 == 0 && engine.ry == 0.toShort(),
            "ACTION_CANCEL resets all active touches & outputs to neutral zero"
        )

        // Single Button + Multi-Button Combo + Hardware Volume Key OR recomputation test
        pids[0] = 0; xs[0] = shiftDn.cx; ys[0] = shiftDn.cy // standalone L1
        engine.processTouchEvent(TouchIsolationEngine.ACTION_DOWN, 0, 1, pids, xs, ys)
        pids[1] = 1; xs[1] = combo.cx; ys[1] = combo.cy     // combo L1 | R1
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_DOWN, 1, 2, pids, xs, ys)
        check(engine.buttonsBitmask == (Protocol.BTN_L1 or Protocol.BTN_R1), "Single L1 + Combo L1|R1 active")

        // Release standalone L1 (actionIndex=0) -> Combo MUST still keep L1 | R1 asserted!
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_UP, 0, 2, pids, xs, ys)
        check(
            engine.buttonsBitmask == (Protocol.BTN_L1 or Protocol.BTN_R1),
            "Releasing standalone L1 keeps L1 asserted while Combo L1+R1 is held"
        )

        // Press standalone L1 again AND Volume-Down hardware key -> release Combo -> standalone L1 stays ON!
        pids[0] = 1; xs[0] = combo.cx; ys[0] = combo.cy
        pids[1] = 2; xs[1] = shiftDn.cx; ys[1] = shiftDn.cy
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_DOWN, 1, 2, pids, xs, ys)
        engine.setExternalHardwareMask(Protocol.BTN_OPTIONS)
        engine.processTouchEvent(TouchIsolationEngine.ACTION_POINTER_UP, 0, 2, pids, xs, ys) // release combo
        check(
            engine.buttonsBitmask == (Protocol.BTN_L1 or Protocol.BTN_OPTIONS),
            "Releasing Combo preserves standalone L1 and external hardware Volume-key mask"
        )
        engine.clearAllTouches(keepHardwareKeys = false)

        // Analog Stick Y-up XInput sign convention test in PS5 Mode
        engine.compileLayout(DefaultProfiles.defaultPs5Controls(), ProfileTuning(), 2400, 1080, 80f, 2.5f)
        val lstick = (0 until engine.compiledCount).map { engine.compiled[it] }.first { it.id == "ps_lstick" }
        pids[0] = 0; xs[0] = lstick.cx; ys[0] = lstick.cy
        engine.processTouchEvent(TouchIsolationEngine.ACTION_DOWN, 0, 1, pids, xs, ys)
        // Drag UP (smaller screen Y) & RIGHT (larger screen X)
        xs[0] = lstick.cx + lstick.stickMaxTravelPx
        ys[0] = lstick.cy
        engine.processTouchEvent(TouchIsolationEngine.ACTION_MOVE, 0, 1, pids, xs, ys)
        check(engine.lx == Short.MAX_VALUE && engine.ly == 0.toShort(), "Analog stick full RIGHT => +32767 lx")

        xs[0] = lstick.cx
        ys[0] = lstick.cy - lstick.stickMaxTravelPx
        engine.processTouchEvent(TouchIsolationEngine.ACTION_MOVE, 0, 1, pids, xs, ys)
        check(engine.ly == Short.MAX_VALUE && engine.lx == 0.toShort(), "Analog stick full UP => +32767 ly (XInput)")
    }

    private fun testTrackpadRelativeAndReAnchoring() {
        val tp = TrackpadTouchProcessor()
        tp.sensitivity = 1.0f // 1:1 pixel ratio for exact delta assertions
        tp.scrollScale = 0.25f
        tp.showClickZones = true
        tp.configureSurface(widthPx = 2000f, heightPx = 1000f, density = 2.0f, clickZoneHeightPx = 150f)

        val pids = IntArray(16)
        val xs = FloatArray(16)
        val ys = FloatArray(16)

        // 1. Strict relative tracking: ACTION_DOWN emits ZERO movement
        pids[0] = 0; xs[0] = 1200f; ys[0] = 400f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, pids, xs, ys, 1000L)
        check(tp.outDx == 0 && tp.outDy == 0, "Trackpad ACTION_DOWN emits ZERO cursor movement")

        // Drag finger past tap slop (+30, +20)
        xs[0] = 1230f; ys[0] = 420f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 1, pids, xs, ys, 1016L)
        check(tp.outDx == 30 && tp.outDy == 20, "Trackpad 1-finger drag emits exact relative (+30, +20)", "dx=${tp.outDx}, dy=${tp.outDy}")

        // 2. Add 2nd finger far away at (300, 100) -> enters 2-finger mode with ZERO cursor jump!
        pids[1] = 1; xs[1] = 300f; ys[1] = 100f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 1, 2, pids, xs, ys, 1030L)
        check(tp.outDx == 0 && tp.outDy == 0, "Trackpad 1->2 finger transition emits ZERO cursor jump")

        // 2-finger drag down by +40px on both fingers -> emits scroll, ZERO cursor movement!
        xs[0] = 1230f; ys[0] = 460f
        xs[1] = 300f;  ys[1] = 140f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 2, pids, xs, ys, 1050L)
        check(
            tp.outDx == 0 && tp.outDy == 0 && tp.outScrollY > 0,
            "Trackpad 2-finger drag emits scroll with ZERO cursor jump",
            "dx=${tp.outDx}, dy=${tp.outDy}, scrollY=${tp.outScrollY}"
        )

        // 3. CRITICAL RE-ANCHOR TEST (2 -> 1 finger): Lift Finger 0 (1230,460), leaving Finger 1 at (300,140)!
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_UP, 0, 2, pids, xs, ys, 1070L)
        check(tp.outDx == 0 && tp.outDy == 0, "Trackpad 2->1 finger lift emits ZERO cursor jump")

        // Now move surviving Finger 1 by just (+7, -4) to (307, 136):
        // Without re-anchoring, this would jump by (307 - 1230 = -923px)!
        pids[0] = 1; xs[0] = 307f; ys[0] = 136f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 1, pids, xs, ys, 1086L)
        check(
            tp.outDx == 7 && tp.outDy == -4,
            "After 2->1 re-anchor, surviving finger emits exact (+7, -4) with ZERO jump",
            "got dx=${tp.outDx}, dy=${tp.outDy}"
        )
        // Lift Finger 1
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_UP, 0, 1, pids, xs, ys, 1100L)

        // 4. 1-finger tap -> Left Click pulse, followed quickly by 2nd press -> Click & Drag holds MOUSE_BTN_LEFT!
        pids[0] = 0; xs[0] = 600f; ys[0] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, pids, xs, ys, 2000L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_UP, 0, 1, pids, xs, ys, 2080L)
        check(tp.outLeftTapPulse, "1-finger quick tap emits Left Click pulse")

        // Double-tap & hold 100ms later
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, pids, xs, ys, 2180L)
        check((tp.outMouseButtons and Protocol.MOUSE_BTN_LEFT) != 0, "Double-tap & hold engages Left Mouse Click & Drag")
        xs[0] = 625f; ys[0] = 310f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 1, pids, xs, ys, 2200L)
        check(tp.outDx == 25 && tp.outDy == 10 && (tp.outMouseButtons and Protocol.MOUSE_BTN_LEFT) != 0, "Click & Drag moves cursor while holding Left button")
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_UP, 0, 1, pids, xs, ys, 2240L)
        check(tp.outMouseButtons == 0, "Lifting Click & Drag releases Left button")

        // 5. 2-finger quick tap -> Right Click pulse
        pids[0] = 0; xs[0] = 500f; ys[0] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, pids, xs, ys, 3000L)
        pids[1] = 1; xs[1] = 620f; ys[1] = 300f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 1, 2, pids, xs, ys, 3020L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_UP, 1, 2, pids, xs, ys, 3090L)
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_UP, 0, 1, pids, xs, ys, 3110L)
        check(tp.outRightTapPulse, "2-finger quick tap emits Right Click pulse")

        // 6. Dedicated Left Click zone held simultaneously while dragging cursor on pad
        pids[0] = 0; xs[0] = 300f; ys[0] = 920f // bottom-left click zone
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_DOWN, 0, 1, pids, xs, ys, 4000L)
        check((tp.outMouseButtons and Protocol.MOUSE_BTN_LEFT) != 0 && tp.outDx == 0, "Bottom-left click zone asserts Left Click")
        pids[1] = 1; xs[1] = 900f; ys[1] = 400f // pad cursor finger
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_POINTER_DOWN, 1, 2, pids, xs, ys, 4010L)
        xs[1] = 940f; ys[1] = 415f
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_MOVE, 0, 2, pids, xs, ys, 4026L)
        check(
            tp.outDx == 40 && tp.outDy == 15 && (tp.outMouseButtons and Protocol.MOUSE_BTN_LEFT) != 0,
            "Simultaneous Left-Click zone hold + pad drag works independently with zero jump"
        )
        tp.processTouchEvent(TrackpadTouchProcessor.ACTION_CANCEL, 0, 2, pids, xs, ys, 4040L)
        check(tp.outMouseButtons == 0, "Trackpad ACTION_CANCEL releases all mouse buttons")
    }
}

fun main() {
    val failures = Stage3CoreTestRunner.runAll()
    if (failures != 0) kotlin.system.exitProcess(1)
}
