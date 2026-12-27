package com.apexpad.client

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.dreams.DreamService
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import com.apexpad.client.model.EcoStandController
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.ui.AlertPillController
import com.apexpad.client.ui.AlertPillView
import com.apexpad.client.ui.SystemMonitorView

/**
 * Optional Native Android Screen Saver (`DreamService`) — Mode B Ultra-Low-Power Desk Stand (v2.4 Part 4.2).
 *
 * Users can select "ApexPad Desk Stand" in Android Settings -> Display -> Screen Saver so that
 * whenever the phone is docked/charging on a stand, the horizontal live PC telemetry & specs
 * screen appears automatically in Mode B (pure #000000, 1Hz event-driven redraw, lowest hardware
 * refresh rate, ultra-dim backlight + double-tap-to-peek, zero motion sensors).
 */
class ApexPadDreamService : DreamService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var monitorView: SystemMonitorView
    private lateinit var alertPill: AlertPillView

    private val dimRestoreRunnable = Runnable {
        applyEcoBrightness()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = true
        isFullscreen = true
        isScreenBright = false

        ApexPadRuntime.ensureInitialized(this)

        val root = FrameLayout(this)
        monitorView = SystemMonitorView(this).apply {
            setTopBarInsetPx(8f * resources.displayMetrics.density)
            setEcoStandActive(true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            callbacks = object : SystemMonitorView.MonitorCallbacks {
                override fun onThermalWarning(maxTempC: Int, isCritical: Boolean) {
                    alertPill.showAlert(
                        key = "dream_thermal",
                        severity = if (isCritical) AlertPillController.Severity.CRITICAL else AlertPillController.Severity.WARNING,
                        message = if (isCritical) "Critical PC Thermal: ${maxTempC}°C" else "High PC Temp: ${maxTempC}°C",
                        cooldownMs = 20_000L,
                        autoDismissMs = 4_500L
                    )
                }

                override fun onEcoDoubleTapPeek() {
                    applyEcoBrightness()
                    mainHandler.removeCallbacks(dimRestoreRunnable)
                    mainHandler.postDelayed(dimRestoreRunnable, EcoStandController.PEEK_DURATION_MS + 40L)
                }
            }
        }
        root.addView(monitorView)

        val dp = resources.displayMetrics.density
        alertPill = AlertPillView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = (14f * dp).toInt()
                marginEnd = (14f * dp).toInt()
            }
        }
        root.addView(alertPill)
        setContentView(root)
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        val transport = ApexPadRuntime.transport
        transport.setBackgroundKeepAlive(false)
        transport.setMonitorSubscription(subscribed = true, highRate2Hz = false)
        if (!transport.isConnected) {
            ApexPadRuntime.triggerMultiPathRecovery(silentBackground = true)
        }

        requestLowestRefreshRate()
        applyEcoBrightness()

        transport.systemSpecsListener = { s: Protocol.SystemSpecs ->
            val cpu = s.cpuName; val gpu = s.gpuName; val ram = s.ramSpec
            val os = s.osName; val app = s.activeApp; val c = s.cpuCores; val th = s.cpuThreads
            mainHandler.post {
                if (::monitorView.isInitialized) {
                    monitorView.updateSpecs(cpu, gpu, ram, os, app, c, th)
                }
            }
        }
        transport.systemTelemetryListener = { tel: Protocol.SystemTelemetry ->
            val cPct = tel.cpuUsagePct; val cT = tel.cpuTempC; val cOk = tel.isCpuTempValid
            val cMhz = tel.cpuClockMhz; val gPct = tel.gpuUsagePct; val gT = tel.gpuTempC
            val gOk = tel.isGpuTempValid; val gNv = tel.isGpuNvidia; val gMhz = tel.gpuClockMhz
            val vU = tel.gpuVramUsedMb; val vT = tel.gpuVramTotalMb; val rPct = tel.ramUsagePct
            val rU = tel.ramUsedMb; val rT = tel.ramTotalMb; val dPct = tel.diskUsagePct
            val nD = tel.netDownKbps; val nU = tel.netUpKbps; val pW = tel.powerWattsX10
            val up = tel.uptimeSec; val fps = tel.fpsX10; val ft = tel.frametimeMsX10
            val fan = tel.gpuFanPct; val fpsOk = tel.isFpsValid
            val rtss = tel.isFpsFromRtss; val etw = tel.isFpsFromEtw
            mainHandler.post {
                if (::monitorView.isInitialized) {
                    monitorView.updateTelemetry(
                        cPct, cT, cOk, cMhz, gPct, gT, gOk, gNv, gMhz, vU, vT,
                        rPct, rU, rT, dPct, nD, nU, pW, up, fps, ft, fan, fpsOk, rtss, etw
                    )
                }
            }
        }
    }

    override fun onDreamingStopped() {
        mainHandler.removeCallbacks(dimRestoreRunnable)
        val transport = ApexPadRuntime.transport
        transport.setMonitorSubscription(subscribed = false, highRate2Hz = false)
        transport.systemSpecsListener = null
        transport.systemTelemetryListener = null
        super.onDreamingStopped()
    }

    private fun applyEcoBrightness() {
        val win = window ?: return
        val b = monitorView.ecoStand.effectiveWindowBrightness(System.nanoTime() / 1_000_000L)
        win.attributes = win.attributes.apply {
            screenBrightness = if (b < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else b
        }
    }

    @Suppress("DEPRECATION")
    private fun requestLowestRefreshRate() {
        try {
            val win = window ?: return
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else win.windowManager.defaultDisplay
            val cur = disp?.mode ?: return
            val modes = disp.supportedModes ?: return
            val ws = IntArray(modes.size) { modes[it].physicalWidth }
            val hs = IntArray(modes.size) { modes[it].physicalHeight }
            val hz = FloatArray(modes.size) { modes[it].refreshRate }
            val idx = EcoStandController.selectLowestRefreshModeIndex(ws, hs, hz, cur.physicalWidth, cur.physicalHeight)
            if (idx in modes.indices) {
                win.attributes = win.attributes.apply {
                    preferredDisplayModeId = modes[idx].modeId
                    preferredRefreshRate = modes[idx].refreshRate
                }
            }
        } catch (_: Throwable) {
        }
    }
}
