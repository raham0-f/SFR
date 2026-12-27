package com.apexpad.client.bluetooth

import com.apexpad.client.protocol.Protocol

/**
 * Pure JVM-testable Composite USB/Bluetooth HID Report Descriptor & Zero-GC Report Packer (SFR v2.9 Part 2).
 *
 * Single composite HID descriptor supporting 4 Report IDs so any Windows, macOS, Linux, or Android
 * host recognizes the phone natively with ZERO PC companion software required:
 *  - Report ID 1 — Mouse (4 bytes): buttons[5b]+pad[3b], dx(i8), dy(i8), wheel(i8)
 *  - Report ID 2 — Keyboard (8 bytes): modifiers(u8), reserved(0), 6x Usage Page 0x07 keycodes
 *  - Report ID 3 — Consumer Media Control (2 bytes): 7 media bits + 9 pad bits
 *  - Report ID 4 — Standard HID Gamepad (9 bytes): 16 buttons(u16 LE), Hat Switch(4b)+pad(4b), 6x axes(i8)
 */
object BluetoothHidReportPacker {

    const val REPORT_ID_MOUSE: Int = 1
    const val REPORT_ID_KEYBOARD: Int = 2
    const val REPORT_ID_CONSUMER: Int = 3
    const val REPORT_ID_GAMEPAD: Int = 4

    const val SIZE_MOUSE_REPORT: Int = 4
    const val SIZE_KEYBOARD_REPORT: Int = 8
    const val SIZE_CONSUMER_REPORT: Int = 2
    const val SIZE_GAMEPAD_REPORT: Int = 9

    // Consumer Media bitmask (Report ID 3, 16-bit LE)
    const val MEDIA_BIT_PLAY_PAUSE: Int = 1 shl 0
    const val MEDIA_BIT_NEXT_TRACK: Int = 1 shl 1
    const val MEDIA_BIT_PREV_TRACK: Int = 1 shl 2
    const val MEDIA_BIT_STOP: Int       = 1 shl 3
    const val MEDIA_BIT_VOL_UP: Int     = 1 shl 4
    const val MEDIA_BIT_VOL_DOWN: Int   = 1 shl 5
    const val MEDIA_BIT_MUTE: Int       = 1 shl 6

    /**
     * Valid Composite USB/Bluetooth HID Report Descriptor covering Report IDs 1..4.
     * Every Collection (0xA1) is strictly balanced with End Collection (0xC0).
     */
    val COMPOSITE_HID_DESCRIPTOR: ByteArray = byteArrayOf(
        // ==================== Report ID 1: Mouse (4 bytes) ====================
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x02,       // Usage (Mouse)
        0xA1.toByte(), 0x01, // Collection (Application)
        0x85.toByte(), 0x01, //   Report ID (1)
        0x09, 0x01,       //   Usage (Pointer)
        0xA1.toByte(), 0x00, //   Collection (Physical)
        0x05, 0x09,       //     Usage Page (Button)
        0x19, 0x01,       //     Usage Minimum (1)
        0x29, 0x05,       //     Usage Maximum (5: Left, Right, Middle, Back, Forward)
        0x15, 0x00,       //     Logical Minimum (0)
        0x25, 0x01,       //     Logical Maximum (1)
        0x95.toByte(), 0x05, //     Report Count (5)
        0x75, 0x01,       //     Report Size (1)
        0x81.toByte(), 0x02, //     Input (Data, Var, Abs)
        0x95.toByte(), 0x01, //     Report Count (1)
        0x75, 0x03,       //     Report Size (3) — padding
        0x81.toByte(), 0x01, //     Input (Const)
        0x05, 0x01,       //     Usage Page (Generic Desktop)
        0x09, 0x30,       //     Usage (X)
        0x09, 0x31,       //     Usage (Y)
        0x09, 0x38,       //     Usage (Wheel)
        0x15, 0x81.toByte(), //     Logical Minimum (-127)
        0x25, 0x7F,       //     Logical Maximum (127)
        0x75, 0x08,       //     Report Size (8)
        0x95.toByte(), 0x03, //     Report Count (3)
        0x81.toByte(), 0x06, //     Input (Data, Var, Rel)
        0xC0.toByte(),    //   End Collection (Physical)
        0xC0.toByte(),    // End Collection (Application)

        // ==================== Report ID 2: Keyboard (8 bytes) ====================
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x06,       // Usage (Keyboard)
        0xA1.toByte(), 0x01, // Collection (Application)
        0x85.toByte(), 0x02, //   Report ID (2)
        0x05, 0x07,       //   Usage Page (Keyboard/Keypad)
        0x19, 0xE0.toByte(), //   Usage Minimum (224 = Left Control)
        0x29, 0xE7.toByte(), //   Usage Maximum (231 = Right GUI)
        0x15, 0x00,       //   Logical Minimum (0)
        0x25, 0x01,       //   Logical Maximum (1)
        0x75, 0x01,       //   Report Size (1)
        0x95.toByte(), 0x08, //   Report Count (8)
        0x81.toByte(), 0x02, //   Input (Data, Var, Abs) — modifiers
        0x95.toByte(), 0x01, //   Report Count (1)
        0x75, 0x08,       //   Report Size (8)
        0x81.toByte(), 0x01, //   Input (Const) — reserved byte
        0x95.toByte(), 0x06, //   Report Count (6)
        0x75, 0x08,       //   Report Size (8)
        0x15, 0x00,       //   Logical Minimum (0)
        0x25, 0x65,       //   Logical Maximum (101)
        0x05, 0x07,       //   Usage Page (Keyboard/Keypad)
        0x19, 0x00,       //   Usage Minimum (0)
        0x29, 0x65,       //   Usage Maximum (101)
        0x81.toByte(), 0x00, //   Input (Data, Array) — 6 keycodes
        0xC0.toByte(),    // End Collection (Application)

        // ==================== Report ID 3: Consumer Media (2 bytes) ====================
        0x05, 0x0C,       // Usage Page (Consumer)
        0x09, 0x01,       // Usage (Consumer Control)
        0xA1.toByte(), 0x01, // Collection (Application)
        0x85.toByte(), 0x03, //   Report ID (3)
        0x15, 0x00,       //   Logical Minimum (0)
        0x25, 0x01,       //   Logical Maximum (1)
        0x75, 0x01,       //   Report Size (1)
        0x95.toByte(), 0x07, //   Report Count (7)
        0x09, 0xCD.toByte(), //   Usage (Play/Pause)
        0x09, 0xB5.toByte(), //   Usage (Scan Next Track)
        0x09, 0xB6.toByte(), //   Usage (Scan Previous Track)
        0x09, 0xB7.toByte(), //   Usage (Stop)
        0x09, 0xE9.toByte(), //   Usage (Volume Increment)
        0x09, 0xEA.toByte(), //   Usage (Volume Decrement)
        0x09, 0xE2.toByte(), //   Usage (Mute)
        0x81.toByte(), 0x02, //   Input (Data, Var, Abs)
        0x75, 0x09,       //   Report Size (9) — pad to 16 bits (2 bytes)
        0x95.toByte(), 0x01, //   Report Count (1)
        0x81.toByte(), 0x01, //   Input (Const)
        0xC0.toByte(),    // End Collection (Application)

        // ==================== Report ID 4: Standard HID Gamepad (9 bytes) ====================
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x05,       // Usage (Game Pad)
        0xA1.toByte(), 0x01, // Collection (Application)
        0x85.toByte(), 0x04, //   Report ID (4)
        0x05, 0x09,       //   Usage Page (Button)
        0x19, 0x01,       //   Usage Minimum (1)
        0x29, 0x10,       //   Usage Maximum (16)
        0x15, 0x00,       //   Logical Minimum (0)
        0x25, 0x01,       //   Logical Maximum (1)
        0x75, 0x01,       //   Report Size (1)
        0x95.toByte(), 0x10, //   Report Count (16) -> 2 bytes
        0x81.toByte(), 0x02, //   Input (Data, Var, Abs)
        0x05, 0x01,       //   Usage Page (Generic Desktop)
        0x09, 0x39,       //   Usage (Hat switch)
        0x15, 0x00,       //   Logical Minimum (0 = North)
        0x25, 0x07,       //   Logical Maximum (7 = North-West; 8 = Neutral null state)
        0x35, 0x00,       //   Physical Minimum (0)
        0x46, 0x3B, 0x01, //   Physical Maximum (315)
        0x65, 0x14,       //   Unit (Eng Rot: Angular Pos)
        0x75, 0x04,       //   Report Size (4)
        0x95.toByte(), 0x01, //   Report Count (1)
        0x81.toByte(), 0x42, //   Input (Data, Var, Abs, Null State)
        0x75, 0x04,       //   Report Size (4) — pad to byte boundary
        0x95.toByte(), 0x01, //   Report Count (1)
        0x81.toByte(), 0x01, //   Input (Const)
        0x05, 0x01,       //   Usage Page (Generic Desktop)
        0x09, 0x30,       //   Usage (X  = LX)
        0x09, 0x31,       //   Usage (Y  = LY)
        0x09, 0x32,       //   Usage (Z  = RX)
        0x09, 0x35,       //   Usage (Rz = RY)
        0x09, 0x33,       //   Usage (Rx = L2)
        0x09, 0x34,       //   Usage (Ry = R2)
        0x15, 0x81.toByte(), //   Logical Minimum (-127)
        0x25, 0x7F,       //   Logical Maximum (127)
        0x75, 0x08,       //   Report Size (8)
        0x95.toByte(), 0x06, //   Report Count (6) -> 6 bytes
        0x81.toByte(), 0x02, //   Input (Data, Var, Abs)
        0xC0.toByte()     // End Collection (Application)
    )

    /**
     * Validates a raw HID Report Descriptor by walking short HID items:
     *  - Ensures balanced Collection (0xA1) / End Collection (0xC0) depth == 0.
     *  - Ensures Report IDs 1, 2, 3, and 4 are all declared cleanly.
     */
    fun validateDescriptor(desc: ByteArray): Boolean {
        if (desc.isEmpty()) return false
        var i = 0
        var depth = 0
        var seenReportIds = 0
        while (i < desc.size) {
            val prefix = desc[i].toInt() and 0xFF
            if (prefix == 0xFE) {
                // Long item
                if (i + 2 >= desc.size) return false
                val dataLen = desc[i + 1].toInt() and 0xFF
                i += 3 + dataLen
                continue
            }
            val sizeCode = prefix and 0x03
            val dataLen = if (sizeCode == 3) 4 else sizeCode
            if (i + 1 + dataLen > desc.size) return false

            when (prefix) {
                0xA1 -> depth++
                0xC0 -> {
                    depth--
                    if (depth < 0) return false
                }
                0x85 -> {
                    if (dataLen == 1) {
                        val id = desc[i + 1].toInt() and 0xFF
                        if (id in 1..15) seenReportIds = seenReportIds or (1 shl id)
                    }
                }
            }
            i += 1 + dataLen
        }
        val expectedMask = (1 shl REPORT_ID_MOUSE) or
            (1 shl REPORT_ID_KEYBOARD) or
            (1 shl REPORT_ID_CONSUMER) or
            (1 shl REPORT_ID_GAMEPAD)
        return depth == 0 && (seenReportIds and expectedMask) == expectedMask
    }

    /** Zero-GC pack for Report ID 1 (Mouse, 4 bytes). */
    fun packMouseReport(dst: ByteArray, buttons: Int, dx: Int, dy: Int, wheel: Int) {
        dst[0] = (buttons and 0x1F).toByte()
        dst[1] = dx.coerceIn(-127, 127).toByte()
        dst[2] = dy.coerceIn(-127, 127).toByte()
        dst[3] = wheel.coerceIn(-127, 127).toByte()
    }

    /** Zero-GC pack for Report ID 2 (Keyboard, 8 bytes). */
    fun packKeyboardReport(dst: ByteArray, modifiers: Int, keycodes: IntArray, keyCount: Int) {
        dst[0] = (modifiers and 0xFF).toByte()
        dst[1] = 0
        val n = minOf(keyCount, 6)
        for (i in 0 until 6) {
            dst[2 + i] = if (i < n) (keycodes[i] and 0xFF).toByte() else 0
        }
    }

    /** Zero-GC pack for Report ID 3 (Consumer Media Control, 2 bytes). */
    fun packConsumerReport(dst: ByteArray, mediaBitmask: Int) {
        dst[0] = (mediaBitmask and 0x7F).toByte()
        dst[1] = 0
    }

    /**
     * Zero-GC pack for Report ID 4 (Standard HID Gamepad, 9 bytes):
     *  - `buttonsBitmask`: SFR 16-bit controller mask (`Protocol.BTN_*`)
     *  - `lx, ly, rx, ry`: signed 16-bit (`-32768..+32767`, XInput +Y up -> HID -Y up)
     *  - `l2, r2`: unsigned 8-bit (`0..255` -> signed `-127..+127`)
     */
    fun packGamepadReport(
        dst: ByteArray,
        buttonsBitmask: Int,
        lx: Short,
        ly: Short,
        rx: Short,
        ry: Short,
        l2: Int,
        r2: Int
    ) {
        // Digital buttons excluding D-Pad bits (encoded cleanly in Hat Switch)
        val hat = encodeHatSwitch(buttonsBitmask)
        val btnLo = buttonsBitmask and 0xFF
        val btnHi = (buttonsBitmask ushr 8) and 0xFF
        dst[0] = btnLo.toByte()
        dst[1] = btnHi.toByte()
        dst[2] = (hat and 0x0F).toByte()
        dst[3] = scaleAxisS16ToS8(lx.toInt())
        // HID Gamepad Y axis: top = -127, bottom = +127 (invert from XInput +Y up!)
        dst[4] = scaleAxisS16ToS8(-ly.toInt())
        dst[5] = scaleAxisS16ToS8(rx.toInt())
        dst[6] = scaleAxisS16ToS8(-ry.toInt())
        dst[7] = (((l2.coerceIn(0, 255) * 254) / 255) - 127).coerceIn(-127, 127).toByte()
        dst[8] = (((r2.coerceIn(0, 255) * 254) / 255) - 127).coerceIn(-127, 127).toByte()
    }

    fun packZeroMouseReport(dst: ByteArray) {
        dst[0] = 0; dst[1] = 0; dst[2] = 0; dst[3] = 0
    }

    fun packZeroKeyboardReport(dst: ByteArray) {
        for (i in 0 until SIZE_KEYBOARD_REPORT) dst[i] = 0
    }

    fun packZeroConsumerReport(dst: ByteArray) {
        dst[0] = 0; dst[1] = 0
    }

    fun packZeroGamepadReport(dst: ByteArray) {
        dst[0] = 0; dst[1] = 0
        dst[2] = 8 // Hat Neutral (null state)
        dst[3] = 0; dst[4] = 0; dst[5] = 0; dst[6] = 0
        dst[7] = (-127).toByte() // L2 released
        dst[8] = (-127).toByte() // R2 released
    }

    /** Maps SFR D-Pad bits to standard HID 8-way Hat Switch (`0=N .. 7=NW`, `8=Neutral`). */
    fun encodeHatSwitch(buttonsBitmask: Int): Int {
        val up = (buttonsBitmask and Protocol.BTN_DPAD_UP) != 0
        val down = (buttonsBitmask and Protocol.BTN_DPAD_DOWN) != 0
        val left = (buttonsBitmask and Protocol.BTN_DPAD_LEFT) != 0
        val right = (buttonsBitmask and Protocol.BTN_DPAD_RIGHT) != 0
        return when {
            up && right -> 1
            right && down -> 3
            down && left -> 5
            left && up -> 7
            up -> 0
            right -> 2
            down -> 4
            left -> 6
            else -> 8
        }
    }

    private fun scaleAxisS16ToS8(v: Int): Byte {
        val clamped = v.coerceIn(-32767, 32767)
        return ((clamped * 127) / 32767).coerceIn(-127, 127).toByte()
    }

    /** Maps Win32 `VK_*` virtual key code (used by SFR Keyboard Mode) to USB HID Usage Page `0x07`. */
    fun winVkToHidUsage(vk: Int): Int = when (vk) {
        in 0x41..0x5A -> 0x04 + (vk - 0x41) // 'A'..'Z' -> 0x04..0x1D
        in 0x31..0x39 -> 0x1E + (vk - 0x31) // '1'..'9' -> 0x1E..0x26
        0x30 -> 0x27                        // '0'
        0x0D -> 0x28                        // VK_RETURN -> Enter
        0x1B -> 0x29                        // VK_ESCAPE -> Escape
        0x08 -> 0x2A                        // VK_BACK -> Backspace
        0x09 -> 0x2B                        // VK_TAB -> Tab
        0x20 -> 0x2C                        // VK_SPACE -> Space
        0xBD -> 0x2D                        // VK_OEM_MINUS
        0xBB -> 0x2E                        // VK_OEM_PLUS
        0xDB -> 0x2F                        // VK_OEM_4 '['
        0xDD -> 0x30                        // VK_OEM_6 ']'
        0xDC -> 0x31                        // VK_OEM_5 '\'
        0xBA -> 0x33                        // VK_OEM_1 ';'
        0xDE -> 0x34                        // VK_OEM_7 '''
        0xC0 -> 0x35                        // VK_OEM_3 '`'
        0xBC -> 0x36                        // VK_OEM_COMMA ','
        0xBE -> 0x37                        // VK_OEM_PERIOD '.'
        0xBF -> 0x38                        // VK_OEM_2 '/'
        0x14 -> 0x39                        // VK_CAPITAL CapsLock
        in 0x70..0x7B -> 0x3A + (vk - 0x70) // F1..F12 -> 0x3A..0x45
        0x2C -> 0x46                        // VK_SNAPSHOT PrintScreen
        0x91 -> 0x47                        // VK_SCROLL
        0x13 -> 0x48                        // VK_PAUSE
        0x2D -> 0x49                        // VK_INSERT
        0x24 -> 0x4A                        // VK_HOME
        0x21 -> 0x4B                        // VK_PRIOR PageUp
        0x2E -> 0x4C                        // VK_DELETE
        0x23 -> 0x4D                        // VK_END
        0x22 -> 0x4E                        // VK_NEXT PageDown
        0x27 -> 0x4F                        // VK_RIGHT
        0x25 -> 0x50                        // VK_LEFT
        0x28 -> 0x51                        // VK_DOWN
        0x26 -> 0x52                        // VK_UP
        else -> 0
    }

    /** Maps a printable ASCII character to `(hidUsage, needsShift)` for BT HID IME typing. */
    fun asciiToHidKey(ch: Char): Pair<Int, Boolean>? = when (ch) {
        in 'a'..'z' -> (0x04 + (ch - 'a')) to false
        in 'A'..'Z' -> (0x04 + (ch - 'A')) to true
        in '1'..'9' -> (0x1E + (ch - '1')) to false
        '0' -> 0x27 to false
        '\n', '\r' -> 0x28 to false
        '\t' -> 0x2B to false
        ' ' -> 0x2C to false
        '-' -> 0x2D to false
        '_' -> 0x2D to true
        '=' -> 0x2E to false
        '+' -> 0x2E to true
        '[' -> 0x2F to false
        '{' -> 0x2F to true
        ']' -> 0x30 to false
        '}' -> 0x30 to true
        '\\' -> 0x31 to false
        '|' -> 0x31 to true
        ';' -> 0x33 to false
        ':' -> 0x33 to true
        '\'' -> 0x34 to false
        '"' -> 0x34 to true
        '`' -> 0x35 to false
        '~' -> 0x35 to true
        ',' -> 0x36 to false
        '<' -> 0x36 to true
        '.' -> 0x37 to false
        '>' -> 0x37 to true
        '/' -> 0x38 to false
        '?' -> 0x38 to true
        '!' -> 0x1E to true
        '@' -> 0x1F to true
        '#' -> 0x20 to true
        '$' -> 0x21 to true
        '%' -> 0x22 to true
        '^' -> 0x23 to true
        '&' -> 0x24 to true
        '*' -> 0x25 to true
        '(' -> 0x26 to true
        ')' -> 0x27 to true
        else -> null
    }
}
