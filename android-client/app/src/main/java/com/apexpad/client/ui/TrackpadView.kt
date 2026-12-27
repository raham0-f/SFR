package com.apexpad.client.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexProceduralTextures
import com.apexpad.client.theme.ApexTheme
import kotlin.math.min

/**
 * Full-Screen Precision PC Trackpad / Mouse View (Mode 3 — v2.4 Monochrome + Turquoise + Micro-Dot Surface).
 *
 * Delegates all multi-touch gesture math and zero-jump pointer re-anchoring to
 * TrackpadTouchProcessor with ZERO heap allocations inside onDraw() and onTouchEvent().
 */
class TrackpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface TrackpadCallbacks {
        fun onMouseInput(dx: Int, dy: Int, scrollX: Int, scrollY: Int, mouseButtonsMask: Int)
        fun onTrackpadClickHaptic(hostView: View)
        fun onMultiFingerGesture(gestureEvent: Int) {}
    }

    var callbacks: TrackpadCallbacks? = null
    val processor: TrackpadTouchProcessor = TrackpadTouchProcessor()

    private val density: Float = resources.displayMetrics.density
    private var topBarInsetPx: Float = 44f * density
    private var clickZoneHeightPx: Float = 66f * density
    private var amoledDimMode: Boolean = false

    // Tap pulse state (pre-allocated Runnables -> ZERO allocations on tap!)
    private var leftTapPulseActive: Boolean = false
    private var rightTapPulseActive: Boolean = false
    private var middleTapPulseActive: Boolean = false
    private val clearLeftTapRunnable = Runnable {
        leftTapPulseActive = false
        emitMouseState(0, 0, 0, 0)
        invalidate()
    }
    private val clearRightTapRunnable = Runnable {
        rightTapPulseActive = false
        emitMouseState(0, 0, 0, 0)
        invalidate()
    }
    private val clearMiddleTapRunnable = Runnable {
        middleTapPulseActive = false
        emitMouseState(0, 0, 0, 0)
        invalidate()
    }

    // Pre-allocated touch & drawing buffers (ZERO GC)
    private val tmpPointerIds = IntArray(TrackpadTouchProcessor.MAX_POINTERS)
    private val tmpXs = FloatArray(TrackpadTouchProcessor.MAX_POINTERS)
    private val tmpYs = FloatArray(TrackpadTouchProcessor.MAX_POINTERS)
    private val tmpRect = RectF()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotMatrixPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 14.5f * density
        isFakeBoldText = true
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    init {
        isClickable = true
        isFocusable = true
    }

    fun applyTheme() {
        invalidate()
    }

    fun configure(
        sensitivity: Float,
        showClickZones: Boolean,
        amoledDimMode: Boolean,
        topBarInsetPx: Float = this.topBarInsetPx,
        multiFingerGesturesEnabled: Boolean = processor.multiFingerGesturesEnabled,
        threeFingerTapIsSearch: Boolean = processor.threeFingerTapIsSearch
    ) {
        processor.sensitivity = sensitivity.coerceIn(0.4f, 4.0f)
        processor.showClickZones = showClickZones
        processor.multiFingerGesturesEnabled = multiFingerGesturesEnabled
        processor.threeFingerTapIsSearch = threeFingerTapIsSearch
        this.amoledDimMode = amoledDimMode
        this.topBarInsetPx = topBarInsetPx
        if (width > 0 && height > 0) {
            processor.configureSurface(width.toFloat(), height.toFloat(), density, clickZoneHeightPx)
        }
        invalidate()
    }

    fun clearAllTouches() {
        removeCallbacks(clearLeftTapRunnable)
        removeCallbacks(clearRightTapRunnable)
        removeCallbacks(clearMiddleTapRunnable)
        leftTapPulseActive = false
        rightTapPulseActive = false
        middleTapPulseActive = false
        processor.resetAll()
        dispatchPendingMultiFingerEvents()
        callbacks?.onMouseInput(0, 0, 0, 0, 0)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clickZoneHeightPx = (h * 0.17f).coerceIn(52f * density, 78f * density)
        processor.configureSurface(w.toFloat(), h.toFloat(), density, clickZoneHeightPx)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            clearAllTouches()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val count = min(event.pointerCount, TrackpadTouchProcessor.MAX_POINTERS)
        for (i in 0 until count) {
            tmpPointerIds[i] = event.getPointerId(i)
            tmpXs[i] = event.getX(i)
            tmpYs[i] = event.getY(i)
        }

        val prevButtons = processor.outMouseButtons
        processor.processTouchEvent(
            actionMasked = event.actionMasked,
            actionIndex = event.actionIndex,
            pointerCount = count,
            pointerIds = tmpPointerIds,
            xs = tmpXs,
            ys = tmpYs,
            eventTimeMs = event.eventTime
        )

        if (processor.outLeftTapPulse) {
            leftTapPulseActive = true
            removeCallbacks(clearLeftTapRunnable)
            postDelayed(clearLeftTapRunnable, CLICK_PULSE_MS)
            callbacks?.onTrackpadClickHaptic(this)
        }
        if (processor.outRightTapPulse) {
            rightTapPulseActive = true
            removeCallbacks(clearRightTapRunnable)
            postDelayed(clearRightTapRunnable, CLICK_PULSE_MS)
            callbacks?.onTrackpadClickHaptic(this)
        }
        if (processor.outMiddleTapPulse) {
            middleTapPulseActive = true
            removeCallbacks(clearMiddleTapRunnable)
            postDelayed(clearMiddleTapRunnable, CLICK_PULSE_MS)
            callbacks?.onTrackpadClickHaptic(this)
        }
        dispatchPendingMultiFingerEvents()
        if (processor.outMouseButtons != prevButtons && processor.outMouseButtons != 0) {
            callbacks?.onTrackpadClickHaptic(this)
        }

        val dx = processor.outDx
        val dy = processor.outDy
        val sx = processor.outScrollX
        val sy = processor.outScrollY
        val hasTap = processor.outLeftTapPulse || processor.outRightTapPulse || processor.outMiddleTapPulse

        if (dx != 0 || dy != 0 || sx != 0 || sy != 0 || hasTap || processor.outMouseButtons != prevButtons) {
            emitMouseState(dx, dy, sx, sy)
        }

        invalidate()
        return true
    }

    private fun dispatchPendingMultiFingerEvents() {
        val evCount = processor.outGestureEventCount
        for (i in 0 until evCount) {
            val ev = processor.outGestureEvents[i]
            if (ev != TrackpadTouchProcessor.GESTURE_NONE &&
                ev != TrackpadTouchProcessor.GESTURE_ALT_TAB_END
            ) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            callbacks?.onMultiFingerGesture(ev)
        }
    }

    private fun emitMouseState(dx: Int, dy: Int, scrollX: Int, scrollY: Int) {
        var mask = processor.outMouseButtons
        if (leftTapPulseActive) mask = mask or Protocol.MOUSE_BTN_LEFT
        if (rightTapPulseActive) mask = mask or Protocol.MOUSE_BTN_RIGHT
        if (middleTapPulseActive) mask = mask or Protocol.MOUSE_BTN_MIDDLE
        callbacks?.onMouseInput(dx, dy, scrollX, scrollY, mask)
    }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        val w = width.toFloat()
        val h = height.toFloat()
        val padBottom = if (processor.showClickZones) h - clickZoneHeightPx - 8f * density else h - 10f * density
        val padTop = topBarInsetPx + 8f * density
        val marginX = 12f * density
        val radius = 14f * density

        canvas.drawColor(if (amoledDimMode) Color.BLACK else pal.bg)

        // 1. Main Trackpad Surface + Procedural Micro-Dot Precision Matrix (Part 1.2)
        tmpRect.set(marginX, padTop, w - marginX, padBottom)
        if (!amoledDimMode) {
            fillPaint.color = pal.card
            canvas.drawRoundRect(tmpRect, radius, radius, fillPaint)
            dotMatrixPaint.shader = ApexProceduralTextures.trackpadMicroDotShader(pal.isLight, density)
            canvas.drawRoundRect(tmpRect, radius, radius, dotMatrixPaint)
        }
        val activeFingers = processor.activePadFingerCount
        strokePaint.color = when {
            activeFingers >= 1 -> pal.accent
            amoledDimMode -> Color.argb(80, 140, 150, 162)
            else -> pal.border
        }
        strokePaint.strokeWidth = (if (activeFingers >= 1) 1.6f else 1.0f) * density
        canvas.drawRoundRect(tmpRect, radius, radius, strokePaint)

        // Subtle center reticle & gesture hints (constant strings -> ZERO GC)
        val cx = w * 0.5f
        val cy = (padTop + padBottom) * 0.5f

        dotPaint.color = pal.accent
        dotPaint.alpha = if (amoledDimMode) 90 else if (activeFingers > 0) 240 else 155
        canvas.drawCircle(cx, cy - 22f * density, 3.6f * density, dotPaint)

        titlePaint.color = pal.textPrimary
        titlePaint.alpha = if (amoledDimMode) 105 else 185
        canvas.drawText(LABEL_TITLE, cx, cy + 4f * density, titlePaint)

        hintPaint.color = pal.textSecondary
        hintPaint.alpha = if (amoledDimMode) 80 else 170
        canvas.drawText(LABEL_HINTS_1, cx, cy + 25f * density, hintPaint)
        canvas.drawText(LABEL_HINTS_2, cx, cy + 43f * density, hintPaint)
        if (processor.multiFingerGesturesEnabled) {
            canvas.drawText(LABEL_HINTS_3, cx, cy + 61f * density, hintPaint)
        }

        // 2. Optional Dedicated Left / Right Click Bars at bottom edge
        if (processor.showClickZones) {
            val btnTop = h - clickZoneHeightPx
            val btnBottom = h - 8f * density
            val gap = 8f * density
            val halfW = w * 0.5f

            val leftActive = processor.isLeftZonePressed || leftTapPulseActive
            val rightActive = processor.isRightZonePressed || rightTapPulseActive

            drawClickButton(canvas, marginX, btnTop, halfW - gap * 0.5f, btnBottom, LABEL_LEFT_CLICK, leftActive)
            drawClickButton(canvas, halfW + gap * 0.5f, btnTop, w - marginX, btnBottom, LABEL_RIGHT_CLICK, rightActive)
        }
    }

    private fun drawClickButton(
        canvas: Canvas,
        l: Float, t: Float, r: Float, b: Float,
        label: String,
        active: Boolean
    ) {
        val pal = ApexTheme.current
        tmpRect.set(l, t, r, b)
        val rad = 11f * density
        if (!amoledDimMode) {
            fillPaint.color = if (active) pal.accent else pal.card
            canvas.drawRoundRect(tmpRect, rad, rad, fillPaint)
            // Subtle 1px tactile top inner bevel
            if (!active) {
                strokePaint.color = pal.keyBevelTop
                strokePaint.strokeWidth = 1f * density
                canvas.drawLine(l + rad, t + 1f * density, r - rad, t + 1f * density, strokePaint)
            }
        } else if (active) {
            fillPaint.color = pal.accentTint
            canvas.drawRoundRect(tmpRect, rad, rad, fillPaint)
        }

        strokePaint.color = if (active) pal.accentGlow else if (amoledDimMode) Color.argb(80, 140, 150, 162) else pal.border
        strokePaint.strokeWidth = (if (active) 1.5f else 1.0f) * density
        canvas.drawRoundRect(tmpRect, rad, rad, strokePaint)

        titlePaint.color = when {
            active && !amoledDimMode -> pal.onAccent
            active -> pal.accent
            else -> pal.textPrimary
        }
        titlePaint.alpha = if (amoledDimMode && !active) 120 else 230
        val baseline = (t + b) * 0.5f - (titlePaint.descent() + titlePaint.ascent()) * 0.5f
        canvas.drawText(label, (l + r) * 0.5f, baseline, titlePaint)
    }

    companion object {
        private const val CLICK_PULSE_MS: Long = 55L

        private const val LABEL_TITLE = "PRECISION TRACKPAD"
        private const val LABEL_HINTS_1 = "1-Finger Drag: Move  •  1-Tap: Left Click  •  Double-Tap & Hold: Drag"
        private const val LABEL_HINTS_2 = "2-Finger Drag: Scroll (V/H)  •  2-Tap: Right Click"
        private const val LABEL_HINTS_3 = "3F: TaskView / Desktop / Alt+Tab / Search  •  4F: Desktops / Action Center"
        private const val LABEL_LEFT_CLICK = "LEFT CLICK"
        private const val LABEL_RIGHT_CLICK = "RIGHT CLICK"
    }
}
