package com.apexpad.client

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.apexpad.client.audio.DiscoveredAudioRoom
import com.apexpad.client.audio.StandaloneHostSnapshot
import com.apexpad.client.clipboard.ClipboardSyncManager
import com.apexpad.client.haptics.HapticTelemetryEngine
import com.apexpad.client.haptics.HapticsController
import com.apexpad.client.keyboard.HardwareKeySpec
import com.apexpad.client.keyboard.KeyboardKeyMap
import com.apexpad.client.model.ConfigBackupManager
import com.apexpad.client.model.ConfigSyncReassembler
import com.apexpad.client.model.ControlItem
import com.apexpad.client.model.ControlType
import com.apexpad.client.model.ControllerProfile
import com.apexpad.client.model.DefaultProfiles
import com.apexpad.client.model.EcoStandController
import com.apexpad.client.model.ModeSessionController
import com.apexpad.client.model.OperatingMode
import com.apexpad.client.model.ProfileManager
import com.apexpad.client.model.StreamDeckConfig
import com.apexpad.client.model.StreamDeckManager
import com.apexpad.client.model.StreamDeckTile
import com.apexpad.client.network.ApexPadConnectionService
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.network.UdpTransportEngine
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.sensor.GyroAimMode
import com.apexpad.client.sensor.SteeringSensorEngine
import com.apexpad.client.theme.ApexTheme
import com.apexpad.client.ui.AlertPillController
import com.apexpad.client.ui.AlertPillView
import com.apexpad.client.ui.AudioBroadcastView
import com.apexpad.client.ui.AuthorityMiniGameDialog
import com.apexpad.client.ui.ControllerCanvasView
import com.apexpad.client.ui.F1TelemetryStrip
import com.apexpad.client.ui.HomeHubView
import com.apexpad.client.ui.KeyboardModeView
import com.apexpad.client.ui.LayoutEditorOverlay
import com.apexpad.client.ui.NetworkDiagnosticsDialog
import com.apexpad.client.ui.QrScannerDialog
import com.apexpad.client.ui.RemoteControlPanel
import com.apexpad.client.ui.SettingsAndProfileDialogs
import com.apexpad.client.ui.SoftTactileUi
import com.apexpad.client.ui.StreamDeckView
import com.apexpad.client.ui.SystemMonitorView
import com.apexpad.client.ui.ThemeMorphIconButton
import com.apexpad.client.ui.TrackpadTouchProcessor
import com.apexpad.client.ui.TrackpadView
import com.apexpad.client.ui.VectorIconType
import com.apexpad.client.ui.VectorIconView
import com.apexpad.client.ui.WindowMirrorView
import java.io.File
import kotlin.math.roundToInt

/**
 * ApexPad v2 MainActivity — Two-Tier Architecture:
 *  1. Upright Portrait Home Hub (only screen displaying live RTT/latency & connection controls)
 *  2. Distraction-Free Play Modes (PS5 DualSense, F1 Steering Wheel, 4-Orientation Trackpad)
 *     with NO latency HUD, dedicated Per-Mode Lock (`🔓`/`🔒`), Foreground Service keep-alive
 *     when minimized, automatic multi-path reconnect & VPN bypass recovery, and Volume-key triggers.
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var density: Float = 1f

    // Subsystems (transport lives in process-scoped ApexPadRuntime so minimizing NEVER disconnects!)
    private val transport: UdpTransportEngine get() = ApexPadRuntime.transport
    private lateinit var profileManager: ProfileManager
    private lateinit var activeProfile: ControllerProfile
    private lateinit var streamDeckManager: StreamDeckManager
    private lateinit var streamDeckConfig: StreamDeckConfig
    private lateinit var steeringEngine: SteeringSensorEngine
    private lateinit var haptics: HapticsController
    private lateinit var hapticTelemetry: HapticTelemetryEngine
    private val configSyncReassembler = ConfigSyncReassembler()
    private val session = ModeSessionController()

    // Two-tier Views
    private lateinit var rootContainer: FrameLayout
    private lateinit var homeHubView: HomeHubView
    private lateinit var playContainer: FrameLayout
    private lateinit var controllerCanvas: ControllerCanvasView
    private lateinit var f1TelemetryStrip: F1TelemetryStrip
    private lateinit var trackpadView: TrackpadView
    private lateinit var keyboardModeView: KeyboardModeView
    private lateinit var systemMonitorView: SystemMonitorView
    private lateinit var streamDeckView: StreamDeckView
    private lateinit var audioBroadcastView: AudioBroadcastView
    private lateinit var windowMirrorView: WindowMirrorView
    private lateinit var remoteMiniBar: RemoteControlPanel.MiniBarHandle
    private lateinit var playTopBar: LinearLayout
    private lateinit var editorOverlay: LayoutEditorOverlay
    private lateinit var alertPill: AlertPillView

    // Minimal Play-Mode Top Bar buttons (NO latency/RTT HUD here!)
    private lateinit var btnBackHome: Button
    private lateinit var btnEditLayout: Button
    private lateinit var btnProfile: Button
    private lateinit var btnSettings: Button
    private lateinit var btnGyroQuick: Button
    private lateinit var btnFlip180: Button
    private lateinit var btnTrackpadRotate90: Button
    private lateinit var btnTrackpadAutoRot: Button
    private lateinit var btnKeyboardSubMode: Button
    private lateinit var btnQuickMouseKeyboard: Button
    private lateinit var btnRemoteMiniToggle: Button
    private lateinit var btnKeyboardAdmin: Button
    private lateinit var btnMonitorRate: Button
    private lateinit var monitorEcoBtn: FrameLayout
    private lateinit var monitorEcoIcon: VectorIconView
    private lateinit var monitorThemeBtn: ThemeMorphIconButton
    private lateinit var btnDeckEdit: Button
    private lateinit var btnDeckGrid: Button
    private lateinit var btnAmoled: Button
    private lateinit var btnModeLock: Button

    // Dialog, remote, monitor, gyro-blending & hardware key state
    private var openDialogCount: Int = 0
    private var activeQrDialog: QrScannerDialog? = null
    private var activeRemoteDialog: RemoteControlPanel.RemoteDialogHandle? = null
    private var activeMiniGameDialog: AuthorityMiniGameDialog? = null
    private var pendingHostShareInternet: Boolean? = null
    private var remoteMiniBarVisible: Boolean = false
    private var monitorHighRate2Hz: Boolean = false
    private var volUpHeld: Boolean = false
    private var volDownHeld: Boolean = false
    private var lastKnownServerElevated: Boolean = false
    private var pendingSourceCaptureAfterPerm: Boolean = false
    private val ecoPeekRestoreRunnable = Runnable {
        applyMonitorEcoBrightness()
    }

    // Latest PS5 base touch state (blended additively with Shooter Gyro Aiming on sensor thread, zero GC!)
    @Volatile private var baseCtrlButtons: Int = 0
    @Volatile private var baseCtrlLx: Short = 0
    @Volatile private var baseCtrlLy: Short = 0
    @Volatile private var baseCtrlRx: Short = 0
    @Volatile private var baseCtrlRy: Short = 0
    @Volatile private var baseCtrlL2: Int = 0
    @Volatile private var baseCtrlR2: Int = 0

    // Home Hub status ticker (~4Hz, ONLY runs while Home Hub is visible!)
    private val homeStatusTicker = object : Runnable {
        override fun run() {
            if (session.activeScreen == ModeSessionController.ActiveScreen.HOME_HUB) {
                homeHubView.refreshLiveStatus()
                if (ApexPadRuntime.phase == ApexPadRuntime.ConnectionPhase.VPN_BLOCKED) {
                    alertPill.showAlert(
                        key = "vpn_blocked",
                        severity = AlertPillController.Severity.WARNING,
                        message = "VPN TUN is blocking LAN traffic",
                        cooldownMs = 30_000L,
                        autoDismissMs = 5_000L
                    )
                }
                mainHandler.postDelayed(this, HOME_STATUS_INTERVAL_MS)
            }
        }
    }

    // Lightweight ~2Hz watcher ONLY in Keyboard Mode to hide the conditional Admin button once elevated
    private val keyboardAdminTicker = object : Runnable {
        override fun run() {
            if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE &&
                session.activeMode == OperatingMode.KEYBOARD
            ) {
                updateKeyboardAdminButtonVisibility()
                mainHandler.postDelayed(this, KEYBOARD_ADMIN_CHECK_MS)
            }
        }
    }

    // Lightweight ~5Hz VU & participant refresh ONLY while Audio Broadcast page is open
    private val audioUiTicker = object : Runnable {
        override fun run() {
            if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE &&
                session.activeMode == OperatingMode.AUDIO_BROADCAST &&
                ::audioBroadcastView.isInitialized
            ) {
                audioBroadcastView.refreshFromRuntime()
                mainHandler.postDelayed(this, AUDIO_UI_REFRESH_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density

        configureWindowHardening()

        // 1. Load v2.4 Dark/Light preference & initialize process-wide VPN-resilient runtime
        ApexTheme.load(this)
        ApexPadRuntime.ensureInitialized(this)
        val prefs = getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
        session.setLandscapeFlipped180(prefs.getBoolean(KEY_FLIPPED_180, false))
        val savedResumeMode = OperatingMode.fromWireName(prefs.getString(ApexTheme.KEY_LAST_PLAY_MODE, null))

        // 2. Initialize local profile, Stream Deck, steering sensor, and haptics controllers
        profileManager = ProfileManager(File(filesDir, "profiles"))
        activeProfile = profileManager.getActiveProfile()
        streamDeckManager = StreamDeckManager(File(filesDir, "stream_deck.json"))
        streamDeckConfig = streamDeckManager.load()
        steeringEngine = SteeringSensorEngine(this)
        haptics = HapticsController(this)
        hapticTelemetry = HapticTelemetryEngine(this)

        steeringEngine.setFlipped180(session.isLandscapeFlipped180)
        session.trackpadAutoRotate = activeProfile.tuning.trackpadAutoRotate

        // 3. Build two-tier UI (Home Hub Portrait + Play Container)
        buildUiHierarchy()
        wireCallbacks()

        // 4. Apply profile, theme & Quick Resume, then open cleanly in Upright Portrait Home Hub!
        homeHubView.setQuickResumeMode(savedResumeMode)
        applyProfileToAllSubsystems(activeProfile)
        applyThemeToAllViews()
        showHomeHubScreen()

        // 5. Request Android 13+ notification permission once (optional, for keep-alive tray notification)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF_PERMISSION)
        }

        // 6. Auto-Reconnect to USB or last known Wi-Fi PC silently on launch (Part 1.4!)
        if (!transport.isConnected) {
            ApexPadRuntime.triggerMultiPathRecovery()
        }
    }

    override fun onResume() {
        super.onResume()
        ApexPadRuntime.setForegroundActive(true)
        // Immediately resume foreground high-frequency transmission after notifications / app switches!
        transport.setBackgroundKeepAlive(false)
        if (!controllerCanvas.isEditMode) {
            transport.setTransmitPaused(false)
        }
        ApexPadRuntime.samplePhoneBattery()
        applyOrientationForCurrentSession()

        // If connection stalled or dropped while briefly replying to a notification, recover immediately!
        if (!transport.isConnected || !transport.isWorkerAlive) {
            ApexPadRuntime.triggerMultiPathRecovery(silentBackground = true)
        }

        if (session.activeScreen == ModeSessionController.ActiveScreen.HOME_HUB) {
            transport.setMonitorSubscription(false, false)
            transport.setRacingModeActive(false)
            applyHomeBarInsets()
            mainHandler.removeCallbacks(homeStatusTicker)
            mainHandler.post(homeStatusTicker)
        } else {
            applyStickyImmersiveBars()
            transport.setMonitorSubscription(
                subscribed = (session.activeMode == OperatingMode.MONITOR),
                highRate2Hz = monitorHighRate2Hz
            )
            transport.setRacingModeActive(session.activeMode == OperatingMode.RACING)
            if (session.activeMode == OperatingMode.RACING && !controllerCanvas.isEditMode) {
                steeringEngine.setFlipped180(session.isLandscapeFlipped180)
                steeringEngine.start(enableRawImuForDsu = true, enableSteeringFusion = true)
            } else if (session.activeMode == OperatingMode.CONTROLLER && !controllerCanvas.isEditMode) {
                steeringEngine.setFlipped180(session.isLandscapeFlipped180)
                steeringEngine.start(enableRawImuForDsu = true, enableSteeringFusion = false)
            } else if (session.activeMode == OperatingMode.KEYBOARD) {
                updateKeyboardAdminButtonVisibility(force = true)
                mainHandler.removeCallbacks(keyboardAdminTicker)
                mainHandler.postDelayed(keyboardAdminTicker, KEYBOARD_ADMIN_CHECK_MS)
            } else if (session.activeMode == OperatingMode.MONITOR &&
                ::systemMonitorView.isInitialized && systemMonitorView.ecoStand.isEcoStandMode
            ) {
                requestLowestDisplayRefreshRate()
                applyMonitorEcoBrightness()
            } else if (session.activeMode == OperatingMode.AUDIO_BROADCAST) {
                mainHandler.removeCallbacks(audioUiTicker)
                mainHandler.post(audioUiTicker)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        ApexPadRuntime.setForegroundActive(false)
        mainHandler.removeCallbacks(homeStatusTicker)
        mainHandler.removeCallbacks(keyboardAdminTicker)
        mainHandler.removeCallbacks(audioUiTicker)
        mainHandler.removeCallbacks(ecoPeekRestoreRunnable)

        // Restore normal hardware refresh rate & brightness if Eco Stand was active
        if (::systemMonitorView.isInitialized && systemMonitorView.ecoStand.isEcoStandMode) {
            restoreNormalDisplayRefreshRate()
        }

        // Unsubscribe PC Monitor & Racing telemetry while backgrounded (0% PC sampling overhead!)
        transport.setMonitorSubscription(false, false)
        transport.setRacingModeActive(false)
        if (::f1TelemetryStrip.isInitialized) f1TelemetryStrip.clearTelemetry()
        if (::hapticTelemetry.isInitialized) hapticTelemetry.reset()
        if (::windowMirrorView.isInitialized && session.activeMode == OperatingMode.WINDOW_MIRROR) {
            windowMirrorView.stopLocalMirror(notifyPc = true)
        }

        // Safely close Camera2 if QR scanner dialog was active
        activeQrDialog?.pauseAndClose()
        activeQrDialog = null

        // Pause high-rate sensors, stop vibration, zero touches & Volume keys, send neutral frame!
        steeringEngine.stop()
        resetAllActiveInputsFailSafe()

        // Keep lightweight socket + 1Hz Heartbeat alive via Foreground Service when minimized (Part 1.1)!
        transport.setBackgroundKeepAlive(true)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(homeStatusTicker)
        mainHandler.removeCallbacks(keyboardAdminTicker)
        mainHandler.removeCallbacks(audioUiTicker)
        mainHandler.removeCallbacks(ecoPeekRestoreRunnable)
        transport.setMonitorSubscription(false, false)
        transport.setRacingModeActive(false)
        steeringEngine.stop()
        haptics.stopAll()
        // Detach activity-bound listeners; transport, audio & clipboard runtime persist in ApexPadRuntime
        transport.feedbackListener = null
        transport.remoteStateListener = null
        transport.systemTelemetryListener = null
        transport.systemSpecsListener = null
        transport.profileHintListener = null
        transport.macroAckListener = null
        transport.racingTelemetryListener = null
        transport.configSyncChunkListener = null
        transport.mirrorControlListener = null
        transport.mirrorFrameListener = null
        ApexPadRuntime.failoverNoticeListener = null
        ApexPadRuntime.pairingUiListener = null
        ApexPadRuntime.audioAlertListener = null
        ApexPadRuntime.systemStateUiListener = null
        ApexPadRuntime.rosterUiListener = null
        ApexPadRuntime.miniGameUiListener = null
        ApexPadRuntime.audioEngine.onStateChanged = null
        ApexPadRuntime.audioHost.onSnapshotChanged = null
        ApexPadRuntime.clipboardSync?.listener = null
        if (::windowMirrorView.isInitialized) windowMirrorView.stopLocalMirror(notifyPc = true)
        activeRemoteDialog?.dismiss()
        activeRemoteDialog = null
        activeMiniGameDialog?.dismiss()
        activeMiniGameDialog = null
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // Returning from a heads-up notification or quick-reply shade must NEVER stay paused!
            transport.setBackgroundKeepAlive(false)
            if (::controllerCanvas.isInitialized && !controllerCanvas.isEditMode) {
                transport.setTransmitPaused(false)
            }
            if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE) {
                applyStickyImmersiveBars()
            }
        } else {
            resetAllActiveInputsFailSafe(hideIme = false)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE) {
            // Mode Lock strictly blocks accidental System Back exit!
            if (session.shouldConsumeSystemBack()) {
                return
            }
            if (controllerCanvas.isEditMode) {
                profileManager.saveProfile(activeProfile)
                exitEditMode()
                return
            }
            if (session.tryExitToHome()) {
                showHomeHubScreen()
                return
            }
        }
        // In Home Hub, minimize cleanly to background while keeping connection alive
        moveTaskToBack(true)
    }

    /**
     * Physical Volume-key interception (active ONLY in Play Mode when volumeKeysEnabled == true).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (!isVolumeInterceptionEligible()) {
                return super.dispatchKeyEvent(event)
            }
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount > 0) return true
                    if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpHeld = true else volDownHeld = true
                    pushHardwareVolumeMask()
                    return true
                }
                KeyEvent.ACTION_UP -> {
                    if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpHeld = false else volDownHeld = false
                    pushHardwareVolumeMask()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                openQrScannerDialog()
            } else {
                Toast.makeText(
                    this,
                    "Camera permission denied — use Scan Wi-Fi PCs or Manual IP.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pendingSourceCaptureAfterPerm) {
                    pendingSourceCaptureAfterPerm = false
                    launchMediaProjectionPrompt()
                }
            } else {
                pendingSourceCaptureAfterPerm = false
                ApexPadRuntime.audioEngine.declineSourceRequest()
                alertPill.showAlert(
                    key = "audio_perm_denied",
                    severity = AlertPillController.Severity.WARNING,
                    message = "Audio capture permission denied",
                    cooldownMs = 1_000L,
                    autoDismissMs = 3_500L
                )
            }
        } else if (requestCode == REQ_NEARBY_WIFI_PERMISSION) {
            val wantShare = pendingHostShareInternet
            pendingHostShareInternet = null
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && wantShare != null) {
                launchStandaloneRoomHost(wantShare)
            } else {
                alertPill.showAlert(
                    key = "local_hs_perm",
                    severity = AlertPillController.Severity.WARNING,
                    message = "Nearby Wi-Fi permission needed for Local-Only Room",
                    cooldownMs = 1_000L,
                    autoDismissMs = 4_000L
                )
            }
        } else if (requestCode == REQ_BT_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                openBluetoothDirectDialog()
            } else {
                alertPill.showAlert(
                    key = "bt_perm_denied",
                    severity = AlertPillController.Severity.WARNING,
                    message = "Bluetooth permission required for Serverless BT HID mode",
                    cooldownMs = 1_000L,
                    autoDismissMs = 4_000L
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbAccessoryIntentIfPresent(intent)
    }

    private fun handleUsbAccessoryIntentIfPresent(intent: Intent?) {
        if (intent?.action != android.hardware.usb.UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        @Suppress("DEPRECATION")
        val acc: android.hardware.usb.UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_ACCESSORY, android.hardware.usb.UsbAccessory::class.java)
        } else {
            intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_ACCESSORY)
        }
        if (acc != null && com.apexpad.client.network.UsbAccessoryEngine.matchesSfrAccessory(acc)) {
            val framer = com.apexpad.client.network.TcpStreamFramer()
            val consumer = object : com.apexpad.client.network.TcpStreamFramer.FrameConsumer {
                override fun onHapticFrame(haptic: Protocol.HapticFeedback) {}
                override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {}
            }
            ApexPadRuntime.usbAccessory?.openAttachedAccessoryIfPermitted(acc, framer, consumer)
        }
    }

    // ---- Window, Cutout & Orientation Policy (Part 4.1) ----

    private fun configureWindowHardening() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun applyHomeBarInsets() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.statusBars())
        controller.isAppearanceLightStatusBars = ApexTheme.isLightTheme
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    private fun applyStickyImmersiveBars() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun applyOrientationForCurrentSession() {
        val desired = session.resolveRequestedOrientation()
        if (requestedOrientation != desired) {
            requestedOrientation = desired
        }
    }

    @Suppress("DEPRECATION")
    private fun currentDisplayTrackpadOrientation(): ModeSessionController.TrackpadOrientation {
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            windowManager.defaultDisplay.rotation
        }
        return when (rot) {
            Surface.ROTATION_90 -> ModeSessionController.TrackpadOrientation.LANDSCAPE_90
            Surface.ROTATION_180 -> ModeSessionController.TrackpadOrientation.REVERSE_PORTRAIT_180
            Surface.ROTATION_270 -> ModeSessionController.TrackpadOrientation.REVERSE_LANDSCAPE_270
            else -> ModeSessionController.TrackpadOrientation.PORTRAIT_0
        }
    }

    // ---- Two-Tier Screen Transitions ----

    private fun showHomeHubScreen() {
        mainHandler.removeCallbacks(keyboardAdminTicker)
        mainHandler.removeCallbacks(audioUiTicker)
        exitEcoStandMode(restoreUi = false)
        if (controllerCanvas.isEditMode) {
            profileManager.saveProfile(activeProfile)
            exitEditMode()
        }
        if (::streamDeckView.isInitialized) {
            streamDeckView.isEditMode = false
        }
        if (::windowMirrorView.isInitialized) {
            windowMirrorView.stopLocalMirror(notifyPc = true)
        }
        steeringEngine.stop()
        resetAllActiveInputsFailSafe()
        transport.setControllerModeActive(false)
        transport.setMonitorSubscription(false, false)
        transport.setRacingModeActive(false)
        if (::f1TelemetryStrip.isInitialized) f1TelemetryStrip.clearTelemetry()
        if (::hapticTelemetry.isInitialized) hapticTelemetry.reset()
        if (::windowMirrorView.isInitialized && session.activeMode == OperatingMode.WINDOW_MIRROR) {
            windowMirrorView.stopLocalMirror(notifyPc = true)
        }

        homeHubView.visibility = View.VISIBLE
        playContainer.visibility = View.GONE
        positionAlertPill(inPlayMode = false)

        applyOrientationForCurrentSession() // Returns cleanly to Upright Portrait!
        applyHomeBarInsets()

        homeHubView.setActiveProfileName(activeProfile.name)
        homeHubView.refreshLiveStatus()
        mainHandler.removeCallbacks(homeStatusTicker)
        mainHandler.post(homeStatusTicker)
    }

    private fun enterPlayModeScreen(mode: OperatingMode) {
        mainHandler.removeCallbacks(homeStatusTicker)
        mainHandler.removeCallbacks(keyboardAdminTicker)
        mainHandler.removeCallbacks(audioUiTicker)
        exitEcoStandMode(restoreUi = false)
        resetAllActiveInputsFailSafe()

        // Persist last used mode for Home Hub's Quick Resume pill
        getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(ApexTheme.KEY_LAST_PLAY_MODE, mode.wireName)
            .apply()
        homeHubView.setQuickResumeMode(mode)

        session.enterPlayMode(mode)
        homeHubView.visibility = View.GONE
        SoftTactileUi.animateModeEnter(playContainer)
        positionAlertPill(inPlayMode = true)

        val isController = (mode == OperatingMode.CONTROLLER)
        val isRacing = (mode == OperatingMode.RACING)
        val isPadOrRacing = (isController || isRacing)
        val isTrackpad = (mode == OperatingMode.TRACKPAD)
        val isKeyboard = (mode == OperatingMode.KEYBOARD)
        val isMonitor = (mode == OperatingMode.MONITOR)
        val isStreamDeck = (mode == OperatingMode.STREAM_DECK)
        val isAudio = (mode == OperatingMode.AUDIO_BROADCAST)
        val isMirror = (mode == OperatingMode.WINDOW_MIRROR)
        val isFourOrient = (isTrackpad || isKeyboard || isStreamDeck || isMirror)
        val isMouseOrKeyboard = (isTrackpad || isKeyboard)

        controllerCanvas.visibility = if (isPadOrRacing) View.VISIBLE else View.GONE
        trackpadView.visibility = if (isTrackpad) View.VISIBLE else View.GONE
        keyboardModeView.visibility = if (isKeyboard) View.VISIBLE else View.GONE
        systemMonitorView.visibility = if (isMonitor) View.VISIBLE else View.GONE
        streamDeckView.visibility = if (isStreamDeck) View.VISIBLE else View.GONE
        audioBroadcastView.visibility = if (isAudio) View.VISIBLE else View.GONE
        windowMirrorView.visibility = if (isMirror) View.VISIBLE else View.GONE
        if (!isMirror && ::windowMirrorView.isInitialized) {
            windowMirrorView.stopLocalMirror(notifyPc = true)
        }

        // Mode-specific minimal top bar tools (STRICTLY NO latency HUD!)
        btnEditLayout.visibility = if (isPadOrRacing) View.VISIBLE else View.GONE
        btnProfile.visibility = if (isPadOrRacing) View.VISIBLE else View.GONE
        btnSettings.visibility = if (isPadOrRacing || isTrackpad || isMonitor) View.VISIBLE else View.GONE
        btnGyroQuick.visibility = if (isController) View.VISIBLE else View.GONE
        btnFlip180.visibility = if (isPadOrRacing || isMonitor) View.VISIBLE else View.GONE
        btnTrackpadRotate90.visibility = if (isFourOrient) View.VISIBLE else View.GONE
        btnTrackpadAutoRot.visibility = if (isFourOrient) View.VISIBLE else View.GONE
        btnKeyboardSubMode.visibility = if (isKeyboard) View.VISIBLE else View.GONE
        btnQuickMouseKeyboard.visibility = if (isMouseOrKeyboard) View.VISIBLE else View.GONE
        btnRemoteMiniToggle.visibility = if (isMouseOrKeyboard) View.VISIBLE else View.GONE
        btnMonitorRate.visibility = if (isMonitor) View.VISIBLE else View.GONE
        monitorEcoBtn.visibility = if (isMonitor) View.VISIBLE else View.GONE
        monitorThemeBtn.visibility = if (isMonitor) View.VISIBLE else View.GONE
        btnDeckEdit.visibility = if (isStreamDeck) View.VISIBLE else View.GONE
        btnDeckGrid.visibility = if (isStreamDeck) View.VISIBLE else View.GONE
        btnAmoled.visibility = if (isMonitor || isAudio || isMirror) View.GONE else View.VISIBLE
        btnQuickMouseKeyboard.text = if (isKeyboard) "Mouse ⇄" else "Keyb ⇄"

        if (!isMouseOrKeyboard) {
            setRemoteMiniBarVisible(false)
        } else {
            setRemoteMiniBarVisible(remoteMiniBarVisible)
        }

        transport.setControllerModeActive(isPadOrRacing)
        transport.setMonitorSubscription(subscribed = isMonitor, highRate2Hz = monitorHighRate2Hz)
        transport.setRacingModeActive(isRacing)
        if (::f1TelemetryStrip.isInitialized) {
            f1TelemetryStrip.setHudEnabled(isRacing && activeProfile.tuning.f1TelemetryHudEnabled)
            if (!isRacing) f1TelemetryStrip.clearTelemetry()
        }
        if (!isRacing && ::hapticTelemetry.isInitialized) {
            hapticTelemetry.reset()
        }

        if (isPadOrRacing) {
            controllerCanvas.setOperatingMode(mode)
            btnKeyboardAdmin.visibility = View.GONE
            if (isController) updateGyroQuickButtonLabel()
        } else if (isMonitor) {
            // ALWAYS enter Mode A (Full Visual Light/Dark + Normal Brightness + Normal Hz) by default!
            btnKeyboardAdmin.visibility = View.GONE
            systemMonitorView.ecoStand.dimBrightnessFloor = activeProfile.tuning.ecoStandDimBrightness
            systemMonitorView.setEcoStandActive(false)
            systemMonitorView.resetHistory()
            updateMonitorRateButtonLabel()
            updateMonitorEcoIconStyle()
        } else if (isStreamDeck) {
            btnKeyboardAdmin.visibility = View.GONE
            streamDeckView.isEditMode = false
            styleToggleButton(btnDeckEdit, false, ApexTheme.current.alertAmber)
            streamDeckView.setConfig(streamDeckConfig)
            streamDeckView.updateLiveSystemState(ApexPadRuntime.latestSystemState)
            updateTrackpadRotateButtonLabels()
        } else if (isAudio) {
            btnKeyboardAdmin.visibility = View.GONE
            audioBroadcastView.refreshFromRuntime()
            mainHandler.post(audioUiTicker)
        } else if (isMirror) {
            btnKeyboardAdmin.visibility = View.GONE
            updateTrackpadRotateButtonLabels()
            val capErr = transport.checkFeatureSupported(Protocol.CAP_WINDOW_MIRROR, "Window Mirror")
            if (capErr != null) {
                alertPill.showAlert("cap_mirror", AlertPillController.Severity.WARNING, capErr, 2_000L, 5_000L)
            } else {
                windowMirrorView.onEnterMirrorMode()
            }
        } else {
            updateTrackpadRotateButtonLabels()
            if (isKeyboard) {
                val orient = session.trackpadOrientation
                val isLand = (orient == ModeSessionController.TrackpadOrientation.LANDSCAPE_90 ||
                    orient == ModeSessionController.TrackpadOrientation.REVERSE_LANDSCAPE_270)
                keyboardModeView.onEnterKeyboardMode(isLandscape = isLand)
                updateKeyboardSubModeButtonLabel()
                updateKeyboardAdminButtonVisibility(force = true)
                ApexPadRuntime.clipboardSync?.let { cs ->
                    if (cs.latestPcText.isNotEmpty()) {
                        keyboardModeView.showPcClipboardBanner(cs.latestPcText, cs.latestPcUrl)
                    }
                }
                mainHandler.postDelayed(keyboardAdminTicker, KEYBOARD_ADMIN_CHECK_MS)
                // Auto-request on-demand Admin elevation if PC server is currently standard (zero spam on PC side)
                if (transport.isConnected && !transport.isServerElevated) {
                    transport.sendRequestAdminElevation(manual = false)
                }
            } else {
                btnKeyboardAdmin.visibility = View.GONE
            }
        }

        applyOrientationForCurrentSession()
        applyStickyImmersiveBars()
        if (isMonitor) {
            // Mode A uses normal user brightness and themed top bar
            window.attributes = window.attributes.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
            restylePlayTopBar()
        } else {
            applyAmoledDimMode(activeProfile.tuning.amoledDimMode)
        }
        updateModeLockUi()

        if (mode == OperatingMode.RACING) {
            steeringEngine.setFlipped180(session.isLandscapeFlipped180)
            steeringEngine.start(enableRawImuForDsu = true, enableSteeringFusion = true)
            steeringEngine.recenter()
            if (!steeringEngine.hasGameRotationSensor) {
                alertPill.showAlert(
                    key = "no_rot_sensor",
                    severity = AlertPillController.Severity.WARNING,
                    message = "No rotation sensor found for steering",
                    cooldownMs = 15_000L
                )
            }
        } else if (mode == OperatingMode.CONTROLLER) {
            // Single shared HandlerThread streams 6-axis IMU for DSU + Shooter Gyro Aiming (zero dup listeners!)
            steeringEngine.setFlipped180(session.isLandscapeFlipped180)
            steeringEngine.start(enableRawImuForDsu = true, enableSteeringFusion = false)
        } else {
            // Monitor, Trackpad, Keyboard, Stream Deck -> complete motion sensor shutdown!
            steeringEngine.stop()
        }
    }

    private fun updateMonitorRateButtonLabel() {
        btnMonitorRate.text = if (monitorHighRate2Hz) "2 Hz" else "1 Hz"
        styleToggleButton(btnMonitorRate, monitorHighRate2Hz, ApexTheme.current.accent)
    }

    // ---- Dual-Presentation Monitor Mode A <-> Mode B Eco Desk Stand Engine (v2.4 Part 4) ----

    private fun toggleEcoStandMode() {
        if (session.activeMode != OperatingMode.MONITOR) return
        if (systemMonitorView.ecoStand.isEcoStandMode) {
            exitEcoStandMode(restoreUi = true)
        } else {
            enterEcoStandMode()
        }
    }

    private fun enterEcoStandMode() {
        if (!::systemMonitorView.isInitialized) return
        val eco = systemMonitorView.ecoStand
        eco.dimBrightnessFloor = activeProfile.tuning.ecoStandDimBrightness
        systemMonitorView.setEcoStandActive(true)
        steeringEngine.stop()

        // Strict 1 Hz telemetry rate (zero extra network/CPU wakeups!)
        monitorHighRate2Hz = false
        transport.setMonitorSubscription(subscribed = true, highRate2Hz = false)

        // Lock-as-Desk-Stand: allow display above lock screen on API 27+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        }

        // Request lowest supported hardware refresh rate (30Hz/48Hz/60Hz on IPS LCDs like Poco X3 GT!)
        requestLowestDisplayRefreshRate()
        applyMonitorEcoBrightness()

        btnMonitorRate.visibility = View.GONE
        monitorThemeBtn.visibility = View.GONE
        btnSettings.visibility = View.GONE
        updateMonitorEcoIconStyle()
        restylePlayTopBar()
        alertPill.showAlert(
            key = "eco_stand_on",
            severity = AlertPillController.Severity.INFO,
            message = "Eco Stand active • 1 Hz • Double-tap to peek",
            cooldownMs = 1_000L,
            autoDismissMs = 3_200L
        )
    }

    private fun exitEcoStandMode(restoreUi: Boolean) {
        mainHandler.removeCallbacks(ecoPeekRestoreRunnable)
        if (::systemMonitorView.isInitialized && systemMonitorView.ecoStand.isEcoStandMode) {
            systemMonitorView.setEcoStandActive(false)
            restoreNormalDisplayRefreshRate()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(false)
            }
        }
        if (restoreUi && session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE &&
            session.activeMode == OperatingMode.MONITOR
        ) {
            window.attributes = window.attributes.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
            btnMonitorRate.visibility = View.VISIBLE
            monitorThemeBtn.visibility = View.VISIBLE
            btnSettings.visibility = View.VISIBLE
            updateMonitorRateButtonLabel()
            updateMonitorEcoIconStyle()
            restylePlayTopBar()
        }
    }

    private fun applyMonitorEcoBrightness() {
        if (!::systemMonitorView.isInitialized || !systemMonitorView.ecoStand.isEcoStandMode) return
        val b = systemMonitorView.ecoStand.effectiveWindowBrightness(System.nanoTime() / 1_000_000L)
        window.attributes = window.attributes.apply {
            screenBrightness = if (b < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else b
        }
    }

    @Suppress("DEPRECATION")
    private fun requestLowestDisplayRefreshRate() {
        try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay
            val cur = disp?.mode ?: return
            val modes = disp.supportedModes ?: return
            val ws = IntArray(modes.size) { modes[it].physicalWidth }
            val hs = IntArray(modes.size) { modes[it].physicalHeight }
            val hz = FloatArray(modes.size) { modes[it].refreshRate }
            val idx = EcoStandController.selectLowestRefreshModeIndex(ws, hs, hz, cur.physicalWidth, cur.physicalHeight)
            if (idx in modes.indices) {
                window.attributes = window.attributes.apply {
                    preferredDisplayModeId = modes[idx].modeId
                    preferredRefreshRate = modes[idx].refreshRate
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun restoreNormalDisplayRefreshRate() {
        try {
            window.attributes = window.attributes.apply {
                preferredDisplayModeId = 0
                preferredRefreshRate = 0f
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateMonitorEcoIconStyle() {
        val ecoActive = ::systemMonitorView.isInitialized && systemMonitorView.ecoStand.isEcoStandMode
        val pal = ApexTheme.current
        monitorEcoBtn.background = GradientDrawable().apply {
            setColor(if (ecoActive) pal.accent else pal.cardSub)
            setStroke(dp(1), if (ecoActive) pal.accentGlow else pal.border)
            cornerRadius = dp(7).toFloat()
        }
        monitorEcoIcon.iconColor = if (ecoActive) pal.onAccent else pal.textPrimary
    }

    private fun positionAlertPill(inPlayMode: Boolean) {
        if (!::alertPill.isInitialized) return
        val lp = alertPill.layoutParams as? FrameLayout.LayoutParams ?: return
        val top = if (inPlayMode) dp(TOP_BAR_HEIGHT_DP + 8) else dp(14)
        if (lp.topMargin != top) {
            lp.topMargin = top
            alertPill.layoutParams = lp
        }
    }

    private fun applyThemeToAllViews() {
        val pal = ApexTheme.current
        rootContainer.setBackgroundColor(pal.bg)
        if (::homeHubView.isInitialized) homeHubView.applyTheme()
        if (::alertPill.isInitialized) alertPill.applyTheme()
        if (::controllerCanvas.isInitialized) controllerCanvas.applyTheme()
        if (::f1TelemetryStrip.isInitialized) f1TelemetryStrip.applyTheme()
        if (::trackpadView.isInitialized) trackpadView.applyTheme()
        if (::keyboardModeView.isInitialized) keyboardModeView.applyTheme()
        if (::systemMonitorView.isInitialized) systemMonitorView.applyTheme()
        if (::streamDeckView.isInitialized) streamDeckView.applyTheme()
        if (::audioBroadcastView.isInitialized) audioBroadcastView.applyTheme()
        if (::windowMirrorView.isInitialized) windowMirrorView.applyTheme()
        if (::monitorThemeBtn.isInitialized) monitorThemeBtn.syncWithThemeImmediate()
        if (::playTopBar.isInitialized) restylePlayTopBar()
        if (session.activeScreen == ModeSessionController.ActiveScreen.HOME_HUB) {
            applyHomeBarInsets()
        }
    }

    private fun restylePlayTopBar() {
        val pal = ApexTheme.current
        val isEcoMonitor = (session.activeMode == OperatingMode.MONITOR &&
            ::systemMonitorView.isInitialized && systemMonitorView.ecoStand.isEcoStandMode)
        val isDim = isEcoMonitor || (session.activeMode != OperatingMode.MONITOR && activeProfile.tuning.amoledDimMode)
        playTopBar.setBackgroundColor(
            if (isDim) Color.argb(235, 0, 0, 0)
            else Color.argb(232, Color.red(pal.bg), Color.green(pal.bg), Color.blue(pal.bg))
        )
        val neutralButtons = arrayOf(
            btnBackHome, btnProfile, btnSettings, btnFlip180,
            btnTrackpadRotate90, btnKeyboardSubMode, btnQuickMouseKeyboard, btnDeckGrid
        )
        for (b in neutralButtons) {
            styleToggleButton(b, false, pal.accent)
        }
        styleToggleButton(btnEditLayout, ::controllerCanvas.isInitialized && controllerCanvas.isEditMode, pal.accent)
        styleToggleButton(btnGyroQuick, activeProfile.tuning.gyroAimMode != GyroAimMode.OFF, pal.accent)
        styleToggleButton(btnTrackpadAutoRot, session.trackpadAutoRotate, pal.accent)
        styleToggleButton(btnRemoteMiniToggle, remoteMiniBarVisible, pal.accent)
        styleToggleButton(btnKeyboardAdmin, true, pal.alertAmber)
        styleToggleButton(btnMonitorRate, monitorHighRate2Hz, pal.accent)
        styleToggleButton(btnDeckEdit, ::streamDeckView.isInitialized && streamDeckView.isEditMode, pal.alertAmber)
        styleToggleButton(btnAmoled, activeProfile.tuning.amoledDimMode, pal.accent)
        styleToggleButton(btnModeLock, session.isModeLocked, pal.alertAmber)
        updateMonitorEcoIconStyle()
    }

    private fun updateGyroQuickButtonLabel() {
        val m = activeProfile.tuning.gyroAimMode
        btnGyroQuick.text = "Gyro: ${m.shortLabel}"
        styleToggleButton(btnGyroQuick, m != GyroAimMode.OFF, ApexTheme.current.accent)
    }

    private fun setRemoteMiniBarVisible(visible: Boolean) {
        val show = visible && session.isMouseOrKeyboardMode()
        remoteMiniBarVisible = show
        remoteMiniBar.view.visibility = if (show) View.VISIBLE else View.GONE
        styleToggleButton(btnRemoteMiniToggle, show, ApexTheme.current.accent)
        val topOffset = dp(TOP_BAR_HEIGHT_DP) + (if (show) dp(REMOTE_MINI_BAR_HEIGHT_DP) else 0)
        (keyboardModeView.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.topMargin != topOffset) {
                lp.topMargin = topOffset
                keyboardModeView.layoutParams = lp
            }
        }
        trackpadView.configure(
            sensitivity = activeProfile.tuning.trackpadSensitivity,
            showClickZones = activeProfile.tuning.trackpadShowClickZones,
            amoledDimMode = activeProfile.tuning.amoledDimMode,
            topBarInsetPx = topOffset.toFloat(),
            multiFingerGesturesEnabled = activeProfile.tuning.trackpadMultiFingerGestures,
            threeFingerTapIsSearch = activeProfile.tuning.trackpadThreeFingerTapSearch
        )
        if (show) {
            remoteMiniBar.updateMicState(transport.isPcMicMuted, transport.isPcMicStateValid)
            transport.enqueueRemoteAction(Protocol.REMOTE_QUERY_MIC_STATE)
        }
    }

    private fun updateKeyboardSubModeButtonLabel() {
        btnKeyboardSubMode.text = if (keyboardModeView.activeSubMode == KeyboardModeView.SubMode.IME_TYPING) {
            "PC Deck"
        } else {
            "IME Typing"
        }
    }

    private fun updateKeyboardAdminButtonVisibility(force: Boolean = false) {
        val elevated = transport.isServerElevated
        if (force || elevated != lastKnownServerElevated) {
            lastKnownServerElevated = elevated
            btnKeyboardAdmin.visibility = if (!elevated && session.activeMode == OperatingMode.KEYBOARD) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
    }

    // ---- Per-Mode Lock (Part 1.3) ----

    private fun toggleModeLock() {
        // When locking a 4-orientation mode (Trackpad/Keyboard) while Auto-Rotate is ON, freeze current orientation!
        if (!session.isModeLocked && session.isFourOrientationMode() && session.trackpadAutoRotate) {
            session.freezeTrackpadOrientation(currentDisplayTrackpadOrientation())
        }
        val locked = session.toggleModeLock()
        haptics.playButtonClick(btnModeLock)
        if (locked && controllerCanvas.isEditMode) {
            profileManager.saveProfile(activeProfile)
            exitEditMode()
        }
        applyOrientationForCurrentSession()
        updateModeLockUi()
    }

    private fun updateModeLockUi() {
        val locked = session.isModeLocked
        btnModeLock.text = if (locked) "Locked" else "Lock"
        styleToggleButton(btnModeLock, locked, ApexTheme.current.alertAmber)

        val protectedViews = arrayOf<View>(
            btnBackHome, btnEditLayout, btnProfile, btnSettings, btnGyroQuick,
            btnFlip180, btnTrackpadRotate90, btnTrackpadAutoRot,
            btnKeyboardSubMode, btnQuickMouseKeyboard, btnRemoteMiniToggle,
            btnKeyboardAdmin, btnMonitorRate, monitorEcoBtn, monitorThemeBtn,
            btnDeckEdit, btnDeckGrid, btnAmoled
        )
        for (v in protectedViews) {
            v.isEnabled = !locked
            v.alpha = if (locked) 0.28f else 1.0f
        }
        if (::systemMonitorView.isInitialized) {
            systemMonitorView.ecoStand.setStandTouchLocked(locked)
        }
        if (locked && ::streamDeckView.isInitialized && streamDeckView.isEditMode) {
            streamDeckView.isEditMode = false
            styleToggleButton(btnDeckEdit, false, ApexTheme.current.alertAmber)
        }
    }

    private fun updateTrackpadRotateButtonLabels() {
        btnTrackpadRotate90.text = "Rot ${session.trackpadOrientation.degrees}°"
        styleToggleButton(btnTrackpadAutoRot, session.trackpadAutoRotate, ApexTheme.current.accent)
    }

    // ---- Ergonomics Helpers ----

    private fun toggleLandscapeFlip180() {
        if (!session.toggleLandscapeFlip180()) return
        val flipped = session.isLandscapeFlipped180
        getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FLIPPED_180, flipped)
            .apply()

        applyOrientationForCurrentSession()
        steeringEngine.setFlipped180(flipped)
        Toast.makeText(
            this,
            if (flipped) "Flipped 180° — Steering recentered" else "Standard Landscape — Steering recentered",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun applyAmoledDimMode(enabled: Boolean) {
        controllerCanvas.setAmoledDimMode(enabled)
        trackpadView.configure(
            sensitivity = activeProfile.tuning.trackpadSensitivity,
            showClickZones = activeProfile.tuning.trackpadShowClickZones,
            amoledDimMode = enabled,
            topBarInsetPx = dp(TOP_BAR_HEIGHT_DP).toFloat(),
            multiFingerGesturesEnabled = activeProfile.tuning.trackpadMultiFingerGestures,
            threeFingerTapIsSearch = activeProfile.tuning.trackpadThreeFingerTapSearch
        )
        if (::keyboardModeView.isInitialized) {
            keyboardModeView.setAmoledDimMode(enabled)
        }
        if (::streamDeckView.isInitialized) {
            streamDeckView.setAmoledDimMode(enabled)
        }
        if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE &&
            session.activeMode != OperatingMode.MONITOR
        ) {
            window.attributes = window.attributes.apply {
                screenBrightness = if (enabled) 0.12f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
        restylePlayTopBar()
    }

    private fun isVolumeInterceptionEligible(): Boolean {
        return session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE &&
            (session.activeMode == OperatingMode.CONTROLLER || session.activeMode == OperatingMode.RACING) &&
            activeProfile.tuning.volumeKeysEnabled &&
            !controllerCanvas.isEditMode &&
            openDialogCount == 0
    }

    private fun pushHardwareVolumeMask() {
        var mask = 0
        if (volUpHeld) mask = mask or activeProfile.tuning.volumeUpButtonMask
        if (volDownHeld) mask = mask or activeProfile.tuning.volumeDownButtonMask
        controllerCanvas.setExternalHardwareButtonsMask(mask)
    }

    private fun resetAllActiveInputsFailSafe(hideIme: Boolean = true) {
        volUpHeld = false
        volDownHeld = false
        baseCtrlButtons = 0
        baseCtrlLx = 0
        baseCtrlLy = 0
        baseCtrlRx = 0
        baseCtrlRy = 0
        baseCtrlL2 = 0
        baseCtrlR2 = 0
        if (::steeringEngine.isInitialized) {
            steeringEngine.updateControllerTriggerState(0, 0)
            steeringEngine.gyroAim.reset()
        }
        if (::controllerCanvas.isInitialized) controllerCanvas.clearAllInputsAndReset()
        if (::trackpadView.isInitialized) trackpadView.clearAllTouches()
        if (::keyboardModeView.isInitialized) {
            if (hideIme) keyboardModeView.releaseAllAndHideIme()
            else keyboardModeView.releaseHeldKeysOnly()
        }
        if (::haptics.isInitialized) haptics.stopAll()
        transport.sendNeutralImmediate()
    }

    // ---- UI Construction ----

    private fun buildUiHierarchy() {
        rootContainer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        // Tier 1: Upright Portrait Home Hub
        homeHubView = HomeHubView(this, homeHubCallbacks).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootContainer.addView(homeHubView)

        // Tier 2: Distraction-Free Play Container (NO latency HUD!)
        playContainer = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topInsetPx = dp(TOP_BAR_HEIGHT_DP).toFloat()

        controllerCanvas = ControllerCanvasView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setTopBarInsetPx(topInsetPx)
        }
        playContainer.addView(controllerCanvas)

        // v2.5 Part 2: Minimalist F1/Forza Live Telemetry Strip (visible ONLY in Racing Mode when game streams!)
        f1TelemetryStrip = F1TelemetryStrip(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(320),
                dp(F1_TELEMETRY_STRIP_HEIGHT_DP),
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(TOP_BAR_HEIGHT_DP + 4)
            }
        }
        playContainer.addView(f1TelemetryStrip)

        trackpadView = TrackpadView(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        playContainer.addView(trackpadView)

        keyboardModeView = KeyboardModeView(this, keyboardModeCallbacks).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                topMargin = dp(TOP_BAR_HEIGHT_DP)
            }
        }
        playContainer.addView(keyboardModeView)

        systemMonitorView = SystemMonitorView(this).apply {
            visibility = View.GONE
            setTopBarInsetPx(topInsetPx)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        playContainer.addView(systemMonitorView)

        streamDeckView = StreamDeckView(this, streamDeckCallbacks).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                topMargin = dp(TOP_BAR_HEIGHT_DP)
            }
        }
        playContainer.addView(streamDeckView)

        audioBroadcastView = AudioBroadcastView(this, audioBroadcastCallbacks).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                topMargin = dp(TOP_BAR_HEIGHT_DP)
            }
        }
        playContainer.addView(audioBroadcastView)

        windowMirrorView = WindowMirrorView(this, windowMirrorCallbacks).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                topMargin = dp(TOP_BAR_HEIGHT_DP)
            }
        }
        playContainer.addView(windowMirrorView)

        remoteMiniBar = RemoteControlPanel.createMiniBar(this) { actionId ->
            transport.enqueueRemoteAction(actionId)
        }
        remoteMiniBar.view.visibility = View.GONE
        remoteMiniBar.view.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(REMOTE_MINI_BAR_HEIGHT_DP),
            Gravity.TOP
        ).apply {
            topMargin = dp(TOP_BAR_HEIGHT_DP)
        }
        playContainer.addView(remoteMiniBar.view)

        // Minimal Play Top Bar: Back to Home + Mode-Specific Tools + Dedicated Lock Toggle (NO RTT HUD!)
        playTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(Color.argb(215, 11, 15, 20))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(TOP_BAR_HEIGHT_DP),
                Gravity.TOP
            )
        }

        val leftScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val leftStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        btnBackHome = makeTopBarButton("← Home") {
            if (session.tryExitToHome()) showHomeHubScreen()
        }
        btnEditLayout = makeTopBarButton("Edit") {
            if (session.canOpenProtectedControl()) toggleEditMode()
        }
        btnProfile = makeTopBarButton("Profile") {
            if (session.canOpenProtectedControl()) openProfileDialog()
        }
        btnSettings = makeTopBarButton("Settings") {
            if (session.canOpenProtectedControl()) openSettingsDialog()
        }
        btnGyroQuick = makeTopBarButton("Gyro: Off") {
            if (session.canOpenProtectedControl()) {
                val next = GyroAimMode.nextQuickMode(activeProfile.tuning.gyroAimMode)
                activeProfile.tuning.gyroAimMode = next
                steeringEngine.gyroAim.mode = next
                profileManager.saveProfile(activeProfile)
                updateGyroQuickButtonLabel()
                alertPill.showAlert("gyro_mode", AlertPillController.Severity.INFO, "Gyro Aim: ${next.displayName}", 400L, 2_000L)
            }
        }.apply { visibility = View.GONE }
        btnFlip180 = makeTopBarButton("180°") {
            if (session.canOpenProtectedControl()) toggleLandscapeFlip180()
        }
        btnTrackpadRotate90 = makeTopBarButton("Rot 0°") {
            if (session.rotateTrackpad90()) {
                activeProfile.tuning.trackpadAutoRotate = false
                updateTrackpadRotateButtonLabels()
                applyOrientationForCurrentSession()
            }
        }
        btnTrackpadAutoRot = makeTopBarButton("Auto-Rot") {
            if (session.canOpenProtectedControl()) {
                session.trackpadAutoRotate = !session.trackpadAutoRotate
                activeProfile.tuning.trackpadAutoRotate = session.trackpadAutoRotate
                profileManager.saveProfile(activeProfile)
                updateTrackpadRotateButtonLabels()
                applyOrientationForCurrentSession()
            }
        }
        btnKeyboardSubMode = makeTopBarButton("PC Deck") {
            if (session.canOpenProtectedControl()) {
                keyboardModeView.toggleSubMode()
                updateKeyboardSubModeButtonLabel()
            }
        }.apply { visibility = View.GONE }
        btnQuickMouseKeyboard = makeTopBarButton("Mouse ⇄") {
            if (session.switchBetweenMouseAndKeyboard()) {
                enterPlayModeScreen(session.activeMode)
            }
        }.apply { visibility = View.GONE }
        btnRemoteMiniToggle = makeTopBarButton("Remote") {
            if (session.canOpenProtectedControl()) {
                setRemoteMiniBarVisible(!remoteMiniBarVisible)
            }
        }.apply { visibility = View.GONE }
        btnKeyboardAdmin = makeTopBarButton("Admin") {
            if (session.canOpenProtectedControl()) {
                transport.sendRequestAdminElevation(manual = true)
                alertPill.showAlert(
                    key = "uac_req",
                    severity = AlertPillController.Severity.INFO,
                    message = "Admin prompt sent — approve UAC on PC",
                    cooldownMs = 1_500L,
                    autoDismissMs = 3_500L
                )
            }
        }.apply {
            visibility = View.GONE
        }
        btnMonitorRate = makeTopBarButton("1 Hz") {
            if (session.canOpenProtectedControl()) {
                monitorHighRate2Hz = !monitorHighRate2Hz
                updateMonitorRateButtonLabel()
                transport.setMonitorSubscription(true, monitorHighRate2Hz)
            }
        }.apply { visibility = View.GONE }

        // Icon-Only Eco Desk Stand Toggle (Mode A <-> Mode B — ZERO text labels!)
        monitorEcoIcon = VectorIconView(this, VectorIconType.ECO_STAND).apply {
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        }
        monitorEcoBtn = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = "Eco Stand"
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(28)).apply { marginEnd = dp(4) }
            addView(monitorEcoIcon)
            setOnClickListener {
                if (session.canOpenProtectedControl()) toggleEcoStandMode()
            }
        }

        // STRICTLY ICON-ONLY Sun <-> Moon Morph Toggle inside Monitor Mode A (ZERO text labels!)
        monitorThemeBtn = ThemeMorphIconButton(this) { _ ->
            applyThemeToAllViews()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(28)).apply { marginEnd = dp(4) }
        }

        btnDeckEdit = makeTopBarButton("Edit Tiles") {
            if (session.canOpenProtectedControl()) {
                streamDeckView.isEditMode = !streamDeckView.isEditMode
                styleToggleButton(btnDeckEdit, streamDeckView.isEditMode, ApexTheme.current.alertAmber)
            }
        }.apply { visibility = View.GONE }
        btnDeckGrid = makeTopBarButton("Grid") {
            if (session.canOpenProtectedControl()) {
                streamDeckView.openGridAndAddDialog()
            }
        }.apply { visibility = View.GONE }
        btnAmoled = makeTopBarButton("OLED") {
            if (session.canOpenProtectedControl()) {
                activeProfile.tuning.amoledDimMode = !activeProfile.tuning.amoledDimMode
                profileManager.saveProfile(activeProfile)
                applyAmoledDimMode(activeProfile.tuning.amoledDimMode)
            }
        }

        leftStrip.addView(btnBackHome)
        leftStrip.addView(btnEditLayout)
        leftStrip.addView(btnProfile)
        leftStrip.addView(btnSettings)
        leftStrip.addView(btnGyroQuick)
        leftStrip.addView(btnFlip180)
        leftStrip.addView(btnKeyboardSubMode)
        leftStrip.addView(btnTrackpadRotate90)
        leftStrip.addView(btnTrackpadAutoRot)
        leftStrip.addView(btnQuickMouseKeyboard)
        leftStrip.addView(btnRemoteMiniToggle)
        leftStrip.addView(btnKeyboardAdmin)
        leftStrip.addView(btnMonitorRate)
        leftStrip.addView(monitorEcoBtn)
        leftStrip.addView(monitorThemeBtn)
        leftStrip.addView(btnDeckEdit)
        leftStrip.addView(btnDeckGrid)
        leftStrip.addView(btnAmoled)
        leftScroll.addView(leftStrip)
        playTopBar.addView(leftScroll)

        // Dedicated Per-Mode Lock Toggle pinned cleanly in the right corner!
        btnModeLock = makeTopBarButton("Lock") { toggleModeLock() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(28)
            ).apply { marginStart = dp(6) }
        }
        playTopBar.addView(btnModeLock)
        playContainer.addView(playTopBar)

        // Floating Layout Editor Overlay
        editorOverlay = LayoutEditorOverlay(this, editorCallbacks).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
                bottomMargin = dp(8)
            }
        }
        playContainer.addView(editorOverlay)
        rootContainer.addView(playContainer)

        // Dedicated Top-Right In-App Alert Notification Pill (v2.4 Part 2 — spans Home & Play Modes!)
        alertPill = AlertPillView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(14)
                marginEnd = dp(14)
            }
        }
        rootContainer.addView(alertPill)

        setContentView(rootContainer)
    }

    private val keyboardModeCallbacks = object : KeyboardModeView.Callbacks {
        override fun onKeyboardPacket(
            eventKind: Byte,
            modifiers: Int,
            keyCode: Int,
            scanCode: Int,
            flags: Int
        ) {
            transport.enqueueKeyboardEvent(eventKind, modifiers, keyCode, scanCode, flags)
        }

        override fun onReleaseAll() {
            transport.sendKeyboardReleaseAll()
        }

        override fun onSendClipboardToPcRequested() {
            sendPhoneClipboardToPcWithToast()
        }

        override fun onCopyPcClipboardRequested() {
            copyLatestPcClipboardWithToast()
        }

        override fun onOpenPcUrlRequested(url: String) {
            openUrlInBrowser(url)
        }
    }

    private val streamDeckCallbacks = object : StreamDeckView.Callbacks {
        override fun onTileTriggered(tile: StreamDeckTile) {
            transport.enqueueActionMacro(tile.actionType, tile.payload)
        }

        override fun onConfigChanged(config: StreamDeckConfig) {
            streamDeckConfig = config
            streamDeckManager.save(config)
        }

        override fun isModeLocked(): Boolean = session.isModeLocked

        override fun onDialogStateChanged(open: Boolean) {
            onModalDialogStateChanged(open)
        }
    }

    private val audioBroadcastCallbacks = object : AudioBroadcastView.Callbacks {
        override fun onApprovePhoneAsSource() {
            beginPhoneAsSourceConsentFlow()
        }

        override fun onScanHostQrClicked() {
            requestCameraAndOpenQrScanner()
        }

        override fun onJoinDiscoveredRoom(room: DiscoveredAudioRoom) {
            ApexPadRuntime.connectDirectWithQrToken(room.hostIp, room.port, null, room.roomName)
            alertPill.showAlert(
                key = "audio_room_join",
                severity = AlertPillController.Severity.INFO,
                message = "Joining ${room.roomName}...",
                cooldownMs = 500L,
                autoDismissMs = 2_600L
            )
        }

        override fun onEnsureRecordAudioPermissionForPtt(): Boolean {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                return true
            }
            pendingSourceCaptureAfterPerm = false
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            alertPill.showAlert(
                key = "ptt_perm",
                severity = AlertPillController.Severity.INFO,
                message = "Grant microphone permission, then hold PTT again",
                cooldownMs = 1_500L,
                autoDismissMs = 3_500L
            )
            return false
        }

        override fun onStartStandaloneRoom(shareInternet: Boolean) {
            requestPermissionAndStartStandaloneRoom(shareInternet)
        }

        override fun onStopStandaloneRoom() {
            ApexPadRuntime.stopStandaloneRoom()
            ApexPadRuntime.clearLocalOnlyConflictBanner()
            homeHubView.refreshLiveStatus()
            if (::audioBroadcastView.isInitialized) audioBroadcastView.refreshFromRuntime()
            alertPill.showAlert("room_stopped", AlertPillController.Severity.INFO, "Audio Room stopped", 500L, 2_400L)
        }

        override fun onOpenHotspotSettings() {
            ApexPadRuntime.localHotspot?.openSystemHotspotSettings(this@MainActivity)
        }
    }

    private val windowMirrorCallbacks = object : WindowMirrorView.Callbacks {
        override fun onSendMirrorControl(
            command: Byte,
            actionOrFps: Int,
            param1: Int,
            param2: Int,
            scrollDelta: Int,
            hwndHash: Long
        ) {
            transport.enqueueMirrorControl(command, actionOrFps, param1, param2, scrollDelta, hwndHash)
        }

        override fun isModeLocked(): Boolean = session.isModeLocked

        override fun onDialogStateChanged(open: Boolean) {
            onModalDialogStateChanged(open)
        }
    }

    private fun beginPhoneAsSourceConsentFlow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            alertPill.showAlert(
                key = "audio_api_low",
                severity = AlertPillController.Severity.WARNING,
                message = "Sharing phone audio requires Android 10+",
                cooldownMs = 1_000L,
                autoDismissMs = 3_500L
            )
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingSourceCaptureAfterPerm = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        launchMediaProjectionPrompt()
    }

    @Suppress("DEPRECATION")
    private fun launchMediaProjectionPrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
        } catch (_: Throwable) {
            ApexPadRuntime.audioEngine.declineSourceRequest()
        }
    }

    private val homeHubCallbacks = object : HomeHubView.Callbacks {
        override fun onModeSelected(mode: OperatingMode) {
            enterPlayModeScreen(mode)
        }

        override fun onOpenEcoDeskStandClicked() {
            enterPlayModeScreen(OperatingMode.MONITOR)
            if (::systemMonitorView.isInitialized && !systemMonitorView.ecoStand.isEcoStandMode) {
                enterEcoStandMode()
            }
        }

        override fun onOpenRemoteSheetClicked() {
            onModalDialogStateChanged(true)
            activeRemoteDialog = RemoteControlPanel.showRemoteSheet(
                context = this@MainActivity,
                initialMicMuted = transport.isPcMicMuted,
                initialMicValid = transport.isPcMicStateValid,
                initialSysState = ApexPadRuntime.latestSystemState,
                onAction = { actionId -> transport.enqueueRemoteAction(actionId) },
                onPowerCommand = { cmd, mode, mins ->
                    val capErr = transport.checkFeatureSupported(Protocol.CAP_SLEEP_WOL, "Remote Sleep Timer")
                    if (capErr != null) {
                        alertPill.showAlert("cap_sleep", AlertPillController.Severity.WARNING, capErr, 2_000L, 4_500L)
                    } else {
                        transport.enqueuePowerControl(cmd, mode, mins)
                    }
                },
                onDismissed = {
                    activeRemoteDialog = null
                    onModalDialogStateChanged(false)
                }
            )
        }

        override fun onSendPhoneClipboardClicked() {
            sendPhoneClipboardToPcWithToast()
        }

        override fun onCopyPcClipboardClicked() {
            copyLatestPcClipboardWithToast()
        }

        override fun onOpenPcClipboardUrlClicked(url: String) {
            openUrlInBrowser(url)
        }

        override fun onQuickUsbConnectClicked() {
            ApexPadRuntime.triggerMultiPathRecovery(silentBackground = false) {
                homeHubView.refreshLiveStatus()
            }
        }

        override fun onScanQrClicked() {
            requestCameraAndOpenQrScanner()
        }

        override fun onAutoDiscoverClicked() {
            ApexPadRuntime.triggerMultiPathRecovery(silentBackground = false) {
                homeHubView.refreshLiveStatus()
            }
        }

        override fun onManualConnectClicked() {
            openConnectionDialog()
        }

        override fun onWakePcClicked() {
            ApexPadRuntime.sendWakeOnLanAsync { ok, msg ->
                alertPill.showAlert(
                    key = "wol_send",
                    severity = if (ok) AlertPillController.Severity.INFO else AlertPillController.Severity.WARNING,
                    message = msg,
                    cooldownMs = 500L,
                    autoDismissMs = 4_000L
                )
            }
        }

        override fun onDisconnectClicked() {
            ApexPadRuntime.disconnectExplicit()
            homeHubView.refreshLiveStatus()
        }

        override fun onRetryVpnRecoveryClicked() {
            transport.requestSocketRebind()
            ApexPadRuntime.triggerMultiPathRecovery(silentBackground = false) {
                homeHubView.refreshLiveStatus()
            }
        }

        override fun onDiscoveredServerClicked(server: Protocol.DiscoveredServer) {
            ApexPadRuntime.connectDirect(
                host = server.ipAddress,
                port = server.udpPort,
                mode = UdpTransportEngine.TransportMode.UDP,
                pcName = server.hostName
            )
            homeHubView.refreshLiveStatus()
        }

        override fun onEmulationModeToggled(modeByte: Byte) {
            transport.requestEmulationMode(modeByte)
            homeHubView.refreshLiveStatus()
        }

        override fun onProfilesClicked() {
            openProfileDialog()
        }

        override fun onSettingsClicked() {
            openSettingsDialog()
        }

        override fun onOpenDiagnosticsClicked() {
            NetworkDiagnosticsDialog.show(this@MainActivity, ::onModalDialogStateChanged)
        }

        override fun onStartStandaloneRoomClicked(shareInternet: Boolean) {
            requestPermissionAndStartStandaloneRoom(shareInternet)
        }

        override fun onStopStandaloneRoomClicked() {
            ApexPadRuntime.stopStandaloneRoom()
            ApexPadRuntime.clearLocalOnlyConflictBanner()
            homeHubView.refreshLiveStatus()
            if (::audioBroadcastView.isInitialized) audioBroadcastView.refreshFromRuntime()
            alertPill.showAlert("room_stopped", AlertPillController.Severity.INFO, "Audio Room stopped", 500L, 2_400L)
        }

        override fun onShareInternetToggled(shareInternet: Boolean) {
            ApexPadRuntime.clearLocalOnlyConflictBanner()
            if (ApexPadRuntime.audioHost.isHosting) {
                requestPermissionAndStartStandaloneRoom(shareInternet)
            } else {
                homeHubView.refreshLiveStatus()
            }
        }

        override fun onOpenHotspotSettingsClicked() {
            ApexPadRuntime.localHotspot?.openSystemHotspotSettings(this@MainActivity)
        }

        override fun onTransferAuthorityDirect(targetDeviceId: Int, targetName: String) {
            ApexPadRuntime.dispatchAuthorityAction(
                command = Protocol.AUTH_CMD_TRANSFER_DIRECT,
                targetDeviceId = targetDeviceId
            )
        }

        override fun onDisconnectPeer(targetDeviceId: Int, targetName: String) {
            ApexPadRuntime.dispatchAuthorityAction(
                command = Protocol.AUTH_CMD_DISCONNECT_PEER,
                targetDeviceId = targetDeviceId
            )
        }

        override fun onStartDiceChallenge(targetMask: Int) {
            ApexPadRuntime.dispatchAuthorityAction(
                command = Protocol.AUTH_CMD_INVITE_GAME,
                gameType = Protocol.AUTH_GAME_DICE,
                targetMask = targetMask
            )
        }

        override fun onStartRpsChallenge(targetMask: Int) {
            ApexPadRuntime.dispatchAuthorityAction(
                command = Protocol.AUTH_CMD_INVITE_GAME,
                gameType = Protocol.AUTH_GAME_RPS,
                targetMask = targetMask
            )
        }

        override fun onOpenBluetoothDirectClicked() {
            openBluetoothDirectDialog()
        }

        override fun onConnectUsbDirectNoAdbClicked() {
            ApexPadRuntime.connectViaUsbDirectNoAdb(
                context = this@MainActivity,
                onNeedTetheringSettings = {
                    alertPill.showAlert(
                        "usb_direct_hint",
                        AlertPillController.Severity.INFO,
                        "Turn on USB Tethering for instant Zero-Driver USB Direct",
                        1_000L, 4_500L
                    )
                    com.apexpad.client.network.UsbDirectHelper.openUsbTetheringSettings(this@MainActivity)
                },
                onStatus = { msg ->
                    alertPill.showAlert("usb_direct", AlertPillController.Severity.INFO, msg, 800L, 3_500L)
                    homeHubView.refreshLiveStatus()
                }
            )
        }

        override fun onThemeToggled(newLightTheme: Boolean) {
            applyThemeToAllViews()
        }
    }

    private fun requestPermissionAndStartStandaloneRoom(shareInternet: Boolean) {
        if (!shareInternet) {
            val neededPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
            if (checkSelfPermission(neededPerm) != PackageManager.PERMISSION_GRANTED) {
                pendingHostShareInternet = false
                requestPermissions(arrayOf(neededPerm), REQ_NEARBY_WIFI_PERMISSION)
                return
            }
        }
        launchStandaloneRoomHost(shareInternet)
    }

    private fun launchStandaloneRoomHost(shareInternet: Boolean) {
        ApexPadRuntime.startStandaloneRoom(
            context = this,
            shareInternet = shareInternet,
            onReady = { snap ->
                homeHubView.refreshLiveStatus()
                homeHubView.updateRoster(ApexPadRuntime.latestRoster)
                if (::audioBroadcastView.isInitialized) audioBroadcastView.refreshFromRuntime()
                alertPill.showAlert(
                    key = "room_live",
                    severity = AlertPillController.Severity.INFO,
                    message = "${snap.verifiedModeSummary} (${snap.hostIp})",
                    cooldownMs = 500L,
                    autoDismissMs = 4_200L
                )
            },
            onLocalOnlyBlockedBySystemHotspot = { conflictMsg ->
                homeHubView.refreshLiveStatus()
                if (::audioBroadcastView.isInitialized) audioBroadcastView.refreshFromRuntime()
                alertPill.showAlert(
                    key = "local_hs_conflict",
                    severity = AlertPillController.Severity.WARNING,
                    message = conflictMsg,
                    cooldownMs = 500L,
                    autoDismissMs = 6_000L
                )
            },
            onNeedSystemHotspot = { msg ->
                homeHubView.refreshLiveStatus()
                if (::audioBroadcastView.isInitialized) audioBroadcastView.refreshFromRuntime()
                val dlg = android.app.AlertDialog.Builder(this)
                    .setTitle("Enable System Hotspot")
                    .setMessage(msg)
                    .setPositiveButton("Open Hotspot Settings") { _, _ ->
                        ApexPadRuntime.localHotspot?.openSystemHotspotSettings(this)
                    }
                    .setNegativeButton("Use Local-Only Instead") { _, _ ->
                        ApexPadRuntime.roomShareInternetPref = false
                        requestPermissionAndStartStandaloneRoom(false)
                    }
                    .create()
                dlg.show()
            },
            onError = { err ->
                homeHubView.refreshLiveStatus()
                if (::audioBroadcastView.isInitialized) audioBroadcastView.refreshFromRuntime()
                alertPill.showAlert(
                    key = "room_err",
                    severity = AlertPillController.Severity.WARNING,
                    message = err,
                    cooldownMs = 800L,
                    autoDismissMs = 5_000L
                )
            }
        )
    }

    private fun wireCallbacks() {
        controllerCanvas.inputCallbacks = object : ControllerCanvasView.InputCallbacks {
            override fun onControllerInputChanged(
                buttonsBitmask: Int,
                lx: Short, ly: Short, rx: Short, ry: Short, l2: Int, r2: Int
            ) {
                if (session.activeMode == OperatingMode.RACING) {
                    transport.updateRacingTouchControls(buttonsBitmask, rx, ry, l2, r2)
                } else {
                    baseCtrlButtons = buttonsBitmask
                    baseCtrlLx = lx
                    baseCtrlLy = ly
                    baseCtrlRx = rx
                    baseCtrlRy = ry
                    baseCtrlL2 = l2
                    baseCtrlR2 = r2
                    steeringEngine.updateControllerTriggerState(buttonsBitmask, l2)
                    steeringEngine.gyroAim.blendOntoRightStick(rx, ry)
                    transport.updateControllerWithImu(
                        buttonsBitmask = buttonsBitmask,
                        lx = lx,
                        ly = ly,
                        rx = steeringEngine.gyroAim.blendedRx,
                        ry = steeringEngine.gyroAim.blendedRy,
                        l2 = l2,
                        r2 = r2,
                        gyroX = steeringEngine.packedGyroX,
                        gyroY = steeringEngine.packedGyroY,
                        gyroZ = steeringEngine.packedGyroZ,
                        accelX = steeringEngine.packedAccelX,
                        accelY = steeringEngine.packedAccelY,
                        accelZ = steeringEngine.packedAccelZ
                    )
                }
            }

            override fun onHybridTouchpadMove(dx: Int, dy: Int) {
                transport.queueMouseInput(dx, dy, 0, 0, 0)
            }

            override fun onRecenterSteeringRequested() {
                steeringEngine.recenter()
                controllerCanvas.updateSteeringTelemetry(0f, false)
            }

            override fun onButtonHapticRequested(hostView: View) {
                haptics.playButtonClick(hostView)
            }

            override fun onPedalDetentHapticRequested(hostView: View) {
                haptics.playPedalDetent(hostView)
            }
        }

        controllerCanvas.editCallbacks = object : ControllerCanvasView.EditModeCallbacks {
            override fun onControlSelected(control: ControlItem?) {
                editorOverlay.bindSelectedControl(control)
            }
            override fun onControlMoved(control: ControlItem) {}
        }

        steeringEngine.outputListener = object : SteeringSensorEngine.SteeringOutputListener {
            override fun onSteeringUpdated(
                lx: Short, gyroX: Short, gyroY: Short, gyroZ: Short,
                accelX: Short, accelY: Short, accelZ: Short
            ) {
                if (session.activeScreen != ModeSessionController.ActiveScreen.PLAY_MODE ||
                    session.activeMode != OperatingMode.RACING ||
                    controllerCanvas.isEditMode
                ) return
                transport.updateSteeringAndImu(lx, gyroX, gyroY, gyroZ, accelX, accelY, accelZ)
                controllerCanvas.updateSteeringTelemetry(
                    steeringEngine.math.normalizedSteering,
                    steeringEngine.math.isPausedFlat
                )
            }
        }

        steeringEngine.controllerImuListener = object : SteeringSensorEngine.ControllerImuListener {
            override fun onControllerImuUpdated(
                gyroX: Short, gyroY: Short, gyroZ: Short,
                accelX: Short, accelY: Short, accelZ: Short
            ) {
                if (session.activeScreen != ModeSessionController.ActiveScreen.PLAY_MODE ||
                    session.activeMode != OperatingMode.CONTROLLER ||
                    controllerCanvas.isEditMode
                ) return
                steeringEngine.gyroAim.blendOntoRightStick(baseCtrlRx, baseCtrlRy)
                transport.updateControllerWithImu(
                    buttonsBitmask = baseCtrlButtons,
                    lx = baseCtrlLx,
                    ly = baseCtrlLy,
                    rx = steeringEngine.gyroAim.blendedRx,
                    ry = steeringEngine.gyroAim.blendedRy,
                    l2 = baseCtrlL2,
                    r2 = baseCtrlR2,
                    gyroX = gyroX,
                    gyroY = gyroY,
                    gyroZ = gyroZ,
                    accelX = accelX,
                    accelY = accelY,
                    accelZ = accelZ
                )
            }
        }

        transport.remoteStateListener = { micMuted, micValid ->
            mainHandler.post {
                if (::remoteMiniBar.isInitialized) {
                    remoteMiniBar.updateMicState(micMuted, micValid)
                }
                activeRemoteDialog?.updateMicState(micMuted, micValid)
            }
        }

        ApexPadRuntime.clipboardSync?.let { clipMgr ->
            clipMgr.listener = object : ClipboardSyncManager.Listener {
                override fun onPcClipboardReceived(text: String, url: String?) {
                    homeHubView.updatePcClipboardPreview(text, url)
                    keyboardModeView.showPcClipboardBanner(text, url)
                    val preview = text.replace('\n', ' ').trim().take(36)
                    Toast.makeText(this@MainActivity, "Copied from PC: $preview", Toast.LENGTH_SHORT).show()
                }
            }
            if (clipMgr.latestPcText.isNotEmpty()) {
                homeHubView.updatePcClipboardPreview(clipMgr.latestPcText, clipMgr.latestPcUrl)
            }
        }

        trackpadView.callbacks = object : TrackpadView.TrackpadCallbacks {
            override fun onMouseInput(dx: Int, dy: Int, scrollX: Int, scrollY: Int, mouseButtonsMask: Int) {
                transport.queueMouseInput(dx, dy, scrollX, scrollY, mouseButtonsMask)
            }
            override fun onTrackpadClickHaptic(hostView: View) {
                haptics.playButtonClick(hostView)
            }
            override fun onMultiFingerGesture(gestureEvent: Int) {
                dispatchTrackpadMultiFingerGesture(gestureEvent)
            }
        }

        // v2.4: Dual-Mode Monitor Callbacks (Thermal Alert Pill, FPS Tooltip Hint & Eco Double-Tap Peek)
        systemMonitorView.callbacks = object : SystemMonitorView.MonitorCallbacks {
            override fun onThermalWarning(maxTempC: Int, isCritical: Boolean) {
                alertPill.showAlert(
                    key = if (isCritical) "thermal_crit" else "thermal_warn",
                    severity = if (isCritical) AlertPillController.Severity.CRITICAL else AlertPillController.Severity.WARNING,
                    message = if (isCritical) "Critical PC Thermal: ${maxTempC}°C" else "High PC Temp: ${maxTempC}°C",
                    cooldownMs = 20_000L,
                    autoDismissMs = 4_500L
                )
            }

            override fun onFpsUnavailableTapped() {
                alertPill.showAlert(
                    key = "fps_hint",
                    severity = AlertPillController.Severity.INFO,
                    message = "Run as Admin or open RTSS for live FPS",
                    cooldownMs = 2_000L,
                    autoDismissMs = 4_000L
                )
            }

            override fun onEcoDoubleTapPeek() {
                applyMonitorEcoBrightness()
                mainHandler.removeCallbacks(ecoPeekRestoreRunnable)
                mainHandler.postDelayed(ecoPeekRestoreRunnable, EcoStandController.PEEK_DURATION_MS + 40L)
            }
        }

        // v2.4: Static PC System Specs & Active Foreground App (0x0E) -> SystemMonitorView
        transport.systemSpecsListener = { spec ->
            val cpu = spec.cpuName; val gpu = spec.gpuName; val ram = spec.ramSpec
            val os = spec.osName; val app = spec.activeApp
            val cores = spec.cpuCores; val threads = spec.cpuThreads
            mainHandler.post {
                if (::systemMonitorView.isInitialized) {
                    systemMonitorView.updateSpecs(cpu, gpu, ram, os, app, cores, threads)
                }
            }
        }

        // v2.4: Live PC Hardware Monitor + FPS (0x0B, 48B) -> SystemMonitorView on UI thread
        transport.systemTelemetryListener = { tel ->
            val cpuPct = tel.cpuUsagePct
            val cpuTemp = tel.cpuTempC
            val cpuTempOk = tel.isCpuTempValid
            val cpuMhz = tel.cpuClockMhz
            val gpuPct = tel.gpuUsagePct
            val gpuTemp = tel.gpuTempC
            val gpuTempOk = tel.isGpuTempValid
            val gpuNvidia = tel.isGpuNvidia
            val gpuMhz = tel.gpuClockMhz
            val vramUsed = tel.gpuVramUsedMb
            val vramTotal = tel.gpuVramTotalMb
            val ramPct = tel.ramUsagePct
            val ramUsed = tel.ramUsedMb
            val ramTotal = tel.ramTotalMb
            val diskPct = tel.diskUsagePct
            val netDown = tel.netDownKbps
            val netUp = tel.netUpKbps
            val powerW = tel.powerWattsX10
            val uptime = tel.uptimeSec
            val fpsX10 = tel.fpsX10
            val ftX10 = tel.frametimeMsX10
            val fanPct = tel.gpuFanPct
            val fpsValid = tel.isFpsValid
            val fpsRtss = tel.isFpsFromRtss
            val fpsEtw = tel.isFpsFromEtw
            val fpsNeedsAdmin = tel.isFpsNeedsAdminOrRtss
            mainHandler.post {
                if (::homeHubView.isInitialized) {
                    homeHubView.hardwareCurveChart.pushTelemetry(
                        fps = if (fpsValid) fpsX10 / 10f else 0f,
                        gpuTempC = if (gpuTempOk) gpuTemp.toFloat() else 0f,
                        cpuPct = cpuPct.toFloat(),
                        redraw = (session.activeScreen == ModeSessionController.ActiveScreen.HOME_HUB),
                        fpsValid = fpsValid,
                        fpsRequiresAdminOrRtss = fpsNeedsAdmin,
                        gpuTempValid = gpuTempOk
                    )
                }
                if (::systemMonitorView.isInitialized && session.activeMode == OperatingMode.MONITOR) {
                    systemMonitorView.updateTelemetry(
                        cpuPct, cpuTemp, cpuTempOk, cpuMhz,
                        gpuPct, gpuTemp, gpuTempOk, gpuNvidia, gpuMhz, vramUsed, vramTotal,
                        ramPct, ramUsed, ramTotal, diskPct, netDown, netUp, powerW, uptime,
                        fpsX10, ftX10, fanPct, fpsValid, fpsRtss, fpsEtw
                    )
                }
            }
        }

        // v2.3: Foreground App Auto-Profile Switch Hint (0x0C) — strictly honors Mode Lock 🔒!
        transport.profileHintListener = { hint ->
            val targetModeCode = hint.targetMode
            val emuMode = hint.emulationMode
            val profileName = hint.profileName
            mainHandler.post {
                handleIncomingAutoProfileHint(targetModeCode, emuMode, profileName)
            }
        }

        // v2.3: Stream Deck Macro ACK (notify via Top-Right Alert Pill ONLY if PC blocked a non-allowlisted launcher)
        transport.macroAckListener = { _, statusFlags ->
            if ((statusFlags and Protocol.MACRO_ACK_FLAG_BLOCKED) != 0) {
                mainHandler.post {
                    alertPill.showAlert(
                        key = "macro_blocked",
                        severity = AlertPillController.Severity.WARNING,
                        message = "Blocked: Add app to PC Allowlist",
                        cooldownMs = 3_000L,
                        autoDismissMs = 4_000L
                    )
                }
            }
        }

        // v2.4: Seamless USB <-> Wi-Fi Failover -> Top-Right In-App Alert Pill + gentle haptic
        ApexPadRuntime.failoverNoticeListener = { notice ->
            if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE) {
                haptics.playButtonClick(playTopBar)
            } else {
                homeHubView.refreshLiveStatus()
            }
            alertPill.showAlert(
                key = "failover",
                severity = AlertPillController.Severity.INFO,
                message = notice,
                cooldownMs = 1_500L,
                autoDismissMs = 3_200L
            )
        }

        // v2.5 Part 1: Authenticated Device Pairing notifications -> Top-Right In-App Alert Pill
        ApexPadRuntime.pairingUiListener = object : UdpTransportEngine.PairingEventListener {
            override fun onPairingChallenge(pinCode: String) {
                val formatted = if (pinCode.length == 6) "${pinCode.substring(0, 3)}-${pinCode.substring(3)}" else pinCode
                alertPill.showAlert(
                    key = "pair_pin",
                    severity = AlertPillController.Severity.WARNING,
                    message = "Confirm code $formatted on PC",
                    cooldownMs = 1_000L,
                    autoDismissMs = 12_000L
                )
            }

            override fun onPairingApproved(newSharedKey: ByteArray?, viaQr: Boolean) {
                homeHubView.refreshLiveStatus()
                val msg = when {
                    viaQr -> "QR Fast-Trust paired & secured"
                    newSharedKey != null -> "Device paired & secured"
                    else -> "Session authenticated"
                }
                alertPill.showAlert(
                    key = "pair_ok",
                    severity = AlertPillController.Severity.INFO,
                    message = msg,
                    cooldownMs = 2_000L,
                    autoDismissMs = 3_200L
                )
            }

            override fun onPairingRejected() {
                alertPill.showAlert(
                    key = "pair_deny",
                    severity = AlertPillController.Severity.CRITICAL,
                    message = "Pairing denied on PC",
                    cooldownMs = 1_500L,
                    autoDismissMs = 5_000L
                )
            }
        }

        // v2.5 Part 2: Live F1/Forza Racing Telemetry (0x10) -> Zero-GC HUD Strip + Smart Haptics!
        transport.racingTelemetryListener = { rt ->
            if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE &&
                session.activeMode == OperatingMode.RACING &&
                !controllerCanvas.isEditMode
            ) {
                val active = rt.isTelemetryActive
                val spd = rt.speedKmh
                val gear = rt.gear
                val rev = rt.revLightsPct
                val drsAct = rt.isDrsActive
                val drsAv = rt.isDrsAvailable
                val shift = rt.isShiftPoint
                val pit = rt.isPitLimiter
                val kerb = rt.kerbIntensity
                val lock = rt.wheelLockIntensity
                hapticTelemetry.onRacingTelemetry(
                    telemetryActive = active,
                    gear = gear,
                    isShiftPoint = shift,
                    wheelLockIntensity = lock,
                    kerbIntensity = kerb,
                    nowMs = System.nanoTime() / 1_000_000L
                )
                mainHandler.post {
                    if (::f1TelemetryStrip.isInitialized && session.activeMode == OperatingMode.RACING) {
                        f1TelemetryStrip.updateTelemetry(active, spd, gear, rev, drsAct, drsAv, shift, pit)
                    }
                    if (::homeHubView.isInitialized && active) {
                        homeHubView.racingTraceChart.pushSample(
                            primaryNorm01 = (spd / 350f).coerceIn(0f, 1f),
                            secondaryNorm01 = (lock / 255f).coerceIn(0f, 1f),
                            peakText = "$spd km/h",
                            isRacing = true,
                            redraw = (session.activeScreen == ModeSessionController.ActiveScreen.HOME_HUB)
                        )
                    }
                }
            }
        }

        // v2.5 Part 4: Live Local Stream Deck Sync from PC (0x11)
        transport.configSyncChunkListener = { chunk ->
            val completed = configSyncReassembler.feedChunk(chunk)
            if (completed != null && (completed.flags and Protocol.CONFIG_SYNC_FLAG_STREAM_DECK) != 0) {
                try {
                    val synced = StreamDeckConfig.fromJsonString(completed.jsonUtf8)
                    mainHandler.post {
                        streamDeckConfig = synced
                        streamDeckManager.save(synced)
                        if (::streamDeckView.isInitialized) {
                            streamDeckView.setConfig(synced)
                        }
                        alertPill.showAlert(
                            key = "deck_sync",
                            severity = AlertPillController.Severity.INFO,
                            message = "Stream Deck synced from PC",
                            cooldownMs = 1_500L,
                            autoDismissMs = 3_200L
                        )
                    }
                } catch (_: Throwable) {
                }
            }
        }

        transport.feedbackListener = object : UdpTransportEngine.FeedbackListener {
            override fun onHapticFeedback(
                assignedSlot: Int, largeMotor: Int, smallMotor: Int,
                ledR: Int, ledG: Int, ledB: Int, isXbox360Mode: Boolean
            ) {
                if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE) {
                    haptics.applyGameRumble(largeMotor, smallMotor)
                    controllerCanvas.setLightbarRgb(ledR, ledG, ledB)
                }
            }
        }

        // v2.6: Audio Broadcast alerts (invites, source decline, DRM silence, "<Device> left audio")
        ApexPadRuntime.audioAlertListener = { key, sev, msg ->
            val pillSev = when (sev) {
                3 -> AlertPillController.Severity.CRITICAL
                2 -> AlertPillController.Severity.WARNING
                else -> AlertPillController.Severity.INFO
            }
            alertPill.showAlert(
                key = key,
                severity = pillSev,
                message = msg,
                cooldownMs = 800L,
                autoDismissMs = 4_500L
            )
            if (::audioBroadcastView.isInitialized && session.activeMode == OperatingMode.AUDIO_BROADCAST) {
                audioBroadcastView.refreshFromRuntime()
            }
        }
        ApexPadRuntime.audioEngine.onStateChanged = {
            mainHandler.post {
                if (::audioBroadcastView.isInitialized && session.activeMode == OperatingMode.AUDIO_BROADCAST) {
                    audioBroadcastView.refreshFromRuntime()
                }
            }
        }
        ApexPadRuntime.audioHost.onSnapshotChanged = {
            mainHandler.post {
                if (::audioBroadcastView.isInitialized && session.activeMode == OperatingMode.AUDIO_BROADCAST) {
                    audioBroadcastView.refreshFromRuntime()
                }
            }
        }

        // v2.7: Live two-way Windows SystemState (0x17) -> Stream Deck tiles, Mini-Bar & Remote Sheet
        ApexPadRuntime.systemStateUiListener = { snap ->
            if (::streamDeckView.isInitialized) {
                streamDeckView.updateLiveSystemState(snap)
            }
            if (::remoteMiniBar.isInitialized) {
                remoteMiniBar.updateSystemState(snap)
            }
            activeRemoteDialog?.updateSystemState(snap)
        }

        // v2.8: Shared Connected Devices Roster (0x1B) & Graphical Authority Mini-Games (0x1C)
        ApexPadRuntime.rosterUiListener = { rosterSnap ->
            if (::homeHubView.isInitialized) {
                homeHubView.updateRoster(rosterSnap)
            }
        }
        ApexPadRuntime.audioAppsUiListener = {
            if (::audioBroadcastView.isInitialized) {
                audioBroadcastView.refreshFromRuntime()
            }
        }
        ApexPadRuntime.bluetoothHidUiListener = {
            if (::homeHubView.isInitialized) {
                homeHubView.refreshLiveStatus()
            }
        }
        handleUsbAccessoryIntentIfPresent(intent)
        homeHubView.updateRoster(ApexPadRuntime.latestRoster)

        ApexPadRuntime.miniGameUiListener = { gamePkt ->
            if (gamePkt.command == Protocol.AUTH_CMD_GAME_CANCELLED ||
                gamePkt.command == Protocol.AUTH_CMD_GAME_TIMEOUT
            ) {
                activeMiniGameDialog?.applyGameEvent(gamePkt)
                activeMiniGameDialog?.dismiss()
                activeMiniGameDialog = null
                val fallback = if (gamePkt.command == Protocol.AUTH_CMD_GAME_TIMEOUT) "Challenge timed out" else "Challenge declined"
                if (::alertPill.isInitialized) {
                    alertPill.showAlert("auth_cancel", AlertPillController.Severity.INFO, gamePkt.label.ifBlank { fallback })
                }
            } else if (gamePkt.command == Protocol.AUTH_CMD_INVITE_GAME ||
                gamePkt.command == Protocol.AUTH_CMD_ROUND_RESULT ||
                gamePkt.command == Protocol.AUTH_CMD_AUTHORITY_COMMIT
            ) {
                if (activeMiniGameDialog == null || activeMiniGameDialog?.isShowing != true) {
                    if (gamePkt.gameType == Protocol.AUTH_GAME_DICE || gamePkt.gameType == Protocol.AUTH_GAME_RPS) {
                        onModalDialogStateChanged(true)
                        val dlg = AuthorityMiniGameDialog(
                            context = this,
                            roster = ApexPadRuntime.latestRoster,
                            onAcceptChallenge = { rid ->
                                ApexPadRuntime.dispatchAuthorityAction(
                                    command = Protocol.AUTH_CMD_ACCEPT_GAME,
                                    roundId = rid
                                )
                            },
                            onDeclineChallenge = { rid ->
                                ApexPadRuntime.dispatchAuthorityAction(
                                    command = Protocol.AUTH_CMD_DECLINE_GAME,
                                    roundId = rid
                                )
                            },
                            onSubmitRpsMove = { rid, mv ->
                                ApexPadRuntime.dispatchAuthorityAction(
                                    command = Protocol.AUTH_CMD_SUBMIT_MOVE,
                                    gameType = Protocol.AUTH_GAME_RPS,
                                    roundId = rid,
                                    moveValue = mv
                                )
                            },
                            onDismissed = {
                                activeMiniGameDialog = null
                                onModalDialogStateChanged(false)
                            }
                        )
                        activeMiniGameDialog = dlg
                        dlg.show()
                    }
                }
                activeMiniGameDialog?.applyGameEvent(gamePkt)
            }
        }

        // v2.7: Smart Window Mirror (0x18 control + 0x19 H.264 chunk stream)
        transport.mirrorControlListener = { ctrl ->
            if (::windowMirrorView.isInitialized) {
                windowMirrorView.onMirrorControlReceived(ctrl)
            }
        }
        transport.mirrorFrameListener = { chunk ->
            if (::windowMirrorView.isInitialized && session.activeMode == OperatingMode.WINDOW_MIRROR) {
                windowMirrorView.onMirrorFrameChunkReceived(chunk)
            }
        }
    }

    private val editorCallbacks = object : LayoutEditorOverlay.Callbacks {
        override fun onSnapToGridToggled(enabled: Boolean) {
            controllerCanvas.snapToGrid = enabled
        }

        override fun onAddComboButtonRequested() {
            val list = activeProfile.controlsFor(session.activeMode)
            if (list.size >= com.apexpad.client.ui.TouchIsolationEngine.MAX_CONTROLS) {
                Toast.makeText(this@MainActivity, "Maximum controls reached (32).", Toast.LENGTH_SHORT).show()
                return
            }
            val id = "custom_combo_${System.currentTimeMillis() % 100000}"
            val item = ControlItem(
                id = id,
                controlType = ControlType.BUTTON,
                xPercent = 0.50f,
                yPercent = 0.52f,
                widthScale = 1.05f,
                heightScale = 0.80f,
                opacity = 0.90f,
                visible = true,
                mappedButtonMask = Protocol.BTN_L1 or Protocol.BTN_R1,
                customLabel = "L1+R1"
            )
            list.add(item)
            controllerCanvas.recompileLayout()
            controllerCanvas.selectControlById(id)
        }

        override fun onResetEntireLayoutRequested() {
            activeProfile = profileManager.resetLayout(activeProfile, session.activeMode)
            applyProfileToAllSubsystems(activeProfile)
            editorOverlay.bindContext(activeProfile, session.activeMode)
            editorOverlay.bindSelectedControl(null)
        }

        override fun onDoneEditingRequested() {
            profileManager.saveProfile(activeProfile)
            exitEditMode()
        }

        override fun onControlMutated(control: ControlItem) {
            controllerCanvas.recompileLayout()
        }

        override fun onControlDeleted(control: ControlItem) {
            activeProfile.controlsFor(session.activeMode).removeAll { it.id == control.id }
            controllerCanvas.selectControlById(null)
            controllerCanvas.recompileLayout()
        }

        override fun onResetSingleControlRequested(control: ControlItem) {
            val defaults = if (session.activeMode == OperatingMode.RACING) {
                DefaultProfiles.defaultRacingControls(activeProfile.tuning.clutchAnalogEnabled)
            } else {
                DefaultProfiles.defaultPs5Controls()
            }
            val orig = defaults.firstOrNull { it.id == control.id }
            if (orig != null) {
                control.xPercent = orig.xPercent
                control.yPercent = orig.yPercent
                control.widthScale = orig.widthScale
                control.heightScale = orig.heightScale
                control.opacity = orig.opacity
                control.visible = orig.visible
                control.mappedButtonMask = orig.mappedButtonMask
                control.mappedAnalogAxis = orig.mappedAnalogAxis
                control.customLabel = orig.customLabel
                control.pedalAnalogOverride = orig.pedalAnalogOverride
            } else {
                control.widthScale = 1.0f
                control.heightScale = 1.0f
                control.opacity = 0.85f
            }
            controllerCanvas.recompileLayout()
            editorOverlay.bindSelectedControl(control)
        }

        override fun onSubDialogVisibilityChanged(open: Boolean) {
            onModalDialogStateChanged(open)
        }
    }

    private fun dispatchTrackpadMultiFingerGesture(ev: Int) {
        fun tap(spec: HardwareKeySpec, mods: Int) {
            transport.enqueueKeyboardEvent(
                Protocol.KEY_EVENT_TAP, mods, spec.vk, spec.scanCode, spec.wireFlags()
            )
        }
        fun down(spec: HardwareKeySpec) {
            transport.enqueueKeyboardEvent(
                Protocol.KEY_EVENT_DOWN, 0, spec.vk, spec.scanCode, spec.wireFlags()
            )
        }
        fun up(spec: HardwareKeySpec) {
            transport.enqueueKeyboardEvent(
                Protocol.KEY_EVENT_UP, 0, spec.vk, spec.scanCode, spec.wireFlags()
            )
        }
        when (ev) {
            TrackpadTouchProcessor.GESTURE_3F_SWIPE_UP,
            TrackpadTouchProcessor.GESTURE_4F_SWIPE_UP ->
                tap(KeyboardKeyMap.TAB, Protocol.MOD_LWIN)

            TrackpadTouchProcessor.GESTURE_3F_SWIPE_DOWN ->
                tap(KeyboardKeyMap.D, Protocol.MOD_LWIN)

            TrackpadTouchProcessor.GESTURE_3F_ALT_TAB_START_RIGHT -> {
                down(KeyboardKeyMap.LALT)
                tap(KeyboardKeyMap.TAB, Protocol.MOD_LALT)
            }
            TrackpadTouchProcessor.GESTURE_3F_ALT_TAB_START_LEFT -> {
                down(KeyboardKeyMap.LALT)
                tap(KeyboardKeyMap.TAB, Protocol.MOD_LALT or Protocol.MOD_LSHIFT)
            }
            TrackpadTouchProcessor.GESTURE_3F_ALT_TAB_STEP_RIGHT ->
                tap(KeyboardKeyMap.TAB, Protocol.MOD_LALT)
            TrackpadTouchProcessor.GESTURE_3F_ALT_TAB_STEP_LEFT ->
                tap(KeyboardKeyMap.TAB, Protocol.MOD_LALT or Protocol.MOD_LSHIFT)
            TrackpadTouchProcessor.GESTURE_ALT_TAB_END ->
                up(KeyboardKeyMap.LALT)

            TrackpadTouchProcessor.GESTURE_3F_TAP_SEARCH ->
                tap(KeyboardKeyMap.S, Protocol.MOD_LWIN)

            TrackpadTouchProcessor.GESTURE_4F_SWIPE_LEFT ->
                tap(KeyboardKeyMap.LEFT, Protocol.MOD_LWIN or Protocol.MOD_LCTRL)
            TrackpadTouchProcessor.GESTURE_4F_SWIPE_RIGHT ->
                tap(KeyboardKeyMap.RIGHT, Protocol.MOD_LWIN or Protocol.MOD_LCTRL)
            TrackpadTouchProcessor.GESTURE_4F_SWIPE_DOWN ->
                tap(KeyboardKeyMap.M, Protocol.MOD_LWIN)
            TrackpadTouchProcessor.GESTURE_4F_TAP ->
                tap(KeyboardKeyMap.A, Protocol.MOD_LWIN)
        }
    }

    private fun handleIncomingAutoProfileHint(targetModeCode: Int, emuMode: Byte, profileName: String) {
        if (!session.canApplyAutoProfileSwitch(activeProfile.tuning.autoProfileSwitchingEnabled)) {
            return
        }
        if (controllerCanvas.isEditMode || openDialogCount > 0) return

        var switchedProfileName = ""
        if (profileName.isNotBlank()) {
            val all = profileManager.listProfiles()
            val matched = all.firstOrNull { it.name.equals(profileName, ignoreCase = true) }
            if (matched != null && matched.id != activeProfile.id) {
                profileManager.setActiveProfile(matched.id)?.let { loaded ->
                    applyProfileToAllSubsystems(loaded)
                    switchedProfileName = loaded.name
                }
            }
        }
        if (emuMode == Protocol.EMU_MODE_DS4 || emuMode == Protocol.EMU_MODE_XBOX360) {
            transport.requestEmulationMode(emuMode)
        }
        val targetMode = OperatingMode.fromProfileHintMode(targetModeCode)
        if (targetMode != null &&
            (session.activeScreen != ModeSessionController.ActiveScreen.PLAY_MODE || session.activeMode != targetMode)
        ) {
            enterPlayModeScreen(targetMode)
        }
        val label = switchedProfileName.ifEmpty {
            profileName.ifEmpty { targetMode?.wireName ?: "" }
        }
        if (label.isNotEmpty()) {
            alertPill.showAlert(
                key = "auto_profile",
                severity = AlertPillController.Severity.INFO,
                message = "Auto: $label",
                cooldownMs = 1_500L,
                autoDismissMs = 2_800L
            )
        }
    }

    private fun toggleEditMode() {
        if (session.activeMode != OperatingMode.CONTROLLER && session.activeMode != OperatingMode.RACING) return
        if (controllerCanvas.isEditMode) {
            profileManager.saveProfile(activeProfile)
            exitEditMode()
        } else {
            resetAllActiveInputsFailSafe()
            transport.setTransmitPaused(true)
            steeringEngine.stop()
            controllerCanvas.setEditMode(true)
            editorOverlay.bindContext(activeProfile, session.activeMode)
            editorOverlay.bindSelectedControl(null)
            editorOverlay.visibility = View.VISIBLE
            styleToggleButton(btnEditLayout, true, ApexTheme.current.accent)
        }
    }

    private fun exitEditMode() {
        controllerCanvas.setEditMode(false)
        editorOverlay.visibility = View.GONE
        styleToggleButton(btnEditLayout, false, ApexTheme.current.accent)
        transport.setTransmitPaused(false)
        if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE) {
            if (session.activeMode == OperatingMode.RACING) {
                steeringEngine.setFlipped180(session.isLandscapeFlipped180)
                steeringEngine.start(enableRawImuForDsu = true, enableSteeringFusion = true)
            } else if (session.activeMode == OperatingMode.CONTROLLER) {
                steeringEngine.setFlipped180(session.isLandscapeFlipped180)
                steeringEngine.start(enableRawImuForDsu = true, enableSteeringFusion = false)
            }
        }
    }

    private fun applyProfileToAllSubsystems(profile: ControllerProfile) {
        activeProfile = profile
        val t = profile.tuning
        session.trackpadAutoRotate = t.trackpadAutoRotate

        steeringEngine.math.configure(
            maxLockAngleDeg = t.maxLockAngleDeg,
            deadzoneDeg = t.steeringDeadzoneDeg,
            gamma = t.steeringGamma,
            oneEuroMinCutoff = t.oneEuroMinCutoff,
            oneEuroBeta = t.oneEuroBeta,
            pauseWhenLaidFlat = t.pauseWhenLaidFlat,
            steeringGain = t.steeringGain
        )
        steeringEngine.gyroAim.configure(
            mode = t.gyroAimMode,
            sensitivityX = t.gyroAimSensitivityX,
            sensitivityY = t.gyroAimSensitivityY,
            deadzoneDps = t.gyroAimDeadzoneDps,
            invertY = t.gyroAimInvertY
        )

        controllerCanvas.bindProfile(profile, session.activeMode)
        if (::systemMonitorView.isInitialized) {
            systemMonitorView.ecoStand.dimBrightnessFloor = t.ecoStandDimBrightness
            applyMonitorEcoBrightness()
        }
        if (::hapticTelemetry.isInitialized) {
            hapticTelemetry.policy.masterIntensity = t.racingHapticIntensity
            hapticTelemetry.policy.shiftTickEnabled = t.racingHapticShiftTick
            hapticTelemetry.policy.wheelLockEnabled = t.racingHapticWheelLock
            hapticTelemetry.policy.kerbRumbleEnabled = t.racingHapticKerb
        }
        if (::f1TelemetryStrip.isInitialized) {
            f1TelemetryStrip.setHudEnabled(session.activeMode == OperatingMode.RACING && t.f1TelemetryHudEnabled)
        }
        applyAmoledDimMode(t.amoledDimMode)
        updateGyroQuickButtonLabel()
        btnProfile.text = profile.name.take(12)
        homeHubView.setActiveProfileName(profile.name)
    }

    private fun sendPhoneClipboardToPcWithToast() {
        val sent = ApexPadRuntime.clipboardSync?.sendPhoneClipboardToPc(transport)
        if (sent.isNullOrEmpty()) {
            Toast.makeText(this, "Phone clipboard is empty.", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Sent clipboard to PC (${sent.length} chars)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyLatestPcClipboardWithToast() {
        val ok = ApexPadRuntime.clipboardSync?.copyLatestPcTextToAndroid() == true
        Toast.makeText(
            this,
            if (ok) "PC text copied to phone clipboard" else "No PC clipboard text yet",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun openUrlInBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            Toast.makeText(this, "Cannot open URL", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onModalDialogStateChanged(open: Boolean) {
        if (open) {
            openDialogCount++
            resetAllActiveInputsFailSafe()
        } else {
            openDialogCount = (openDialogCount - 1).coerceAtLeast(0)
            if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE) {
                applyStickyImmersiveBars()
            }
        }
    }

    private fun openConnectionDialog() {
        SettingsAndProfileDialogs.showConnectionDialog(
            context = this,
            currentHost = transport.targetHost.ifEmpty {
                getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(ApexPadRuntime.KEY_LAST_HOST, "") ?: ""
            },
            currentPort = transport.targetPort,
            currentMode = transport.transportMode,
            activeEmuMode = transport.activeEmulationMode,
            onScanQrRequested = { requestCameraAndOpenQrScanner() },
            onConnectRequested = { host, port, mode ->
                ApexPadRuntime.connectDirect(host, port, mode)
                homeHubView.refreshLiveStatus()
            },
            onEmulationModeSelected = { emuMode -> transport.requestEmulationMode(emuMode) },
            onDialogStateChanged = ::onModalDialogStateChanged
        )
    }

    private fun openProfileDialog() {
        SettingsAndProfileDialogs.showProfileDialog(
            context = this,
            profileManager = profileManager,
            onProfileActivated = { loaded ->
                applyProfileToAllSubsystems(loaded)
                Toast.makeText(this, "Loaded profile: ${loaded.name}", Toast.LENGTH_SHORT).show()
            },
            onDialogStateChanged = ::onModalDialogStateChanged
        )
    }

    private fun openSettingsDialog() {
        SettingsAndProfileDialogs.showSettingsDialog(
            context = this,
            profile = activeProfile,
            isFlipped180 = session.isLandscapeFlipped180,
            onProfileSettingsUpdated = { updated ->
                profileManager.saveProfile(updated)
                applyProfileToAllSubsystems(updated)
                if (session.activeScreen == ModeSessionController.ActiveScreen.PLAY_MODE &&
                    session.activeMode == OperatingMode.TRACKPAD
                ) {
                    updateTrackpadRotateButtonLabels()
                    applyOrientationForCurrentSession()
                }
            },
            onDialogStateChanged = ::onModalDialogStateChanged,
            onOpenNetworkDiagnostics = {
                NetworkDiagnosticsDialog.show(this, ::onModalDialogStateChanged)
            },
            onExportBackupRequested = { launchSafExportBackup() },
            onImportBackupRequested = { launchSafImportBackup() },
            onSyncDeckNowRequested = {
                transport.enqueueConfigSyncJson(streamDeckConfig.toJsonString())
                alertPill.showAlert(
                    key = "deck_sync_tx",
                    severity = AlertPillController.Severity.INFO,
                    message = "Syncing Stream Deck to PC...",
                    cooldownMs = 1_000L,
                    autoDismissMs = 2_600L
                )
            }
        )
    }

    @Suppress("DEPRECATION")
    private fun launchSafExportBackup() {
        try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "SFR_Backup.sfr")
            }
            startActivityForResult(intent, REQ_EXPORT_BACKUP)
        } catch (_: Throwable) {
            Toast.makeText(this, "No document picker available.", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun launchSafImportBackup() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, REQ_IMPORT_BACKUP)
        } catch (_: Throwable) {
            Toast.makeText(this, "No document picker available.", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode != RESULT_OK || data == null) {
                ApexPadRuntime.audioEngine.declineSourceRequest()
                if (::audioBroadcastView.isInitialized) audioBroadcastView.refreshFromRuntime()
                return
            }
            // Mandatory on Android 14+: promote foreground service with MEDIA_PROJECTION BEFORE getMediaProjection!
            ApexPadConnectionService.startOrUpdate(
                this,
                includeMediaPlayback = true,
                includeMediaProjection = true
            )
            mainHandler.postDelayed({
                try {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                    val proj = mpm?.getMediaProjection(resultCode, data)
                    if (proj != null) {
                        val slot = transport.assignedSlot.takeIf { it in 1..4 } ?: 1
                        ApexPadRuntime.audioEngine.startPhoneAsSource(proj, slot)
                        ApexPadRuntime.updateAudioTransportKeepAlive()
                        if (ApexPadRuntime.audioHost.isHosting) {
                            ApexPadRuntime.audioHost.startBroadcastAndInviteAll()
                        }
                        if (::audioBroadcastView.isInitialized) audioBroadcastView.refreshFromRuntime()
                    } else {
                        ApexPadRuntime.audioEngine.declineSourceRequest()
                    }
                } catch (_: Throwable) {
                    ApexPadRuntime.audioEngine.declineSourceRequest()
                }
            }, 150L)
            return
        }
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_BACKUP -> {
                try {
                    val bundle = ConfigBackupManager.MobileBackupBundle(
                        activeProfileId = profileManager.getActiveProfileId(),
                        profiles = profileManager.listProfiles(),
                        streamDeck = streamDeckConfig,
                        lightTheme = ApexTheme.isLightTheme,
                        flipped180 = session.isLandscapeFlipped180
                    )
                    val json = ConfigBackupManager.exportToJson(bundle)
                    contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(json.toByteArray(Charsets.UTF_8))
                    }
                    alertPill.showAlert(
                        key = "backup_export",
                        severity = AlertPillController.Severity.INFO,
                        message = "Backup exported (.sfr)",
                        cooldownMs = 500L,
                        autoDismissMs = 3_000L
                    )
                } catch (_: Throwable) {
                    alertPill.showAlert(
                        key = "backup_export_err",
                        severity = AlertPillController.Severity.WARNING,
                        message = "Failed to write .sfr backup",
                        cooldownMs = 500L,
                        autoDismissMs = 3_500L
                    )
                }
            }
            REQ_IMPORT_BACKUP -> {
                try {
                    val raw = contentResolver.openInputStream(uri)?.use { ins ->
                        ins.readBytes().toString(Charsets.UTF_8)
                    } ?: ""
                    val imported = ConfigBackupManager.importFromJson(raw)
                    if (imported == null) {
                        alertPill.showAlert(
                            key = "backup_import_bad",
                            severity = AlertPillController.Severity.WARNING,
                            message = "Invalid or unsupported .sfr / .apexpad file",
                            cooldownMs = 500L,
                            autoDismissMs = 3_800L
                        )
                        return
                    }
                    for (p in imported.profiles) {
                        profileManager.saveProfile(p)
                    }
                    if (imported.activeProfileId.isNotEmpty()) {
                        profileManager.setActiveProfile(imported.activeProfileId)
                    }
                    activeProfile = profileManager.getActiveProfile()
                    streamDeckConfig = imported.streamDeck
                    streamDeckManager.save(streamDeckConfig)
                    if (::streamDeckView.isInitialized) {
                        streamDeckView.setConfig(streamDeckConfig)
                    }
                    session.setLandscapeFlipped180(imported.flipped180)
                    ApexTheme.setLightTheme(this, imported.lightTheme)
                    applyProfileToAllSubsystems(activeProfile)
                    applyThemeToAllViews()
                    alertPill.showAlert(
                        key = "backup_import_ok",
                        severity = AlertPillController.Severity.INFO,
                        message = "Imported ${imported.profiles.size} profiles & deck",
                        cooldownMs = 500L,
                        autoDismissMs = 3_500L
                    )
                } catch (_: Throwable) {
                    alertPill.showAlert(
                        key = "backup_import_err",
                        severity = AlertPillController.Severity.WARNING,
                        message = "Failed to import .sfr / .apexpad backup",
                        cooldownMs = 500L,
                        autoDismissMs = 3_500L
                    )
                }
            }
        }
    }

    private fun requestCameraAndOpenQrScanner() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openQrScannerDialog()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERMISSION)
        }
    }

    private fun openQrScannerDialog() {
        onModalDialogStateChanged(true)
        val dialog = QrScannerDialog(
            context = this,
            onQrEndpointDecoded = { ip, port ->
                ApexPadRuntime.connectDirectWithQrToken(ip, port, null)
                homeHubView.refreshLiveStatus()
            },
            onClosed = {
                activeQrDialog = null
                onModalDialogStateChanged(false)
            },
            onQrEndpointWithTokenDecoded = { ip, port, qrTokenHex ->
                ApexPadRuntime.connectDirectWithQrToken(ip, port, qrTokenHex)
                alertPill.showAlert(
                    key = "qr_connect",
                    severity = AlertPillController.Severity.INFO,
                    message = if (qrTokenHex != null) "QR Fast-Trust pairing $ip..." else "Connecting to $ip:$port...",
                    cooldownMs = 500L,
                    autoDismissMs = 2_800L
                )
                homeHubView.refreshLiveStatus()
            },
            onRoomQrDecoded = { parsedRoom ->
                ApexPadRuntime.joinRoomFromParsedQr(parsedRoom) { msg ->
                    alertPill.showAlert(
                        key = "room_qr_join",
                        severity = AlertPillController.Severity.INFO,
                        message = msg,
                        cooldownMs = 500L,
                        autoDismissMs = 4_000L
                    )
                }
                homeHubView.refreshLiveStatus()
            }
        )
        activeQrDialog = dialog
        dialog.show()
    }

    private fun makeTopBarButton(label: String, onClick: () -> Unit): Button {
        val pal = ApexTheme.current
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            setTextColor(pal.textPrimary)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(28)
            minimumHeight = dp(28)
            setPadding(dp(9), dp(2), dp(9), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(28)
            ).apply { marginEnd = dp(4) }
            background = GradientDrawable().apply {
                setColor(pal.cardSub)
                setStroke(dp(1), pal.border)
                cornerRadius = dp(7).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun styleToggleButton(btn: Button, active: Boolean, activeColor: Int) {
        val pal = ApexTheme.current
        val bg = btn.background as? GradientDrawable ?: return
        bg.setColor(if (active) activeColor else pal.cardSub)
        bg.setStroke(dp(1), if (active) activeColor else pal.border)
        btn.setTextColor(if (active) pal.onAccent else pal.textPrimary)
    }

    private fun openBluetoothDirectDialog() {
        val bt = ApexPadRuntime.bluetoothHid ?: return
        if (!bt.hasRequiredPermissions()) {
            val perms = bt.requiredRuntimePermissions()
            if (perms.isNotEmpty()) {
                requestPermissions(perms, REQ_BT_PERMISSION)
                return
            }
        }
        if (!bt.isActive) {
            bt.start(bt.lastHostAddress().ifBlank { null })
        }
        val snap = bt.getSnapshot()
        val hosts = bt.listBondedHosts()
        val pal = ApexTheme.current

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = com.apexpad.client.ui.SoftTactileUi.surfaceDrawable(this@MainActivity, pal.card, pal.border, 24f)
        }
        box.addView(TextView(this).apply {
            text = "Bluetooth Direct (No PC App)"
            textSize = 17f
            paint.isFakeBoldText = true
            setTextColor(pal.textPrimary)
        })
        box.addView(TextView(this).apply {
            text = if (snap.connected) "Connected: ${snap.connectedHostName} — Use Trackpad, Keyboard, Remote, PS5 Pad or F1 Wheel directly!"
            else "Status: ${snap.statusMessage}\nPair with 'SFR Controller' in PC/Mac/Linux Bluetooth settings, then tap a host below."
            textSize = 12f
            setTextColor(pal.textSecondary)
            setPadding(0, dp(6), 0, dp(12))
        })

        val dlg = android.app.AlertDialog.Builder(this).setView(box).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)

        box.addView(com.apexpad.client.ui.SoftTactileUi.createTactileButton(
            this, "Make Discoverable (Pair New Host)", primaryAccent = true, capsule = false, textSizeSp = 12.5f
        ) {
            try {
                val disc = Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180)
                }
                startActivity(disc)
            } catch (_: Throwable) {}
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { bottomMargin = dp(8) }
        })

        if (hosts.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "No paired Bluetooth hosts found yet. Tap 'Make Discoverable' above and pair from your PC."
                textSize = 11.5f
                setTextColor(pal.textSecondary)
                setPadding(dp(4), dp(6), dp(4), dp(8))
            })
        } else {
            for (h in hosts.take(6)) {
                val isCur = snap.connected && snap.connectedHostAddress == h.address
                box.addView(com.apexpad.client.ui.SoftTactileUi.createTactileButton(
                    this,
                    if (isCur) "${h.name}  •  Connected ✓" else "Connect: ${h.name}",
                    primaryAccent = false,
                    capsule = false,
                    textSizeSp = 12.5f
                ) {
                    bt.connectToHost(h.address)
                    dlg.dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply { bottomMargin = dp(6) }
                })
            }
        }

        if (snap.active || snap.connected) {
            box.addView(com.apexpad.client.ui.SoftTactileUi.createTactileButton(
                this, "Turn Off Bluetooth Direct", primaryAccent = false, capsule = false, textSizeSp = 12f
            ) {
                bt.stop()
                dlg.dismiss()
                homeHubView.refreshLiveStatus()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply { topMargin = dp(4) }
            })
        }
        dlg.show()
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()

    companion object {
        private const val TOP_BAR_HEIGHT_DP = 40
        private const val REMOTE_MINI_BAR_HEIGHT_DP = 40
        private const val F1_TELEMETRY_STRIP_HEIGHT_DP = 42
        private const val HOME_STATUS_INTERVAL_MS = 250L // ~4Hz ONLY on Home Hub!
        private const val KEYBOARD_ADMIN_CHECK_MS = 500L // ~2Hz ONLY in Keyboard Mode for Admin button visibility
        private const val AUDIO_UI_REFRESH_MS = 200L     // ~5Hz ONLY on Audio Broadcast screen
        private const val REQ_CAMERA_PERMISSION = 401
        private const val REQ_NOTIF_PERMISSION = 402
        private const val REQ_EXPORT_BACKUP = 403
        private const val REQ_IMPORT_BACKUP = 404
        private const val REQ_RECORD_AUDIO = 405
        private const val REQ_MEDIA_PROJECTION = 406
        private const val REQ_NEARBY_WIFI_PERMISSION = 407
        private const val REQ_BT_PERMISSION = 408
        private const val KEY_FLIPPED_180 = "flipped_180"
    }
}
