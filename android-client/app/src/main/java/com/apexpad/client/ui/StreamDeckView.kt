package com.apexpad.client.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.apexpad.client.model.StreamDeckConfig
import com.apexpad.client.model.StreamDeckTile
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexTheme
import kotlin.math.roundToInt

/**
 * Stream Deck Mini & Timed Macro Deck View (6th Primary Mode — v2.3 Part 5).
 *
 * - Dark obsidian customizable tile grid (default 3x2, configurable columns x rows).
 * - Instant tactile press feedback (visual pulse + KEYBOARD_TAP micro-haptic).
 * - Supports both Portrait & Landscape cleanly (4-orientation policy).
 * - Built-in lightweight Tile Editor persisted via org.json (zero third-party libs).
 */
class StreamDeckView(
    context: Context,
    private val callbacks: Callbacks
) : LinearLayout(context) {

    interface Callbacks {
        fun onTileTriggered(tile: StreamDeckTile)
        fun onConfigChanged(config: StreamDeckConfig)
        fun isModeLocked(): Boolean
        fun onDialogStateChanged(open: Boolean)
    }

    private val density = resources.displayMetrics.density
    private var config: StreamDeckConfig = StreamDeckConfig()
    private var amoledDimMode: Boolean = false
    private var editMode: Boolean = false
    private var liveState: ApexPadRuntime.LiveSystemStateSnapshot = ApexPadRuntime.latestSystemState

    private val editHintBanner: TextView
    private val gridContainer: LinearLayout

    init {
        orientation = VERTICAL
        setBackgroundColor(ApexTheme.current.bg)

        editHintBanner = TextView(context).apply {
            text = "EDIT MODE — Tap any tile to edit macro/action, or use Grid Size"
            setTextColor(ApexTheme.current.alertAmber)
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setBackgroundColor(ApexTheme.current.cardSub)
            visibility = View.GONE
        }
        addView(editHintBanner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        gridContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        addView(gridContainer, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    var isEditMode: Boolean
        get() = editMode
        set(value) {
            editMode = value
            editHintBanner.visibility = if (value) View.VISIBLE else View.GONE
            rebuildGrid()
        }

    fun setConfig(cfg: StreamDeckConfig) {
        config = cfg
        rebuildGrid()
    }

    /** v2.7 Part 3: Bind Stream Deck tiles dynamically to verified Windows 0x17 SystemState! */
    fun updateLiveSystemState(state: ApexPadRuntime.LiveSystemStateSnapshot) {
        if (state == liveState) return
        liveState = state
        if (!editMode) {
            rebuildGrid()
        }
    }

    fun applyTheme() {
        val pal = ApexTheme.current
        setBackgroundColor(if (amoledDimMode) Color.BLACK else pal.bg)
        editHintBanner.setTextColor(pal.alertAmber)
        editHintBanner.setBackgroundColor(pal.cardSub)
        rebuildGrid()
    }

    fun setAmoledDimMode(enabled: Boolean) {
        amoledDimMode = enabled
        setBackgroundColor(if (enabled) Color.BLACK else ApexTheme.current.bg)
        rebuildGrid()
    }

    fun openGridAndAddDialog() {
        if (callbacks.isModeLocked()) return
        val container = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
        }

        val gridPresets = arrayOf("3 x 2  (6 tiles)", "4 x 2  (8 tiles)", "3 x 3  (9 tiles)", "4 x 3  (12 tiles)")
        val curPreset = when {
            config.columns == 4 && config.rows == 2 -> 1
            config.columns == 3 && config.rows == 3 -> 2
            config.columns == 4 && config.rows == 3 -> 3
            else -> 0
        }
        val spinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, gridPresets)
            setSelection(curPreset)
        }
        container.addView(TextView(context).apply {
            text = "Grid Layout (Columns x Rows):"
            textSize = 13f
            setPadding(0, 0, 0, dp(4))
        })
        container.addView(spinner)

        callbacks.onDialogStateChanged(true)
        AlertDialog.Builder(context)
            .setTitle("Stream Deck Layout")
            .setView(container)
            .setPositiveButton("Apply Grid") { _, _ ->
                when (spinner.selectedItemPosition) {
                    1 -> { config.columns = 4; config.rows = 2 }
                    2 -> { config.columns = 3; config.rows = 3 }
                    3 -> { config.columns = 4; config.rows = 3 }
                    else -> { config.columns = 3; config.rows = 2 }
                }
                val needed = config.columns * config.rows
                while (config.tiles.size < needed) {
                    val idx = config.tiles.size + 1
                    config.tiles.add(
                        StreamDeckTile(
                            id = "tile_${System.currentTimeMillis()}_$idx",
                            title = "MACRO $idx",
                            subtitle = "Tap in Edit",
                            accentColor = ACCENT_PALETTE[idx % ACCENT_PALETTE.size],
                            actionType = Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE,
                            payload = "KEY_TAP:SPACE"
                        )
                    )
                }
                callbacks.onConfigChanged(config)
                rebuildGrid()
            }
            .setNeutralButton("Reset Defaults") { _, _ ->
                config.columns = 3
                config.rows = 2
                config.tiles.clear()
                config.tiles.addAll(StreamDeckConfig.defaultTiles())
                callbacks.onConfigChanged(config)
                rebuildGrid()
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { callbacks.onDialogStateChanged(false) }
            .show()
    }

    private fun rebuildGrid() {
        gridContainer.removeAllViews()
        val cols = config.columns.coerceIn(2, 4)
        val rows = config.rows.coerceIn(2, 4)
        val totalSlots = cols * rows

        for (r in 0 until rows) {
            val rowView = LinearLayout(context).apply {
                orientation = HORIZONTAL
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    if (r < rows - 1) bottomMargin = dp(10)
                }
            }
            for (c in 0 until cols) {
                val idx = r * cols + c
                val tile = if (idx < config.tiles.size) config.tiles[idx] else null
                val tileView = if (tile != null) {
                    buildTileView(tile, idx)
                } else {
                    buildEmptySlotView(idx)
                }
                val lp = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    if (c < cols - 1) marginEnd = dp(10)
                }
                rowView.addView(tileView, lp)
            }
            gridContainer.addView(rowView)
        }
        // Keep count synced if tiles were shrunk below visible grid
        if (totalSlots > 0 && config.tiles.isEmpty()) {
            config.tiles.addAll(StreamDeckConfig.defaultTiles())
        }
    }

    private enum class TileLiveVisual {
        NEUTRAL,
        ACTIVE_TURQUOISE,
        MUTED_ALERT
    }

    private fun resolveTileLiveBinding(tile: StreamDeckTile): Pair<TileLiveVisual, String?> {
        if (editMode || !liveState.valid) return TileLiveVisual.NEUTRAL to null
        val p = tile.payload.uppercase()
        val t = tile.title.uppercase()
        return when {
            p.contains("MIC") || t.contains("MIC") -> {
                if (!liveState.micAvailable) TileLiveVisual.NEUTRAL to "No Mic"
                else if (liveState.micMuted) TileLiveVisual.MUTED_ALERT to "MUTED"
                else TileLiveVisual.ACTIVE_TURQUOISE to "LIVE"
            }
            p.contains("VOL_MUTE") || t.contains("SPEAKER") || t == "MUTE" -> {
                if (liveState.speakerMuted) TileLiveVisual.MUTED_ALERT to "MUTED"
                else TileLiveVisual.ACTIVE_TURQUOISE to "VOL ${liveState.speakerVolumePct}%"
            }
            p.contains("PLAY") || t.contains("PLAY") || t.contains("PAUSE") -> {
                val track = liveState.mediaTitle.trim()
                if (liveState.mediaPlaying) {
                    TileLiveVisual.ACTIVE_TURQUOISE to (if (track.isNotEmpty()) track.take(20) else "PLAYING")
                } else {
                    TileLiveVisual.NEUTRAL to (if (track.isNotEmpty()) track.take(20) else "Paused")
                }
            }
            p.contains("SLEEP") || t.contains("SLEEP") -> {
                if (liveState.sleepTimerActive) {
                    val m = liveState.sleepRemainingSec / 60
                    val s = liveState.sleepRemainingSec % 60
                    TileLiveVisual.MUTED_ALERT to String.format("Sleep %02d:%02d", m, s)
                } else {
                    TileLiveVisual.NEUTRAL to null
                }
            }
            else -> TileLiveVisual.NEUTRAL to null
        }
    }

    private fun buildTileView(tile: StreamDeckTile, index: Int): View {
        val pal = ApexTheme.current
        val (liveVis, liveSubOverride) = resolveTileLiveBinding(tile)
        val normalBg = makeTileBg(pressed = false, liveVisual = liveVis)
        val pressedBg = makeTileBg(pressed = true, liveVisual = liveVis)

        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = normalBg
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isClickable = true
        }

        // Uniform 1.75dp geometric vector icon matched cleanly to tile action & live state (zero emojis!)
        val iconCol = when {
            editMode -> pal.alertAmber
            liveVis == TileLiveVisual.MUTED_ALERT -> pal.alertCrimson
            else -> pal.accent
        }
        val iconView = VectorIconView(context, resolveTileIcon(tile)).apply {
            iconColor = iconCol
            layoutParams = LayoutParams(dp(22), dp(22)).apply {
                bottomMargin = dp(7)
            }
        }
        card.addView(iconView)

        card.addView(TextView(context).apply {
            text = tile.title.ifBlank { "MACRO" }
            setTextColor(if (amoledDimMode) Color.rgb(190, 198, 206) else pal.textPrimary)
            textSize = 13.5f
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            maxLines = 2
        })

        val sub = when {
            editMode -> "Edit • ${StreamDeckTile.actionTypeLabel(tile.actionType)}"
            liveSubOverride != null -> liveSubOverride
            else -> tile.subtitle.ifBlank { StreamDeckTile.actionTypeLabel(tile.actionType) }
        }
        val subCol = when {
            editMode -> pal.alertAmber
            liveVis == TileLiveVisual.MUTED_ALERT -> pal.alertCrimson
            liveVis == TileLiveVisual.ACTIVE_TURQUOISE -> pal.accent
            else -> pal.textSecondary
        }

        card.addView(TextView(context).apply {
            text = sub
            setTextColor(subCol)
            textSize = 11f
            fontFeatureSettings = "tnum"
            paint.isFakeBoldText = (liveVis != TileLiveVisual.NEUTRAL)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, dp(3), 0, 0)
        })

        card.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.background = pressedBg
                    v.scaleX = 0.96f
                    v.scaleY = 0.96f
                }
                MotionEvent.ACTION_UP -> {
                    v.background = normalBg
                    v.scaleX = 1.0f
                    v.scaleY = 1.0f
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (editMode && !callbacks.isModeLocked()) {
                        openTileEditorDialog(tile, index)
                    } else {
                        callbacks.onTileTriggered(tile)
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.background = normalBg
                    v.scaleX = 1.0f
                    v.scaleY = 1.0f
                }
            }
            true
        }
        return card
    }

    private fun resolveTileIcon(tile: StreamDeckTile): VectorIconType {
        val p = tile.payload.uppercase()
        val t = tile.title.uppercase()
        return when {
            p.contains("MIC") || t.contains("MIC") -> VectorIconType.MIC
            p.contains("PLAY") || t.contains("PLAY") || t.contains("PAUSE") -> VectorIconType.PLAY
            p.contains("SCREENSHOT") || t.contains("CLIP") || t.contains("SHOT") -> VectorIconType.SCREENSHOT
            p.contains("LOCK") || t.contains("LOCK") -> VectorIconType.LOCK_CLOSED
            p.contains("DESKTOP") || p.contains("TAB") || t.contains("SCENE") || t.contains("SWITCH") -> VectorIconType.LAYERS
            tile.actionType == Protocol.MACRO_ACTION_TYPE_TEXT_SNIPPET -> VectorIconType.KEYBOARD
            else -> VectorIconType.STREAM_DECK
        }
    }

    private fun buildEmptySlotView(index: Int): View {
        val pal = ApexTheme.current
        return LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (amoledDimMode) Color.BLACK else pal.cardSub)
                setStroke(dp(1), pal.border)
            }
            addView(TextView(context).apply {
                text = "+ Add Tile"
                setTextColor(pal.textSecondary)
                textSize = 13f
                gravity = Gravity.CENTER
            })
            setOnClickListener {
                if (!callbacks.isModeLocked()) {
                    val fresh = StreamDeckTile(
                        id = "tile_${System.currentTimeMillis()}_$index",
                        title = "NEW MACRO",
                        subtitle = "",
                        accentColor = ACCENT_PALETTE[index % ACCENT_PALETTE.size],
                        actionType = Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE,
                        payload = "KEY_DOWN:LCTRL;KEY_TAP:C;KEY_UP:LCTRL"
                    )
                    config.tiles.add(fresh)
                    callbacks.onConfigChanged(config)
                    openTileEditorDialog(fresh, config.tiles.lastIndex)
                }
            }
        }
    }

    private fun openTileEditorDialog(tile: StreamDeckTile, index: Int) {
        val scroll = ScrollView(context)
        val form = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
        }
        scroll.addView(form)

        val etTitle = EditText(context).apply {
            hint = "Tile Title (e.g. OBS Record)"
            setText(tile.title)
        }
        val etSub = EditText(context).apply {
            hint = "Short Subtitle"
            setText(tile.subtitle)
        }

        val actionLabels = arrayOf(
            "Media / System Action (MIC_MUTE, PLAY_PAUSE, SCREENSHOT, LOCK_PC...)",
            "Timed Key Sequence (KEY_DOWN:LCTRL;KEY_TAP:C;DELAY_MS:120;KEY_UP:LCTRL)",
            "Type UTF-8 Text Snippet (English / Persian)",
            "Launch Local Allowlisted App / URL (configured on PC)"
        )
        val actionValues = byteArrayOf(
            Protocol.MACRO_ACTION_MEDIA_SYSTEM_ACTION,
            Protocol.MACRO_ACTION_TIMED_KEY_SEQUENCE,
            Protocol.MACRO_ACTION_TYPE_TEXT_SNIPPET,
            Protocol.MACRO_ACTION_LAUNCH_APP_OR_URL
        )
        val spAction = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, actionLabels)
            val sel = actionValues.indexOfFirst { it == tile.actionType }.coerceAtLeast(0)
            setSelection(sel)
        }

        val etPayload = EditText(context).apply {
            hint = "Payload / Macro steps (max 512 bytes)"
            setText(tile.payload)
            minLines = 2
        }

        // Quick helper chips for timed macro steps
        val helperRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(4), 0, dp(6))
        }
        fun addHelperChip(lbl: String, snippet: String) {
            helperRow.addView(Button(context).apply {
                text = lbl
                textSize = 10.5f
                isAllCaps = false
                setOnClickListener {
                    val cur = etPayload.text.toString().trim()
                    val next = if (cur.isEmpty()) snippet else "$cur;$snippet"
                    etPayload.setText(next)
                    etPayload.setSelection(next.length)
                }
            })
        }
        addHelperChip("+Delay 120ms", "DELAY_MS:120")
        addHelperChip("+Ctrl+C", "KEY_DOWN:LCTRL;KEY_TAP:C;KEY_UP:LCTRL")
        addHelperChip("+Ctrl+V", "KEY_DOWN:LCTRL;KEY_TAP:V;KEY_UP:LCTRL")

        val colorNames = arrayOf("Cyan", "Emerald", "Crimson", "Amber", "Royal Blue", "Violet")
        val spColor = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, colorNames)
            val sel = ACCENT_PALETTE.indexOfFirst { it == tile.accentColor }.coerceAtLeast(0)
            setSelection(sel)
        }

        form.addView(label("Tile Title"))
        form.addView(etTitle)
        form.addView(label("Subtitle"))
        form.addView(etSub)
        form.addView(label("Action Type"))
        form.addView(spAction)
        form.addView(label("Payload / Macro Steps"))
        form.addView(etPayload)
        form.addView(helperRow)
        form.addView(label("Accent Color"))
        form.addView(spColor)

        callbacks.onDialogStateChanged(true)
        AlertDialog.Builder(context)
            .setTitle("Edit Stream Deck Tile")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                tile.title = etTitle.text.toString().trim().ifEmpty { "MACRO" }
                tile.subtitle = etSub.text.toString().trim()
                tile.actionType = actionValues[spAction.selectedItemPosition.coerceIn(0, actionValues.lastIndex)]
                tile.payload = etPayload.text.toString().trim()
                tile.accentColor = ACCENT_PALETTE[spColor.selectedItemPosition.coerceIn(0, ACCENT_PALETTE.lastIndex)]
                callbacks.onConfigChanged(config)
                rebuildGrid()
            }
            .setNeutralButton("Delete") { _, _ ->
                if (index in config.tiles.indices && config.tiles.size > 1) {
                    config.tiles.removeAt(index)
                    callbacks.onConfigChanged(config)
                    rebuildGrid()
                }
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { callbacks.onDialogStateChanged(false) }
            .show()
    }

    private fun label(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun makeTileBg(pressed: Boolean, liveVisual: TileLiveVisual = TileLiveVisual.NEUTRAL): Drawable {
        val pal = ApexTheme.current
        val radius = dp(12).toFloat()
        val fillCol = when {
            amoledDimMode && pressed -> pal.accentTint
            amoledDimMode -> Color.BLACK
            pressed -> pal.cardPressed
            liveVisual == TileLiveVisual.ACTIVE_TURQUOISE -> pal.accentTint
            else -> pal.card
        }
        val strokeCol = when {
            pressed -> pal.accentGlow
            editMode -> pal.alertAmber
            liveVisual == TileLiveVisual.MUTED_ALERT -> pal.alertCrimson
            liveVisual == TileLiveVisual.ACTIVE_TURQUOISE -> pal.accent
            amoledDimMode -> Color.rgb(42, 48, 56)
            else -> pal.border
        }
        val body = GradientDrawable().apply {
            cornerRadius = radius
            setColor(fillCol)
            setStroke(dp(if (pressed || editMode || liveVisual != TileLiveVisual.NEUTRAL) 2 else 1), strokeCol)
        }
        if (pressed || amoledDimMode) return body

        // Tactile physical tile feel: soft bottom contact shadow + 1px top inner-bevel highlight (Part 1.2!)
        val shadow = GradientDrawable().apply {
            cornerRadius = radius
            setColor(pal.keyShadowBottom)
        }
        val topBevel = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), pal.keyBevelTop)
        }
        return LayerDrawable(arrayOf(shadow, body, topBevel)).apply {
            setLayerInset(0, 0, dp(2), 0, 0)
            setLayerInset(1, 0, 0, 0, dp(2))
            setLayerInset(2, dp(1), dp(1), dp(1), dp(3))
        }
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()

    companion object {
        private val ACCENT_PALETTE = intArrayOf(
            0xFF00C2C7.toInt(), // Signature Turquoise
            0xFF0097A7.toInt(), // Deep Turquoise
            0xFF8A939E.toInt(), // Slate Neutral
            0xFFD99B26.toInt(), // Muted Amber
            0xFF18DCE0.toInt(), // Glow Turquoise
            0xFFD94B57.toInt()  // Muted Coral
        )
    }
}
