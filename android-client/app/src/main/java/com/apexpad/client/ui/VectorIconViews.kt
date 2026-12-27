package com.apexpad.client.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.apexpad.client.theme.ApexTheme
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Uniform 1.75dp geometric vector iconography (Part 1.4 — replaces scattered emojis!).
 */
enum class VectorIconType {
    GAMEPAD,
    STEERING_WHEEL,
    TRACKPAD,
    KEYBOARD,
    MONITOR,
    STREAM_DECK,
    AUDIO_BROADCAST,
    WINDOW_MIRROR,
    REMOTE,
    LOCK_OPEN,
    LOCK_CLOSED,
    ECO_STAND,
    HOME,
    SETTINGS,
    MIC,
    PLAY,
    SCREENSHOT,
    LAYERS,
    CLIPBOARD,
    ALERT_INFO,
    ALERT_WARN,
    ALERT_CRIT,
    ORB_PLUS,
    CROWN_AUTHORITY,
    LAPTOP,
    PHONE,
    DICE,
    HAND_RPS,
    QR_SCAN,
    SLIDERS
}

/**
 * Lightweight zero-GC custom Canvas vector icon (uniform 1.75dp stroke weight).
 */
class VectorIconView(
    context: Context,
    var iconType: VectorIconType = VectorIconType.GAMEPAD
) : View(context) {

    private val density = resources.displayMetrics.density
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tmpRect = RectF()
    private val tmpPath = Path()

    init {
        // Strictly strip any hardware elevation/shadow artifacts around vector icons (v2.8.1 Fix 3)
        SoftTactileUi.clearElevationShadow(this)
    }

    var iconColor: Int = ApexTheme.current.textPrimary
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 2f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = size * 0.38f

        strokePaint.color = iconColor
        fillPaint.color = iconColor

        when (iconType) {
            VectorIconType.GAMEPAD -> {
                tmpRect.set(cx - r * 1.1f, cy - r * 0.65f, cx + r * 1.1f, cy + r * 0.65f)
                canvas.drawRoundRect(tmpRect, r * 0.45f, r * 0.45f, strokePaint)
                // D-Pad cross on left
                canvas.drawLine(cx - r * 0.62f, cy, cx - r * 0.24f, cy, strokePaint)
                canvas.drawLine(cx - r * 0.43f, cy - r * 0.19f, cx - r * 0.43f, cy + r * 0.19f, strokePaint)
                // Two geometric dots on right
                canvas.drawCircle(cx + r * 0.34f, cy - r * 0.12f, 1.4f * density, fillPaint)
                canvas.drawCircle(cx + r * 0.60f, cy + r * 0.12f, 1.4f * density, fillPaint)
            }
            VectorIconType.STEERING_WHEEL -> {
                canvas.drawCircle(cx, cy, r, strokePaint)
                canvas.drawCircle(cx, cy, r * 0.24f, strokePaint)
                canvas.drawLine(cx - r, cy, cx - r * 0.24f, cy, strokePaint)
                canvas.drawLine(cx + r * 0.24f, cy, cx + r, cy, strokePaint)
                canvas.drawLine(cx, cy + r * 0.24f, cx, cy + r, strokePaint)
            }
            VectorIconType.TRACKPAD -> {
                tmpRect.set(cx - r, cy - r * 0.85f, cx + r, cy + r * 0.85f)
                canvas.drawRoundRect(tmpRect, 3f * density, 3f * density, strokePaint)
                val divY = cy + r * 0.32f
                canvas.drawLine(cx - r, divY, cx + r, divY, strokePaint)
                canvas.drawLine(cx, divY, cx, cy + r * 0.85f, strokePaint)
            }
            VectorIconType.KEYBOARD -> {
                tmpRect.set(cx - r * 1.12f, cy - r * 0.72f, cx + r * 1.12f, cy + r * 0.72f)
                canvas.drawRoundRect(tmpRect, 2.5f * density, 2.5f * density, strokePaint)
                // Top & middle key ticks + spacebar
                for (i in -2..2) {
                    val kx = cx + i * r * 0.36f
                    canvas.drawPoint(kx, cy - r * 0.22f, strokePaint)
                    canvas.drawPoint(kx, cy + r * 0.06f, strokePaint)
                }
                canvas.drawLine(cx - r * 0.48f, cy + r * 0.38f, cx + r * 0.48f, cy + r * 0.38f, strokePaint)
            }
            VectorIconType.MONITOR -> {
                tmpRect.set(cx - r * 1.08f, cy - r * 0.78f, cx + r * 1.08f, cy + r * 0.48f)
                canvas.drawRoundRect(tmpRect, 2.5f * density, 2.5f * density, strokePaint)
                // Telemetry pulse line inside screen
                tmpPath.reset()
                tmpPath.moveTo(cx - r * 0.72f, cy - r * 0.12f)
                tmpPath.lineTo(cx - r * 0.32f, cy - r * 0.12f)
                tmpPath.lineTo(cx - r * 0.12f, cy - r * 0.46f)
                tmpPath.lineTo(cx + r * 0.16f, cy + r * 0.18f)
                tmpPath.lineTo(cx + r * 0.38f, cy - r * 0.12f)
                tmpPath.lineTo(cx + r * 0.72f, cy - r * 0.12f)
                canvas.drawPath(tmpPath, strokePaint)
                // Stand base
                canvas.drawLine(cx, cy + r * 0.48f, cx, cy + r * 0.85f, strokePaint)
                canvas.drawLine(cx - r * 0.45f, cy + r * 0.85f, cx + r * 0.45f, cy + r * 0.85f, strokePaint)
            }
            VectorIconType.STREAM_DECK -> {
                val cell = r * 0.56f
                val gap = r * 0.22f
                for (row in 0..1) {
                    for (col in 0..2) {
                        val lx = cx - cell * 1.5f - gap + col * (cell + gap)
                        val ty = cy - cell - gap * 0.5f + row * (cell + gap)
                        tmpRect.set(lx, ty, lx + cell, ty + cell)
                        canvas.drawRoundRect(tmpRect, 2f * density, 2f * density, strokePaint)
                    }
                }
            }
            VectorIconType.AUDIO_BROADCAST -> {
                // Clean geometric headphone arc + earcups + subtle audio pulse wave (1.75dp stroke)
                tmpRect.set(cx - r * 0.88f, cy - r * 0.88f, cx + r * 0.88f, cy + r * 0.88f)
                canvas.drawArc(tmpRect, 180f, 180f, false, strokePaint)
                // Left earcup
                tmpRect.set(cx - r * 0.96f, cy + r * 0.02f, cx - r * 0.52f, cy + r * 0.78f)
                canvas.drawRoundRect(tmpRect, 2.2f * density, 2.2f * density, strokePaint)
                // Right earcup
                tmpRect.set(cx + r * 0.52f, cy + r * 0.02f, cx + r * 0.96f, cy + r * 0.78f)
                canvas.drawRoundRect(tmpRect, 2.2f * density, 2.2f * density, strokePaint)
                // Center precision wave bars
                canvas.drawLine(cx - r * 0.22f, cy + r * 0.22f, cx - r * 0.22f, cy + r * 0.56f, strokePaint)
                canvas.drawLine(cx, cy + r * 0.06f, cx, cy + r * 0.72f, strokePaint)
                canvas.drawLine(cx + r * 0.22f, cy + r * 0.22f, cx + r * 0.22f, cy + r * 0.56f, strokePaint)
            }
            VectorIconType.WINDOW_MIRROR -> {
                // Crisp single-window frame + titlebar line + cast/mirror corner indicator
                tmpRect.set(cx - r * 1.04f, cy - r * 0.78f, cx + r * 1.04f, cy + r * 0.78f)
                canvas.drawRoundRect(tmpRect, 2.6f * density, 2.6f * density, strokePaint)
                canvas.drawLine(cx - r * 1.04f, cy - r * 0.34f, cx + r * 1.04f, cy - r * 0.34f, strokePaint)
                // Mirror/cast inner rounded tile
                tmpRect.set(cx - r * 0.52f, cy - r * 0.06f, cx + r * 0.52f, cy + r * 0.50f)
                canvas.drawRoundRect(tmpRect, 1.8f * density, 1.8f * density, strokePaint)
            }
            VectorIconType.REMOTE -> {
                tmpRect.set(cx - r * 0.62f, cy - r * 1.02f, cx + r * 0.62f, cy + r * 1.02f)
                canvas.drawRoundRect(tmpRect, 4f * density, 4f * density, strokePaint)
                canvas.drawCircle(cx, cy - r * 0.34f, r * 0.26f, strokePaint)
                canvas.drawLine(cx - r * 0.25f, cy + r * 0.34f, cx + r * 0.25f, cy + r * 0.34f, strokePaint)
                canvas.drawLine(cx - r * 0.25f, cy + r * 0.64f, cx + r * 0.25f, cy + r * 0.64f, strokePaint)
            }
            VectorIconType.LOCK_OPEN, VectorIconType.LOCK_CLOSED -> {
                tmpRect.set(cx - r * 0.72f, cy - r * 0.10f, cx + r * 0.72f, cy + r * 0.88f)
                canvas.drawRoundRect(tmpRect, 2.5f * density, 2.5f * density, strokePaint)
                tmpRect.set(cx - r * 0.44f, cy - r * 0.86f, cx + r * 0.44f, cy + r * 0.08f)
                if (iconType == VectorIconType.LOCK_CLOSED) {
                    canvas.drawArc(tmpRect, 180f, 180f, false, strokePaint)
                    canvas.drawLine(cx - r * 0.44f, cy - r * 0.39f, cx - r * 0.44f, cy - r * 0.10f, strokePaint)
                    canvas.drawLine(cx + r * 0.44f, cy - r * 0.39f, cx + r * 0.44f, cy - r * 0.10f, strokePaint)
                } else {
                    canvas.drawArc(tmpRect, 180f, 145f, false, strokePaint)
                    canvas.drawLine(cx - r * 0.44f, cy - r * 0.39f, cx - r * 0.44f, cy - r * 0.10f, strokePaint)
                }
            }
            VectorIconType.ECO_STAND -> {
                // Clean geometric low-power battery / stand icon (icon-only!)
                tmpRect.set(cx - r * 0.96f, cy - r * 0.56f, cx + r * 0.76f, cy + r * 0.56f)
                canvas.drawRoundRect(tmpRect, 2.5f * density, 2.5f * density, strokePaint)
                canvas.drawLine(cx + r * 1.0f, cy - r * 0.22f, cx + r * 1.0f, cy + r * 0.22f, strokePaint)
                // Inner eco leaf/bolt line
                tmpPath.reset()
                tmpPath.moveTo(cx + r * 0.05f, cy - r * 0.32f)
                tmpPath.lineTo(cx - r * 0.24f, cy + r * 0.04f)
                tmpPath.lineTo(cx + r * 0.04f, cy + r * 0.04f)
                tmpPath.lineTo(cx - r * 0.14f, cy + r * 0.32f)
                canvas.drawPath(tmpPath, strokePaint)
            }
            VectorIconType.MIC -> {
                tmpRect.set(cx - r * 0.36f, cy - r * 0.88f, cx + r * 0.36f, cy + r * 0.12f)
                canvas.drawRoundRect(tmpRect, r * 0.36f, r * 0.36f, strokePaint)
                tmpRect.set(cx - r * 0.68f, cy - r * 0.36f, cx + r * 0.68f, cy + r * 0.48f)
                canvas.drawArc(tmpRect, 0f, 180f, false, strokePaint)
                canvas.drawLine(cx, cy + r * 0.48f, cx, cy + r * 0.88f, strokePaint)
                canvas.drawLine(cx - r * 0.38f, cy + r * 0.88f, cx + r * 0.38f, cy + r * 0.88f, strokePaint)
            }
            VectorIconType.PLAY -> {
                tmpPath.reset()
                tmpPath.moveTo(cx - r * 0.46f, cy - r * 0.68f)
                tmpPath.lineTo(cx + r * 0.68f, cy)
                tmpPath.lineTo(cx - r * 0.46f, cy + r * 0.68f)
                tmpPath.close()
                canvas.drawPath(tmpPath, strokePaint)
            }
            VectorIconType.SCREENSHOT -> {
                tmpRect.set(cx - r * 0.96f, cy - r * 0.64f, cx + r * 0.96f, cy + r * 0.72f)
                canvas.drawRoundRect(tmpRect, 2.5f * density, 2.5f * density, strokePaint)
                canvas.drawCircle(cx, cy + r * 0.04f, r * 0.34f, strokePaint)
            }
            VectorIconType.LAYERS -> {
                tmpPath.reset()
                tmpPath.moveTo(cx, cy - r * 0.75f)
                tmpPath.lineTo(cx + r * 0.92f, cy - r * 0.25f)
                tmpPath.lineTo(cx, cy + r * 0.25f)
                tmpPath.lineTo(cx - r * 0.92f, cy - r * 0.25f)
                tmpPath.close()
                canvas.drawPath(tmpPath, strokePaint)
                canvas.drawLine(cx - r * 0.84f, cy + r * 0.22f, cx, cy + r * 0.70f, strokePaint)
                canvas.drawLine(cx, cy + r * 0.70f, cx + r * 0.84f, cy + r * 0.22f, strokePaint)
            }
            VectorIconType.ALERT_WARN, VectorIconType.ALERT_CRIT -> {
                tmpPath.reset()
                tmpPath.moveTo(cx, cy - r * 0.88f)
                tmpPath.lineTo(cx + r * 0.92f, cy + r * 0.76f)
                tmpPath.lineTo(cx - r * 0.92f, cy + r * 0.76f)
                tmpPath.close()
                canvas.drawPath(tmpPath, strokePaint)
                canvas.drawLine(cx, cy - r * 0.24f, cx, cy + r * 0.24f, strokePaint)
                canvas.drawCircle(cx, cy + r * 0.50f, 1.1f * density, fillPaint)
            }
            VectorIconType.ORB_PLUS -> {
                canvas.drawLine(cx - r * 0.65f, cy, cx + r * 0.65f, cy, strokePaint)
                canvas.drawLine(cx, cy - r * 0.65f, cx, cy + r * 0.65f, strokePaint)
            }
            VectorIconType.CROWN_AUTHORITY -> {
                tmpPath.reset()
                tmpPath.moveTo(cx - r * 0.85f, cy + r * 0.56f)
                tmpPath.lineTo(cx - r * 0.92f, cy - r * 0.42f)
                tmpPath.lineTo(cx - r * 0.34f, cy + r * 0.08f)
                tmpPath.lineTo(cx, cy - r * 0.64f)
                tmpPath.lineTo(cx + r * 0.34f, cy + r * 0.08f)
                tmpPath.lineTo(cx + r * 0.92f, cy - r * 0.42f)
                tmpPath.lineTo(cx + r * 0.85f, cy + r * 0.56f)
                tmpPath.close()
                canvas.drawPath(tmpPath, strokePaint)
            }
            VectorIconType.LAPTOP -> {
                tmpRect.set(cx - r * 0.88f, cy - r * 0.62f, cx + r * 0.88f, cy + r * 0.36f)
                canvas.drawRoundRect(tmpRect, 2.2f * density, 2.2f * density, strokePaint)
                canvas.drawLine(cx - r * 1.12f, cy + r * 0.62f, cx + r * 1.12f, cy + r * 0.62f, strokePaint)
            }
            VectorIconType.PHONE -> {
                tmpRect.set(cx - r * 0.56f, cy - r * 0.96f, cx + r * 0.56f, cy + r * 0.96f)
                canvas.drawRoundRect(tmpRect, 3.2f * density, 3.2f * density, strokePaint)
                canvas.drawLine(cx - r * 0.18f, cy + r * 0.66f, cx + r * 0.18f, cy + r * 0.66f, strokePaint)
            }
            VectorIconType.DICE -> {
                tmpRect.set(cx - r * 0.84f, cy - r * 0.84f, cx + r * 0.84f, cy + r * 0.84f)
                canvas.drawRoundRect(tmpRect, 3.5f * density, 3.5f * density, strokePaint)
                val pipR = 1.4f * density
                canvas.drawCircle(cx - r * 0.36f, cy - r * 0.36f, pipR, fillPaint)
                canvas.drawCircle(cx, cy, pipR, fillPaint)
                canvas.drawCircle(cx + r * 0.36f, cy + r * 0.36f, pipR, fillPaint)
            }
            VectorIconType.HAND_RPS -> {
                // Clean two-finger V / peace hand gesture icon
                canvas.drawLine(cx - r * 0.20f, cy - r * 0.12f, cx - r * 0.42f, cy - r * 0.88f, strokePaint)
                canvas.drawLine(cx + r * 0.20f, cy - r * 0.12f, cx + r * 0.42f, cy - r * 0.88f, strokePaint)
                tmpRect.set(cx - r * 0.56f, cy - r * 0.12f, cx + r * 0.56f, cy + r * 0.84f)
                canvas.drawRoundRect(tmpRect, r * 0.40f, r * 0.40f, strokePaint)
            }
            VectorIconType.QR_SCAN -> {
                val c = r * 0.86f
                val t = r * 0.42f
                // Four viewfinder corners
                canvas.drawLine(cx - c, cy - c, cx - c + t, cy - c, strokePaint)
                canvas.drawLine(cx - c, cy - c, cx - c, cy - c + t, strokePaint)
                canvas.drawLine(cx + c, cy - c, cx + c - t, cy - c, strokePaint)
                canvas.drawLine(cx + c, cy - c, cx + c, cy - c + t, strokePaint)
                canvas.drawLine(cx - c, cy + c, cx - c + t, cy + c, strokePaint)
                canvas.drawLine(cx - c, cy + c, cx - c, cy + c - t, strokePaint)
                canvas.drawLine(cx + c, cy + c, cx + c - t, cy + c, strokePaint)
                canvas.drawLine(cx + c, cy + c, cx + c, cy + c - t, strokePaint)
                canvas.drawLine(cx - r * 0.45f, cy, cx + r * 0.45f, cy, strokePaint)
            }
            VectorIconType.SLIDERS, VectorIconType.SETTINGS -> {
                val y1 = cy - r * 0.52f
                val y2 = cy
                val y3 = cy + r * 0.52f
                canvas.drawLine(cx - r * 0.92f, y1, cx + r * 0.92f, y1, strokePaint)
                canvas.drawLine(cx - r * 0.92f, y2, cx + r * 0.92f, y2, strokePaint)
                canvas.drawLine(cx - r * 0.92f, y3, cx + r * 0.92f, y3, strokePaint)
                canvas.drawCircle(cx - r * 0.30f, y1, 2.3f * density, fillPaint)
                canvas.drawCircle(cx + r * 0.34f, y2, 2.3f * density, fillPaint)
                canvas.drawCircle(cx - r * 0.14f, y3, 2.3f * density, fillPaint)
            }
            else -> {
                canvas.drawCircle(cx, cy, r * 0.72f, strokePaint)
                canvas.drawLine(cx, cy - r * 0.25f, cx, cy + r * 0.30f, strokePaint)
            }
        }
    }
}

/**
 * STRICTLY ICON-ONLY Dark/Light Theme Toggle Button (Part 1.3).
 * Renders ZERO English or Persian text labels — pure crisp vector Sun <-> Moon morph
 * with smooth 200ms rotational animation + subtle haptic click!
 */
class ThemeMorphIconButton(
    context: Context,
    private val onThemeToggled: (newLightTheme: Boolean) -> Unit
) : View(context) {

    private val density = resources.displayMetrics.density
    private var morphT: Float = if (ApexTheme.isLightTheme) 1f else 0f // 0=Moon(Dark), 1=Sun(Light)
    private var animator: ValueAnimator? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val cutoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Theme" // Accessibility only; ZERO visible text!
        SoftTactileUi.clearElevationShadow(this)
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val newLight = ApexTheme.toggle(context)
            animateTo(newLight)
            onThemeToggled(newLight)
        }
    }

    fun syncWithThemeImmediate() {
        animator?.cancel()
        morphT = if (ApexTheme.isLightTheme) 1f else 0f
        invalidate()
    }

    private fun animateTo(light: Boolean) {
        animator?.cancel()
        val target = if (light) 1f else 0f
        animator = ValueAnimator.ofFloat(morphT, target).apply {
            duration = SoftTactileUi.THEME_DISSOLVE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                morphT = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val pal = ApexTheme.current

        val pad = 1f * density
        rect.set(pad, pad, w - pad, h - pad)
        val radius = min(w, h) * 0.28f
        bgPaint.color = pal.cardSub
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        borderPaint.color = pal.border
        canvas.drawRoundRect(rect, radius, radius, borderPaint)

        val cx = w * 0.5f
        val cy = h * 0.5f
        val baseR = min(w, h) * 0.20f

        canvas.save()
        canvas.rotate(morphT * 180f, cx, cy)

        iconPaint.color = pal.textPrimary
        val bodyR = baseR + (1f - morphT) * (1.8f * density)
        canvas.drawCircle(cx, cy, bodyR, iconPaint)

        if (morphT < 0.65f) {
            val cutA = 1f - (morphT / 0.65f)
            val cutR = bodyR * (0.78f * cutA)
            cutoutPaint.color = pal.cardSub
            canvas.drawCircle(cx + 3.2f * density, cy - 2.2f * density, cutR, cutoutPaint)
            iconPaint.alpha = (255 * cutA).toInt()
            canvas.drawCircle(cx + 3.2f * density, cy - 2.2f * density, cutR, iconPaint)
            iconPaint.alpha = 255
        }

        if (morphT > 0.25f) {
            val rayScale = (morphT - 0.25f) / 0.75f
            iconPaint.alpha = (255 * rayScale).toInt()
            val r1 = baseR + 2.8f * density
            val r2 = r1 + 3.0f * density * rayScale
            for (i in 0 until 8) {
                val a = i * (Math.PI * 0.25)
                val ca = cos(a).toFloat()
                val sa = sin(a).toFloat()
                canvas.drawLine(cx + ca * r1, cy + sa * r1, cx + ca * r2, cy + sa * r2, iconPaint)
            }
            iconPaint.alpha = 255
        }

        canvas.restore()
    }
}
