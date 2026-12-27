package com.apexpad.client.ui

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.apexpad.client.keyboard.ComposingDiffHelper
import com.apexpad.client.keyboard.HardwareKeySpec
import com.apexpad.client.keyboard.KeyboardKeyMap

/**
 * Lightweight, zero-bug custom Android IME bridge View (`onCheckIsTextEditor() = true`).
 *
 * Key engineering fixes:
 *  - Sets `IME_FLAG_NO_EXTRACT_UI | IME_FLAG_NO_FULLSCREEN` so Landscape IME NEVER hides our
 *    pinned PC Special Keys & Sticky Modifiers bar behind Android's white fullscreen editor.
 *  - Handles `commitText`, incremental `setComposingText` diffs (for Persian/English glide &
 *    autocorrect keyboards), `finishComposingText`, `deleteSurroundingText`,
 *    `deleteSurroundingTextInCodePoints`, AND `sendKeyEvent(KEYCODE_DEL)`.
 *  - Explicitly solves the Gboard / Samsung empty-buffer Backspace bug by emitting a real
 *    Win32 `VK_BACK` hardware scan code even when no local composing buffer exists.
 */
class ImeKeyboardBridge(context: Context) : View(context) {

    interface ImeListener {
        fun onImeCommitText(text: CharSequence)
        fun onImeHardwareKeyTap(spec: HardwareKeySpec)
    }

    var listener: ImeListener? = null
    private var activeComposing: String = ""

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setOnClickListener { showIme() }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE
        outAttrs.initialSelStart = -1
        outAttrs.initialSelEnd = -1
        return ApexInputConnection(this)
    }

    fun showIme() {
        requestFocus()
        post {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun hideIme() {
        activeComposing = ""
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }

    fun resetComposingState() {
        activeComposing = ""
    }

    private inner class ApexInputConnection(targetView: View) : BaseInputConnection(targetView, false) {

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (text == null) return true
            if (activeComposing.isNotEmpty()) {
                val diff = ComposingDiffHelper.compute(activeComposing, text)
                emitBackspaces(diff.backspaces)
                if (diff.appendText.isNotEmpty()) {
                    listener?.onImeCommitText(diff.appendText)
                }
                activeComposing = ""
            } else if (text.isNotEmpty()) {
                listener?.onImeCommitText(text)
            }
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val incoming = text ?: ""
            val diff = ComposingDiffHelper.compute(activeComposing, incoming)
            emitBackspaces(diff.backspaces)
            if (diff.appendText.isNotEmpty()) {
                listener?.onImeCommitText(diff.appendText)
            }
            activeComposing = incoming.toString()
            return true
        }

        override fun finishComposingText(): Boolean {
            activeComposing = ""
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength <= 0 && afterLength <= 0) return true
            if (beforeLength > 0) {
                emitBackspaces(beforeLength)
                if (activeComposing.isNotEmpty()) {
                    activeComposing = if (beforeLength >= activeComposing.length) {
                        ""
                    } else {
                        activeComposing.substring(0, activeComposing.length - beforeLength)
                    }
                }
            }
            if (afterLength > 0) {
                repeat(afterLength.coerceAtMost(32)) {
                    listener?.onImeHardwareKeyTap(KeyboardKeyMap.DEL)
                }
            }
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            return deleteSurroundingText(beforeLength, afterLength)
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            if (n <= 0) return ""
            return if (activeComposing.length <= n) {
                activeComposing
            } else {
                activeComposing.substring(activeComposing.length - n)
            }
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""

        override fun sendKeyEvent(event: KeyEvent?): Boolean {
            if (event == null) return false
            if (event.action != KeyEvent.ACTION_DOWN) return true

            val mapped: HardwareKeySpec? = when (event.keyCode) {
                KeyEvent.KEYCODE_DEL -> {
                    if (activeComposing.isNotEmpty()) {
                        activeComposing = activeComposing.dropLast(1)
                    }
                    KeyboardKeyMap.BACKSPACE
                }
                KeyEvent.KEYCODE_FORWARD_DEL -> KeyboardKeyMap.DEL
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    activeComposing = ""
                    KeyboardKeyMap.ENTER
                }
                KeyEvent.KEYCODE_TAB -> {
                    activeComposing = ""
                    KeyboardKeyMap.TAB
                }
                KeyEvent.KEYCODE_ESCAPE -> {
                    activeComposing = ""
                    KeyboardKeyMap.ESC
                }
                KeyEvent.KEYCODE_DPAD_UP -> KeyboardKeyMap.UP
                KeyEvent.KEYCODE_DPAD_DOWN -> KeyboardKeyMap.DOWN
                KeyEvent.KEYCODE_DPAD_LEFT -> KeyboardKeyMap.LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> KeyboardKeyMap.RIGHT
                KeyEvent.KEYCODE_MOVE_HOME -> KeyboardKeyMap.HOME
                KeyEvent.KEYCODE_MOVE_END -> KeyboardKeyMap.END
                KeyEvent.KEYCODE_PAGE_UP -> KeyboardKeyMap.PGUP
                KeyEvent.KEYCODE_PAGE_DOWN -> KeyboardKeyMap.PGDN
                else -> null
            }

            if (mapped != null) {
                listener?.onImeHardwareKeyTap(mapped)
                return true
            }

            val unicode = event.unicodeChar
            if (unicode > 0) {
                listener?.onImeCommitText(unicode.toChar().toString())
                return true
            }
            return super.sendKeyEvent(event)
        }

        private fun emitBackspaces(count: Int) {
            val capped = count.coerceIn(0, 64)
            for (i in 0 until capped) {
                listener?.onImeHardwareKeyTap(KeyboardKeyMap.BACKSPACE)
            }
        }
    }
}
