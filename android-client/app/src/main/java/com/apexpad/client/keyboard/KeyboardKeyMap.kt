package com.apexpad.client.keyboard

import com.apexpad.client.protocol.Protocol

/**
 * Pure Kotlin, zero-Android-dependency PC Keyboard engine:
 *  - Win32 Virtual Key (`VK_*`) + PS/2 Set 1 Hardware ScanCode + Extended-Key definitions
 *  - 3-State Sticky Modifier state machine (`OFF` / `ONE_SHOT` / `LOCKED`)
 *  - IME Shortcut Auto-Converter (`Ctrl`/`Alt`/`Win` + ASCII -> Hardware `KEY_TAP`; Persian/English -> `UNICODE_CHAR`)
 *  - Incremental Composing Diff calculator for Gboard/Samsung/SwiftKey Persian & English IMEs
 *  - Zero-GC 16-slot Reliable UDP Pending-ACK Retransmission ring
 */
data class HardwareKeySpec(
    val label: String,
    val vk: Int,
    val scanCode: Int,
    val extended: Boolean = false,
    val modifierBit: Int = 0
) {
    fun wireFlags(): Int {
        var f = 0
        if (scanCode != 0) f = f or Protocol.KEY_FLAG_USE_SCANCODE
        if (extended) f = f or Protocol.KEY_FLAG_EXTENDED_KEY
        return f
    }
}

object KeyboardKeyMap {
    // Control & Navigation keys
    val ESC       = HardwareKeySpec("Esc", 0x1B, 0x01)
    val TAB       = HardwareKeySpec("Tab", 0x09, 0x0F)
    val CAPS      = HardwareKeySpec("Caps", 0x14, 0x3A)
    val ENTER     = HardwareKeySpec("Enter", 0x0D, 0x1C)
    val BACKSPACE = HardwareKeySpec("⌫", 0x08, 0x0E)
    val SPACE     = HardwareKeySpec("Space", 0x20, 0x39)

    // Modifiers (both left and right variants)
    val LCTRL     = HardwareKeySpec("Ctrl", 0xA2, 0x1D, false, Protocol.MOD_LCTRL)
    val LSHIFT    = HardwareKeySpec("Shift", 0xA0, 0x2A, false, Protocol.MOD_LSHIFT)
    val LALT      = HardwareKeySpec("Alt", 0xA4, 0x38, false, Protocol.MOD_LALT)
    val LWIN      = HardwareKeySpec("Win", 0x5B, 0x5B, true, Protocol.MOD_LWIN)
    val RCTRL     = HardwareKeySpec("RCtrl", 0xA3, 0x1D, true, Protocol.MOD_RCTRL)
    val RSHIFT    = HardwareKeySpec("RShift", 0xA1, 0x36, false, Protocol.MOD_RSHIFT)
    val RALT      = HardwareKeySpec("RAlt", 0xA5, 0x38, true, Protocol.MOD_RALT)
    val RWIN      = HardwareKeySpec("RWin", 0x5C, 0x5C, true, Protocol.MOD_RWIN)

    // Extended navigation & arrow cluster
    val INS       = HardwareKeySpec("Ins", 0x2D, 0x52, true)
    val DEL       = HardwareKeySpec("Del", 0x2E, 0x53, true)
    val HOME      = HardwareKeySpec("Home", 0x24, 0x47, true)
    val END       = HardwareKeySpec("End", 0x23, 0x4F, true)
    val PGUP      = HardwareKeySpec("PgUp", 0x21, 0x49, true)
    val PGDN      = HardwareKeySpec("PgDn", 0x22, 0x51, true)
    val UP        = HardwareKeySpec("↑", 0x26, 0x48, true)
    val DOWN      = HardwareKeySpec("↓", 0x28, 0x50, true)
    val LEFT      = HardwareKeySpec("←", 0x25, 0x4B, true)
    val RIGHT     = HardwareKeySpec("→", 0x27, 0x4D, true)
    val PRTSC     = HardwareKeySpec("PrtSc", 0x2C, 0x37, true)

    // Function keys F1..F12
    val F1  = HardwareKeySpec("F1",  0x70, 0x3B)
    val F2  = HardwareKeySpec("F2",  0x71, 0x3C)
    val F3  = HardwareKeySpec("F3",  0x72, 0x3D)
    val F4  = HardwareKeySpec("F4",  0x73, 0x3E)
    val F5  = HardwareKeySpec("F5",  0x74, 0x3F)
    val F6  = HardwareKeySpec("F6",  0x75, 0x40)
    val F7  = HardwareKeySpec("F7",  0x76, 0x41)
    val F8  = HardwareKeySpec("F8",  0x77, 0x42)
    val F9  = HardwareKeySpec("F9",  0x78, 0x43)
    val F10 = HardwareKeySpec("F10", 0x79, 0x44)
    val F11 = HardwareKeySpec("F11", 0x7A, 0x57)
    val F12 = HardwareKeySpec("F12", 0x7B, 0x58)
    val F_KEYS = arrayOf(F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12)

    // Media & Volume keys (VK-only path: scanCode = 0)
    val VOL_MUTE   = HardwareKeySpec("Mute", 0xAD, 0)
    val VOL_DOWN   = HardwareKeySpec("Vol-", 0xAE, 0)
    val VOL_UP     = HardwareKeySpec("Vol+", 0xAF, 0)
    val MEDIA_NEXT = HardwareKeySpec("Next", 0xB0, 0)
    val MEDIA_PREV = HardwareKeySpec("Prev", 0xB1, 0)
    val MEDIA_PLAY = HardwareKeySpec("Play", 0xB3, 0)

    // Number row & punctuation
    val GRAVE      = HardwareKeySpec("`", 0xC0, 0x29)
    val KEY_1      = HardwareKeySpec("1", 0x31, 0x02)
    val KEY_2      = HardwareKeySpec("2", 0x32, 0x03)
    val KEY_3      = HardwareKeySpec("3", 0x33, 0x04)
    val KEY_4      = HardwareKeySpec("4", 0x34, 0x05)
    val KEY_5      = HardwareKeySpec("5", 0x35, 0x06)
    val KEY_6      = HardwareKeySpec("6", 0x36, 0x07)
    val KEY_7      = HardwareKeySpec("7", 0x37, 0x08)
    val KEY_8      = HardwareKeySpec("8", 0x38, 0x09)
    val KEY_9      = HardwareKeySpec("9", 0x39, 0x0A)
    val KEY_0      = HardwareKeySpec("0", 0x30, 0x0B)
    val MINUS      = HardwareKeySpec("-", 0xBD, 0x0C)
    val EQUALS     = HardwareKeySpec("=", 0xBB, 0x0D)
    val LBRACKET   = HardwareKeySpec("[", 0xDB, 0x1A)
    val RBRACKET   = HardwareKeySpec("]", 0xDD, 0x1B)
    val BACKSLASH  = HardwareKeySpec("\\", 0xDC, 0x2B)
    val SEMICOLON  = HardwareKeySpec(";", 0xBA, 0x27)
    val APOSTROPHE = HardwareKeySpec("'", 0xDE, 0x28)
    val COMMA      = HardwareKeySpec(",", 0xBC, 0x33)
    val PERIOD     = HardwareKeySpec(".", 0xBE, 0x34)
    val SLASH      = HardwareKeySpec("/", 0xBF, 0x35)

    // Letters A..Z
    val Q = HardwareKeySpec("Q", 0x51, 0x10)
    val W = HardwareKeySpec("W", 0x57, 0x11)
    val E = HardwareKeySpec("E", 0x45, 0x12)
    val R = HardwareKeySpec("R", 0x52, 0x13)
    val T = HardwareKeySpec("T", 0x54, 0x14)
    val Y = HardwareKeySpec("Y", 0x59, 0x15)
    val U = HardwareKeySpec("U", 0x55, 0x16)
    val I = HardwareKeySpec("I", 0x49, 0x17)
    val O = HardwareKeySpec("O", 0x4F, 0x18)
    val P = HardwareKeySpec("P", 0x50, 0x19)
    val A = HardwareKeySpec("A", 0x41, 0x1E)
    val S = HardwareKeySpec("S", 0x53, 0x1F)
    val D = HardwareKeySpec("D", 0x44, 0x20)
    val F = HardwareKeySpec("F", 0x46, 0x21)
    val G = HardwareKeySpec("G", 0x47, 0x22)
    val H = HardwareKeySpec("H", 0x48, 0x23)
    val J = HardwareKeySpec("J", 0x4A, 0x24)
    val K = HardwareKeySpec("K", 0x4B, 0x25)
    val L = HardwareKeySpec("L", 0x4C, 0x26)
    val Z = HardwareKeySpec("Z", 0x5A, 0x2C)
    val X = HardwareKeySpec("X", 0x58, 0x2D)
    val C = HardwareKeySpec("C", 0x43, 0x2E)
    val V = HardwareKeySpec("V", 0x56, 0x2F)
    val B = HardwareKeySpec("B", 0x42, 0x30)
    val N = HardwareKeySpec("N", 0x4E, 0x31)
    val M = HardwareKeySpec("M", 0x4D, 0x32)

    private val letterTable = arrayOf(
        A, B, C, D, E, F, G, H, I, J, K, L, M,
        N, O, P, Q, R, S, T, U, V, W, X, Y, Z
    )

    private val digitTable = arrayOf(
        KEY_0, KEY_1, KEY_2, KEY_3, KEY_4, KEY_5, KEY_6, KEY_7, KEY_8, KEY_9
    )

    /**
     * Resolves an ASCII character typed on Android IME while Ctrl/Alt/Win is latched
     * into its real Windows hardware key (VK + PS/2 ScanCode) for reliable OS shortcuts!
     */
    fun forShortcutAscii(ch: Char): HardwareKeySpec? {
        return when (ch) {
            in 'a'..'z' -> letterTable[ch - 'a']
            in 'A'..'Z' -> letterTable[ch - 'A']
            in '0'..'9' -> digitTable[ch - '0']
            ' ' -> SPACE
            '\n', '\r' -> ENTER
            '\t' -> TAB
            '-', '_' -> MINUS
            '=', '+' -> EQUALS
            '[', '{' -> LBRACKET
            ']', '}' -> RBRACKET
            '\\', '|' -> BACKSLASH
            ';', ':' -> SEMICOLON
            '\'', '"' -> APOSTROPHE
            ',', '<' -> COMMA
            '.', '>' -> PERIOD
            '/', '?' -> SLASH
            '`', '~' -> GRAVE
            else -> null
        }
    }
}

/**
 * 3-State Sticky Modifier state machine for the IME PC Special Keys bar:
 *  - OFF (default)
 *  - ONE_SHOT (single tap -> applies to next key then auto-releases)
 *  - LOCKED (long-press or double-tap -> emits real hardware KEY_DOWN until tapped again!)
 */
class StickyModifierController {

    enum class State {
        OFF,
        ONE_SHOT,
        LOCKED
    }

    enum class Slot(val spec: HardwareKeySpec) {
        CTRL(KeyboardKeyMap.LCTRL),
        SHIFT(KeyboardKeyMap.LSHIFT),
        ALT(KeyboardKeyMap.LALT),
        WIN(KeyboardKeyMap.LWIN)
    }

    private val states = Array(Slot.entries.size) { State.OFF }
    private val lastTapMs = LongArray(Slot.entries.size) { -10_000L }

    fun stateOf(slot: Slot): State = states[slot.ordinal]

    fun activeModifierMask(): Int {
        var mask = 0
        for (slot in Slot.entries) {
            if (states[slot.ordinal] != State.OFF) {
                mask = mask or slot.spec.modifierBit
            }
        }
        return mask
    }

    fun hasShortcutModifier(): Boolean {
        val m = activeModifierMask()
        return (m and (Protocol.MOD_LCTRL or Protocol.MOD_LALT or Protocol.MOD_LWIN)) != 0
    }

    /**
     * Single-tap handler:
     *  - If LOCKED -> unlocks to OFF and emits KEY_UP
     *  - If ONE_SHOT within double-tap window -> promotes to LOCKED and emits KEY_DOWN
     *  - If ONE_SHOT after window -> clears to OFF
     *  - If OFF -> activates ONE_SHOT
     */
    fun onTap(
        slot: Slot,
        nowMs: Long,
        emitKeyDown: (HardwareKeySpec) -> Unit,
        emitKeyUp: (HardwareKeySpec) -> Unit
    ): State {
        val idx = slot.ordinal
        val cur = states[idx]
        val delta = nowMs - lastTapMs[idx]
        lastTapMs[idx] = nowMs

        val next = when (cur) {
            State.OFF -> State.ONE_SHOT
            State.ONE_SHOT -> {
                if (delta in 0L..DOUBLE_TAP_WINDOW_MS) {
                    emitKeyDown(slot.spec)
                    State.LOCKED
                } else {
                    State.OFF
                }
            }
            State.LOCKED -> {
                emitKeyUp(slot.spec)
                State.OFF
            }
        }
        states[idx] = next
        return next
    }

    /** Long-press immediately toggles LOCKED state (emitting KEY_DOWN on lock, KEY_UP on unlock). */
    fun onLongPress(
        slot: Slot,
        emitKeyDown: (HardwareKeySpec) -> Unit,
        emitKeyUp: (HardwareKeySpec) -> Unit
    ): State {
        val idx = slot.ordinal
        val next = if (states[idx] == State.LOCKED) {
            emitKeyUp(slot.spec)
            State.OFF
        } else {
            emitKeyDown(slot.spec)
            State.LOCKED
        }
        states[idx] = next
        return next
    }

    /** Clears all ONE_SHOT modifiers after a key is emitted; leaves LOCKED modifiers held. */
    fun consumeOneShotAfterKey(): Boolean {
        var changed = false
        for (i in states.indices) {
            if (states[i] == State.ONE_SHOT) {
                states[i] = State.OFF
                changed = true
            }
        }
        return changed
    }

    /** Releases all LOCKED modifiers (emitting KEY_UP) and clears ONE_SHOT states. */
    fun releaseAll(emitKeyUp: (HardwareKeySpec) -> Unit) {
        for (slot in Slot.entries) {
            val idx = slot.ordinal
            if (states[idx] == State.LOCKED) {
                emitKeyUp(slot.spec)
            }
            states[idx] = State.OFF
        }
    }

    companion object {
        const val DOUBLE_TAP_WINDOW_MS: Long = 350L
    }
}

/**
 * Pure IME commit resolver:
 *  - When Ctrl/Alt/Win is active and user types an ASCII key (e.g. Ctrl+c, Alt+f, Win+d),
 *    automatically emits a hardware ScanCode KEY_TAP instead of UNICODE_CHAR so Windows shortcuts work!
 *  - Otherwise streams UTF-16 code units (Persian/Farsi, English, punctuation, emoji) via UNICODE_CHAR,
 *    with '\n' -> ENTER and '\t' -> TAB hardware taps.
 */
object ImeShortcutResolver {
    fun interface EventSink {
        fun onEvent(eventKind: Byte, modifiers: Int, keyCode: Int, scanCode: Int, flags: Int)
    }

    /** Returns true if one-shot modifiers should be consumed after emitting this text. */
    fun resolveAndEmit(text: CharSequence, activeModifiers: Int, sink: EventSink): Boolean {
        if (text.isEmpty()) return false

        val shortcutModActive = (activeModifiers and
            (Protocol.MOD_LCTRL or Protocol.MOD_LALT or Protocol.MOD_LWIN)) != 0

        if (shortcutModActive && text.length == 1) {
            val ch = text[0]
            val spec = KeyboardKeyMap.forShortcutAscii(ch)
            if (spec != null) {
                val mods = if (ch in 'A'..'Z') (activeModifiers or Protocol.MOD_LSHIFT) else activeModifiers
                sink.onEvent(
                    Protocol.KEY_EVENT_TAP,
                    mods,
                    spec.vk,
                    spec.scanCode,
                    spec.wireFlags()
                )
                return true
            }
        }

        var emittedAny = false
        for (i in 0 until text.length) {
            val ch = text[i]
            when (ch) {
                '\n', '\r' -> {
                    sink.onEvent(
                        Protocol.KEY_EVENT_TAP,
                        activeModifiers,
                        KeyboardKeyMap.ENTER.vk,
                        KeyboardKeyMap.ENTER.scanCode,
                        KeyboardKeyMap.ENTER.wireFlags()
                    )
                    emittedAny = true
                }
                '\t' -> {
                    sink.onEvent(
                        Protocol.KEY_EVENT_TAP,
                        activeModifiers,
                        KeyboardKeyMap.TAB.vk,
                        KeyboardKeyMap.TAB.scanCode,
                        KeyboardKeyMap.TAB.wireFlags()
                    )
                    emittedAny = true
                }
                else -> {
                    sink.onEvent(
                        Protocol.KEY_EVENT_UNICODE_CHAR,
                        0,
                        ch.code and 0xFFFF,
                        0,
                        0
                    )
                    emittedAny = true
                }
            }
        }
        return emittedAny
    }
}

/**
 * Computes exact minimal (backspaces, appendedText) diff between previous and new IME composing text
 * so Persian/English word composition & autocorrect work cleanly with zero flicker.
 */
object ComposingDiffHelper {
    data class Diff(val backspaces: Int, val appendText: String)

    fun compute(previous: String, current: CharSequence): Diff {
        val minLen = minOf(previous.length, current.length)
        var common = 0
        while (common < minLen && previous[common] == current[common]) {
            common++
        }
        val backspaces = previous.length - common
        val appendText = if (common < current.length) {
            current.subSequence(common, current.length).toString()
        } else {
            ""
        }
        return Diff(backspaces, appendText)
    }
}

/**
 * Zero-GC fixed-size 16-slot Reliable UDP Pending-ACK Retransmission Ring.
 *  - Stores up to 16 in-flight KeyboardEventPacket (0x05) entries in primitive arrays.
 *  - Retransmits up to 4 times at 15ms intervals until matching KeyboardAckPacket (0x06) arrives.
 */
class UdpKeyboardRetryQueue {
    fun interface PacketSender {
        fun send(
            seqNum: Int,
            eventKind: Byte,
            modifiers: Int,
            keyCode: Int,
            scanCode: Int,
            flags: Int,
            timestampMs: Int
        )
    }

    private val active = BooleanArray(CAPACITY)
    private val seqs = IntArray(CAPACITY)
    private val kinds = ByteArray(CAPACITY)
    private val mods = IntArray(CAPACITY)
    private val keyCodes = IntArray(CAPACITY)
    private val scanCodes = IntArray(CAPACITY)
    private val flagsArr = IntArray(CAPACITY)
    private val timestamps = IntArray(CAPACITY)
    private val retriesLeft = IntArray(CAPACITY)
    private val nextRetryMs = LongArray(CAPACITY)
    private var nextVictim = 0

    fun clear() {
        for (i in 0 until CAPACITY) active[i] = false
        nextVictim = 0
    }

    fun activeCount(): Int {
        var c = 0
        for (i in 0 until CAPACITY) if (active[i]) c++
        return c
    }

    fun trackSent(
        seqNum: Int,
        eventKind: Byte,
        modifiers: Int,
        keyCode: Int,
        scanCode: Int,
        flags: Int,
        timestampMs: Int,
        nowMs: Long
    ) {
        var slot = -1
        for (i in 0 until CAPACITY) {
            if (!active[i]) {
                slot = i
                break
            }
        }
        if (slot < 0) {
            slot = nextVictim
            nextVictim = (nextVictim + 1) and (CAPACITY - 1)
        }
        active[slot] = true
        seqs[slot] = seqNum and 0xFFFF
        kinds[slot] = eventKind
        mods[slot] = modifiers and 0xFF
        keyCodes[slot] = keyCode and 0xFFFF
        scanCodes[slot] = scanCode and 0xFFFF
        flagsArr[slot] = flags and 0xFFFF
        timestamps[slot] = timestampMs
        retriesLeft[slot] = MAX_RETRIES
        nextRetryMs[slot] = nowMs + RETRY_INTERVAL_MS
    }

    fun onAckReceived(ackSeqNum: Int): Boolean {
        val masked = ackSeqNum and 0xFFFF
        var matched = false
        for (i in 0 until CAPACITY) {
            if (active[i] && seqs[i] == masked) {
                active[i] = false
                matched = true
            }
        }
        return matched
    }

    fun tickRetransmits(nowMs: Long, sender: PacketSender): Int {
        var sentCount = 0
        for (i in 0 until CAPACITY) {
            if (!active[i]) continue
            if (nowMs >= nextRetryMs[i]) {
                sender.send(
                    seqs[i],
                    kinds[i],
                    mods[i],
                    keyCodes[i],
                    scanCodes[i],
                    flagsArr[i],
                    timestamps[i]
                )
                sentCount++
                retriesLeft[i]--
                if (retriesLeft[i] <= 0) {
                    active[i] = false
                } else {
                    nextRetryMs[i] = nowMs + RETRY_INTERVAL_MS
                }
            }
        }
        return sentCount
    }

    companion object {
        const val CAPACITY: Int = 16
        const val MAX_RETRIES: Int = 4
        const val RETRY_INTERVAL_MS: Long = 15L
    }
}
