package com.apexpad.client.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.apexpad.client.keyboard.HardwareKeySpec
import com.apexpad.client.keyboard.KeyboardKeyMap
import com.apexpad.client.theme.ApexProceduralTextures
import com.apexpad.client.theme.ApexTheme

/**
 * Pure custom View / Canvas 65%/75% PC Hardware Keyboard ("PC Deck" — default in Landscape).
 *
 * Strict performance & reliability guarantees:
 *  - ZERO heap allocations inside `onDraw()` and `onTouchEvent()` (all Paint, RectF, KeyCell,
 *    and pointer tracking arrays pre-allocated up front).
 *  - True multi-touch hardware key tracking isolated by `pointerId` (`0..15`): hold Shift+W+Space
 *    or Ctrl+Shift+Esc simultaneously with genuine `KEY_DOWN` on press and `KEY_UP` on release.
 *  - Tracks the exact pressed `HardwareKeySpec` per pointer so toggling `Fn` mid-hold NEVER leaves
 *    a stuck key on Windows.
 *  - Toggleable `Fn` layer for `F1–F12`, `Ins`, `PrtSc`, and Media/Volume keys.
 */
class PcKeyboardCanvasView(context: Context) : View(context) {

    interface DeckCallbacks {
        fun onHardwareKeyDown(spec: HardwareKeySpec)
        fun onHardwareKeyUp(spec: HardwareKeySpec)
        fun onReleaseAllRequested()
    }

    private class KeyCell(
        val row: Int,
        val weight: Float,
        val normalSpec: HardwareKeySpec?,
        val fnSpec: HardwareKeySpec?,
        val isFnToggle: Boolean = false,
        val isAccentMod: Boolean = false
    ) {
        val rect = RectF()
    }

    var callbacks: DeckCallbacks? = null
    private var amoledDimMode: Boolean = false
    private var fnLayerActive: Boolean = false

    private val density = resources.displayMetrics.density
    private val cornerRadius = 7f * density
    private val keyGapPx = 4f * density
    private val padHPx = 6f * density
    private val padVPx = 6f * density

    // Pre-allocated Paints (zero GC in onDraw!)
    private val bgPaint = Paint()
    private val grainPaint = Paint()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bevelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }
    private val keyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val keyStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }
    private val primaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
    }
    private val tmpShadowRect = RectF()

    // Pre-allocated 65%/75% PC keyboard layout (5 rows)
    private val keys: Array<KeyCell> = buildKeyboardCells()
    private val rowCounts = IntArray(ROW_COUNT)
    private val rowWeightSums = FloatArray(ROW_COUNT)

    // Pre-allocated multi-touch pointer isolation tables (zero GC in onTouchEvent!)
    private val keyPressCounts = IntArray(keys.size)
    private val pointerToKeyIdx = IntArray(MAX_POINTERS) { -1 }
    private val pointerPressedSpec = arrayOfNulls<HardwareKeySpec>(MAX_POINTERS)

    init {
        for (k in keys) {
            rowCounts[k.row]++
            rowWeightSums[k.row] += k.weight
        }
        isClickable = true
    }

    fun applyTheme() {
        invalidate()
    }

    fun setAmoledDimMode(enabled: Boolean) {
        if (amoledDimMode != enabled) {
            amoledDimMode = enabled
            invalidate()
        }
    }

    /** Fail-safe release of every held hardware key (called on onPause / ACTION_CANCEL / exit). */
    fun releaseAllKeys() {
        var releasedAny = false
        for (pid in 0 until MAX_POINTERS) {
            val idx = pointerToKeyIdx[pid]
            val spec = pointerPressedSpec[pid]
            pointerToKeyIdx[pid] = -1
            pointerPressedSpec[pid] = null
            if (idx >= 0 && idx < keyPressCounts.size) {
                keyPressCounts[idx] = 0
            }
            if (spec != null) {
                callbacks?.onHardwareKeyUp(spec)
                releasedAny = true
            }
        }
        for (i in keyPressCounts.indices) keyPressCounts[i] = 0
        if (releasedAny) {
            callbacks?.onReleaseAllRequested()
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val usableW = (w - padHPx * 2f).coerceAtLeast(1f)
        val usableH = (h - padVPx * 2f).coerceAtLeast(1f)
        val rowH = (usableH - keyGapPx * (ROW_COUNT - 1)) / ROW_COUNT

        val rowCursorX = FloatArray(ROW_COUNT) { padHPx }
        for (k in keys) {
            val r = k.row
            val totalGapW = keyGapPx * (rowCounts[r] - 1)
            val availRowW = (usableW - totalGapW).coerceAtLeast(1f)
            val kw = availRowW * (k.weight / rowWeightSums[r])
            val top = padVPx + r * (rowH + keyGapPx)
            k.rect.set(rowCursorX[r], top, rowCursorX[r] + kw, top + rowH)
            rowCursorX[r] += kw + keyGapPx
        }

        // Scale typography cleanly for both Landscape and Portrait dimensions
        val baseKeyDim = minOf(rowH, usableW / 14.5f)
        primaryTextPaint.textSize = (baseKeyDim * 0.34f).coerceIn(10f * density, 18f * density)
        subTextPaint.textSize = (baseKeyDim * 0.20f).coerceIn(7.5f * density, 11f * density)
    }

    override fun onDraw(canvas: Canvas) {
        val pal = ApexTheme.current
        // Pure #000000 in AMOLED Dim Mode; anodized obsidian / matte ceramic grain otherwise
        if (amoledDimMode) {
            canvas.drawColor(Color.BLACK)
        } else {
            bgPaint.color = pal.bg
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
            grainPaint.shader = ApexProceduralTextures.surfaceGrainShader(pal.isLight)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), grainPaint)
        }

        val textOffsetY = -(primaryTextPaint.descent() + primaryTextPaint.ascent()) * 0.5f

        for (i in keys.indices) {
            val cell = keys[i]
            val r = cell.rect
            val pressed = keyPressCounts[i] > 0
            val fnOnThis = cell.isFnToggle && fnLayerActive

            val activeSpec = if (fnLayerActive && cell.fnSpec != null) cell.fnSpec else cell.normalSpec

            canvas.save()
            if (pressed) {
                // Crisp 0.96 tactile press scale-down (Part 1.2!)
                canvas.scale(0.96f, 0.96f, r.centerX(), r.centerY())
            } else if (!amoledDimMode) {
                // Soft bottom physical contact shadow
                tmpShadowRect.set(r.left, r.top + 1.8f * density, r.right, r.bottom + 1.8f * density)
                shadowPaint.color = pal.keyShadowBottom
                canvas.drawRoundRect(tmpShadowRect, cornerRadius, cornerRadius, shadowPaint)
            }

            // Keycap background & outline (strict 90/10 monochrome + turquoise)
            if (amoledDimMode) {
                keyFillPaint.color = when {
                    pressed -> pal.accentTint
                    fnOnThis -> pal.accentTint
                    else -> Color.BLACK
                }
                keyStrokePaint.color = when {
                    pressed -> pal.accentGlow
                    fnOnThis -> pal.accent
                    cell.isAccentMod -> Color.rgb(54, 62, 72)
                    else -> Color.rgb(34, 38, 44)
                }
            } else {
                keyFillPaint.color = when {
                    pressed -> pal.accent
                    fnOnThis -> pal.accentTint
                    cell.isAccentMod || cell.isFnToggle -> pal.cardSub
                    else -> pal.card
                }
                keyStrokePaint.color = when {
                    pressed -> pal.accentGlow
                    fnOnThis -> pal.accent
                    cell.isAccentMod -> pal.borderBright
                    else -> pal.border
                }
            }
            keyStrokePaint.strokeWidth = (if (pressed) 1.5f else 1.0f) * density
            canvas.drawRoundRect(r, cornerRadius, cornerRadius, keyFillPaint)

            // 1px top inner-bevel highlight on unpressed tactile keys
            if (!pressed && !amoledDimMode) {
                bevelPaint.color = pal.keyBevelTop
                canvas.drawLine(r.left + cornerRadius, r.top + 1.0f * density, r.right - cornerRadius, r.top + 1.0f * density, bevelPaint)
            }
            canvas.drawRoundRect(r, cornerRadius, cornerRadius, keyStrokePaint)

            // Primary key label
            val mainLabel = when {
                cell.isFnToggle -> "Fn"
                activeSpec != null -> activeSpec.label
                else -> ""
            }
            primaryTextPaint.color = when {
                pressed && !amoledDimMode -> pal.onAccent
                pressed -> pal.accentGlow
                fnOnThis -> pal.accent
                amoledDimMode -> Color.rgb(176, 184, 194)
                cell.isAccentMod -> pal.textSecondary
                else -> pal.textPrimary
            }
            canvas.drawText(mainLabel, r.centerX(), r.centerY() + textOffsetY, primaryTextPaint)

            // Subtle Fn secondary legend in top-right corner when Fn layer is off
            if (!fnLayerActive && cell.fnSpec != null && cell.normalSpec != null &&
                cell.fnSpec.label != cell.normalSpec.label
            ) {
                subTextPaint.color = if (amoledDimMode) Color.rgb(84, 92, 102) else pal.textSecondary
                subTextPaint.alpha = if (amoledDimMode) 150 else 155
                canvas.drawText(
                    cell.fnSpec.label,
                    r.right - 4f * density,
                    r.top + subTextPaint.textSize + 2f * density,
                    subTextPaint
                )
            }
            canvas.restore()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Wipe any stale pointers left behind if a notification swallowed a prior ACTION_UP
                releaseAllKeys()
                val actionIdx = event.actionIndex
                val pid = event.getPointerId(actionIdx)
                handleKeyPointerDown(pid, event.getX(actionIdx), event.getY(actionIdx))
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val actionIdx = event.actionIndex
                val pid = event.getPointerId(actionIdx)
                handleKeyPointerDown(pid, event.getX(actionIdx), event.getY(actionIdx))
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val actionIdx = event.actionIndex
                val pid = event.getPointerId(actionIdx)
                if (pid in 0 until MAX_POINTERS) {
                    releasePointer(pid)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                releaseAllKeys()
                return true
            }
        }
        return true
    }

    private fun handleKeyPointerDown(pid: Int, x: Float, y: Float) {
        if (pid !in 0 until MAX_POINTERS) return
        val hitIdx = hitTestKey(x, y)
        if (hitIdx < 0) return
        val cell = keys[hitIdx]
        if (cell.isFnToggle) {
            fnLayerActive = !fnLayerActive
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            invalidate()
        } else {
            val spec = if (fnLayerActive && cell.fnSpec != null) cell.fnSpec else cell.normalSpec
            if (spec != null) {
                pointerToKeyIdx[pid] = hitIdx
                pointerPressedSpec[pid] = spec
                keyPressCounts[hitIdx]++
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                callbacks?.onHardwareKeyDown(spec)
                invalidate()
            }
        }
    }

    private fun releasePointer(pid: Int) {
        val idx = pointerToKeyIdx[pid]
        val spec = pointerPressedSpec[pid]
        pointerToKeyIdx[pid] = -1
        pointerPressedSpec[pid] = null
        if (idx >= 0 && idx < keyPressCounts.size) {
            keyPressCounts[idx] = (keyPressCounts[idx] - 1).coerceAtLeast(0)
        }
        if (spec != null) {
            callbacks?.onHardwareKeyUp(spec)
            invalidate()
        }
    }

    private fun hitTestKey(x: Float, y: Float): Int {
        for (i in keys.indices) {
            if (keys[i].rect.contains(x, y)) return i
        }
        return -1
    }

    private fun buildKeyboardCells(): Array<KeyCell> {
        val k = KeyboardKeyMap
        return arrayOf(
            // Row 0: Esc, 1..0, -, =, Backspace, Del (Fn -> `, F1..F12, Ins, PrtSc)
            KeyCell(0, 1.05f, k.ESC, k.GRAVE, isAccentMod = true),
            KeyCell(0, 1.0f, k.KEY_1, k.F1),
            KeyCell(0, 1.0f, k.KEY_2, k.F2),
            KeyCell(0, 1.0f, k.KEY_3, k.F3),
            KeyCell(0, 1.0f, k.KEY_4, k.F4),
            KeyCell(0, 1.0f, k.KEY_5, k.F5),
            KeyCell(0, 1.0f, k.KEY_6, k.F6),
            KeyCell(0, 1.0f, k.KEY_7, k.F7),
            KeyCell(0, 1.0f, k.KEY_8, k.F8),
            KeyCell(0, 1.0f, k.KEY_9, k.F9),
            KeyCell(0, 1.0f, k.KEY_0, k.F10),
            KeyCell(0, 1.0f, k.MINUS, k.F11),
            KeyCell(0, 1.0f, k.EQUALS, k.F12),
            KeyCell(0, 1.75f, k.BACKSPACE, k.INS, isAccentMod = true),
            KeyCell(0, 1.1f, k.DEL, k.PRTSC, isAccentMod = true),

            // Row 1: Tab, Q..P, [, ], \, Home (Fn -> Vol-, Vol+, Mute, PgUp)
            KeyCell(1, 1.45f, k.TAB, k.TAB, isAccentMod = true),
            KeyCell(1, 1.0f, k.Q, null),
            KeyCell(1, 1.0f, k.W, null),
            KeyCell(1, 1.0f, k.E, null),
            KeyCell(1, 1.0f, k.R, null),
            KeyCell(1, 1.0f, k.T, null),
            KeyCell(1, 1.0f, k.Y, null),
            KeyCell(1, 1.0f, k.U, null),
            KeyCell(1, 1.0f, k.I, null),
            KeyCell(1, 1.0f, k.O, null),
            KeyCell(1, 1.0f, k.P, null),
            KeyCell(1, 1.0f, k.LBRACKET, k.VOL_DOWN),
            KeyCell(1, 1.0f, k.RBRACKET, k.VOL_UP),
            KeyCell(1, 1.35f, k.BACKSLASH, k.VOL_MUTE),
            KeyCell(1, 1.1f, k.HOME, k.PGUP, isAccentMod = true),

            // Row 2: Caps, A..L, ;, ', Enter, End (Fn -> Prev, Play, Next, PgDn)
            KeyCell(2, 1.70f, k.CAPS, k.CAPS, isAccentMod = true),
            KeyCell(2, 1.0f, k.A, null),
            KeyCell(2, 1.0f, k.S, null),
            KeyCell(2, 1.0f, k.D, null),
            KeyCell(2, 1.0f, k.F, null),
            KeyCell(2, 1.0f, k.G, null),
            KeyCell(2, 1.0f, k.H, null),
            KeyCell(2, 1.0f, k.J, null),
            KeyCell(2, 1.0f, k.K, null),
            KeyCell(2, 1.0f, k.L, null),
            KeyCell(2, 1.0f, k.SEMICOLON, k.MEDIA_PREV),
            KeyCell(2, 1.0f, k.APOSTROPHE, k.MEDIA_PLAY),
            KeyCell(2, 2.10f, k.ENTER, k.MEDIA_NEXT, isAccentMod = true),
            KeyCell(2, 1.1f, k.END, k.PGDN, isAccentMod = true),

            // Row 3: Shift, Z..M, ,, ., /, RShift, Up, PgUp
            KeyCell(3, 2.10f, k.LSHIFT, k.LSHIFT, isAccentMod = true),
            KeyCell(3, 1.0f, k.Z, null),
            KeyCell(3, 1.0f, k.X, null),
            KeyCell(3, 1.0f, k.C, null),
            KeyCell(3, 1.0f, k.V, null),
            KeyCell(3, 1.0f, k.B, null),
            KeyCell(3, 1.0f, k.N, null),
            KeyCell(3, 1.0f, k.M, null),
            KeyCell(3, 1.0f, k.COMMA, null),
            KeyCell(3, 1.0f, k.PERIOD, null),
            KeyCell(3, 1.0f, k.SLASH, null),
            KeyCell(3, 1.65f, k.RSHIFT, k.RSHIFT, isAccentMod = true),
            KeyCell(3, 1.05f, k.UP, k.PGUP, isAccentMod = true),
            KeyCell(3, 1.1f, k.PGUP, k.INS, isAccentMod = true),

            // Row 4: Ctrl, Win, Alt, Space, RAlt, Fn, RCtrl, Left, Down, Right
            KeyCell(4, 1.35f, k.LCTRL, k.LCTRL, isAccentMod = true),
            KeyCell(4, 1.15f, k.LWIN, k.LWIN, isAccentMod = true),
            KeyCell(4, 1.25f, k.LALT, k.LALT, isAccentMod = true),
            KeyCell(4, 5.45f, k.SPACE, k.SPACE),
            KeyCell(4, 1.15f, k.RALT, k.RALT, isAccentMod = true),
            KeyCell(4, 1.15f, null, null, isFnToggle = true, isAccentMod = true),
            KeyCell(4, 1.20f, k.RCTRL, k.RCTRL, isAccentMod = true),
            KeyCell(4, 1.05f, k.LEFT, k.HOME, isAccentMod = true),
            KeyCell(4, 1.05f, k.DOWN, k.PGDN, isAccentMod = true),
            KeyCell(4, 1.1f, k.RIGHT, k.END, isAccentMod = true)
        )
    }

    companion object {
        private const val ROW_COUNT = 5
        private const val MAX_POINTERS = 16
    }
}
