package com.apexpad.client.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.apexpad.client.keyboard.HardwareKeySpec
import com.apexpad.client.keyboard.ImeShortcutResolver
import com.apexpad.client.keyboard.KeyboardKeyMap
import com.apexpad.client.keyboard.StickyModifierController
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexTheme
import kotlin.math.roundToInt

/**
 * Standalone PC Keyboard Mode container hosting two complementary sub-modes:
 *  - Sub-Mode A (`IME_TYPING`, default in Portrait): Native Android IME bridge (Persian/English
 *    layout-independent UTF-16 typing, Paste Clipboard, auto-shortcut conversion) + Pinned 2-row
 *    PC Special Keys & 3-State Sticky Modifiers Bar (`OFF` / `ONE_SHOT` cyan / `LOCKED` crimson)
 *    + toggleable `F1–F12` strip, positioned cleanly above the Android soft keyboard.
 *  - Sub-Mode B (`PC_DECK`, default in Landscape): Zero-GC multi-touch 65%/75% PC hardware keyboard.
 */
class KeyboardModeView(
    context: Context,
    private val callbacks: Callbacks
) : FrameLayout(context) {

    enum class SubMode(val shortLabel: String) {
        IME_TYPING("IME Typing"),
        PC_DECK("PC Deck")
    }

    interface Callbacks {
        fun onKeyboardPacket(
            eventKind: Byte,
            modifiers: Int,
            keyCode: Int,
            scanCode: Int,
            flags: Int
        )
        fun onReleaseAll()
        fun onSendClipboardToPcRequested()
        fun onCopyPcClipboardRequested()
        fun onOpenPcUrlRequested(url: String)
    }

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stickyMods = StickyModifierController()

    var activeSubMode: SubMode = SubMode.IME_TYPING
        private set
    private var amoledDimMode: Boolean = false
    private var fnRowVisible: Boolean = false

    // Containers
    private val imeContainer: LinearLayout
    private val promptOverlay: LinearLayout
    private val barContainer: LinearLayout
    private val imeBridge: ImeKeyboardBridge
    private val imePromptTitle: TextView
    private val imeModStatus: TextView
    private val pcClipBanner: LinearLayout
    private val pcClipBannerText: TextView
    private val btnBannerOpenUrl: Button
    private var latestPcUrl: String? = null
    private val fnStripScroll: HorizontalScrollView
    private val btnFnToggle: Button
    private val modButtons = HashMap<StickyModifierController.Slot, Button>(4)

    private val pcDeckView: PcKeyboardCanvasView

    // Paced clipboard streaming queue (avoids flooding UDP ring on long pastes)
    private var pasteText: String = ""
    private var pasteIndex: Int = 0
    private val pasteRunnable = object : Runnable {
        override fun run() {
            if (pasteIndex >= pasteText.length) {
                pasteText = ""
                pasteIndex = 0
                return
            }
            val end = (pasteIndex + PASTE_CHUNK_CHARS).coerceAtMost(pasteText.length)
            val chunk = pasteText.substring(pasteIndex, end)
            pasteIndex = end
            ImeShortcutResolver.resolveAndEmit(chunk, 0, packetSink)
            if (pasteIndex < pasteText.length) {
                mainHandler.postDelayed(this, PASTE_CHUNK_DELAY_MS)
            } else {
                pasteText = ""
                pasteIndex = 0
            }
        }
    }

    private val packetSink = ImeShortcutResolver.EventSink { kind, mods, code, scan, flags ->
        callbacks.onKeyboardPacket(kind, mods, code, scan, flags)
    }

    init {
        setBackgroundColor(Color.rgb(11, 15, 20))

        // ====================================================================
        // SUB-MODE A: Native Android IME Typing + Pinned PC Special Keys Bar
        // ====================================================================
        imeContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top flexible touch-to-type canvas card hosting the invisible focusable ImeKeyboardBridge
        val typeZone = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setPadding(dp(12), dp(8), dp(12), dp(6))
        }

        imeBridge = ImeKeyboardBridge(context).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            listener = object : ImeKeyboardBridge.ImeListener {
                override fun onImeCommitText(text: CharSequence) {
                    val activeMods = stickyMods.activeModifierMask()
                    val consumed = ImeShortcutResolver.resolveAndEmit(text, activeMods, packetSink)
                    if (consumed && stickyMods.consumeOneShotAfterKey()) {
                        refreshModifierButtonStyles()
                    }
                }

                override fun onImeHardwareKeyTap(spec: HardwareKeySpec) {
                    emitHardwareTapWithStickyMods(spec)
                }
            }
        }
        typeZone.addView(imeBridge)

        promptOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBox(ApexTheme.current.card, ApexTheme.current.border, 12)
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { imeBridge.showIme() }
        }

        imePromptTitle = TextView(context).apply {
            text = "Tap here to type on PC (Persian & English)"
            setTextColor(Color.rgb(218, 228, 242))
            textSize = 13.5f
            gravity = Gravity.CENTER
            paint.isFakeBoldText = true
        }
        promptOverlay.addView(imePromptTitle)

        imeModStatus = TextView(context).apply {
            text = "Tap modifier = One-Shot  •  Hold / Double-tap = Lock"
            setTextColor(Color.rgb(126, 144, 170))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(8))
        }
        promptOverlay.addView(imeModStatus)

        val quickActionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        quickActionRow.addView(makeBarKey("Show IME", Color.rgb(22, 108, 134), minW = 74) {
            imeBridge.showIme()
        })
        quickActionRow.addView(makeBarKey("Send Clip → PC", Color.rgb(24, 96, 128), minW = 96) {
            callbacks.onSendClipboardToPcRequested()
        })
        quickActionRow.addView(makeBarKey("Type Clip", Color.rgb(30, 118, 80), minW = 74) {
            pasteAndroidClipboardToPc()
        })
        quickActionRow.addView(makeBarKey("Hide", Color.rgb(34, 44, 60), minW = 50) {
            imeBridge.hideIme()
        })
        promptOverlay.addView(quickActionRow)

        // Subtle non-intrusive PC Clipboard received banner inside Keyboard Mode
        pcClipBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = roundedBox(Color.rgb(20, 40, 34), Color.rgb(44, 201, 126), 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        pcClipBannerText = TextView(context).apply {
            text = "Copied from PC"
            setTextColor(Color.rgb(220, 245, 232))
            textSize = 11f
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { callbacks.onCopyPcClipboardRequested() }
        }
        btnBannerOpenUrl = makeBarKey("Open URL", Color.rgb(122, 82, 20), minW = 68) {
            latestPcUrl?.let { callbacks.onOpenPcUrlRequested(it) }
        }.apply { visibility = View.GONE }
        pcClipBanner.addView(pcClipBannerText)
        pcClipBanner.addView(makeBarKey("Copy", Color.rgb(28, 108, 72), minW = 48) {
            callbacks.onCopyPcClipboardRequested()
        })
        pcClipBanner.addView(btnBannerOpenUrl)
        promptOverlay.addView(pcClipBanner)

        typeZone.addView(promptOverlay)
        imeContainer.addView(typeZone)

        // Pinned PC Special Keys & 3-State Sticky Modifiers Bar (always right above Android IME!)
        barContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ApexTheme.current.cardSub)
            setPadding(dp(4), dp(4), dp(4), dp(5))
        }

        // Collapsible Row 0: F1–F12 + Ins + PrtSc
        fnStripScroll = makeHorizontalRow().apply { visibility = View.GONE }
        val fnStrip = fnStripScroll.getChildAt(0) as LinearLayout
        for (fSpec in KeyboardKeyMap.F_KEYS) {
            fnStrip.addView(makeBarKey(fSpec.label, Color.rgb(26, 35, 48)) {
                emitHardwareTapWithStickyMods(fSpec)
            })
        }
        fnStrip.addView(makeBarKey("Ins", Color.rgb(26, 35, 48)) {
            emitHardwareTapWithStickyMods(KeyboardKeyMap.INS)
        })
        fnStrip.addView(makeBarKey("PrtSc", Color.rgb(26, 35, 48)) {
            emitHardwareTapWithStickyMods(KeyboardKeyMap.PRTSC)
        })
        barContainer.addView(fnStripScroll)

        // Row 1: Esc, Tab, 3-State Sticky Modifiers (Ctrl, Shift, Alt, Win), Arrows, Del, F1-12 toggle
        val row1Scroll = makeHorizontalRow()
        val row1 = row1Scroll.getChildAt(0) as LinearLayout
        row1.addView(makeBarKey("Esc", Color.rgb(36, 46, 62)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.ESC) })
        row1.addView(makeBarKey("Tab", Color.rgb(36, 46, 62)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.TAB) })
        row1.addView(makeStickyModifierButton(StickyModifierController.Slot.CTRL))
        row1.addView(makeStickyModifierButton(StickyModifierController.Slot.SHIFT))
        row1.addView(makeStickyModifierButton(StickyModifierController.Slot.ALT))
        row1.addView(makeStickyModifierButton(StickyModifierController.Slot.WIN))
        row1.addView(makeBarKey("←", Color.rgb(28, 38, 54)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.LEFT) })
        row1.addView(makeBarKey("↓", Color.rgb(28, 38, 54)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.DOWN) })
        row1.addView(makeBarKey("↑", Color.rgb(28, 38, 54)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.UP) })
        row1.addView(makeBarKey("→", Color.rgb(28, 38, 54)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.RIGHT) })
        row1.addView(makeBarKey("Del", Color.rgb(46, 32, 38)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.DEL) })
        btnFnToggle = makeBarKey("F1-12", Color.rgb(32, 42, 58)) {
            fnRowVisible = !fnRowVisible
            fnStripScroll.visibility = if (fnRowVisible) View.VISIBLE else View.GONE
            styleKeyBackground(
                btnFnToggle,
                if (fnRowVisible) Color.rgb(88, 62, 20) else Color.rgb(32, 42, 58),
                if (fnRowVisible) Color.rgb(232, 168, 56) else Color.rgb(54, 70, 94)
            )
        }
        row1.addView(btnFnToggle)
        barContainer.addView(row1Scroll)

        // Row 2: Quick PC Shortcuts + Nav + Media Controls
        val row2Scroll = makeHorizontalRow()
        val row2 = row2Scroll.getChildAt(0) as LinearLayout
        row2.addView(makeBarKey("Alt+Tab", Color.rgb(24, 58, 76)) {
            emitComboTap(Protocol.MOD_LALT, KeyboardKeyMap.TAB)
        })
        row2.addView(makeBarKey("Copy", Color.rgb(24, 58, 76)) {
            emitComboTap(Protocol.MOD_LCTRL, KeyboardKeyMap.C)
        })
        row2.addView(makeBarKey("Paste", Color.rgb(24, 58, 76)) {
            emitComboTap(Protocol.MOD_LCTRL, KeyboardKeyMap.V)
        })
        row2.addView(makeBarKey("Undo", Color.rgb(24, 58, 76)) {
            emitComboTap(Protocol.MOD_LCTRL, KeyboardKeyMap.Z)
        })
        row2.addView(makeBarKey("Home", Color.rgb(26, 35, 48)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.HOME) })
        row2.addView(makeBarKey("End", Color.rgb(26, 35, 48)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.END) })
        row2.addView(makeBarKey("PgUp", Color.rgb(26, 35, 48)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.PGUP) })
        row2.addView(makeBarKey("PgDn", Color.rgb(26, 35, 48)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.PGDN) })
        row2.addView(makeBarKey("Vol-", Color.rgb(32, 40, 56)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.VOL_DOWN) })
        row2.addView(makeBarKey("Vol+", Color.rgb(32, 40, 56)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.VOL_UP) })
        row2.addView(makeBarKey("Mute", Color.rgb(32, 40, 56)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.VOL_MUTE) })
        row2.addView(makeBarKey("Play", Color.rgb(32, 40, 56)) { emitHardwareTapWithStickyMods(KeyboardKeyMap.MEDIA_PLAY) })
        row2.addView(makeBarKey("TaskMgr", Color.rgb(66, 32, 38)) {
            emitComboTap(Protocol.MOD_LCTRL or Protocol.MOD_LSHIFT, KeyboardKeyMap.ESC)
        })
        barContainer.addView(row2Scroll)
        imeContainer.addView(barContainer)
        addView(imeContainer)

        // ====================================================================
        // SUB-MODE B: Pure Custom Zero-GC 65%/75% PC Hardware Keyboard
        // ====================================================================
        pcDeckView = PcKeyboardCanvasView(context).apply {
            visibility = View.GONE
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            callbacks = object : PcKeyboardCanvasView.DeckCallbacks {
                override fun onHardwareKeyDown(spec: HardwareKeySpec) {
                    this@KeyboardModeView.callbacks.onKeyboardPacket(
                        Protocol.KEY_EVENT_DOWN,
                        spec.modifierBit,
                        spec.vk,
                        spec.scanCode,
                        spec.wireFlags()
                    )
                }

                override fun onHardwareKeyUp(spec: HardwareKeySpec) {
                    this@KeyboardModeView.callbacks.onKeyboardPacket(
                        Protocol.KEY_EVENT_UP,
                        spec.modifierBit,
                        spec.vk,
                        spec.scanCode,
                        spec.wireFlags()
                    )
                }

                override fun onReleaseAllRequested() {
                    this@KeyboardModeView.callbacks.onReleaseAll()
                }
            }
        }
        addView(pcDeckView)

        // Pin IME Typing bar cleanly above the soft keyboard in edge-to-edge mode (API 26..36!)
        ViewCompat.setOnApplyWindowInsetsListener(imeContainer) { v, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(0, 0, 0, maxOf(imeBottom, navBottom))
            insets
        }
    }

    fun onEnterKeyboardMode(isLandscape: Boolean) {
        val defaultSub = if (isLandscape) SubMode.PC_DECK else SubMode.IME_TYPING
        setSubMode(defaultSub, autoShowIme = (defaultSub == SubMode.IME_TYPING))
    }

    fun setSubMode(subMode: SubMode, autoShowIme: Boolean = true) {
        if (activeSubMode != subMode) {
            releaseActiveModifiersAndDeckOnly()
        }
        activeSubMode = subMode
        val isIme = (subMode == SubMode.IME_TYPING)
        imeContainer.visibility = if (isIme) View.VISIBLE else View.GONE
        pcDeckView.visibility = if (isIme) View.GONE else View.VISIBLE
        if (isIme) {
            if (autoShowIme) imeBridge.showIme()
        } else {
            imeBridge.hideIme()
        }
    }

    fun toggleSubMode(): SubMode {
        val next = if (activeSubMode == SubMode.IME_TYPING) SubMode.PC_DECK else SubMode.IME_TYPING
        setSubMode(next, autoShowIme = (next == SubMode.IME_TYPING))
        return next
    }

    fun applyTheme() {
        val pal = ApexTheme.current
        setBackgroundColor(if (amoledDimMode) Color.BLACK else pal.bg)
        promptOverlay.background = roundedBox(if (amoledDimMode) Color.BLACK else pal.card, pal.border, 12)
        imePromptTitle.setTextColor(pal.textPrimary)
        imeModStatus.setTextColor(pal.textSecondary)
        barContainer.setBackgroundColor(if (amoledDimMode) Color.BLACK else pal.cardSub)
        pcClipBanner.background = roundedBox(pal.cardSub, pal.accent, 8)
        pcClipBannerText.setTextColor(pal.textPrimary)
        refreshModifierButtonStyles()
        pcDeckView.applyTheme()
    }

    fun setAmoledDimMode(enabled: Boolean) {
        amoledDimMode = enabled
        setBackgroundColor(if (enabled) Color.BLACK else ApexTheme.current.bg)
        pcDeckView.setAmoledDimMode(enabled)
        applyTheme()
    }

    fun showPcClipboardBanner(text: String, url: String?) {
        latestPcUrl = url
        if (text.isEmpty()) {
            pcClipBanner.visibility = View.GONE
            return
        }
        val clean = text.replace('\n', ' ').trim()
        val preview = if (clean.length > 44) clean.substring(0, 44) + "…" else clean
        pcClipBannerText.text = "PC: $preview"
        btnBannerOpenUrl.visibility = if (url != null) View.VISIBLE else View.GONE
        pcClipBanner.visibility = View.VISIBLE
    }

    /** Releases held keys & modifiers without dismissing IME (safe for transient focus loss). */
    fun releaseHeldKeysOnly() {
        releaseActiveModifiersAndDeckOnly()
        callbacks.onReleaseAll()
    }

    /** Full fail-safe reset on onPause / exiting Keyboard Mode. */
    fun releaseAllAndHideIme() {
        mainHandler.removeCallbacks(pasteRunnable)
        pasteText = ""
        pasteIndex = 0
        releaseActiveModifiersAndDeckOnly()
        imeBridge.hideIme()
        callbacks.onReleaseAll()
    }

    private fun releaseActiveModifiersAndDeckOnly() {
        stickyMods.releaseAll { spec ->
            callbacks.onKeyboardPacket(
                Protocol.KEY_EVENT_UP,
                spec.modifierBit,
                spec.vk,
                spec.scanCode,
                spec.wireFlags()
            )
        }
        refreshModifierButtonStyles()
        pcDeckView.releaseAllKeys()
        imeBridge.resetComposingState()
    }

    private fun emitHardwareTapWithStickyMods(spec: HardwareKeySpec) {
        val activeMods = stickyMods.activeModifierMask()
        callbacks.onKeyboardPacket(
            Protocol.KEY_EVENT_TAP,
            activeMods,
            spec.vk,
            spec.scanCode,
            spec.wireFlags()
        )
        if (stickyMods.consumeOneShotAfterKey()) {
            refreshModifierButtonStyles()
        }
    }

    private fun emitComboTap(comboModifiers: Int, spec: HardwareKeySpec) {
        val combined = comboModifiers or stickyMods.activeModifierMask()
        callbacks.onKeyboardPacket(
            Protocol.KEY_EVENT_TAP,
            combined,
            spec.vk,
            spec.scanCode,
            spec.wireFlags()
        )
        if (stickyMods.consumeOneShotAfterKey()) {
            refreshModifierButtonStyles()
        }
    }

    private fun pasteAndroidClipboardToPc() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip
        val raw = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
        } else {
            ""
        }
        if (raw.isEmpty()) {
            Toast.makeText(context, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
            return
        }
        mainHandler.removeCallbacks(pasteRunnable)
        // Normalize CRLF -> LF so Enter isn't double-tapped
        pasteText = raw.replace("\r\n", "\n")
        pasteIndex = 0
        mainHandler.post(pasteRunnable)
        Toast.makeText(context, "Pasting ${pasteText.length} chars to PC...", Toast.LENGTH_SHORT).show()
    }

    private fun makeStickyModifierButton(slot: StickyModifierController.Slot): Button {
        val btn = makeBarKey(slot.spec.label, Color.rgb(30, 40, 56), minW = 50) {
            stickyMods.onTap(
                slot = slot,
                nowMs = SystemClock.uptimeMillis(),
                emitKeyDown = { s ->
                    callbacks.onKeyboardPacket(Protocol.KEY_EVENT_DOWN, s.modifierBit, s.vk, s.scanCode, s.wireFlags())
                },
                emitKeyUp = { s ->
                    callbacks.onKeyboardPacket(Protocol.KEY_EVENT_UP, s.modifierBit, s.vk, s.scanCode, s.wireFlags())
                }
            )
            refreshModifierButtonStyles()
        }
        btn.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            stickyMods.onLongPress(
                slot = slot,
                emitKeyDown = { s ->
                    callbacks.onKeyboardPacket(Protocol.KEY_EVENT_DOWN, s.modifierBit, s.vk, s.scanCode, s.wireFlags())
                },
                emitKeyUp = { s ->
                    callbacks.onKeyboardPacket(Protocol.KEY_EVENT_UP, s.modifierBit, s.vk, s.scanCode, s.wireFlags())
                }
            )
            refreshModifierButtonStyles()
            true
        }
        modButtons[slot] = btn
        return btn
    }

    private fun refreshModifierButtonStyles() {
        val activeLabels = ArrayList<String>(4)
        for (slot in StickyModifierController.Slot.entries) {
            val btn = modButtons[slot] ?: continue
            val st = stickyMods.stateOf(slot)
            when (st) {
                StickyModifierController.State.OFF -> {
                    btn.text = slot.spec.label
                    styleKeyBackground(btn, Color.rgb(30, 40, 56), Color.rgb(54, 70, 94))
                }
                StickyModifierController.State.ONE_SHOT -> {
                    btn.text = "${slot.spec.label}•"
                    styleKeyBackground(btn, Color.rgb(20, 108, 134), Color.rgb(36, 196, 230))
                    activeLabels.add(slot.spec.label)
                }
                StickyModifierController.State.LOCKED -> {
                    btn.text = "${slot.spec.label}🔒"
                    styleKeyBackground(btn, Color.rgb(128, 32, 40), Color.rgb(232, 82, 82))
                    activeLabels.add("${slot.spec.label}[HELD]")
                }
            }
        }
        imeModStatus.text = if (activeLabels.isEmpty()) {
            "Tap modifier = One-Shot  •  Hold / Double-tap = Lock"
        } else {
            "Active Modifiers: ${activeLabels.joinToString(" + ")}"
        }
    }

    private fun makeHorizontalRow(): HorizontalScrollView {
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scroll.addView(row)
        return scroll
    }

    private fun makeBarKey(
        label: String,
        bgColor: Int,
        minW: Int = 44,
        onClick: () -> Unit
    ): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.rgb(236, 242, 248))
            minWidth = dp(minW)
            minimumWidth = dp(minW)
            minHeight = dp(34)
            minimumHeight = dp(34)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = roundedBox(bgColor, Color.rgb(54, 70, 94), 7)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(34)
            ).apply { marginEnd = dp(4) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun styleKeyBackground(btn: Button, fillColor: Int, strokeColor: Int) {
        btn.background = roundedBox(fillColor, strokeColor, 7)
    }

    private fun roundedBox(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()

    companion object {
        private const val PASTE_CHUNK_CHARS = 8
        private const val PASTE_CHUNK_DELAY_MS = 18L
    }
}
