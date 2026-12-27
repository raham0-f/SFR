package com.apexpad.client.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.apexpad.client.diag.DiagLog
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.network.NetworkProfiler
import com.apexpad.client.network.UdpTransportEngine
import com.apexpad.client.theme.ApexTheme
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Minimalist Monochrome + Turquoise Network & RFC 3550 Jitter Profiler Dialog (v2.5 Part 3).
 *
 * Tucked cleanly inside Settings -> Advanced Tuning -> Network Diagnostics so gameplay and
 * Home Hub screens remain completely uncluttered!
 */
object NetworkDiagnosticsDialog {

    private val handler = Handler(Looper.getMainLooper())

    fun show(
        context: Context,
        onDialogStateChanged: (Boolean) -> Unit
    ) {
        onDialogStateChanged(true)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()
        val pal = ApexTheme.current

        val snapshot = NetworkProfiler.Snapshot()
        fun refreshSnapshot() {
            val t = ApexPadRuntime.transport
            val isUsb = (t.linkBadge == UdpTransportEngine.LinkBadge.USB)
            val linkLbl = when {
                !t.isConnected -> "Disconnected"
                t.transportMode == UdpTransportEngine.TransportMode.ADB_TCP -> "USB ADB TCP"
                isUsb -> "USB RNDIS UDP"
                else -> "Wi-Fi UDP"
            }
            val vpnLbl = when {
                ApexPadRuntime.phase == ApexPadRuntime.ConnectionPhase.VPN_BLOCKED -> "Blocked (Enable LAN Bypass)"
                ApexPadRuntime.isVpnActiveNow -> "Active (Physical Bypass OK)"
                else -> "None"
            }
            val ifName = ApexPadRuntime.activeInterfaceSummary
            val wifiLbl = if (isUsb) "N/A (USB)" else "Physical Wi-Fi"
            t.profiler.fillSnapshot(snapshot, isUsb, linkLbl, ifName, wifiLbl, vpnLbl)
        }
        refreshSnapshot()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
            setPadding(dp(14), dp(12), dp(14), dp(10))
        }

        val graphView = WaveformCanvasView(context, snapshot).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(138)
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(graphView)

        val metricsText = TextView(context).apply {
            textSize = 12f
            fontFeatureSettings = "tnum"
            setTextColor(pal.textPrimary)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(pal.card)
                setStroke(dp(1), pal.border)
                cornerRadius = dp(10).toFloat()
            }
        }
        root.addView(metricsText)

        val hintText = TextView(context).apply {
            textSize = 11.5f
            setTextColor(pal.accent)
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        root.addView(hintText)

        fun updateUi() {
            refreshSnapshot()
            graphView.invalidate()
            metricsText.text = String.format(
                "RTT:  Live %.1f ms  •  Min %.1f  •  Avg %.1f  •  P95 %.1f ms\n" +
                    "RFC 3550 Jitter:  %.2f ms   |   Loss: %.1f%%   |   OOO: %d\n" +
                    "Packet Rate:  TX %d Hz   •   RX %d Hz\n" +
                    "Link:  %s (%s)   |   VPN: %s",
                snapshot.liveRttMs, snapshot.minRttMs, snapshot.avgRttMs, snapshot.p95RttMs,
                snapshot.jitterMs, snapshot.packetLossPct, snapshot.outOfOrderCount,
                snapshot.txHz, snapshot.rxHz,
                snapshot.transportLabel, snapshot.interfaceName, snapshot.vpnStatusLabel
            )
            hintText.text = snapshot.hint
        }
        updateUi()

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val resetBtn = Button(context).apply {
            text = "Reset Stats"
            isAllCaps = false
            textSize = 12f
            setTextColor(pal.textPrimary)
            background = GradientDrawable().apply {
                setColor(pal.cardSub)
                setStroke(dp(1), pal.border)
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                ApexPadRuntime.transport.profiler.reset()
                updateUi()
            }
        }
        val copyBtn = Button(context).apply {
            text = "Copy Summary"
            isAllCaps = false
            textSize = 12f
            setTextColor(pal.onAccent)
            background = GradientDrawable().apply {
                setColor(pal.accent)
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
            setOnClickListener {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("SFR Diagnostics", snapshot.formatSummary()))
                Toast.makeText(context, "Diagnostics summary copied.", Toast.LENGTH_SHORT).show()
            }
        }
        btnRow.addView(resetBtn)
        btnRow.addView(copyBtn)
        root.addView(btnRow)

        // v2.7 Part 5: 64 KB Diagnostic Ring-Buffer & Crash Log Copy / Export
        val diagRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val copyDiagLogBtn = Button(context).apply {
            text = "Copy Diag Log"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(pal.textPrimary)
            background = GradientDrawable().apply {
                setColor(pal.cardSub)
                setStroke(dp(1), pal.accent)
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val text = DiagLog.dumpRingText().ifBlank { "(Diagnostic ring buffer empty)" }
                cm?.setPrimaryClip(ClipData.newPlainText("SFR Diagnostic Log", text))
                Toast.makeText(context, "Diagnostic ring log copied (${text.length} chars).", Toast.LENGTH_SHORT).show()
            }
        }
        val exportDiagLogBtn = Button(context).apply {
            text = "Export sfr_diag.log"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(pal.textPrimary)
            background = GradientDrawable().apply {
                setColor(pal.cardSub)
                setStroke(dp(1), pal.border)
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
            setOnClickListener {
                val outDir = context.getExternalFilesDir(null) ?: context.filesDir
                val outFile = File(outDir, "sfr_diag_export.log")
                if (DiagLog.exportToFile(outFile)) {
                    Toast.makeText(context, "Exported: ${outFile.absolutePath}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, "Failed to export diagnostic log.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        diagRow.addView(copyDiagLogBtn)
        diagRow.addView(exportDiagLogBtn)
        root.addView(diagRow)

        var dialogOpen = true
        val ticker = object : Runnable {
            override fun run() {
                if (!dialogOpen) return
                updateUi()
                handler.postDelayed(this, 350L)
            }
        }
        handler.postDelayed(ticker, 350L)

        AlertDialog.Builder(context)
            .setTitle("Network & Jitter Profiler")
            .setView(root)
            .setNegativeButton("Close", null)
            .setOnDismissListener {
                dialogOpen = false
                handler.removeCallbacks(ticker)
                onDialogStateChanged(false)
            }
            .show()
    }

    /** Zero-GC Monochrome + Turquoise RTT & Jitter scrolling waveform canvas. */
    private class WaveformCanvasView(
        context: Context,
        private val snap: NetworkProfiler.Snapshot
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val rect = RectF()
        private val rttPath = Path()
        private val jitPath = Path()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val rttPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            strokeJoin = Paint.Join.ROUND
        }
        private val jitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
            strokeJoin = Paint.Join.ROUND
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10f * density
            fontFeatureSettings = "tnum"
        }

        override fun onDraw(canvas: Canvas) {
            val pal = ApexTheme.current
            val w = width.toFloat()
            val h = height.toFloat()
            rect.set(1f, 1f, w - 1f, h - 1f)
            fillPaint.color = pal.card
            canvas.drawRoundRect(rect, 10f * density, 10f * density, fillPaint)
            borderPaint.color = pal.border
            canvas.drawRoundRect(rect, 10f * density, 10f * density, borderPaint)

            val padL = 10f * density
            val padR = 10f * density
            val padT = 20f * density
            val padB = 10f * density
            val gw = (w - padL - padR).coerceAtLeast(10f)
            val gh = (h - padT - padB).coerceAtLeast(10f)

            // Reference mid horizontal grid line
            borderPaint.alpha = 110
            canvas.drawLine(padL, padT + gh * 0.5f, w - padR, padT + gh * 0.5f, borderPaint)
            borderPaint.alpha = 255

            val n = snap.sampleCount
            var maxScale = 10f
            for (i in 0 until n) {
                maxScale = max(maxScale, snap.rttHistory[i] * 1.15f)
            }

            labelPaint.color = pal.accent
            canvas.drawText("RTT (ms)", padL, 14f * density, labelPaint)
            labelPaint.color = pal.textSecondary
            canvas.drawText("Jitter (ms)", padL + 62f * density, 14f * density, labelPaint)

            if (n >= 2) {
                rttPath.reset()
                jitPath.reset()
                val denom = (n - 1).toFloat()
                for (i in 0 until n) {
                    val x = padL + (i / denom) * gw
                    val ry = padT + gh * (1f - (snap.rttHistory[i] / maxScale).coerceIn(0f, 1f))
                    val jy = padT + gh * (1f - (snap.jitterHistory[i] / maxScale).coerceIn(0f, 1f))
                    if (i == 0) {
                        rttPath.moveTo(x, ry)
                        jitPath.moveTo(x, jy)
                    } else {
                        rttPath.lineTo(x, ry)
                        jitPath.lineTo(x, jy)
                    }
                }
                jitPaint.color = pal.textSecondary
                jitPaint.alpha = 190
                canvas.drawPath(jitPath, jitPaint)

                rttPaint.color = pal.accent
                canvas.drawPath(rttPath, rttPaint)
            } else {
                labelPaint.color = pal.textSecondary
                labelPaint.textAlign = Paint.Align.CENTER
                canvas.drawText("Collecting live samples...", w * 0.5f, h * 0.55f, labelPaint)
                labelPaint.textAlign = Paint.Align.LEFT
            }
        }
    }
}
