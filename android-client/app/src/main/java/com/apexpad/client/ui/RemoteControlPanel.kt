package com.apexpad.client.ui

import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexPalette
import com.apexpad.client.theme.ApexTheme
import kotlin.math.roundToInt

/**
 * Monochrome + Turquoise Media, Core Audio Mic/Speaker Mute, Presentation & Remote Sleep Panel (SFR v2.7).
 *
 * Strictly zero fake local toggles: every live state badge (Mic Live/Muted, Speaker Volume/Muted,
 * Now Playing media title, Sleep countdown) is driven exclusively by verified Windows server feedback
 * (`0x17 SystemStatePacket` and `0x08 RemoteActionPacket` read-back).
 */
object RemoteControlPanel {

    class MiniBarHandle(
        val view: HorizontalScrollView,
        private val updateMicButton: (muted: Boolean, valid: Boolean) -> Unit,
        private val updateSysState: (ApexPadRuntime.LiveSystemStateSnapshot) -> Unit
    ) {
        fun updateMicState(muted: Boolean, valid: Boolean) = updateMicButton(muted, valid)
        fun updateSystemState(snap: ApexPadRuntime.LiveSystemStateSnapshot) = updateSysState(snap)
    }

    fun createMiniBar(
        context: Context,
        onAction: (Byte) -> Unit
    ): MiniBarHandle {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()
        val pal = ApexTheme.current

        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(pal.card)
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun makeBtn(label: String, actionId: Byte, accent: Boolean = false): Button = Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            paint.isFakeBoldText = accent
            setTextColor(if (accent) pal.onAccent else pal.textPrimary)
            minWidth = dp(46)
            minimumWidth = dp(46)
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(9), dp(2), dp(9), dp(2))
            background = roundedBox(
                if (accent) pal.accent else pal.cardSub,
                if (accent) pal.accent else pal.border,
                7, density
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)
            ).apply { marginEnd = dp(5) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onAction(actionId)
            }
        }

        val volMuteBtn = makeBtn("Mute", Protocol.REMOTE_VOL_MUTE)
        val playBtn = makeBtn("Play/Pause", Protocol.REMOTE_MEDIA_PLAY_PAUSE, accent = true)
        val micBtn = makeBtn("Mic", Protocol.REMOTE_MIC_MUTE_TOGGLE)

        row.addView(makeBtn("Vol-", Protocol.REMOTE_VOL_DOWN))
        row.addView(makeBtn("Vol+", Protocol.REMOTE_VOL_UP))
        row.addView(volMuteBtn)
        row.addView(makeBtn("Prev", Protocol.REMOTE_MEDIA_PREV))
        row.addView(playBtn)
        row.addView(makeBtn("Next", Protocol.REMOTE_MEDIA_NEXT))
        row.addView(micBtn)
        row.addView(makeBtn("Shot", Protocol.REMOTE_SCREENSHOT_CLIP))
        row.addView(makeBtn("Win+D", Protocol.REMOTE_TOGGLE_DESKTOP))
        row.addView(makeBtn("Prev Slide", Protocol.REMOTE_SLIDE_PREV))
        row.addView(makeBtn("Next Slide", Protocol.REMOTE_SLIDE_NEXT))

        scroll.addView(row)

        fun renderMic(muted: Boolean, valid: Boolean) {
            val p = ApexTheme.current
            when {
                !valid -> {
                    micBtn.text = "Mic"
                    micBtn.setTextColor(p.textPrimary)
                    micBtn.background = roundedBox(p.cardSub, p.border, 7, density)
                }
                muted -> {
                    micBtn.text = "Mic Muted"
                    micBtn.setTextColor(p.alertCrimson)
                    micBtn.background = roundedBox(p.cardSub, p.alertCrimson, 7, density)
                }
                else -> {
                    micBtn.text = "Mic Live"
                    micBtn.setTextColor(p.accent)
                    micBtn.background = roundedBox(p.accentTint, p.accent, 7, density)
                }
            }
        }

        return MiniBarHandle(
            view = scroll,
            updateMicButton = ::renderMic,
            updateSysState = { snap ->
                val p = ApexTheme.current
                if (snap.valid) {
                    renderMic(snap.micMuted, snap.micAvailable)
                    if (snap.speakerMuted) {
                        volMuteBtn.text = "Spk Muted"
                        volMuteBtn.setTextColor(p.alertCrimson)
                        volMuteBtn.background = roundedBox(p.cardSub, p.alertCrimson, 7, density)
                    } else {
                        volMuteBtn.text = "Vol ${snap.speakerVolumePct}%"
                        volMuteBtn.setTextColor(p.textPrimary)
                        volMuteBtn.background = roundedBox(p.cardSub, p.border, 7, density)
                    }
                    playBtn.text = if (snap.mediaPlaying) "Pause" else "Play"
                }
            }
        )
    }

    class RemoteDialogHandle(
        private val dialog: AlertDialog,
        private val updateMicUi: (muted: Boolean, valid: Boolean) -> Unit,
        private val updateSysUi: (ApexPadRuntime.LiveSystemStateSnapshot) -> Unit
    ) {
        fun updateMicState(muted: Boolean, valid: Boolean) {
            if (dialog.isShowing) updateMicUi(muted, valid)
        }
        fun updateSystemState(snap: ApexPadRuntime.LiveSystemStateSnapshot) {
            if (dialog.isShowing) updateSysUi(snap)
        }
        fun dismiss() {
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    fun showRemoteSheet(
        context: Context,
        initialMicMuted: Boolean,
        initialMicValid: Boolean,
        initialSysState: ApexPadRuntime.LiveSystemStateSnapshot = ApexPadRuntime.latestSystemState,
        onAction: (Byte) -> Unit,
        onPowerCommand: (command: Byte, mode: Int, minutes: Int) -> Unit = { _, _, _ -> },
        onDismissed: () -> Unit
    ): RemoteDialogHandle {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()
        val pal = ApexTheme.current

        var volumeKeysForSlides = true

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        fun addHeading(label: String, color: Int = pal.accent) {
            root.addView(TextView(context).apply {
                text = label
                setTextColor(color)
                textSize = 11f
                letterSpacing = 0.06f
                paint.isFakeBoldText = true
                setPadding(0, dp(10), 0, dp(6))
            })
        }

        fun makeTile(
            label: String,
            heightDp: Int,
            actionId: Byte,
            accentFill: Boolean = false,
            dangerStroke: Boolean = false
        ): Button {
            val fill = if (accentFill) pal.accent else pal.card
            val stroke = when {
                accentFill -> pal.accent
                dangerStroke -> pal.alertCrimson
                else -> pal.border
            }
            val txtCol = when {
                accentFill -> pal.onAccent
                dangerStroke -> pal.alertCrimson
                else -> pal.textPrimary
            }
            return Button(context).apply {
                text = label
                isAllCaps = false
                textSize = if (heightDp >= 56) 14.5f else 12f
                paint.isFakeBoldText = true
                fontFeatureSettings = "tnum"
                setTextColor(txtCol)
                minHeight = dp(heightDp)
                minimumHeight = dp(heightDp)
                background = roundedBox(fill, stroke, 10, density)
                layoutParams = LinearLayout.LayoutParams(0, dp(heightDp), 1f).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onAction(actionId)
                }
            }
        }

        // 1. Live Audio & Media Controls (Direct Core Audio + Verified 0x17 State)
        addHeading("AUDIO & MEDIA  (LIVE PC STATE)")
        val nowPlayingText = TextView(context).apply {
            text = "Speaker: --%  •  No active media"
            textSize = 11.5f
            fontFeatureSettings = "tnum"
            setTextColor(pal.textSecondary)
            maxLines = 1
            setPadding(0, 0, 0, dp(6))
        }
        root.addView(nowPlayingText)

        val volRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val muteSpkBtn = makeTile("Mute", 44, Protocol.REMOTE_VOL_MUTE)
        volRow.addView(makeTile("Vol −", 44, Protocol.REMOTE_VOL_DOWN))
        volRow.addView(muteSpkBtn)
        volRow.addView(makeTile("Vol +", 44, Protocol.REMOTE_VOL_UP))
        root.addView(volRow)

        val mediaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val playPauseBtn = makeTile("Play / Pause", 44, Protocol.REMOTE_MEDIA_PLAY_PAUSE, accentFill = true)
        mediaRow.addView(makeTile("Prev", 44, Protocol.REMOTE_MEDIA_PREV))
        mediaRow.addView(playPauseBtn)
        mediaRow.addView(makeTile("Next", 44, Protocol.REMOTE_MEDIA_NEXT))
        root.addView(mediaRow)

        // System-Wide Core Audio Mic Mute Toggle (All active capture endpoints, read-back verified!)
        val micBtn = Button(context).apply {
            isAllCaps = false
            textSize = 13f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onAction(Protocol.REMOTE_MIC_MUTE_TOGGLE)
            }
        }
        fun renderMicButton(muted: Boolean, valid: Boolean) {
            val p = ApexTheme.current
            when {
                !valid -> {
                    micBtn.text = "Toggle PC Microphone Mute"
                    micBtn.setTextColor(p.textPrimary)
                    micBtn.background = roundedBox(p.card, p.border, 10, density)
                }
                muted -> {
                    micBtn.text = "PC MICROPHONE MUTED  (Tap to Unmute)"
                    micBtn.setTextColor(p.alertCrimson)
                    micBtn.background = roundedBox(p.card, p.alertCrimson, 10, density)
                }
                else -> {
                    micBtn.text = "PC MICROPHONE LIVE  (Tap to Mute)"
                    micBtn.setTextColor(p.accent)
                    micBtn.background = roundedBox(p.accentTint, p.accent, 10, density)
                }
            }
        }
        renderMicButton(initialMicMuted, initialMicValid)
        root.addView(micBtn)

        // 2. Presentation Deck
        addHeading("PRESENTATION DECK  (PowerPoint / PDF / Slides)")
        val slideMainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        slideMainRow.addView(makeTile("← Prev Slide", 60, Protocol.REMOTE_SLIDE_PREV))
        slideMainRow.addView(makeTile("Next Slide →", 60, Protocol.REMOTE_SLIDE_NEXT, accentFill = true))
        root.addView(slideMainRow)

        val slideSubRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        slideSubRow.addView(makeTile("F5 Start", 38, Protocol.REMOTE_SLIDE_START))
        slideSubRow.addView(makeTile("Shift+F5", 38, Protocol.REMOTE_SLIDE_START_CURRENT))
        slideSubRow.addView(makeTile("Black (B)", 38, Protocol.REMOTE_SLIDE_BLACK_SCREEN))
        slideSubRow.addView(makeTile("Exit (Esc)", 38, Protocol.REMOTE_SLIDE_EXIT, dangerStroke = true))
        root.addView(slideSubRow)

        val volSlideCheck = CheckBox(context).apply {
            text = "Use Volume Up / Down keys for Next / Prev Slide"
            setTextColor(pal.textSecondary)
            textSize = 11.5f
            isChecked = true
            setOnCheckedChangeListener { _, checked -> volumeKeysForSlides = checked }
        }
        root.addView(volSlideCheck)

        // 3. Quick System Actions
        addHeading("QUICK PC ACTIONS")
        val sysRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        sysRow.addView(makeTile("Screenshot", 40, Protocol.REMOTE_SCREENSHOT_CLIP))
        sysRow.addView(makeTile("Desktop", 40, Protocol.REMOTE_TOGGLE_DESKTOP))
        sysRow.addView(makeTile("Lock PC", 40, Protocol.REMOTE_LOCK_PC, dangerStroke = true))
        root.addView(sysRow)

        // 4. Remote PC Sleep Timer (SFR v2.7 Part 4 — Authenticated 0x1A, 60s Warning + Cancelable!)
        addHeading("PC SLEEP TIMER  (60s Warning • Cancel Anytime)")
        val sleepBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBox(pal.card, pal.alertAmber, 9, density)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val sleepCountdownTxt = TextView(context).apply {
            text = "PC sleeping in 00:00"
            textSize = 12f
            paint.isFakeBoldText = true
            fontFeatureSettings = "tnum"
            setTextColor(pal.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnCancelSleep = Button(context).apply {
            text = "Cancel"
            isAllCaps = false
            textSize = 11.5f
            paint.isFakeBoldText = true
            setTextColor(pal.alertCrimson)
            background = roundedBox(pal.cardSub, pal.alertCrimson, 7, density)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(30)
            minimumHeight = dp(30)
            setPadding(dp(12), dp(2), dp(12), dp(2))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onPowerCommand(Protocol.POWER_CMD_CANCEL_SLEEP_TIMER, Protocol.POWER_MODE_SLEEP, 0)
            }
        }
        sleepBanner.addView(sleepCountdownTxt)
        sleepBanner.addView(btnCancelSleep)
        root.addView(sleepBanner)

        fun makeSleepBtn(label: String, minutes: Int, immediate: Boolean = false): Button {
            return Button(context).apply {
                text = label
                isAllCaps = false
                textSize = 11.5f
                paint.isFakeBoldText = true
                setTextColor(if (immediate) pal.alertCrimson else pal.textPrimary)
                background = roundedBox(pal.card, if (immediate) pal.alertCrimson else pal.border, 9, density)
                minHeight = dp(38)
                minimumHeight = dp(38)
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(5) }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (immediate) {
                        onPowerCommand(Protocol.POWER_CMD_SLEEP_NOW, Protocol.POWER_MODE_SLEEP, 0)
                    } else {
                        onPowerCommand(Protocol.POWER_CMD_SET_SLEEP_TIMER, Protocol.POWER_MODE_SLEEP, minutes)
                    }
                }
            }
        }
        val sleepRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        sleepRow.addView(makeSleepBtn("15 min", 15))
        sleepRow.addView(makeSleepBtn("30 min", 30))
        sleepRow.addView(makeSleepBtn("60 min", 60))
        sleepRow.addView(makeSleepBtn("Sleep Now", 0, immediate = true))
        root.addView(sleepRow)

        fun renderSystemState(snap: ApexPadRuntime.LiveSystemStateSnapshot) {
            val p = ApexTheme.current
            if (snap.valid) {
                renderMicButton(snap.micMuted, snap.micAvailable)
                val spkLabel = if (snap.speakerMuted) "Speaker Muted" else "Volume ${snap.speakerVolumePct}%"
                val mediaPart = if (snap.mediaTitle.isNotBlank()) "  •  ${snap.mediaTitle.take(36)}" else ""
                val planPart = if (snap.customStatus.isNotBlank()) "  •  ${snap.customStatus}" else ""
                nowPlayingText.text = "$spkLabel$mediaPart$planPart"

                muteSpkBtn.text = if (snap.speakerMuted) "Unmute" else "Mute"
                muteSpkBtn.setTextColor(if (snap.speakerMuted) p.alertCrimson else p.textPrimary)
                muteSpkBtn.background = roundedBox(p.card, if (snap.speakerMuted) p.alertCrimson else p.border, 10, density)

                playPauseBtn.text = if (snap.mediaPlaying) "Pause" else "Play"

                if (snap.sleepTimerActive) {
                    sleepBanner.visibility = View.VISIBLE
                    val mins = snap.sleepRemainingSec / 60
                    val secs = snap.sleepRemainingSec % 60
                    val verb = if (snap.shutdownMode) "shutting down" else "sleeping"
                    sleepCountdownTxt.text = String.format("PC %s in %02d:%02d", verb, mins, secs)
                    sleepBanner.background = roundedBox(
                        p.card, if (snap.sleepWarning60s) p.alertCrimson else p.alertAmber, 9, density
                    )
                } else {
                    sleepBanner.visibility = View.GONE
                }
            }
        }
        renderSystemState(initialSysState)

        val scroll = ScrollView(context).apply { addView(root) }
        val dialog = AlertDialog.Builder(context)
            .setTitle("Media, Presentation & Power Remote")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .setOnDismissListener { onDismissed() }
            .create()

        dialog.setOnKeyListener(DialogInterface.OnKeyListener { _, keyCode, event ->
            if (!volumeKeysForSlides) return@OnKeyListener false
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    onAction(
                        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) Protocol.REMOTE_SLIDE_NEXT
                        else Protocol.REMOTE_SLIDE_PREV
                    )
                }
                return@OnKeyListener true
            }
            false
        })

        dialog.show()
        onAction(Protocol.REMOTE_QUERY_MIC_STATE)
        return RemoteDialogHandle(dialog, ::renderMicButton, ::renderSystemState)
    }

    private fun roundedBox(fillColor: Int, strokeColor: Int, radiusDp: Int, density: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke((1f * density).roundToInt().coerceAtLeast(1), strokeColor)
            cornerRadius = radiusDp * density
        }
    }
}
