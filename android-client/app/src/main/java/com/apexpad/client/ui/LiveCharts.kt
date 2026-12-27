package com.apexpad.client.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.apexpad.client.theme.ApexTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure JVM-testable chart math helpers backing all 4 distinct v2.8 live charts (Addendum 2).
 * All functions operate on caller-owned arrays with ZERO per-frame allocations!
 */
object LiveChartMath {

    data class CorridorStats(
        val avgMs: Float,
        val bandLowMs: Float,
        val bandHighMs: Float,
        val spikeThresholdMs: Float,
        val spikeCount: Int
    )

    data class PaddedRange(
        val minVal: Float,
        val maxVal: Float
    )

    /**
     * Computes sensible padded Y-axis bounds (SFR v2.8.1 Fix 2) so steady temperatures NEVER pin
     * awkwardly against the top ceiling!
     *  - `GPU_TEMP` / `CPU_TEMP`: minimum span `20°C`, `[max(20, min-6), min(100, max+6)]`, default `30..90°C`.
     *  - `CPU_PCT`: fixed `0..100%`.
     *  - `FPS`: `[0, max(60, peak * 1.15)]`.
     */
    fun computePaddedYRange(
        metric: HardwareCurveChartView.Metric,
        samples: FloatArray,
        count: Int
    ): PaddedRange {
        val n = min(count, samples.size)
        return when (metric) {
            HardwareCurveChartView.Metric.CPU_PCT -> PaddedRange(0f, 100f)
            HardwareCurveChartView.Metric.FPS -> {
                var peak = 0f
                for (i in 0 until n) if (samples[i] > peak) peak = samples[i]
                PaddedRange(0f, max(60f, peak * 1.15f))
            }
            HardwareCurveChartView.Metric.GPU_TEMP -> {
                if (n <= 0) return PaddedRange(30f, 90f)
                var lo = Float.MAX_VALUE
                var hi = -Float.MAX_VALUE
                var validAny = false
                for (i in 0 until n) {
                    val v = samples[i]
                    if (v > 0.5f) {
                        if (v < lo) lo = v
                        if (v > hi) hi = v
                        validAny = true
                    }
                }
                if (!validAny) return PaddedRange(30f, 90f)
                var padLo = max(20f, lo - 6f)
                var padHi = min(100f, hi + 6f)
                if (padHi - padLo < 20f) {
                    val mid = (lo + hi) * 0.5f
                    padLo = (mid - 10f).coerceIn(20f, 80f)
                    padHi = (padLo + 20f).coerceAtMost(100f)
                    if (padHi - padLo < 20f) padLo = max(20f, padHi - 20f)
                }
                PaddedRange(padLo, padHi)
            }
        }
    }

    /** Maps a value cleanly into `[0f..1f]` inside a padded Y-axis range. */
    fun normalizeInRange(value: Float, range: PaddedRange): Float {
        val span = (range.maxVal - range.minVal).coerceAtLeast(1f)
        return ((value - range.minVal) / span).coerceIn(0.03f, 0.98f)
    }

    /** Returns the index (`0 until count`) holding the maximum value, or -1 if empty. */
    fun findPeakIndex(samples: FloatArray, count: Int): Int {
        val n = min(count, samples.size)
        if (n <= 0) return -1
        var bestIdx = 0
        var bestVal = samples[0]
        for (i in 1 until n) {
            if (samples[i] >= bestVal) {
                bestVal = samples[i]
                bestIdx = i
            }
        }
        return bestIdx
    }

    /** Maps a horizontal touch X inside `[plotLeft .. plotLeft + plotWidth]` cleanly to `0 until sampleCount`. */
    fun mapScrubXToIndex(touchX: Float, plotLeft: Float, plotWidth: Float, sampleCount: Int): Int {
        if (sampleCount <= 1 || plotWidth <= 1f) return 0
        val u = ((touchX - plotLeft) / plotWidth).coerceIn(0f, 1f)
        return (u * (sampleCount - 1)).roundToInt().coerceIn(0, sampleCount - 1)
    }

    /**
     * Damped spring envelope updater for the Tab 3 Center-Mirrored Breathing Soundwave.
     * Mutates `barHeights` (`0..1`) & `pttCrests` (`0..1`) in-place (ZERO allocation!).
     */
    fun stepAudioEnvelope(
        barHeights: FloatArray,
        pttCrests: FloatArray,
        rmsNorm: Float,
        pttActive: Boolean,
        phaseRad: Float,
        lerpAlpha: Float = 0.24f
    ) {
        val n = barHeights.size
        if (n == 0) return
        val clampedRms = rmsNorm.coerceIn(0f, 1f)
        val alpha = lerpAlpha.coerceIn(0.05f, 1f)
        val half = (n - 1) * 0.5f

        for (i in 0 until n) {
            val normDist = if (half > 0f) abs(i - half) / half else 0f // 0 at center, 1 at edges
            // Smooth raised-cosine edge falloff so left/right margins taper organically
            val edgeWindow = 0.22f + 0.78f * (0.5f + 0.5f * kotlin.math.cos(normDist * PI).toFloat())
            val wave1 = 0.55f + 0.45f * sin(phaseRad + i * 0.52f)
            val wave2 = 0.65f + 0.35f * sin(phaseRad * 1.65f - i * 0.31f)
            val idlePulse = 0.045f + 0.025f * sin(phaseRad * 0.6f + i * 0.22f)
            val targetH = if (clampedRms > 0.01f) {
                (idlePulse + clampedRms * edgeWindow * (0.45f + 0.55f * wave1 * wave2)).coerceIn(0.04f, 1.0f)
            } else {
                (idlePulse * edgeWindow).coerceIn(0.025f, 0.14f)
            }
            barHeights[i] = barHeights[i] + (targetH - barHeights[i]) * alpha

            if (i < pttCrests.size) {
                val pttTarget = if (pttActive) {
                    (edgeWindow * (0.35f + 0.55f * abs(sin(phaseRad * 2.1f + i * 0.44f)))).coerceIn(0.08f, 0.95f)
                } else {
                    0f
                }
                pttCrests[i] = pttCrests[i] + (pttTarget - pttCrests[i]) * alpha
            }
        }
    }

    /** Computes corridor band bounds (`Avg ± Jitter`, extended to `P95`) and count of spikes > `P95`. */
    fun computeCorridorStats(
        samples: FloatArray,
        count: Int,
        jitterMs: Float,
        p95Ms: Float
    ): CorridorStats {
        val n = min(count, samples.size)
        if (n <= 0) return CorridorStats(0f, 0f, 0f, p95Ms, 0)
        var sum = 0f
        for (i in 0 until n) sum += samples[i]
        val avg = sum / n
        val safeJitter = max(0f, jitterMs)
        val low = max(0f, avg - safeJitter)
        val high = max(avg + safeJitter, p95Ms)
        val spikeThresh = if (p95Ms > 0.01f) p95Ms else (avg + safeJitter * 1.5f)
        var spikes = 0
        for (i in 0 until n) {
            if (samples[i] > spikeThresh) spikes++
        }
        return CorridorStats(avg, low, high, spikeThresh, spikes)
    }
}

// ============================================================================
// CHART 1 (Tab 1 — Play): Dual-Track Telemetry Ribbon (Zero-GC Custom Canvas)
// ============================================================================
class RacingTraceChartView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val capacity = 60
    private val primaryRing = FloatArray(capacity)
    private val secondaryRing = FloatArray(capacity)
    private val primaryOrdered = FloatArray(capacity)
    private val secondaryOrdered = FloatArray(capacity)
    private var head = 0
    private var count = 0

    private var peakLabel: String = "250 Hz"
    private var primaryLegend: String = "INPUT RATE"
    private var secondaryLegend: String = "BASELINE"
    private var racingModeActive: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * density }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.8f * density }
    private val primaryStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val primaryFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val secondaryStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 4f * density), 0f)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * density
        fontFeatureSettings = "tnum"
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val cardRect = RectF()
    private val pillRect = RectF()
    private val primaryPath = Path()
    private val fillPath = Path()
    private val secondaryPath = Path()

    private var cachedShaderAccent = 0
    private var cachedShaderTop = -1f
    private var cachedShaderBottom = -1f

    init {
        // Seed a subtle realistic baseline trace so the card is never blank on first launch
        for (i in 0 until 24) {
            val base = 0.42f + 0.14f * sin(i * 0.35f)
            pushSample(base, 0.35f, peakText = "250 Hz", isRacing = false, redraw = false)
        }
    }

    fun pushSample(
        primaryNorm01: Float,
        secondaryNorm01: Float,
        peakText: String,
        isRacing: Boolean,
        redraw: Boolean = true
    ) {
        primaryRing[head] = primaryNorm01.coerceIn(0f, 1f)
        secondaryRing[head] = secondaryNorm01.coerceIn(0f, 1f)
        head = (head + 1) % capacity
        if (count < capacity) count++
        peakLabel = peakText
        if (racingModeActive != isRacing) {
            racingModeActive = isRacing
            primaryLegend = if (isRacing) "THROTTLE / SPD" else "INPUT RATE"
            secondaryLegend = if (isRacing) "BRAKE" else "TARGET"
        }
        if (redraw) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 8f || h <= 8f) return

        val r = 24f * density
        cardRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = pal.card
        canvas.drawRoundRect(cardRect, r, r, bgPaint)
        borderPaint.color = pal.border
        canvas.drawRoundRect(cardRect, r, r, borderPaint)

        val padL = 16f * density
        val padR = 16f * density
        val headerY = 22f * density
        titlePaint.color = pal.textPrimary
        titlePaint.textAlign = Paint.Align.LEFT
        canvas.drawText("Session Trace", padL, headerY, titlePaint)

        // Compact top-right tabular peak pill
        metaPaint.textAlign = Paint.Align.RIGHT
        val peakW = metaPaint.measureText(peakLabel) + 18f * density
        pillRect.set(w - padR - peakW, 9f * density, w - padR, 27f * density)
        pillBgPaint.color = pal.accentTint
        canvas.drawRoundRect(pillRect, 999f, 999f, pillBgPaint)
        metaPaint.color = pal.accent
        canvas.drawText(peakLabel, pillRect.right - 9f * density, 21.5f * density, metaPaint)

        val plotTop = 36f * density
        val plotBottom = h - 22f * density
        val plotW = (w - padL - padR).coerceAtLeast(16f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(16f)

        // Subtle 0%, 50%, 100% horizontal reference hairlines
        gridPaint.color = pal.border
        canvas.drawLine(padL, plotTop, padL + plotW, plotTop, gridPaint)
        canvas.drawLine(padL, plotTop + plotH * 0.5f, padL + plotW, plotTop + plotH * 0.5f, gridPaint)
        canvas.drawLine(padL, plotBottom, padL + plotW, plotBottom, gridPaint)

        if (count >= 2) {
            val startIdx = if (count < capacity) 0 else head
            for (i in 0 until count) {
                val ri = (startIdx + i) % capacity
                primaryOrdered[i] = primaryRing[ri]
                secondaryOrdered[i] = secondaryRing[ri]
            }

            primaryPath.reset()
            secondaryPath.reset()
            val stepX = plotW / (count - 1).toFloat()

            var prevPx = padL
            var prevPy = plotBottom - primaryOrdered[0] * plotH
            var prevSx = padL
            var prevSy = plotBottom - secondaryOrdered[0] * plotH
            primaryPath.moveTo(prevPx, prevPy)
            secondaryPath.moveTo(prevSx, prevSy)

            for (i in 1 until count) {
                val x = padL + i * stepX
                val py = plotBottom - primaryOrdered[i] * plotH
                val sy = plotBottom - secondaryOrdered[i] * plotH
                val midX = (prevPx + x) * 0.5f
                primaryPath.cubicTo(midX, prevPy, midX, py, x, py)
                secondaryPath.cubicTo(midX, prevSy, midX, sy, x, sy)
                prevPx = x; prevPy = py
                prevSx = x; prevSy = sy
            }

            // Cached 14% -> 0% vertical lower fade
            if (cachedShaderAccent != pal.accent || cachedShaderTop != plotTop || cachedShaderBottom != plotBottom) {
                cachedShaderAccent = pal.accent
                cachedShaderTop = plotTop
                cachedShaderBottom = plotBottom
                val topFill = Color.argb(36, Color.red(pal.accent), Color.green(pal.accent), Color.blue(pal.accent))
                primaryFill.shader = LinearGradient(0f, plotTop, 0f, plotBottom, topFill, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            }
            fillPath.set(primaryPath)
            fillPath.lineTo(padL + plotW, plotBottom)
            fillPath.lineTo(padL, plotBottom)
            fillPath.close()
            canvas.drawPath(fillPath, primaryFill)

            secondaryStroke.color = Color.argb(140, Color.red(pal.textPrimary), Color.green(pal.textPrimary), Color.blue(pal.textPrimary))
            canvas.drawPath(secondaryPath, secondaryStroke)

            primaryStroke.color = pal.accent
            canvas.drawPath(primaryPath, primaryStroke)
        }

        // Minimalist bottom legend
        metaPaint.textAlign = Paint.Align.LEFT
        metaPaint.color = pal.accent
        canvas.drawText("— $primaryLegend", padL, h - 7f * density, metaPaint)
        metaPaint.color = pal.textSecondary
        canvas.drawText("-- $secondaryLegend", padL + 105f * density, h - 7f * density, metaPaint)
    }
}

// ============================================================================
// CHART 2 (Tab 2 — Stand): Signature Glowing Bezier Area Curve + Live Right-Edge / Scrub Callout
// ============================================================================
class HardwareCurveChartView(context: Context) : View(context) {

    enum class Metric(val shortLabel: String, val unit: String, val maxScale: Float) {
        GPU_TEMP("GPU °C", "°C", 100f),
        CPU_PCT("CPU %", "%", 100f),
        FPS("FPS", "FPS", 165f)
    }

    private val density = resources.displayMetrics.density
    private val capacity = 48
    private val fpsRing = FloatArray(capacity)
    private val gpuTempRing = FloatArray(capacity)
    private val cpuRing = FloatArray(capacity)
    private val ordered = FloatArray(capacity)
    private val morphFrom = FloatArray(capacity)
    private var head = 0
    private var count = 0
    private var hasReceivedRealTelemetry = false
    private var fpsNeedsAdminOrRtss = false
    private var lastFpsValid = false
    private var lastGpuTempValid = false

    var activeMetric: Metric = Metric.GPU_TEMP
        private set
    private var morphT: Float = 1f
    private var morphAnim: ValueAnimator? = null

    private var scrubbing: Boolean = false
    private var scrubIndex: Int = -1
    private var plotLeftPx: Float = 0f
    private var plotWidthPx: Float = 1f

    private val tabRects = Array(3) { RectF() }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * density }
    private val curveStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val areaFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dropLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
    }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val calloutBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        fontFeatureSettings = "tnum"
    }
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.5f * density
        fontFeatureSettings = "tnum"
    }

    private val cardRect = RectF()
    private val calloutRect = RectF()
    private val segBgRect = RectF()
    private val curvePath = Path()
    private val areaPath = Path()

    private var cachedShaderAccent = 0
    private var cachedShaderTop = -1f
    private var cachedShaderBottom = -1f

    fun pushTelemetry(
        fps: Float,
        gpuTempC: Float,
        cpuPct: Float,
        redraw: Boolean = true,
        fpsValid: Boolean = fps > 0.5f,
        fpsRequiresAdminOrRtss: Boolean = false,
        gpuTempValid: Boolean = gpuTempC > 0.5f
    ) {
        if (!hasReceivedRealTelemetry) {
            hasReceivedRealTelemetry = true
            head = 0
            count = 0
        }
        fpsNeedsAdminOrRtss = fpsRequiresAdminOrRtss
        lastFpsValid = fpsValid
        lastGpuTempValid = gpuTempValid
        fpsRing[head] = if (fpsValid) fps.coerceIn(0f, 360f) else 0f
        gpuTempRing[head] = if (gpuTempValid) gpuTempC.coerceIn(0f, 115f) else 0f
        cpuRing[head] = cpuPct.coerceIn(0f, 100f)
        head = (head + 1) % capacity
        if (count < capacity) count++
        if (redraw) invalidate()
    }

    fun clearHistory() {
        hasReceivedRealTelemetry = false
        head = 0
        count = 0
        fpsNeedsAdminOrRtss = false
        lastFpsValid = false
        lastGpuTempValid = false
        scrubbing = false
        scrubIndex = -1
        invalidate()
    }

    fun selectMetric(metric: Metric) {
        if (metric == activeMetric) return
        // Snapshot current values for smooth 200ms morph transition
        copyOrderedFor(activeMetric, morphFrom)
        activeMetric = metric
        scrubbing = false
        scrubIndex = -1
        morphAnim?.cancel()
        morphAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener {
                morphT = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun copyOrderedFor(metric: Metric, dst: FloatArray) {
        val src = when (metric) {
            Metric.FPS -> fpsRing
            Metric.GPU_TEMP -> gpuTempRing
            Metric.CPU_PCT -> cpuRing
        }
        val startIdx = if (count < capacity) 0 else head
        for (i in 0 until count) {
            dst[i] = src[(startIdx + i) % capacity]
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                for (i in 0 until 3) {
                    if (tabRects[i].contains(x, y)) {
                        selectMetric(Metric.values()[i])
                        return true
                    }
                }
                if (y >= 40f * density && count >= 2) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    scrubbing = true
                    scrubIndex = LiveChartMath.mapScrubXToIndex(x, plotLeftPx, plotWidthPx, count)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (scrubbing && count >= 2) {
                    scrubIndex = LiveChartMath.mapScrubXToIndex(x, plotLeftPx, plotWidthPx, count)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (scrubbing) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    scrubbing = false
                    scrubIndex = -1
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 8f || h <= 8f) return

        val r = 24f * density
        cardRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = pal.card
        canvas.drawRoundRect(cardRect, r, r, bgPaint)
        borderPaint.color = pal.border
        canvas.drawRoundRect(cardRect, r, r, borderPaint)

        val padL = 16f * density
        val padR = 16f * density
        textPaint.color = pal.textPrimary
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("Live Curve", padL, 24f * density, textPaint)

        // Header segmented metric micro-pills: GPU °C | CPU % | FPS
        val segTotalW = 168f * density
        val segH = 24f * density
        val segLeft = (w - padR - segTotalW).coerceAtLeast(padL + 84f * density)
        val segTop = 9f * density
        segBgRect.set(segLeft, segTop, segLeft + segTotalW, segTop + segH)
        calloutBgPaint.color = pal.cardSub
        canvas.drawRoundRect(segBgRect, 999f, 999f, calloutBgPaint)

        val cellW = segTotalW / 3f
        val metrics = Metric.values()
        smallTextPaint.textAlign = Paint.Align.CENTER
        for (i in 0 until 3) {
            tabRects[i].set(segLeft + i * cellW + 2f, segTop + 2f, segLeft + (i + 1) * cellW - 2f, segTop + segH - 2f)
            val isSel = (metrics[i] == activeMetric)
            if (isSel) {
                calloutBgPaint.color = pal.accent
                canvas.drawRoundRect(tabRects[i], 999f, 999f, calloutBgPaint)
                smallTextPaint.color = pal.onAccent
            } else {
                smallTextPaint.color = pal.textSecondary
            }
            canvas.drawText(metrics[i].shortLabel, tabRects[i].centerX(), tabRects[i].centerY() + 3.2f * density, smallTextPaint)
        }

        val plotTop = 64f * density
        val plotBottom = h - 18f * density
        plotLeftPx = padL
        plotWidthPx = (w - padL - padR).coerceAtLeast(16f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(24f)

        // Transparent status message when FPS requires Admin or RTSS (never show a fake flat 0 chart!)
        if (activeMetric == Metric.FPS && !lastFpsValid && hasReceivedRealTelemetry) {
            smallTextPaint.textAlign = Paint.Align.CENTER
            smallTextPaint.color = pal.textSecondary
            val msg = if (fpsNeedsAdminOrRtss) {
                "N/A — Run PC app as Admin or open RTSS"
            } else {
                "N/A — Waiting for active 3D/game frames"
            }
            canvas.drawText(msg, w * 0.5f, plotTop + plotH * 0.52f, smallTextPaint)
            return
        }

        if (activeMetric == Metric.GPU_TEMP && !lastGpuTempValid && hasReceivedRealTelemetry) {
            smallTextPaint.textAlign = Paint.Align.CENTER
            smallTextPaint.color = pal.textSecondary
            canvas.drawText("GPU Temp N/A (Requires NVIDIA NVML)", w * 0.5f, plotTop + plotH * 0.52f, smallTextPaint)
            return
        }

        if (count < 1) {
            smallTextPaint.textAlign = Paint.Align.CENTER
            smallTextPaint.color = pal.textSecondary
            canvas.drawText("Connect PC to stream live hardware curve", w * 0.5f, plotTop + plotH * 0.52f, smallTextPaint)
            return
        }

        copyOrderedFor(activeMetric, ordered)
        val peakIdx = LiveChartMath.findPeakIndex(ordered, count)
        val range = LiveChartMath.computePaddedYRange(activeMetric, ordered, count)

        // Historical Peak shown cleanly as a subtle muted tabular header readout (never hijacks Live dot!)
        if (peakIdx in 0 until count) {
            val peakVal = ordered[peakIdx].roundToInt()
            smallTextPaint.textAlign = Paint.Align.LEFT
            smallTextPaint.color = pal.textSecondary
            canvas.drawText("Peak $peakVal ${activeMetric.unit}  •  ${range.minVal.roundToInt()}–${range.maxVal.roundToInt()}${activeMetric.unit}",
                padL, 42f * density, smallTextPaint)
        }

        fun sampleY(i: Int): Float {
            val raw = ordered[i]
            val blended = if (morphT < 1f && i < morphFrom.size) morphFrom[i] + (raw - morphFrom[i]) * morphT else raw
            val norm = LiveChartMath.normalizeInRange(blended, range)
            return plotBottom - norm * plotH
        }

        val stepX = if (count >= 2) plotWidthPx / (count - 1).toFloat() else plotWidthPx
        if (count >= 2) {
            // Build smooth Catmull-Rom cubic Bezier wave
            curvePath.reset()
            val y0 = sampleY(0)
            curvePath.moveTo(plotLeftPx, y0)
            for (i in 0 until count - 1) {
                val x0 = plotLeftPx + max(0, i - 1) * stepX
                val x1 = plotLeftPx + i * stepX
                val x2 = plotLeftPx + (i + 1) * stepX
                val x3 = plotLeftPx + min(count - 1, i + 2) * stepX

                val py0 = sampleY(max(0, i - 1))
                val py1 = sampleY(i)
                val py2 = sampleY(i + 1)
                val py3 = sampleY(min(count - 1, i + 2))

                val cp1x = x1 + (x2 - x0) / 6f
                val cp1y = (py1 + (py2 - py0) / 6f).coerceIn(plotTop, plotBottom)
                val cp2x = x2 - (x3 - x1) / 6f
                val cp2y = (py2 - (py3 - py1) / 6f).coerceIn(plotTop, plotBottom)
                curvePath.cubicTo(cp1x, cp1y, cp2x, cp2y, x2, py2)
            }

            if (cachedShaderAccent != pal.accent || cachedShaderTop != plotTop || cachedShaderBottom != plotBottom) {
                cachedShaderAccent = pal.accent
                cachedShaderTop = plotTop
                cachedShaderBottom = plotBottom
                val topFill = Color.argb(62, Color.red(pal.accent), Color.green(pal.accent), Color.blue(pal.accent))
                areaFill.shader = LinearGradient(0f, plotTop, 0f, plotBottom, topFill, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            }

            areaPath.set(curvePath)
            areaPath.lineTo(plotLeftPx + plotWidthPx, plotBottom)
            areaPath.lineTo(plotLeftPx, plotBottom)
            areaPath.close()
            canvas.drawPath(areaPath, areaFill)

            curveStroke.color = pal.accent
            canvas.drawPath(curvePath, curveStroke)
        }

        // Default focus: LATEST LIVE SAMPLE on the right edge (`count - 1`)! Finger scrub inspects history then snaps back.
        val focusIdx = if (scrubbing && scrubIndex in 0 until count) scrubIndex else (count - 1)
        val fx = if (count >= 2) plotLeftPx + focusIdx * stepX else plotLeftPx + plotWidthPx
        val fy = sampleY(focusIdx)

        dropLinePaint.color = Color.argb(120, Color.red(pal.textPrimary), Color.green(pal.textPrimary), Color.blue(pal.textPrimary))
        canvas.drawLine(fx, fy + 6f * density, fx, plotBottom, dropLinePaint)

        dotHaloPaint.color = Color.argb(72, Color.red(pal.accent), Color.green(pal.accent), Color.blue(pal.accent))
        canvas.drawCircle(fx, fy, 10f * density, dotHaloPaint)
        dotCorePaint.color = pal.accent
        canvas.drawCircle(fx, fy, 4f * density, dotCorePaint)

        val focusVal = ordered[focusIdx].roundToInt()
        val labelStr = if (scrubbing) "$focusVal ${activeMetric.unit}" else "Live $focusVal ${activeMetric.unit}"
        val pillW = textPaint.measureText(labelStr) + 20f * density
        val pillH = 24f * density
        val pillCx = fx.coerceIn(padL + pillW * 0.5f, w - padR - pillW * 0.5f)
        val pillBot = (fy - 12f * density).coerceAtLeast(44f * density + pillH)
        calloutRect.set(pillCx - pillW * 0.5f, pillBot - pillH, pillCx + pillW * 0.5f, pillBot)

        calloutBgPaint.color = pal.cardSub
        canvas.drawRoundRect(calloutRect, 12f * density, 12f * density, calloutBgPaint)
        borderPaint.color = pal.accent
        canvas.drawRoundRect(calloutRect, 12f * density, 12f * density, borderPaint)
        textPaint.color = pal.textPrimary
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(labelStr, calloutRect.centerX(), calloutRect.centerY() + 3.8f * density, textPaint)
    }
}

// ============================================================================
// CHART 3 (Tab 3 — Audio): Symmetric Center-Mirrored Breathing Soundwave (36 Capsules)
// ============================================================================
class AudioEnvelopeWaveView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val barCount = 36
    private val barHeights = FloatArray(barCount) { 0.05f }
    private val pttCrests = FloatArray(barCount) { 0f }

    private var targetRmsNorm: Float = 0f
    private var pttActive: Boolean = false
    private var phaseRad: Float = 0f
    private var statusTag: String = "STANDBY"

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * density }
    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f }
    private val capsulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val crestPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.5f * density
        fontFeatureSettings = "tnum"
    }

    private val cardRect = RectF()
    private val capRect = RectF()
    private val crestPath = Path()

    fun updateAudioFrame(vuPct: Int, pttSpeaking: Boolean, label: String = "") {
        targetRmsNorm = (vuPct / 100f).coerceIn(0f, 1f)
        pttActive = pttSpeaking
        if (label.isNotEmpty()) statusTag = label
        phaseRad += if (targetRmsNorm > 0.02f || pttSpeaking) 0.38f else 0.14f
        if (phaseRad > 628f) phaseRad -= 628f
        LiveChartMath.stepAudioEnvelope(barHeights, pttCrests, targetRmsNorm, pttActive, phaseRad)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 8f || h <= 8f) return

        val r = 24f * density
        cardRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = pal.card
        canvas.drawRoundRect(cardRect, r, r, bgPaint)
        borderPaint.color = pal.border
        canvas.drawRoundRect(cardRect, r, r, borderPaint)

        val padL = 16f * density
        val padR = 16f * density
        titlePaint.color = pal.textPrimary
        titlePaint.textAlign = Paint.Align.LEFT
        canvas.drawText("Audio Envelope", padL, 22f * density, titlePaint)

        metaPaint.textAlign = Paint.Align.RIGHT
        metaPaint.color = if (pttActive) pal.textPrimary else pal.accent
        canvas.drawText(if (pttActive) "PTT INTERCOM" else statusTag, w - padR, 22f * density, metaPaint)

        val cy = 34f * density + (h - 46f * density) * 0.5f
        val maxHalfH = ((h - 52f * density) * 0.48f).coerceAtLeast(10f)
        val plotW = (w - padL - padR).coerceAtLeast(24f)

        // Delicate 1px center horizon line
        horizonPaint.color = pal.border
        canvas.drawLine(padL, cy, padL + plotW, cy, horizonPaint)

        // 36 mirrored rounded micro-capsules (3dp width, full capsule caps)
        val capW = (3f * density).coerceAtMost(plotW / (barCount * 1.45f))
        val capRad = capW * 0.5f
        val stepX = plotW / (barCount - 1).toFloat()
        val halfIdx = (barCount - 1) * 0.5f

        val ar = Color.red(pal.accent)
        val ag = Color.green(pal.accent)
        val ab = Color.blue(pal.accent)

        for (i in 0 until barCount) {
            val cx = padL + i * stepX
            val dist = abs(i - halfIdx) / halfIdx
            val edgeAlpha = (255f * (0.35f + 0.65f * (1f - dist * 0.65f))).roundToInt().coerceIn(60, 255)
            capsulePaint.color = Color.argb(edgeAlpha, ar, ag, ab)
            val halfBar = (barHeights[i] * maxHalfH).coerceAtLeast(1.8f * density)
            capRect.set(cx - capW * 0.5f, cy - halfBar, cx + capW * 0.5f, cy + halfBar)
            canvas.drawRoundRect(capRect, capRad, capRad, capsulePaint)
        }

        // PTT Monochrome Harmonic Crest Ripple along center axis when speaking
        if (pttActive) {
            crestPath.reset()
            for (i in 0 until barCount) {
                val cx = padL + i * stepX
                val offset = pttCrests[i] * maxHalfH * 0.55f * sin(phaseRad * 1.8f + i * 0.65f)
                if (i == 0) crestPath.moveTo(cx, cy - offset) else crestPath.lineTo(cx, cy - offset)
            }
            crestPaint.color = pal.textPrimary
            canvas.drawPath(crestPath, crestPaint)
        }
    }
}

// ============================================================================
// CHART 4 (Tab 4 — Settings): Corridor Range Band + Micro-Dot Oscilloscope
// ============================================================================
class LinkStabilityChartView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val capacity = 90
    private val rttRing = FloatArray(capacity)
    private val ordered = FloatArray(capacity)
    private var head = 0
    private var count = 0

    private var liveRttMs: Float = 0f
    private var jitterMs: Float = 0f
    private var p95Ms: Float = 0f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * density }
    private val corridorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val spikeDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.8f * density
        fontFeatureSettings = "tnum"
    }

    private val cardRect = RectF()
    private val corridorRect = RectF()
    private val statusRect = RectF()
    private val polyPath = Path()

    init {
        for (i in 0 until 24) {
            pushSample(2.2f + 0.4f * sin(i * 0.5f), jitter = 0.4f, p95 = 3.2f, redraw = false)
        }
    }

    fun pushSample(rttMs: Float, jitter: Float, p95: Float, redraw: Boolean = true) {
        val safeRtt = rttMs.coerceAtLeast(0f)
        rttRing[head] = safeRtt
        head = (head + 1) % capacity
        if (count < capacity) count++
        liveRttMs = safeRtt
        jitterMs = jitter.coerceAtLeast(0f)
        p95Ms = p95.coerceAtLeast(safeRtt)
        if (redraw) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 8f || h <= 8f) return

        val r = 24f * density
        cardRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = pal.card
        canvas.drawRoundRect(cardRect, r, r, bgPaint)
        borderPaint.color = pal.border
        canvas.drawRoundRect(cardRect, r, r, borderPaint)

        val padL = 16f * density
        val padR = 16f * density
        titlePaint.color = pal.textPrimary
        titlePaint.textAlign = Paint.Align.LEFT
        canvas.drawText("Link Stability", padL, 22f * density, titlePaint)

        val optimal = (p95Ms <= 12f && jitterMs <= 4f)
        val badgeText = if (optimal) "Optimal" else "Elevated"
        val badgeW = metaPaint.measureText(badgeText) + 18f * density
        statusRect.set(w - padR - badgeW, 9f * density, w - padR, 26f * density)
        pillBgPaint.color = if (optimal) pal.accentTint else pal.cardSub
        canvas.drawRoundRect(statusRect, 999f, 999f, pillBgPaint)
        metaPaint.textAlign = Paint.Align.CENTER
        metaPaint.color = if (optimal) pal.accent else pal.textPrimary
        canvas.drawText(badgeText, statusRect.centerX(), 20.5f * density, metaPaint)

        val plotTop = 34f * density
        val plotBottom = h - 24f * density
        val plotW = (w - padL - padR).coerceAtLeast(16f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(16f)

        if (count >= 2) {
            val startIdx = if (count < capacity) 0 else head
            var peak = 10f
            for (i in 0 until count) {
                val v = rttRing[(startIdx + i) % capacity]
                ordered[i] = v
                if (v > peak) peak = v
            }
            val stats = LiveChartMath.computeCorridorStats(ordered, count, jitterMs, p95Ms)
            val yScale = max(10f, max(peak * 1.18f, stats.bandHighMs * 1.25f))

            fun toY(ms: Float): Float = plotBottom - (ms / yScale).coerceIn(0f, 1f) * plotH

            // Translucent Avg RTT ± Jitter Corridor Band (9% accent alpha)
            corridorRect.set(padL, toY(stats.bandHighMs), padL + plotW, toY(stats.bandLowMs))
            corridorPaint.color = Color.argb(24, Color.red(pal.accent), Color.green(pal.accent), Color.blue(pal.accent))
            canvas.drawRoundRect(corridorRect, 4f * density, 4f * density, corridorPaint)

            // Crisp 1.5dp monochrome sample polyline
            polyPath.reset()
            val stepX = plotW / (count - 1).toFloat()
            for (i in 0 until count) {
                val x = padL + i * stepX
                val y = toY(ordered[i])
                if (i == 0) polyPath.moveTo(x, y) else polyPath.lineTo(x, y)
            }
            linePaint.color = Color.argb(185, Color.red(pal.textPrimary), Color.green(pal.textPrimary), Color.blue(pal.textPrimary))
            canvas.drawPath(polyPath, linePaint)

            // Crisp 3dp accent dots strictly on jitter spikes (> P95)
            spikeDotPaint.color = pal.accent
            val dotR = 3f * density
            for (i in 0 until count) {
                if (ordered[i] > stats.spikeThresholdMs) {
                    val x = padL + i * stepX
                    val y = toY(ordered[i])
                    canvas.drawCircle(x, y, dotR, spikeDotPaint)
                }
            }
        }

        // Compact tabular footer
        metaPaint.textAlign = Paint.Align.LEFT
        metaPaint.color = pal.textSecondary
        val footer = String.format("RTT %.1f ms  •  Jitter %.1f ms  •  P95 %.1f ms", liveRttMs, jitterMs, p95Ms)
        canvas.drawText(footer, padL, h - 7f * density, metaPaint)
    }
}
