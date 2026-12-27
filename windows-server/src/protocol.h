#pragma once

#include <cstddef>
#include <cstdint>

namespace apexpad {

// ============================================================================
// ApexPad v2 Ultra-Low-Latency Binary Wire Protocol (Little-Endian, Packed)
// Identical byte layout shared between Windows C++ Server and Android Client.
// ============================================================================

inline constexpr uint16_t kDefaultServerPort = 27015;
inline constexpr uint16_t kDefaultDsuPort    = 26760;
inline constexpr uint16_t kDefaultF1UdpPort  = 20777;
inline constexpr uint16_t kDefaultForzaPort  = 5300;
inline constexpr uint8_t  kProtocolVersion   = 2;
inline constexpr uint8_t  kProtocolMajor     = 2;
inline constexpr uint8_t  kProtocolMinor     = 8;
inline constexpr uint8_t  kMaxPlayerSlots    = 4;
inline constexpr uint32_t kFailsafeTimeoutMs = 300;
inline constexpr uint32_t kSlotReleaseMs     = 10000;

// Packet type discriminators (first byte of every datagram / TCP frame)
inline constexpr uint8_t kPacketTypeController   = 0x01; // Client -> Server (32 B)
inline constexpr uint8_t kPacketTypeMouse        = 0x02; // Client -> Server (16 B)
inline constexpr uint8_t kPacketTypeHaptic       = 0x03; // Server -> Client (8 B)
inline constexpr uint8_t kPacketTypeHeartbeat    = 0x04; // Bidirectional    (16 B)
inline constexpr uint8_t kPacketTypeKeyboard     = 0x05; // Client -> Server (16 B)
inline constexpr uint8_t kPacketTypeKeyboardAck  = 0x06; // Server -> Client (8 B)
inline constexpr uint8_t kPacketTypeClipboard    = 0x07; // Bidirectional    (12 + payload_len B)
inline constexpr uint8_t kPacketTypeRemoteAction = 0x08; // Bidirectional    (12 B: action + mic state ACK)
inline constexpr uint8_t kPacketTypeClipboardAck = 0x09; // Bidirectional    (8 B: transfer_id + chunk_index)
inline constexpr uint8_t kPacketTypeActionMacro  = 0x0A; // Client -> Server (12 + payload_len B, <=512 B)
inline constexpr uint8_t kPacketTypeSysTelemetry = 0x0B; // Server -> Client (48 B: live PC hardware + FPS telemetry)
inline constexpr uint8_t kPacketTypeProfileHint  = 0x0C; // Server -> Client (40 B: auto-profile switch hint)
inline constexpr uint8_t kPacketTypeMacroAck     = 0x0D; // Server -> Client (8 B: reliable ACK for 0x0A)
inline constexpr uint8_t kPacketTypeSysSpecs     = 0x0E; // Server -> Client (256 B: static PC hardware/OS specs + active app)
inline constexpr uint8_t kPacketTypePairing      = 0x0F; // Bidirectional    (96 B: device pairing & key handshake)
inline constexpr uint8_t kPacketTypeRacingTel    = 0x10; // Server -> Client (24 B: live F1/Forza racing telemetry)
inline constexpr uint8_t kPacketTypeConfigSync   = 0x11; // Bidirectional    (12 + payload_len B: chunked .sfr/.apexpad/Deck sync)
inline constexpr uint8_t kPacketTypeConfigSyncAck= 0x12; // Bidirectional    (8 B: ACK for 0x11 chunk)
inline constexpr uint8_t kPacketTypeAudioControl = 0x13; // Bidirectional    (48 B: opt-in audio consent, source select, config, leave chime, PTT)
inline constexpr uint8_t kPacketTypeAudioFrame   = 0x14; // Bidirectional    (16 + payload_len B: 10ms IMA-ADPCM audio / PTT voice frame, <=1024 B)
inline constexpr uint8_t kPacketTypeAudioClock   = 0x15; // Bidirectional    (32 B: 4-timestamp NTP-style audio clock sync)
inline constexpr uint8_t kPacketTypeCapability   = 0x16; // Bidirectional    (64 B: protocol major/minor, feature bitmask, PC primary MAC for WOL)
inline constexpr uint8_t kPacketTypeSystemState  = 0x17; // Server -> Client (128 B: live mic/speaker/media/power/sleep state for Two-Way Deck)
inline constexpr uint8_t kPacketTypeMirrorCtrl   = 0x18; // Bidirectional    (48 B: Smart Window Mirror list/start/stop/IDR/touch)
inline constexpr uint8_t kPacketTypeMirrorFrame  = 0x19; // Server -> Client (20 + payload_len B: chunked hardware H.264 NAL video, <=1400 B)
inline constexpr uint8_t kPacketTypePowerCtrl    = 0x1A; // Bidirectional    (32 B: Sleep Timer set/cancel/sleep-now & ACK)
inline constexpr uint8_t kPacketTypeConnectedRoster = 0x1B; // Server/Host -> All (216 B: shared connected devices + decoupled network_host_id & authority_device_id)
inline constexpr uint8_t kPacketTypeAuthorityGame   = 0x1C; // Bidirectional    (64 B: SipHash-2-4 auth peer disconnect, direct transfer & Dice/RPS mini-games)
inline constexpr uint8_t kPacketTypeAudioProcess    = 0x1D; // Bidirectional    (504 B: Per-App Windows Audio Capture list/select, SipHash 0xAA auth)
inline constexpr uint8_t kPacketTypeAuthEnvelope = 0xAA; // Bidirectional    (8B hdr + inner + 8B SipHash-2-4 tag)
inline constexpr uint8_t kPacketTypeDiscoveryReq = 0xF0; // Client -> Broadcast (8 B)
inline constexpr uint8_t kPacketTypeDiscoveryRsp = 0xF1; // Server -> Client (48 B)

// Discovery magic bytes: "APXP"
inline constexpr uint8_t kDiscoveryMagic[4] = {'A', 'P', 'X', 'P'};

// IMU fixed-point scaling constants (shared by Android encoder and DSU server)
inline constexpr float kGyroScaleLsbPerDps = 16.0f;
inline constexpr float kAccelScaleLsbPerG  = 4096.0f;

// Controller digital button bitmask (uint16_t, 16 buttons total)
enum ButtonBit : uint16_t {
    kBtnCross    = 1u << 0,  // Cross / A
    kBtnCircle   = 1u << 1,  // Circle / B
    kBtnSquare   = 1u << 2,  // Square / X
    kBtnTriangle = 1u << 3,  // Triangle / Y
    kBtnDpadUp   = 1u << 4,
    kBtnDpadDown = 1u << 5,
    kBtnDpadLeft = 1u << 6,
    kBtnDpadRight= 1u << 7,
    kBtnL1       = 1u << 8,  // L1 / LB
    kBtnR1       = 1u << 9,  // R1 / RB
    kBtnL3       = 1u << 10, // Left Stick Click
    kBtnR3       = 1u << 11, // Right Stick Click
    kBtnCreate   = 1u << 12, // Create / Share / Back
    kBtnOptions  = 1u << 13, // Options / Start
    kBtnPs       = 1u << 14, // PS / Guide
    kBtnTouchpad = 1u << 15  // DualSense Touchpad Click
};

// Mouse button bitmask (uint8_t)
enum MouseButtonBit : uint8_t {
    kMouseBtnLeft   = 1u << 0,
    kMouseBtnRight  = 1u << 1,
    kMouseBtnMiddle = 1u << 2
};

// Requested / active emulation mode values for HeartbeatPacket
enum EmulationModeRequest : uint8_t {
    kEmuModeKeep    = 0,
    kEmuModeDs4     = 1,
    kEmuModeXbox360 = 2
};

// HapticFeedbackPacket.flags bits
inline constexpr uint8_t kHapticFlagModeXbox360 = 1u << 0; // 0 = DS4, 1 = Xbox360

// HeartbeatPacket battery_info & transport_flags constants
inline constexpr uint8_t kBatteryPercentMask    = 0x7Fu;
inline constexpr uint8_t kBatteryChargingBit    = 0x80u;
inline constexpr uint8_t kBatteryUnknown        = 127u;
inline constexpr uint8_t kTransportFlagUsb           = 1u << 0; // bit 0: 1 = USB, 0 = Wi-Fi
inline constexpr uint8_t kTransportFlagElevated      = 1u << 1; // bit 1: 1 = PC Server running as Admin (UAC)
inline constexpr uint8_t kTransportFlagMonitorSub    = 1u << 2; // bit 2: 1 = Client subscribed to PC Monitor telemetry
inline constexpr uint8_t kTransportFlagMonitor2Hz    = 1u << 3; // bit 3: 1 = Request 2 Hz monitor rate (0 = 1 Hz)
inline constexpr uint8_t kTransportFlagRacingSub     = 1u << 4; // bit 4: 1 = Client in F1 Mode requesting Racing Telemetry
inline constexpr uint8_t kTransportFlagAuthRequired  = 1u << 5; // bit 5: Server enforces LAN pairing/auth
inline constexpr uint8_t kTransportFlagAuthenticated = 1u << 6; // bit 6: Current session/endpoint is authenticated

// KeyboardEventPacket event_kind values
enum KeyboardEventKind : uint8_t {
    kKeyEventDown                  = 0, // Press & hold hardware key
    kKeyEventUp                    = 1, // Release hardware key
    kKeyEventTap                   = 2, // Atomic press + release (handles temporary modifiers)
    kKeyEventUnicodeChar           = 3, // Layout-independent UTF-16 code unit (KEYEVENTF_UNICODE)
    kKeyEventReleaseAll            = 4, // Fail-safe: release every held key & modifier immediately
    kKeyEventRequestAdminElevation = 5  // On-demand UAC elevation request for Admin typing
};

// KeyboardEventPacket modifiers bitmask (uint8_t)
enum KeyboardModifierBit : uint8_t {
    kModLCtrl  = 1u << 0, // 0x01
    kModLShift = 1u << 1, // 0x02
    kModLAlt   = 1u << 2, // 0x04
    kModLWin   = 1u << 3, // 0x08
    kModRCtrl  = 1u << 4, // 0x10
    kModRShift = 1u << 5, // 0x20
    kModRAlt   = 1u << 6, // 0x40
    kModRWin   = 1u << 7  // 0x80
};

// KeyboardEventPacket flags bitmask (uint16_t)
enum KeyboardFlagBit : uint16_t {
    kKeyFlagUseScancode = 1u << 0,
    kKeyFlagExtendedKey = 1u << 1,
    kKeyFlagIsRepeat    = 1u << 2
};

// Source of an on-demand Windows UAC elevation request
enum class ElevationTrigger : uint8_t {
    TypingPassive = 0, // Ordinary keystroke while not elevated (suppressed after decline to avoid spam)
    PhoneRequest  = 1, // Explicit 0x05 REQUEST_ADMIN_ELEVATION sent from phone (re-prompts after decline!)
    Manual        = 2  // Explicit button click (PC "Run as Admin" or phone "Admin" button)
};

// ClipboardChunkHeader (0x07) constants & flags
inline constexpr uint16_t kClipboardMaxChunkPayload = 1024;
inline constexpr uint32_t kClipboardMaxTotalBytes   = 65536; // Hard 64 KB cap per transfer
inline constexpr uint16_t kClipboardMaxChunks       = 64;
inline constexpr uint16_t kClipboardFlagPcToPhone   = 1u << 0;
inline constexpr uint16_t kClipboardFlagPhoneToPc   = 1u << 1;
inline constexpr uint16_t kClipboardFlagAutoSync    = 1u << 2;

// RemoteActionPacket (0x08) action IDs & reply state flags
enum RemoteActionId : uint8_t {
    kRemoteQueryMicState      = 0,
    kRemoteVolUp              = 1,
    kRemoteVolDown            = 2,
    kRemoteVolMute            = 3,
    kRemoteMediaPlayPause     = 4,
    kRemoteMediaNext          = 5,
    kRemoteMediaPrev          = 6,
    kRemoteMediaStop          = 7,
    kRemoteMicMuteToggle      = 8,
    kRemoteSlideNext          = 9,
    kRemoteSlidePrev          = 10,
    kRemoteSlideStart         = 11, // F5
    kRemoteSlideStartCurrent  = 12, // Shift+F5
    kRemoteSlideExit          = 13, // Esc
    kRemoteSlideBlackScreen   = 14, // B
    kRemoteScreenshotClip     = 15, // Win+Shift+S
    kRemoteLockPc             = 16, // LockWorkStation()
    kRemoteToggleDesktop      = 17  // Win+D
};

inline constexpr uint8_t kRemoteStateMicMuted     = 1u << 0;
inline constexpr uint8_t kRemoteStateMicValid     = 1u << 1;
inline constexpr uint8_t kRemoteStateActionFailed = 1u << 2;
inline constexpr uint8_t kRemoteStateUipiBlocked  = 1u << 3;
inline constexpr uint8_t kRemoteStateSpeakerMuted = 1u << 4;
inline constexpr uint8_t kRemoteStateSpeakerValid = 1u << 5;

// SystemTelemetryPacket (0x0B) flags & sentinels
inline constexpr uint8_t  kTelemetryTempUnavailable  = 255u;
inline constexpr uint16_t kTelemetryFpsUnavailable   = 0xFFFFu;
inline constexpr uint8_t  kTelemetryByteUnavailable  = 255u;
inline constexpr uint8_t  kTelemetryFlagGpuNvidia    = 1u << 0;
inline constexpr uint8_t  kTelemetryFlagCpuTempOk    = 1u << 1;
inline constexpr uint8_t  kTelemetryFlagGpuTempOk    = 1u << 2;
inline constexpr uint8_t  kTelemetryFlagSubscribed   = 1u << 3;
// SystemTelemetryPacket.extra_flags bits (v2.4 live FPS & frametime)
inline constexpr uint8_t  kTelemetryExtraFpsValid           = 1u << 0;
inline constexpr uint8_t  kTelemetryExtraFpsRtss            = 1u << 1;
inline constexpr uint8_t  kTelemetryExtraFpsEtw             = 1u << 2;
inline constexpr uint8_t  kTelemetryExtraFpsNeedsAdminOrRtss= 1u << 3;
inline constexpr uint8_t  kTelemetryExtraFpsRacing          = 1u << 4;

// ActiveProfileHintPacket (0x0C) target_mode & flags
enum ProfileHintTargetMode : uint8_t {
    kHintModeNoChange   = 0,
    kHintModeController = 1,
    kHintModeRacing     = 2,
    kHintModeTrackpad   = 3,
    kHintModeKeyboard   = 4,
    kHintModeMonitor    = 5,
    kHintModeStreamDeck = 6
};
inline constexpr uint8_t kProfileHintFlagAutoSwitch = 1u << 0;

// ActionMacroHeader (0x0A) action_type, limits & ActionMacroAckPacket (0x0D) flags
enum MacroActionType : uint8_t {
    kMacroLaunchAppOrUrl     = 1, // Executes ONLY locally allowlisted paths/URLs
    kMacroTimedKeySequence   = 2, // Compact steps: KEY_DOWN:LCTRL;KEY_TAP:C;DELAY_MS:120;KEY_UP:LCTRL
    kMacroTypeTextSnippet    = 3, // UTF-8 text snippet via KEYEVENTF_UNICODE
    kMacroMediaSystemAction  = 4  // MediaHandler action ID or name
};
inline constexpr uint16_t kMacroMaxPayloadBytes  = 512;
inline constexpr uint8_t  kMacroAckFlagAccepted  = 1u << 0;
inline constexpr uint8_t  kMacroAckFlagBlocked   = 1u << 1;

// PairingHandshakePacket (0x0F, 96 B) stages & flags (v2.5 Part 1)
enum PairingStage : uint8_t {
    kPairStageRequest   = 0,
    kPairStageChallenge = 1,
    kPairStageApproved  = 2,
    kPairStageRejected  = 3,
    kPairStageUnpair    = 4
};
inline constexpr uint8_t kPairFlagViaQrPreauth = 1u << 0;
inline constexpr uint8_t kPairFlagRequireAuth  = 1u << 1;
inline constexpr uint8_t kPairFlagReauthProof  = 1u << 2;

// Authenticated Envelope (0xAA) limits (v2.5 Part 1)
inline constexpr uint16_t kAuthMaxInnerBytes = 1152;
inline constexpr std::size_t kAuthTagBytes   = 8;

// RacingTelemetryPacket (0x10, 24 B) flags (v2.5 Part 2)
inline constexpr uint8_t kRacingFlagTelemetryActive = 1u << 0;
inline constexpr uint8_t kRacingFlagDrsActive       = 1u << 1;
inline constexpr uint8_t kRacingFlagDrsAvailable    = 1u << 2;
inline constexpr uint8_t kRacingFlagShiftPoint      = 1u << 3;
inline constexpr uint8_t kRacingFlagPitLimiter      = 1u << 4;

// ConfigSyncChunkHeader (0x11) limits & flags (v2.5 Part 4)
inline constexpr uint16_t kConfigSyncMaxChunkPayload = 1024;
inline constexpr uint32_t kConfigSyncMaxTotalBytes   = 65536;
inline constexpr uint16_t kConfigSyncMaxChunks       = 64;
inline constexpr uint16_t kConfigSyncFlagPcToPhone   = 1u << 0;
inline constexpr uint16_t kConfigSyncFlagPhoneToPc   = 1u << 1;
inline constexpr uint16_t kConfigSyncFlagStreamDeck  = 1u << 2;
inline constexpr uint16_t kConfigSyncFlagFullBundle  = 1u << 3;

inline constexpr uint8_t packBatteryInfo(uint8_t percent, bool charging) noexcept {
    uint8_t clamped = (percent > 100u && percent != kBatteryUnknown) ? 100u : percent;
    return static_cast<uint8_t>((clamped & kBatteryPercentMask) | (charging ? kBatteryChargingBit : 0u));
}

inline constexpr uint8_t unpackBatteryPercent(uint8_t batteryInfo) noexcept {
    return static_cast<uint8_t>(batteryInfo & kBatteryPercentMask);
}

inline constexpr bool unpackBatteryCharging(uint8_t batteryInfo) noexcept {
    return (batteryInfo & kBatteryChargingBit) != 0u;
}

#pragma pack(push, 1)

// 1. Client -> Server: Controller State Packet (exact size: 32 bytes)
struct ControllerStatePacket {
    uint8_t  packet_type;     // 0x01
    uint8_t  client_id;       // 1..255 session ID
    uint16_t seq_num;         // monotonic wrap-around sequence number
    uint16_t buttons_bitmask; // ButtonBit mask
    int16_t  lx;              // -32768..+32767 (left = -, right = +)
    int16_t  ly;              // -32768..+32767 (down = -, up = +)
    int16_t  rx;              // -32768..+32767 (left = -, right = +)
    int16_t  ry;              // -32768..+32767 (down = -, up = +)
    uint8_t  l2;              // 0..255 (Brake / L2)
    uint8_t  r2;              // 0..255 (Throttle / R2)
    int16_t  gyro_x;          // angular velocity X (deg/s * 16)
    int16_t  gyro_y;          // angular velocity Y (deg/s * 16)
    int16_t  gyro_z;          // angular velocity Z (deg/s * 16)
    int16_t  accel_x;         // linear acceleration X (g * 4096)
    int16_t  accel_y;         // linear acceleration Y (g * 4096)
    int16_t  accel_z;         // linear acceleration Z (g * 4096)
    uint32_t timestamp_ms;    // client monotonic timestamp (ms)
};

// 2. Client -> Server: Mouse / Trackpad Packet (exact size: 16 bytes)
struct MouseTrackpadPacket {
    uint8_t  packet_type;   // 0x02
    uint8_t  client_id;     // 1..255
    uint16_t seq_num;       // monotonic wrap-around sequence number
    int16_t  dx;            // strictly relative X delta (pixels)
    int16_t  dy;            // strictly relative Y delta (pixels)
    int8_t   scroll_y;      // two-finger vertical scroll delta
    int8_t   scroll_x;      // two-finger horizontal scroll delta
    uint8_t  mouse_buttons; // MouseButtonBit mask
    uint8_t  reserved;      // 0x00 alignment padding
    uint32_t timestamp_ms;  // client monotonic timestamp (ms)
};

// 3. Server -> Client: Haptic / Rumble & Slot Feedback Packet (exact size: 8 bytes)
struct HapticFeedbackPacket {
    uint8_t packet_type;   // 0x03
    uint8_t assigned_slot; // 1..4
    uint8_t large_motor;   // 0..255 low-frequency motor
    uint8_t small_motor;   // 0..255 high-frequency motor
    uint8_t led_r;         // 0..255 DualSense lightbar Red
    uint8_t led_g;         // 0..255 DualSense lightbar Green
    uint8_t led_b;         // 0..255 DualSense lightbar Blue
    uint8_t flags;         // bit 0: 0=DS4, 1=Xbox360
};

// 4. Bidirectional Heartbeat / Telemetry Packet (v2 exact size: 16 bytes)
struct HeartbeatPacket {
    uint8_t  packet_type;              // 0x04 (offset 0)
    uint8_t  client_id;                // 1..255 (offset 1)
    uint16_t seq_num;                  // monotonic sequence number (offset 2)
    uint8_t  requested_emulation_mode; // Req: 0=keep,1=DS4,2=Xbox360; Reply: active (1 or 2) (offset 4)
    uint8_t  assigned_slot;            // Echoed by server: 1..4 (0 if server full) (offset 5)
    uint16_t packet_loss_per_mille;    // Server-computed loss rate: 0..1000 (offset 6)
    uint32_t timestamp_ms;             // Echoed verbatim by server for RTT calculation (offset 8)
    uint16_t client_rtt_ms_x10;        // Client smoothed RTT in 0.1ms units (e.g. 16 => 1.6 ms) (offset 12)
    uint8_t  battery_info;             // bits 0..6: 0..100 (127=unknown); bit 7: 1=charging (offset 14)
    uint8_t  transport_flags;          // bit 0: 1=USB, 0=Wi-Fi; bits 1..7 reserved 0 (offset 15)
};

// 5. Client -> Server: Keyboard Event Packet (exact size: 16 bytes)
struct KeyboardEventPacket {
    uint8_t  packet_type;  // 0x05
    uint8_t  client_id;    // 1..255
    uint16_t seq_num;      // independent monotonic keyboard sequence number
    uint8_t  event_kind;   // KeyboardEventKind (0..5)
    uint8_t  modifiers;    // KeyboardModifierBit mask
    uint16_t key_code;     // Win32 VK_* OR UTF-16 code unit for UNICODE_CHAR
    uint16_t scan_code;    // PS/2 Set 1 hardware scan code
    uint16_t flags;        // KeyboardFlagBit mask
    uint32_t timestamp_ms; // monotonic client timestamp (ms)
};

// 6. Server -> Client: Keyboard ACK Packet (exact size: 8 bytes)
struct KeyboardAckPacket {
    uint8_t  packet_type;  // 0x06
    uint8_t  client_id;    // echoed client_id
    uint16_t ack_seq_num;  // echoed seq_num of received 0x05 packet
    uint32_t timestamp_ms; // echoed timestamp_ms
};

// 7. Bidirectional: Chunked UTF-8 Clipboard Header (exact size: 12 bytes + payload_len bytes UTF-8)
struct ClipboardChunkHeader {
    uint8_t  packet_type;  // 0x07
    uint8_t  client_id;    // 1..255 (or 0 from server)
    uint16_t transfer_id;  // monotonic transfer ID
    uint16_t chunk_index;  // 0 .. total_chunks - 1
    uint16_t total_chunks; // 1 .. 64
    uint16_t payload_len;  // 0 .. 1024
    uint16_t flags;        // kClipboardFlag*
};

// 8. Bidirectional: Media / Presentation Remote Action & Mic-State Reply (exact size: 12 bytes)
struct RemoteActionPacket {
    uint8_t  packet_type;  // 0x08
    uint8_t  client_id;    // 1..255
    uint16_t seq_num;      // monotonic sequence for duplicate suppression & ACK
    uint8_t  action_id;    // RemoteActionId (0..17)
    uint8_t  state_flags;  // Reply: bit 0 = mic muted, bit 1 = mic state valid
    uint16_t reserved;     // 0
    uint32_t timestamp_ms; // echoed timestamp_ms
};

// 9. Bidirectional: Clipboard Chunk ACK (exact size: 8 bytes)
struct ClipboardAckPacket {
    uint8_t  packet_type;  // 0x09
    uint8_t  client_id;    // 1..255
    uint16_t transfer_id;  // echoed transfer_id
    uint16_t chunk_index;  // echoed chunk_index
    uint16_t flags;        // echoed flags
};

// 10. Client -> Server: Stream Deck / Timed Action Macro Header (12 bytes + 0..512 B UTF-8 payload)
struct ActionMacroHeader {
    uint8_t  packet_type;  // 0x0A
    uint8_t  client_id;    // 1..255
    uint16_t seq_num;      // monotonic macro sequence for ACK & duplicate suppression
    uint8_t  action_type;  // MacroActionType (1..4)
    uint8_t  flags;        // 0
    uint16_t payload_len;  // 0..512 bytes UTF-8
    uint32_t timestamp_ms; // monotonic client timestamp
};

// 11. Server -> Client: Live PC Hardware & FPS Telemetry (v2.4 exact size: 48 bytes)
struct SystemTelemetryPacket {
    uint8_t  packet_type;       // 0x0B (offset 0)
    uint8_t  client_id;         // target client_id (0..255) (offset 1)
    uint16_t seq_num;           // monotonic sample sequence (offset 2)
    uint8_t  cpu_usage_pct;     // 0..100 (offset 4)
    uint8_t  cpu_temp_c;        // 0..125, 255=unavailable (offset 5)
    uint16_t cpu_clock_mhz;     // current CPU frequency (MHz) (offset 6)
    uint8_t  gpu_usage_pct;     // 0..100 (offset 8)
    uint8_t  gpu_temp_c;        // 0..125, 255=unavailable (offset 9)
    uint16_t gpu_clock_mhz;     // GPU graphics clock (MHz) (offset 10)
    uint16_t gpu_vram_used_mb;  // VRAM used (MB) (offset 12)
    uint16_t gpu_vram_total_mb; // VRAM total (MB) (offset 14)
    uint8_t  ram_usage_pct;     // 0..100 (offset 16)
    uint8_t  disk_usage_pct;    // 0..100 (OS drive active/used %) (offset 17)
    uint16_t ram_used_mb;       // RAM used (MB) (offset 18)
    uint16_t ram_total_mb;      // RAM total (MB) (offset 20)
    uint16_t net_down_kbps;     // Network download KB/s (offset 22)
    uint16_t net_up_kbps;       // Network upload KB/s (offset 24)
    uint16_t power_watts_x10;   // GPU/system power in 0.1W units (0 if unavailable) (offset 26)
    uint32_t uptime_sec;        // OS uptime in seconds (offset 28)
    uint32_t timestamp_ms;      // server monotonic timestamp (ms) (offset 32)
    uint8_t  flags;             // kTelemetryFlag* (offset 36)
    uint8_t  reserved[3];       // 0 (offset 37..39)
    uint16_t fps_x10;           // Live foreground FPS * 10 (0xFFFF = N/A) (offset 40)
    uint16_t frametime_ms_x10;  // Frame time in 0.1 ms units (0xFFFF = N/A) (offset 42)
    uint8_t  cpu_power_watts;   // CPU package watts (255 = N/A) (offset 44)
    uint8_t  gpu_fan_pct;       // GPU fan speed % (255 = N/A) (offset 45)
    uint8_t  extra_flags;       // kTelemetryExtraFps* (offset 46)
    uint8_t  reserved2;         // 0 (offset 47)
};

// 12. Server -> Client: Foreground App Auto-Profile Switch Hint (exact size: 40 bytes)
struct ActiveProfileHintPacket {
    uint8_t packet_type;      // 0x0C
    uint8_t target_mode;      // ProfileHintTargetMode (0..6)
    uint8_t emulation_mode;   // 0=NoChange, 1=DS4, 2=Xbox360
    uint8_t flags;            // kProfileHintFlagAutoSwitch
    char    profile_name[36]; // null-terminated UTF-8 profile name
};

// 13. Server -> Client: Action Macro Reliable ACK (exact size: 8 bytes)
struct ActionMacroAckPacket {
    uint8_t  packet_type;  // 0x0D
    uint8_t  client_id;    // echoed client_id
    uint16_t ack_seq_num;  // echoed seq_num of 0x0A
    uint8_t  status_flags; // kMacroAckFlag*
    uint8_t  reserved[3];  // 0
};

// 14. Server -> Client: Static PC Hardware/Software Specs + Active App (v2.4 exact size: 256 bytes)
struct SystemSpecsPacket {
    uint8_t  packet_type;    // 0x0E (offset 0)
    uint8_t  client_id;      // target client_id (offset 1)
    uint16_t seq_num;        // monotonic spec sequence (offset 2)
    char     cpu_name[64];   // null-terminated UTF-8 CPU model (offset 4)
    char     gpu_name[64];   // null-terminated UTF-8 GPU model (offset 68)
    char     ram_spec[32];   // e.g. "12 GB DDR5 4800" (offset 132)
    char     os_name[48];    // e.g. "Windows 11 Pro 24H2" (offset 164)
    char     active_app[40]; // current foreground executable/app (offset 212)
    uint16_t cpu_cores;      // physical core count (offset 252)
    uint16_t cpu_threads;    // logical thread count (offset 254)
};

// 15. Bidirectional: Device Pairing & Key Handshake (v2.5 exact size: 96 bytes)
struct PairingHandshakePacket {
    uint8_t  packet_type;         // 0x0F (offset 0)
    uint8_t  client_id;           // session ID 1..255 (offset 1)
    uint16_t seq_num;             // handshake seq / nonce (offset 2)
    uint8_t  stage;               // PairingStage (0..4) (offset 4)
    uint8_t  flags;               // kPairFlag* (offset 5)
    uint8_t  device_id[16];       // persistent 128-bit Android device UUID (offset 6)
    char     device_name[32];     // null-terminated UTF-8 phone model (offset 22)
    uint8_t  token_or_key[32];    // QR secret / re-auth proof / issued 128-bit key (offset 54)
    uint8_t  verification_code[6];// 6-digit ASCII PIN e.g. "482910" (offset 86)
    uint8_t  reserved[4];         // 0 (offset 92..95 -> exact 96 bytes)
};

// 16. Server -> Client: Live F1 / Forza Racing Telemetry (v2.5 exact size: 24 bytes)
struct RacingTelemetryPacket {
    uint8_t  packet_type;          // 0x10 (offset 0)
    uint8_t  client_id;            // target client_id (offset 1)
    uint16_t seq_num;              // monotonic sequence (offset 2)
    uint16_t speed_kmh;            // km/h (offset 4)
    int8_t   gear;                 // -1=R, 0=N, 1..8 (offset 6)
    uint8_t  rev_lights_pct;       // 0..100 (offset 7)
    uint16_t rpm;                  // current engine RPM (offset 8)
    uint16_t max_rpm;              // redline RPM (offset 10)
    uint8_t  kerb_intensity;       // 0..255 surface rumble/kerb (offset 12)
    uint8_t  wheel_lock_intensity; // 0..255 front wheel lockup (offset 13)
    uint8_t  flags;                // kRacingFlag* (offset 14)
    uint8_t  reserved[5];          // 0 (offset 15..19)
    uint32_t timestamp_ms;         // server monotonic timestamp (offset 20)
};

// 17. Bidirectional: Chunked Config / Stream Deck Sync Header (v2.5: 12B header + 0..1024B UTF-8 JSON)
struct ConfigSyncChunkHeader {
    uint8_t  packet_type;  // 0x11
    uint8_t  client_id;    // 1..255 (or 0 from server)
    uint16_t transfer_id;  // monotonic transfer ID
    uint16_t chunk_index;  // 0 .. total_chunks - 1
    uint16_t total_chunks; // 1 .. 64
    uint16_t payload_len;  // 0 .. 1024
    uint16_t flags;        // kConfigSyncFlag*
};

// 18. Bidirectional: Config Sync Chunk ACK (v2.5 exact size: 8 bytes)
struct ConfigSyncAckPacket {
    uint8_t  packet_type;  // 0x12
    uint8_t  client_id;    // 1..255
    uint16_t transfer_id;  // echoed transfer_id
    uint16_t chunk_index;  // echoed chunk_index
    uint16_t flags;        // echoed flags
};

// Audio Broadcast v2.6 limits, commands, states & flags (0x13, 0x14, 0x15)
inline constexpr uint16_t kAudioDefaultSampleRateHz = 48000;
inline constexpr uint16_t kAudioDefaultFrameSamples = 480;   // 10 ms @ 48 kHz
inline constexpr uint16_t kAudioMaxFramePayload     = 1024;  // Fits comfortably inside single MTU
inline constexpr int16_t  kAudioMinSyncOffsetMs     = -150;
inline constexpr int16_t  kAudioMaxSyncOffsetMs     = 150;
inline constexpr uint8_t  kAudioDeviceIdPc          = 0;
inline constexpr uint8_t  kAudioDeviceIdAll         = 0xFF;

enum AudioControlCommand : uint8_t {
    kAudioCmdInviteReceiver       = 0,  // Host invites a device to receive live audio (requires opt-in)
    kAudioCmdAcceptReceiver       = 1,  // Participant explicitly approves receiving audio
    kAudioCmdDeclineReceiver      = 2,  // Participant declines or leaves broadcast
    kAudioCmdRequestSource        = 3,  // Host requests a specific device to become Reference Source
    kAudioCmdAcceptSource         = 4,  // Selected device approves sharing its audio
    kAudioCmdDeclineSource        = 5,  // Selected device declines sharing its audio
    kAudioCmdStopBroadcast        = 6,  // Host stops broadcast globally or revokes a specific device
    kAudioCmdSetReceiverConfig    = 7,  // Volume 0..100, sync offset -150..+150ms, buffer preset, mute local
    kAudioCmdSourceStatusUpdate   = 8,  // Live VU level 0..100, DRM silence flag, active source ID
    kAudioCmdHostRoomAnnounce     = 9,  // Lightweight UDP beacon for standalone Phone Hotspot discovery
    kAudioCmdParticipantLeftNotify = 10, // Glitch-free leave chime trigger + Top-Right alert pill
    kAudioCmdPttActive            = 11  // Push-to-Talk intercom active/inactive indicator (v2.7)
};

enum AudioParticipantState : uint8_t {
    kAudioStateIdle          = 0,
    kAudioStateInvited       = 1,
    kAudioStateAccepted      = 2,
    kAudioStateDeclined      = 3,
    kAudioStateSourcePending = 4,
    kAudioStateSourceActive  = 5
};

enum AudioControlFlag : uint8_t {
    kAudioFlagEnabled               = 1u << 0,
    kAudioFlagMuteLocalSource       = 1u << 1,
    kAudioFlagStandaloneHotspotHost = 1u << 2,
    kAudioFlagUltraLowLatencyHp     = 1u << 3, // 20 ms Headphone Ultra-Low-Latency preset
    kAudioFlagDrmSilentDetected     = 1u << 4,
    kAudioFlagStereo                = 1u << 5,
    kAudioFlagBufferBalanced40ms    = 1u << 6
};

enum AudioCodecFlag : uint8_t {
    kAudioCodecImaAdpcm      = 1u << 0,
    kAudioCodecStereo        = 1u << 1,
    kAudioCodecSilenceFrame  = 1u << 2,
    kAudioCodecPttVoiceFrame = 1u << 3  // v2.7: 48 kHz mono 10ms PTT intercom voice frame (~244 B)
};

// 20. Bidirectional: Audio Broadcast Control, Opt-In Consent & Leave Chime Packet (v2.6 exact size: 48 bytes)
struct AudioControlPacket {
    uint8_t  packet_type;       // 0x13 (offset 0)
    uint8_t  sender_id;         // 0 = PC/Host, 1..255 = client/slot (offset 1)
    uint16_t seq_num;           // monotonic control sequence (offset 2)
    uint8_t  command;           // AudioControlCommand 0..10 (offset 4)
    uint8_t  target_device_id;  // 0 = PC, 1..4 = slot, 0xFF = ALL (offset 5)
    uint8_t  volume_pct;        // 0..100 (offset 6)
    uint8_t  vu_level_pct;      // 0..100 (offset 7)
    int16_t  sync_offset_ms;    // -150..+150 ms (offset 8)
    uint16_t sample_rate_hz;    // 48000 (offset 10)
    uint8_t  flags;             // AudioControlFlag bitmask (offset 12)
    uint8_t  participant_state; // AudioParticipantState 0..5 (offset 13)
    uint8_t  reserved[2];       // 0, 0 (offset 14..15)
    char     label[32];         // null-terminated UTF-8 room or device display name (offset 16..47)
};

// 21. Bidirectional: 10ms IMA-ADPCM Audio Frame Header (v2.6: 16B header + payload_len <= 1024 B)
struct AudioFramePacketHeader {
    uint8_t  packet_type;       // 0x14 (offset 0)
    uint8_t  source_id;         // 0 = PC, 1..255 = client/slot (offset 1)
    uint16_t seq_num;           // monotonic audio frame sequence (offset 2)
    uint8_t  codec_flags;       // AudioCodecFlag bitmask (offset 4)
    uint8_t  channels;          // 1 or 2 (offset 5)
    uint16_t frame_samples;     // 480 samples/channel = 10ms @ 48kHz (offset 6)
    uint32_t host_timestamp_us; // monotonic microsecond clock on active Host (offset 8)
    uint16_t payload_len;       // exact payload byte length <= 1024 (offset 12)
    uint16_t flags;             // reserved / extra flags (offset 14)
};

// 22. Bidirectional: 4-Timestamp NTP-Style Audio Clock Sync Packet (v2.6 exact size: 32 bytes)
struct AudioClockSyncPacket {
    uint8_t  packet_type;    // 0x15 (offset 0)
    uint8_t  client_id;      // 1..255 (offset 1)
    uint16_t seq_num;        // probe sequence (offset 2)
    uint32_t reserved_flags; // 0 (offset 4)
    uint64_t client_t1_us;   // client send timestamp us (offset 8)
    uint64_t host_rx_t2_us;  // host receive timestamp us (offset 16)
    uint64_t host_tx_t3_us;  // host reply timestamp us (offset 24)
};

// ============================================================================
// SFR v2.7 Protocol Packets (0x16 .. 0x1A)
// ============================================================================

// Feature capability bitmask for CapabilityHandshakePacket (0x16)
inline constexpr uint64_t kCapAudioBroadcast  = 1ULL << 0;
inline constexpr uint64_t kCapPttIntercom     = 1ULL << 1;
inline constexpr uint64_t kCapWindowMirror    = 1ULL << 2;
inline constexpr uint64_t kCapTwoWayDeck      = 1ULL << 3;
inline constexpr uint64_t kCapRacingTelemetry = 1ULL << 4;
inline constexpr uint64_t kCapSipHashAuth     = 1ULL << 5;
inline constexpr uint64_t kCapSleepWol        = 1ULL << 6;
inline constexpr uint64_t kCapSystemMonitor   = 1ULL << 7;
inline constexpr uint64_t kCapAuthorityMiniGames = 1ULL << 8;
inline constexpr uint64_t kCapLocalOnlyHotspot   = 1ULL << 9;
inline constexpr uint64_t kSfrV27AllCapabilities =
    kCapAudioBroadcast | kCapPttIntercom | kCapWindowMirror | kCapTwoWayDeck |
    kCapRacingTelemetry | kCapSipHashAuth | kCapSleepWol | kCapSystemMonitor;
inline constexpr uint64_t kSfrV28AllCapabilities =
    kSfrV27AllCapabilities | kCapAuthorityMiniGames | kCapLocalOnlyHotspot;

inline constexpr uint8_t kPlatformWindows = 0;
inline constexpr uint8_t kPlatformAndroid = 1;

// SystemStatePacket (0x17) constants & flags
inline constexpr uint8_t kSysStateUnavailable    = 255;
inline constexpr uint8_t kPowerPlanBalanced      = 0;
inline constexpr uint8_t kPowerPlanHighPerf      = 1;
inline constexpr uint8_t kPowerPlanPowerSaver    = 2;
inline constexpr uint8_t kPowerPlanUnknown       = 255;
inline constexpr uint8_t kSysStateFlagSleepWarn60 = 1u << 0;
inline constexpr uint8_t kSysStateFlagSmtcAvail   = 1u << 1;
inline constexpr uint8_t kSysStateFlagShutdownMode= 1u << 2;
inline constexpr uint8_t kSysStateFlagActionFailed= 1u << 3;
inline constexpr uint8_t kSysStateFlagUipiBlocked = 1u << 4;

// WindowMirrorControlPacket (0x18) commands & touch actions
enum MirrorControlCmd : uint8_t {
    kMirrorCmdListWindows     = 0,
    kMirrorCmdWindowEntry     = 1,
    kMirrorCmdStartMirror     = 2,
    kMirrorCmdStopMirror      = 3,
    kMirrorCmdRequestKeyframe = 4,
    kMirrorCmdTouchEvent      = 5,
    kMirrorCmdStatus          = 6
};

enum MirrorTouchAction : uint8_t {
    kMirrorTouchDown       = 0,
    kMirrorTouchMove       = 1,
    kMirrorTouchUp         = 2,
    kMirrorTouchScroll     = 3,
    kMirrorTouchRightClick = 4
};

// WindowMirrorFrameHeader (0x19) flags & limits
inline constexpr uint16_t kMirrorMaxChunkPayload = 1400;
inline constexpr uint8_t  kMirrorFrameFlagIdr    = 1u << 0;
inline constexpr uint8_t  kMirrorFrameFlagSpsPps = 1u << 1;
inline constexpr uint8_t  kMirrorFrameFlagJpeg   = 1u << 2; // Graceful fallback if HW H.264 unavailable

// PowerControlPacket (0x1A) commands, modes & flags
enum PowerControlCmd : uint8_t {
    kPowerCmdSetSleepTimer    = 0,
    kPowerCmdCancelSleepTimer = 1,
    kPowerCmdSleepNow         = 2,
    kPowerCmdQueryState       = 3,
    kPowerCmdAckState         = 4
};
inline constexpr uint8_t kPowerModeSleep      = 0;
inline constexpr uint8_t kPowerModeShutdown   = 1;
inline constexpr uint8_t kPowerFlagTimerActive= 1u << 0;
inline constexpr uint8_t kPowerFlagWarning60s = 1u << 1;
inline constexpr uint8_t kPowerFlagFailed     = 1u << 2;

// 23. Bidirectional: Protocol Capability Negotiation & WOL MAC Handshake (v2.7 exact size: 64 bytes)
struct CapabilityHandshakePacket {
    uint8_t  packet_type;         // 0x16 (offset 0)
    uint8_t  client_id;           // 1..255 (offset 1)
    uint16_t seq_num;             // (offset 2)
    uint8_t  protocol_major;      // 2 (offset 4)
    uint8_t  protocol_minor;      // 7 (offset 5)
    uint8_t  platform_type;       // 0=Windows, 1=Android (offset 6)
    uint8_t  flags;               // bit 0: is_reply (offset 7)
    uint64_t feature_bitmask;     // kCap* flags (offset 8..15)
    char     app_version_str[16]; // e.g. "SFR v2.7" (offset 16..31)
    uint8_t  primary_mac[6];      // Windows physical NIC MAC for WOL (offset 32..37)
    uint8_t  mac_valid;           // 1 if primary_mac is valid (offset 38)
    uint8_t  reserved[25];        // zero padding (offset 39..63)
};

// 24. Server -> Client: Live Windows System State for Two-Way Stream Deck & Remote (v2.7 exact size: 128 bytes)
struct SystemStatePacket {
    uint8_t  packet_type;         // 0x17 (offset 0)
    uint8_t  client_id;           // 0 or slot client_id (offset 1)
    uint16_t seq_num;             // monotonic state version (offset 2)
    uint8_t  mic_muted;           // 0=live, 1=muted, 255=no mic (offset 4)
    uint8_t  speaker_muted;       // 0=unmuted, 1=muted (offset 5)
    uint8_t  speaker_volume_pct;  // 0..100 (offset 6)
    uint8_t  media_playing;       // 0=stopped/paused, 1=playing (offset 7)
    uint8_t  power_plan_id;       // 0=Balanced, 1=HighPerf, 2=PowerSaver, 255=Unknown (offset 8)
    uint8_t  sleep_timer_active;  // 0/1 (offset 9)
    uint16_t sleep_remaining_sec; // countdown seconds (offset 10..11)
    uint8_t  flags;               // kSysStateFlag* (offset 12)
    uint8_t  reserved[3];         // (offset 13..15)
    char     media_title[64];     // UTF-8 active SMTC media title (offset 16..79)
    char     custom_status[48];   // UTF-8 power profile / custom status line (offset 80..127)
};

// 25. Bidirectional: Smart Window Mirror Control & Touch Packet (v2.7 exact size: 48 bytes)
struct WindowMirrorControlPacket {
    uint8_t  packet_type;   // 0x18 (offset 0)
    uint8_t  client_id;     // 1..255 (offset 1)
    uint16_t seq_num;       // (offset 2)
    uint8_t  command;       // MirrorControlCmd 0..6 (offset 4)
    uint8_t  action_or_fps; // FPS (15/30), TouchAction (0..4), or entry idx (offset 5)
    uint16_t param1;        // max_width / norm_x_u16 / total_entries (offset 6)
    uint16_t param2;        // bitrate_kbps / norm_y_u16 (offset 8)
    int16_t  scroll_delta;  // wheel delta or status code (offset 10)
    uint32_t hwnd_hash;     // stable 32-bit window identifier (offset 12)
    char     label[32];     // UTF-8 window title / exe or status message (offset 16..47)
};

// 26. Server -> Client: Smart Window Mirror Chunked H.264 Frame Header (v2.7: 20B header + <=1400B payload)
struct WindowMirrorFrameHeader {
    uint8_t  packet_type;  // 0x19 (offset 0)
    uint8_t  flags;        // kMirrorFrameFlag* (offset 1)
    uint16_t payload_len;  // <= 1400 (offset 2)
    uint32_t frame_id;     // monotonic video frame index (offset 4)
    uint16_t chunk_index;  // 0..total_chunks-1 (offset 8)
    uint16_t total_chunks; // >= 1 (offset 10)
    uint16_t width;        // active encoded width (offset 12)
    uint16_t height;       // active encoded height (offset 14)
    uint32_t timestamp_ms; // capture timestamp ms (offset 16..19)
};

// 27. Bidirectional: Remote Sleep Timer & Power Control Packet (v2.7 exact size: 32 bytes)
struct PowerControlPacket {
    uint8_t  packet_type;   // 0x1A (offset 0)
    uint8_t  client_id;     // 1..255 (offset 1)
    uint16_t seq_num;       // (offset 2)
    uint8_t  command;       // PowerControlCmd 0..4 (offset 4)
    uint8_t  mode;          // 0=SLEEP, 1=SHUTDOWN (offset 5)
    uint16_t minutes;       // 1..480 (offset 6)
    uint16_t remaining_sec; // echoed countdown sec (offset 8)
    uint8_t  flags;         // kPowerFlag* (offset 10)
    uint8_t  reserved[17];  // (offset 11..27)
    uint32_t timestamp_ms;  // (offset 28..31)
};

// ============================================================================
// SFR v2.8 Protocol Packets (0x1B .. 0x1C) — Connected Roster, Decoupled Authority & Mini-Games
// ============================================================================
inline constexpr uint8_t kMaxRosterEntries = 5; // Device 0 (PC/Host) + Slots 1..4

enum RosterDeviceType : uint8_t {
    kRosterDeviceWindowsPc    = 0,
    kRosterDeviceAndroidPhone = 1
};

enum RosterTransportKind : uint8_t {
    kRosterTransportLocal         = 0,
    kRosterTransportUsb           = 1,
    kRosterTransportWifi          = 2,
    kRosterTransportHotspotLocal  = 3,
    kRosterTransportHotspotShared = 4
};

enum RosterEntryFlag : uint8_t {
    kRosterFlagConnected     = 1u << 0,
    kRosterFlagIsAuthority   = 1u << 1,
    kRosterFlagIsNetworkHost = 1u << 2,
    kRosterFlagAudioAccepted = 1u << 3,
    kRosterFlagIsAudioSource = 1u << 4
};

enum RosterRoomModeFlag : uint8_t {
    kRoomModeLocalOnly     = 1u << 0,
    kRoomModeSharedHotspot = 1u << 1,
    kRoomModePcHub         = 1u << 2
};

struct RosterDeviceEntry {
    uint8_t  device_id;      // 0=PC/Host, 1..4=Client slot (offset 0)
    uint8_t  device_type;    // RosterDeviceType (offset 1)
    uint8_t  transport_kind; // RosterTransportKind (offset 2)
    uint8_t  flags;          // RosterEntryFlag bitmask (offset 3)
    uint8_t  battery_pct;    // 0..100, 127=unknown (offset 4)
    uint8_t  reserved;       // 0 (offset 5)
    uint16_t rtt_ms_x10;     // 0.1 ms units (offset 6..7)
    char     name[32];       // UTF-8 null-terminated device name (offset 8..39)
};

// 28. Server/Host -> All: Shared Connected Devices Roster (v2.8 exact size: 216 bytes)
struct ConnectedRosterPacket {
    uint8_t           packet_type;            // 0x1B (offset 0)
    uint8_t           sender_id;              // 0..4 (offset 1)
    uint16_t          seq_num;                // monotonic roster generation (offset 2..3)
    uint8_t           network_host_id;        // physical hotspot/hub owner (strictly decoupled!) (offset 4)
    uint8_t           authority_device_id;    // current logical Reference Authority holder (offset 5)
    uint8_t           active_audio_source_id; // 0..4 or 0xFF=none (offset 6)
    uint8_t           entry_count;            // 0..5 (offset 7)
    uint8_t           room_mode_flags;        // RosterRoomModeFlag (offset 8)
    uint8_t           reserved[3];            // (offset 9..11)
    uint32_t          timestamp_ms;           // (offset 12..15)
    RosterDeviceEntry entries[kMaxRosterEntries]; // 5 * 40 = 200 B (offset 16..215)
};

enum AuthorityGameCmd : uint8_t {
    kAuthCmdDisconnectPeer    = 0,  // Authority kicks/disconnects target_device_id
    kAuthCmdTransferDirect    = 1,  // Authority transfers authority directly (no game)
    kAuthCmdInviteGame        = 2,  // Request / broadcast AWAITING_CONSENT or start active RPS round
    kAuthCmdSubmitMove        = 3,  // Participant submits ROCK/PAPER/SCISSORS
    kAuthCmdRoundResult       = 4,  // Host broadcasts synchronized Dice rolls / RPS hands
    kAuthCmdAuthorityCommit   = 5,  // Host commits new_authority_id across all peers
    kAuthCmdActionRejected    = 6,  // Host rejects unauthorized command (e.g. non-authority caller)
    kAuthCmdAcceptGame        = 7,  // Explicit consent approval for pending Dice / RPS challenge
    kAuthCmdDeclineGame       = 8,  // Explicit consent decline for pending Dice / RPS challenge
    kAuthCmdGameCancelled     = 9,  // Host cancels pending challenge after decline (authority unchanged)
    kAuthCmdGameTimeout       = 10  // Host cancels pending challenge after 15s timeout (authority unchanged)
};

enum AuthorityGameType : uint8_t {
    kAuthGameNone = 0,
    kAuthGameDice = 1,
    kAuthGameRps  = 2
};

enum RpsMoveValue : uint8_t {
    kRpsMoveNone     = 0,
    kRpsMoveRock     = 1,
    kRpsMovePaper    = 2,
    kRpsMoveScissors = 3
};

enum AuthorityGameFlag : uint8_t {
    kAuthFlagIsTie                = 1u << 0,
    kAuthFlagAutoRematch          = 1u << 1,
    kAuthFlagRejectedNotAuthority = 1u << 2,
    kAuthFlagPeerDisconnected     = 1u << 3,
    kAuthFlagAwaitingConsent      = 1u << 4,
    kAuthFlagConsentDeclined      = 1u << 5,
    kAuthFlagConsentTimeout       = 1u << 6
};

// 29. Bidirectional: Authority Control & Graphical Mini-Game Packet (v2.8 exact size: 64 bytes, 0xAA auth)
struct AuthorityMiniGamePacket {
    uint8_t  packet_type;      // 0x1C (offset 0)
    uint8_t  sender_id;        // 0=PC/Host, 1..4=slot (offset 1)
    uint16_t seq_num;          // (offset 2..3)
    uint8_t  command;          // AuthorityGameCmd (offset 4)
    uint8_t  game_type;        // AuthorityGameType (offset 5)
    uint8_t  target_device_id; // 0..4 or 0xFF=all (offset 6)
    uint8_t  target_mask;      // bit i => device_id i participates (offset 7)
    uint16_t round_id;         // monotonic round identifier (offset 8..9)
    uint8_t  move_value;       // RpsMoveValue or 1=roll_ready (offset 10)
    uint8_t  winner_device_id; // 0..4 or 0xFF=tie/none (offset 11)
    uint8_t  flags;            // AuthorityGameFlag (offset 12)
    uint8_t  new_authority_id; // 0..4 (offset 13)
    uint8_t  results[5];       // per-device_id 0..4: Dice roll (1..6) or RPS move (1..3) (offset 14..18)
    uint8_t  reserved;         // 0 (offset 19)
    uint32_t timestamp_ms;     // (offset 20..23)
    char     label[32];        // winner display name or rejection message (offset 24..55)
    uint8_t  reserved2[8];     // (offset 56..63)
};

// ============================================================================
// SFR v2.9 Protocol Packet (0x1D) — Per-App Windows Audio Capture (WASAPI Process Loopback)
// ============================================================================
inline constexpr uint8_t kMaxAudioProcessEntries = 12;

enum AudioProcessCmd : uint8_t {
    kAudioProcCmdListApps       = 0, // Client -> PC: request active audio apps list
    kAudioProcCmdAppsSnapshot   = 1, // PC -> All: snapshot of up to 12 active apps + selected_pid
    kAudioProcCmdSelectApp      = 2, // Reference Client -> PC: select target_pid (0 = All System Audio)
    kAudioProcCmdFallbackNotice = 3  // PC -> All: target app exited or unsupported -> fell back to All System
};

enum AudioProcessFlag : uint8_t {
    kAudioProcFlagLoopbackSupported = 1u << 0, // Windows 10 20348+ / Windows 11 Process Loopback available
    kAudioProcFlagActiveFallback    = 1u << 1, // Fell back to All System Audio
    kAudioProcFlagRejectedNotAuth   = 1u << 2  // Non-Reference attempted SELECT_AUDIO_APP
};

enum AudioProcessEntryFlag : uint8_t {
    kAudioProcEntryActive   = 1u << 0,
    kAudioProcEntryMuted    = 1u << 1,
    kAudioProcEntrySelected = 1u << 2
};

struct AudioProcessEntry {
    uint32_t pid;          // 0 = All System Audio, >0 = Windows PID (offset 0..3)
    uint8_t  flags;        // AudioProcessEntryFlag (offset 4)
    uint8_t  reserved[3];  // 0 (offset 5..7)
    char     app_name[32]; // UTF-8 null-terminated friendly app name (offset 8..39)
};

// 30. Bidirectional: Per-App Audio Capture Picker & Control (v2.9 exact size: 504 bytes, 0xAA auth)
struct AudioProcessControlPacket {
    uint8_t           packet_type;  // 0x1D (offset 0)
    uint8_t           sender_id;    // 0=PC, 1..4=slot (offset 1)
    uint16_t          seq_num;      // (offset 2..3)
    uint8_t           command;      // AudioProcessCmd (offset 4)
    uint8_t           entry_count;  // 0..12 (offset 5)
    uint8_t           flags;        // AudioProcessFlag (offset 6)
    uint8_t           reserved;     // 0 (offset 7)
    uint32_t          selected_pid; // currently selected target_pid (0 = All System Audio) (offset 8..11)
    uint32_t          target_pid;   // requested target_pid for SELECT_AUDIO_APP (offset 12..15)
    uint32_t          timestamp_ms; // (offset 16..19)
    uint32_t          reserved2;    // (offset 20..23)
    AudioProcessEntry entries[kMaxAudioProcessEntries]; // 12 * 40 = 480 B (offset 24..503)
};

// 19. Bidirectional: Authenticated SipHash-2-4 Packet Envelope Header (v2.5: 8B header + inner_len B + 8B MAC tag)
struct AuthEnvelopeHeader {
    uint8_t  packet_type;  // 0xAA (offset 0)
    uint8_t  client_id;    // 1..255 (offset 1)
    uint16_t inner_len;    // exact byte length of wrapped inner packet (<= 1152) (offset 2)
    uint32_t auth_counter; // strictly monotonic anti-replay counter (offset 4)
};

// 7. Client -> LAN Broadcast: Discovery Request (exact size: 8 bytes)
struct DiscoveryRequestPacket {
    uint8_t packet_type; // 0xF0
    uint8_t magic[4];    // "APXP"
    uint8_t version;     // kProtocolVersion
    uint8_t reserved[2]; // 0, 0
};

// 6. Server -> Client: Discovery Response (exact size: 48 bytes)
struct DiscoveryResponsePacket {
    uint8_t  packet_type;      // 0xF1
    uint8_t  magic[4];         // "APXP"
    uint8_t  version;          // kProtocolVersion
    uint8_t  tcp_enabled;      // 0 or 1
    uint8_t  active_slots;     // 0..4 currently occupied
    uint16_t udp_port;         // server UDP port
    uint16_t tcp_port;         // server TCP port (ADB reverse fallback)
    uint8_t  default_emu_mode; // 1=DS4, 2=Xbox360
    uint8_t  reserved;         // 0
    char     host_name[34];    // null-terminated UTF-8 server hostname
};

#pragma pack(pop)

// Compile-time exact wire-size enforcement
static_assert(sizeof(ControllerStatePacket)   == 32, "ControllerStatePacket must be exactly 32 bytes");
static_assert(sizeof(MouseTrackpadPacket)     == 16, "MouseTrackpadPacket must be exactly 16 bytes");
static_assert(sizeof(HapticFeedbackPacket)    == 8,  "HapticFeedbackPacket must be exactly 8 bytes");
static_assert(sizeof(HeartbeatPacket)         == 16, "HeartbeatPacket must be exactly 16 bytes");
static_assert(sizeof(KeyboardEventPacket)     == 16, "KeyboardEventPacket must be exactly 16 bytes");
static_assert(sizeof(KeyboardAckPacket)       == 8,  "KeyboardAckPacket must be exactly 8 bytes");
static_assert(sizeof(ClipboardChunkHeader)    == 12, "ClipboardChunkHeader must be exactly 12 bytes");
static_assert(sizeof(RemoteActionPacket)      == 12, "RemoteActionPacket must be exactly 12 bytes");
static_assert(sizeof(ClipboardAckPacket)      == 8,  "ClipboardAckPacket must be exactly 8 bytes");
static_assert(sizeof(ActionMacroHeader)       == 12,  "ActionMacroHeader must be exactly 12 bytes");
static_assert(sizeof(SystemTelemetryPacket)   == 48,  "SystemTelemetryPacket must be exactly 48 bytes");
static_assert(sizeof(ActiveProfileHintPacket) == 40,  "ActiveProfileHintPacket must be exactly 40 bytes");
static_assert(sizeof(ActionMacroAckPacket)    == 8,   "ActionMacroAckPacket must be exactly 8 bytes");
static_assert(sizeof(SystemSpecsPacket)       == 256, "SystemSpecsPacket must be exactly 256 bytes");
static_assert(sizeof(PairingHandshakePacket)  == 96,  "PairingHandshakePacket must be exactly 96 bytes");
static_assert(sizeof(RacingTelemetryPacket)   == 24,  "RacingTelemetryPacket must be exactly 24 bytes");
static_assert(sizeof(ConfigSyncChunkHeader)   == 12,  "ConfigSyncChunkHeader must be exactly 12 bytes");
static_assert(sizeof(ConfigSyncAckPacket)     == 8,   "ConfigSyncAckPacket must be exactly 8 bytes");
static_assert(sizeof(AudioControlPacket)      == 48,  "AudioControlPacket must be exactly 48 bytes");
static_assert(sizeof(AudioFramePacketHeader)  == 16,  "AudioFramePacketHeader must be exactly 16 bytes");
static_assert(sizeof(AudioClockSyncPacket)    == 32,  "AudioClockSyncPacket must be exactly 32 bytes");
static_assert(sizeof(CapabilityHandshakePacket)== 64, "CapabilityHandshakePacket must be exactly 64 bytes");
static_assert(sizeof(SystemStatePacket)       == 128, "SystemStatePacket must be exactly 128 bytes");
static_assert(sizeof(WindowMirrorControlPacket)== 48, "WindowMirrorControlPacket must be exactly 48 bytes");
static_assert(sizeof(WindowMirrorFrameHeader) == 20,  "WindowMirrorFrameHeader must be exactly 20 bytes");
static_assert(sizeof(PowerControlPacket)      == 32,  "PowerControlPacket must be exactly 32 bytes");
static_assert(sizeof(RosterDeviceEntry)       == 40,  "RosterDeviceEntry must be exactly 40 bytes");
static_assert(sizeof(ConnectedRosterPacket)   == 216, "ConnectedRosterPacket must be exactly 216 bytes");
static_assert(sizeof(AuthorityMiniGamePacket) == 64,  "AuthorityMiniGamePacket must be exactly 64 bytes");
static_assert(sizeof(AudioProcessEntry)       == 40,  "AudioProcessEntry must be exactly 40 bytes");
static_assert(sizeof(AudioProcessControlPacket)== 504,"AudioProcessControlPacket must be exactly 504 bytes");
static_assert(sizeof(AuthEnvelopeHeader)      == 8,   "AuthEnvelopeHeader must be exactly 8 bytes");
static_assert(sizeof(DiscoveryRequestPacket)  == 8,  "DiscoveryRequestPacket must be exactly 8 bytes");
static_assert(sizeof(DiscoveryResponsePacket) == 48, "DiscoveryResponsePacket must be exactly 48 bytes");

// Signed 16-bit wrap-around sequence delta (RFC 1982 serial arithmetic).
inline constexpr int16_t seqDiff(uint16_t incoming, uint16_t last) noexcept {
    return static_cast<int16_t>(static_cast<uint16_t>(incoming - last));
}

// Lookup exact wire byte size from first byte (used by TCP stream framer & UDP validator).
inline constexpr std::size_t expectedPacketSize(uint8_t packetType) noexcept {
    switch (packetType) {
        case kPacketTypeController:   return sizeof(ControllerStatePacket);
        case kPacketTypeMouse:        return sizeof(MouseTrackpadPacket);
        case kPacketTypeHaptic:       return sizeof(HapticFeedbackPacket);
        case kPacketTypeHeartbeat:    return sizeof(HeartbeatPacket);
        case kPacketTypeKeyboard:     return sizeof(KeyboardEventPacket);
        case kPacketTypeKeyboardAck:  return sizeof(KeyboardAckPacket);
        case kPacketTypeClipboard:    return sizeof(ClipboardChunkHeader); // Variable: 12 + payload_len
        case kPacketTypeRemoteAction: return sizeof(RemoteActionPacket);
        case kPacketTypeClipboardAck: return sizeof(ClipboardAckPacket);
        case kPacketTypeActionMacro:  return sizeof(ActionMacroHeader); // Variable: 12 + payload_len
        case kPacketTypeSysTelemetry: return sizeof(SystemTelemetryPacket);
        case kPacketTypeProfileHint:  return sizeof(ActiveProfileHintPacket);
        case kPacketTypeMacroAck:     return sizeof(ActionMacroAckPacket);
        case kPacketTypeSysSpecs:     return sizeof(SystemSpecsPacket);
        case kPacketTypePairing:      return sizeof(PairingHandshakePacket);
        case kPacketTypeRacingTel:    return sizeof(RacingTelemetryPacket);
        case kPacketTypeConfigSync:   return sizeof(ConfigSyncChunkHeader); // Variable: 12 + payload_len
        case kPacketTypeConfigSyncAck:return sizeof(ConfigSyncAckPacket);
        case kPacketTypeAudioControl: return sizeof(AudioControlPacket);
        case kPacketTypeAudioFrame:   return sizeof(AudioFramePacketHeader); // Variable: 16 + payload_len
        case kPacketTypeAudioClock:   return sizeof(AudioClockSyncPacket);
        case kPacketTypeCapability:   return sizeof(CapabilityHandshakePacket);
        case kPacketTypeSystemState:  return sizeof(SystemStatePacket);
        case kPacketTypeMirrorCtrl:   return sizeof(WindowMirrorControlPacket);
        case kPacketTypeMirrorFrame:  return sizeof(WindowMirrorFrameHeader); // Variable: 20 + payload_len
        case kPacketTypePowerCtrl:       return sizeof(PowerControlPacket);
        case kPacketTypeConnectedRoster: return sizeof(ConnectedRosterPacket);
        case kPacketTypeAuthorityGame:   return sizeof(AuthorityMiniGamePacket);
        case kPacketTypeAudioProcess:    return sizeof(AudioProcessControlPacket);
        case kPacketTypeAuthEnvelope:    return sizeof(AuthEnvelopeHeader);    // Variable: 8 + inner_len + 8
        case kPacketTypeDiscoveryReq: return sizeof(DiscoveryRequestPacket);
        case kPacketTypeDiscoveryRsp: return sizeof(DiscoveryResponsePacket);
        default:                      return 0;
    }
}

} // namespace apexpad
