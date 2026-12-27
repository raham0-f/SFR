package com.apexpad.client.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.apexpad.client.model.AnalogAxis
import com.apexpad.client.model.ControlItem
import com.apexpad.client.model.ControlType
import com.apexpad.client.model.ControllerProfile
import com.apexpad.client.model.OperatingMode
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexProceduralTextures
import com.apexpad.client.theme.ApexTheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Unified, zero-GC 120Hz custom Canvas surface rendering:
 *  - Mode 1: PS5 DualSense Controller Mode (sticks, D-Pad, face buttons, L1/R1, L2/R2, hybrid central touchpad)
 *  - Mode 2: Physical Racing Steering Wheel Cockpit (NO on-screen wheel icon! Graduated % pedals + optional
 *            3rd analog clutch/handbrake slider, paddle shifters, DRS/ERS/CAM/PAUSE, Recenter, and live
 *            non-interactive steering angle telemetry bar)
 *  - Interactive Edit Mode (drag-to-move, optional snap-to-grid, selection highlight, hidden-control ghosts)
 *
 * Hot-path guarantee: ZERO heap allocations inside onDraw() and onTouchEvent().
 */
class ControllerCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface InputCallbacks {
        fun onControllerInputChanged(
            buttonsBitmask: Int,
            lx: Short,
            ly: Short,
            rx: Short,
            ry: Short,
            l2: Int,
            r2: Int
        )
        fun onHybridTouchpadMove(dx: Int, dy: Int)
        fun onRecenterSteeringRequested()
        fun onButtonHapticRequested(hostView: View)
        fun onPedalDetentHapticRequested(hostView: View)
    }

    interface EditModeCallbacks {
        fun onControlSelected(control: ControlItem?)
        fun onControlMoved(control: ControlItem)
    }

    var inputCallbacks: InputCallbacks? = null
    var editCallbacks: EditModeCallbacks? = null

    val touchEngine: TouchIsolationEngine = TouchIsolationEngine()

    private val density: Float = resources.displayMetrics.density
    private var topBarInsetPx: Float = 44f * density

    private var activeProfile: ControllerProfile? = null
    private var activeMode: OperatingMode = OperatingMode.CONTROLLER
    private var amoledDimMode: Boolean = false

    // Live server Lightbar RGB & Racing steering telemetry (updated lock-free, zero GC)
    private var lightbarColor: Int = Color.rgb(0, 110, 255)
    private var steeringNormalized: Float = 0f // -1.0..+1.0
    private var steeringPausedFlat: Boolean = false

    // Edit Mode state
    var isEditMode: Boolean = false
        private set
    var snapToGrid: Boolean = true
    var selectedControlId: String? = null
        private set
    private var draggingItem: ControlItem? = null
    private var dragOffsetX: Float = 0f
    private var dragOffsetY: Float = 0f

    // Hybrid Touchpad tap-click momentary pulse (pre-allocated Runnable -> zero GC)
    private var touchpadClickPulseActive: Boolean = false
    private val clearTouchpadPulseRunnable = Runnable {
        touchpadClickPulseActive = false
        dispatchLatestControllerOutputs()
        invalidate()
    }

    // ---- Pre-allocated temporary buffers for onTouchEvent & onDraw (ZERO GC!) ----
    private val tmpPointerIds = IntArray(TouchIsolationEngine.MAX_POINTERS)
    private val tmpXs = FloatArray(TouchIsolationEngine.MAX_POINTERS)
    private val tmpYs = FloatArray(TouchIsolationEngine.MAX_POINTERS)
    private val tmpRect = RectF()
    private val tmpInnerRect = RectF()
    private val tmpExclusionBounds = FloatArray(4)
    private val leftExclusionRect = Rect()
    private val rightExclusionRect = Rect()
    private val exclusionRectList = ArrayList<Rect>(2).apply {
        add(leftExclusionRect)
        add(rightExclusionRect)
    }

    // ---- Pre-allocated Paint objects (ZERO allocations during 120Hz rendering!) ----
    private val grainPaint = Paint()
    private val pedalGroovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val thinStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 5f * density), 0f)
    }
    private val symmetryGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 14f * density
        isFakeBoldText = true
    }
    private val tickTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        textSize = 10f * density
        fontFeatureSettings = "tnum"
    }
    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 13.5f * density
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
    }
    private val subLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 9.5f * density
        isFakeBoldText = true
    }
    private val gridPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }

    fun applyTheme() {
        invalidate()
    }

    init {
        isClickable = true
        isFocusable = true
    }

    fun setTopBarInsetPx(insetPx: Float) {
        if (abs(topBarInsetPx - insetPx) > 0.5f) {
            topBarInsetPx = insetPx
            recompileLayout()
        }
    }

    fun bindProfile(profile: ControllerProfile, mode: OperatingMode) {
        activeProfile = profile
        activeMode = mode
        amoledDimMode = profile.tuning.amoledDimMode
        selectedControlId = null
        draggingItem = null
        recompileLayout()
    }

    fun setOperatingMode(mode: OperatingMode) {
        if (activeMode != mode) {
            activeMode = mode
            selectedControlId = null
            draggingItem = null
            recompileLayout()
        }
    }

    fun setAmoledDimMode(enabled: Boolean) {
        if (amoledDimMode != enabled) {
            amoledDimMode = enabled
            invalidate()
        }
    }

    fun setEditMode(enabled: Boolean) {
        if (isEditMode == enabled) return
        isEditMode = enabled
        draggingItem = null
        if (enabled) {
            clearAllInputsAndReset()
        } else {
            selectedControlId = null
            recompileLayout()
        }
        invalidate()
    }

    fun selectControlById(id: String?) {
        selectedControlId = id
        val item = activeProfile?.controlsFor(activeMode)?.firstOrNull { it.id == id }
        editCallbacks?.onControlSelected(item)
        invalidate()
    }

    fun setLightbarRgb(r: Int, g: Int, b: Int) {
        val c = Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        if (lightbarColor != c) {
            lightbarColor = c
            postInvalidateOnAnimation()
        }
    }

    /** Updates non-interactive top steering lock bar from sensor thread (zero GC). */
    fun updateSteeringTelemetry(normalizedSteer: Float, pausedFlat: Boolean) {
        val clamped = normalizedSteer.coerceIn(-1f, 1f)
        if (abs(clamped - steeringNormalized) > 0.004f || pausedFlat != steeringPausedFlat) {
            steeringNormalized = clamped
            steeringPausedFlat = pausedFlat
            postInvalidateOnAnimation()
        }
    }

    /** Updates physical Volume-key button mask OR'd cleanly with touch controls. */
    fun setExternalHardwareButtonsMask(mask: Int) {
        touchEngine.setExternalHardwareMask(mask)
        dispatchLatestControllerOutputs()
    }

    /** Immediately clears all touches & outputs (called on window focus loss / onPause / Edit Mode). */
    fun clearAllInputsAndReset() {
        removeCallbacks(clearTouchpadPulseRunnable)
        touchpadClickPulseActive = false
        touchEngine.clearAllTouches(keepHardwareKeys = false)
        dispatchLatestControllerOutputs()
        invalidate()
    }

    /** Re-compiles active profile controls into flat pixel arrays & updates Android edge gesture exclusion rects. */
    fun recompileLayout() {
        val profile = activeProfile ?: return
        if (width <= 0 || height <= 0) return

        val controls = profile.controlsFor(activeMode)
        touchEngine.compileLayout(
            items = controls,
            tuning = profile.tuning,
            widthPx = width,
            heightPx = height,
            topBarInsetPx = topBarInsetPx,
            density = density
        )
        applyEdgeSystemGestureExclusions()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recompileLayout()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            clearAllInputsAndReset()
        }
    }

    /**
     * Protects active left/right edge pedals and triggers from triggering Android's system
     * Back gesture while strictly respecting Android's 200dp vertical exclusion limit per edge.
     */
    private fun applyEdgeSystemGestureExclusions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || width <= 0 || height <= 0) return
        val maxEdgeHeightPx = min(200f * density, height.toFloat())
        val edgeStripWidthPx = (44f * density).toInt().coerceAtMost(width / 4)

        touchEngine.computeEdgeExclusionBounds(width, height, maxEdgeHeightPx, tmpExclusionBounds)
        leftExclusionRect.set(
            0,
            tmpExclusionBounds[0].toInt(),
            edgeStripWidthPx,
            tmpExclusionBounds[1].toInt()
        )
        rightExclusionRect.set(
            width - edgeStripWidthPx,
            tmpExclusionBounds[2].toInt(),
            width,
            tmpExclusionBounds[3].toInt()
        )
        systemGestureExclusionRects = exclusionRectList
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isEditMode) {
            return handleEditModeTouch(event)
        }

        val count = min(event.pointerCount, TouchIsolationEngine.MAX_POINTERS)
        for (i in 0 until count) {
            tmpPointerIds[i] = event.getPointerId(i)
            tmpXs[i] = event.getX(i)
            tmpYs[i] = event.getY(i)
        }

        touchEngine.processTouchEvent(
            actionMasked = event.actionMasked,
            actionIndex = event.actionIndex,
            pointerCount = count,
            pointerIds = tmpPointerIds,
            xs = tmpXs,
            ys = tmpYs
        )

        if (touchEngine.eventRecenterTriggered) {
            inputCallbacks?.onRecenterSteeringRequested()
        }
        if (touchEngine.eventPedalDetentHaptic) {
            inputCallbacks?.onPedalDetentHapticRequested(this)
        } else if (touchEngine.eventButtonClickHaptic) {
            inputCallbacks?.onButtonHapticRequested(this)
        }

        if (touchEngine.eventTouchpadDx != 0 || touchEngine.eventTouchpadDy != 0) {
            inputCallbacks?.onHybridTouchpadMove(touchEngine.eventTouchpadDx, touchEngine.eventTouchpadDy)
        }
        if (touchEngine.eventTouchpadTapClick) {
            touchpadClickPulseActive = true
            removeCallbacks(clearTouchpadPulseRunnable)
            postDelayed(clearTouchpadPulseRunnable, TOUCHPAD_CLICK_PULSE_MS)
        }

        dispatchLatestControllerOutputs()
        invalidate()
        return true
    }

    private fun dispatchLatestControllerOutputs() {
        var mask = touchEngine.buttonsBitmask
        if (touchpadClickPulseActive) {
            mask = mask or Protocol.BTN_TOUCHPAD
        }
        inputCallbacks?.onControllerInputChanged(
            buttonsBitmask = mask,
            lx = touchEngine.lx,
            ly = touchEngine.ly,
            rx = touchEngine.rx,
            ry = touchEngine.ry,
            l2 = touchEngine.l2,
            r2 = touchEngine.r2
        )
    }

    // ---- Edit Mode Touch Drag & Select ----

    private fun handleEditModeTouch(event: MotionEvent): Boolean {
        val profile = activeProfile ?: return false
        val items = profile.controlsFor(activeMode)
        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hitIdx = hitTestEditControl(x, y)
                if (hitIdx >= 0 && hitIdx < items.size) {
                    val item = items[hitIdx]
                    val compiled = touchEngine.compiled[hitIdx]
                    draggingItem = item
                    selectedControlId = item.id
                    dragOffsetX = compiled.cx - x
                    dragOffsetY = compiled.cy - y
                    editCallbacks?.onControlSelected(item)
                } else {
                    draggingItem = null
                    selectedControlId = null
                    editCallbacks?.onControlSelected(null)
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val item = draggingItem ?: return true
                val usableHeight = (height.toFloat() - topBarInsetPx).coerceAtLeast(1f)
                var nx = ((x + dragOffsetX) / width.toFloat()).coerceIn(0.04f, 0.96f)
                var ny = ((y + dragOffsetY - topBarInsetPx) / usableHeight).coerceIn(0.06f, 0.94f)
                if (snapToGrid) {
                    nx = (round(nx / GRID_STEP_NORM) * GRID_STEP_NORM).coerceIn(0.04f, 0.96f)
                    ny = (round(ny / GRID_STEP_NORM) * GRID_STEP_NORM).coerceIn(0.06f, 0.94f)
                }
                item.xPercent = nx
                item.yPercent = ny
                recompileLayout()
                editCallbacks?.onControlMoved(item)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                draggingItem = null
                invalidate()
            }
        }
        return true
    }

    private fun hitTestEditControl(x: Float, y: Float): Int {
        // Reverse order so top-drawn controls pick first, including hidden controls in Edit Mode
        for (i in touchEngine.compiledCount - 1 downTo 0) {
            val c = touchEngine.compiled[i]
            val pad = 8f * density
            if (x >= c.left - pad && x <= c.right + pad && y >= c.top - pad && y <= c.bottom + pad) {
                return i
            }
        }
        return -1
    }

    // ---- Zero-GC 120Hz Canvas Rendering ----

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        // 1. Background (pure #000000 in AMOLED Dim Mode; anodized/ceramic grain in Normal Mode)
        if (amoledDimMode) {
            canvas.drawColor(Color.BLACK)
        } else {
            canvas.drawColor(pal.bg)
            grainPaint.shader = ApexProceduralTextures.surfaceGrainShader(pal.isLight)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), grainPaint)
        }

        // 2. Edit Mode snap grid + live turquoise symmetry alignment guides while dragging!
        if (isEditMode) {
            drawEditGrid(canvas)
            drawEditSymmetryGuides(canvas)
        }

        // 3. Mode-specific subtle chrome
        if (activeMode == OperatingMode.RACING) {
            drawRacingSteeringTelemetryBar(canvas)
        } else {
            drawDualSenseLightbarAccent(canvas)
        }

        // 4. Draw all compiled controls from pre-allocated flat array
        for (i in 0 until touchEngine.compiledCount) {
            val c = touchEngine.compiled[i]
            if (!c.visible && !isEditMode) continue

            val alphaMult = if (!c.visible) 0.28f else if (amoledDimMode) c.opacity * 0.58f else c.opacity
            when (c.type) {
                ControlType.BUTTON -> drawButtonControl(canvas, c, alphaMult)
                ControlType.GRADUATED_PEDAL -> drawPedalControl(canvas, c, alphaMult)
                ControlType.ANALOG_STICK -> drawAnalogStickControl(canvas, c, alphaMult)
                ControlType.DPAD -> drawDpadControl(canvas, c, alphaMult)
                ControlType.TOUCHPAD -> drawTouchpadControl(canvas, c, alphaMult)
            }

            if (isEditMode) {
                drawEditDecoration(canvas, c)
            }
        }
    }

    private fun drawEditGrid(canvas: Canvas) {
        val pal = ApexTheme.current
        gridPaint.color = pal.border
        gridPaint.alpha = if (pal.isLight) 120 else 95
        val w = width.toFloat()
        val h = height.toFloat()
        val usableH = h - topBarInsetPx
        val stepX = w * GRID_STEP_NORM
        val stepY = usableH * GRID_STEP_NORM
        var gx = stepX
        while (gx < w) {
            canvas.drawLine(gx, topBarInsetPx, gx, h, gridPaint)
            gx += stepX
        }
        var gy = topBarInsetPx + stepY
        while (gy < h) {
            canvas.drawLine(0f, gy, w, gy, gridPaint)
            gy += stepY
        }
    }

    /**
     * Edit Mode Symmetry Guides (v2.4 Part 1.4): draws subtle turquoise center-axis &
     * mirror/neighbor alignment snap lines while dragging a control (ZERO allocations!).
     */
    private fun drawEditSymmetryGuides(canvas: Canvas) {
        val dragged = draggingItem ?: return
        var dragIdx = -1
        for (i in 0 until touchEngine.compiledCount) {
            if (touchEngine.compiled[i].id == dragged.id) {
                dragIdx = i
                break
            }
        }
        if (dragIdx < 0) return

        val pal = ApexTheme.current
        val d = touchEngine.compiled[dragIdx]
        val w = width.toFloat()
        val h = height.toFloat()
        val midX = w * 0.5f
        val midY = topBarInsetPx + (h - topBarInsetPx) * 0.5f
        val snapTol = 10f * density

        symmetryGuidePaint.color = pal.accent
        symmetryGuidePaint.alpha = 205

        // Center-axis vertical & horizontal snap lines
        if (abs(d.cx - midX) <= snapTol) {
            canvas.drawLine(midX, topBarInsetPx, midX, h, symmetryGuidePaint)
        }
        if (abs(d.cy - midY) <= snapTol) {
            canvas.drawLine(0f, midY, w, midY, symmetryGuidePaint)
        }

        // Neighbor & symmetric left/right mirror alignment lines
        for (i in 0 until touchEngine.compiledCount) {
            if (i == dragIdx) continue
            val other = touchEngine.compiled[i]
            if (!other.visible) continue
            if (abs(other.cx - d.cx) <= snapTol) {
                canvas.drawLine(other.cx, topBarInsetPx, other.cx, h, symmetryGuidePaint)
            }
            if (abs(other.cy - d.cy) <= snapTol) {
                canvas.drawLine(0f, other.cy, w, other.cy, symmetryGuidePaint)
            }
            val mirrorX = w - other.cx
            if (abs(mirrorX - d.cx) <= snapTol) {
                canvas.drawLine(midX, topBarInsetPx, midX, h, symmetryGuidePaint)
                canvas.drawLine(other.cx, other.cy, d.cx, other.cy, symmetryGuidePaint)
            }
        }
    }

    private fun drawDualSenseLightbarAccent(canvas: Canvas) {
        val pal = ApexTheme.current
        val barW = width * 0.24f
        val barH = 3.0f * density
        val left = (width - barW) * 0.5f
        val top = topBarInsetPx + 5f * density
        tmpRect.set(left, top, left + barW, top + barH)
        fillPaint.color = if (lightbarColor == Color.rgb(0, 110, 255)) pal.accent else lightbarColor
        fillPaint.alpha = if (amoledDimMode) 90 else 210
        canvas.drawRoundRect(tmpRect, barH, barH, fillPaint)
    }

    /**
     * Subtle non-interactive F1 steering lock telemetry bar at top edge of Racing Mode.
     * Displays real-time lock deflection (-100%..0..+100%) with zero wheel icon clutter.
     */
    private fun drawRacingSteeringTelemetryBar(canvas: Canvas) {
        val pal = ApexTheme.current
        val barW = width * 0.44f
        val barH = 10f * density
        val left = (width - barW) * 0.5f
        val top = topBarInsetPx + 8f * density
        val midX = width * 0.5f

        tmpRect.set(left, top, left + barW, top + barH)
        fillPaint.color = if (amoledDimMode) Color.argb(36, 255, 255, 255) else pal.card
        canvas.drawRoundRect(tmpRect, barH * 0.5f, barH * 0.5f, fillPaint)

        // Deflection bar growing outward from center (signature turquoise)
        if (!steeringPausedFlat && abs(steeringNormalized) > 0.005f) {
            val halfW = barW * 0.5f
            val fillEnd = midX + steeringNormalized * halfW
            tmpInnerRect.set(min(midX, fillEnd), top + 1.5f * density, max(midX, fillEnd), top + barH - 1.5f * density)
            fillPaint.color = pal.accent
            fillPaint.alpha = if (amoledDimMode) 140 else 235
            canvas.drawRoundRect(tmpInnerRect, barH * 0.4f, barH * 0.4f, fillPaint)
        }

        // Center notch & border
        thinStrokePaint.color = if (steeringPausedFlat) pal.alertAmber else pal.borderBright
        canvas.drawRoundRect(tmpRect, barH * 0.5f, barH * 0.5f, thinStrokePaint)
        canvas.drawLine(midX, top - 2f * density, midX, top + barH + 2f * density, thinStrokePaint)

        // Small status caption beneath telemetry bar (using pre-allocated constant strings -> zero GC)
        subLabelPaint.color = if (steeringPausedFlat) pal.alertAmber else pal.textSecondary
        subLabelPaint.alpha = if (amoledDimMode) 105 else 185
        val caption = if (steeringPausedFlat) LABEL_FLAT_PAUSED else LABEL_STEER_TELEMETRY
        canvas.drawText(caption, midX, top + barH + 12f * density, subLabelPaint)
    }

    private fun drawButtonControl(canvas: Canvas, c: TouchIsolationEngine.CompiledControl, alphaMult: Float) {
        val pal = ApexTheme.current
        val accent = resolveButtonAccent(c)
        val alpha255 = (alphaMult * 255f).toInt().coerceIn(28, 255)
        val w = c.right - c.left
        val h = c.bottom - c.top
        val isRound = abs(w - h) < 6f * density

        tmpRect.set(c.left, c.top, c.right, c.bottom)
        val corner = if (isRound) c.radius else 12f * density

        if (!amoledDimMode) {
            fillPaint.color = if (c.isPressed) pal.accent else pal.card
            fillPaint.alpha = if (c.isPressed) (alpha255 * 0.92f).toInt() else (alpha255 * 0.88f).toInt()
            canvas.drawRoundRect(tmpRect, corner, corner, fillPaint)
            if (!c.isPressed && !isRound) {
                thinStrokePaint.color = pal.keyBevelTop
                canvas.drawLine(c.left + corner, c.top + 1f * density, c.right - corner, c.top + 1f * density, thinStrokePaint)
            }
        } else if (c.isPressed) {
            fillPaint.color = pal.accent
            fillPaint.alpha = 72
            canvas.drawRoundRect(tmpRect, corner, corner, fillPaint)
        }

        strokePaint.color = if (c.isPressed) pal.accentGlow else accent
        strokePaint.alpha = if (amoledDimMode) (alpha255 * 0.72f).toInt() else alpha255
        canvas.drawRoundRect(tmpRect, corner, corner, strokePaint)

        // Centered label
        val textSizePx = min(w, h) * (if (c.label.length <= 2) 0.42f else if (c.label.length <= 5) 0.27f else 0.21f)
        labelPaint.textSize = textSizePx.coerceIn(10f * density, 26f * density)
        labelPaint.color = if (c.isPressed && !amoledDimMode) pal.onAccent else if (c.isActionRecenter) pal.accent else pal.textPrimary
        labelPaint.alpha = alpha255
        val baselineY = c.cy - (labelPaint.descent() + labelPaint.ascent()) * 0.5f
        canvas.drawText(c.label, c.cx, baselineY, labelPaint)
    }

    private fun drawPedalControl(canvas: Canvas, c: TouchIsolationEngine.CompiledControl, alphaMult: Float) {
        val pal = ApexTheme.current
        val isBrake = (c.mappedAnalogAxis == AnalogAxis.L2_BRAKE)
        val fillAccent = if (isBrake) pal.textPrimary else pal.accent
        val borderAccent = if (isBrake) pal.borderBright else pal.accent
        val alpha255 = (alphaMult * 255f).toInt().coerceIn(28, 255)
        val corner = 12f * density
        tmpRect.set(c.left, c.top, c.right, c.bottom)

        // 1. Pedal track background + procedural machined horizontal grip grooves (Part 1.2!)
        if (!amoledDimMode) {
            fillPaint.color = pal.card
            fillPaint.alpha = (alpha255 * 0.92f).toInt()
            canvas.drawRoundRect(tmpRect, corner, corner, fillPaint)
            pedalGroovePaint.shader = ApexProceduralTextures.pedalGrooveShader(pal.isLight, density)
            canvas.drawRoundRect(tmpRect, corner, corner, pedalGroovePaint)
        }

        // 2. Dynamic active fill rising cleanly from bottom to active level
        if (c.pedalValue > 0.002f) {
            val fillTop = if (c.analogEnabled) {
                val h = c.bottom - c.top
                val margin = h * PedalMath.CLAMP_MARGIN_FRACTION
                val y0 = c.bottom - margin
                val y100 = c.top + margin
                (y0 - c.pedalValue * (y0 - y100)).coerceIn(c.top, c.bottom)
            } else {
                c.top
            }
            tmpFillRect.set(c.left + 2f * density, fillTop, c.right - 2f * density, c.bottom - 2f * density)
            fillPaint.color = fillAccent
            fillPaint.alpha = if (amoledDimMode) 75 else if (isBrake) (alpha255 * 0.34f).toInt() else (alpha255 * 0.72f).toInt()
            canvas.drawRoundRect(tmpFillRect, corner * 0.7f, corner * 0.7f, fillPaint)
        }

        // 3. Graduated percentage ticks (ONLY when sensitivity analog mode is ON!)
        if (c.analogEnabled) {
            thinStrokePaint.color = pal.textSecondary
            thinStrokePaint.alpha = if (amoledDimMode) 70 else 110
            tickTextPaint.color = pal.textSecondary
            tickTextPaint.alpha = if (amoledDimMode) 105 else 185
            tickTextPaint.textSize = if (c.tickCount > 5) 8.5f * density else 10f * density

            val tickLeft = c.left + 4f * density
            val tickRight = c.right - 4f * density
            val labelRightX = c.right - 6f * density

            for (t in 0 until c.tickCount) {
                val ty = c.tickY[t]
                val pct = c.tickPct[t]
                canvas.drawLine(tickLeft, ty, tickRight, ty, thinStrokePaint)
                if (c.tickCount <= 5 || pct % 20 == 0) {
                    canvas.drawText(PERCENT_LABELS[pct], labelRightX, ty - 2f * density, tickTextPaint)
                }
            }

            // 4. Live tabular percentage readout pinned cleanly ABOVE the pedal box
            val pctInt = PedalMath.toPercentInt(c.pedalValue)
            readoutPaint.color = if (c.isPressed) pal.accent else pal.textPrimary
            readoutPaint.alpha = if (amoledDimMode) 130 else 225
            canvas.drawText(PERCENT_LABELS[pctInt], c.cx, c.top - 7f * density, readoutPaint)
        }

        // 5. Outer border & bottom pedal title
        strokePaint.color = if (c.isPressed) pal.accentGlow else borderAccent
        strokePaint.alpha = if (amoledDimMode) (alpha255 * 0.75f).toInt() else alpha255
        canvas.drawRoundRect(tmpRect, corner, corner, strokePaint)

        subLabelPaint.color = pal.textPrimary
        subLabelPaint.alpha = (alpha255 * 0.88f).toInt()
        canvas.drawText(c.label, c.cx, c.bottom - 7f * density, subLabelPaint)
    }

    private fun drawAnalogStickControl(canvas: Canvas, c: TouchIsolationEngine.CompiledControl, alphaMult: Float) {
        val pal = ApexTheme.current
        val alpha255 = (alphaMult * 255f).toInt().coerceIn(28, 255)
        val baseX = c.floatOriginX
        val baseY = c.floatOriginY

        if (!amoledDimMode) {
            fillPaint.color = pal.cardSub
            fillPaint.alpha = (alpha255 * 0.85f).toInt()
            canvas.drawCircle(baseX, baseY, c.radius, fillPaint)
        }
        strokePaint.color = if (c.isPressed) pal.accent else pal.borderBright
        strokePaint.alpha = if (amoledDimMode) (alpha255 * 0.65f).toInt() else alpha255
        canvas.drawCircle(baseX, baseY, c.radius, strokePaint)

        // Inner thumb cap offset (invert stickNormY back to screen Y-down)
        val knobX = baseX + c.stickNormX * c.stickMaxTravelPx
        val knobY = baseY - c.stickNormY * c.stickMaxTravelPx
        val knobR = c.radius * 0.44f

        fillPaint.color = if (c.isPressed) pal.accent else pal.card
        fillPaint.alpha = if (amoledDimMode) (if (c.isPressed) 105 else 50) else alpha255
        canvas.drawCircle(knobX, knobY, knobR, fillPaint)

        strokePaint.color = if (c.isPressed) pal.accentGlow else pal.accent
        strokePaint.alpha = alpha255
        canvas.drawCircle(knobX, knobY, knobR, strokePaint)

        labelPaint.textSize = (knobR * 0.72f).coerceIn(10f * density, 18f * density)
        labelPaint.color = if (c.isPressed && !amoledDimMode) pal.onAccent else pal.textPrimary
        labelPaint.alpha = alpha255
        val baselineY = knobY - (labelPaint.descent() + labelPaint.ascent()) * 0.5f
        canvas.drawText(c.label, knobX, baselineY, labelPaint)
    }

    private fun drawDpadControl(canvas: Canvas, c: TouchIsolationEngine.CompiledControl, alphaMult: Float) {
        val alpha255 = (alphaMult * 255f).toInt().coerceIn(28, 255)
        val armW = c.radius * 0.62f
        val armHalfW = armW * 0.5f
        val armLen = c.radius * 0.96f
        val corner = 6f * density

        drawDpadArm(canvas, c.cx - armHalfW, c.cy - armLen, c.cx + armHalfW, c.cy - armHalfW * 0.3f,
            (c.dpadMask and Protocol.BTN_DPAD_UP) != 0, corner, alpha255)
        drawDpadArm(canvas, c.cx - armHalfW, c.cy + armHalfW * 0.3f, c.cx + armHalfW, c.cy + armLen,
            (c.dpadMask and Protocol.BTN_DPAD_DOWN) != 0, corner, alpha255)
        drawDpadArm(canvas, c.cx - armLen, c.cy - armHalfW, c.cx - armHalfW * 0.3f, c.cy + armHalfW,
            (c.dpadMask and Protocol.BTN_DPAD_LEFT) != 0, corner, alpha255)
        drawDpadArm(canvas, c.cx + armHalfW * 0.3f, c.cy - armHalfW, c.cx + armLen, c.cy + armHalfW,
            (c.dpadMask and Protocol.BTN_DPAD_RIGHT) != 0, corner, alpha255)
    }

    private fun drawDpadArm(
        canvas: Canvas,
        l: Float, t: Float, r: Float, b: Float,
        active: Boolean,
        corner: Float,
        alpha255: Int
    ) {
        val pal = ApexTheme.current
        tmpRect.set(l, t, r, b)
        if (!amoledDimMode) {
            fillPaint.color = if (active) pal.accent else pal.card
            fillPaint.alpha = if (active) alpha255 else (alpha255 * 0.88f).toInt()
            canvas.drawRoundRect(tmpRect, corner, corner, fillPaint)
        } else if (active) {
            fillPaint.color = pal.accent
            fillPaint.alpha = 75
            canvas.drawRoundRect(tmpRect, corner, corner, fillPaint)
        }
        strokePaint.color = if (active) pal.accentGlow else pal.borderBright
        strokePaint.alpha = if (amoledDimMode) (alpha255 * 0.65f).toInt() else alpha255
        canvas.drawRoundRect(tmpRect, corner, corner, strokePaint)
    }

    private fun drawTouchpadControl(canvas: Canvas, c: TouchIsolationEngine.CompiledControl, alphaMult: Float) {
        val pal = ApexTheme.current
        val alpha255 = (alphaMult * 255f).toInt().coerceIn(28, 255)
        val corner = 12f * density
        tmpRect.set(c.left, c.top, c.right, c.bottom)

        if (!amoledDimMode) {
            fillPaint.color = if (c.isPressed || touchpadClickPulseActive) pal.cardPressed else pal.card
            fillPaint.alpha = (alpha255 * 0.90f).toInt()
            canvas.drawRoundRect(tmpRect, corner, corner, fillPaint)
            pedalGroovePaint.shader = ApexProceduralTextures.trackpadMicroDotShader(pal.isLight, density)
            canvas.drawRoundRect(tmpRect, corner, corner, pedalGroovePaint)
        }
        strokePaint.color = if (c.isPressed || touchpadClickPulseActive) pal.accent else pal.borderBright
        strokePaint.alpha = if (amoledDimMode) (alpha255 * 0.70f).toInt() else alpha255
        canvas.drawRoundRect(tmpRect, corner, corner, strokePaint)

        subLabelPaint.color = pal.textSecondary
        subLabelPaint.alpha = (alpha255 * 0.75f).toInt()
        val baselineY = c.cy - (subLabelPaint.descent() + subLabelPaint.ascent()) * 0.5f
        canvas.drawText(LABEL_HYBRID_TOUCHPAD, c.cx, baselineY, subLabelPaint)
    }

    private fun drawEditDecoration(canvas: Canvas, c: TouchIsolationEngine.CompiledControl) {
        val pal = ApexTheme.current
        val selected = (c.id == selectedControlId)
        tmpRect.set(c.left - 4f * density, c.top - 4f * density, c.right + 4f * density, c.bottom + 4f * density)
        dashedPaint.color = when {
            selected -> pal.accent
            !c.visible -> pal.alertAmber
            else -> pal.borderBright
        }
        dashedPaint.strokeWidth = (if (selected) 2.2f else 1.1f) * density
        canvas.drawRoundRect(tmpRect, 10f * density, 10f * density, dashedPaint)

        if (!c.visible) {
            subLabelPaint.color = pal.alertAmber
            canvas.drawText(LABEL_HIDDEN, c.cx, c.top - 6f * density, subLabelPaint)
        }
    }

    private fun resolveButtonAccent(c: TouchIsolationEngine.CompiledControl): Int {
        val pal = ApexTheme.current
        if (c.isActionRecenter) return pal.accent
        val bm = c.mappedButtonMask
        if (bm != 0 && (bm and (bm - 1)) != 0) return pal.accent
        return pal.borderBright
    }

    // Reused RectF for pedal fill (zero allocations in onDraw)
    private val tmpFillRect = RectF()

    companion object {
        private const val GRID_STEP_NORM: Float = 0.025f // 2.5% snap grid in Edit Mode
        private const val TOUCHPAD_CLICK_PULSE_MS: Long = 70L

        // Pre-allocated constant percentage labels "0%" .. "100%" -> ZERO String allocations at 120Hz!
        val PERCENT_LABELS: Array<String> = Array(101) { "$it%" }

        private const val LABEL_FLAT_PAUSED = "FLAT AUTO-PAUSED (0°)"
        private const val LABEL_STEER_TELEMETRY = "STEERING LOCK"
        private const val LABEL_HYBRID_TOUCHPAD = "TOUCHPAD • SWIPE FOR MOUSE"
        private const val LABEL_HIDDEN = "HIDDEN"
    }
}
