package com.apexpad.client.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.apexpad.client.model.EcoStandController
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexProceduralTextures
import com.apexpad.client.theme.ApexTheme
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Upgraded Dual-Presentation Landscape "Desk Stand" PC Hardware & Software Monitor (v2.4 Parts 3 & 4).
 *
 * Displays the EXACT SAME complete dataset (Static Specs: CPU/GPU/RAM/OS + Active App, AND Live
 * Telemetry: FPS, Frametime, CPU/GPU usage & temp, clocks, VRAM, RAM, Disk, Net, Power, Uptime) in
 * TWO cleanly separated presentation modes:
 *
 *  - Mode A (Normal Full-Visual In-App Dashboard — Default):
 *      Full Light/Dark monochrome+turquoise palette, procedural micro-texture grain, smooth
 *      exponential-lerp circular arc gauges, 60-sample scrolling sparklines, normal brightness.
 *  - Mode B (Optional Ultra-Low-Power "Eco Desk Stand" / Android DreamService):
 *      Pure #000000 matte background (zero grain brush), strict 1 Hz event-driven redraw (zero
 *      continuous Choreographer animation loop!), subtle ±2px burn-in shift every 60s, double-tap
 *      to peek brightness boost, and disabled motion sensors.
 *
 * Zero heap allocations inside `onDraw()`: all Paints, RectFs, Paths, sparkline rings, and display
 * strings are pre-allocated and updated strictly when 1Hz/2Hz telemetry or specs arrive.
 */
class SystemMonitorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface MonitorCallbacks {
        fun onThermalWarning(maxTempC: Int, isCritical: Boolean) {}
        fun onFpsUnavailableTapped() {}
        fun onEcoDoubleTapPeek() {}
    }

    var callbacks: MonitorCallbacks? = null
    val ecoStand = EcoStandController()

    private val density = resources.displayMetrics.density
    private var topBarInsetPx: Float = 44f * density

    // ---- Target telemetry values ----
    private var hasReceivedSample: Boolean = false
    private var targetCpuPct: Float = 0f
    private var targetGpuPct: Float = 0f
    private var targetRamPct: Float = 0f
    private var targetVramFrac: Float = 0f
    private var cpuTempC: Int = Protocol.TELEMETRY_TEMP_UNAVAILABLE
    private var gpuTempC: Int = Protocol.TELEMETRY_TEMP_UNAVAILABLE
    private var cpuTempValid: Boolean = false
    private var gpuTempValid: Boolean = false
    private var fpsValid: Boolean = false

    // ---- Interpolated display values (Mode A only; Mode B snaps immediately at 1 Hz!) ----
    private var dispCpuPct: Float = 0f
    private var dispGpuPct: Float = 0f
    private var dispRamPct: Float = 0f
    private var dispVramFrac: Float = 0f
    private var lastFrameNs: Long = 0L

    // ---- Pre-allocated 60-sample sparkline rings (ZERO GC!) ----
    private val cpuHistory = FloatArray(HISTORY_LEN)
    private val gpuHistory = FloatArray(HISTORY_LEN)
    private val ftHistory = FloatArray(HISTORY_LEN)
    private var historyHead: Int = 0
    private var historyCount: Int = 0

    // ---- Pre-formatted strings updated ONLY on packet arrival (NEVER in onDraw!) ----
    private val pctLabels = Array(101) { "$it%" }
    private var strSpecLine = "Waiting for PC system configuration..."
    private var strActiveApp = "Desktop"
    private var strCpuModelShort = "CPU"
    private var strCpuTopo = ""
    private var strCpuTemp = "N/A"
    private var strCpuClock = "-- MHz"
    private var strGpuModelShort = "GPU"
    private var strGpuTemp = "N/A"
    private var strGpuClockPow = "-- MHz"
    private var strGpuVram = "VRAM: -- / -- GB"
    private var strFpsBig = "—"
    private var strFrametime = "Frame: — ms"
    private var strFpsSource = "FPS"
    private var strRamShort = "RAM: -- / -- GB"
    private var strDisk = "DISK: --%"
    private var strNet = "↓ 0 KB/s  ↑ 0 KB/s"
    private var strUptime = "UP: --:--:--"

    // ---- Double-tap detection + FPS tile hit bounds (ZERO GC!) ----
    private var lastTapMs: Long = 0L
    private val fpsHeroBounds = RectF()

    // ---- Pre-allocated Paints, RectFs & Paths (Tabular Numbers `tnum` on ALL numeric Paints!) ----
    private val cardRect = RectF()
    private val arcRect = RectF()
    private val barRect = RectF()
    private val sparkRect = RectF()
    private val sparkPath = Path()
    private val sparkFillPath = Path()

    private val grainPaint = Paint()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }
    private val arcTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 8.5f * density
    }
    private val arcFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 8.5f * density
    }
    private val sparkLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val sparkFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        textSize = 11f * density
    }
    private val appBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        textSize = 11f * density
        isFakeBoldText = true
    }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        textSize = 12f * density
        isFakeBoldText = true
    }
    private val badgeRightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        textSize = 12f * density
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
    }
    private val fpsHeroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 36f * density
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
    }
    private val bigNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 22f * density
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
    }
    private val subCenterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 10.8f * density
        fontFeatureSettings = "tnum"
    }
    private val detailLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        textSize = 10.8f * density
        fontFeatureSettings = "tnum"
    }
    private val stripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11.2f * density
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
    }

    fun setTopBarInsetPx(insetPx: Float) {
        topBarInsetPx = insetPx
        invalidate()
    }

    fun setEcoStandActive(enabled: Boolean) {
        if (enabled) {
            ecoStand.enterEcoStandMode(nowMs())
            // Immediately snap display targets so no leftover Mode A lerp fires!
            dispCpuPct = targetCpuPct
            dispGpuPct = targetGpuPct
            dispRamPct = targetRamPct
            dispVramFrac = targetVramFrac
        } else {
            ecoStand.exitEcoStandMode()
        }
        invalidate()
    }

    fun applyTheme() {
        invalidate()
    }

    fun resetHistory() {
        hasReceivedSample = false
        targetCpuPct = 0f
        targetGpuPct = 0f
        targetRamPct = 0f
        targetVramFrac = 0f
        dispCpuPct = 0f
        dispGpuPct = 0f
        dispRamPct = 0f
        dispVramFrac = 0f
        cpuTempValid = false
        gpuTempValid = false
        fpsValid = false
        historyHead = 0
        historyCount = 0
        for (i in 0 until HISTORY_LEN) {
            cpuHistory[i] = 0f
            gpuHistory[i] = 0f
            ftHistory[i] = 0f
        }
        strCpuTemp = "N/A"
        strCpuClock = "-- MHz"
        strGpuTemp = "N/A"
        strGpuClockPow = "-- MHz"
        strGpuVram = "VRAM: -- / -- GB"
        strFpsBig = "—"
        strFrametime = "Frame: — ms"
        strFpsSource = "FPS"
        strRamShort = "RAM: -- / -- GB"
        strDisk = "DISK: --%"
        strNet = "↓ 0 KB/s  ↑ 0 KB/s"
        strUptime = "UP: --:--:--"
        invalidate()
    }

    /** Updates static hardware/software specs & foreground app from 256-byte SystemSpecsPacket (0x0E). */
    fun updateSpecs(
        cpuName: String,
        gpuName: String,
        ramSpec: String,
        osName: String,
        activeApp: String,
        cpuCores: Int,
        cpuThreads: Int
    ) {
        strCpuModelShort = shortenHardwareName(cpuName, "CPU", 28)
        strGpuModelShort = shortenHardwareName(gpuName, "GPU", 28)
        strCpuTopo = if (cpuCores > 0 && cpuThreads > 0) "${cpuCores}C/${cpuThreads}T" else ""
        strActiveApp = activeApp.ifBlank { "Desktop" }
        val parts = ArrayList<String>(4)
        if (cpuName.isNotBlank()) parts.add(shortenHardwareName(cpuName, "", 24))
        if (gpuName.isNotBlank()) parts.add(shortenHardwareName(gpuName, "", 24))
        if (ramSpec.isNotBlank()) parts.add(ramSpec)
        if (osName.isNotBlank()) parts.add(osName)
        strSpecLine = if (parts.isNotEmpty()) parts.joinToString("  •  ") else "PC Connected"
        invalidate()
    }

    /** Updates live 48-byte telemetry (called on UI thread at 1Hz or 2Hz). */
    fun updateTelemetry(
        cpuPct: Int,
        cpuTemp: Int,
        cpuTempOk: Boolean,
        cpuMhz: Int,
        gpuPct: Int,
        gpuTemp: Int,
        gpuTempOk: Boolean,
        gpuNvidia: Boolean,
        gpuMhz: Int,
        vramUsedMb: Int,
        vramTotalMb: Int,
        ramPct: Int,
        ramUsedMb: Int,
        ramTotalMb: Int,
        diskPct: Int,
        netDownKbps: Int,
        netUpKbps: Int,
        powerWattsX10: Int,
        uptimeSec: Long,
        fpsX10: Int,
        frametimeMsX10: Int,
        gpuFanPct: Int,
        fpsIsValid: Boolean,
        fpsFromRtss: Boolean,
        fpsFromEtw: Boolean
    ) {
        val cPct = cpuPct.coerceIn(0, 100).toFloat()
        val gPct = gpuPct.coerceIn(0, 100).toFloat()
        val rPct = ramPct.coerceIn(0, 100).toFloat()

        targetCpuPct = cPct
        targetGpuPct = gPct
        targetRamPct = rPct
        targetVramFrac = if (vramTotalMb > 0) (vramUsedMb.toFloat() / vramTotalMb.toFloat()).coerceIn(0f, 1f) else 0f

        // In Mode B (Eco Stand), snap values directly on the 1Hz tick so ZERO intermediate animations run!
        if (!hasReceivedSample || ecoStand.shouldUseStrictEventDriven1HzRedraw()) {
            dispCpuPct = cPct
            dispGpuPct = gPct
            dispRamPct = rPct
            dispVramFrac = targetVramFrac
            hasReceivedSample = true
        }

        cpuTempC = cpuTemp
        cpuTempValid = cpuTempOk && cpuTemp != Protocol.TELEMETRY_TEMP_UNAVAILABLE
        gpuTempC = gpuTemp
        gpuTempValid = gpuTempOk && gpuTemp != Protocol.TELEMETRY_TEMP_UNAVAILABLE
        fpsValid = fpsIsValid && fpsX10 != Protocol.TELEMETRY_FPS_UNAVAILABLE

        // Push sparkline history (frametime normalized against 33.3ms = 100% scale)
        cpuHistory[historyHead] = cPct
        gpuHistory[historyHead] = gPct
        ftHistory[historyHead] = if (fpsValid && frametimeMsX10 != Protocol.TELEMETRY_FPS_UNAVAILABLE) {
            ((frametimeMsX10 / 10f) / 33.3f * 100f).coerceIn(0f, 100f)
        } else {
            0f
        }
        historyHead = (historyHead + 1) % HISTORY_LEN
        if (historyCount < HISTORY_LEN) historyCount++

        // Format strings off-draw
        strCpuTemp = if (cpuTempValid) "${cpuTempC}°C" else "N/A"
        strCpuClock = when {
            cpuMhz > 0 && strCpuTopo.isNotEmpty() -> "$cpuMhz MHz  •  $strCpuTopo"
            cpuMhz > 0 -> "$cpuMhz MHz"
            strCpuTopo.isNotEmpty() -> strCpuTopo
            else -> "-- MHz"
        }

        strGpuTemp = if (gpuTempValid) "${gpuTempC}°C" else "N/A"
        strGpuClockPow = buildString(36) {
            if (gpuMhz > 0) append("$gpuMhz MHz") else append(if (gpuNvidia) "-- MHz" else "NVML N/A")
            if (powerWattsX10 > 0) append("  •  ${powerWattsX10 / 10}.${powerWattsX10 % 10}W")
            if (gpuFanPct in 0..100) append("  •  $gpuFanPct%")
        }
        strGpuVram = if (vramTotalMb > 0) {
            String.format("VRAM  %.1f / %.1f GB", vramUsedMb / 1024f, vramTotalMb / 1024f)
        } else {
            "VRAM  N/A"
        }

        if (fpsValid) {
            strFpsBig = if (fpsX10 >= 1000) "${fpsX10 / 10}" else "${fpsX10 / 10}.${fpsX10 % 10}"
            strFrametime = if (frametimeMsX10 != Protocol.TELEMETRY_FPS_UNAVAILABLE) {
                "Frame  ${frametimeMsX10 / 10}.${frametimeMsX10 % 10} ms"
            } else {
                "Frame  — ms"
            }
            strFpsSource = when {
                fpsFromRtss -> "FPS  •  RTSS"
                fpsFromEtw -> "FPS  •  DXGI"
                else -> "FPS"
            }
        } else {
            strFpsBig = "—"
            strFrametime = "Tap for FPS info"
            strFpsSource = "LIVE FPS"
        }

        strRamShort = if (ramTotalMb > 0) {
            String.format("RAM  %.1f / %.1f GB (%d%%)", ramUsedMb / 1024f, ramTotalMb / 1024f, ramPct.coerceIn(0, 100))
        } else {
            "RAM  ${ramPct.coerceIn(0, 100)}%"
        }
        strDisk = "DISK  ${diskPct.coerceIn(0, 100)}%"
        strNet = "↓ ${formatRate(netDownKbps)}   ↑ ${formatRate(netUpKbps)}"
        strUptime = "UP  ${formatUptime(uptimeSec)}"

        // Route thermal alerts (>=85°C warning, >=92°C critical) cleanly to Top-Right In-App Alert Pill!
        val maxT = maxOf(if (cpuTempValid) cpuTempC else 0, if (gpuTempValid) gpuTempC else 0)
        if (maxT >= 85) {
            callbacks?.onThermalWarning(maxT, isCritical = maxT >= 92)
        }

        lastFrameNs = System.nanoTime()
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val now = nowMs()
            if (ecoStand.isEcoStandMode) {
                // Double-tap anywhere in Eco Stand Mode triggers 5s brightness peek!
                if (now - lastTapMs in 1L..340L) {
                    lastTapMs = 0L
                    ecoStand.triggerPeek(now)
                    callbacks?.onEcoDoubleTapPeek()
                    return true
                }
                lastTapMs = now
                return true
            }
            if (!fpsValid && fpsHeroBounds.contains(event.x, event.y)) {
                callbacks?.onFpsUnavailableTapped()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return

        val eco = ecoStand.isEcoStandMode
        val pal = if (eco) ApexTheme.DARK else ApexTheme.current
        val accent = pal.accent

        // Mode A: smooth exponential lerp; Mode B: strict 1 Hz event-driven redraw (ZERO loop!)
        var stillAnimating = false
        if (!eco) {
            val nowNs = System.nanoTime()
            val dtSec = if (lastFrameNs == 0L) 0.016f else ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.1f)
            lastFrameNs = nowNs
            val alpha = (dtSec * 8.5f).coerceIn(0f, 1f)

            dispCpuPct += (targetCpuPct - dispCpuPct) * alpha
            dispGpuPct += (targetGpuPct - dispGpuPct) * alpha
            dispRamPct += (targetRamPct - dispRamPct) * alpha
            dispVramFrac += (targetVramFrac - dispVramFrac) * alpha

            stillAnimating =
                abs(targetCpuPct - dispCpuPct) > 0.15f ||
                    abs(targetGpuPct - dispGpuPct) > 0.15f ||
                    abs(targetRamPct - dispRamPct) > 0.15f ||
                    abs(targetVramFrac - dispVramFrac) > 0.004f
        }

        // Background: pure #000000 in Mode B (no grain brush); themed + procedural grain in Mode A
        canvas.drawColor(if (eco) Color.BLACK else pal.bg)
        if (!eco) {
            grainPaint.shader = ApexProceduralTextures.surfaceGrainShader(pal.isLight)
            canvas.drawRect(0f, 0f, w, h, grainPaint)
        }

        // Subtle ±2px burn-in protection shift every 60s in Mode B
        val (shiftX, shiftY) = ecoStand.computeBurnInShiftPx(nowMs())
        canvas.save()
        if (shiftX != 0 || shiftY != 0) {
            canvas.translate(shiftX.toFloat(), shiftY.toFloat())
        }

        val padX = 14f * density
        val gap = 9f * density
        val specTop = topBarInsetPx + 6f * density
        val specH = 28f * density
        val stripH = 34f * density
        val bottomY = h - 10f * density
        val cardsTop = specTop + specH + gap
        val cardsBottom = bottomY - stripH - gap

        val cardBg = if (eco) Color.BLACK else pal.card
        val borderCol = if (eco) Color.rgb(32, 36, 42) else pal.border
        val trackCol = if (eco) Color.rgb(24, 28, 34) else pal.cardSub
        val primaryInk = if (eco) Color.rgb(218, 224, 232) else pal.textPrimary
        val mutedInk = if (eco) Color.rgb(120, 128, 138) else pal.textSecondary
        val ecoAccent = if (eco) Color.rgb(0, 170, 176) else accent

        // ====================================================================
        // 1. TOP COMPACT SPEC BANNER (CPU • GPU • RAM • OS + Active App Badge)
        // ====================================================================
        cardRect.set(padX, specTop, w - padX, specTop + specH)
        fillPaint.color = cardBg
        canvas.drawRoundRect(cardRect, 8f * density, 8f * density, fillPaint)
        strokePaint.color = borderCol
        canvas.drawRoundRect(cardRect, 8f * density, 8f * density, strokePaint)

        val specBaseline = cardRect.centerY() - (specPaint.descent() + specPaint.ascent()) * 0.5f
        specPaint.color = mutedInk
        canvas.drawText(strSpecLine, cardRect.left + 10f * density, specBaseline, specPaint)

        appBadgePaint.color = ecoAccent
        canvas.drawText(strActiveApp, cardRect.right - 10f * density, specBaseline, appBadgePaint)

        // ====================================================================
        // 2. PRIMARY 3-MODULE TELEMETRY GRID: [FPS Hero] | [GPU + VRAM] | [CPU]
        // ====================================================================
        val totalW = w - padX * 2f - gap * 2f
        val fpsW = totalW * 0.28f
        val gpuW = totalW * 0.37f
        val cpuW = totalW - fpsW - gpuW

        // ---- Module 1: FPS & Frametime Hero Tile ----
        fpsHeroBounds.set(padX, cardsTop, padX + fpsW, cardsBottom)
        drawFpsHeroCard(canvas, fpsHeroBounds, cardBg, borderCol, trackCol, primaryInk, mutedInk, ecoAccent, eco)

        // ---- Module 2: GPU Card (Arc Gauge + Temp + Segmented VRAM Bar + Clocks/Power + Sparkline) ----
        val gpuLeft = padX + fpsW + gap
        drawMetricModule(
            canvas = canvas,
            left = gpuLeft, top = cardsTop, right = gpuLeft + gpuW, bottom = cardsBottom,
            title = strGpuModelShort,
            rightBadge = strGpuTemp,
            gaugePct = dispGpuPct,
            subLabel = strGpuClockPow,
            segBarLabel = strGpuVram,
            segBarFrac = dispVramFrac,
            history = gpuHistory,
            cardBg = cardBg, borderCol = borderCol, trackCol = trackCol,
            primaryInk = primaryInk, mutedInk = mutedInk, accent = ecoAccent, eco = eco
        )

        // ---- Module 3: CPU Card (Arc Gauge + Temp + Clocks/Cores + Sparkline) ----
        val cpuLeft = gpuLeft + gpuW + gap
        drawMetricModule(
            canvas = canvas,
            left = cpuLeft, top = cardsTop, right = cpuLeft + cpuW, bottom = cardsBottom,
            title = strCpuModelShort,
            rightBadge = strCpuTemp,
            gaugePct = dispCpuPct,
            subLabel = strCpuClock,
            segBarLabel = null,
            segBarFrac = 0f,
            history = cpuHistory,
            cardBg = cardBg, borderCol = borderCol, trackCol = trackCol,
            primaryInk = primaryInk, mutedInk = mutedInk, accent = ecoAccent, eco = eco
        )

        // ====================================================================
        // 3. BOTTOM TELEMETRY STRIP (RAM Segmented Bar + Disk + Network + Uptime)
        // ====================================================================
        cardRect.set(padX, cardsBottom + gap, w - padX, bottomY)
        fillPaint.color = cardBg
        canvas.drawRoundRect(cardRect, 9f * density, 9f * density, fillPaint)
        strokePaint.color = borderCol
        canvas.drawRoundRect(cardRect, 9f * density, 9f * density, strokePaint)

        val stripY = cardRect.centerY() - (stripPaint.descent() + stripPaint.ascent()) * 0.5f
        val ramSecW = cardRect.width() * 0.34f
        val remSecW = (cardRect.width() - ramSecW) / 3f

        // RAM text + thin turquoise progress underline
        detailLeftPaint.color = primaryInk
        canvas.drawText(strRamShort, cardRect.left + 12f * density, cardRect.top + 14f * density, detailLeftPaint)
        drawSegmentedBar(
            canvas, cardRect.left + 12f * density, cardRect.bottom - 9f * density,
            cardRect.left + ramSecW - 10f * density, cardRect.bottom - 4.5f * density,
            (dispRamPct / 100f).coerceIn(0f, 1f), trackCol, ecoAccent
        )

        stripPaint.color = primaryInk
        canvas.drawText(strDisk, cardRect.left + ramSecW + remSecW * 0.5f, stripY, stripPaint)
        stripPaint.color = ecoAccent
        canvas.drawText(strNet, cardRect.left + ramSecW + remSecW * 1.5f, stripY, stripPaint)
        stripPaint.color = mutedInk
        canvas.drawText(strUptime, cardRect.left + ramSecW + remSecW * 2.5f, stripY, stripPaint)

        canvas.restore()

        // STRICT 1 Hz GUARANTEE: NEVER schedule continuous animation in Mode B!
        if (!eco && stillAnimating) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawFpsHeroCard(
        canvas: Canvas,
        r: RectF,
        cardBg: Int,
        borderCol: Int,
        trackCol: Int,
        primaryInk: Int,
        mutedInk: Int,
        accent: Int,
        eco: Boolean
    ) {
        val pad = 11f * density
        fillPaint.color = cardBg
        canvas.drawRoundRect(r, 12f * density, 12f * density, fillPaint)
        strokePaint.color = if (fpsValid) accent else borderCol
        canvas.drawRoundRect(r, 12f * density, 12f * density, strokePaint)

        headerPaint.color = mutedInk
        canvas.drawText(strFpsSource, r.left + pad, r.top + pad + 10f * density, headerPaint)

        val cx = r.centerX()
        val cy = r.top + r.height() * 0.44f
        fpsHeroPaint.color = if (fpsValid) accent else primaryInk
        val fpsBaseline = cy - (fpsHeroPaint.descent() + fpsHeroPaint.ascent()) * 0.45f
        canvas.drawText(strFpsBig, cx, fpsBaseline, fpsHeroPaint)

        subCenterPaint.color = mutedInk
        canvas.drawText(strFrametime, cx, cy + 28f * density, subCenterPaint)

        // Subtle turquoise frametime stability sparkline at bottom of FPS hero tile
        val sparkH = ((r.height()) * 0.24f).coerceIn(28f * density, 52f * density)
        sparkRect.set(r.left + pad, r.bottom - pad - sparkH, r.right - pad, r.bottom - pad)
        drawSparkline(canvas, sparkRect, ftHistory, trackCol, borderCol, accent, eco)
    }

    private fun drawMetricModule(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        title: String,
        rightBadge: String,
        gaugePct: Float,
        subLabel: String,
        segBarLabel: String?,
        segBarFrac: Float,
        history: FloatArray,
        cardBg: Int,
        borderCol: Int,
        trackCol: Int,
        primaryInk: Int,
        mutedInk: Int,
        accent: Int,
        eco: Boolean
    ) {
        val pad = 11f * density
        cardRect.set(left, top, right, bottom)
        fillPaint.color = cardBg
        canvas.drawRoundRect(cardRect, 12f * density, 12f * density, fillPaint)
        strokePaint.color = borderCol
        canvas.drawRoundRect(cardRect, 12f * density, 12f * density, strokePaint)

        val headerY = top + pad + 10f * density
        headerPaint.color = primaryInk
        canvas.drawText(title, left + pad, headerY, headerPaint)
        badgeRightPaint.color = accent
        canvas.drawText(rightBadge, right - pad, headerY, badgeRightPaint)

        val innerTop = headerY + 8f * density
        val sparkH = if (eco) 0f else ((bottom - innerTop) * 0.24f).coerceIn(28f * density, 52f * density)
        val sparkTop = bottom - pad - sparkH
        val barBlockH = if (segBarLabel != null) 24f * density else 0f
        val gaugeBottom = sparkTop - barBlockH - (if (eco) 2f else 6f) * density
        val gaugeAvailH = (gaugeBottom - innerTop).coerceAtLeast(46f * density)
        val gaugeAvailW = (right - left - pad * 2f).coerceAtLeast(46f * density)
        val radius = min(gaugeAvailH, gaugeAvailW) * 0.43f
        val cx = (left + right) * 0.5f
        val cy = innerTop + gaugeAvailH * 0.48f

        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        arcTrackPaint.color = trackCol
        canvas.drawArc(arcRect, 135f, 270f, false, arcTrackPaint)

        val sweep = (gaugePct.coerceIn(0f, 100f) / 100f) * 270f
        arcFillPaint.color = accent
        if (sweep > 0.5f) {
            canvas.drawArc(arcRect, 135f, sweep, false, arcFillPaint)
        }

        val pctIdx = gaugePct.roundToInt().coerceIn(0, 100)
        bigNumPaint.color = primaryInk
        val numY = cy - (bigNumPaint.descent() + bigNumPaint.ascent()) * 0.42f
        canvas.drawText(pctLabels[pctIdx], cx, numY, bigNumPaint)

        subCenterPaint.color = mutedInk
        canvas.drawText(subLabel, cx, cy + radius * 0.72f, subCenterPaint)

        if (segBarLabel != null) {
            val lblY = sparkTop - 15f * density
            detailLeftPaint.color = mutedInk
            canvas.drawText(segBarLabel, left + pad, lblY, detailLeftPaint)
            drawSegmentedBar(
                canvas, left + pad, sparkTop - 9f * density,
                right - pad, sparkTop - 3f * density,
                segBarFrac, trackCol, accent
            )
        }

        // Mode A shows crisp 60-sample scrolling sparklines; Mode B omits sparkline fill for minimal pixel/GPU work
        if (!eco && sparkH > 8f) {
            sparkRect.set(left + pad, sparkTop, right - pad, bottom - pad)
            drawSparkline(canvas, sparkRect, history, trackCol, borderCol, accent, eco = false)
        }
    }

    private fun drawSegmentedBar(
        canvas: Canvas,
        l: Float, t: Float, r: Float, b: Float,
        fraction: Float,
        trackCol: Int,
        fillCol: Int
    ) {
        val segments = 12
        val segGap = 2.5f * density
        val segW = ((r - l) - segGap * (segments - 1)) / segments.toFloat()
        if (segW <= 1f) return
        val filled = (fraction.coerceIn(0f, 1f) * segments).roundToInt()
        for (i in 0 until segments) {
            val sx = l + i * (segW + segGap)
            barRect.set(sx, t, sx + segW, b)
            fillPaint.color = if (i < filled) fillCol else trackCol
            canvas.drawRoundRect(barRect, 1.8f * density, 1.8f * density, fillPaint)
        }
    }

    private fun drawSparkline(
        canvas: Canvas,
        box: RectF,
        history: FloatArray,
        trackCol: Int,
        borderCol: Int,
        accent: Int,
        eco: Boolean
    ) {
        if (!eco) {
            fillPaint.color = trackCol
            canvas.drawRoundRect(box, 6f * density, 6f * density, fillPaint)
        }
        strokePaint.color = borderCol
        canvas.drawRoundRect(box, 6f * density, 6f * density, strokePaint)

        if (historyCount < 2) return
        sparkPath.reset()
        sparkFillPath.reset()
        val innerL = box.left + 3f * density
        val innerR = box.right - 3f * density
        val innerB = box.bottom - 3f * density
        val innerT = box.top + 3f * density
        val spanW = innerR - innerL
        val spanH = innerB - innerT
        val stepX = spanW / (HISTORY_LEN - 1).toFloat()

        val startSlot = HISTORY_LEN - historyCount
        val oldestIdx = (historyHead - historyCount + HISTORY_LEN) % HISTORY_LEN
        var firstX = innerL
        for (i in 0 until historyCount) {
            val sample = history[(oldestIdx + i) % HISTORY_LEN].coerceIn(0f, 100f)
            val x = innerL + (startSlot + i) * stepX
            val y = innerB - (sample / 100f) * spanH
            if (i == 0) {
                firstX = x
                sparkPath.moveTo(x, y)
                sparkFillPath.moveTo(x, innerB)
                sparkFillPath.lineTo(x, y)
            } else {
                sparkPath.lineTo(x, y)
                sparkFillPath.lineTo(x, y)
            }
        }
        if (!eco) {
            val lastX = innerL + (HISTORY_LEN - 1) * stepX
            sparkFillPath.lineTo(lastX, innerB)
            sparkFillPath.lineTo(firstX, innerB)
            sparkFillPath.close()
            sparkFillPaint.color = Color.argb(34, Color.red(accent), Color.green(accent), Color.blue(accent))
            canvas.drawPath(sparkFillPath, sparkFillPaint)
        }
        sparkLinePaint.color = accent
        canvas.drawPath(sparkPath, sparkLinePaint)
    }

    private fun shortenHardwareName(raw: String, fallback: String, maxChars: Int): String {
        val cleaned = raw
            .replace("NVIDIA GeForce ", "", ignoreCase = true)
            .replace("AMD Radeon ", "", ignoreCase = true)
            .replace("12th Gen Intel(R) Core(TM) ", "Intel ", ignoreCase = true)
            .replace("13th Gen Intel(R) Core(TM) ", "Intel ", ignoreCase = true)
            .replace("14th Gen Intel(R) Core(TM) ", "Intel ", ignoreCase = true)
            .replace("Intel(R) Core(TM) ", "Intel ", ignoreCase = true)
            .replace("AMD Ryzen ", "Ryzen ", ignoreCase = true)
            .replace(" Laptop GPU", "", ignoreCase = true)
            .trim()
        if (cleaned.isEmpty()) return fallback
        return if (cleaned.length > maxChars) cleaned.take(maxChars - 1) + "…" else cleaned
    }

    private fun formatRate(kbps: Int): String = when {
        kbps >= 1024 -> String.format("%.1f MB/s", kbps / 1024f)
        else -> "$kbps KB/s"
    }

    private fun formatUptime(sec: Long): String {
        val s = sec.coerceAtLeast(0L)
        val days = s / 86400L
        val hrs = (s % 86400L) / 3600L
        val mins = (s % 3600L) / 60L
        val remS = s % 60L
        return if (days > 0) String.format("%dd %02dh", days, hrs)
        else String.format("%02d:%02d:%02d", hrs, mins, remS)
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    companion object {
        private const val HISTORY_LEN = 60
    }
}
