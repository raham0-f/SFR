package com.apexpad.client.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.apexpad.client.audio.AndroidAudioHostEngine
import com.apexpad.client.audio.AudioClientSnapshot
import com.apexpad.client.audio.DiscoveredAudioRoom
import com.apexpad.client.audio.StandaloneHostSnapshot
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexPalette
import com.apexpad.client.theme.ApexProceduralTextures
import com.apexpad.client.theme.ApexTheme
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlin.math.roundToInt

/**
 * Dedicated Audio Broadcast Page (SFR v2.6 — Headphone Ultra-Low-Latency • Opt-In Consent).
 *
 * Supports:
 *  1. PC Hub Broadcast (PC or any connected phone as Reference Source -> accepted phones)
 *  2. Standalone Phone-to-Phone Hotspot Audio Room (ZERO laptop required: Host Room with crisp
 *     ZXing Canvas QR + Guest Room auto-discovery + any connected guest selectable as Source!)
 *
 * Strict 90/10 Monochrome + Turquoise (`#00C2C7` / `#0097A7`), procedural grain, tabular `tnum` digits.
 */
class AudioBroadcastView(
    context: Context,
    private val callbacks: Callbacks
) : ScrollView(context) {

    interface Callbacks {
        fun onApprovePhoneAsSource()
        fun onScanHostQrClicked()
        fun onJoinDiscoveredRoom(room: DiscoveredAudioRoom)
        fun onEnsureRecordAudioPermissionForPtt(): Boolean
        fun onStartStandaloneRoom(shareInternet: Boolean) {}
        fun onStopStandaloneRoom() {}
        fun onOpenHotspotSettings() {}
    }

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val grainPaint = Paint()

    // Explicit Opt-In Consent Banners (Hidden unless INVITED or SOURCE_PENDING)
    private val inviteBanner: LinearLayout
    private val inviteTitle: TextView
    private val btnAcceptInvite: Button
    private val btnDeclineInvite: Button

    private val sourceReqBanner: LinearLayout
    private val sourceReqTitle: TextView
    private val btnAllowSource: Button
    private val btnDenySource: Button

    // Live Broadcast & Headphone Tuning Card
    private val liveCard: LinearLayout
    private val liveHeader: TextView
    private val liveStatusText: TextView
    private val pcAppSourceRow: LinearLayout
    private val btnPcAppSource: Button
    private val btnPcAppRefresh: Button
    private val vuMeterView: LiveVuMeterView
    private val btnJoinOrLeave: Button
    private val btnShareMyAudio: Button
    private val btnHoldToTalk: Button
    private val pttStatusPill: TextView
    private val btnPresetToggle: Button
    private val volLabel: TextView
    private val volSeek: SeekBar
    private val syncLabel: TextView
    private val syncSeek: SeekBar

    // Standalone Phone-to-Phone Hotspot Room Card (Zero Laptop Required!)
    private val standaloneCard: LinearLayout
    private val standaloneHeader: TextView
    private val standaloneSub: TextView
    private val shareInternetSwitch: Switch
    private val shareInternetLabel: TextView
    private val shareInternetSub: TextView
    private val verifiedModeBanner: TextView
    private val conflictBanner: LinearLayout
    private val conflictBannerText: TextView
    private val btnOpenHotspotSettings: Button
    private val btnHostToggle: Button
    private val btnScanRooms: Button
    private val btnScanRoomQr: Button
    private val hostControlsBox: LinearLayout
    private val hostEndpointText: TextView
    private val hostQrView: QrMatrixCanvasView
    private val btnHostInviteAll: Button
    private val btnHostStopBcast: Button
    private val btnHostShareAudio: Button
    private var suppressShareSwitch = false
    private val hostGuestsContainer: LinearLayout
    private val discoveredRoomsContainer: LinearLayout

    private var suppressSeek = false
    private var scanningRooms = false
    private var discoveredRooms: List<DiscoveredAudioRoom> = emptyList()
    private var lastRenderedQr: String = ""

    init {
        isFillViewport = true
        setWillNotDraw(false)

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(28))
        }

        // ====================================================================
        // 1. EXPLICIT OPT-IN RECEIVE CONSENT BANNER
        // ====================================================================
        inviteBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        inviteTitle = TextView(context).apply {
            text = "PC wants to share live audio"
            textSize = 13.5f
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, dp(8))
        }
        val invRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnAcceptInvite = makeRowButton("Accept Audio") {
            ApexPadRuntime.audioEngine.acceptReceive()
            ApexPadRuntime.updateAudioTransportKeepAlive()
            refreshFromRuntime()
        }
        btnDeclineInvite = makeRowButton("Decline", isLast = true) {
            ApexPadRuntime.audioEngine.declineOrLeaveReceive()
            ApexPadRuntime.updateAudioTransportKeepAlive()
            refreshFromRuntime()
        }
        invRow.addView(btnAcceptInvite)
        invRow.addView(btnDeclineInvite)
        inviteBanner.addView(inviteTitle)
        inviteBanner.addView(invRow)
        content.addView(inviteBanner)

        // ====================================================================
        // 2. EXPLICIT REFERENCE SOURCE CONSENT BANNER
        // ====================================================================
        sourceReqBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        sourceReqTitle = TextView(context).apply {
            text = "Host requests to broadcast audio from this device"
            textSize = 13.5f
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, dp(8))
        }
        val srcReqRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnAllowSource = makeRowButton("Allow Sharing") {
            callbacks.onApprovePhoneAsSource()
        }
        btnDenySource = makeRowButton("Deny", isLast = true) {
            ApexPadRuntime.audioEngine.declineSourceRequest()
            ApexPadRuntime.updateAudioTransportKeepAlive()
            refreshFromRuntime()
        }
        srcReqRow.addView(btnAllowSource)
        srcReqRow.addView(btnDenySource)
        sourceReqBanner.addView(sourceReqTitle)
        sourceReqBanner.addView(srcReqRow)
        content.addView(sourceReqBanner)

        // ====================================================================
        // 3. HEADPHONE AUDIO BROADCAST & SYNC TUNING CARD
        // ====================================================================
        liveCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        liveHeader = TextView(context).apply {
            text = "HEADPHONE AUDIO BROADCAST  (48 kHz STEREO)"
            textSize = 11f
            letterSpacing = 0.06f
            paint.isFakeBoldText = true
        }
        liveStatusText = TextView(context).apply {
            text = "State: Idle  •  Waiting for Host invite or tap Join"
            textSize = 12.5f
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(8))
        }
        // v2.9 Per-App Windows Audio Capture Source Picker (0x1D — Reference only when connected to PC Hub)
        pcAppSourceRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        btnPcAppSource = Button(context).apply {
            text = "PC Source: All System Audio ▾"
            isAllCaps = false
            textSize = 11.5f
            paint.isFakeBoldText = true
            minHeight = dp(34)
            minimumHeight = dp(34)
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) }
            setOnClickListener { showPcAudioAppPickerDialog() }
        }
        btnPcAppRefresh = Button(context).apply {
            text = "Refresh"
            isAllCaps = false
            textSize = 11f
            minHeight = dp(34)
            minimumHeight = dp(34)
            layoutParams = LinearLayout.LayoutParams(dp(74), dp(36))
            setOnClickListener { ApexPadRuntime.requestWindowsAudioApps() }
        }
        pcAppSourceRow.addView(btnPcAppSource)
        pcAppSourceRow.addView(btnPcAppRefresh)

        vuMeterView = LiveVuMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(22)
            ).apply { bottomMargin = dp(10) }
        }

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        btnJoinOrLeave = makeRowButton("Join Broadcast") {
            val st = ApexPadRuntime.audioEngine.getSnapshot().participantState
            if (st == Protocol.AUDIO_STATE_ACCEPTED) {
                ApexPadRuntime.audioEngine.declineOrLeaveReceive()
            } else {
                ApexPadRuntime.audioEngine.acceptReceive()
            }
            ApexPadRuntime.updateAudioTransportKeepAlive()
            refreshFromRuntime()
        }
        btnShareMyAudio = makeRowButton("Share Phone Audio", isLast = true) {
            val st = ApexPadRuntime.audioEngine.getSnapshot().participantState
            if (st == Protocol.AUDIO_STATE_SOURCE_ACTIVE) {
                ApexPadRuntime.audioEngine.stopPhoneAsSource()
                ApexPadRuntime.updateAudioTransportKeepAlive()
                refreshFromRuntime()
            } else {
                callbacks.onApprovePhoneAsSource()
            }
        }
        actionRow.addView(btnJoinOrLeave)
        actionRow.addView(btnShareMyAudio)

        // v2.7 Offline Local Intercom — Hold-to-Talk (PTT) + Auto-Ducking
        btnHoldToTalk = Button(context).apply {
            text = "HOLD TO TALK  (INTERCOM • AUTO-DUCK)"
            isAllCaps = false
            textSize = 12f
            paint.isFakeBoldText = true
            minHeight = dp(42)
            minimumHeight = dp(42)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        if (callbacks.onEnsureRecordAudioPermissionForPtt()) {
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            ApexPadRuntime.audioEngine.startPttCapture(ApexPadRuntime.transport.assignedSlot.coerceAtLeast(1))
                            refreshFromRuntime()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        ApexPadRuntime.audioEngine.stopPttCapture()
                        refreshFromRuntime()
                        true
                    }
                    else -> true
                }
            }
        }
        pttStatusPill = TextView(context).apply {
            text = ""
            textSize = 11.5f
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        btnPresetToggle = Button(context).apply {
            text = "Buffer: Ultra-Low Headphone (20 ms)"
            isAllCaps = false
            textSize = 11.5f
            paint.isFakeBoldText = true
            minHeight = dp(34)
            minimumHeight = dp(34)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setOnClickListener {
                val cur = ApexPadRuntime.audioEngine.getSnapshot().ultraLowLatency20ms
                ApexPadRuntime.audioEngine.setUltraLowLatencyPreset(!cur)
                if (ApexPadRuntime.audioHost.isHosting) {
                    ApexPadRuntime.audioHost.setUltraLowLatencyPreset(!cur)
                }
                refreshFromRuntime()
            }
        }

        volLabel = TextView(context).apply {
            text = "Headphone Volume: 100%"
            textSize = 12f
            fontFeatureSettings = "tnum"
        }
        volSeek = SeekBar(context).apply {
            max = 100
            progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (suppressSeek || !fromUser) return
                    volLabel.text = "Headphone Volume: $progress%"
                    ApexPadRuntime.audioEngine.setLocalVolume(progress)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        syncLabel = TextView(context).apply {
            text = "Lip-Sync / Earbud Offset: +0 ms"
            textSize = 12f
            fontFeatureSettings = "tnum"
            setPadding(0, dp(6), 0, 0)
        }
        syncSeek = SeekBar(context).apply {
            max = 300 // 0..300 -> -150..+150 ms
            progress = 150
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (suppressSeek || !fromUser) return
                    val ms = progress - 150
                    val sign = if (ms >= 0) "+" else ""
                    syncLabel.text = "Lip-Sync / Earbud Offset: $sign${ms} ms"
                    ApexPadRuntime.audioEngine.setSyncOffsetMs(ms)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        liveCard.addView(liveHeader)
        liveCard.addView(liveStatusText)
        liveCard.addView(pcAppSourceRow)
        liveCard.addView(vuMeterView)
        liveCard.addView(actionRow)
        liveCard.addView(btnHoldToTalk)
        liveCard.addView(pttStatusPill)
        liveCard.addView(btnPresetToggle)
        liveCard.addView(volLabel)
        liveCard.addView(volSeek)
        liveCard.addView(syncLabel)
        liveCard.addView(syncSeek)
        content.addView(liveCard)

        // ====================================================================
        // 4. STANDALONE PHONE-TO-PHONE HOTSPOT AUDIO ROOM (NO LAPTOP NEEDED!)
        // ====================================================================
        standaloneCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        standaloneHeader = TextView(context).apply {
            text = "STANDALONE HOTSPOT ROOM  (NO LAPTOP REQUIRED)"
            textSize = 11f
            letterSpacing = 0.06f
            paint.isFakeBoldText = true
        }
        standaloneSub = TextView(context).apply {
            text = "Host an offline Local-Only SFR Room (0% mobile data shared) or opt-in to share System Hotspot."
            textSize = 11.5f
            setPadding(0, dp(4), 0, dp(8))
        }

        // Live Share My Internet toggle (synced with Home Hub Tab 3; flipping while active restarts cleanly!)
        val shareRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val shareCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        shareInternetLabel = TextView(context).apply {
            text = "Share My Internet"
            textSize = 13f
            paint.isFakeBoldText = true
        }
        shareInternetSub = TextView(context).apply {
            text = "OFF (Local-Only): Zero Host mobile data shared"
            textSize = 11f
        }
        shareCol.addView(shareInternetLabel)
        shareCol.addView(shareInternetSub)
        shareInternetSwitch = Switch(context).apply {
            isChecked = ApexPadRuntime.roomShareInternetPref
            setOnCheckedChangeListener { _, checked ->
                if (suppressShareSwitch) return@setOnCheckedChangeListener
                ApexPadRuntime.roomShareInternetPref = checked
                shareInternetSub.text = if (checked) {
                    "ON (Shared Hotspot): Uses system Hotspot internet"
                } else {
                    "OFF (Local-Only): Zero Host mobile data shared"
                }
                if (ApexPadRuntime.audioHost.isHosting) {
                    callbacks.onStartStandaloneRoom(checked)
                }
            }
        }
        shareRow.addView(shareCol)
        shareRow.addView(shareInternetSwitch)

        // Prominent Verified Active Network Mode + Live SSID Pill
        verifiedModeBanner = TextView(context).apply {
            text = ""
            textSize = 11.5f
            paint.isFakeBoldText = true
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        // Strict Local-Only Conflict Inline Banner + 1-Tap Hotspot Settings Button
        conflictBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        conflictBannerText = TextView(context).apply {
            text = ""
            textSize = 11.5f
            setPadding(0, 0, 0, dp(8))
        }
        btnOpenHotspotSettings = makeRowButton("Open Hotspot Settings", isLast = true) {
            callbacks.onOpenHotspotSettings()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36))
        }
        conflictBanner.addView(conflictBannerText)
        conflictBanner.addView(btnOpenHotspotSettings)

        val standRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        btnHostToggle = makeRowButton("Host Room") {
            if (ApexPadRuntime.audioHost.isHosting) {
                callbacks.onStopStandaloneRoom()
                ApexPadRuntime.audioEngine.stopPhoneAsSource()
            } else {
                callbacks.onStartStandaloneRoom(shareInternetSwitch.isChecked)
            }
            ApexPadRuntime.updateAudioTransportKeepAlive()
            refreshFromRuntime()
        }
        btnScanRooms = makeRowButton("Find Rooms") {
            triggerScanNearbyRooms()
        }
        btnScanRoomQr = makeRowButton("Scan QR", isLast = true) {
            callbacks.onScanHostQrClicked()
        }
        standRow.addView(btnHostToggle)
        standRow.addView(btnScanRooms)
        standRow.addView(btnScanRoomQr)

        // Active Host Room Panel (QR + Guests + Opt-In Controls)
        hostControlsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        hostEndpointText = TextView(context).apply {
            text = "Host Endpoint: --"
            textSize = 12f
            paint.isFakeBoldText = true
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(8))
        }
        hostQrView = QrMatrixCanvasView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(168), dp(168)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        }
        val hostActRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        btnHostInviteAll = makeRowButton("Invite All") {
            ApexPadRuntime.audioHost.startBroadcastAndInviteAll()
            refreshFromRuntime()
        }
        btnHostShareAudio = makeRowButton("Share My Audio") {
            callbacks.onApprovePhoneAsSource()
        }
        btnHostStopBcast = makeRowButton("Stop", isLast = true) {
            ApexPadRuntime.audioHost.stopBroadcast()
            ApexPadRuntime.audioEngine.stopPhoneAsSource()
            refreshFromRuntime()
        }
        hostActRow.addView(btnHostInviteAll)
        hostActRow.addView(btnHostShareAudio)
        hostActRow.addView(btnHostStopBcast)

        hostGuestsContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        hostControlsBox.addView(hostEndpointText)
        hostControlsBox.addView(hostQrView)
        hostControlsBox.addView(hostActRow)
        hostControlsBox.addView(hostGuestsContainer)

        discoveredRoomsContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        standaloneCard.addView(standaloneHeader)
        standaloneCard.addView(standaloneSub)
        standaloneCard.addView(shareRow)
        standaloneCard.addView(verifiedModeBanner)
        standaloneCard.addView(conflictBanner)
        standaloneCard.addView(standRow)
        standaloneCard.addView(hostControlsBox)
        standaloneCard.addView(discoveredRoomsContainer)
        content.addView(standaloneCard)

        addView(content)
        applyTheme()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        canvas.drawColor(pal.bg)
        grainPaint.shader = ApexProceduralTextures.surfaceGrainShader(pal.isLight)
        canvas.drawRect(scrollX.toFloat(), scrollY.toFloat(), (scrollX + width).toFloat(), (scrollY + height).toFloat(), grainPaint)
        super.dispatchDraw(canvas)
    }

    fun applyTheme() {
        val pal = ApexTheme.current
        setBackgroundColor(pal.bg)

        inviteBanner.background = roundedBox(pal.card, pal.accent, 12)
        inviteTitle.setTextColor(pal.textPrimary)
        stylePrimaryBtn(btnAcceptInvite, pal)
        styleNeutralBtn(btnDeclineInvite, pal, pal.alertCrimson)

        sourceReqBanner.background = roundedBox(pal.card, pal.alertAmber, 12)
        sourceReqTitle.setTextColor(pal.textPrimary)
        stylePrimaryBtn(btnAllowSource, pal)
        styleNeutralBtn(btnDenySource, pal, pal.alertCrimson)

        liveCard.background = roundedBox(pal.card, pal.border, 14)
        liveHeader.setTextColor(pal.accent)
        liveStatusText.setTextColor(pal.textSecondary)
        styleNeutralBtn(btnPcAppSource, pal, pal.accent)
        styleNeutralBtn(btnPcAppRefresh, pal)
        volLabel.setTextColor(pal.textPrimary)
        syncLabel.setTextColor(pal.textPrimary)
        styleNeutralBtn(btnPresetToggle, pal, pal.accent)

        standaloneCard.background = roundedBox(pal.card, pal.border, 14)
        standaloneHeader.setTextColor(pal.accent)
        standaloneSub.setTextColor(pal.textSecondary)
        shareInternetLabel.setTextColor(pal.textPrimary)
        shareInternetSub.setTextColor(pal.textSecondary)
        verifiedModeBanner.setTextColor(pal.accent)
        verifiedModeBanner.background = roundedBox(pal.accentTint, pal.accent, 10)
        conflictBanner.background = roundedBox(pal.cardSub, pal.alertAmber, 10)
        conflictBannerText.setTextColor(pal.textPrimary)
        styleNeutralBtn(btnOpenHotspotSettings, pal, pal.alertAmber)
        hostEndpointText.setTextColor(pal.textPrimary)
        styleNeutralBtn(btnScanRooms, pal)
        styleNeutralBtn(btnScanRoomQr, pal, pal.accent)
        stylePrimaryBtn(btnHostInviteAll, pal)
        styleNeutralBtn(btnHostShareAudio, pal, pal.accent)
        styleNeutralBtn(btnHostStopBcast, pal, pal.alertCrimson)

        refreshFromRuntime()
        invalidate()
    }

    fun refreshFromRuntime() {
        val pal = ApexTheme.current
        val snap: AudioClientSnapshot = ApexPadRuntime.audioEngine.getSnapshot()
        val hostSnap: StandaloneHostSnapshot = ApexPadRuntime.audioHost.getSnapshot()

        // 1. Explicit Opt-In Banners
        val pcConnected = ApexPadRuntime.transport.isConnected && !hostSnap.hosting
        if (pcConnected) {
            pcAppSourceRow.visibility = View.VISIBLE
            val appSnap = ApexPadRuntime.latestAudioApps
            val isRef = ApexPadRuntime.latestRoster.amIAuthority || ApexPadRuntime.latestRoster.entries.isEmpty()
            btnPcAppSource.text = "PC Source: ${appSnap.selectedAppName} ▾"
            btnPcAppSource.isEnabled = isRef
            btnPcAppSource.alpha = if (isRef) 1.0f else 0.55f
        } else {
            pcAppSourceRow.visibility = View.GONE
        }

        if (snap.participantState == Protocol.AUDIO_STATE_INVITED) {
            inviteBanner.visibility = View.VISIBLE
            inviteTitle.text = "${snap.invitedByLabel.ifBlank { "Host" }} wants to share live audio"
        } else {
            inviteBanner.visibility = View.GONE
        }

        if (snap.participantState == Protocol.AUDIO_STATE_SOURCE_PENDING) {
            sourceReqBanner.visibility = View.VISIBLE
            sourceReqTitle.text = "${snap.sourceRequestHostLabel.ifBlank { "Host" }} requests to share this phone's audio"
        } else {
            sourceReqBanner.visibility = View.GONE
        }

        // 2. Live Status + VU + Sliders
        val stateName = when (snap.participantState) {
            Protocol.AUDIO_STATE_INVITED -> "Invited (Awaiting Your Approval)"
            Protocol.AUDIO_STATE_ACCEPTED -> "Listening (${snap.sourceLabel})"
            Protocol.AUDIO_STATE_DECLINED -> "Declined (0 audio frames)"
            Protocol.AUDIO_STATE_SOURCE_PENDING -> "Source Requested"
            Protocol.AUDIO_STATE_SOURCE_ACTIVE -> "Sharing This Phone's Audio"
            else -> if (hostSnap.hosting) "Hosting Hotspot Room" else "Idle"
        }
        val drmSuffix = if (snap.drmSilentDetected) "  •  DRM Silent" else ""
        liveStatusText.text = "$stateName$drmSuffix"
        vuMeterView.updateLevel(
            snap.sourceVuPct,
            active = snap.broadcastActive || snap.participantState == Protocol.AUDIO_STATE_ACCEPTED ||
                snap.participantState == Protocol.AUDIO_STATE_SOURCE_ACTIVE
        )

        val listening = (snap.participantState == Protocol.AUDIO_STATE_ACCEPTED)
        btnJoinOrLeave.text = if (listening) "Leave Audio" else "Join Broadcast"
        if (listening) styleNeutralBtn(btnJoinOrLeave, pal, pal.alertCrimson) else stylePrimaryBtn(btnJoinOrLeave, pal)

        val sharing = (snap.participantState == Protocol.AUDIO_STATE_SOURCE_ACTIVE)
        btnShareMyAudio.text = if (sharing) "Stop Sharing" else "Share Phone Audio"
        if (sharing) styleNeutralBtn(btnShareMyAudio, pal, pal.alertAmber) else styleNeutralBtn(btnShareMyAudio, pal, pal.accent)

        // v2.7 Hold-to-Talk Intercom button & active speaker indicator
        if (snap.pttLocalActive) {
            btnHoldToTalk.text = "TALKING LIVE...  (RELEASE TO STOP)"
            stylePrimaryBtn(btnHoldToTalk, pal)
        } else {
            btnHoldToTalk.text = "HOLD TO TALK  (INTERCOM • AUTO-DUCK)"
            styleNeutralBtn(btnHoldToTalk, pal, pal.accent)
        }
        if (snap.remotePttSpeaker.isNotBlank()) {
            pttStatusPill.visibility = View.VISIBLE
            pttStatusPill.text = "INTERCOM: ${snap.remotePttSpeaker} speaking..."
            pttStatusPill.setTextColor(pal.accent)
            pttStatusPill.background = roundedBox(pal.cardSub, pal.accent, 8)
        } else {
            pttStatusPill.visibility = View.GONE
        }

        btnPresetToggle.text = if (snap.ultraLowLatency20ms) {
            "Buffer: Ultra-Low Headphone (20 ms)"
        } else {
            "Buffer: Balanced Stability (40 ms)"
        }

        suppressSeek = true
        volSeek.progress = snap.localVolumePct
        volLabel.text = "Headphone Volume: ${snap.localVolumePct}%"
        syncSeek.progress = (snap.syncOffsetMs + 150).coerceIn(0, 300)
        val sign = if (snap.syncOffsetMs >= 0) "+" else ""
        syncLabel.text = "Lip-Sync / Earbud Offset: $sign${snap.syncOffsetMs} ms"
        suppressSeek = false

        // 3. Standalone Host Room Section (Strict Verified Active Mode + Conflict Banner)
        suppressShareSwitch = true
        val desiredShare = if (hostSnap.hosting) hostSnap.shareInternetMode else ApexPadRuntime.roomShareInternetPref
        if (shareInternetSwitch.isChecked != desiredShare) {
            shareInternetSwitch.isChecked = desiredShare
        }
        shareInternetSub.text = if (desiredShare) {
            "ON (Shared Hotspot): Uses system Hotspot internet"
        } else {
            "OFF (Local-Only): Zero Host mobile data shared"
        }
        suppressShareSwitch = false

        val conflictMsg = ApexPadRuntime.localOnlyConflictBannerMsg
        if (conflictMsg.isNotEmpty() && !hostSnap.hosting) {
            conflictBanner.visibility = View.VISIBLE
            conflictBannerText.text = conflictMsg
        } else {
            conflictBanner.visibility = View.GONE
        }

        btnHostToggle.text = if (hostSnap.hosting) "Stop Host" else "Host Room"
        if (hostSnap.hosting) styleNeutralBtn(btnHostToggle, pal, pal.alertCrimson) else stylePrimaryBtn(btnHostToggle, pal)

        if (hostSnap.hosting) {
            verifiedModeBanner.visibility = View.VISIBLE
            verifiedModeBanner.text = hostSnap.verifiedModeSummary
            hostControlsBox.visibility = View.VISIBLE
            hostEndpointText.text = "Room IP: ${hostSnap.hostIp}:${hostSnap.port}  •  Scan QR on friend's phone"
            if (hostSnap.qrPayload != lastRenderedQr) {
                lastRenderedQr = hostSnap.qrPayload
                hostQrView.setPayload(hostSnap.qrPayload)
            }
            rebuildHostGuestRows(hostSnap, pal)
        } else {
            verifiedModeBanner.visibility = View.GONE
            hostControlsBox.visibility = View.GONE
            lastRenderedQr = ""
        }

        rebuildDiscoveredRoomRows(pal)
    }

    private fun triggerScanNearbyRooms() {
        if (scanningRooms) return
        scanningRooms = true
        btnScanRooms.text = "Scanning..."
        Thread({
            val found = AndroidAudioHostEngine.scanNearbyRooms(timeoutMs = 1500)
            mainHandler.post {
                scanningRooms = false
                btnScanRooms.text = "Find Rooms"
                discoveredRooms = found
                refreshFromRuntime()
            }
        }, "SFR-AudioScan").start()
    }

    private fun rebuildHostGuestRows(hostSnap: StandaloneHostSnapshot, pal: ApexPalette) {
        hostGuestsContainer.removeAllViews()
        if (hostSnap.guests.isEmpty()) {
            hostGuestsContainer.addView(TextView(context).apply {
                text = "Waiting for phones to scan QR or tap Find Rooms on your Hotspot..."
                textSize = 11.5f
                setTextColor(pal.textSecondary)
                setPadding(0, dp(4), 0, dp(4))
            })
            return
        }
        for (g in hostSnap.guests) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = roundedBox(pal.cardSub, if (g.state == Protocol.AUDIO_STATE_ACCEPTED) pal.accent else pal.border, 9)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val badge = when (g.state) {
                Protocol.AUDIO_STATE_ACCEPTED -> "Listening"
                Protocol.AUDIO_STATE_INVITED -> "Invited..."
                Protocol.AUDIO_STATE_DECLINED -> "Declined"
                Protocol.AUDIO_STATE_SOURCE_PENDING -> "Awaiting Src"
                Protocol.AUDIO_STATE_SOURCE_ACTIVE -> "Source Active"
                else -> "Connected"
            }
            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(context).apply {
                text = g.displayName
                textSize = 12.5f
                paint.isFakeBoldText = true
                setTextColor(pal.textPrimary)
            })
            infoCol.addView(TextView(context).apply {
                text = "$badge  •  Vol ${g.volumePct}%"
                textSize = 11f
                fontFeatureSettings = "tnum"
                setTextColor(if (g.state == Protocol.AUDIO_STATE_ACCEPTED) pal.accent else pal.textSecondary)
            })
            row.addView(infoCol)

            row.addView(makeCompactPill("Invite", pal) {
                ApexPadRuntime.audioHost.inviteGuest(g.deviceId)
                refreshFromRuntime()
            })
            row.addView(makeCompactPill("Source", pal, accent = (hostSnap.referenceSourceId == g.deviceId)) {
                ApexPadRuntime.audioHost.requestGuestAsSource(g.deviceId)
                refreshFromRuntime()
            })
            hostGuestsContainer.addView(row)
        }
    }

    private fun rebuildDiscoveredRoomRows(pal: ApexPalette) {
        discoveredRoomsContainer.removeAllViews()
        for (room in discoveredRooms) {
            discoveredRoomsContainer.addView(Button(context).apply {
                text = "Join Room: ${room.roomName}  (${room.hostIp}:${room.port})"
                isAllCaps = false
                textSize = 12f
                fontFeatureSettings = "tnum"
                setTextColor(pal.textPrimary)
                background = roundedBox(pal.cardSub, pal.accent, 9)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
                setOnClickListener { callbacks.onJoinDiscoveredRoom(room) }
            })
        }
    }

    private fun makeRowButton(label: String, isLast: Boolean = false, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            paint.isFakeBoldText = true
            minHeight = dp(36)
            minimumHeight = dp(36)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (!isLast) marginEnd = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeCompactPill(label: String, pal: ApexPalette, accent: Boolean = false, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 10.5f
            paint.isFakeBoldText = true
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(28)
            minimumHeight = dp(28)
            setPadding(dp(9), dp(2), dp(9), dp(2))
            setTextColor(if (accent) pal.onAccent else pal.textPrimary)
            background = roundedBox(if (accent) pal.accent else pal.card, if (accent) pal.accent else pal.border, 7)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(5) }
            setOnClickListener { onClick() }
        }
    }

    private fun showPcAudioAppPickerDialog() {
        ApexPadRuntime.requestWindowsAudioApps()
        val snap = ApexPadRuntime.latestAudioApps
        val entries = snap.entries
        val labels = entries.map { e ->
            val mark = if (e.pid == snap.selectedPid) " ✓" else ""
            if (e.pid == 0L) "${e.appName}$mark" else "${e.appName} (PID ${e.pid})$mark"
        }.toTypedArray()
        android.app.AlertDialog.Builder(context)
            .setTitle(
                if (snap.loopbackSupported) "Windows Audio Capture Source"
                else "Windows Audio Capture (Win10 20348+ required)"
            )
            .setItems(labels) { _, which ->
                val picked = entries.getOrNull(which) ?: return@setItems
                ApexPadRuntime.selectWindowsAudioApp(picked.pid)
                btnPcAppSource.text = "PC Source: ${picked.appName} ▾"
            }
            .setNeutralButton("Refresh") { _, _ -> ApexPadRuntime.requestWindowsAudioApps() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun stylePrimaryBtn(btn: Button, pal: ApexPalette) {
        btn.setTextColor(pal.onAccent)
        btn.background = roundedBox(pal.accent, pal.accent, 9)
    }

    private fun styleNeutralBtn(btn: Button, pal: ApexPalette, stroke: Int = pal.border) {
        btn.setTextColor(pal.textPrimary)
        btn.background = roundedBox(pal.cardSub, stroke, 9)
    }

    private fun roundedBox(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()

    // ========================================================================
    // Zero-GC Live Turquoise Audio VU Meter Bar
    // ========================================================================
    private class LiveVuMeterView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10.5f * density
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
            fontFeatureSettings = "tnum"
        }
        private val rect = RectF()
        private val fillRect = RectF()

        private var levelPct: Int = 0
        private var isActive: Boolean = false

        fun updateLevel(pct: Int, active: Boolean) {
            val c = pct.coerceIn(0, 100)
            if (c != levelPct || active != isActive) {
                levelPct = c
                isActive = active
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val pal = ApexTheme.current
            val w = width.toFloat()
            val h = height.toFloat()
            val r = 6f * density
            rect.set(1f, 1f, w - 1f, h - 1f)

            bgPaint.color = pal.cardSub
            canvas.drawRoundRect(rect, r, r, bgPaint)

            if (isActive && levelPct > 0) {
                val fillW = ((w - 4f) * (levelPct / 100f)).coerceAtLeast(3f)
                fillRect.set(2f, 2f, 2f + fillW, h - 2f)
                fillPaint.color = if (levelPct > 88) pal.alertAmber else pal.accent
                canvas.drawRoundRect(fillRect, r * 0.7f, r * 0.7f, fillPaint)
            }

            strokePaint.color = if (isActive) pal.accent else pal.border
            canvas.drawRoundRect(rect, r, r, strokePaint)

            txtPaint.color = pal.textPrimary
            val baseline = h * 0.5f - (txtPaint.descent() + txtPaint.ascent()) * 0.5f
            canvas.drawText(if (isActive) "LIVE AUDIO LEVEL  $levelPct%" else "AUDIO IDLE", w * 0.5f, baseline, txtPaint)
        }
    }

    // ========================================================================
    // Crisp Monochrome QR Renderer using already-bundled ZXing core (0 extra APK deps!)
    // ========================================================================
    private class QrMatrixCanvasView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val inkPaint = Paint().apply {
            style = Paint.Style.FILL
            color = Color.rgb(17, 19, 22)
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
        }
        private val plateRect = RectF()
        private var matrix: BitMatrix? = null

        fun setPayload(payload: String) {
            matrix = if (payload.isBlank()) {
                null
            } else {
                try {
                    val hints = mapOf(EncodeHintType.MARGIN to 1)
                    QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0, hints)
                } catch (_: Throwable) {
                    null
                }
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val m = matrix ?: return
            plateRect.set(1f, 1f, w - 1f, h - 1f)
            canvas.drawRoundRect(plateRect, 10f * density, 10f * density, paperPaint)
            borderPaint.color = ApexTheme.current.border
            canvas.drawRoundRect(plateRect, 10f * density, 10f * density, borderPaint)

            val pad = 10f * density
            val usable = minOf(w, h) - pad * 2f
            val cellW = usable / m.width.toFloat()
            val cellH = usable / m.height.toFloat()
            val ox = (w - usable) * 0.5f
            val oy = (h - usable) * 0.5f

            for (y in 0 until m.height) {
                for (x in 0 until m.width) {
                    if (m.get(x, y)) {
                        val l = ox + x * cellW
                        val t = oy + y * cellH
                        canvas.drawRect(l, t, l + cellW + 0.4f, t + cellH + 0.4f, inkPaint)
                    }
                }
            }
        }
    }
}
