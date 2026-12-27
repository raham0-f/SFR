package com.apexpad.client.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ApexPad v2 Ultra-Low-Latency Binary Wire Protocol (Little-Endian, Packed).
 * Exact byte-for-byte mirror of windows-server/src/protocol.h.
 *
 * All encode/decode helpers operate on caller-owned direct ByteBuffers and
 * reusable mutable state objects so the hot input/network loops perform
 * ZERO heap allocations per packet.
 */
object Protocol {
    const val DEFAULT_SERVER_PORT: Int = 27015
    const val PROTOCOL_VERSION: Byte = 2
    const val PROTOCOL_MAJOR: Int = 2
    const val PROTOCOL_MINOR: Int = 8
    const val MAX_PLAYER_SLOTS: Int = 4

    // Packet type discriminators
    const val PACKET_TYPE_CONTROLLER: Byte = 0x01
    const val PACKET_TYPE_MOUSE: Byte = 0x02
    const val PACKET_TYPE_HAPTIC: Byte = 0x03
    const val PACKET_TYPE_HEARTBEAT: Byte = 0x04
    const val PACKET_TYPE_KEYBOARD: Byte = 0x05
    const val PACKET_TYPE_KEYBOARD_ACK: Byte = 0x06
    const val PACKET_TYPE_CLIPBOARD: Byte = 0x07
    const val PACKET_TYPE_REMOTE_ACTION: Byte = 0x08
    const val PACKET_TYPE_CLIPBOARD_ACK: Byte = 0x09
    const val PACKET_TYPE_ACTION_MACRO: Byte = 0x0A
    const val PACKET_TYPE_SYS_TELEMETRY: Byte = 0x0B
    const val PACKET_TYPE_PROFILE_HINT: Byte = 0x0C
    const val PACKET_TYPE_MACRO_ACK: Byte = 0x0D
    const val PACKET_TYPE_SYS_SPECS: Byte = 0x0E
    const val PACKET_TYPE_PAIRING: Byte = 0x0F
    const val PACKET_TYPE_RACING_TEL: Byte = 0x10
    const val PACKET_TYPE_CONFIG_SYNC: Byte = 0x11
    const val PACKET_TYPE_CONFIG_SYNC_ACK: Byte = 0x12
    const val PACKET_TYPE_AUDIO_CONTROL: Byte = 0x13
    const val PACKET_TYPE_AUDIO_FRAME: Byte = 0x14
    const val PACKET_TYPE_AUDIO_CLOCK: Byte = 0x15
    const val PACKET_TYPE_CAPABILITY: Byte = 0x16
    const val PACKET_TYPE_SYSTEM_STATE: Byte = 0x17
    const val PACKET_TYPE_MIRROR_CTRL: Byte = 0x18
    const val PACKET_TYPE_MIRROR_FRAME: Byte = 0x19
    const val PACKET_TYPE_POWER_CTRL: Byte = 0x1A
    const val PACKET_TYPE_CONNECTED_ROSTER: Byte = 0x1B
    const val PACKET_TYPE_AUTHORITY_GAME: Byte = 0x1C
    const val PACKET_TYPE_AUDIO_PROCESS: Byte = 0x1D
    const val PACKET_TYPE_AUTH_ENVELOPE: Byte = 0xAA.toByte()
    const val PACKET_TYPE_DISCOVERY_REQ: Byte = 0xF0.toByte()
    const val PACKET_TYPE_DISCOVERY_RSP: Byte = 0xF1.toByte()

    // Exact wire sizes (must match C++ static_asserts)
    const val SIZE_CONTROLLER_PACKET: Int = 32
    const val SIZE_MOUSE_PACKET: Int = 16
    const val SIZE_HAPTIC_PACKET: Int = 8
    const val SIZE_HEARTBEAT_PACKET: Int = 16
    const val SIZE_KEYBOARD_PACKET: Int = 16
    const val SIZE_KEYBOARD_ACK_PACKET: Int = 8
    const val SIZE_CLIPBOARD_HEADER: Int = 12
    const val SIZE_REMOTE_ACTION_PACKET: Int = 12
    const val SIZE_CLIPBOARD_ACK_PACKET: Int = 8
    const val SIZE_ACTION_MACRO_HEADER: Int = 12
    const val SIZE_SYS_TELEMETRY_PACKET: Int = 48
    const val SIZE_PROFILE_HINT_PACKET: Int = 40
    const val SIZE_MACRO_ACK_PACKET: Int = 8
    const val SIZE_SYS_SPECS_PACKET: Int = 256
    const val SIZE_PAIRING_PACKET: Int = 96
    const val SIZE_RACING_TEL_PACKET: Int = 24
    const val SIZE_CONFIG_SYNC_HEADER: Int = 12
    const val SIZE_CONFIG_SYNC_ACK_PACKET: Int = 8
    const val SIZE_AUDIO_CONTROL_PACKET: Int = 48
    const val SIZE_AUDIO_FRAME_HEADER: Int = 16
    const val SIZE_AUDIO_CLOCK_PACKET: Int = 32
    const val SIZE_CAPABILITY_PACKET: Int = 64
    const val SIZE_SYSTEM_STATE_PACKET: Int = 128
    const val SIZE_MIRROR_CTRL_PACKET: Int = 48
    const val SIZE_MIRROR_FRAME_HEADER: Int = 20
    const val SIZE_POWER_CTRL_PACKET: Int = 32
    const val SIZE_ROSTER_ENTRY: Int = 40
    const val SIZE_CONNECTED_ROSTER_PACKET: Int = 216
    const val SIZE_AUTHORITY_GAME_PACKET: Int = 64
    const val SIZE_AUDIO_PROCESS_ENTRY: Int = 40
    const val SIZE_AUDIO_PROCESS_PACKET: Int = 504
    const val MAX_AUDIO_PROCESS_ENTRIES: Int = 12
    const val SIZE_AUTH_ENVELOPE_HEADER: Int = 8

    // Per-App Windows Audio Capture (0x1D — v2.9)
    const val AUDIO_PROC_CMD_LIST_APPS: Byte = 0
    const val AUDIO_PROC_CMD_APPS_SNAPSHOT: Byte = 1
    const val AUDIO_PROC_CMD_SELECT_APP: Byte = 2
    const val AUDIO_PROC_CMD_FALLBACK_NOTICE: Byte = 3

    const val AUDIO_PROC_FLAG_LOOPBACK_SUPPORTED: Int = 1 shl 0
    const val AUDIO_PROC_FLAG_ACTIVE_FALLBACK: Int = 1 shl 1
    const val AUDIO_PROC_FLAG_REJECTED_NOT_AUTH: Int = 1 shl 2

    const val AUDIO_PROC_ENTRY_ACTIVE: Int = 1 shl 0
    const val AUDIO_PROC_ENTRY_MUTED: Int = 1 shl 1
    const val AUDIO_PROC_ENTRY_SELECTED: Int = 1 shl 2
    const val SIZE_AUTH_TAG_BYTES: Int = 8
    const val AUTH_MAX_INNER_BYTES: Int = 1152
    const val SIZE_DISCOVERY_REQ_PACKET: Int = 8
    const val SIZE_DISCOVERY_RSP_PACKET: Int = 48

    // Audio Broadcast v2.6 commands, states, limits & flags (0x13, 0x14, 0x15)
    const val AUDIO_DEFAULT_SAMPLE_RATE_HZ: Int = 48000
    const val AUDIO_DEFAULT_FRAME_SAMPLES: Int = 480
    const val AUDIO_MAX_FRAME_PAYLOAD: Int = 1024
    const val AUDIO_MIN_SYNC_OFFSET_MS: Int = -150
    const val AUDIO_MAX_SYNC_OFFSET_MS: Int = 150
    const val AUDIO_DEVICE_ID_PC: Int = 0
    const val AUDIO_DEVICE_ID_ALL: Int = 0xFF

    const val AUDIO_CMD_INVITE_RECEIVER: Byte = 0
    const val AUDIO_CMD_ACCEPT_RECEIVER: Byte = 1
    const val AUDIO_CMD_DECLINE_RECEIVER: Byte = 2
    const val AUDIO_CMD_REQUEST_SOURCE: Byte = 3
    const val AUDIO_CMD_ACCEPT_SOURCE: Byte = 4
    const val AUDIO_CMD_DECLINE_SOURCE: Byte = 5
    const val AUDIO_CMD_STOP_BROADCAST: Byte = 6
    const val AUDIO_CMD_SET_RECEIVER_CONFIG: Byte = 7
    const val AUDIO_CMD_SOURCE_STATUS_UPDATE: Byte = 8
    const val AUDIO_CMD_HOST_ROOM_ANNOUNCE: Byte = 9
    const val AUDIO_CMD_PARTICIPANT_LEFT_NOTIFY: Byte = 10
    const val AUDIO_CMD_PTT_ACTIVE: Byte = 11

    const val AUDIO_STATE_IDLE: Byte = 0
    const val AUDIO_STATE_INVITED: Byte = 1
    const val AUDIO_STATE_ACCEPTED: Byte = 2
    const val AUDIO_STATE_DECLINED: Byte = 3
    const val AUDIO_STATE_SOURCE_PENDING: Byte = 4
    const val AUDIO_STATE_SOURCE_ACTIVE: Byte = 5

    const val AUDIO_FLAG_ENABLED: Int = 1 shl 0
    const val AUDIO_FLAG_MUTE_LOCAL_SOURCE: Int = 1 shl 1
    const val AUDIO_FLAG_STANDALONE_HOTSPOT_HOST: Int = 1 shl 2
    const val AUDIO_FLAG_ULTRA_LOW_LATENCY_HP: Int = 1 shl 3
    const val AUDIO_FLAG_DRM_SILENT_DETECTED: Int = 1 shl 4
    const val AUDIO_FLAG_STEREO: Int = 1 shl 5
    const val AUDIO_FLAG_BUFFER_BALANCED_40MS: Int = 1 shl 6

    const val AUDIO_CODEC_IMA_ADPCM: Int = 1 shl 0
    const val AUDIO_CODEC_STEREO: Int = 1 shl 1
    const val AUDIO_CODEC_SILENCE_FRAME: Int = 1 shl 2
    const val AUDIO_CODEC_PTT_VOICE_FRAME: Int = 1 shl 3

    // SFR v2.7 Capability Handshake (0x16) bitmask & platform
    const val CAP_AUDIO_BROADCAST: Long = 1L shl 0
    const val CAP_PTT_INTERCOM: Long = 1L shl 1
    const val CAP_WINDOW_MIRROR: Long = 1L shl 2
    const val CAP_TWO_WAY_DECK: Long = 1L shl 3
    const val CAP_RACING_TELEMETRY: Long = 1L shl 4
    const val CAP_SIPHASH_AUTH: Long = 1L shl 5
    const val CAP_SLEEP_WOL: Long = 1L shl 6
    const val CAP_SYSTEM_MONITOR: Long = 1L shl 7
    const val CAP_AUTHORITY_MINIGAMES: Long = 1L shl 8
    const val CAP_LOCAL_ONLY_HOTSPOT: Long = 1L shl 9
    const val SFR_V27_ALL_CAPABILITIES: Long =
        CAP_AUDIO_BROADCAST or CAP_PTT_INTERCOM or CAP_WINDOW_MIRROR or CAP_TWO_WAY_DECK or
            CAP_RACING_TELEMETRY or CAP_SIPHASH_AUTH or CAP_SLEEP_WOL or CAP_SYSTEM_MONITOR
    const val SFR_V28_ALL_CAPABILITIES: Long =
        SFR_V27_ALL_CAPABILITIES or CAP_AUTHORITY_MINIGAMES or CAP_LOCAL_ONLY_HOTSPOT
    const val PLATFORM_WINDOWS: Int = 0
    const val PLATFORM_ANDROID: Int = 1

    // SystemStatePacket (0x17) constants & flags
    const val SYS_STATE_UNAVAILABLE: Int = 255
    const val POWER_PLAN_UNKNOWN: Int = 0
    const val POWER_PLAN_BALANCED: Int = 1
    const val POWER_PLAN_HIGH_PERF: Int = 2
    const val POWER_PLAN_POWER_SAVER: Int = 3
    const val SYS_STATE_FLAG_SLEEP_WARN_60S: Int = 1 shl 0
    const val SYS_STATE_FLAG_SMTC_AVAIL: Int = 1 shl 1
    const val SYS_STATE_FLAG_SHUTDOWN_MODE: Int = 1 shl 2
    const val SYS_STATE_FLAG_ACTION_FAILED: Int = 1 shl 3
    const val SYS_STATE_FLAG_UIPI_BLOCKED: Int = 1 shl 4

    // WindowMirrorControl (0x18) & Frame (0x19)
    const val MIRROR_CMD_LIST_WINDOWS: Byte = 0
    const val MIRROR_CMD_WINDOW_ENTRY: Byte = 1
    const val MIRROR_CMD_START_MIRROR: Byte = 2
    const val MIRROR_CMD_STOP_MIRROR: Byte = 3
    const val MIRROR_CMD_REQUEST_KEYFRAME: Byte = 4
    const val MIRROR_CMD_TOUCH_EVENT: Byte = 5
    const val MIRROR_CMD_STATUS: Byte = 6

    const val MIRROR_TOUCH_DOWN: Int = 0
    const val MIRROR_TOUCH_MOVE: Int = 1
    const val MIRROR_TOUCH_UP: Int = 2
    const val MIRROR_TOUCH_SCROLL: Int = 3
    const val MIRROR_TOUCH_RIGHT_CLICK: Int = 4

    const val MIRROR_MAX_CHUNK_PAYLOAD: Int = 1400
    const val MIRROR_FRAME_FLAG_IDR: Int = 1 shl 0
    const val MIRROR_FRAME_FLAG_SPS_PPS: Int = 1 shl 1
    const val MIRROR_FRAME_FLAG_JPEG: Int = 1 shl 2

    // PowerControlPacket (0x1A)
    const val POWER_CMD_SET_SLEEP_TIMER: Byte = 0
    const val POWER_CMD_CANCEL_SLEEP_TIMER: Byte = 1
    const val POWER_CMD_SLEEP_NOW: Byte = 2
    const val POWER_CMD_QUERY_STATE: Byte = 3
    const val POWER_CMD_ACK_STATE: Byte = 4
    const val POWER_MODE_SLEEP: Int = 0
    const val POWER_MODE_SHUTDOWN: Int = 1
    const val POWER_FLAG_TIMER_ACTIVE: Int = 1 shl 0
    const val POWER_FLAG_WARNING_60S: Int = 1 shl 1
    const val POWER_FLAG_FAILED: Int = 1 shl 2

    // SFR v2.8 ConnectedRosterPacket (0x1B, 216 B) & AuthorityMiniGamePacket (0x1C, 64 B)
    const val MAX_ROSTER_ENTRIES: Int = 5
    const val ROSTER_DEVICE_WINDOWS_PC: Int = 0
    const val ROSTER_DEVICE_ANDROID_PHONE: Int = 1

    const val ROSTER_TRANSPORT_LOCAL: Int = 0
    const val ROSTER_TRANSPORT_USB: Int = 1
    const val ROSTER_TRANSPORT_WIFI: Int = 2
    const val ROSTER_TRANSPORT_HOTSPOT_LOCAL: Int = 3
    const val ROSTER_TRANSPORT_HOTSPOT_SHARED: Int = 4

    const val ROSTER_FLAG_CONNECTED: Int = 1 shl 0
    const val ROSTER_FLAG_IS_AUTHORITY: Int = 1 shl 1
    const val ROSTER_FLAG_IS_NETWORK_HOST: Int = 1 shl 2
    const val ROSTER_FLAG_AUDIO_ACCEPTED: Int = 1 shl 3
    const val ROSTER_FLAG_IS_AUDIO_SOURCE: Int = 1 shl 4

    const val ROOM_MODE_LOCAL_ONLY: Int = 1 shl 0
    const val ROOM_MODE_SHARED_HOTSPOT: Int = 1 shl 1
    const val ROOM_MODE_PC_HUB: Int = 1 shl 2

    const val AUTH_CMD_DISCONNECT_PEER: Byte = 0
    const val AUTH_CMD_TRANSFER_DIRECT: Byte = 1
    const val AUTH_CMD_INVITE_GAME: Byte = 2
    const val AUTH_CMD_SUBMIT_MOVE: Byte = 3
    const val AUTH_CMD_ROUND_RESULT: Byte = 4
    const val AUTH_CMD_AUTHORITY_COMMIT: Byte = 5
    const val AUTH_CMD_ACTION_REJECTED: Byte = 6
    const val AUTH_CMD_ACCEPT_GAME: Byte = 7
    const val AUTH_CMD_DECLINE_GAME: Byte = 8
    const val AUTH_CMD_GAME_CANCELLED: Byte = 9
    const val AUTH_CMD_GAME_TIMEOUT: Byte = 10

    const val AUTH_GAME_NONE: Int = 0
    const val AUTH_GAME_DICE: Int = 1
    const val AUTH_GAME_RPS: Int = 2

    const val RPS_MOVE_NONE: Int = 0
    const val RPS_MOVE_ROCK: Int = 1
    const val RPS_MOVE_PAPER: Int = 2
    const val RPS_MOVE_SCISSORS: Int = 3

    const val AUTH_FLAG_IS_TIE: Int = 1 shl 0
    const val AUTH_FLAG_AUTO_REMATCH: Int = 1 shl 1
    const val AUTH_FLAG_REJECTED_NOT_AUTHORITY: Int = 1 shl 2
    const val AUTH_FLAG_PEER_DISCONNECTED: Int = 1 shl 3
    const val AUTH_FLAG_AWAITING_CONSENT: Int = 1 shl 4
    const val AUTH_FLAG_CONSENT_DECLINED: Int = 1 shl 5
    const val AUTH_FLAG_CONSENT_TIMEOUT: Int = 1 shl 6

    // PairingHandshakePacket (0x0F) stages & flags (v2.5 Part 1)
    const val PAIR_STAGE_REQUEST: Byte = 0
    const val PAIR_STAGE_CHALLENGE: Byte = 1
    const val PAIR_STAGE_APPROVED: Byte = 2
    const val PAIR_STAGE_REJECTED: Byte = 3
    const val PAIR_STAGE_UNPAIR: Byte = 4
    const val PAIR_FLAG_VIA_QR_PREAUTH: Int = 1 shl 0
    const val PAIR_FLAG_REQUIRE_AUTH: Int = 1 shl 1
    const val PAIR_FLAG_REAUTH_PROOF: Int = 1 shl 2

    // RacingTelemetryPacket (0x10) flags (v2.5 Part 2)
    const val RACING_FLAG_TELEMETRY_ACTIVE: Int = 1 shl 0
    const val RACING_FLAG_DRS_ACTIVE: Int = 1 shl 1
    const val RACING_FLAG_DRS_AVAILABLE: Int = 1 shl 2
    const val RACING_FLAG_SHIFT_POINT: Int = 1 shl 3
    const val RACING_FLAG_PIT_LIMITER: Int = 1 shl 4

    // ConfigSyncChunkHeader (0x11) limits & flags (v2.5 Part 4)
    const val CONFIG_SYNC_MAX_CHUNK_PAYLOAD: Int = 1024
    const val CONFIG_SYNC_MAX_TOTAL_BYTES: Int = 65536
    const val CONFIG_SYNC_MAX_CHUNKS: Int = 64
    const val CONFIG_SYNC_FLAG_PC_TO_PHONE: Int = 1 shl 0
    const val CONFIG_SYNC_FLAG_PHONE_TO_PC: Int = 1 shl 1
    const val CONFIG_SYNC_FLAG_STREAM_DECK: Int = 1 shl 2
    const val CONFIG_SYNC_FLAG_FULL_BUNDLE: Int = 1 shl 3

    // Clipboard chunking limits & flags (0x07)
    const val CLIPBOARD_MAX_CHUNK_PAYLOAD: Int = 1024
    const val CLIPBOARD_MAX_TOTAL_BYTES: Int = 65536
    const val CLIPBOARD_MAX_CHUNKS: Int = 64
    const val CLIPBOARD_FLAG_PC_TO_PHONE: Int = 1 shl 0
    const val CLIPBOARD_FLAG_PHONE_TO_PC: Int = 1 shl 1
    const val CLIPBOARD_FLAG_AUTO_SYNC: Int = 1 shl 2

    // Media / Presentation Remote action IDs (0x08)
    const val REMOTE_QUERY_MIC_STATE: Byte = 0
    const val REMOTE_VOL_UP: Byte = 1
    const val REMOTE_VOL_DOWN: Byte = 2
    const val REMOTE_VOL_MUTE: Byte = 3
    const val REMOTE_MEDIA_PLAY_PAUSE: Byte = 4
    const val REMOTE_MEDIA_NEXT: Byte = 5
    const val REMOTE_MEDIA_PREV: Byte = 6
    const val REMOTE_MEDIA_STOP: Byte = 7
    const val REMOTE_MIC_MUTE_TOGGLE: Byte = 8
    const val REMOTE_SLIDE_NEXT: Byte = 9
    const val REMOTE_SLIDE_PREV: Byte = 10
    const val REMOTE_SLIDE_START: Byte = 11
    const val REMOTE_SLIDE_START_CURRENT: Byte = 12
    const val REMOTE_SLIDE_EXIT: Byte = 13
    const val REMOTE_SLIDE_BLACK_SCREEN: Byte = 14
    const val REMOTE_SCREENSHOT_CLIP: Byte = 15
    const val REMOTE_LOCK_PC: Byte = 16
    const val REMOTE_TOGGLE_DESKTOP: Byte = 17

    const val REMOTE_STATE_MIC_MUTED: Int = 1 shl 0
    const val REMOTE_STATE_MIC_VALID: Int = 1 shl 1
    const val REMOTE_STATE_ACTION_FAILED: Int = 1 shl 2
    const val REMOTE_STATE_UIPI_BLOCKED: Int = 1 shl 3
    const val REMOTE_STATE_SPEAKER_MUTED: Int = 1 shl 4
    const val REMOTE_STATE_SPEAKER_VALID: Int = 1 shl 5

    // SystemTelemetryPacket (0x0B) flags & sentinels
    const val TELEMETRY_TEMP_UNAVAILABLE: Int = 255
    const val TELEMETRY_FPS_UNAVAILABLE: Int = 0xFFFF
    const val TELEMETRY_BYTE_UNAVAILABLE: Int = 255
    const val TELEMETRY_FLAG_GPU_NVIDIA: Int = 1 shl 0
    const val TELEMETRY_FLAG_CPU_TEMP_OK: Int = 1 shl 1
    const val TELEMETRY_FLAG_GPU_TEMP_OK: Int = 1 shl 2
    const val TELEMETRY_FLAG_SUBSCRIBED: Int = 1 shl 3
    const val TELEMETRY_EXTRA_FPS_VALID: Int = 1 shl 0
    const val TELEMETRY_EXTRA_FPS_RTSS: Int = 1 shl 1
    const val TELEMETRY_EXTRA_FPS_ETW: Int = 1 shl 2
    const val TELEMETRY_EXTRA_FPS_NEEDS_ADMIN_OR_RTSS: Int = 1 shl 3
    const val TELEMETRY_EXTRA_FPS_RACING: Int = 1 shl 4

    // ActiveProfileHintPacket (0x0C) target_mode & flags
    const val HINT_MODE_NO_CHANGE: Int = 0
    const val HINT_MODE_CONTROLLER: Int = 1
    const val HINT_MODE_RACING: Int = 2
    const val HINT_MODE_TRACKPAD: Int = 3
    const val HINT_MODE_KEYBOARD: Int = 4
    const val HINT_MODE_MONITOR: Int = 5
    const val HINT_MODE_STREAM_DECK: Int = 6
    const val PROFILE_HINT_FLAG_AUTO_SWITCH: Int = 1 shl 0

    // ActionMacroHeader (0x0A) action types, limits & ACK flags (0x0D)
    const val MACRO_ACTION_LAUNCH_APP_OR_URL: Byte = 1
    const val MACRO_ACTION_TIMED_KEY_SEQUENCE: Byte = 2
    const val MACRO_ACTION_TYPE_TEXT_SNIPPET: Byte = 3
    const val MACRO_ACTION_MEDIA_SYSTEM_ACTION: Byte = 4
    const val MACRO_MAX_PAYLOAD_BYTES: Int = 512
    const val MACRO_ACK_FLAG_ACCEPTED: Int = 1 shl 0
    const val MACRO_ACK_FLAG_BLOCKED: Int = 1 shl 1

    // Discovery magic: "APXP"
    const val MAGIC_0: Byte = 'A'.code.toByte()
    const val MAGIC_1: Byte = 'P'.code.toByte()
    const val MAGIC_2: Byte = 'X'.code.toByte()
    const val MAGIC_3: Byte = 'P'.code.toByte()

    // IMU fixed-point scaling constants (matching protocol.h)
    const val GYRO_SCALE_LSB_PER_DPS: Float = 16.0f
    const val ACCEL_SCALE_LSB_PER_G: Float = 4096.0f

    // 16-bit controller digital button bitmask
    const val BTN_CROSS: Int     = 1 shl 0   // Cross / A
    const val BTN_CIRCLE: Int    = 1 shl 1   // Circle / B
    const val BTN_SQUARE: Int    = 1 shl 2   // Square / X
    const val BTN_TRIANGLE: Int  = 1 shl 3   // Triangle / Y
    const val BTN_DPAD_UP: Int   = 1 shl 4
    const val BTN_DPAD_DOWN: Int = 1 shl 5
    const val BTN_DPAD_LEFT: Int = 1 shl 6
    const val BTN_DPAD_RIGHT: Int= 1 shl 7
    const val BTN_L1: Int        = 1 shl 8   // L1 / LB
    const val BTN_R1: Int        = 1 shl 9   // R1 / RB
    const val BTN_L3: Int        = 1 shl 10  // Left Stick Click
    const val BTN_R3: Int        = 1 shl 11  // Right Stick Click
    const val BTN_CREATE: Int    = 1 shl 12  // Create / Share / Back
    const val BTN_OPTIONS: Int   = 1 shl 13  // Options / Start
    const val BTN_PS: Int        = 1 shl 14  // PS / Guide
    const val BTN_TOUCHPAD: Int  = 1 shl 15  // DualSense Touchpad Click

    // Mouse button bitmask
    const val MOUSE_BTN_LEFT: Int   = 1 shl 0
    const val MOUSE_BTN_RIGHT: Int  = 1 shl 1
    const val MOUSE_BTN_MIDDLE: Int = 1 shl 2

    // Requested / active emulation mode values for HeartbeatPacket
    const val EMU_MODE_KEEP: Byte    = 0
    const val EMU_MODE_DS4: Byte     = 1
    const val EMU_MODE_XBOX360: Byte = 2

    // HapticFeedbackPacket.flags bitmask
    const val HAPTIC_FLAG_MODE_XBOX360: Int = 1 shl 0

    // HeartbeatPacket battery_info & transport_flags bitfields
    const val BATTERY_PERCENT_MASK: Int = 0x7F
    const val BATTERY_CHARGING_BIT: Int = 0x80
    const val BATTERY_UNKNOWN: Int = 127
    const val TRANSPORT_FLAG_USB: Int = 1 shl 0
    const val TRANSPORT_FLAG_ELEVATED: Int = 1 shl 1       // bit 1: PC Server running as Admin (UAC)
    const val TRANSPORT_FLAG_MONITOR_SUB: Int = 1 shl 2    // bit 2: Client viewing PC Monitor Mode
    const val TRANSPORT_FLAG_MONITOR_2HZ: Int = 1 shl 3    // bit 3: Request 2 Hz monitor rate
    const val TRANSPORT_FLAG_RACING_SUB: Int = 1 shl 4     // bit 4: Client in F1 Mode requesting Racing Telemetry
    const val TRANSPORT_FLAG_AUTH_REQUIRED: Int = 1 shl 5  // bit 5: Server enforces LAN pairing/auth
    const val TRANSPORT_FLAG_AUTHENTICATED: Int = 1 shl 6  // bit 6: Current session is authenticated

    // KeyboardEventPacket event_kind values (0x05)
    const val KEY_EVENT_DOWN: Byte = 0
    const val KEY_EVENT_UP: Byte = 1
    const val KEY_EVENT_TAP: Byte = 2
    const val KEY_EVENT_UNICODE_CHAR: Byte = 3
    const val KEY_EVENT_RELEASE_ALL: Byte = 4
    const val KEY_EVENT_REQUEST_ADMIN_ELEVATION: Byte = 5

    // KeyboardEventPacket modifiers bitmask (uint8_t)
    const val MOD_LCTRL: Int  = 1 shl 0 // 0x01
    const val MOD_LSHIFT: Int = 1 shl 1 // 0x02
    const val MOD_LALT: Int   = 1 shl 2 // 0x04
    const val MOD_LWIN: Int   = 1 shl 3 // 0x08
    const val MOD_RCTRL: Int  = 1 shl 4 // 0x10
    const val MOD_RSHIFT: Int = 1 shl 5 // 0x20
    const val MOD_RALT: Int   = 1 shl 6 // 0x40
    const val MOD_RWIN: Int   = 1 shl 7 // 0x80

    // KeyboardEventPacket flags bitmask (uint16_t)
    const val KEY_FLAG_USE_SCANCODE: Int = 1 shl 0
    const val KEY_FLAG_EXTENDED_KEY: Int = 1 shl 1
    const val KEY_FLAG_IS_REPEAT: Int    = 1 shl 2

    fun packBatteryInfo(percent: Int, charging: Boolean): Byte {
        val clamped = if (percent == BATTERY_UNKNOWN || percent < 0) BATTERY_UNKNOWN else percent.coerceIn(0, 100)
        val raw = (clamped and BATTERY_PERCENT_MASK) or (if (charging) BATTERY_CHARGING_BIT else 0)
        return raw.toByte()
    }

    fun unpackBatteryPercent(batteryInfo: Byte): Int =
        batteryInfo.toInt() and BATTERY_PERCENT_MASK

    fun unpackBatteryCharging(batteryInfo: Byte): Boolean =
        (batteryInfo.toInt() and BATTERY_CHARGING_BIT) != 0

    /** Pre-allocated reusable holder for incoming 8-byte HapticFeedbackPacket. */
    class HapticFeedback(
        var assignedSlot: Int = 0,
        var largeMotor: Int = 0,
        var smallMotor: Int = 0,
        var ledR: Int = 0,
        var ledG: Int = 0,
        var ledB: Int = 0,
        var isXbox360Mode: Boolean = true
    )

    /** Pre-allocated reusable holder for incoming 16-byte HeartbeatPacket reply. */
    class HeartbeatReply(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var activeEmulationMode: Byte = EMU_MODE_XBOX360,
        var assignedSlot: Int = 0,
        var packetLossPerMille: Int = 0,
        var echoedTimestampMs: Long = 0L,
        var clientRttMsX10: Int = 0,
        var batteryInfo: Byte = BATTERY_UNKNOWN.toByte(),
        var transportFlags: Int = 0
    )

    /** Pre-allocated reusable holder for incoming 8-byte KeyboardAckPacket (0x06). */
    class KeyboardAck(
        var clientId: Int = 0,
        var ackSeqNum: Int = 0,
        var timestampMs: Long = 0L
    )

    /** Pre-allocated reusable holder for incoming 12-byte RemoteActionPacket reply (0x08). */
    class RemoteActionReply(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var actionId: Byte = 0,
        var stateFlags: Int = 0,
        var timestampMs: Long = 0L
    )

    /** Pre-allocated reusable holder for incoming 8-byte ClipboardAckPacket (0x09). */
    class ClipboardAck(
        var clientId: Int = 0,
        var transferId: Int = 0,
        var chunkIndex: Int = 0,
        var flags: Int = 0
    )

    /** Pre-allocated reusable holder for incoming variable-length ClipboardChunkPacket (0x07). */
    class ClipboardChunk(
        var clientId: Int = 0,
        var transferId: Int = 0,
        var chunkIndex: Int = 0,
        var totalChunks: Int = 0,
        var payloadLen: Int = 0,
        var flags: Int = 0,
        val payload: ByteArray = ByteArray(CLIPBOARD_MAX_CHUNK_PAYLOAD)
    )

    /** Pre-allocated reusable holder for incoming 48-byte SystemTelemetryPacket (0x0B). */
    class SystemTelemetry(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var cpuUsagePct: Int = 0,
        var cpuTempC: Int = TELEMETRY_TEMP_UNAVAILABLE,
        var cpuClockMhz: Int = 0,
        var gpuUsagePct: Int = 0,
        var gpuTempC: Int = TELEMETRY_TEMP_UNAVAILABLE,
        var gpuClockMhz: Int = 0,
        var gpuVramUsedMb: Int = 0,
        var gpuVramTotalMb: Int = 0,
        var ramUsagePct: Int = 0,
        var diskUsagePct: Int = 0,
        var ramUsedMb: Int = 0,
        var ramTotalMb: Int = 0,
        var netDownKbps: Int = 0,
        var netUpKbps: Int = 0,
        var powerWattsX10: Int = 0,
        var uptimeSec: Long = 0L,
        var timestampMs: Long = 0L,
        var flags: Int = 0,
        var fpsX10: Int = TELEMETRY_FPS_UNAVAILABLE,
        var frametimeMsX10: Int = TELEMETRY_FPS_UNAVAILABLE,
        var cpuPowerWatts: Int = TELEMETRY_BYTE_UNAVAILABLE,
        var gpuFanPct: Int = TELEMETRY_BYTE_UNAVAILABLE,
        var extraFlags: Int = 0
    ) {
        val isGpuNvidia: Boolean get() = (flags and TELEMETRY_FLAG_GPU_NVIDIA) != 0
        val isCpuTempValid: Boolean get() = (flags and TELEMETRY_FLAG_CPU_TEMP_OK) != 0 && cpuTempC != TELEMETRY_TEMP_UNAVAILABLE
        val isGpuTempValid: Boolean get() = (flags and TELEMETRY_FLAG_GPU_TEMP_OK) != 0 && gpuTempC != TELEMETRY_TEMP_UNAVAILABLE
        val isFpsValid: Boolean get() = (extraFlags and TELEMETRY_EXTRA_FPS_VALID) != 0 && fpsX10 != TELEMETRY_FPS_UNAVAILABLE
        val isFpsFromRtss: Boolean get() = (extraFlags and TELEMETRY_EXTRA_FPS_RTSS) != 0
        val isFpsFromEtw: Boolean get() = (extraFlags and TELEMETRY_EXTRA_FPS_ETW) != 0
        val isFpsNeedsAdminOrRtss: Boolean get() = (extraFlags and TELEMETRY_EXTRA_FPS_NEEDS_ADMIN_OR_RTSS) != 0
        val isFpsFromRacing: Boolean get() = (extraFlags and TELEMETRY_EXTRA_FPS_RACING) != 0
    }

    /** Reusable holder for incoming 256-byte SystemSpecsPacket (0x0E). */
    class SystemSpecs(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var cpuName: String = "",
        var gpuName: String = "",
        var ramSpec: String = "",
        var osName: String = "",
        var activeApp: String = "",
        var cpuCores: Int = 0,
        var cpuThreads: Int = 0
    )

    /** Pre-allocated reusable holder for incoming 40-byte ActiveProfileHintPacket (0x0C). */
    class ActiveProfileHint(
        var targetMode: Int = HINT_MODE_NO_CHANGE,
        var emulationMode: Byte = EMU_MODE_KEEP,
        var flags: Int = 0,
        var profileName: String = ""
    )

    /** Pre-allocated reusable holder for incoming 8-byte ActionMacroAckPacket (0x0D). */
    class ActionMacroAck(
        var clientId: Int = 0,
        var ackSeqNum: Int = 0,
        var statusFlags: Int = 0
    )

    /** Reusable holder for incoming 96-byte PairingHandshakePacket (0x0F). */
    class PairingHandshake(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var stage: Byte = PAIR_STAGE_REQUEST,
        var flags: Int = 0,
        val deviceId: ByteArray = ByteArray(16),
        var deviceName: String = "",
        val tokenOrKey: ByteArray = ByteArray(32),
        var verificationCode: String = ""
    )

    /** Pre-allocated reusable holder for incoming 24-byte RacingTelemetryPacket (0x10). */
    class RacingTelemetry(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var speedKmh: Int = 0,
        var gear: Int = 0,
        var revLightsPct: Int = 0,
        var rpm: Int = 0,
        var maxRpm: Int = 0,
        var kerbIntensity: Int = 0,
        var wheelLockIntensity: Int = 0,
        var flags: Int = 0,
        var timestampMs: Long = 0L
    ) {
        val isTelemetryActive: Boolean get() = (flags and RACING_FLAG_TELEMETRY_ACTIVE) != 0
        val isDrsActive: Boolean get() = (flags and RACING_FLAG_DRS_ACTIVE) != 0
        val isDrsAvailable: Boolean get() = (flags and RACING_FLAG_DRS_AVAILABLE) != 0
        val isShiftPoint: Boolean get() = (flags and RACING_FLAG_SHIFT_POINT) != 0
        val isPitLimiter: Boolean get() = (flags and RACING_FLAG_PIT_LIMITER) != 0
    }

    /** Pre-allocated reusable holder for incoming ConfigSyncChunkPacket (0x11). */
    class ConfigSyncChunk(
        var clientId: Int = 0,
        var transferId: Int = 0,
        var chunkIndex: Int = 0,
        var totalChunks: Int = 0,
        var payloadLen: Int = 0,
        var flags: Int = 0,
        val payload: ByteArray = ByteArray(CONFIG_SYNC_MAX_CHUNK_PAYLOAD)
    )

    /** Pre-allocated reusable holder for incoming 8-byte ConfigSyncAckPacket (0x12). */
    class ConfigSyncAck(
        var clientId: Int = 0,
        var transferId: Int = 0,
        var chunkIndex: Int = 0,
        var flags: Int = 0
    )

    /** Pre-allocated reusable holder for 48-byte AudioControlPacket (0x13). */
    class AudioControl(
        var senderId: Int = 0,
        var seqNum: Int = 0,
        var command: Byte = 0,
        var targetDeviceId: Int = 0,
        var volumePct: Int = 100,
        var vuLevelPct: Int = 0,
        var syncOffsetMs: Int = 0,
        var sampleRateHz: Int = AUDIO_DEFAULT_SAMPLE_RATE_HZ,
        var flags: Int = 0,
        var participantState: Byte = AUDIO_STATE_IDLE,
        var label: String = ""
    )

    /** Pre-allocated reusable holder for 16B+NB AudioFramePacket (0x14, ZERO GC!). */
    class AudioFrame(
        var sourceId: Int = 0,
        var seqNum: Int = 0,
        var codecFlags: Int = 0,
        var channels: Int = 2,
        var frameSamples: Int = AUDIO_DEFAULT_FRAME_SAMPLES,
        var hostTimestampUs: Long = 0L,
        var payloadLen: Int = 0,
        var flags: Int = 0,
        val payload: ByteArray = ByteArray(AUDIO_MAX_FRAME_PAYLOAD)
    )

    /** Pre-allocated reusable holder for 64-byte CapabilityHandshakePacket (0x16). */
    class CapabilityHandshake(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var protocolMajor: Int = PROTOCOL_MAJOR,
        var protocolMinor: Int = PROTOCOL_MINOR,
        var platformType: Int = PLATFORM_WINDOWS,
        var flags: Int = 0,
        var featureBitmask: Long = 0L,
        var appVersionStr: String = "",
        val primaryMac: ByteArray = ByteArray(6),
        var macValid: Boolean = false
    ) {
        fun macColonString(): String {
            if (!macValid) return ""
            return primaryMac.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
        }
    }

    /** Pre-allocated reusable holder for 128-byte SystemStatePacket (0x17). */
    class SystemState(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var micMuted: Int = SYS_STATE_UNAVAILABLE,
        var speakerMuted: Int = 0,
        var speakerVolumePct: Int = 100,
        var mediaPlaying: Int = 0,
        var powerPlanId: Int = SYS_STATE_UNAVAILABLE,
        var sleepTimerActive: Boolean = false,
        var sleepRemainingSec: Int = 0,
        var flags: Int = 0,
        var mediaTitle: String = "",
        var customStatus: String = ""
    )

    /** Pre-allocated reusable holder for 48-byte WindowMirrorControlPacket (0x18). */
    class MirrorControl(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var command: Byte = 0,
        var actionOrFps: Int = 0,
        var param1: Int = 0,
        var param2: Int = 0,
        var scrollDelta: Int = 0,
        var hwndHash: Long = 0L,
        var label: String = ""
    )

    /** Pre-allocated reusable holder for 20B+NB WindowMirrorFramePacket (0x19, ZERO GC!). */
    class MirrorFrameChunk(
        var flags: Int = 0,
        var payloadLen: Int = 0,
        var frameId: Long = 0L,
        var chunkIndex: Int = 0,
        var totalChunks: Int = 0,
        var width: Int = 0,
        var height: Int = 0,
        var timestampMs: Long = 0L,
        val payload: ByteArray = ByteArray(MIRROR_MAX_CHUNK_PAYLOAD)
    )

    /** Pre-allocated reusable holder for 32-byte PowerControlPacket (0x1A). */
    class PowerControl(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var command: Byte = 0,
        var mode: Int = POWER_MODE_SLEEP,
        var minutes: Int = 0,
        var remainingSec: Int = 0,
        var flags: Int = 0,
        var timestampMs: Long = 0L
    )

    /** Single entry inside ConnectedRosterPacket (0x1B, 40 B). */
    data class RosterEntry(
        var deviceId: Int = 0,
        var deviceType: Int = ROSTER_DEVICE_ANDROID_PHONE,
        var transportKind: Int = ROSTER_TRANSPORT_WIFI,
        var flags: Int = 0,
        var batteryPct: Int = BATTERY_UNKNOWN,
        var rttMsX10: Int = 0,
        var name: String = ""
    ) {
        val isConnected: Boolean get() = (flags and ROSTER_FLAG_CONNECTED) != 0
        val isAuthority: Boolean get() = (flags and ROSTER_FLAG_IS_AUTHORITY) != 0
        val isNetworkHost: Boolean get() = (flags and ROSTER_FLAG_IS_NETWORK_HOST) != 0
        val isAudioAccepted: Boolean get() = (flags and ROSTER_FLAG_AUDIO_ACCEPTED) != 0
        val isAudioSource: Boolean get() = (flags and ROSTER_FLAG_IS_AUDIO_SOURCE) != 0
    }

    /** Pre-allocated reusable holder for 216-byte ConnectedRosterPacket (0x1B). */
    class ConnectedRoster(
        var senderId: Int = 0,
        var seqNum: Int = 0,
        var networkHostId: Int = 0,
        var authorityDeviceId: Int = 0,
        var activeAudioSourceId: Int = 0xFF,
        var entryCount: Int = 0,
        var roomModeFlags: Int = ROOM_MODE_PC_HUB,
        var timestampMs: Long = 0L,
        val entries: Array<RosterEntry> = Array(MAX_ROSTER_ENTRIES) { RosterEntry() }
    )

    /** Pre-allocated reusable holder for 64-byte AuthorityMiniGamePacket (0x1C). */
    class AuthorityMiniGame(
        var senderId: Int = 0,
        var seqNum: Int = 0,
        var command: Byte = 0,
        var gameType: Int = AUTH_GAME_NONE,
        var targetDeviceId: Int = 0xFF,
        var targetMask: Int = 0,
        var roundId: Int = 0,
        var moveValue: Int = 0,
        var winnerDeviceId: Int = 0xFF,
        var flags: Int = 0,
        var newAuthorityId: Int = 0,
        val results: IntArray = IntArray(5),
        var timestampMs: Long = 0L,
        var label: String = ""
    )

    /** Pre-allocated reusable holder for 32-byte AudioClockSyncPacket (0x15). */
    class AudioClockSync(
        var clientId: Int = 0,
        var seqNum: Int = 0,
        var reservedFlags: Int = 0,
        var clientT1Us: Long = 0L,
        var hostRxT2Us: Long = 0L,
        var hostTxT3Us: Long = 0L
    )

    /** Parsed LAN discovery reply (not used on gameplay hot path). */
    data class DiscoveredServer(
        val ipAddress: String,
        val udpPort: Int,
        val tcpPort: Int,
        val tcpEnabled: Boolean,
        val activeSlots: Int,
        val defaultEmulationMode: Byte,
        val hostName: String
    )

    /** Allocate a little-endian direct ByteBuffer of the given capacity. */
    fun allocateDirectLittleEndian(capacity: Int): ByteBuffer =
        ByteBuffer.allocateDirect(capacity).order(ByteOrder.LITTLE_ENDIAN)

    /**
     * Encode ControllerStatePacket (exact 32 bytes) into `dst`.
     * Prepares `dst` with position=0, limit=32 ready for DatagramChannel.write/send.
     */
    fun encodeControllerState(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        buttonsBitmask: Int,
        lx: Short,
        ly: Short,
        rx: Short,
        ry: Short,
        l2: Int,
        r2: Int,
        gyroX: Short,
        gyroY: Short,
        gyroZ: Short,
        accelX: Short,
        accelY: Short,
        accelZ: Short,
        timestampMs: Int
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_CONTROLLER)                     // offset 0  (1 B)
        dst.put((clientId and 0xFF).toByte())               // offset 1  (1 B)
        dst.putShort((seqNum and 0xFFFF).toShort())         // offset 2  (2 B)
        dst.putShort((buttonsBitmask and 0xFFFF).toShort()) // offset 4  (2 B)
        dst.putShort(lx)                                    // offset 6  (2 B)
        dst.putShort(ly)                                    // offset 8  (2 B)
        dst.putShort(rx)                                    // offset 10 (2 B)
        dst.putShort(ry)                                    // offset 12 (2 B)
        dst.put((l2.coerceIn(0, 255)).toByte())             // offset 14 (1 B)
        dst.put((r2.coerceIn(0, 255)).toByte())             // offset 15 (1 B)
        dst.putShort(gyroX)                                 // offset 16 (2 B)
        dst.putShort(gyroY)                                 // offset 18 (2 B)
        dst.putShort(gyroZ)                                 // offset 20 (2 B)
        dst.putShort(accelX)                                // offset 22 (2 B)
        dst.putShort(accelY)                                // offset 24 (2 B)
        dst.putShort(accelZ)                                // offset 26 (2 B)
        dst.putInt(timestampMs)                             // offset 28 (4 B)
        dst.flip()                                          // limit == 32
    }

    /**
     * Encode MouseTrackpadPacket (exact 16 bytes) into `dst`.
     * Prepares `dst` with position=0, limit=16.
     */
    fun encodeMouseTrackpad(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        dx: Short,
        dy: Short,
        scrollY: Byte,
        scrollX: Byte,
        mouseButtons: Int,
        timestampMs: Int
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_MOUSE)                       // offset 0  (1 B)
        dst.put((clientId and 0xFF).toByte())            // offset 1  (1 B)
        dst.putShort((seqNum and 0xFFFF).toShort())      // offset 2  (2 B)
        dst.putShort(dx)                                 // offset 4  (2 B)
        dst.putShort(dy)                                 // offset 6  (2 B)
        dst.put(scrollY)                                 // offset 8  (1 B)
        dst.put(scrollX)                                 // offset 9  (1 B)
        dst.put((mouseButtons and 0xFF).toByte())        // offset 10 (1 B)
        dst.put(0.toByte())                              // offset 11 (1 B reserved)
        dst.putInt(timestampMs)                          // offset 12 (4 B)
        dst.flip()                                       // limit == 16
    }

    /**
     * Encode v2 HeartbeatPacket (exact 16 bytes) into `dst`.
     * Prepares `dst` with position=0, limit=16.
     */
    fun encodeHeartbeat(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        requestedEmulationMode: Byte,
        timestampMs: Int,
        clientRttMsX10: Int = 0,
        batteryInfo: Byte = BATTERY_UNKNOWN.toByte(),
        transportFlags: Int = 0
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_HEARTBEAT)                                  // offset 0  (1 B)
        dst.put((clientId and 0xFF).toByte())                           // offset 1  (1 B)
        dst.putShort((seqNum and 0xFFFF).toShort())                     // offset 2  (2 B)
        dst.put(requestedEmulationMode)                                 // offset 4  (1 B)
        dst.put(0.toByte())                                             // offset 5  (assigned_slot = 0)
        dst.putShort(0.toShort())                                       // offset 6  (packet_loss_per_mille = 0)
        dst.putInt(timestampMs)                                         // offset 8  (4 B)
        dst.putShort((clientRttMsX10.coerceIn(0, 65535)).toShort())     // offset 12 (2 B)
        dst.put(batteryInfo)                                            // offset 14 (1 B)
        dst.put((transportFlags and 0xFF).toByte())                     // offset 15 (1 B)
        dst.flip()                                                      // limit == 16
    }

    /**
     * Encode KeyboardEventPacket (exact 16 bytes, type = 0x05) into `dst`.
     * Prepares `dst` with position=0, limit=16.
     */
    fun encodeKeyboardEvent(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        eventKind: Byte,
        modifiers: Int,
        keyCode: Int,
        scanCode: Int,
        flags: Int,
        timestampMs: Int
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_KEYBOARD)                  // offset 0  (1 B)
        dst.put((clientId and 0xFF).toByte())          // offset 1  (1 B)
        dst.putShort((seqNum and 0xFFFF).toShort())    // offset 2  (2 B)
        dst.put(eventKind)                             // offset 4  (1 B)
        dst.put((modifiers and 0xFF).toByte())         // offset 5  (1 B)
        dst.putShort((keyCode and 0xFFFF).toShort())   // offset 6  (2 B)
        dst.putShort((scanCode and 0xFFFF).toShort())  // offset 8  (2 B)
        dst.putShort((flags and 0xFFFF).toShort())     // offset 10 (2 B)
        dst.putInt(timestampMs)                        // offset 12 (4 B)
        dst.flip()                                     // limit == 16
    }

    /**
     * Decode an 8-byte KeyboardAckPacket (type = 0x06) from `src` into pre-allocated `out`.
     */
    fun decodeKeyboardAck(src: ByteBuffer, out: KeyboardAck): Boolean {
        if (src.remaining() < SIZE_KEYBOARD_ACK_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_KEYBOARD_ACK) return false
        out.clientId    = src.get(start + 1).toInt() and 0xFF
        out.ackSeqNum   = src.getShort(start + 2).toInt() and 0xFFFF
        out.timestampMs = src.getInt(start + 4).toLong() and 0xFFFFFFFFL
        return true
    }

    /**
     * Encode variable-length ClipboardChunkPacket (0x07: 12B header + payloadLen bytes UTF-8).
     */
    fun encodeClipboardChunk(
        dst: ByteBuffer,
        clientId: Int,
        transferId: Int,
        chunkIndex: Int,
        totalChunks: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLen: Int,
        flags: Int
    ): Boolean {
        if (payloadLen < 0 || payloadLen > CLIPBOARD_MAX_CHUNK_PAYLOAD) return false
        if (dst.capacity() < SIZE_CLIPBOARD_HEADER + payloadLen) return false
        dst.clear()
        dst.put(PACKET_TYPE_CLIPBOARD)                       // offset 0  (1 B)
        dst.put((clientId and 0xFF).toByte())                // offset 1  (1 B)
        dst.putShort((transferId and 0xFFFF).toShort())      // offset 2  (2 B)
        dst.putShort((chunkIndex and 0xFFFF).toShort())      // offset 4  (2 B)
        dst.putShort((totalChunks and 0xFFFF).toShort())     // offset 6  (2 B)
        dst.putShort((payloadLen and 0xFFFF).toShort())      // offset 8  (2 B)
        dst.putShort((flags and 0xFFFF).toShort())           // offset 10 (2 B)
        if (payloadLen > 0) {
            dst.put(payload, payloadOffset, payloadLen)
        }
        dst.flip()
        return true
    }

    /** Decode a ClipboardChunkPacket (0x07) from `src` into pre-allocated `out`. */
    fun decodeClipboardChunk(src: ByteBuffer, out: ClipboardChunk): Boolean {
        if (src.remaining() < SIZE_CLIPBOARD_HEADER) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_CLIPBOARD) return false
        val payloadLen = src.getShort(start + 8).toInt() and 0xFFFF
        if (payloadLen > CLIPBOARD_MAX_CHUNK_PAYLOAD) return false
        if (src.remaining() < SIZE_CLIPBOARD_HEADER + payloadLen) return false

        out.clientId    = src.get(start + 1).toInt() and 0xFF
        out.transferId  = src.getShort(start + 2).toInt() and 0xFFFF
        out.chunkIndex  = src.getShort(start + 4).toInt() and 0xFFFF
        out.totalChunks = src.getShort(start + 6).toInt() and 0xFFFF
        out.payloadLen  = payloadLen
        out.flags       = src.getShort(start + 10).toInt() and 0xFFFF
        for (i in 0 until payloadLen) {
            out.payload[i] = src.get(start + SIZE_CLIPBOARD_HEADER + i)
        }
        return true
    }

    /** Encode 8-byte ClipboardAckPacket (0x09). */
    fun encodeClipboardAck(
        dst: ByteBuffer,
        clientId: Int,
        transferId: Int,
        chunkIndex: Int,
        flags: Int
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_CLIPBOARD_ACK)
        dst.put((clientId and 0xFF).toByte())
        dst.putShort((transferId and 0xFFFF).toShort())
        dst.putShort((chunkIndex and 0xFFFF).toShort())
        dst.putShort((flags and 0xFFFF).toShort())
        dst.flip() // limit == 8
    }

    /** Decode 8-byte ClipboardAckPacket (0x09). */
    fun decodeClipboardAck(src: ByteBuffer, out: ClipboardAck): Boolean {
        if (src.remaining() < SIZE_CLIPBOARD_ACK_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_CLIPBOARD_ACK) return false
        out.clientId   = src.get(start + 1).toInt() and 0xFF
        out.transferId = src.getShort(start + 2).toInt() and 0xFFFF
        out.chunkIndex = src.getShort(start + 4).toInt() and 0xFFFF
        out.flags      = src.getShort(start + 6).toInt() and 0xFFFF
        return true
    }

    /** Encode 12-byte RemoteActionPacket (0x08). */
    fun encodeRemoteAction(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        actionId: Byte,
        stateFlags: Int,
        timestampMs: Int
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_REMOTE_ACTION)
        dst.put((clientId and 0xFF).toByte())
        dst.putShort((seqNum and 0xFFFF).toShort())
        dst.put(actionId)
        dst.put((stateFlags and 0xFF).toByte())
        dst.putShort(0.toShort())
        dst.putInt(timestampMs)
        dst.flip() // limit == 12
    }

    /** Decode 12-byte RemoteActionPacket reply (0x08). */
    fun decodeRemoteActionReply(src: ByteBuffer, out: RemoteActionReply): Boolean {
        if (src.remaining() < SIZE_REMOTE_ACTION_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_REMOTE_ACTION) return false
        out.clientId    = src.get(start + 1).toInt() and 0xFF
        out.seqNum      = src.getShort(start + 2).toInt() and 0xFFFF
        out.actionId    = src.get(start + 4)
        out.stateFlags  = src.get(start + 5).toInt() and 0xFF
        out.timestampMs = src.getInt(start + 8).toLong() and 0xFFFFFFFFL
        return true
    }

    /** Encode variable-length ActionMacroPacket (0x0A: 12B header + 0..512B UTF-8 payload). */
    fun encodeActionMacro(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        actionType: Byte,
        flags: Int,
        payload: ByteArray,
        payloadLen: Int,
        timestampMs: Int
    ): Boolean {
        if (payloadLen < 0 || payloadLen > MACRO_MAX_PAYLOAD_BYTES) return false
        if (dst.capacity() < SIZE_ACTION_MACRO_HEADER + payloadLen) return false
        dst.clear()
        dst.put(PACKET_TYPE_ACTION_MACRO)                // offset 0 (1 B)
        dst.put((clientId and 0xFF).toByte())            // offset 1 (1 B)
        dst.putShort((seqNum and 0xFFFF).toShort())      // offset 2 (2 B)
        dst.put(actionType)                              // offset 4 (1 B)
        dst.put((flags and 0xFF).toByte())               // offset 5 (1 B)
        dst.putShort((payloadLen and 0xFFFF).toShort())  // offset 6 (2 B)
        dst.putInt(timestampMs)                          // offset 8 (4 B)
        if (payloadLen > 0) {
            dst.put(payload, 0, payloadLen)
        }
        dst.flip()
        return true
    }

    /** Decode 48-byte SystemTelemetryPacket (0x0B) into pre-allocated `out` (zero GC). */
    fun decodeSystemTelemetry(src: ByteBuffer, out: SystemTelemetry): Boolean {
        if (src.remaining() < SIZE_SYS_TELEMETRY_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_SYS_TELEMETRY) return false
        out.clientId       = src.get(start + 1).toInt() and 0xFF
        out.seqNum         = src.getShort(start + 2).toInt() and 0xFFFF
        out.cpuUsagePct    = src.get(start + 4).toInt() and 0xFF
        out.cpuTempC       = src.get(start + 5).toInt() and 0xFF
        out.cpuClockMhz    = src.getShort(start + 6).toInt() and 0xFFFF
        out.gpuUsagePct    = src.get(start + 8).toInt() and 0xFF
        out.gpuTempC       = src.get(start + 9).toInt() and 0xFF
        out.gpuClockMhz    = src.getShort(start + 10).toInt() and 0xFFFF
        out.gpuVramUsedMb  = src.getShort(start + 12).toInt() and 0xFFFF
        out.gpuVramTotalMb = src.getShort(start + 14).toInt() and 0xFFFF
        out.ramUsagePct    = src.get(start + 16).toInt() and 0xFF
        out.diskUsagePct   = src.get(start + 17).toInt() and 0xFF
        out.ramUsedMb      = src.getShort(start + 18).toInt() and 0xFFFF
        out.ramTotalMb     = src.getShort(start + 20).toInt() and 0xFFFF
        out.netDownKbps    = src.getShort(start + 22).toInt() and 0xFFFF
        out.netUpKbps      = src.getShort(start + 24).toInt() and 0xFFFF
        out.powerWattsX10  = src.getShort(start + 26).toInt() and 0xFFFF
        out.uptimeSec      = src.getInt(start + 28).toLong() and 0xFFFFFFFFL
        out.timestampMs    = src.getInt(start + 32).toLong() and 0xFFFFFFFFL
        out.flags          = src.get(start + 36).toInt() and 0xFF
        out.fpsX10         = src.getShort(start + 40).toInt() and 0xFFFF
        out.frametimeMsX10 = src.getShort(start + 42).toInt() and 0xFFFF
        out.cpuPowerWatts  = src.get(start + 44).toInt() and 0xFF
        out.gpuFanPct      = src.get(start + 45).toInt() and 0xFF
        out.extraFlags     = src.get(start + 46).toInt() and 0xFF
        return true
    }

    /** Decode 256-byte SystemSpecsPacket (0x0E) into reusable `out`. */
    fun decodeSystemSpecs(src: ByteBuffer, out: SystemSpecs, scratch64: ByteArray): Boolean {
        if (src.remaining() < SIZE_SYS_SPECS_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_SYS_SPECS) return false
        fun readFixedUtf8(relOff: Int, maxLen: Int): String {
            var n = 0
            while (n < maxLen) {
                val b = src.get(start + relOff + n)
                if (b == 0.toByte()) break
                scratch64[n] = b
                n++
            }
            return if (n > 0) String(scratch64, 0, n, Charsets.UTF_8) else ""
        }
        out.clientId   = src.get(start + 1).toInt() and 0xFF
        out.seqNum     = src.getShort(start + 2).toInt() and 0xFFFF
        out.cpuName    = readFixedUtf8(4, 64)
        out.gpuName    = readFixedUtf8(68, 64)
        out.ramSpec    = readFixedUtf8(132, 32)
        out.osName     = readFixedUtf8(164, 48)
        out.activeApp  = readFixedUtf8(212, 40)
        out.cpuCores   = src.getShort(start + 252).toInt() and 0xFFFF
        out.cpuThreads = src.getShort(start + 254).toInt() and 0xFFFF
        return true
    }

    /** Decode 40-byte ActiveProfileHintPacket (0x0C) into pre-allocated `out`. */
    fun decodeActiveProfileHint(src: ByteBuffer, out: ActiveProfileHint, scratch36: ByteArray): Boolean {
        if (src.remaining() < SIZE_PROFILE_HINT_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_PROFILE_HINT) return false
        out.targetMode    = src.get(start + 1).toInt() and 0xFF
        out.emulationMode = src.get(start + 2)
        out.flags         = src.get(start + 3).toInt() and 0xFF
        var nameLen = 0
        for (i in 0 until 36) {
            val b = src.get(start + 4 + i)
            if (b == 0.toByte()) break
            scratch36[i] = b
            nameLen++
        }
        out.profileName = if (nameLen > 0) String(scratch36, 0, nameLen, Charsets.UTF_8) else ""
        return true
    }

    /** Decode 8-byte ActionMacroAckPacket (0x0D) into pre-allocated `out`. */
    fun decodeActionMacroAck(src: ByteBuffer, out: ActionMacroAck): Boolean {
        if (src.remaining() < SIZE_MACRO_ACK_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_MACRO_ACK) return false
        out.clientId    = src.get(start + 1).toInt() and 0xFF
        out.ackSeqNum   = src.getShort(start + 2).toInt() and 0xFFFF
        out.statusFlags = src.get(start + 4).toInt() and 0xFF
        return true
    }

    /** Encode 96-byte PairingHandshakePacket (0x0F) into `dst`. */
    fun encodePairingHandshake(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        stage: Byte,
        flags: Int,
        deviceId: ByteArray,
        deviceName: String,
        tokenOrKey: ByteArray? = null,
        verificationCode: String = ""
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_PAIRING)                // 0
        dst.put((clientId and 0xFF).toByte())       // 1
        dst.putShort((seqNum and 0xFFFF).toShort()) // 2
        dst.put(stage)                              // 4
        dst.put((flags and 0xFF).toByte())          // 5
        for (i in 0 until 16) dst.put(if (i < deviceId.size) deviceId[i] else 0) // 6..21
        val nameBytes = deviceName.toByteArray(Charsets.UTF_8)
        val nLen = minOf(nameBytes.size, 31)
        for (i in 0 until nLen) dst.put(nameBytes[i])
        for (i in nLen until 32) dst.put(0)         // 22..53
        for (i in 0 until 32) dst.put(if (tokenOrKey != null && i < tokenOrKey.size) tokenOrKey[i] else 0) // 54..85
        val pinBytes = verificationCode.toByteArray(Charsets.US_ASCII)
        for (i in 0 until 6) dst.put(if (i < pinBytes.size) pinBytes[i] else 0) // 86..91
        for (i in 0 until 4) dst.put(0)             // 92..95 (reserved -> exact 96 bytes!)
        dst.flip()
    }

    /** Decode 96-byte PairingHandshakePacket (0x0F) into reusable `out`. */
    fun decodePairingHandshake(src: ByteBuffer, out: PairingHandshake, scratch32: ByteArray): Boolean {
        if (src.remaining() < SIZE_PAIRING_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_PAIRING) return false
        out.clientId = src.get(start + 1).toInt() and 0xFF
        out.seqNum   = src.getShort(start + 2).toInt() and 0xFFFF
        out.stage    = src.get(start + 4)
        out.flags    = src.get(start + 5).toInt() and 0xFF
        for (i in 0 until 16) out.deviceId[i] = src.get(start + 6 + i)
        var nLen = 0
        for (i in 0 until 32) {
            val b = src.get(start + 22 + i)
            if (b == 0.toByte()) break
            scratch32[i] = b
            nLen++
        }
        out.deviceName = if (nLen > 0) String(scratch32, 0, nLen, Charsets.UTF_8) else ""
        for (i in 0 until 32) out.tokenOrKey[i] = src.get(start + 54 + i)
        var pLen = 0
        for (i in 0 until 6) {
            val b = src.get(start + 86 + i)
            if (b == 0.toByte()) break
            scratch32[i] = b
            pLen++
        }
        out.verificationCode = if (pLen > 0) String(scratch32, 0, pLen, Charsets.US_ASCII) else ""
        return true
    }

    /** Decode 24-byte RacingTelemetryPacket (0x10) into pre-allocated `out` (zero GC!). */
    fun decodeRacingTelemetry(src: ByteBuffer, out: RacingTelemetry): Boolean {
        if (src.remaining() < SIZE_RACING_TEL_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_RACING_TEL) return false
        out.clientId           = src.get(start + 1).toInt() and 0xFF
        out.seqNum             = src.getShort(start + 2).toInt() and 0xFFFF
        out.speedKmh           = src.getShort(start + 4).toInt() and 0xFFFF
        out.gear               = src.get(start + 6).toInt() // signed int8 (-1=R, 0=N, 1..8)
        out.revLightsPct       = src.get(start + 7).toInt() and 0xFF
        out.rpm                = src.getShort(start + 8).toInt() and 0xFFFF
        out.maxRpm             = src.getShort(start + 10).toInt() and 0xFFFF
        out.kerbIntensity      = src.get(start + 12).toInt() and 0xFF
        out.wheelLockIntensity = src.get(start + 13).toInt() and 0xFF
        out.flags              = src.get(start + 14).toInt() and 0xFF
        out.timestampMs        = src.getInt(start + 20).toLong() and 0xFFFFFFFFL
        return true
    }

    /** Encode variable-length ConfigSyncChunkPacket (0x11: 12B header + payloadLen bytes UTF-8). */
    fun encodeConfigSyncChunk(
        dst: ByteBuffer,
        clientId: Int,
        transferId: Int,
        chunkIndex: Int,
        totalChunks: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLen: Int,
        flags: Int
    ): Boolean {
        if (payloadLen < 0 || payloadLen > CONFIG_SYNC_MAX_CHUNK_PAYLOAD) return false
        if (dst.capacity() < SIZE_CONFIG_SYNC_HEADER + payloadLen) return false
        dst.clear()
        dst.put(PACKET_TYPE_CONFIG_SYNC)
        dst.put((clientId and 0xFF).toByte())
        dst.putShort((transferId and 0xFFFF).toShort())
        dst.putShort((chunkIndex and 0xFFFF).toShort())
        dst.putShort((totalChunks and 0xFFFF).toShort())
        dst.putShort((payloadLen and 0xFFFF).toShort())
        dst.putShort((flags and 0xFFFF).toShort())
        if (payloadLen > 0) dst.put(payload, payloadOffset, payloadLen)
        dst.flip()
        return true
    }

    /** Decode variable-length ConfigSyncChunkPacket (0x11) into pre-allocated `out`. */
    fun decodeConfigSyncChunk(src: ByteBuffer, out: ConfigSyncChunk): Boolean {
        if (src.remaining() < SIZE_CONFIG_SYNC_HEADER) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_CONFIG_SYNC) return false
        val payloadLen = src.getShort(start + 8).toInt() and 0xFFFF
        if (payloadLen > CONFIG_SYNC_MAX_CHUNK_PAYLOAD) return false
        if (src.remaining() < SIZE_CONFIG_SYNC_HEADER + payloadLen) return false
        out.clientId    = src.get(start + 1).toInt() and 0xFF
        out.transferId  = src.getShort(start + 2).toInt() and 0xFFFF
        out.chunkIndex  = src.getShort(start + 4).toInt() and 0xFFFF
        out.totalChunks = src.getShort(start + 6).toInt() and 0xFFFF
        out.payloadLen  = payloadLen
        out.flags       = src.getShort(start + 10).toInt() and 0xFFFF
        for (i in 0 until payloadLen) {
            out.payload[i] = src.get(start + SIZE_CONFIG_SYNC_HEADER + i)
        }
        return true
    }

    /** Encode 8-byte ConfigSyncAckPacket (0x12). */
    fun encodeConfigSyncAck(dst: ByteBuffer, clientId: Int, transferId: Int, chunkIndex: Int, flags: Int) {
        dst.clear()
        dst.put(PACKET_TYPE_CONFIG_SYNC_ACK)
        dst.put((clientId and 0xFF).toByte())
        dst.putShort((transferId and 0xFFFF).toShort())
        dst.putShort((chunkIndex and 0xFFFF).toShort())
        dst.putShort((flags and 0xFFFF).toShort())
        dst.flip()
    }

    /** Decode 8-byte ConfigSyncAckPacket (0x12). */
    fun decodeConfigSyncAck(src: ByteBuffer, out: ConfigSyncAck): Boolean {
        if (src.remaining() < SIZE_CONFIG_SYNC_ACK_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_CONFIG_SYNC_ACK) return false
        out.clientId   = src.get(start + 1).toInt() and 0xFF
        out.transferId = src.getShort(start + 2).toInt() and 0xFFFF
        out.chunkIndex = src.getShort(start + 4).toInt() and 0xFFFF
        out.flags      = src.getShort(start + 6).toInt() and 0xFFFF
        return true
    }

    /** Encode 48-byte AudioControlPacket (0x13) into `dst`. */
    fun encodeAudioControl(
        dst: ByteBuffer,
        senderId: Int,
        seqNum: Int,
        command: Byte,
        targetDeviceId: Int,
        volumePct: Int = 100,
        vuLevelPct: Int = 0,
        syncOffsetMs: Int = 0,
        sampleRateHz: Int = AUDIO_DEFAULT_SAMPLE_RATE_HZ,
        flags: Int = 0,
        participantState: Byte = AUDIO_STATE_IDLE,
        label: String = ""
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_AUDIO_CONTROL)                                         // 0
        dst.put((senderId and 0xFF).toByte())                                      // 1
        dst.putShort((seqNum and 0xFFFF).toShort())                                // 2
        dst.put(command)                                                           // 4
        dst.put((targetDeviceId and 0xFF).toByte())                                // 5
        dst.put(volumePct.coerceIn(0, 100).toByte())                               // 6
        dst.put(vuLevelPct.coerceIn(0, 100).toByte())                              // 7
        dst.putShort(syncOffsetMs.coerceIn(AUDIO_MIN_SYNC_OFFSET_MS, AUDIO_MAX_SYNC_OFFSET_MS).toShort()) // 8
        dst.putShort((sampleRateHz and 0xFFFF).toShort())                          // 10
        dst.put((flags and 0xFF).toByte())                                         // 12
        dst.put(participantState)                                                  // 13
        dst.put(0.toByte())                                                        // 14 reserved[0]
        dst.put(0.toByte())                                                        // 15 reserved[1]
        val lblBytes = label.toByteArray(Charsets.UTF_8)
        val nLen = minOf(lblBytes.size, 31)
        for (i in 0 until nLen) dst.put(lblBytes[i])
        for (i in nLen until 32) dst.put(0.toByte())                               // 16..47
        dst.flip()                                                                 // limit == 48
    }

    /** Decode 48-byte AudioControlPacket (0x13) into reusable `out`. */
    fun decodeAudioControl(src: ByteBuffer, out: AudioControl, scratch32: ByteArray): Boolean {
        if (src.remaining() < SIZE_AUDIO_CONTROL_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_AUDIO_CONTROL) return false
        out.senderId         = src.get(start + 1).toInt() and 0xFF
        out.seqNum           = src.getShort(start + 2).toInt() and 0xFFFF
        out.command          = src.get(start + 4)
        out.targetDeviceId   = src.get(start + 5).toInt() and 0xFF
        out.volumePct        = (src.get(start + 6).toInt() and 0xFF).coerceIn(0, 100)
        out.vuLevelPct       = (src.get(start + 7).toInt() and 0xFF).coerceIn(0, 100)
        out.syncOffsetMs     = src.getShort(start + 8).toInt().coerceIn(AUDIO_MIN_SYNC_OFFSET_MS, AUDIO_MAX_SYNC_OFFSET_MS)
        out.sampleRateHz     = src.getShort(start + 10).toInt() and 0xFFFF
        out.flags            = src.get(start + 12).toInt() and 0xFF
        out.participantState = src.get(start + 13)
        var nLen = 0
        for (i in 0 until 32) {
            val b = src.get(start + 16 + i)
            if (b == 0.toByte()) break
            scratch32[i] = b
            nLen++
        }
        out.label = if (nLen > 0) String(scratch32, 0, nLen, Charsets.UTF_8) else ""
        return true
    }

    /** Zero-GC encode of AudioFramePacket (0x14: 16B header + payloadLen <= 1024 B). */
    fun encodeAudioFrame(
        dst: ByteBuffer,
        sourceId: Int,
        seqNum: Int,
        codecFlags: Int,
        channels: Int,
        frameSamples: Int,
        hostTimestampUs: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLen: Int,
        flags: Int = 0
    ): Boolean {
        if (payloadLen < 0 || payloadLen > AUDIO_MAX_FRAME_PAYLOAD) return false
        if (dst.capacity() < SIZE_AUDIO_FRAME_HEADER + payloadLen) return false
        dst.clear()
        dst.put(PACKET_TYPE_AUDIO_FRAME)                 // 0
        dst.put((sourceId and 0xFF).toByte())            // 1
        dst.putShort((seqNum and 0xFFFF).toShort())      // 2
        dst.put((codecFlags and 0xFF).toByte())          // 4
        dst.put((channels and 0xFF).toByte())            // 5
        dst.putShort((frameSamples and 0xFFFF).toShort())// 6
        dst.putInt(hostTimestampUs)                      // 8
        dst.putShort((payloadLen and 0xFFFF).toShort())  // 12
        dst.putShort((flags and 0xFFFF).toShort())       // 14
        if (payloadLen > 0) {
            dst.put(payload, payloadOffset, payloadLen)
        }
        dst.flip()
        return true
    }

    /** Zero-GC decode of AudioFramePacket (0x14) into pre-allocated `out`. */
    fun decodeAudioFrame(src: ByteBuffer, out: AudioFrame): Boolean {
        if (src.remaining() < SIZE_AUDIO_FRAME_HEADER) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_AUDIO_FRAME) return false
        val payloadLen = src.getShort(start + 12).toInt() and 0xFFFF
        if (payloadLen > AUDIO_MAX_FRAME_PAYLOAD) return false
        if (src.remaining() < SIZE_AUDIO_FRAME_HEADER + payloadLen) return false
        out.sourceId        = src.get(start + 1).toInt() and 0xFF
        out.seqNum          = src.getShort(start + 2).toInt() and 0xFFFF
        out.codecFlags      = src.get(start + 4).toInt() and 0xFF
        out.channels        = src.get(start + 5).toInt() and 0xFF
        out.frameSamples    = src.getShort(start + 6).toInt() and 0xFFFF
        out.hostTimestampUs = src.getInt(start + 8).toLong() and 0xFFFFFFFFL
        out.payloadLen      = payloadLen
        out.flags           = src.getShort(start + 14).toInt() and 0xFFFF
        for (i in 0 until payloadLen) {
            out.payload[i] = src.get(start + SIZE_AUDIO_FRAME_HEADER + i)
        }
        return true
    }

    /** Encode 32-byte AudioClockSyncPacket (0x15) into `dst`. */
    fun encodeAudioClockSync(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        clientT1Us: Long,
        hostRxT2Us: Long = 0L,
        hostTxT3Us: Long = 0L,
        reservedFlags: Int = 0
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_AUDIO_CLOCK)            // 0
        dst.put((clientId and 0xFF).toByte())       // 1
        dst.putShort((seqNum and 0xFFFF).toShort()) // 2
        dst.putInt(reservedFlags)                   // 4
        dst.putLong(clientT1Us)                     // 8
        dst.putLong(hostRxT2Us)                     // 16
        dst.putLong(hostTxT3Us)                     // 24
        dst.flip()                                  // limit == 32
    }

    /** Decode 32-byte AudioClockSyncPacket (0x15) into reusable `out`. */
    fun decodeAudioClockSync(src: ByteBuffer, out: AudioClockSync): Boolean {
        if (src.remaining() < SIZE_AUDIO_CLOCK_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_AUDIO_CLOCK) return false
        out.clientId      = src.get(start + 1).toInt() and 0xFF
        out.seqNum        = src.getShort(start + 2).toInt() and 0xFFFF
        out.reservedFlags = src.getInt(start + 4)
        out.clientT1Us    = src.getLong(start + 8)
        out.hostRxT2Us    = src.getLong(start + 16)
        out.hostTxT3Us    = src.getLong(start + 24)
        return true
    }

    /** Encode 64-byte CapabilityHandshakePacket (0x16). */
    fun encodeCapabilityHandshake(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        protocolMajor: Int = PROTOCOL_MAJOR,
        protocolMinor: Int = PROTOCOL_MINOR,
        platformType: Int = PLATFORM_ANDROID,
        flags: Int = 0,
        featureBitmask: Long = SFR_V28_ALL_CAPABILITIES,
        appVersion: String = "SFR v2.8",
        mac6: ByteArray? = null,
        macValid: Boolean = false
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_CAPABILITY)                    // 0
        dst.put((clientId and 0xFF).toByte())              // 1
        dst.putShort((seqNum and 0xFFFF).toShort())        // 2
        dst.put((protocolMajor and 0xFF).toByte())         // 4
        dst.put((protocolMinor and 0xFF).toByte())         // 5
        dst.put((platformType and 0xFF).toByte())          // 6
        dst.put((flags and 0xFF).toByte())                 // 7
        dst.putLong(featureBitmask)                        // 8..15
        val vb = appVersion.toByteArray(Charsets.UTF_8)
        val vn = minOf(vb.size, 15)
        for (i in 0 until vn) dst.put(vb[i])
        for (i in vn until 16) dst.put(0.toByte())         // 16..31
        for (i in 0 until 6) dst.put(if (mac6 != null && i < mac6.size) mac6[i] else 0) // 32..37
        dst.put(if (macValid) 1.toByte() else 0.toByte())  // 38
        for (i in 0 until 25) dst.put(0.toByte())          // 39..63
        dst.flip()                                         // limit == 64
    }

    /** Decode 64-byte CapabilityHandshakePacket (0x16). */
    fun decodeCapabilityHandshake(src: ByteBuffer, out: CapabilityHandshake, scratch32: ByteArray): Boolean {
        if (src.remaining() < SIZE_CAPABILITY_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_CAPABILITY) return false
        out.clientId       = src.get(start + 1).toInt() and 0xFF
        out.seqNum         = src.getShort(start + 2).toInt() and 0xFFFF
        out.protocolMajor  = src.get(start + 4).toInt() and 0xFF
        out.protocolMinor  = src.get(start + 5).toInt() and 0xFF
        out.platformType   = src.get(start + 6).toInt() and 0xFF
        out.flags          = src.get(start + 7).toInt() and 0xFF
        out.featureBitmask = src.getLong(start + 8)
        var n = 0
        for (i in 0 until 16) {
            val b = src.get(start + 16 + i)
            if (b == 0.toByte()) break
            scratch32[i] = b
            n++
        }
        out.appVersionStr = if (n > 0) String(scratch32, 0, n, Charsets.UTF_8) else ""
        for (i in 0 until 6) out.primaryMac[i] = src.get(start + 32 + i)
        out.macValid = src.get(start + 38).toInt() != 0
        return true
    }

    /** Decode 128-byte SystemStatePacket (0x17). */
    fun decodeSystemState(src: ByteBuffer, out: SystemState, scratch64: ByteArray): Boolean {
        if (src.remaining() < SIZE_SYSTEM_STATE_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_SYSTEM_STATE) return false
        out.clientId          = src.get(start + 1).toInt() and 0xFF
        out.seqNum            = src.getShort(start + 2).toInt() and 0xFFFF
        out.micMuted          = src.get(start + 4).toInt() and 0xFF
        out.speakerMuted      = src.get(start + 5).toInt() and 0xFF
        out.speakerVolumePct  = (src.get(start + 6).toInt() and 0xFF).coerceIn(0, 100)
        out.mediaPlaying      = src.get(start + 7).toInt() and 0xFF
        out.powerPlanId       = src.get(start + 8).toInt() and 0xFF
        out.sleepTimerActive  = src.get(start + 9).toInt() != 0
        out.sleepRemainingSec = src.getShort(start + 10).toInt() and 0xFFFF
        out.flags             = src.get(start + 12).toInt() and 0xFF
        fun readUtf8(off: Int, maxLen: Int): String {
            var k = 0
            while (k < maxLen) {
                val b = src.get(start + off + k)
                if (b == 0.toByte()) break
                scratch64[k] = b
                k++
            }
            return if (k > 0) String(scratch64, 0, k, Charsets.UTF_8) else ""
        }
        out.mediaTitle   = readUtf8(16, 64)
        out.customStatus = readUtf8(80, 48)
        return true
    }

    /** Encode 48-byte WindowMirrorControlPacket (0x18). */
    fun encodeMirrorControl(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        command: Byte,
        actionOrFps: Int = 0,
        param1: Int = 0,
        param2: Int = 0,
        scrollDelta: Int = 0,
        hwndHash: Long = 0L,
        label: String = ""
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_MIRROR_CTRL)               // 0
        dst.put((clientId and 0xFF).toByte())          // 1
        dst.putShort((seqNum and 0xFFFF).toShort())    // 2
        dst.put(command)                               // 4
        dst.put((actionOrFps and 0xFF).toByte())       // 5
        dst.putShort((param1 and 0xFFFF).toShort())    // 6
        dst.putShort((param2 and 0xFFFF).toShort())    // 8
        dst.putShort(scrollDelta.coerceIn(-32768, 32767).toShort()) // 10
        dst.putInt((hwndHash and 0xFFFFFFFFL).toInt()) // 12
        val lb = label.toByteArray(Charsets.UTF_8)
        val ln = minOf(lb.size, 31)
        for (i in 0 until ln) dst.put(lb[i])
        for (i in ln until 32) dst.put(0.toByte())     // 16..47
        dst.flip()                                     // limit == 48
    }

    /** Decode 48-byte WindowMirrorControlPacket (0x18). */
    fun decodeMirrorControl(src: ByteBuffer, out: MirrorControl, scratch32: ByteArray): Boolean {
        if (src.remaining() < SIZE_MIRROR_CTRL_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_MIRROR_CTRL) return false
        out.clientId    = src.get(start + 1).toInt() and 0xFF
        out.seqNum      = src.getShort(start + 2).toInt() and 0xFFFF
        out.command     = src.get(start + 4)
        out.actionOrFps = src.get(start + 5).toInt() and 0xFF
        out.param1      = src.getShort(start + 6).toInt() and 0xFFFF
        out.param2      = src.getShort(start + 8).toInt() and 0xFFFF
        out.scrollDelta = src.getShort(start + 10).toInt()
        out.hwndHash    = src.getInt(start + 12).toLong() and 0xFFFFFFFFL
        var n = 0
        for (i in 0 until 32) {
            val b = src.get(start + 16 + i)
            if (b == 0.toByte()) break
            scratch32[i] = b
            n++
        }
        out.label = if (n > 0) String(scratch32, 0, n, Charsets.UTF_8) else ""
        return true
    }

    /** Zero-GC decode of 20B+NB WindowMirrorFramePacket (0x19). */
    fun decodeMirrorFrameChunk(src: ByteBuffer, out: MirrorFrameChunk): Boolean {
        if (src.remaining() < SIZE_MIRROR_FRAME_HEADER) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_MIRROR_FRAME) return false
        val payloadLen = src.getShort(start + 2).toInt() and 0xFFFF
        if (payloadLen > MIRROR_MAX_CHUNK_PAYLOAD) return false
        if (src.remaining() < SIZE_MIRROR_FRAME_HEADER + payloadLen) return false
        out.flags       = src.get(start + 1).toInt() and 0xFF
        out.payloadLen  = payloadLen
        out.frameId     = src.getInt(start + 4).toLong() and 0xFFFFFFFFL
        out.chunkIndex  = src.getShort(start + 8).toInt() and 0xFFFF
        out.totalChunks = src.getShort(start + 10).toInt() and 0xFFFF
        out.width       = src.getShort(start + 12).toInt() and 0xFFFF
        out.height      = src.getShort(start + 14).toInt() and 0xFFFF
        out.timestampMs = src.getInt(start + 16).toLong() and 0xFFFFFFFFL
        for (i in 0 until payloadLen) {
            out.payload[i] = src.get(start + SIZE_MIRROR_FRAME_HEADER + i)
        }
        return true
    }

    /** Encode 32-byte PowerControlPacket (0x1A). */
    fun encodePowerControl(
        dst: ByteBuffer,
        clientId: Int,
        seqNum: Int,
        command: Byte,
        mode: Int = POWER_MODE_SLEEP,
        minutes: Int = 0,
        remainingSec: Int = 0,
        flags: Int = 0,
        timestampMs: Int = 0
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_POWER_CTRL)               // 0
        dst.put((clientId and 0xFF).toByte())         // 1
        dst.putShort((seqNum and 0xFFFF).toShort())   // 2
        dst.put(command)                              // 4
        dst.put((mode and 0xFF).toByte())             // 5
        dst.putShort((minutes and 0xFFFF).toShort())  // 6
        dst.putShort((remainingSec and 0xFFFF).toShort()) // 8
        dst.put((flags and 0xFF).toByte())            // 10
        for (i in 0 until 17) dst.put(0.toByte())     // 11..27
        dst.putInt(timestampMs)                       // 28..31
        dst.flip()                                    // limit == 32
    }

    /** Decode 32-byte PowerControlPacket (0x1A). */
    fun decodePowerControl(src: ByteBuffer, out: PowerControl): Boolean {
        if (src.remaining() < SIZE_POWER_CTRL_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_POWER_CTRL) return false
        out.clientId     = src.get(start + 1).toInt() and 0xFF
        out.seqNum       = src.getShort(start + 2).toInt() and 0xFFFF
        out.command      = src.get(start + 4)
        out.mode         = src.get(start + 5).toInt() and 0xFF
        out.minutes      = src.getShort(start + 6).toInt() and 0xFFFF
        out.remainingSec = src.getShort(start + 8).toInt() and 0xFFFF
        out.flags        = src.get(start + 10).toInt() and 0xFF
        out.timestampMs  = src.getInt(start + 28).toLong() and 0xFFFFFFFFL
        return true
    }

    /** Encode 216-byte ConnectedRosterPacket (0x1B). */
    fun encodeConnectedRoster(
        dst: ByteBuffer,
        senderId: Int,
        seqNum: Int,
        networkHostId: Int,
        authorityDeviceId: Int,
        activeAudioSourceId: Int,
        roomModeFlags: Int,
        timestampMs: Int,
        entries: List<RosterEntry>
    ) {
        dst.clear()
        val count = minOf(entries.size, MAX_ROSTER_ENTRIES)
        dst.put(PACKET_TYPE_CONNECTED_ROSTER)                // 0
        dst.put((senderId and 0xFF).toByte())                // 1
        dst.putShort((seqNum and 0xFFFF).toShort())          // 2..3
        dst.put((networkHostId and 0xFF).toByte())           // 4
        dst.put((authorityDeviceId and 0xFF).toByte())       // 5
        dst.put((activeAudioSourceId and 0xFF).toByte())     // 6
        dst.put((count and 0xFF).toByte())                   // 7
        dst.put((roomModeFlags and 0xFF).toByte())           // 8
        dst.put(0.toByte()); dst.put(0.toByte()); dst.put(0.toByte()) // 9..11
        dst.putInt(timestampMs)                              // 12..15
        for (i in 0 until MAX_ROSTER_ENTRIES) {
            if (i < count) {
                val e = entries[i]
                dst.put((e.deviceId and 0xFF).toByte())
                dst.put((e.deviceType and 0xFF).toByte())
                dst.put((e.transportKind and 0xFF).toByte())
                dst.put((e.flags and 0xFF).toByte())
                dst.put((e.batteryPct and 0xFF).toByte())
                dst.put(0.toByte())
                dst.putShort((e.rttMsX10 and 0xFFFF).toShort())
                val nb = e.name.toByteArray(Charsets.UTF_8)
                val nn = minOf(nb.size, 31)
                for (k in 0 until nn) dst.put(nb[k])
                for (k in nn until 32) dst.put(0.toByte())
            } else {
                for (k in 0 until SIZE_ROSTER_ENTRY) dst.put(0.toByte())
            }
        }
        dst.flip() // limit == 216
    }

    /** Decode 216-byte ConnectedRosterPacket (0x1B) into reusable `out`. */
    fun decodeConnectedRoster(src: ByteBuffer, out: ConnectedRoster, scratch32: ByteArray): Boolean {
        if (src.remaining() < SIZE_CONNECTED_ROSTER_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_CONNECTED_ROSTER) return false
        out.senderId            = src.get(start + 1).toInt() and 0xFF
        out.seqNum              = src.getShort(start + 2).toInt() and 0xFFFF
        out.networkHostId       = src.get(start + 4).toInt() and 0xFF
        out.authorityDeviceId   = src.get(start + 5).toInt() and 0xFF
        out.activeAudioSourceId = src.get(start + 6).toInt() and 0xFF
        out.entryCount          = (src.get(start + 7).toInt() and 0xFF).coerceIn(0, MAX_ROSTER_ENTRIES)
        out.roomModeFlags       = src.get(start + 8).toInt() and 0xFF
        out.timestampMs         = src.getInt(start + 12).toLong() and 0xFFFFFFFFL
        for (i in 0 until MAX_ROSTER_ENTRIES) {
            val base = start + 16 + i * SIZE_ROSTER_ENTRY
            val e = out.entries[i]
            e.deviceId      = src.get(base).toInt() and 0xFF
            e.deviceType    = src.get(base + 1).toInt() and 0xFF
            e.transportKind = src.get(base + 2).toInt() and 0xFF
            e.flags         = src.get(base + 3).toInt() and 0xFF
            e.batteryPct    = src.get(base + 4).toInt() and 0xFF
            e.rttMsX10      = src.getShort(base + 6).toInt() and 0xFFFF
            var n = 0
            for (k in 0 until 32) {
                val b = src.get(base + 8 + k)
                if (b == 0.toByte()) break
                scratch32[k] = b
                n++
            }
            e.name = if (n > 0) String(scratch32, 0, n, Charsets.UTF_8) else ""
        }
        return true
    }

    /** Encode 64-byte AuthorityMiniGamePacket (0x1C). */
    fun encodeAuthorityMiniGame(
        dst: ByteBuffer,
        senderId: Int,
        seqNum: Int,
        command: Byte,
        gameType: Int = AUTH_GAME_NONE,
        targetDeviceId: Int = 0xFF,
        targetMask: Int = 0,
        roundId: Int = 0,
        moveValue: Int = 0,
        winnerDeviceId: Int = 0xFF,
        flags: Int = 0,
        newAuthorityId: Int = 0,
        results: IntArray? = null,
        timestampMs: Int = 0,
        label: String = ""
    ) {
        dst.clear()
        dst.put(PACKET_TYPE_AUTHORITY_GAME)              // 0
        dst.put((senderId and 0xFF).toByte())            // 1
        dst.putShort((seqNum and 0xFFFF).toShort())      // 2..3
        dst.put(command)                                 // 4
        dst.put((gameType and 0xFF).toByte())            // 5
        dst.put((targetDeviceId and 0xFF).toByte())      // 6
        dst.put((targetMask and 0xFF).toByte())          // 7
        dst.putShort((roundId and 0xFFFF).toShort())     // 8..9
        dst.put((moveValue and 0xFF).toByte())           // 10
        dst.put((winnerDeviceId and 0xFF).toByte())      // 11
        dst.put((flags and 0xFF).toByte())               // 12
        dst.put((newAuthorityId and 0xFF).toByte())      // 13
        for (i in 0 until 5) {
            val v = if (results != null && i < results.size) results[i] else 0
            dst.put((v and 0xFF).toByte())               // 14..18
        }
        dst.put(0.toByte())                              // 19
        dst.putInt(timestampMs)                          // 20..23
        val lb = label.toByteArray(Charsets.UTF_8)
        val ln = minOf(lb.size, 31)
        for (i in 0 until ln) dst.put(lb[i])
        for (i in ln until 32) dst.put(0.toByte())       // 24..55
        for (i in 0 until 8) dst.put(0.toByte())         // 56..63
        dst.flip()                                       // limit == 64
    }

    /** Decode 64-byte AuthorityMiniGamePacket (0x1C) into reusable `out`. */
    fun decodeAuthorityMiniGame(src: ByteBuffer, out: AuthorityMiniGame, scratch32: ByteArray): Boolean {
        if (src.remaining() < SIZE_AUTHORITY_GAME_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_AUTHORITY_GAME) return false
        out.senderId       = src.get(start + 1).toInt() and 0xFF
        out.seqNum         = src.getShort(start + 2).toInt() and 0xFFFF
        out.command        = src.get(start + 4)
        out.gameType       = src.get(start + 5).toInt() and 0xFF
        out.targetDeviceId = src.get(start + 6).toInt() and 0xFF
        out.targetMask     = src.get(start + 7).toInt() and 0xFF
        out.roundId        = src.getShort(start + 8).toInt() and 0xFFFF
        out.moveValue      = src.get(start + 10).toInt() and 0xFF
        out.winnerDeviceId = src.get(start + 11).toInt() and 0xFF
        out.flags          = src.get(start + 12).toInt() and 0xFF
        out.newAuthorityId = src.get(start + 13).toInt() and 0xFF
        for (i in 0 until 5) {
            out.results[i] = src.get(start + 14 + i).toInt() and 0xFF
        }
        out.timestampMs = src.getInt(start + 20).toLong() and 0xFFFFFFFFL
        var n = 0
        for (i in 0 until 32) {
            val b = src.get(start + 24 + i)
            if (b == 0.toByte()) break
            scratch32[i] = b
            n++
        }
        out.label = if (n > 0) String(scratch32, 0, n, Charsets.UTF_8) else ""
        return true
    }

    /** Reusable entry for 0x1D AudioProcessControlPacket (40 bytes). */
    data class AudioProcessEntry(
        var pid: Long = 0L,
        var flags: Int = 0,
        var appName: String = ""
    ) {
        val isActive: Boolean get() = (flags and AUDIO_PROC_ENTRY_ACTIVE) != 0
        val isMuted: Boolean get() = (flags and AUDIO_PROC_ENTRY_MUTED) != 0
        val isSelected: Boolean get() = (flags and AUDIO_PROC_ENTRY_SELECTED) != 0
    }

    /** Reusable decoded 504-byte 0x1D AudioProcessControlPacket. */
    class AudioProcessControl {
        var senderId: Int = 0
        var seqNum: Int = 0
        var command: Byte = 0
        var entryCount: Int = 0
        var flags: Int = 0
        var selectedPid: Long = 0L
        var targetPid: Long = 0L
        var timestampMs: Long = 0L
        val entries: Array<AudioProcessEntry> = Array(MAX_AUDIO_PROCESS_ENTRIES) { AudioProcessEntry() }

        val isLoopbackSupported: Boolean get() = (flags and AUDIO_PROC_FLAG_LOOPBACK_SUPPORTED) != 0
        val isActiveFallback: Boolean get() = (flags and AUDIO_PROC_FLAG_ACTIVE_FALLBACK) != 0
        val isRejectedNotAuth: Boolean get() = (flags and AUDIO_PROC_FLAG_REJECTED_NOT_AUTH) != 0
    }

    /** Encode 504-byte AudioProcessControlPacket (0x1D). */
    fun encodeAudioProcessControl(
        dst: ByteBuffer,
        senderId: Int,
        seqNum: Int,
        command: Byte,
        selectedPid: Long = 0L,
        targetPid: Long = 0L,
        flags: Int = 0,
        timestampMs: Int = 0,
        entries: List<AudioProcessEntry> = emptyList()
    ) {
        dst.clear()
        val count = minOf(entries.size, MAX_AUDIO_PROCESS_ENTRIES)
        dst.put(PACKET_TYPE_AUDIO_PROCESS)               // 0
        dst.put((senderId and 0xFF).toByte())            // 1
        dst.putShort((seqNum and 0xFFFF).toShort())      // 2..3
        dst.put(command)                                 // 4
        dst.put((count and 0xFF).toByte())               // 5
        dst.put((flags and 0xFF).toByte())               // 6
        dst.put(0.toByte())                              // 7
        dst.putInt((selectedPid and 0xFFFFFFFFL).toInt())// 8..11
        dst.putInt((targetPid and 0xFFFFFFFFL).toInt())  // 12..15
        dst.putInt(timestampMs)                          // 16..19
        dst.putInt(0)                                    // 20..23
        for (i in 0 until MAX_AUDIO_PROCESS_ENTRIES) {
            if (i < count) {
                val e = entries[i]
                dst.putInt((e.pid and 0xFFFFFFFFL).toInt())
                dst.put((e.flags and 0xFF).toByte())
                dst.put(0.toByte()); dst.put(0.toByte()); dst.put(0.toByte())
                val nb = e.appName.toByteArray(Charsets.UTF_8)
                val nn = minOf(nb.size, 31)
                for (k in 0 until nn) dst.put(nb[k])
                for (k in nn until 32) dst.put(0.toByte())
            } else {
                for (k in 0 until SIZE_AUDIO_PROCESS_ENTRY) dst.put(0.toByte())
            }
        }
        dst.flip() // limit == 504
    }

    /** Decode 504-byte AudioProcessControlPacket (0x1D) into reusable `out`. */
    fun decodeAudioProcessControl(src: ByteBuffer, out: AudioProcessControl, scratch32: ByteArray): Boolean {
        if (src.remaining() < SIZE_AUDIO_PROCESS_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_AUDIO_PROCESS) return false
        out.senderId    = src.get(start + 1).toInt() and 0xFF
        out.seqNum      = src.getShort(start + 2).toInt() and 0xFFFF
        out.command     = src.get(start + 4)
        out.entryCount  = (src.get(start + 5).toInt() and 0xFF).coerceIn(0, MAX_AUDIO_PROCESS_ENTRIES)
        out.flags       = src.get(start + 6).toInt() and 0xFF
        out.selectedPid = src.getInt(start + 8).toLong() and 0xFFFFFFFFL
        out.targetPid   = src.getInt(start + 12).toLong() and 0xFFFFFFFFL
        out.timestampMs = src.getInt(start + 16).toLong() and 0xFFFFFFFFL
        for (i in 0 until MAX_AUDIO_PROCESS_ENTRIES) {
            val base = start + 24 + i * SIZE_AUDIO_PROCESS_ENTRY
            val e = out.entries[i]
            e.pid   = src.getInt(base).toLong() and 0xFFFFFFFFL
            e.flags = src.get(base + 4).toInt() and 0xFF
            var n = 0
            for (k in 0 until 32) {
                val b = src.get(base + 8 + k)
                if (b == 0.toByte()) break
                scratch32[k] = b
                n++
            }
            e.appName = if (n > 0) String(scratch32, 0, n, Charsets.UTF_8) else ""
        }
        return true
    }

    /**
     * Encode DiscoveryRequestPacket (exact 8 bytes) into `dst`.
     */
    fun encodeDiscoveryRequest(dst: ByteBuffer) {
        dst.clear()
        dst.put(PACKET_TYPE_DISCOVERY_REQ)
        dst.put(MAGIC_0)
        dst.put(MAGIC_1)
        dst.put(MAGIC_2)
        dst.put(MAGIC_3)
        dst.put(PROTOCOL_VERSION)
        dst.put(0.toByte())
        dst.put(0.toByte())
        dst.flip() // limit == 8
    }

    /**
     * Decode an 8-byte HapticFeedbackPacket from `src` (must be flipped, LITTLE_ENDIAN)
     * into pre-allocated `out`. Returns false if packet size or type does not match.
     */
    fun decodeHapticFeedback(src: ByteBuffer, out: HapticFeedback): Boolean {
        if (src.remaining() < SIZE_HAPTIC_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_HAPTIC) return false
        out.assignedSlot  = src.get(start + 1).toInt() and 0xFF
        out.largeMotor    = src.get(start + 2).toInt() and 0xFF
        out.smallMotor    = src.get(start + 3).toInt() and 0xFF
        out.ledR          = src.get(start + 4).toInt() and 0xFF
        out.ledG          = src.get(start + 5).toInt() and 0xFF
        out.ledB          = src.get(start + 6).toInt() and 0xFF
        val flags         = src.get(start + 7).toInt() and 0xFF
        out.isXbox360Mode = (flags and HAPTIC_FLAG_MODE_XBOX360) != 0
        return true
    }

    /**
     * Decode a 16-byte HeartbeatPacket reply from `src` into pre-allocated `out`.
     */
    fun decodeHeartbeatReply(src: ByteBuffer, out: HeartbeatReply): Boolean {
        if (src.remaining() < SIZE_HEARTBEAT_PACKET) return false
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_HEARTBEAT) return false
        out.clientId            = src.get(start + 1).toInt() and 0xFF
        out.seqNum              = src.getShort(start + 2).toInt() and 0xFFFF
        out.activeEmulationMode = src.get(start + 4)
        out.assignedSlot        = src.get(start + 5).toInt() and 0xFF
        out.packetLossPerMille  = src.getShort(start + 6).toInt() and 0xFFFF
        out.echoedTimestampMs   = src.getInt(start + 8).toLong() and 0xFFFFFFFFL
        out.clientRttMsX10      = src.getShort(start + 12).toInt() and 0xFFFF
        out.batteryInfo         = src.get(start + 14)
        out.transportFlags      = src.get(start + 15).toInt() and 0xFF
        return true
    }

    /**
     * Decode a 48-byte DiscoveryResponsePacket. Called only during LAN discovery.
     */
    fun decodeDiscoveryResponse(src: ByteBuffer, senderIp: String): DiscoveredServer? {
        if (src.remaining() < SIZE_DISCOVERY_RSP_PACKET) return null
        val start = src.position()
        if (src.get(start) != PACKET_TYPE_DISCOVERY_RSP) return null
        if (src.get(start + 1) != MAGIC_0 ||
            src.get(start + 2) != MAGIC_1 ||
            src.get(start + 3) != MAGIC_2 ||
            src.get(start + 4) != MAGIC_3
        ) return null
        val tcpEnabled = src.get(start + 6).toInt() != 0
        val activeSlots = src.get(start + 7).toInt() and 0xFF
        val udpPort = src.getShort(start + 8).toInt() and 0xFFFF
        val tcpPort = src.getShort(start + 10).toInt() and 0xFFFF
        val defaultEmu = src.get(start + 12)
        val nameBytes = ByteArray(34)
        var nameLen = 0
        for (i in 0 until 34) {
            val b = src.get(start + 14 + i)
            if (b == 0.toByte()) break
            nameBytes[i] = b
            nameLen++
        }
        val hostName = String(nameBytes, 0, nameLen, Charsets.UTF_8)
        return DiscoveredServer(
            ipAddress = senderIp,
            udpPort = udpPort,
            tcpPort = tcpPort,
            tcpEnabled = tcpEnabled,
            activeSlots = activeSlots,
            defaultEmulationMode = defaultEmu,
            hostName = hostName.ifEmpty { senderIp }
        )
    }

    /** Clamp and scale floating-point angular velocity (deg/s) to protocol int16. */
    fun packGyroDps(dps: Float): Short {
        val scaled = (dps * GYRO_SCALE_LSB_PER_DPS).toInt()
        return scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    /** Clamp and scale floating-point acceleration (g) to protocol int16. */
    fun packAccelG(g: Float): Short {
        val scaled = (g * ACCEL_SCALE_LSB_PER_G).toInt()
        return scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    /** Clamp and scale normalized stick axis [-1.0f, +1.0f] to signed 16-bit int16. */
    fun packAxis16(normalized: Float): Short {
        val clamped = normalized.coerceIn(-1.0f, 1.0f)
        val scaled = if (clamped >= 0f) {
            (clamped * 32767.0f + 0.5f).toInt()
        } else {
            (clamped * 32768.0f - 0.5f).toInt()
        }
        return scaled.coerceIn(-32768, 32767).toShort()
    }
}
