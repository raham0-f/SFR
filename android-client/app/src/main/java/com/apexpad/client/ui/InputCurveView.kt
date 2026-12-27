package com.apexpad.client.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import com.apexpad.client.theme.ApexTheme
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign

/**
 * Pure JVM-testable transfer curve math for F1 Steering & Shooter Gyro Aiming visualizers (SFR v2.7 Part 4).
 */
object InputCurveMath {

    /**
     * Evaluates normalized input `x in [-1.0 .. +1.0]` through deadzone, power gamma, and gain:
     *  - Inside `|x| <= deadzoneNorm`: exact `0.0f` (center steadiness).
     *  - Beyond deadzone: `sign(x) * clamp((( |x| - dz ) / (1 - dz))^gamma * gain, 0, 1)`.
     */
    fun evaluateTransferCurve(
        normInput: Float,
        deadzoneNorm: Float,
        gamma: Float,
        gain: Float
    ): Float {
        val x = normInput.coerceIn(-1f, 1f)
        val dz = deadzoneNorm.coerceIn(0f, 0.5f)
        val absX = abs(x)
        if (absX <= dz) return 0f
        val effective = ((absX - dz) / (1f - dz).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        val safeGamma = gamma.coerceIn(0.3f, 3.0f)
        val safeGain = gain.coerceIn(0.2f, 3.5f)
        val shaped = (effective.pow(safeGamma) * safeGain).coerceIn(0f, 1f)
        return sign(x) * shaped
    }
}

/**
 * Zero-GC Minimalist Monochrome + Turquoise Live Response Curve Visualizer (SFR v2.7 Part 4).
 *
 * Embedded inside F1 Steering Settings & Gyro Aiming Settings so users see the exact transfer
 * curve update live as they drag Deadzone / Gamma / Gain sliders AND watch a glowing live
 * turquoise dot travel along the curve as they physically tilt/rotate the phone!
 */
class InputCurveView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.8f * density
    }
    private val refLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dzFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.5f * density
        fontFeatureSettings = "tnum"
    }

    private val frameRect = RectF()
    private val dzRect = RectF()
    private val curvePath = Path()

    private var deadzoneNorm: Float = 0.04f
    private var gamma: Float = 0.95f
    private var gain: Float = 1.2f
    private var liveInputNorm: Float = 0f
    private var caption: String = "LIVE STEERING CURVE"

    fun setCaption(label: String) {
        caption = label
        invalidate()
    }

    fun updateParameters(deadzoneNorm: Float, gamma: Float, gain: Float) {
        this.deadzoneNorm = deadzoneNorm.coerceIn(0f, 0.45f)
        this.gamma = gamma.coerceIn(0.3f, 3.0f)
        this.gain = gain.coerceIn(0.2f, 3.5f)
        invalidate()
    }

    fun updateLiveInput(normInput: Float) {
        val clamped = normInput.coerceIn(-1f, 1f)
        if (abs(clamped - liveInputNorm) >= 0.004f) {
            liveInputNorm = clamped
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val r = 10f * density
        frameRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = pal.card
        canvas.drawRoundRect(frameRect, r, r, bgPaint)
        borderPaint.color = pal.border
        canvas.drawRoundRect(frameRect, r, r, borderPaint)

        val padL = 14f * density
        val padR = 14f * density
        val padT = 20f * density
        val padB = 12f * density
        val gw = (w - padL - padR).coerceAtLeast(10f)
        val gh = (h - padT - padB).coerceAtLeast(10f)
        val cx = padL + gw * 0.5f
        val cy = padT + gh * 0.5f

        // Shaded deadzone band around center X
        val dzHalfW = deadzoneNorm * gw * 0.5f
        if (dzHalfW >= 0.5f) {
            dzRect.set(cx - dzHalfW, padT, cx + dzHalfW, padT + gh)
            dzFillPaint.color = pal.accentTint
            canvas.drawRect(dzRect, dzFillPaint)
        }

        // Crosshair axes & linear 1:1 reference line
        gridPaint.color = pal.border
        canvas.drawLine(padL, cy, padL + gw, cy, gridPaint)
        canvas.drawLine(cx, padT, cx, padT + gh, gridPaint)

        refLinePaint.color = pal.textSecondary
        refLinePaint.alpha = 70
        canvas.drawLine(padL, padT + gh, padL + gw, padT, refLinePaint)

        // Exact response curve sampled across 64 segments (zero allocations!)
        curvePath.reset()
        val steps = 64
        for (i in 0..steps) {
            val xNorm = -1f + (2f * i / steps.toFloat())
            val yNorm = InputCurveMath.evaluateTransferCurve(xNorm, deadzoneNorm, gamma, gain)
            val px = cx + xNorm * (gw * 0.5f)
            val py = cy - yNorm * (gh * 0.5f)
            if (i == 0) curvePath.moveTo(px, py) else curvePath.lineTo(px, py)
        }
        curvePaint.color = pal.accent
        canvas.drawPath(curvePath, curvePaint)

        // Glowing live moving dot at current physical tilt / gyro rate
        val liveY = InputCurveMath.evaluateTransferCurve(liveInputNorm, deadzoneNorm, gamma, gain)
        val dotX = cx + liveInputNorm * (gw * 0.5f)
        val dotY = cy - liveY * (gh * 0.5f)
        dotGlowPaint.color = pal.accentGlow
        dotGlowPaint.alpha = 80
        canvas.drawCircle(dotX, dotY, 8.5f * density, dotGlowPaint)
        dotCorePaint.color = pal.accentGlow
        canvas.drawCircle(dotX, dotY, 4.2f * density, dotCorePaint)

        // Crisp header & tabular live output %
        textPaint.color = pal.textSecondary
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(caption, padL, 14f * density, textPaint)

        val outPct = (liveY * 100f).toInt()
        textPaint.color = pal.accent
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(if (outPct >= 0) "+$outPct%" else "$outPct%", w - padR, 14f * density, textPaint)
    }
}
