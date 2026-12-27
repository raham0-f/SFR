package com.apexpad.client.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.apexpad.client.theme.ApexTheme

/**
 * Minimalist Live F1 / Forza Telemetry HUD Strip (v2.5 Part 2.2).
 *
 * Displayed cleanly inside F1 Physical Steering Wheel Mode ONLY — automatically hidden when no
 * game is sending UDP telemetry so the cockpit stays 100% uncluttered.
 *
 * Visuals (strict 90/10 Monochrome + Turquoise, tabular `tnum` digits, ZERO GC in `onDraw`):
 *  - 15-Segment RPM Shift Light Bar: monochrome white -> Signature Turquoise (#00C2C7) ->
 *    pulsing bright turquoise / subtle coral flash at SHIFT_POINT (>=94%).
 *  - Compact center cluster: Gear (`R / N / 1..8`), Speed (`km/h`), and crisp `DRS` badge
 *    (outline when available, solid turquoise when active).
 */
class F1TelemetryStrip @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private var telemetryActive: Boolean = false
    private var hudEnabled: Boolean = true
    private var revLightsPct: Int = 0
    private var gearIndex: Int = 1 // 0=R, 1=N, 2..9=1..8
    private var speedStr: String = "0 km/h"
    private var drsActive: Boolean = false
    private var drsAvailable: Boolean = false
    private var shiftPoint: Boolean = false
    private var pitLimiter: Boolean = false
    private var shiftFlashToggle: Boolean = false
    private var lastSpeedKmh: Int = -1

    // Pre-allocated Paints, RectFs & constant Gear strings -> ZERO GC in onDraw!
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }
    private val ledPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 18f * density
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
    }
    private val speedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        textSize = 12.5f * density
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 10f * density
        isFakeBoldText = true
    }
    private val rect = RectF()
    private val ledRect = RectF()

    init {
        visibility = GONE
    }

    fun setHudEnabled(enabled: Boolean) {
        hudEnabled = enabled
        updateAutoVisibility()
    }

    fun clearTelemetry() {
        telemetryActive = false
        updateAutoVisibility()
    }

    fun applyTheme() {
        invalidate()
    }

    fun updateTelemetry(
        active: Boolean,
        speedKmh: Int,
        gear: Int,
        revPct: Int,
        drsActive: Boolean,
        drsAvailable: Boolean,
        shiftPoint: Boolean,
        pitLimiter: Boolean
    ) {
        this.telemetryActive = active
        this.revLightsPct = revPct.coerceIn(0, 100)
        this.gearIndex = (gear + 1).coerceIn(0, GEAR_LABELS.lastIndex)
        if (speedKmh != lastSpeedKmh) {
            lastSpeedKmh = speedKmh
            speedStr = "$speedKmh km/h"
        }
        this.drsActive = drsActive
        this.drsAvailable = drsAvailable
        this.shiftPoint = shiftPoint
        this.pitLimiter = pitLimiter
        if (shiftPoint) {
            shiftFlashToggle = !shiftFlashToggle
        } else {
            shiftFlashToggle = false
        }
        updateAutoVisibility()
        if (visibility == VISIBLE) invalidate()
    }

    private fun updateAutoVisibility() {
        val want = if (hudEnabled && telemetryActive) VISIBLE else GONE
        if (visibility != want) visibility = want
    }

    override fun onDraw(canvas: Canvas) {
        if (!telemetryActive) return
        val pal = ApexTheme.current
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 8f || h <= 8f) return

        // Sleek compact matte pill backdrop
        rect.set(1f * density, 1f * density, w - 1f * density, h - 1f * density)
        bgPaint.color = pal.alertFill
        canvas.drawRoundRect(rect, 9f * density, 9f * density, bgPaint)
        borderPaint.color = if (shiftPoint && shiftFlashToggle) pal.alertCrimson else pal.border
        canvas.drawRoundRect(rect, 9f * density, 9f * density, borderPaint)

        // 1. 15-Segment RPM Shift Light Bar along top half
        val padH = 10f * density
        val ledTop = 5f * density
        val ledH = 6.5f * density
        val gap = 3.5f * density
        val segCount = 15
        val availW = (w - padH * 2f).coerceAtLeast(30f)
        val segW = (availW - gap * (segCount - 1)) / segCount
        val litCount = ((revLightsPct * segCount) + 50) / 100

        for (i in 0 until segCount) {
            val lx = padH + i * (segW + gap)
            ledRect.set(lx, ledTop, lx + segW, ledTop + ledH)
            val isLit = i < litCount
            ledPaint.color = when {
                !isLit -> pal.border
                shiftPoint -> if (shiftFlashToggle) pal.alertCrimson else pal.accentGlow
                i < 5 -> pal.textPrimary      // Low/Mid RPM: crisp monochrome white/obsidian
                i < 11 -> pal.accent          // Optimal powerband: Signature Turquoise
                else -> pal.accentGlow        // High shift zone: Bright Turquoise
            }
            ledPaint.alpha = if (isLit) 255 else 110
            canvas.drawRoundRect(ledRect, 2f * density, 2f * density, ledPaint)
        }

        // 2. Compact Bottom Cluster: Gear | Speed | DRS Badge
        val rowMidY = ledTop + ledH + (h - (ledTop + ledH)) * 0.52f
        val cx = w * 0.5f

        // Center Gear Box
        val gearBoxW = 28f * density
        val gearBoxH = 20f * density
        rect.set(cx - gearBoxW * 0.5f, rowMidY - gearBoxH * 0.5f, cx + gearBoxW * 0.5f, rowMidY + gearBoxH * 0.5f)
        bgPaint.color = if (shiftPoint) pal.accent else pal.cardSub
        canvas.drawRoundRect(rect, 5f * density, 5f * density, bgPaint)
        borderPaint.color = if (shiftPoint) pal.accentGlow else pal.borderBright
        canvas.drawRoundRect(rect, 5f * density, 5f * density, borderPaint)

        gearPaint.color = if (shiftPoint) pal.onAccent else pal.textPrimary
        val gearBase = rowMidY - (gearPaint.descent() + gearPaint.ascent()) * 0.5f
        canvas.drawText(GEAR_LABELS[gearIndex], cx, gearBase, gearPaint)

        // Left Speed Readout (tabular digits)
        speedPaint.color = pal.textPrimary
        val spdBase = rowMidY - (speedPaint.descent() + speedPaint.ascent()) * 0.5f
        canvas.drawText(speedStr, padH + 2f * density, spdBase, speedPaint)

        // Right DRS / PIT Badge
        val badgeW = 42f * density
        val badgeH = 17f * density
        rect.set(w - padH - badgeW, rowMidY - badgeH * 0.5f, w - padH, rowMidY + badgeH * 0.5f)
        val badgeText = if (pitLimiter) LABEL_PIT else LABEL_DRS
        when {
            pitLimiter -> {
                bgPaint.color = pal.alertAmber
                canvas.drawRoundRect(rect, 4.5f * density, 4.5f * density, bgPaint)
                badgePaint.color = Color.BLACK
            }
            drsActive -> {
                bgPaint.color = pal.accent
                canvas.drawRoundRect(rect, 4.5f * density, 4.5f * density, bgPaint)
                badgePaint.color = pal.onAccent
            }
            drsAvailable -> {
                borderPaint.color = pal.accent
                canvas.drawRoundRect(rect, 4.5f * density, 4.5f * density, borderPaint)
                badgePaint.color = pal.accent
            }
            else -> {
                borderPaint.color = pal.border
                canvas.drawRoundRect(rect, 4.5f * density, 4.5f * density, borderPaint)
                badgePaint.color = pal.textSecondary
            }
        }
        val bBase = rowMidY - (badgePaint.descent() + badgePaint.ascent()) * 0.5f
        canvas.drawText(badgeText, rect.centerX(), bBase, badgePaint)
    }

    companion object {
        private val GEAR_LABELS = arrayOf("R", "N", "1", "2", "3", "4", "5", "6", "7", "8")
        private const val LABEL_DRS = "DRS"
        private const val LABEL_PIT = "PIT"
    }
}
