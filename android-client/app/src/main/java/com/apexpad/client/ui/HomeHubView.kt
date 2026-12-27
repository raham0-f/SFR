package com.apexpad.client.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.apexpad.client.R
import com.apexpad.client.model.OperatingMode
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.network.NetworkProfiler
import com.apexpad.client.network.UdpTransportEngine
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexPalette
import com.apexpad.client.theme.ApexProceduralTextures
import com.apexpad.client.theme.ApexTheme
import kotlin.math.roundToInt

/**
 * SFR v2.8 Tactile Minimalist 4-Tab Home Shell (Parts 1–4 + Addenda 1 & 2).
 *
 * - Strict 4-Color Dual-Accent Theme:
 *     Light ("Ceramic White + Black + Turquoise #00A6B4")
 *     Dark  ("Obsidian Black + White + Bright Red #FF3B47")
 * - Floating/Docked 4-Category Bottom Navigation Bar (Reference Image 2) flanking the
 *   prominent elevated circular Center Quick Action Orb (`+`).
 * - Four distinct zero-GC live charts (one purpose-built per tab!).
 * - Docked `28dp` Elevated Connected Devices & Authority Sheet (Reference Image 1) +
 *   Host-controlled Local-Only Hotspot (`Share My Internet` toggle, default OFF).
 */
class HomeHubView(
    context: Context,
    private val callbacks: Callbacks
) : FrameLayout(context) {

    interface Callbacks {
        fun onModeSelected(mode: OperatingMode)
        fun onOpenEcoDeskStandClicked() {}
        fun onOpenRemoteSheetClicked()
        fun onSendPhoneClipboardClicked()
        fun onCopyPcClipboardClicked()
        fun onOpenPcClipboardUrlClicked(url: String)
        fun onQuickUsbConnectClicked()
        fun onScanQrClicked()
        fun onAutoDiscoverClicked()
        fun onManualConnectClicked()
        fun onWakePcClicked()
        fun onDisconnectClicked()
        fun onRetryVpnRecoveryClicked()
        fun onDiscoveredServerClicked(server: Protocol.DiscoveredServer)
        fun onEmulationModeToggled(modeByte: Byte)
        fun onProfilesClicked()
        fun onSettingsClicked()
        fun onOpenDiagnosticsClicked() {}
        fun onStartStandaloneRoomClicked(shareInternet: Boolean) {}
        fun onStopStandaloneRoomClicked() {}
        fun onShareInternetToggled(shareInternet: Boolean) {}
        fun onOpenHotspotSettingsClicked() {}
        fun onTransferAuthorityDirect(targetDeviceId: Int, targetName: String) {}
        fun onDisconnectPeer(targetDeviceId: Int, targetName: String) {}
        fun onStartDiceChallenge(targetMask: Int) {}
        fun onStartRpsChallenge(targetMask: Int) {}
        fun onOpenBluetoothDirectClicked() {}
        fun onConnectUsbDirectNoAdbClicked() {}
        fun onThemeToggled(newLightTheme: Boolean)
    }

    private data class ModeCardViews(
        val container: LinearLayout,
        val iconBadge: LinearLayout,
        val iconView: VectorIconView,
        val titleView: TextView,
        val subView: TextView
    )

    private val density = resources.displayMetrics.density
    private val grainPaint = Paint()
    private val profilerSnap = NetworkProfiler.Snapshot()
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private val mainScroll: ScrollView
    private val headerBar: LinearLayout
    private val titleText: TextView
    private val profileSubtitle: TextView
    private val themeToggleBtn: ThemeMorphIconButton
    private val latencyPill: LinearLayout
    private val latencyDot: View
    private val latencyDotBg: GradientDrawable
    private val latencyText: TextView

    // Tab containers (switched with 240ms smooth cross-fade + 10dp slide!)
    private val tabHost: FrameLayout
    private val tabPlay: LinearLayout
    private val tabStand: LinearLayout
    private val tabAudio: LinearLayout
    private val tabSettings: LinearLayout
    private var currentTabIndex: Int = BottomNavBarView.TAB_PLAY

    // Bottom Navigation Bar (4 icon tabs + elevated circular Center Quick Action Orb)
    private val bottomNavBar: BottomNavBarView

    // Tab 1 (Play) components
    private val vpnBanner: LinearLayout
    private val vpnTitle: TextView
    private val vpnDesc: TextView
    private val btnVpnRetry: TextView
    private val btnVpnUsb: TextView
    private val wakePcBannerBtn: TextView
    private val quickResumePill: LinearLayout
    private val quickResumeIcon: VectorIconView
    private val quickResumeLabel: TextView
    private val quickResumeChevron: TextView
    private var lastResumeMode: OperatingMode = OperatingMode.CONTROLLER
    val racingTraceChart: RacingTraceChartView
    private val playModeCards = ArrayList<ModeCardViews>(6)
    private val playRosterSheet: ConnectedRosterSheet

    // Tab 2 (Stand) components
    val hardwareCurveChart: HardwareCurveChartView
    private val standModeCards = ArrayList<ModeCardViews>(3)

    // Tab 3 (Audio) components
    val audioWaveChart: AudioEnvelopeWaveView
    private val roomHostCard: LinearLayout
    private val roomHostTitle: TextView
    private val roomHostSub: TextView
    private val shareInternetSwitch: Switch
    private val shareInternetHint: TextView
    private val roomVerifiedModePill: TextView
    private val roomConflictBanner: LinearLayout
    private val roomConflictText: TextView
    private val btnRoomOpenHotspotSettings: TextView
    private var suppressRoomShareSwitch = false
    private val btnStartStopRoom: TextView
    private val btnOpenAudioConsole: TextView
    private val btnJoinRoomQr: TextView
    private val audioRosterSheet: ConnectedRosterSheet

    // Tab 4 (Settings) components
    val linkStabilityChart: LinkStabilityChartView
    private val connCard: LinearLayout
    private val connSectionLabel: TextView
    private val connectionStatusText: TextView
    private val disconnectBtn: TextView
    private val btnQuickUsb: TextView
    private val btnScanQr: TextView
    private val btnScanWifi: TextView
    private val btnManualIp: TextView
    private val btnWakePcSettings: TextView
    private val discoveredContainer: LinearLayout
    private val emuLabel: TextView
    private val btnEmuX360: TextView
    private val btnEmuDs4: TextView
    private val clipCard: LinearLayout
    private val clipSectionLabel: TextView
    private val pcClipPreviewText: TextView
    private val btnSendClip: TextView
    private val btnCopyPcClip: TextView
    private val btnOpenPcUrl: TextView
    private var latestPcUrl: String? = null
    private val settingsToolsCard: LinearLayout
    private val btnProfiles: TextView
    private val btnSettings: TextView
    private val btnDiagnostics: TextView

    // Cached diff state for zero-jank 4Hz refresh
    private var lastBadgeKey: String = ""
    private var lastStatusNote: String = ""
    private var lastVpnBlocked: Boolean = false
    private var lastDiscoveredSnapshot: List<Protocol.DiscoveredServer> = emptyList()
    private var lastEmuMode: Byte = -1
    private var lastConnected: Boolean = false
    private var lastHostingState: Boolean = false

    private val rosterCallbacks = object : ConnectedRosterSheet.Callbacks {
        override fun onTransferAuthorityDirect(targetDeviceId: Int, targetName: String) {
            callbacks.onTransferAuthorityDirect(targetDeviceId, targetName)
        }
        override fun onDisconnectPeer(targetDeviceId: Int, targetName: String) {
            callbacks.onDisconnectPeer(targetDeviceId, targetName)
        }
        override fun onStartDiceChallenge(targetMask: Int) {
            callbacks.onStartDiceChallenge(targetMask)
        }
        override fun onStartRpsChallenge(targetMask: Int) {
            callbacks.onStartRpsChallenge(targetMask)
        }
        override fun onLeaveOwnSession() {
            callbacks.onDisconnectClicked()
        }
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false

        val rootCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // ---- 1. Decluttered Top Header ----
        headerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val brandLogo = ImageView(context).apply {
            setImageResource(R.drawable.ic_apexpad_header)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) }
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleText = TextView(context).apply {
            text = "SFR"
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.04f
        }
        profileSubtitle = TextView(context).apply {
            text = "Profile: PS5 DualSense"
            textSize = 11.5f
        }
        titleCol.addView(titleText)
        titleCol.addView(profileSubtitle)

        // Icon-only Sun <-> Moon morphing button (ZERO text labels!)
        themeToggleBtn = ThemeMorphIconButton(context) { newLight ->
            SoftTactileUi.animateThemeCrossDissolve(this) {
                applyTheme()
            }
            callbacks.onThemeToggled(newLight)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(8) }
        }

        latencyDotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ApexTheme.current.textSecondary)
        }
        latencyDot = View(context).apply {
            background = latencyDotBg
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) }
        }
        latencyText = TextView(context).apply {
            text = "Offline"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
        }
        latencyPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(7), dp(12), dp(7))
            addView(latencyDot)
            addView(latencyText)
            SoftTactileUi.attachPressPhysics(this, hapticOnDown = false)
            setOnClickListener { switchTab(BottomNavBarView.TAB_SETTINGS) }
        }

        headerBar.addView(brandLogo)
        headerBar.addView(titleCol)
        headerBar.addView(themeToggleBtn)
        headerBar.addView(latencyPill)
        rootCol.addView(headerBar)

        // ---- 2. Scrollable 4-Tab Content Area ----
        tabHost = FrameLayout(context).apply {
            setPadding(dp(16), dp(4), dp(16), dp(96))
        }

        // ======== TAB 1: PLAY (Gaming & Input + Docked Connected Devices Sheet) ========
        tabPlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        vpnBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        vpnTitle = TextView(context).apply { text = "VPN Active — Local LAN Bypass"; textSize = 13f; paint.isFakeBoldText = true }
        vpnDesc = TextView(context).apply { text = "Reconnect on physical Wi-Fi or switch to USB ADB."; textSize = 11.5f; setPadding(0, dp(3), 0, dp(8)) }
        val vpnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnVpnRetry = SoftTactileUi.createTactileButton(context, "Retry LAN", capsule = true, textSizeSp = 11.5f) { callbacks.onRetryVpnRecoveryClicked() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(8) }
        }
        btnVpnUsb = SoftTactileUi.createTactileButton(context, "1-Tap USB", primaryAccent = true, capsule = true, textSizeSp = 11.5f) { callbacks.onQuickUsbConnectClicked() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
        }
        vpnRow.addView(btnVpnRetry); vpnRow.addView(btnVpnUsb)
        vpnBanner.addView(vpnTitle); vpnBanner.addView(vpnDesc); vpnBanner.addView(vpnRow)
        tabPlay.addView(vpnBanner)

        wakePcBannerBtn = SoftTactileUi.createTactileButton(context, "Wake PC (Wake-on-LAN)", primaryAccent = false, capsule = true, textSizeSp = 12f) {
            callbacks.onWakePcClicked()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply { bottomMargin = dp(12) }
        }
        tabPlay.addView(wakePcBannerBtn)

        // Sleek Quick Resume Capsule
        quickResumeIcon = VectorIconView(context, VectorIconType.GAMEPAD).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) }
        }
        quickResumeLabel = TextView(context).apply {
            text = "Quick Resume  •  PS5 DualSense"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        quickResumeChevron = TextView(context).apply { text = "›"; textSize = 20f; paint.isFakeBoldText = true }
        quickResumePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
            addView(quickResumeIcon); addView(quickResumeLabel); addView(quickResumeChevron)
            SoftTactileUi.attachPressPhysics(this, hapticOnDown = true)
            setOnClickListener { callbacks.onModeSelected(lastResumeMode) }
        }
        tabPlay.addView(quickResumePill)

        // Chart 1 (Tab 1 Play): Dual-Track Telemetry Ribbon
        racingTraceChart = RacingTraceChartView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(126)).apply {
                bottomMargin = dp(14)
            }
        }
        tabPlay.addView(racingTraceChart)

        // 2-Column Clean Grid strictly for Gaming & Input modes (6 cards = 3 balanced rows)
        val playSpecs = listOf(
            Triple("PS5 Controller", "DualSense + Gyro", VectorIconType.GAMEPAD to { callbacks.onModeSelected(OperatingMode.CONTROLLER) }),
            Triple("F1 Steering", "Physical wheel + HUD", VectorIconType.STEERING_WHEEL to { callbacks.onModeSelected(OperatingMode.RACING) }),
            Triple("PC Trackpad", "3 & 4-finger gestures", VectorIconType.TRACKPAD to { callbacks.onModeSelected(OperatingMode.TRACKPAD) }),
            Triple("PC Keyboard", "IME + 65% Hardware", VectorIconType.KEYBOARD to { callbacks.onModeSelected(OperatingMode.KEYBOARD) }),
            Triple("Stream Deck", "Live two-way tiles", VectorIconType.STREAM_DECK to { callbacks.onModeSelected(OperatingMode.STREAM_DECK) }),
            Triple("Media Remote", "Mic · Vol · Sleep", VectorIconType.REMOTE to { callbacks.onOpenRemoteSheetClicked() })
        )
        for (rowIdx in 0 until 3) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            val left = buildGridModeCard(playSpecs[rowIdx * 2].first, playSpecs[rowIdx * 2].second, playSpecs[rowIdx * 2].third.first, playSpecs[rowIdx * 2].third.second)
            val right = buildGridModeCard(playSpecs[rowIdx * 2 + 1].first, playSpecs[rowIdx * 2 + 1].second, playSpecs[rowIdx * 2 + 1].third.first, playSpecs[rowIdx * 2 + 1].third.second)
            left.container.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) }
            right.container.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(5) }
            playModeCards.add(left); playModeCards.add(right)
            row.addView(left.container); row.addView(right.container)
            tabPlay.addView(row)
        }

        // Reference-Image-1 Docked Elevated Connected Devices Sheet directly underneath!
        playRosterSheet = ConnectedRosterSheet(context, rosterCallbacks).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        tabPlay.addView(playRosterSheet)

        // ======== TAB 2: STAND (Laptop Desk Stand — Monitor, Eco Stand, Window Mirror) ========
        tabStand = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Chart 2 (Tab 2 Stand): Signature Glowing Bezier Area Curve + Peak/Scrub Callout
        hardwareCurveChart = HardwareCurveChartView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(196)).apply {
                bottomMargin = dp(14)
            }
        }
        tabStand.addView(hardwareCurveChart)

        val standSpecs = listOf(
            Triple("Live PC Hardware Monitor", "Full-visual horizontal telemetry (FPS · GPU · VRAM · CPU)", VectorIconType.MONITOR to { callbacks.onModeSelected(OperatingMode.MONITOR) }),
            Triple("Eco Desk Stand", "Ultra-low-battery 1 Hz IPS/AMOLED stand & screen saver", VectorIconType.ECO_STAND to { callbacks.onOpenEcoDeskStandClicked() }),
            Triple("Smart Window Mirror", "Single-window hardware H.264 stream with live touch", VectorIconType.WINDOW_MIRROR to { callbacks.onModeSelected(OperatingMode.WINDOW_MIRROR) })
        )
        for ((title, sub, pair) in standSpecs) {
            val card = buildFullWidthModeCard(title, sub, pair.first, pair.second)
            standModeCards.add(card)
            tabStand.addView(card.container)
        }

        // ======== TAB 3: AUDIO (Multi-Device Audio, Local-Only Room & Authority Manager) ========
        tabAudio = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Chart 3 (Tab 3 Audio): Symmetric Center-Mirrored 36-Capsule Breathing Soundwave
        audioWaveChart = AudioEnvelopeWaveView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(134)).apply {
                bottomMargin = dp(14)
            }
        }
        tabAudio.addView(audioWaveChart)

        // Host Audio Room Card with prominent `Share My Internet` toggle (default OFF = Local-Only!)
        roomHostCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        roomHostTitle = TextView(context).apply {
            text = "Standalone Audio & Authority Room"
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        roomHostSub = TextView(context).apply {
            text = "Stream headphones + offline PTT intercom without any laptop"
            textSize = 11.5f
            setPadding(0, dp(3), 0, dp(12))
        }
        val shareRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val shareCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val shareLbl = TextView(context).apply {
            text = "Share My Internet"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        shareInternetHint = TextView(context).apply {
            text = "OFF (Local-Only): Everyone keeps their own 4G/5G data"
            textSize = 11f
        }
        shareCol.addView(shareLbl); shareCol.addView(shareInternetHint)
        shareInternetSwitch = Switch(context).apply {
            isChecked = ApexPadRuntime.roomShareInternetPref // STRICT DEFAULT: Local-Only (zero internet sharing!)
            setOnCheckedChangeListener { _, checked ->
                if (suppressRoomShareSwitch) return@setOnCheckedChangeListener
                ApexPadRuntime.roomShareInternetPref = checked
                shareInternetHint.text = if (checked) {
                    "ON (Shared Hotspot): Uses system Hotspot to share mobile data"
                } else {
                    "OFF (Local-Only): Everyone keeps their own 4G/5G data"
                }
                callbacks.onShareInternetToggled(checked)
            }
        }
        shareRow.addView(shareCol); shareRow.addView(shareInternetSwitch)

        // Prominent Verified Active Network Mode + Live SSID Badge
        roomVerifiedModePill = TextView(context).apply {
            text = ""
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }

        // Strict Local-Only Conflict Inline Banner + 1-Tap Hotspot Settings Button
        roomConflictBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        roomConflictText = TextView(context).apply {
            text = ""
            textSize = 11.5f
            setPadding(0, 0, 0, dp(8))
        }
        btnRoomOpenHotspotSettings = SoftTactileUi.createTactileButton(context, "Open Hotspot Settings", primaryAccent = false, capsule = true, textSizeSp = 12f) {
            callbacks.onOpenHotspotSettingsClicked()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38))
        }
        roomConflictBanner.addView(roomConflictText)
        roomConflictBanner.addView(btnRoomOpenHotspotSettings)

        val roomBtnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        btnStartStopRoom = SoftTactileUi.createTactileButton(context, "Host Room", primaryAccent = true, capsule = true, textSizeSp = 12.5f) {
            if (ApexPadRuntime.audioHost.isHosting) {
                callbacks.onStopStandaloneRoomClicked()
            } else {
                callbacks.onStartStandaloneRoomClicked(shareInternetSwitch.isChecked)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1.15f).apply { marginEnd = dp(8) }
        }
        btnJoinRoomQr = SoftTactileUi.createTactileButton(context, "Join via QR", primaryAccent = false, capsule = true, textSizeSp = 12.5f) {
            callbacks.onScanQrClicked()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
        }
        roomBtnRow.addView(btnStartStopRoom); roomBtnRow.addView(btnJoinRoomQr)

        btnOpenAudioConsole = SoftTactileUi.createTactileButton(context, "Open Audio Console & Push-to-Talk Intercom", primaryAccent = false, capsule = false, textSizeSp = 12.5f) {
            callbacks.onModeSelected(OperatingMode.AUDIO_BROADCAST)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(10) }
        }

        roomHostCard.addView(roomHostTitle)
        roomHostCard.addView(roomHostSub)
        roomHostCard.addView(shareRow)
        roomHostCard.addView(roomVerifiedModePill)
        roomHostCard.addView(roomConflictBanner)
        roomHostCard.addView(roomBtnRow)
        roomHostCard.addView(btnOpenAudioConsole)
        tabAudio.addView(roomHostCard)

        // Full Interactive Connected Devices & Authority Manager inside Tab 3
        audioRosterSheet = ConnectedRosterSheet(context, rosterCallbacks).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        tabAudio.addView(audioRosterSheet)

        // ======== TAB 4: SETTINGS (Link Stability Oscilloscope, Connection, Clipboard, Tuning) ========
        tabSettings = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Chart 4 (Tab 4 Settings): Corridor Range Band + Micro-Dot Oscilloscope
        linkStabilityChart = LinkStabilityChartView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(138)).apply {
                bottomMargin = dp(14)
            }
        }
        tabSettings.addView(linkStabilityChart)

        // Connection & Controller Card
        connCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        val connHead = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        connSectionLabel = TextView(context).apply {
            text = "Connection & Controller"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        disconnectBtn = SoftTactileUi.createTactileButton(context, "Disconnect", capsule = true, textSizeSp = 11f) {
            callbacks.onDisconnectClicked()
        }.apply {
            visibility = View.GONE
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }
        connHead.addView(connSectionLabel); connHead.addView(disconnectBtn)
        connectionStatusText = TextView(context).apply { text = "Ready to connect"; textSize = 12f; setPadding(0, dp(4), 0, dp(10)) }

        val cRow1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) } }
        btnQuickUsb = SoftTactileUi.createTactileButton(context, "1-Tap USB", primaryAccent = true, textSizeSp = 12f) { callbacks.onQuickUsbConnectClicked() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) } }
        btnScanQr = SoftTactileUi.createTactileButton(context, "Scan QR", textSizeSp = 12f) { callbacks.onScanQrClicked() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f) }
        cRow1.addView(btnQuickUsb); cRow1.addView(btnScanQr)

        val cRow2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) } }
        btnScanWifi = SoftTactileUi.createTactileButton(context, "Find PCs", textSizeSp = 12f) { callbacks.onAutoDiscoverClicked() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) } }
        btnManualIp = SoftTactileUi.createTactileButton(context, "Manual IP", textSizeSp = 12f) { callbacks.onManualConnectClicked() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f) }
        cRow2.addView(btnScanWifi); cRow2.addView(btnManualIp)

        btnWakePcSettings = SoftTactileUi.createTactileButton(context, "Wake PC (Wake-on-LAN)", textSizeSp = 12f) { callbacks.onWakePcClicked() }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply { bottomMargin = dp(8) }
        }
        discoveredContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }

        val emuRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        }
        emuLabel = TextView(context).apply { text = "Virtual Pad:"; textSize = 12f; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        btnEmuX360 = SoftTactileUi.createTactileButton(context, "Xbox 360", capsule = true, textSizeSp = 11f) { callbacks.onEmulationModeToggled(Protocol.EMU_MODE_XBOX360) }.apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        btnEmuDs4 = SoftTactileUi.createTactileButton(context, "DS4", capsule = true, textSizeSp = 11f) { callbacks.onEmulationModeToggled(Protocol.EMU_MODE_DS4) }.apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        emuRow.addView(emuLabel); emuRow.addView(btnEmuX360); emuRow.addView(btnEmuDs4)

        connCard.addView(connHead); connCard.addView(connectionStatusText)
        connCard.addView(cRow1); connCard.addView(cRow2); connCard.addView(btnWakePcSettings)
        connCard.addView(discoveredContainer); connCard.addView(emuRow)
        tabSettings.addView(connCard)

        // Shared Clipboard Card
        clipCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        clipSectionLabel = TextView(context).apply { text = "Shared Clipboard"; textSize = 14.5f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        pcClipPreviewText = TextView(context).apply { text = "Copy text on PC to sync here, or send phone clipboard to PC."; textSize = 12f; setPadding(0, dp(4), 0, dp(10)) }
        val clipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnSendClip = SoftTactileUi.createTactileButton(context, "Send -> PC", primaryAccent = true, capsule = true, textSizeSp = 11.5f) { callbacks.onSendPhoneClipboardClicked() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) }
        }
        btnCopyPcClip = SoftTactileUi.createTactileButton(context, "Copy PC", capsule = true, textSizeSp = 11.5f) { callbacks.onCopyPcClipboardClicked() }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) }
        }
        btnOpenPcUrl = SoftTactileUi.createTactileButton(context, "Open URL", capsule = true, textSizeSp = 11.5f) { latestPcUrl?.let { callbacks.onOpenPcClipboardUrlClicked(it) } }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
        }
        clipRow.addView(btnSendClip); clipRow.addView(btnCopyPcClip); clipRow.addView(btnOpenPcUrl)
        clipCard.addView(clipSectionLabel); clipCard.addView(pcClipPreviewText); clipCard.addView(clipRow)
        tabSettings.addView(clipCard)

        // Tuning, Profiles, Backup & Diagnostics Card
        settingsToolsCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        btnProfiles = SoftTactileUi.createTactileButton(context, "Profiles & Presets", textSizeSp = 13f) { callbacks.onProfilesClicked() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { bottomMargin = dp(8) }
        }
        btnSettings = SoftTactileUi.createTactileButton(context, "Tuning, Curves, Security & .sfr Backup", textSizeSp = 13f) { callbacks.onSettingsClicked() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { bottomMargin = dp(8) }
        }
        btnDiagnostics = SoftTactileUi.createTactileButton(context, "Network Profiler & Diagnostic Log (sfr_diag.log)", textSizeSp = 13f) { callbacks.onOpenDiagnosticsClicked() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
        }
        settingsToolsCard.addView(btnProfiles); settingsToolsCard.addView(btnSettings); settingsToolsCard.addView(btnDiagnostics)
        tabSettings.addView(settingsToolsCard)

        tabHost.addView(tabPlay)
        tabHost.addView(tabStand)
        tabHost.addView(tabAudio)
        tabHost.addView(tabSettings)

        mainScroll = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(tabHost)
        }
        rootCol.addView(mainScroll)
        addView(rootCol)

        // ---- 3. Docked Bottom Navigation Bar with Elevated Center Quick Action Orb ----
        bottomNavBar = BottomNavBarView(
            context = context,
            onTabSelected = { idx -> switchTab(idx) },
            onCenterOrbClicked = { showQuickActionOrbSheet() }
        ).apply {
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(84), Gravity.BOTTOM)
        }
        addView(bottomNavBar)

        applyTheme()
    }

    fun switchTab(newIndex: Int) {
        val targetIdx = newIndex.coerceIn(0, 3)
        if (targetIdx == currentTabIndex) return
        val dir = if (targetIdx > currentTabIndex) 1 else -1
        currentTabIndex = targetIdx
        bottomNavBar.setSelectedTab(targetIdx, notify = false)

        val tabs = arrayOf(tabPlay, tabStand, tabAudio, tabSettings)
        for (i in tabs.indices) {
            if (i == targetIdx) {
                SoftTactileUi.animateTabEnter(tabs[i], directionSign = dir)
            } else {
                tabs[i].visibility = View.GONE
            }
        }
        mainScroll.smoothScrollTo(0, 0)
    }

    private fun showQuickActionOrbSheet() {
        val pal = ApexTheme.current
        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(20))
            background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.border, SoftTactileUi.SHEET_RADIUS_DP, pal.keyBevelTop)
        }
        sheet.addView(TextView(context).apply {
            text = "Quick Connect"
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
            setPadding(0, 0, 0, dp(12))
        })

        val dialog = AlertDialog.Builder(context).setView(sheet).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        fun addSheetOption(title: String, primary: Boolean = false, action: () -> Unit) {
            sheet.addView(SoftTactileUi.createTactileButton(context, title, primaryAccent = primary, capsule = false, textSizeSp = 13f) {
                dialog.dismiss()
                action()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { bottomMargin = dp(8) }
            })
        }

        addSheetOption("Scan QR Code (PC or Audio Room)", primary = true) { callbacks.onScanQrClicked() }
        addSheetOption("Bluetooth Direct (No PC App)") { callbacks.onOpenBluetoothDirectClicked() }
        addSheetOption("USB Direct — Zero-Driver (No ADB)") { callbacks.onConnectUsbDirectNoAdbClicked() }
        addSheetOption("1-Tap Wired USB Connect (ADB / RNDIS)") { callbacks.onQuickUsbConnectClicked() }
        addSheetOption("Auto-Discover Wi-Fi PCs") { callbacks.onAutoDiscoverClicked() }
        addSheetOption("Host Local-Only Audio Room (No Data Shared)") {
            switchTab(BottomNavBarView.TAB_AUDIO)
            callbacks.onStartStandaloneRoomClicked(false)
        }
        addSheetOption("Enter PC IP Manually") { callbacks.onManualConnectClicked() }

        dialog.show()
        SoftTactileUi.animateSheetSlideUp(sheet)
    }

    override fun dispatchDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        canvas.drawColor(pal.bg)
        grainPaint.shader = ApexProceduralTextures.surfaceGrainShader(pal.isLight)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), grainPaint)
        super.dispatchDraw(canvas)
    }

    fun updateRoster(snapshot: ApexPadRuntime.RosterSnapshot) {
        playRosterSheet.updateRoster(snapshot)
        audioRosterSheet.updateRoster(snapshot)
    }

    fun applyTheme() {
        val pal = ApexTheme.current
        setBackgroundColor(pal.bg)
        themeToggleBtn.syncWithThemeImmediate()

        titleText.setTextColor(pal.textPrimary)
        profileSubtitle.setTextColor(pal.textSecondary)
        latencyPill.background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.border, 999f, pal.keyBevelTop)
        SoftTactileUi.clearElevationShadow(latencyPill)
        latencyText.setTextColor(pal.textPrimary)

        vpnBanner.background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.accent, SoftTactileUi.CARD_RADIUS_DP)
        SoftTactileUi.clearElevationShadow(vpnBanner)
        vpnTitle.setTextColor(pal.accent)
        vpnDesc.setTextColor(pal.textSecondary)
        SoftTactileUi.applyTactileButtonStyle(btnVpnRetry, pal, primaryAccent = false, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnVpnUsb, pal, primaryAccent = true, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(wakePcBannerBtn, pal, accentTintStyle = true, capsule = true)

        quickResumePill.background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.accent, 999f, pal.keyBevelTop)
        SoftTactileUi.clearElevationShadow(quickResumePill)
        SoftTactileUi.clearElevationShadow(quickResumeIcon)
        quickResumeIcon.iconColor = pal.accent
        quickResumeLabel.setTextColor(pal.textPrimary)
        quickResumeChevron.setTextColor(pal.accent)

        for (mc in playModeCards + standModeCards) {
            mc.container.background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.border, SoftTactileUi.CARD_RADIUS_DP, pal.keyBevelTop)
            // Zero elevation on standard cards & icon badges (crisp 1dp border in Light Mode — zero corner artifacts!)
            SoftTactileUi.clearElevationShadow(mc.container)
            SoftTactileUi.clearElevationShadow(mc.iconBadge)
            SoftTactileUi.clearElevationShadow(mc.iconView)
            mc.iconBadge.background = SoftTactileUi.surfaceDrawable(context, pal.accentTint, Color.TRANSPARENT, 14f)
            mc.iconView.iconColor = pal.accent
            mc.titleView.setTextColor(pal.textPrimary)
            mc.subView.setTextColor(pal.textSecondary)
        }

        roomHostCard.background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.border, SoftTactileUi.SHEET_RADIUS_DP, pal.keyBevelTop)
        roomHostTitle.setTextColor(pal.textPrimary)
        roomHostSub.setTextColor(pal.textSecondary)
        shareInternetHint.setTextColor(pal.textSecondary)
        roomVerifiedModePill.setTextColor(pal.accent)
        roomVerifiedModePill.background = SoftTactileUi.surfaceDrawable(context, pal.accentTint, pal.accent, SoftTactileUi.BUTTON_RADIUS_DP)
        roomConflictBanner.background = SoftTactileUi.surfaceDrawable(context, pal.cardSub, pal.alertAmber, SoftTactileUi.BUTTON_RADIUS_DP)
        roomConflictText.setTextColor(pal.textPrimary)
        SoftTactileUi.applyTactileButtonStyle(btnRoomOpenHotspotSettings, pal, accentTintStyle = true, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnStartStopRoom, pal, primaryAccent = !lastHostingState, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnJoinRoomQr, pal, primaryAccent = false, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnOpenAudioConsole, pal, accentTintStyle = true, capsule = false)

        connCard.background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.border, SoftTactileUi.SHEET_RADIUS_DP, pal.keyBevelTop)
        connSectionLabel.setTextColor(pal.textPrimary)
        connectionStatusText.setTextColor(pal.textSecondary)
        SoftTactileUi.applyTactileButtonStyle(disconnectBtn, pal, accentTintStyle = true, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnQuickUsb, pal, primaryAccent = true)
        SoftTactileUi.applyTactileButtonStyle(btnScanQr, pal, accentTintStyle = true)
        SoftTactileUi.applyTactileButtonStyle(btnScanWifi, pal)
        SoftTactileUi.applyTactileButtonStyle(btnManualIp, pal)
        SoftTactileUi.applyTactileButtonStyle(btnWakePcSettings, pal, accentTintStyle = true)
        emuLabel.setTextColor(pal.textSecondary)
        refreshEmuToggleColors(pal)

        clipCard.background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.border, SoftTactileUi.CARD_RADIUS_DP, pal.keyBevelTop)
        clipSectionLabel.setTextColor(pal.textPrimary)
        pcClipPreviewText.setTextColor(pal.textSecondary)
        SoftTactileUi.applyTactileButtonStyle(btnSendClip, pal, primaryAccent = true, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnCopyPcClip, pal, accentTintStyle = true, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnOpenPcUrl, pal, capsule = true)

        settingsToolsCard.background = SoftTactileUi.surfaceDrawable(context, pal.card, pal.border, SoftTactileUi.CARD_RADIUS_DP, pal.keyBevelTop)
        SoftTactileUi.applyTactileButtonStyle(btnProfiles, pal)
        SoftTactileUi.applyTactileButtonStyle(btnSettings, pal)
        SoftTactileUi.applyTactileButtonStyle(btnDiagnostics, pal)

        playRosterSheet.applyTheme()
        audioRosterSheet.applyTheme()
        bottomNavBar.applyTheme()

        racingTraceChart.invalidate()
        hardwareCurveChart.invalidate()
        audioWaveChart.invalidate()
        linkStabilityChart.invalidate()

        lastBadgeKey = ""
        lastDiscoveredSnapshot = emptyList()
        refreshLiveStatus()
        invalidate()
    }

    fun setQuickResumeMode(mode: OperatingMode) {
        lastResumeMode = mode
        val (label, icon) = when (mode) {
            OperatingMode.CONTROLLER -> "PS5 DualSense" to VectorIconType.GAMEPAD
            OperatingMode.RACING -> "F1 Steering Wheel" to VectorIconType.STEERING_WHEEL
            OperatingMode.TRACKPAD -> "PC Trackpad" to VectorIconType.TRACKPAD
            OperatingMode.KEYBOARD -> "PC Keyboard" to VectorIconType.KEYBOARD
            OperatingMode.MONITOR -> "PC Hardware Monitor" to VectorIconType.MONITOR
            OperatingMode.STREAM_DECK -> "Stream Deck Mini" to VectorIconType.STREAM_DECK
            OperatingMode.AUDIO_BROADCAST -> "Audio Broadcast" to VectorIconType.AUDIO_BROADCAST
            OperatingMode.WINDOW_MIRROR -> "Window Mirror" to VectorIconType.WINDOW_MIRROR
        }
        quickResumeIcon.iconType = icon
        quickResumeIcon.invalidate()
        quickResumeLabel.text = "Quick Resume  •  $label"
    }

    fun setActiveProfileName(name: String) {
        profileSubtitle.text = "Profile: $name"
    }

    fun updatePcClipboardPreview(text: String, url: String?) {
        latestPcUrl = url
        if (text.isEmpty()) {
            pcClipPreviewText.text = "Copy text on PC to sync here, or send phone clipboard to PC."
            btnCopyPcClip.visibility = View.GONE
            btnOpenPcUrl.visibility = View.GONE
        } else {
            val clean = text.replace('\n', ' ').trim()
            val snippet = if (clean.length > 90) clean.substring(0, 90) + "…" else clean
            pcClipPreviewText.text = "Copied from PC: $snippet"
            btnCopyPcClip.visibility = View.VISIBLE
            btnOpenPcUrl.visibility = if (url != null) View.VISIBLE else View.GONE
        }
    }

    /** Called at ~4 Hz ONLY while Home Hub is visible. Feeds all 4 distinct tab charts cleanly! */
    fun refreshLiveStatus() {
        val pal = ApexTheme.current
        val t = ApexPadRuntime.transport
        val connected = t.isConnected
        val btSnap = ApexPadRuntime.bluetoothHid?.getSnapshot()
        val btConnected = btSnap?.connected == true
        val hosting = ApexPadRuntime.audioHost.isHosting
        val phase = ApexPadRuntime.phase
        val rttTenth = t.rttMsX10
        val lossPct = t.packetLossPerMille / 10f
        val linkStr = when (t.linkBadge) {
            UdpTransportEngine.LinkBadge.USB -> "USB"
            UdpTransportEngine.LinkBadge.WIFI -> "Wi-Fi"
            UdpTransportEngine.LinkBadge.DISCONNECTED -> "Offline"
        }

        val badgeKey = "$connected|$btConnected|${btSnap?.connectedHostName}|$hosting|$phase|$linkStr|${t.assignedSlot}|$rttTenth|${t.packetLossPerMille}|${pal.isLight}"
        if (badgeKey != lastBadgeKey) {
            lastBadgeKey = badgeKey
            when {
                btConnected -> {
                    latencyDotBg.setColor(pal.accent)
                    val hName = btSnap?.connectedHostName?.take(14) ?: "Host"
                    latencyText.text = "BT HID • $hName"
                }
                connected -> {
                    latencyDotBg.setColor(pal.accent)
                    latencyText.text = String.format("P%d • %s • %.1f ms", t.assignedSlot, linkStr, rttTenth / 10f)
                }
                hosting -> {
                    latencyDotBg.setColor(pal.accent)
                    latencyText.text = if (ApexPadRuntime.audioHost.shareInternetMode) "Room (Shared)" else "Room (Local)"
                }
                phase == ApexPadRuntime.ConnectionPhase.PROBING || phase == ApexPadRuntime.ConnectionPhase.RECONNECTING -> {
                    latencyDotBg.setColor(pal.textSecondary)
                    latencyText.text = "Searching…"
                }
                else -> {
                    latencyDotBg.setColor(pal.textSecondary)
                    latencyText.text = "Offline"
                }
            }
        }

        val hostSnap = ApexPadRuntime.audioHost.getSnapshot()
        suppressRoomShareSwitch = true
        val desiredShare = if (hosting) hostSnap.shareInternetMode else ApexPadRuntime.roomShareInternetPref
        if (shareInternetSwitch.isChecked != desiredShare) {
            shareInternetSwitch.isChecked = desiredShare
        }
        shareInternetHint.text = if (desiredShare) {
            "ON (Shared Hotspot): Uses system Hotspot to share mobile data"
        } else {
            "OFF (Local-Only): Everyone keeps their own 4G/5G data"
        }
        suppressRoomShareSwitch = false

        if (hosting && hostSnap.verifiedModeSummary.isNotEmpty()) {
            roomVerifiedModePill.visibility = View.VISIBLE
            roomVerifiedModePill.text = hostSnap.verifiedModeSummary
        } else {
            roomVerifiedModePill.visibility = View.GONE
        }

        val conflictMsg = ApexPadRuntime.localOnlyConflictBannerMsg
        if (!hosting && conflictMsg.isNotEmpty()) {
            roomConflictBanner.visibility = View.VISIBLE
            roomConflictText.text = conflictMsg
        } else {
            roomConflictBanner.visibility = View.GONE
        }

        if (hosting != lastHostingState) {
            lastHostingState = hosting
            btnStartStopRoom.text = if (hosting) "Stop Room" else "Host Room"
            SoftTactileUi.applyTactileButtonStyle(btnStartStopRoom, pal, primaryAccent = !hosting, capsule = true)
        }

        val showWake = (!connected && !hosting && ApexPadRuntime.savedPcMac.isNotEmpty())
        wakePcBannerBtn.visibility = if (showWake) View.VISIBLE else View.GONE
        btnWakePcSettings.visibility = if (showWake) View.VISIBLE else View.GONE

        if (connected != lastConnected) {
            lastConnected = connected
            disconnectBtn.visibility = if (connected) View.VISIBLE else View.GONE
        }

        val note = if (connected) {
            "Connected to ${ApexPadRuntime.connectedPcName.ifEmpty { t.targetHost }} (${t.targetHost}:${t.targetPort}) • Loss ${String.format("%.1f%%", lossPct)}"
        } else {
            ApexPadRuntime.statusNote
        }
        if (note != lastStatusNote) {
            lastStatusNote = note
            connectionStatusText.text = note
        }

        val vpnBlocked = ApexPadRuntime.isVpnActiveNow && !connected && !hosting
        if (vpnBlocked != lastVpnBlocked) {
            lastVpnBlocked = vpnBlocked
            vpnBanner.visibility = if (vpnBlocked) View.VISIBLE else View.GONE
        }

        val emu = t.activeEmulationMode
        if (emu != lastEmuMode) {
            lastEmuMode = emu
            refreshEmuToggleColors(pal)
        }

        val discovered = ApexPadRuntime.discoveredServers
        if (discovered != lastDiscoveredSnapshot) {
            lastDiscoveredSnapshot = discovered
            discoveredContainer.removeAllViews()
            discoveredContainer.visibility = if (discovered.isNotEmpty() && !connected) View.VISIBLE else View.GONE
            for (srv in discovered.take(4)) {
                val btn = SoftTactileUi.createTactileButton(context, "${srv.hostName}  (${srv.ipAddress}:${srv.udpPort})", textSizeSp = 12f) {
                    callbacks.onDiscoveredServerClicked(srv)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply { bottomMargin = dp(6) }
                }
                discoveredContainer.addView(btn)
            }
        }

        // Feed live metrics to the currently visible Tab's dedicated chart (ZERO wasted off-screen draws!)
        val isUsbLink = (t.linkBadge == UdpTransportEngine.LinkBadge.USB)
        t.profiler.fillSnapshot(
            out = profilerSnap,
            isUsb = isUsbLink,
            transportLabel = linkStr,
            interfaceName = "",
            wifiInfoLabel = "",
            vpnStatusLabel = ""
        )
        when (currentTabIndex) {
            BottomNavBarView.TAB_PLAY -> {
                val hzNorm = (profilerSnap.txHz / 250f).coerceIn(0f, 1f)
                val peakStr = if (connected && profilerSnap.txHz > 0) "${profilerSnap.txHz} Hz" else if (connected) "Ready" else "Standby"
                racingTraceChart.pushSample(hzNorm, if (connected) 0.50f else 0.25f, peakStr, isRacing = false)
            }
            BottomNavBarView.TAB_AUDIO -> {
                val snap = ApexPadRuntime.audioEngine.getSnapshot()
                val remotePtt = snap.remotePttSpeaker.isNotEmpty()
                val label = when {
                    remotePtt -> "PTT: ${snap.remotePttSpeaker}"
                    snap.broadcastActive -> if (snap.sourceVuPct > 0) "${snap.sourceVuPct}% RMS" else "LIVE"
                    hosting -> if (ApexPadRuntime.audioHost.shareInternetMode) "SHARED ROOM" else "LOCAL ROOM"
                    else -> "STANDBY"
                }
                audioWaveChart.updateAudioFrame(snap.sourceVuPct, remotePtt || snap.pttLocalActive, label)
            }
            BottomNavBarView.TAB_SETTINGS -> {
                if (connected) {
                    linkStabilityChart.pushSample(profilerSnap.liveRttMs, profilerSnap.jitterMs, profilerSnap.p95RttMs)
                }
            }
        }
    }

    private fun refreshEmuToggleColors(pal: ApexPalette) {
        val isX360 = (lastEmuMode != Protocol.EMU_MODE_DS4)
        SoftTactileUi.applyTactileButtonStyle(btnEmuX360, pal, primaryAccent = isX360, capsule = true)
        SoftTactileUi.applyTactileButtonStyle(btnEmuDs4, pal, primaryAccent = !isX360, capsule = true)
    }

    private fun buildGridModeCard(
        title: String,
        subtitle: String,
        iconType: VectorIconType,
        onClick: () -> Unit
    ): ModeCardViews {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(15), dp(14), dp(15))
            isClickable = true
            isFocusable = true
            SoftTactileUi.attachPressPhysics(this, hapticOnDown = true)
            setOnClickListener { onClick() }
        }
        val iconBadge = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { bottomMargin = dp(10) }
        }
        val iv = VectorIconView(context, iconType).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        }
        iconBadge.addView(iv)
        container.addView(iconBadge)

        val tvTitle = TextView(context).apply {
            text = title
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        }
        val tvSub = TextView(context).apply {
            text = subtitle
            textSize = 11f
            maxLines = 1
            setPadding(0, dp(3), 0, 0)
        }
        container.addView(tvTitle)
        container.addView(tvSub)
        return ModeCardViews(container, iconBadge, iv, tvTitle, tvSub)
    }

    private fun buildFullWidthModeCard(
        title: String,
        subtitle: String,
        icon: VectorIconType,
        onClick: () -> Unit
    ): ModeCardViews {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
            SoftTactileUi.attachPressPhysics(this, hapticOnDown = true)
            setOnClickListener { onClick() }
        }
        val iconBadge = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) }
        }
        val iv = VectorIconView(context, icon).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        }
        iconBadge.addView(iv)
        container.addView(iconBadge)

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(context).apply {
            text = title
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        }
        val tvSub = TextView(context).apply {
            text = subtitle
            textSize = 11.5f
            maxLines = 2
            setPadding(0, dp(3), 0, 0)
        }
        col.addView(tvTitle)
        col.addView(tvSub)
        container.addView(col)
        return ModeCardViews(container, iconBadge, iv, tvTitle, tvSub)
    }
}
