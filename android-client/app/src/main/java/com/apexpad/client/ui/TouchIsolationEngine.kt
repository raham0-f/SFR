package com.apexpad.client.ui

import com.apexpad.client.model.AnalogAxis
import com.apexpad.client.model.ControlItem
import com.apexpad.client.model.ControlType
import com.apexpad.client.model.ProfileTuning
import com.apexpad.client.protocol.Protocol
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin, zero-allocation multi-touch pointer isolation & control compilation engine.
 *
 * Guarantees:
 *  - Pre-allocated fixed-size arrays: `pointerToControl = IntArray(16)`, `controlOwnerPointer = IntArray(32)`,
 *    and `compiled = Array(32) { CompiledControl() }`. ZERO allocations during Play Mode!
 *  - Strict per-pointer isolation: once a pointerId captures a pedal, stick, D-Pad, or touchpad,
 *    ONLY that exact pointerId drives it until its specific ACTION_POINTER_UP / ACTION_UP.
 *  - On ACTION_POINTER_UP, ONLY `actionIndex` is released; all other held pointers remain untouched.
 *  - Final `buttonsBitmask` is ALWAYS recomputed from zero by OR-ing `externalHardwareMask` (Volume keys)
 *    with every currently pressed control's `mappedButtonMask` (and D-Pad mask), eliminating any
 *    single-button vs. multi-button Combo interference.
 *  - On ACTION_CANCEL or clearAllTouches(), all pointers and outputs immediately reset to neutral zero.
 */
class TouchIsolationEngine {

    /** Pre-allocated flattened pixel hitbox & runtime state for a single control. */
    class CompiledControl {
        var id: String = ""
        var type: ControlType = ControlType.BUTTON
        var mappedButtonMask: Int = 0
        var mappedAnalogAxis: AnalogAxis = AnalogAxis.NONE
        var label: String = ""
        var opacity: Float = 0.85f
        var visible: Boolean = true
        var isActionRecenter: Boolean = false
        var analogEnabled: Boolean = true

        // Pre-computed pixel bounds (recomputed only on profile load / resize / edit exit)
        var left: Float = 0f
        var top: Float = 0f
        var right: Float = 0f
        var bottom: Float = 0f
        var cx: Float = 0f
        var cy: Float = 0f
        var radius: Float = 0f
        var stickMaxTravelPx: Float = 1f

        // Pre-computed pedal percentage tick Y coordinates
        var tickCount: Int = 0
        val tickY: FloatArray = FloatArray(10)
        val tickPct: IntArray = IntArray(10)

        // Live Play-Mode state (mutated in-place, zero allocations)
        var activePointerCount: Int = 0
        var isPressed: Boolean = false
        var dpadMask: Int = 0
        var pedalValue: Float = 0f       // 0.0..1.0
        var stickNormX: Float = 0f       // -1.0..+1.0 (+right)
        var stickNormY: Float = 0f       // -1.0..+1.0 (+up, XInput convention)
        var floatOriginX: Float = 0f
        var floatOriginY: Float = 0f
        var touchpadLastX: Float = 0f
        var touchpadLastY: Float = 0f
        var touchpadDownX: Float = 0f
        var touchpadDownY: Float = 0f
        var touchpadDragged: Boolean = false
        val detentState: PedalDetentState = PedalDetentState()

        fun resetRuntimeState() {
            activePointerCount = 0
            isPressed = false
            dpadMask = 0
            pedalValue = 0f
            stickNormX = 0f
            stickNormY = 0f
            floatOriginX = cx
            floatOriginY = cy
            touchpadDragged = false
            detentState.reset()
        }
    }

    val compiled: Array<CompiledControl> = Array(MAX_CONTROLS) { CompiledControl() }
    var compiledCount: Int = 0
        private set

    // Fixed pointerId -> compiled control index mapping (0..15)
    private val pointerToControl: IntArray = IntArray(MAX_POINTERS) { -1 }
    // Exclusive owner pointerId for AnalogStick, GraduatedPedal, DPad, Touchpad (-1 = unowned)
    private val controlOwnerPointer: IntArray = IntArray(MAX_CONTROLS) { -1 }

    // Active tuning snapshot (primitive fields, updated on compileLayout)
    private var pedalGridStepPercent: Int = 25
    private var pedalSnapToSteps: Boolean = false
    private var pedalHapticDetents: Boolean = true
    private var stickDeadzone: Float = 0.08f
    private var floatingSticks: Boolean = false
    private var touchpadDragSlopPx: Float = 12f
    private var touchpadSensitivity: Float = 1.25f

    // External physical keys OR'd cleanly into buttonsBitmask (e.g. Volume Up / Volume Down)
    private var externalHardwareMask: Int = 0

    // ---- Latest recomputed outputs (zero allocations) ----
    var buttonsBitmask: Int = 0
        private set
    var lx: Short = 0
        private set
    var ly: Short = 0
        private set
    var rx: Short = 0
        private set
    var ry: Short = 0
        private set
    var l2: Int = 0
        private set
    var r2: Int = 0
        private set

    // Per-event flags consumed immediately by ControllerCanvasView
    var eventButtonClickHaptic: Boolean = false
        private set
    var eventPedalDetentHaptic: Boolean = false
        private set
    var eventRecenterTriggered: Boolean = false
        private set
    var eventTouchpadTapClick: Boolean = false
        private set
    var eventTouchpadDx: Int = 0
        private set
    var eventTouchpadDy: Int = 0
        private set

    private var tpRemX: Float = 0f
    private var tpRemY: Float = 0f

    /**
     * Compiles normalized ControlItems into flat pixel hitboxes and pre-computed pedal tick
     * Y-coordinates. Called ONLY on profile load, view resize, or exiting Edit Mode.
     */
    fun compileLayout(
        items: List<ControlItem>,
        tuning: ProfileTuning,
        widthPx: Int,
        heightPx: Int,
        topBarInsetPx: Float,
        density: Float
    ) {
        clearAllTouches(keepHardwareKeys = true)

        pedalGridStepPercent = if (tuning.pedalGridStepPercent == 10) 10 else 25
        pedalSnapToSteps = tuning.pedalSnapToSteps
        pedalHapticDetents = tuning.pedalHapticDetents
        stickDeadzone = tuning.stickDeadzone.coerceIn(0f, 0.35f)
        floatingSticks = tuning.floatingSticks
        touchpadDragSlopPx = 8f * density
        touchpadSensitivity = tuning.trackpadSensitivity

        val usableTop = topBarInsetPx
        val usableHeight = (heightPx.toFloat() - usableTop).coerceAtLeast(1f)
        val w = widthPx.toFloat().coerceAtLeast(1f)
        val minDim = min(w, usableHeight)

        val count = min(items.size, MAX_CONTROLS)
        compiledCount = count

        for (i in 0 until count) {
            val item = items[i]
            val c = compiled[i]
            c.id = item.id
            c.type = item.controlType
            c.mappedButtonMask = item.mappedButtonMask
            c.mappedAnalogAxis = item.mappedAnalogAxis
            c.label = item.customLabel.ifEmpty {
                if (item.mappedButtonMask != 0) com.apexpad.client.model.DefaultProfiles.formatButtonMask(item.mappedButtonMask)
                else item.controlType.wireName
            }
            c.opacity = item.opacity.coerceIn(0.2f, 1.0f)
            c.visible = item.visible
            c.isActionRecenter = item.isActionRecenter
            c.analogEnabled = if (item.controlType == ControlType.GRADUATED_PEDAL) {
                tuning.isPedalAnalogEnabled(item)
            } else {
                false
            }

            val cx = (item.xPercent * w).coerceIn(16f, w - 16f)
            val cy = (usableTop + item.yPercent * usableHeight).coerceIn(usableTop + 16f, heightPx - 16f)
            c.cx = cx
            c.cy = cy

            val baseW: Float
            val baseH: Float
            when (item.controlType) {
                ControlType.BUTTON -> {
                    baseW = minDim * 0.145f
                    baseH = minDim * 0.145f
                }
                ControlType.ANALOG_STICK -> {
                    val d = minDim * 0.31f
                    baseW = d
                    baseH = d
                }
                ControlType.DPAD -> {
                    val d = minDim * 0.30f
                    baseW = d
                    baseH = d
                }
                ControlType.GRADUATED_PEDAL -> {
                    baseW = w * 0.105f
                    baseH = usableHeight * 0.56f
                }
                ControlType.TOUCHPAD -> {
                    baseW = w * 0.25f
                    baseH = usableHeight * 0.27f
                }
            }

            val halfW = (baseW * item.widthScale) * 0.5f
            val halfH = (baseH * item.heightScale) * 0.5f

            c.left = (cx - halfW).coerceAtLeast(2f)
            c.right = (cx + halfW).coerceAtMost(w - 2f)
            c.top = (cy - halfH).coerceAtLeast(usableTop + 2f)
            c.bottom = (cy + halfH).coerceAtMost(heightPx - 2f)
            c.cx = (c.left + c.right) * 0.5f
            c.cy = (c.top + c.bottom) * 0.5f
            c.radius = min(c.right - c.left, c.bottom - c.top) * 0.5f
            c.stickMaxTravelPx = (c.radius * 0.72f).coerceAtLeast(10f)

            if (item.controlType == ControlType.GRADUATED_PEDAL) {
                c.tickCount = PedalMath.computeTickCoordinates(
                    c.top, c.bottom, pedalGridStepPercent, c.tickY, c.tickPct
                )
            } else {
                c.tickCount = 0
            }
            c.resetRuntimeState()
        }
        recomputeOutputs()
    }

    /** Updates external hardware button bitmask (e.g. physical Volume Up/Down keys) and recomputes mask. */
    fun setExternalHardwareMask(mask: Int) {
        if (externalHardwareMask != mask) {
            externalHardwareMask = mask and 0xFFFF
            recomputeOutputs()
        }
    }

    fun getCapturedControlForPointer(pointerId: Int): Int =
        if (pointerId in 0 until MAX_POINTERS) pointerToControl[pointerId] else -1

    /**
     * Pure primitive multi-touch event handler (ZERO allocations).
     * Mirrors Android MotionEvent action constants:
     *   0 = ACTION_DOWN, 1 = ACTION_UP, 2 = ACTION_MOVE, 3 = ACTION_CANCEL,
     *   5 = ACTION_POINTER_DOWN, 6 = ACTION_POINTER_UP.
     */
    fun processTouchEvent(
        actionMasked: Int,
        actionIndex: Int,
        pointerCount: Int,
        pointerIds: IntArray,
        xs: FloatArray,
        ys: FloatArray
    ) {
        eventButtonClickHaptic = false
        eventPedalDetentHaptic = false
        eventRecenterTriggered = false
        eventTouchpadTapClick = false
        eventTouchpadDx = 0
        eventTouchpadDy = 0

        when (actionMasked) {
            ACTION_DOWN -> {
                // ACTION_DOWN always starts a brand-new gesture; wipe any stale pointer ownership
                // if an Android notification/overlay swallowed an earlier ACTION_UP!
                clearAllTouches(keepHardwareKeys = true)
                if (actionIndex in 0 until pointerCount) {
                    handlePointerDown(pointerIds[actionIndex], xs[actionIndex], ys[actionIndex])
                }
            }
            ACTION_POINTER_DOWN -> {
                if (actionIndex in 0 until pointerCount) {
                    handlePointerDown(pointerIds[actionIndex], xs[actionIndex], ys[actionIndex])
                }
            }
            ACTION_MOVE -> {
                for (i in 0 until pointerCount) {
                    val pid = pointerIds[i]
                    if (pid in 0 until MAX_POINTERS) {
                        val cIdx = pointerToControl[pid]
                        if (cIdx >= 0) {
                            handlePointerMoveOnControl(pid, cIdx, xs[i], ys[i])
                        }
                    }
                }
            }
            ACTION_UP, ACTION_POINTER_UP -> {
                // Strictly release ONLY actionIndex so other active pointers/pedals never drop or jump!
                if (actionIndex in 0 until pointerCount) {
                    handlePointerUp(pointerIds[actionIndex])
                }
            }
            ACTION_CANCEL -> {
                clearAllTouches(keepHardwareKeys = false)
                return
            }
        }

        recomputeOutputs()
    }

    /**
     * Immediately releases every active touch pointer and resets all controls to neutral zero.
     */
    fun clearAllTouches(keepHardwareKeys: Boolean = false) {
        for (p in 0 until MAX_POINTERS) pointerToControl[p] = -1
        for (c in 0 until MAX_CONTROLS) {
            controlOwnerPointer[c] = -1
            if (c < compiledCount) compiled[c].resetRuntimeState()
        }
        if (!keepHardwareKeys) {
            externalHardwareMask = 0
        }
        tpRemX = 0f
        tpRemY = 0f
        recomputeOutputs()
    }

    /**
     * Computes left & right edge vertical bounds (in pixels) for Android's
     * setSystemGestureExclusionRects, centered on active edge pedals/triggers and
     * strictly clamped to Android's 200dp per-edge limit.
     * Writes [leftTop, leftBottom, rightTop, rightBottom] into caller-owned FloatArray(4).
     */
    fun computeEdgeExclusionBounds(
        widthPx: Int,
        heightPx: Int,
        maxEdgeHeightPx: Float,
        outBounds: FloatArray
    ) {
        val leftZoneX = widthPx * 0.20f
        val rightZoneX = widthPx * 0.80f

        var leftCenterSum = 0f
        var leftCount = 0
        var rightCenterSum = 0f
        var rightCount = 0

        for (i in 0 until compiledCount) {
            val c = compiled[i]
            if (!c.visible) continue
            val weight = if (c.type == ControlType.GRADUATED_PEDAL) 4 else 1
            if (c.left <= leftZoneX) {
                leftCenterSum += c.cy * weight
                leftCount += weight
            }
            if (c.right >= rightZoneX) {
                rightCenterSum += c.cy * weight
                rightCount += weight
            }
        }

        val halfH = maxEdgeHeightPx * 0.5f
        val leftCy = if (leftCount > 0) leftCenterSum / leftCount else heightPx * 0.55f
        val rightCy = if (rightCount > 0) rightCenterSum / rightCount else heightPx * 0.55f

        val lt = (leftCy - halfH).coerceIn(0f, max(0f, heightPx - maxEdgeHeightPx))
        val rt = (rightCy - halfH).coerceIn(0f, max(0f, heightPx - maxEdgeHeightPx))

        outBounds[0] = lt
        outBounds[1] = (lt + maxEdgeHeightPx).coerceAtMost(heightPx.toFloat())
        outBounds[2] = rt
        outBounds[3] = (rt + maxEdgeHeightPx).coerceAtMost(heightPx.toFloat())
    }

    private fun handlePointerDown(pid: Int, x: Float, y: Float) {
        if (pid !in 0 until MAX_POINTERS) return
        val hitIdx = hitTestForDown(pid, x, y)
        if (hitIdx < 0) return

        pointerToControl[pid] = hitIdx
        val c = compiled[hitIdx]

        when (c.type) {
            ControlType.BUTTON -> {
                c.activePointerCount++
                c.isPressed = true
                eventButtonClickHaptic = true
                if (c.isActionRecenter) {
                    eventRecenterTriggered = true
                }
            }
            ControlType.GRADUATED_PEDAL -> {
                controlOwnerPointer[hitIdx] = pid
                c.activePointerCount = 1
                c.isPressed = true
                c.pedalValue = PedalMath.computePedalValue(
                    y, c.top, c.bottom, c.analogEnabled, pedalGridStepPercent, pedalSnapToSteps
                )
                if (c.analogEnabled) {
                    c.detentState.onTouchDown(c.pedalValue * 100f, pedalGridStepPercent)
                } else {
                    eventButtonClickHaptic = true
                }
            }
            ControlType.ANALOG_STICK -> {
                controlOwnerPointer[hitIdx] = pid
                c.activePointerCount = 1
                c.isPressed = true
                if (floatingSticks) {
                    c.floatOriginX = x.coerceIn(c.left + c.radius * 0.35f, c.right - c.radius * 0.35f)
                    c.floatOriginY = y.coerceIn(c.top + c.radius * 0.35f, c.bottom - c.radius * 0.35f)
                    c.stickNormX = 0f
                    c.stickNormY = 0f
                } else {
                    c.floatOriginX = c.cx
                    c.floatOriginY = c.cy
                    updateStickAxes(c, x, y)
                }
            }
            ControlType.DPAD -> {
                controlOwnerPointer[hitIdx] = pid
                c.activePointerCount = 1
                c.isPressed = true
                val prev = c.dpadMask
                updateDpadMask(c, x, y)
                if (c.dpadMask != 0 && c.dpadMask != prev) {
                    eventButtonClickHaptic = true
                }
            }
            ControlType.TOUCHPAD -> {
                controlOwnerPointer[hitIdx] = pid
                c.activePointerCount = 1
                c.isPressed = true
                c.touchpadLastX = x
                c.touchpadLastY = y
                c.touchpadDownX = x
                c.touchpadDownY = y
                c.touchpadDragged = false
                tpRemX = 0f
                tpRemY = 0f
            }
        }
    }

    private fun handlePointerMoveOnControl(pid: Int, cIdx: Int, x: Float, y: Float) {
        val c = compiled[cIdx]
        when (c.type) {
            ControlType.BUTTON -> {
                // Keep button engaged while held by this pointerId
            }
            ControlType.GRADUATED_PEDAL -> {
                if (controlOwnerPointer[cIdx] != pid) return
                val newVal = PedalMath.computePedalValue(
                    y, c.top, c.bottom, c.analogEnabled, pedalGridStepPercent, pedalSnapToSteps
                )
                c.pedalValue = newVal
                if (c.analogEnabled && pedalHapticDetents) {
                    if (c.detentState.update(newVal * 100f, pedalGridStepPercent)) {
                        eventPedalDetentHaptic = true
                    }
                }
            }
            ControlType.ANALOG_STICK -> {
                if (controlOwnerPointer[cIdx] != pid) return
                updateStickAxes(c, x, y)
            }
            ControlType.DPAD -> {
                if (controlOwnerPointer[cIdx] != pid) return
                val prev = c.dpadMask
                updateDpadMask(c, x, y)
                if (c.dpadMask != prev && c.dpadMask != 0) {
                    eventButtonClickHaptic = true
                }
            }
            ControlType.TOUCHPAD -> {
                if (controlOwnerPointer[cIdx] != pid) return
                val rawDx = x - c.touchpadLastX
                val rawDy = y - c.touchpadLastY
                c.touchpadLastX = x
                c.touchpadLastY = y

                if (!c.touchpadDragged) {
                    val dist = hypot(x - c.touchpadDownX, y - c.touchpadDownY)
                    if (dist >= touchpadDragSlopPx) {
                        c.touchpadDragged = true
                    }
                }
                if (c.touchpadDragged) {
                    val sx = rawDx * touchpadSensitivity + tpRemX
                    val sy = rawDy * touchpadSensitivity + tpRemY
                    val ix = sx.toInt()
                    val iy = sy.toInt()
                    tpRemX = sx - ix
                    tpRemY = sy - iy
                    eventTouchpadDx += ix
                    eventTouchpadDy += iy
                }
            }
        }
    }

    private fun handlePointerUp(pid: Int) {
        if (pid !in 0 until MAX_POINTERS) return
        val cIdx = pointerToControl[pid]
        if (cIdx < 0) return
        pointerToControl[pid] = -1

        val c = compiled[cIdx]
        when (c.type) {
            ControlType.BUTTON -> {
                c.activePointerCount = (c.activePointerCount - 1).coerceAtLeast(0)
                if (c.activePointerCount == 0) {
                    c.isPressed = false
                }
            }
            ControlType.GRADUATED_PEDAL -> {
                if (controlOwnerPointer[cIdx] == pid) {
                    controlOwnerPointer[cIdx] = -1
                    c.activePointerCount = 0
                    c.isPressed = false
                    c.pedalValue = 0f
                    c.detentState.reset()
                }
            }
            ControlType.ANALOG_STICK -> {
                if (controlOwnerPointer[cIdx] == pid) {
                    controlOwnerPointer[cIdx] = -1
                    c.activePointerCount = 0
                    c.isPressed = false
                    c.stickNormX = 0f
                    c.stickNormY = 0f
                    c.floatOriginX = c.cx
                    c.floatOriginY = c.cy
                }
            }
            ControlType.DPAD -> {
                if (controlOwnerPointer[cIdx] == pid) {
                    controlOwnerPointer[cIdx] = -1
                    c.activePointerCount = 0
                    c.isPressed = false
                    c.dpadMask = 0
                }
            }
            ControlType.TOUCHPAD -> {
                if (controlOwnerPointer[cIdx] == pid) {
                    controlOwnerPointer[cIdx] = -1
                    if (!c.touchpadDragged) {
                        eventTouchpadTapClick = true
                        eventButtonClickHaptic = true
                    }
                    c.activePointerCount = 0
                    c.isPressed = false
                    c.touchpadDragged = false
                    tpRemX = 0f
                    tpRemY = 0f
                }
            }
        }
    }

    /**
     * Hit-tests visible compiled controls in priority order, rejecting exclusive controls
     * already owned by another active finger.
     */
    private fun hitTestForDown(pid: Int, x: Float, y: Float): Int {
        // Pass 1: Direct hit on Buttons & Graduated Pedals (highest priority)
        for (i in 0 until compiledCount) {
            val c = compiled[i]
            if (!c.visible) continue
            if (c.type == ControlType.BUTTON) {
                if (x >= c.left && x <= c.right && y >= c.top && y <= c.bottom) return i
            } else if (c.type == ControlType.GRADUATED_PEDAL) {
                if (controlOwnerPointer[i] == -1 || controlOwnerPointer[i] == pid) {
                    if (x >= c.left && x <= c.right && y >= c.top && y <= c.bottom) return i
                }
            }
        }
        // Pass 2: D-Pad, Analog Sticks, Hybrid Touchpad
        for (i in 0 until compiledCount) {
            val c = compiled[i]
            if (!c.visible) continue
            if (controlOwnerPointer[i] != -1 && controlOwnerPointer[i] != pid) continue
            when (c.type) {
                ControlType.DPAD, ControlType.TOUCHPAD -> {
                    if (x >= c.left && x <= c.right && y >= c.top && y <= c.bottom) return i
                }
                ControlType.ANALOG_STICK -> {
                    val dx = x - c.cx
                    val dy = y - c.cy
                    val hitRadius = c.radius * 1.12f
                    if (dx * dx + dy * dy <= hitRadius * hitRadius) return i
                }
                else -> {}
            }
        }
        return -1
    }

    private fun updateStickAxes(c: CompiledControl, x: Float, y: Float) {
        val dx = x - c.floatOriginX
        // Invert screen Y so dragging UP produces +1.0f (XInput +ly / +ry convention!)
        val dy = -(y - c.floatOriginY)
        val dist = hypot(dx, dy)
        val maxTravel = c.stickMaxTravelPx
        val normMag = (dist / maxTravel).coerceIn(0f, 1f)

        if (normMag <= stickDeadzone || dist < 1e-4f) {
            c.stickNormX = 0f
            c.stickNormY = 0f
            return
        }

        val rescaledMag = ((normMag - stickDeadzone) / (1.0f - stickDeadzone)).coerceIn(0f, 1f)
        val invDist = 1.0f / dist
        c.stickNormX = (dx * invDist) * rescaledMag
        c.stickNormY = (dy * invDist) * rescaledMag
    }

    private fun updateDpadMask(c: CompiledControl, x: Float, y: Float) {
        val dx = x - c.cx
        val dy = y - c.cy
        val deadR = c.radius * 0.20f
        if (dx * dx + dy * dy < deadR * deadR) {
            c.dpadMask = 0
            return
        }
        var mask = 0
        val threshold = 0.42f // Allows crisp 8-way diagonals without accidental cross-triggers
        val ax = abs(dx)
        val ay = abs(dy)
        if (ax >= ay * threshold) {
            mask = mask or if (dx > 0f) Protocol.BTN_DPAD_RIGHT else Protocol.BTN_DPAD_LEFT
        }
        if (ay >= ax * threshold) {
            mask = mask or if (dy < 0f) Protocol.BTN_DPAD_UP else Protocol.BTN_DPAD_DOWN
        }
        c.dpadMask = mask
    }

    /**
     * Recomputes `buttonsBitmask` cleanly from scratch (0) by OR-ing external hardware keys
     * with every currently active touch control, plus extracts all analog axes & triggers.
     */
    private fun recomputeOutputs() {
        var mask = externalHardwareMask
        var outLx: Short = 0
        var outLy: Short = 0
        var outRx: Short = 0
        var outRy: Short = 0
        var outL2 = 0
        var outR2 = 0

        for (i in 0 until compiledCount) {
            val c = compiled[i]
            if (!c.visible) continue
            when (c.type) {
                ControlType.BUTTON -> {
                    if (c.isPressed && !c.isActionRecenter) {
                        mask = mask or c.mappedButtonMask
                    }
                }
                ControlType.DPAD -> {
                    if (c.isPressed) {
                        mask = mask or c.dpadMask
                    }
                }
                ControlType.ANALOG_STICK -> {
                    if (c.mappedAnalogAxis == AnalogAxis.LEFT_STICK) {
                        outLx = Protocol.packAxis16(c.stickNormX)
                        outLy = Protocol.packAxis16(c.stickNormY)
                    } else if (c.mappedAnalogAxis == AnalogAxis.RIGHT_STICK) {
                        outRx = Protocol.packAxis16(c.stickNormX)
                        outRy = Protocol.packAxis16(c.stickNormY)
                    }
                }
                ControlType.GRADUATED_PEDAL -> {
                    when (c.mappedAnalogAxis) {
                        AnalogAxis.L2_BRAKE -> {
                            outL2 = max(outL2, PedalMath.toTriggerByte(c.pedalValue))
                        }
                        AnalogAxis.R2_THROTTLE -> {
                            outR2 = max(outR2, PedalMath.toTriggerByte(c.pedalValue))
                        }
                        AnalogAxis.CLUTCH_RY_POS, AnalogAxis.HANDBRAKE_RY_POS -> {
                            val clutchVal = PedalMath.toPositiveAxis16(c.pedalValue)
                            if (clutchVal > outRy) outRy = clutchVal
                        }
                        else -> {}
                    }
                }
                ControlType.TOUCHPAD -> {
                    // Tap-click pulse is dispatched separately; dragging emits relative mouse deltas
                }
            }
        }

        buttonsBitmask = mask and 0xFFFF
        lx = outLx
        ly = outLy
        rx = outRx
        ry = outRy
        l2 = outL2
        r2 = outR2
    }

    companion object {
        const val MAX_CONTROLS: Int = 32
        const val MAX_POINTERS: Int = 16

        // Mirrors of android.view.MotionEvent action constants so engine stays pure JVM-testable
        const val ACTION_DOWN: Int = 0
        const val ACTION_UP: Int = 1
        const val ACTION_MOVE: Int = 2
        const val ACTION_CANCEL: Int = 3
        const val ACTION_POINTER_DOWN: Int = 5
        const val ACTION_POINTER_UP: Int = 6
    }
}
