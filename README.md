# SFR (v2.9) — Per-App Audio, Serverless Bluetooth HID, No-ADB USB Direct/AOA, Controller, F1 Wheel, Trackpad, Keyboard, Desk Stand, Stream Deck, Window Mirror & Authority Mini-Games

**SFR** is a tactile minimalist, security-hardened, ultra-low-latency desktop + mobile companion system engineered around a **Strict 4-Color Dual-Accent Design System** (**Light: Ceramic White + Black + Turquoise `#00A6B4`** / **Dark: Obsidian Black + White + Bright Red `#FF3B47`**), a **4-Category Bottom Navigation + Circular Center Quick Action Orb**, **4 Purpose-Built Zero-GC Live Telemetry/Audio Charts**, **Shared Connected Devices Roster (`0x1B`) & Decoupled Reference Authority (`0x1C`) with Graphical Vector Dice & Rock-Paper-Scissors Mini-Games**, **Local-Only Phone Hotspot with Guest Split-Routing (Zero Host Mobile Data Shared)**, **Multi-Device Headphone Audio Broadcast + Offline PTT Intercom**, **Single-Window Hardware H.264 Smart Window Mirror**, and **SipHash-2-4 Authenticated Pairing**, turning up to **4 Android smartphones simultaneously** into:
1. **PS5 DualSense Virtual Controllers + Shooter Gyro Aiming & DSU** (Standard Mode with hybrid central touchpad, additive right-stick gyro aiming (`Off` / `L2 ADS` / `R1 Hold` / `Always On`) with **Live Input Curve Visualizer**, and live 6-axis Cemuhook DSU streaming),
2. **Physical Motion-Sensing F1 Steering Wheels** (Racing Mode — tilt/rotate the phone with **no on-screen wheel icon**, faster F1 full-turn lock presets `±30° / ±45° / ±70°`, **Live Input Curve Visualizer** & steering preview gauge, hold-to-read `!` setting tooltips, machined-groove graduated percentage pedals with 8% margins & 1.5% hysteresis haptic detents, and optional 3rd analog Clutch/Handbrake slider),
3. **4-Orientation Precision PC Trackpads + Windows 11 Multi-Finger Gestures** (Trackpad Mode — tactile micro-dot matrix surface, `0° / 90° / 180° / 270°` rotation + optional Auto-Rotate, zero-jump relative cursor tracking, 2-finger scroll, Click & Drag, **3-finger & 4-finger Windows 11 gestures**, and toggleable Remote mini-bar),
4. **Standalone Ultra-Low-Latency PC Keyboards** (Keyboard Mode — Portrait **Native Android IME Typing** for layout-independent Persian/Farsi & English + 3-state Sticky Modifiers + Clipboard sync, Landscape tactile **65%/75% PC Hardware Deck**, and on-demand race-free UAC Admin elevation),
5. **Dual-Mode Landscape "Desk Stand" Live PC Monitor** (5th Primary Mode — full PC hardware & software config banner (`CPU • GPU • RAM • OS • Active App`), live **FPS & Frametime** via RTSS or built-in anti-cheat-safe DXGI ETW, GPU/VRAM/CPU/RAM/Disk/Net/Power/Uptime telemetry, with **Mode A Full-Visual Dashboard** by default and 1-tap **Mode B Ultra-Low-Power Eco Desk Stand** + optional Android Screen Saver `SFR Desk Stand`),
6. **Two-Way Stream Deck Mini & Timed Macro Deck** (6th Primary Mode — customizable tactile tile grid dynamically bound to live Windows `0x17` state for real Mic Mute, Speaker Mute & Volume %, Media Play/Pause & Track Title, and Sleep Timer countdown, plus timed key sequences, UTF-8 text snippets & strictly locally-allowlisted PC app/URL launchers),
7. **Multi-Device Headphone Audio Broadcast + Offline PTT Intercom** (7th Primary Mode — 48 kHz stereo 10 ms IMA-ADPCM over UDP, **PC or any connected phone as Reference Source**, strict **per-device opt-in consent**, **glitch-free additive Leave Chime**, **Offline Push-to-Talk Intercom with smooth 60 ms Auto-Ducking to ~28%**, per-headphone Volume & `±150 ms` TWS/wired lip-sync slider, and **Standalone Phone-to-Phone Hotspot Audio Rooms** requiring zero laptop!),
8. **Smart Window Mirror (Single-Window Hardware H.264 + Touch)** (8th Primary Mode — streams one user-selected Windows application window via native Media Foundation H.264 MFT -> Android hardware `MediaCodec` zero-copy `SurfaceView` with letterbox-accurate tap/drag & 2-finger scroll injection, 4-orientation support, and zero FFmpeg bloat), and
9. **Two-Way Shared Clipboard + Verified Media, Presentation & Power Remote** (PC ↔ Android chunked UTF-8 clipboard with anti-echo & URL quick-open, verified multi-endpoint Core Audio Mic & Speaker control, PowerPoint/PDF slide controls with Volume-key navigation, Screenshot, Win+D, Lock PC, **Cancelable Remote Sleep Timer**, and **Wake-on-LAN**),

operating **without Bluetooth**, with **Seamless USB ↔ Wi-Fi Failover**, **Foreground-App Auto-Profile Switching**, resilient to **Windows & Android TUN VPNs**, and engineered for **zero GC allocations** in hot loops and **0% GUI GPU/CPU overhead** when minimized to the Windows System Tray.

---

## What's New in v2.9

- **Per-App Windows Audio Capture (`WASAPI Process Loopback` + `0x1D`, SipHash `0xAA`):**
  - Stream audio from **one specific Windows app** (e.g., Chrome, VLC, PotPlayer, or a single game) instead of entire system audio so Windows notifications never interrupt shared movie/music listening.
  - Uses Core Audio `IAudioSessionManager2` session enumeration + dynamic `ActivateAudioInterfaceAsync` (`PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE`) on **Windows 10 Build 20348+ / Windows 11** (zero external SDK deps).
  - Automatically falls back cleanly to `All System Audio` with a Top-Right Alert Pill if running on Windows < 20348 or if the target app closes. Local mute uses per-app `ISimpleAudioVolume` and always restores on stop/exit.
  - Pick or refresh the active Windows app directly from **Windows Desktop → Audio tab** OR from **Android → Audio tab** (enforced strictly for the current `Reference` device).
- **Serverless Bluetooth HID Mode (No PC Software Required — Android 9+ / API 28+):**
  - Turn your Android phone into a native Composite Bluetooth **Mouse + Keyboard + Media Remote + Standard HID Gamepad (`SFR Controller`)** that pairs directly with any Windows, macOS, Linux, or Android host without installing `sfr_desktop.exe`.
  - Open **Center Quick Action Orb (`+`) → Bluetooth Direct (No PC App)**, tap **Make Discoverable**, pair with **`SFR Controller`** in your PC/Mac/Linux Bluetooth settings, then tap the paired host.
  - Once connected (`BT HID • <Host>` badge in header), all existing SFR surfaces (**Trackpad**, **PC Keyboard**, **Media Remote**, **PS5 Controller**, and **F1 Steering Wheel**) route directly over zero-GC Bluetooth HID reports with automatic all-zero release on disconnect.
- **No-ADB USB Cable Transport (Zero-Driver USB Direct RNDIS/NCM + Native AOA 2.0):**
  - **Tier A — Zero-Driver USB Direct (Recommended, Works Out-of-the-Box):** Plug in USB and turn on Android **USB Tethering** (no Developer Options, no ADB, no WinUSB drivers). `sfr_desktop.exe` auto-detects RNDIS/CDC-NCM adapters (strictly rejecting VPN/TUN/Wi-Fi) and shows **`USB Direct (No ADB)`**, while Android's **Quick Connect → USB Direct (No ADB)** auto-connects or opens USB Tethering settings in 1 tap.
  - **Tier B — Native Android Open Accessory (AOA 1.0 / 2.0):** Dynamically loads native `winusb.dll` (zero external `libusb.dll`) to speak raw USB bulk pipes using SFR's existing `TcpStreamFramer`. If Windows `WUDFWpdMtp` claims the phone without ADB, `sfr_desktop.exe` logs an honest diagnostic note offering: *(1) Enable USB Tethering for instant Zero-Driver USB Direct, (2) Use ADB USB, or (3) Bind WinUSB once via Zadig for raw AOA*.

---

## What's New in v2.8

- **Strict 4-Color Dual-Accent Theme System (Android + Windows `sfr_desktop.exe`):**
  - **Light Mode ("Ceramic White + Black + Turquoise"):** `#F4F6F8` canvas, `#FFFFFF` elevated sheets/cards (`#E2E7EC` border), `#0D0F12` carbon ink, and **exclusive Turquoise `#00A6B4`** accent (`#00C4D0` highlight).
  - **Dark Mode ("Obsidian Black + White + Bright Red"):** `#090A0D` obsidian canvas (`#000000` in Eco Desk Stand), `#13151A` / `#1A1D24` elevated sheets (`rgba(255,255,255,0.07)` top rim), `#F5F7FA` crisp white ink, and **exclusive Bright Red `#FF3B47`** accent (`#FF545F` highlight).
  - Icon-only **Sun ↔ Moon morphing toggle** (zero English or Persian labels) with smooth `240ms` animated cross-dissolve flipping ALL accents, active nav dots, center orb, VU meters, gauges, charts, and Top-Right Alert Pills between **Turquoise ↔ Bright Red**.
- **Soft Tactile Buttons, 4-Category Bottom Navigation & Circular Center Quick Action Orb (`+`):**
  - Generous `28dp` elevated sheets, `20dp` cards, `16dp` tactile buttons (`0.965f` compression over `90ms` + `KEYBOARD_TAP` haptic + `220ms` spring release), `240ms` cross-fade + `10dp` tab transitions, and `260ms` scale-fade (`0.97 -> 1.0`) mode entry.
  - Decluttered 4-tab navigation mirrored across Android Bottom Bar and Windows `sfr_desktop.exe`: **Play** (Gaming & Input), **Stand** (Desk Stand & Window Mirror), **Audio** (Headphone Broadcast, PTT Intercom & Local-Only Room), and **Settings** (Network, Security & Sync), flanked on Android by the elevated circular **Center Quick Action Orb (`+`)**.
- **Shared Connected Devices Roster (`0x1B`, 216 B) & Decoupled Reference Authority (`0x1C`, 64 B, `0xAA`-Authenticated):**
  - Visible to **everyone** in the elevated `28dp` Connected Devices sheet (showing device name, platform icon, RTT/link, `Network Host` badge, and active **`Reference` crown badge**).
  - Interactive management actions (**Transfer**, **Drop**, **Roll Dice**, **Rock · Paper · Scissors**) are strictly enforced at the protocol layer for **ONLY** the current `authority_device_id` — unauthorized peers are rejected cleanly.
  - **Graphical Vector Mini-Games (Zero System Emojis!):**
    - **Dice Roll:** Custom Canvas 3D-styled rounded vector die (`650ms` cubic-deceleration tumble + `CLOCK_TICK` haptics + automatic sudden-death reroll on ties).
    - **Rock · Paper · Scissors:** Custom geometric vector hand illustrations (`Closed Fist`, `Open Palm`, `Two-Finger V`), 8-second synchronized countdown, `500ms` spring reveal, automatic tie rematch, and instant authority transfer to the winner with Top-Right Alert Pill.
- **Host-Controlled Local-Only Hotspot & Guest Split-Routing (Zero Host Mobile Data Shared):**
  - Inside **Audio → Standalone Room**, a dedicated **`Share My Internet`** switch defaults to **OFF (Local-Only)**: starts Android's native `WifiManager.startLocalOnlyHotspot` inside `ApexPadConnectionService` so friends connect over private local Wi-Fi with **0% Host mobile data shared**. Toggling **ON (Shared)** detects system Hotspot or opens Android Hotspot Settings.
  - **Guest Split-Routing (Android 10+):** Scanning the room QR connects via `WifiNetworkSpecifier` with `removeCapability(NET_CAPABILITY_INTERNET)` and binds **only** SFR UDP/TCP sockets via `network.bindSocket(...)` (never `bindProcessToNetwork`), preserving each Guest's own 4G/5G cellular internet!
  - **Strict Host ≠ Authority Decoupling:** Transferring Reference Authority never tears down the Host's hotspot — `network_host_id` stays fixed as transparent packet relay while `authority_device_id` moves freely to any peer (even letting a non-host Reference kick another peer or switch audio source!).
  - **Unified QR Format + Legacy Interop:** Room QR emits `sfr-room://host?ip=...&port=...&k=...&mode=local|shared&ssid=...&pwd=...`, while `QrScannerDialog.kt` seamlessly accepts **both `sfr-room://` and legacy v2.6 `sfr-audio://`**.
- **Four Distinct Zero-GC Live Telemetry & Audio Charts (Android Canvas + Windows Direct2D):**
  1. **Tab 1 (`Play`):** Dual-Track Telemetry Ribbon (`RacingTraceChartView` — Throttle/Activity vs. Brake/Steer curves).
  2. **Tab 2 (`Stand`):** Glowing Catmull-Rom Bezier Area Curve with Peak & Touch-Scrub Callout (`HardwareCurveChartView` — `FPS | GPU °C | CPU %`).
  3. **Tab 3 (`Audio`):** Symmetric Center-Mirrored 36-Capsule Breathing Soundwave with PTT Harmonic Crest (`AudioEnvelopeWaveView`).
  4. **Tab 4 (`Settings`):** Hardware Oscilloscope `Avg RTT ± Jitter` Corridor Band + `> P95` Accent Spike Dots (`LinkStabilityChartView`).

## What's New in v2.7

- **Part 0 — Real Core Audio & Remote Action Audit (Zero Decorative/Fake Toggles):**
  - **Multi-Endpoint Windows Microphone Mute (`media_handler.cpp`):** RAII COM initialization (`COINIT_MULTITHREADED` with `RPC_E_CHANGED_MODE` handling) enumerates and toggles **all active capture endpoints** (`EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE)` + `eConsole` & `eCommunications`), immediately reads back `GetMute(&actualState)` for verification, and broadcasts real state via `0x17`.
  - **Direct Core Audio Speaker Volume/Mute:** Uses `IAudioEndpointVolume` directly on the default `eRender` endpoint (works inside fullscreen games and even when UAC/UIPI blocks `SendInput`), falling back cleanly to hardware-scancode `SendInput` with proper `MapVirtualKeyW` + `KEYEVENTF_EXTENDEDKEY` for media, `Win+Shift+S`, `Win+D`, and Presentation keys.
  - **Consistent `0xAA` Auth & Real Failure Feedback:** Ensures `0x08` (`RemoteAction`), `0x18` (`WindowMirrorControl`), and `0x1A` (`PowerControl`) are SipHash-2-4 authenticated on LAN, removes all blind local UI toggles on Android, and propagates `REMOTE_STATE_ACTION_FAILED` / `REMOTE_STATE_UIPI_BLOCKED` straight to Android's Top-Right Alert Pill.
- **Part 1 — Offline Local Intercom (Push-to-Talk + Smooth Auto-Ducking, Reusing `0x13` & `0x14`):**
  - Hold the thumb-friendly **Hold-to-Talk (PTT)** button inside **Audio Broadcast** (works offline in BOTH **PC Hub Mode** and **Standalone Phone-to-Phone Hotspot Mode**; requests `RECORD_AUDIO` only on first tap with `VOICE_COMMUNICATION` + `AcousticEchoCanceler` + `NoiseSuppressor`).
  - Encodes 48 kHz mono 10 ms IMA-ADPCM (`~244 B`, `AUDIO_CODEC_PTT_VOICE_FRAME` bit 3) and fans out strictly to **other `ACCEPTED` participants** (strictly excluding the speaker for zero self-echo and excluding declined/invited guests).
  - **`AutoDuckMixer`** smoothly ramps ongoing movie/game audio down to **28%** over `~60 ms`, mixes decoded PTT voice additively with int16 saturation clamping, and smoothly restores media gain back to **100%** over `~200 ms` without pausing, flushing, or glitching `AudioTrack` / WASAPI.
- **Part 2 — Smart Window Mirror (Single-Window Hardware H.264 Stream + Touch, `0x18` 48 B & `0x19` 20 B + `<=1400 B`):**
  - **Zero Third-Party Codecs / Zero FFmpeg:** Windows (`window_mirror.cpp`) captures only the chosen window (`PrintWindow(PW_RENDERFULLCONTENT)` cropped cleanly to `DWMWA_EXTENDED_FRAME_BOUNDS`), converts BGRA → NV12 in fixed-point integer math, and encodes Annex-B H.264 via dynamically loaded native Windows **Media Foundation (`mfplat.dll`) H.264 MFT** (low-latency, 0 B-frames, 2s IDR + on-demand IDR recovery, running **strictly while subscribed** — 0% CPU/GPU idle).
  - **Zero-Copy Android Playback + Touch Injection (`WindowMirrorView.kt`):** Pre-allocated 256 KB `MirrorFrameReassembler` feeds hardware `MediaCodec` (`video/avc`) directly onto a `SurfaceView` (`15/24/30 FPS` selector + IDR refresh + 4-orientation support + `🔒` Mode Lock). Single-finger tap/drag and 2-finger scroll are letterbox-mapped (`0..65535`) back to the exact Windows window rect via `0x18` (with UIPI detection).
  - Accessible from the **Window Mirror** button on `sfr_desktop.exe`, tray menu, and the **Window Mirror** card on Android Home Hub.
- **Part 3 — Dynamic Two-Way Stream Deck Tiles & Event-Driven System State (`0x17`, 128 B):**
  - Windows `SystemStateMonitor` subscribes to native Core Audio `IAudioEndpointVolumeCallback` (zero polling!) + active Windows Power Plan + media playback title + Sleep Timer countdown, broadcasting `0x17` instantaneously on state change.
  - Android **Stream Deck** and **Remote Control Panel** dynamically update Mic Mute, Speaker Mute & Volume `%`, Media Play/Pause & track title, and Sleep Timer countdown tiles with Monochrome + Turquoise active states and muted Coral badges.
- **Part 4 — Live Input Curve Visualizer, Cancelable Remote Sleep Timer (`0x1A`, 32 B) & Automatic Wake-on-LAN:**
  - **`InputCurveView.kt`:** Zero-GC real-time response curve canvas embedded inside **F1 Steering Settings** and **Shooter Gyro Aiming Settings**, redrawing the deadzone band, gamma curve, and gain clamping as you drag sliders while a glowing Turquoise dot tracks live phone tilt/gyro input.
  - **Remote Sleep Timer (`0x1A`, `0xAA`-authenticated):** Schedule **15m / 30m / 60m / Sleep Now** from Android Remote with a mandatory **60-second warning** and 1-tap **Cancel** button on BOTH Windows (`sfr_desktop.exe` warning banner) and Android before `SetSuspendState` executes.
  - **Wake-on-LAN (`WolSender.kt`):** Windows auto-advertises its physical LAN NIC MAC inside `0x16 CapabilityHandshakePacket` (`mac_valid = 1`, editable manually in Android Connection Settings). When the PC is offline/asleep, tap **Wake PC** on Android Home Hub to send a standard 102-byte UDP port 9 Magic Packet (`6×0xFF + 16×MAC`) bound directly to physical Wi-Fi (bypassing VPN TUN).
    - **Requirement for Wake-on-LAN:** Enable **"Wake on Magic Packet" / "PCIe Wake / Wake on LAN"** in your PC's BIOS/UEFI AND in Windows Device Manager → Network Adapter → Properties → Power Management ("Allow this device to wake the computer") & Advanced ("Wake on Magic Packet = Enabled"). Note that most laptops support WOL reliably over Ethernet or Modern Standby / S3 sleep; AC power is often required when sleeping.
- **Part 5 — Protocol Capability Negotiation (`0x16`, 64 B) & Rotating Diagnostic Ring-Buffer (`sfr_diag.log`):**
  - Exchanges exact `protocol_major.minor` (`2.7`), `64-bit feature_bitmask`, `app_version`, and physical NIC MAC on connect. If either side runs an older build missing a requested feature (e.g. Window Mirror or PTT), SFR surfaces a clear Top-Right Alert Pill instead of silently failing.
  - Fixed **64 KB in-memory circular ring buffer** + capped **256 KB rotating file (`sfr_diag.log`)** with crash handlers (`SetUnhandledExceptionFilter` on Windows / chained `UncaughtExceptionHandler` on Android) recording key COM HRESULTs, UIPI blocks, MediaCodec/MF init, auth drops, and failovers — with 1-click **Copy Diag Log** & **Export `sfr_diag.log`** inside **Security & Sync** (Windows) and **Network & Jitter Profiler** (Android).

## What's New in v2.6

- **Complete Rebrand to `SFR` + Official Pure-White-Background Logo:**
  - Updated binaries to **`sfr_desktop.exe`** and **`sfr_server.exe`**, Android app label **`SFR`**, Screen Saver **`SFR Desk Stand`**, and default backup extension **`.sfr`** (strictly keeping backward-compatible import of legacy **`.apexpad`** bundles and seamless Windows migration from `HKCU\Software\ApexPad` → `HKCU\Software\SFR` and `apexpad_deck.json` → `sfr_deck.json`).
- **Ultra-Low-Latency Multi-Device Headphone Audio Broadcast (`0x13` Control 48 B, `0x14` Frame 16 B + Payload, `0x15` Clock Sync 32 B):**
  - **Zero-Dependency 48 kHz Stereo IMA-ADPCM Codec:** Self-contained 4:1 codec (`ima_adpcm.cpp` / `ImaAdpcmCodec.kt`) encoding 10 ms frames (`480` samples/channel → `488 B` stereo / `244 B` mono) fitting inside a single UDP MTU with zero IP fragmentation and zero third-party codec bloat (APK remains `< 1 MB`).
  - **Strict Per-Device Opt-In Consent:** Invited devices transition to `INVITED` and see an explicit **`[Accept Audio] [Decline]`** prompt — **zero `0x14` audio frames are ever sent to declined or unaccepted devices**. Proposing a phone as Reference Source transitions it to `SOURCE_PENDING` with an explicit in-app **`[Allow Sharing] [Deny]`** consent prompt *before* Android's system `MediaProjection` permission dialog appears.
  - **Any Connected Device as Reference Source:**
    - **Windows PC as Source:** Native Win32 **WASAPI Loopback** (`AUDCLNT_STREAMFLAGS_LOOPBACK`) streams system audio to all `ACCEPTED` phones (with optional **Mute Local Source** and `20 ms Ultra-Low` / `40 ms Balanced` presets).
    - **Any Android 10+ Phone as Source:** Uses `AudioPlaybackCaptureConfiguration` + `MediaProjection` (with live RMS VU bar and automatic **DRM silence detection** warning) to stream phone audio to the Windows PC (`WASAPI Render`) and all other `ACCEPTED` phones simultaneously.
  - **Glitch-Free "Participant Left" Chime (v2.6 Addendum):**
    - Pre-computes a minimalist ~180 ms descending soft two-tone chime (`660 Hz → 440 Hz`, smooth raised-cosine attack/release, ~18%/16% amplitude, zero asset files) and mixes it **additively** on top of live decoded PCM (`clamp16((sample * 9) / 10 + chime)`) without ever pausing, flushing, or recreating `AudioTrack` or WASAPI `IAudioRenderClient`.
    - Fires **only** when an active `ACCEPTED` or `SOURCE_ACTIVE` participant leaves/disconnects (never when an `INVITED` user declines without joining) alongside a Top-Right Alert Pill (`"<Device> left audio"` / `"<Device> stopped sharing audio"`).
  - **NTP Clock Sync & Headphone Lip-Sync (`0x15`):** Exchanges 4-timestamp NTP probes every 2 seconds, driving imperceptible `±1%` playback rate drift compensation (`47520..48480 Hz`) plus a per-device **`-150 ms .. +150 ms`** offset slider to align wired headphones and Bluetooth TWS earbuds cleanly.
  - **Standalone Phone-to-Phone Hotspot Audio Room (No Laptop Required!):**
    - Turn on Mobile Hotspot on Phone A, open **Audio Broadcast**, and tap **Host Room** — Phone A binds directly to the physical SoftAP interface (`ap0`/`swlan0`/`wlan1`/`wlan0`, strictly excluding VPN TUNs), displays a crisp QR code (`sfr-audio://<ip>:<port>?k=<32hex>`), and advertises via UDP `HOST_ROOM_ANNOUNCE`.
    - Friends connect to Phone A's Hotspot, open **Audio Broadcast** → tap **Find Rooms** or **Scan QR**, approve audio opt-in, and listen together in real time (even selecting any connected guest phone as Reference Source!).

## What's New in v2.5

- **Authenticated Device Pairing & Zero-Dependency Packet Security (`0x0F` Pairing 96 B + `0xAA` SipHash-2-4 AuthEnvelope):**
  - Pure ~100-line C++20 & Kotlin **SipHash-2-4 (64-bit MAC)** + 128-bit per-device shared keys (`BCryptGenRandom` on Windows / `SecureRandom` on Android) + **64-packet sliding anti-replay window** (`ReplayWindow64`).
  - **QR Code Fast-Trust:** The Windows Desktop QR code embeds a rotating 128-bit one-time secret (`ip:port?k=<32hex>`), authorizing the phone immediately on scan without an extra click on the laptop.
  - **First-Time LAN Pairing Prompt:** Unknown Wi-Fi phones receive a 6-digit PIN (`482-910`) and trigger a sleek Monochrome + Turquoise **`Allow "<Device>"? [Allow] [Deny]`** banner on `apexpad_desktop.exe` (plus tray balloon/restore if minimized). Repeat sessions re-authenticate silently via SipHash proof with zero popups.
  - Untrusted LAN control packets (`0x01`, `0x02`, `0x05`, `0x07`, `0x08`, `0x0A`, `0x11`) are dropped before touching ViGEmBus, `SendInput`, or `MacroExecutor`, surfacing a rate-limited Top-Right Alert Pill (`"Blocked untrusted LAN request"`). USB ADB `127.0.0.1` stays frictionless unless **Strict USB Auth** is toggled ON.
  - Manage trusted devices, 1-click **Revoke**, and **Require Pairing on LAN** inside **Security & Sync** on Desktop (stored in `trusted_devices.json`).
- **Live F1 / Forza Racing Telemetry HUD & Smart Haptic Feedback (`0x10` — 24 B):**
  - Passive non-blocking Windows UDP listener (`racing_telemetry.cpp`) binds **only while a phone is in F1 Steering Mode** (0% overhead otherwise), parsing **EA/Codemasters F1 2021–2026+ (UDP port `20777`, Car Telemetry ID 6 & Car Status ID 7)** and **Forza Motorsport / Horizon Data Out (UDP port `5300`, Sled & Dash)** safely with bounds checking and ~30 Hz rate-limiting.
  - Android displays a minimalist zero-GC **`F1TelemetryStrip`** (15-segment RPM shift bar transitioning white → Turquoise → shift flash at `>=94%`, tabular Gear `R/N/1–8`, Speed `km/h`, and `DRS`/`PIT` badge) that **auto-hides whenever no game sends telemetry**.
  - **`HapticTelemetryEngine`** adds cooldown-guarded tactile feedback with independent toggles & master intensity slider in F1 Settings: **12ms Gear Shift Tick** (once per gear), **Wheel Lock / Brake Shudder**, and **Kerb / Rumble Strip** vibration.
- **Internal Network & RFC 3550 Jitter Profiler (Advanced Diagnostics):**
  - Zero-GC 120-sample ring buffers on both Android and Windows tracking **Live / Min / Avg / P95 RTT**, **RFC 3550 Smoothed Jitter** ($J_i = J_{i-1} + (|D_i| - J_{i-1})/16$), actual **TX/RX Hz**, **Packet Loss %**, **Out-of-Order count**, physical interface & VPN bypass status, and actionable 1-line link advice.
  - Tucked cleanly inside **Settings → Advanced Tuning → Network & Jitter Profiler** (Monochrome + Turquoise live scrolling waveform + Reset + Copy Summary) on Android and inside **Security & Sync** on Windows — never cluttering gameplay or Home Hub.
- **Unified `.apexpad` Portable Backup & Local Stream Deck Sync (`0x11` / `0x12`):**
  - Versioned `schema_version: 1` `.apexpad` JSON export/import via Android **Storage Access Framework** (zero storage permissions!) and Windows native **Save/Open** dialogs (`GetSaveFileNameW` / `GetOpenFileNameW`), strictly validating & clamping all imported parameters.
  - **Security Rule:** Exported `.apexpad` bundles **never** include private pairing keys (`trusted_devices.json` / `auth_shared_key_hex`) so profile packs can be shared safely.
  - Chunked UTF-8 `ConfigSyncChunkPacket (0x11)` with reliable `0x12` ACK synchronizes Stream Deck tiles between PC and phone on demand (**Sync Stream Deck Now**).

## What's New in v2.4

- **Unified Minimalist 90/10 Design System (Android + Windows Desktop GUI):**
  - Strict **Black / White / Signature Turquoise** industrial palette across both **Dark (Anodized Obsidian `#0A0B0D` / `#121417` / `#00C2C7`)** and **Light (Matte DualSense Ceramic `#F3F5F7` / `#FFFFFF` / `#0097A7`)** themes.
  - **Icon-Only Sun ↔ Moon Theme Toggle (Zero Text Labels):** Crisp vector `200ms` rotational morph button in the header of both `apexpad_desktop.exe` (persisted via `HKCU\Software\ApexPad\LightTheme` + DWM dark/light title bar) and Android Home Hub / Monitor Mode A (persisted via `SharedPreferences`).
  - **Procedural Micro-Textures (Zero PNG Bloat):** Generated once at startup into cached `BitmapShader` (Android) / `ID2D1BitmapBrush` (Windows Direct2D) — anodized brushed grain, matte ceramic micro-speckle, precision Trackpad micro-dot matrix, machined horizontal F1 pedal grip grooves, and tactile physical bevel/shadow/press-scale on PC Deck keys & Stream Deck tiles.
  - **Typography, Vector Icons & UX Polish:** Tabular numerals (`tnum` / `DWRITE_FONT_FEATURE_TAG_TABULAR_FIGURES`) prevent live numeric jitter; uniform `1.75dp` vector icons replace emojis; Home Hub features a sleek **Quick Resume** pill + balanced **2-column Mode Grid**; Layout Editor renders live turquoise **center-axis & neighbor/mirror symmetry snap guides**; Settings uses **Progressive Disclosure** (tucking low-level One-Euro/advanced tuning inside a collapsible **Advanced Tuning** drawer).
- **Top-Right In-App Alert Notification Pill (Android + Windows):**
  - Routes all warnings/alerts (high CPU/GPU temperature `>=85°C` / `>=92°C`, USB ↔ Wi-Fi failover, VPN TUN kill-switch, Windows UIPI Admin notice, low phone battery `<=15%`) into a frosted monochrome top-right pill with `1px` desaturated semantic hairline (amber / crimson / turquoise), `180ms` slide-in animation, tap-to-dismiss, auto-dismiss, and per-key cooldown rate-limiting.
- **Upgraded Dual-Mode "Desk Stand" Live PC Monitor (`0x0B` 48 B + `0x0E` 256 B):**
  - **Complete Hardware & Software Configuration Banner (`0x0E SystemSpecsPacket`, 256 B):** Displays real Windows `CPU Model` (cores/threads), `GPU Model` (NVML / DXGI), `RAM Spec` (SMBIOS Type 17 GB/DDR/MHz), `OS Version`, and live **Foreground App/Game**.
  - **Zero-Bloat Anti-Cheat-Safe Live FPS & Frametime (`fps_collector.cpp`):** Primary fast path reads `RTSSSharedMemoryV2` (zero elevation, ~0% CPU); native built-in fallback uses passive `Microsoft-Windows-DXGI` ETW Present event tracing (no DLL injection); cleanly shows `—` (`FPS_VALID = 0`) if neither RTSS nor Admin ETW permissions are active (never fabricates FPS).
  - **Strict Dual Presentation Modes (Same Complete Dataset):**
    - **Mode A (Normal Full-Visual In-App Dashboard — Default):** Full Light/Dark theme + procedural grain, normal brightness & refresh rate, smooth lerp circular arc gauges, 60-sample scrolling sparklines, 1 Hz / 2 Hz toggle, and icon-only theme switcher.
    - **Mode B (Optional Ultra-Low-Power "Eco Desk Stand" + Android `ApexPadDreamService` Screen Saver):** Activated via the Monitor top-bar Eco icon or Android **Settings → Display → Screen Saver → ApexPad Desk Stand**. Switches to pure `#000000` (zero grain), strict **1 Hz event-driven redraw** (zero continuous GPU animation loop), requests the **lowest supported hardware refresh rate** (e.g. `30Hz / 48Hz / 60Hz` on DynamicSwitch IPS LCDs like Poco X3 GT), drops backlight to a configurable ultra-low floor (`2%–40%`, default `6%`) with **5-second Double-Tap-to-Peek**, applies a `±2px` burn-in pixel shift every 60s, enables `setShowWhenLocked(true)`, and shuts down motion sensors completely.

## What's New in v2.3

- **Dedicated Landscape Live PC Hardware Monitor (5th Primary Mode, `0x0B` — 40 B):**
  - Accessed exclusively as the 5th Mode Card on Home Hub (Portrait Home Hub stays completely uncluttered).
  - Emits telemetry **only while a phone is inside PC Monitor Mode** (via Heartbeat subscription bit `0x04`, 1 Hz default or 2 Hz toggle — 0% Windows sampling overhead during gaming/typing).
  - Windows `system_monitor.cpp` uses Win32 `GetSystemTimes`, dynamic `powrprof.dll` (`CallNtPowerInformation`), `GlobalMemoryStatusEx`, `GetIfTable2`, and dynamic runtime `LoadLibraryW("nvml.dll")` (zero link dependency!) for NVIDIA GPU usage, temperature, core clock, VRAM, and wattage with graceful `N/A` fallback.
  - Pure zero-GC custom `Canvas` landscape instrument view (`SystemMonitorView.kt`) featuring exponential-lerp animated circular arc gauges, 60-sample scrolling sparklines, VRAM/RAM bars, dynamic thermal colors (`<70°C` / `70–84°C` / `≥85°C`), `180°` flip, `OLED` dim mode, and Mode Lock `🔓`/`🔒`.
- **Trackpad 3-Finger & 4-Finger Windows 11 Gestures (`TrackpadTouchProcessor.kt`):**
  - Locked `IDLE -> ONE_FINGER -> TWO_FINGER -> THREE_FINGER -> FOUR_FINGER` state machine with clean pointer re-anchoring (zero cursor jump or stray clicks) and subtle `CLOCK_TICK` micro-haptics:
    - **3-Finger Swipe UP / DOWN:** Task View (`Win+Tab`) / Show Desktop (`Win+D`)
    - **3-Finger Swipe LEFT / RIGHT:** Live App Switcher (holds `Alt`, cycles `Shift+Tab` / `Tab` as you slide, releases `Alt` automatically on liftoff!)
    - **3-Finger Tap:** Windows Search (`Win+S`) or Middle Click (toggleable in Settings)
    - **4-Finger Swipe LEFT / RIGHT / UP / DOWN / Tap:** Switch Virtual Desktop (`Win+Ctrl+Left/Right`), Task View (`Win+Tab`), Minimize All (`Win+M`), Action Center (`Win+A`).
- **Seamless USB ↔ Wi-Fi Failover & Slot Continuity:**
  - **USB Unplug -> Automatic Wi-Fi Failover (`<1s`):** Detects USB interface loss or `>600ms` Heartbeat silence, neutralizes inputs safely, stays inside your active Play Mode, fails over onto physical Wi-Fi using the **same `client_id`**, and keeps the exact same Windows Player Slot (`P1–P4`) & ViGEmBus controller plugged in without spawning a duplicate `P2`.
  - **USB Plug-In -> Make-Before-Break Upgrade:** Probes newly plugged USB ADB / RNDIS with a real binary Heartbeat handshake on a background socket **without interrupting Wi-Fi**, then swaps atomically and flashes a subtle 1.5s pill (`"Upgraded to USB"` / `"Switched to Wi-Fi"`).
- **Foreground-App Auto-Profile Switching (`0x0C` — 40 B, `active_window_watcher.cpp`):**
  - Low-priority 500ms Windows foreground poller (`GetForegroundWindow` -> `QueryFullProcessImageNameW`), configured via **`Auto-Profile Switching`** + **`Rules & Macros...`** (with **Pick Running App** selector, saved in `auto_profile_rules.json`).
  - Default rules include `F1_24.exe` / `F1_23.exe` / `F1_22.exe` -> F1 Racing / `F1 Sim` / Xbox 360.
  - Strictly honors Android **Mode Lock (`🔒`)**: locked gameplay is never interrupted!
- **Stream Deck Mini & Timed Macro Deck (6th Primary Mode, `0x0A` / `0x0D`):**
  - Customizable dark obsidian tile grid (`StreamDeckView.kt`, `3x2`..`4x3`, Portrait & Landscape, built-in Tile Editor persisted via `org.json`).
  - Supports **Timed Key Sequences** (`KEY_DOWN:LCTRL;KEY_TAP:C;DELAY_MS:120;KEY_UP:LCTRL`, executed on a dedicated cancellable Windows worker thread), **UTF-8 Text Snippets**, **Media/System Actions**, and **Locally Allowlisted App/URL Launchers** (`macro_allowlist.json` managed inside Desktop GUI — unapproved remote commands are strictly blocked!).

## What's New in v2.2

- **Two-Way Shared Clipboard (PC ↔ Android, `0x07` / `0x09`):**
  - Event-driven Windows clipboard listener (`AddClipboardFormatListener` / `WM_CLIPBOARDUPDATE` — zero polling) with FNV-1a anti-echo guard and **`Auto-Sync Clipboard`** toggle in Desktop Settings.
  - Chunked UTF-8 framing (`<= 1024 B` chunks, 64 KB cap, multi-byte Persian/UTF-8 boundary-safe) paced off the real-time gaming loop with UDP ACK/retransmit.
  - Android Home Hub & Keyboard Mode display *"Copied from PC"* with 1-tap **Copy**, **Open URL**, and **Send Phone → PC** controls (respecting Android 10+ clipboard privacy).
- **Media & Presentation Remote (`0x08`):**
  - Available both as a toggleable **`🎛 Remote`** mini-bar inside Trackpad & Keyboard modes and as a dedicated **Media & Presentation Remote** card on the Home Hub.
  - Controls Windows Volume/Media, **System-Wide Core Audio Microphone Mute** (`IAudioEndpointVolume` — works across Discord, Zoom, Meet, and games with live red muted state!), **Presentation Deck** (Next/Prev Slide, `F5`, `Shift+F5`, `B`, `Esc`, plus optional physical Volume Up/Down slide navigation), **Screenshot (`Win+Shift+S`)**, **Show Desktop (`Win+D`)**, and **Lock PC**.
- **Shooter Gyro Aiming & Live DSU Control:**
  - Zero-GC `GyroAimController` sharing `SteeringSensorEngine`'s existing `HandlerThread` (zero duplicate sensor listeners) with `Off` / `L2 ADS` / `R1 Hold` / `Always On`, independent X/Y sensitivity, deadzone, Invert Y, hold-to-read `!` tooltips, and a 1-tap **`🎯 Gyro`** top-bar pill in PS5 Controller Mode.
  - Streams live 6-axis Gyro + Accel to Windows Cemuhook **DSU Motion Server (port 26760)** with a clickable **`DSU Motion :26760 ON / OFF`** toggle pill in the Windows Desktop GUI.

## What's New in v2.1

- **Dedicated Standalone PC Keyboard Mode (4th Primary Mode):**
  - **Sub-Mode A — Native Android IME Typing (Default in Portrait):** Custom zero-bug `ImeKeyboardBridge` (`IME_FLAG_NO_EXTRACT_UI | IME_FLAG_NO_FULLSCREEN`) supporting **Persian/Farsi & English** UTF-16 typing (`KEYEVENTF_UNICODE`), incremental composing word diffing, Gboard/Samsung empty-buffer Backspace fix (`VK_BACK`), **Paste Clipboard to PC**, and **automatic shortcut conversion** (`Ctrl`/`Alt`/`Win` + ASCII automatically emits a real hardware `VK_*` + PS/2 ScanCode `KEY_TAP` so shortcuts like `Ctrl+C/V/Z`, `Alt+F`, and `Win+D` work reliably).
  - **Pinned PC Special Keys & 3-State Sticky Modifiers Bar:** Always positioned directly above the Android keyboard (`Esc`, `Tab`, `Ctrl`, `Shift`, `Alt`, `Win`, Arrows, `Del`, `Home`, `End`, `PgUp`, `PgDn`, toggleable `F1–F12`, `Alt+Tab`, `Copy`, `Paste`, `Undo`, `Vol-/+/Mute`, `Play`, `TaskMgr`). Tap a modifier for **One-Shot** (cyan), or **Long-Press / Double-Tap** to **Lock/Hold** (crimson, emitting genuine `KEY_DOWN` for smooth `Alt+Tab` cycling).
  - **Sub-Mode B — 65%/75% PC Hardware Deck (Default in Landscape):** Pure zero-GC custom `Canvas` hardware keyboard with true multi-touch `pointerId` isolation (`Shift+W+Space`, `Ctrl+Shift+Esc`), subtle `KEYBOARD_TAP` micro-haptics, AMOLED Dim support, and a toggleable `Fn` layer (`F1–F12`, `Ins`, `PrtSc`, Media/Volume).
  - **Reliable Delivery Over UDP + Stuck-Key Fail-Safe:** Binary packets `0x05` (16 B `KeyboardEventPacket`) and `0x06` (8 B `KeyboardAckPacket`) with a zero-GC 16-slot pending-ACK retransmission ring on Android (`15 ms` × 4 retries) and a per-client 64-entry wrap-safe duplicate-suppression ring + `>1500 ms` silence / `RELEASE_ALL` stuck-key guard on Windows.
  - **Fast 1-Tap Mouse ⇄ Keyboard Switch** + full **4-Orientation** (`0°/90°/180°/270°`) + **Mode Lock (`🔓`/`🔒`)** + zero latency HUD clutter.
- **On-Demand, Race-Free "Run as Administrator" (UAC) Elevation for Typing:**
  - Keeps `asInvoker` manifest so **Start with Windows (Minimized to Tray)** always boots silently without UAC blocking.
  - When entering Keyboard Mode (or typing the first keystroke while running standard), Windows prompts for UAC elevation (toggleable via **`Auto-Elevate on Typing (UAC)`** in Desktop Settings). Declining UAC suppresses repeated popups during ordinary typing, while explicitly re-sending an Admin request from the phone (re-entering Keyboard Mode or tapping **`🛡️ Admin`**) cleanly re-prompts UAC on the laptop.
  - Manual **`Run as Admin`** button available anytime in the Desktop GUI header, System Tray menu, and Android Keyboard top bar (`🛡️ Admin`, automatically hidden once elevated via Heartbeat `IS_ELEVATED` flag `0x02`).
  - Synchronized `--elevate-handoff <parentPid>` process handoff cleanly releases held keys, ViGEmBus, sockets, tray icon, and `Global\ApexPadDesktopSingleInstance` before the elevated instance takes over with zero port or mutex conflicts.

## Core v2 Foundation

- **Native Windows Desktop GUI (`apexpad_desktop.exe`, ~1.52 MB):** Direct2D + DirectWrite dark obsidian dashboard with embedded official icon, sharp vector QR code, 1-click USB connect (RNDIS + system ADB auto-detection — no bundled `adb.exe`), 1-click Firewall allow button, **Start with Windows (Minimized to Tray)** via `HKCU\...\Run` + Single-Instance Named Mutex, live 4-player dashboard (`0.1 ms` RTT, Packet Loss, live Xbox 360 ↔ DS4 switching), and subtle hardware-grade **Phone Battery micro-animation**.
- **Minimize Without Disconnecting (PC & Android):** Closing (`X`) or minimizing (`_`) hides Windows Desktop to the **System Tray** at 0% GPU/GUI load without dropping players. Minimizing Android zeroes inputs/releases held keys cleanly and maintains a low-power 1 Hz Heartbeat keep-alive via a minimal **Foreground Service**.
- **Portrait Home Hub First & Distraction-Free Play:** Opens in upright **Portrait Home Hub** (the **only** screen displaying live RTT/latency & connection controls) with silent **Auto-Reconnect** on launch.
- **Faster F1 Steering + Presets + Hold-to-Read `!` Tooltips:** Default F1 lock `±35°` (`15°–90°`), Turn-In Speed `0.95`, Steering Gain `1.20x`, 3 one-tap presets (`F1 Fast ±30°`, `Balanced ±45°`, `Sim Precision ±70°`), live steering test preview bar inside Settings, and press-and-hold `!` help popovers.
- **VPN / TUN-Mode Resilience & Auto-Recovery:**
  - **Windows:** Excludes TUN/VPN/virtual adapters (`Wintun`, `sing-box`, `Clash`, `WireGuard`, `OpenVPN`, `198.18.0.0/15`, etc.), binds dedicated UDP sockets per physical adapter with `IP_UNICAST_IF`, watches live interface/VPN changes via `NotifyIpInterfaceChange`, checks route health with `GetBestInterfaceEx`, and prevents zombie handle inheritance (`WSA_FLAG_NO_HANDLE_INHERIT` + `PROC_THREAD_ATTRIBUTE_HANDLE_LIST`).
  - **Android:** Binds private LAN/USB sockets to physical non-VPN networks (`NET_CAPABILITY_NOT_VPN` via `Network.bindSocket`), preserves `127.0.0.1` loopback untouched for VPN-immune ADB USB, and auto-recovers on VPN toggles or stalls.

---

## Project Structure

```text
ApexPad/
├── README.md
├── assets/
│   └── apexpad_icon.png                      # Official ApexPad branding icon (512x512)
├── windows-server/
│   ├── CMakeLists.txt                        # Builds apexpad_desktop.exe (Win32+Direct2D) & apexpad_server.exe (CLI)
│   ├── assets/apexpad.ico                    # Multi-resolution Windows icon (16/32/48/256)
│   ├── scripts/setup_firewall.ps1            # Optional CLI firewall helper (LocalSubnet UDP/TCP 27015)
│   ├── third_party/ViGEmClient/              # Official nefarius/ViGEmClient SDK (offline-ready)
│   ├── build/apexpad_desktop.exe             # Native Windows Desktop GUI executable
│   └── src/
│       ├── protocol.h                        # v2.1 packed little-endian protocol (0x01..0x06, 0xF0..0xF1)
│       ├── qr_console.h / .cpp               # Strict TUN-excluding IP inspector + GetBestInterfaceEx + ISO QR
│       ├── controller_manager.h / .cpp       # 4-slot ViGEmBus manager + RTT/Battery snapshots + 300ms fail-safe
│       ├── mouse_handler.h / .cpp            # Win32 SendInput relative mouse with sub-pixel remainder
│       ├── keyboard_handler.h / .cpp         # Dual-path ScanCode + UTF-16 Unicode SendInput, dedup ring & stuck-key guard
│       ├── network_server.h / .cpp           # Per-physical-IF IP_UNICAST_IF UDP + ADB TCP + NotifyIpInterfaceChange
│       ├── dsu_server.h / .cpp               # Optional Cemuhook DSU 6-axis IMU UDP server (port 26760)
│       ├── desktop_helpers.h / .cpp          # Single-Instance Mutex, HKCU Startup, UAC Elevation Handoff, Firewall & ADB
│       ├── desktop_app.h / .cpp              # Direct2D/DirectWrite GUI, System Tray, Vector QR, Battery HUD, Admin Badge
│       ├── desktop_main.cpp                  # wWinMain entry (--minimized, --elevate-handoff, --self-test)
│       └── resource.h / apexpad.rc           # Embedded IDI_APP_ICON resource
└── android-client/
    ├── gradlew / gradlew.bat
    └── app/
        ├── build.gradle.kts                  # Lean Kotlin + R8 release shrinking
        └── src/main/
            ├── AndroidManifest.xml           # Portrait Home Hub, adjustResize IME, Foreground Service, Adaptive Icons
            ├── res/                          # Multi-density mipmap-* + adaptive ic_launcher + header icon
            └── java/com/apexpad/client/
                ├── protocol/Protocol.kt
                ├── keyboard/                 # KeyboardKeyMap, StickyModifierController, ImeShortcutResolver,
                │                             # ComposingDiffHelper, UdpKeyboardRetryQueue
                ├── network/                  # PhysicalNetworkMonitor, UdpTransportEngine, TcpStreamFramer,
                │                             # DiscoveryClient, ApexPadConnectionService (ApexPadRuntime)
                ├── sensor/                   # OneEuroFilter, SteeringMath (+ 3 Presets), SteeringSensorEngine
                ├── haptics/                  # HapticsController
                ├── model/                    # ControlLayoutModel, ProfileManager (org.json), ModeSessionController
                ├── ui/                       # HomeHubView, ControllerCanvasView, PedalMath, TouchIsolationEngine,
                │                             # TrackpadView, TrackpadTouchProcessor, KeyboardModeView,
                │                             # ImeKeyboardBridge, PcKeyboardCanvasView, LayoutEditorOverlay,
                │                             # SettingsAndProfileDialogs (Live Bar + Hold ! Tooltips), QrScannerDialog
                └── MainActivity.kt
```

---

## Quick Start (Zero PowerShell Required)

### 1. Windows PC
1. Install **ViGEmBus** once if not already installed: https://github.com/nefarius/ViGEmBus/releases
2. Launch **`windows-server\build\sfr_desktop.exe`** (or headless CLI **`windows-server\build\sfr_server.exe`**).
3. Check the top-right status pills:
   - **ViGEmBus: OK**
   - If **Allow Firewall** is amber, click it once and approve UAC — Windows Firewall rules are created automatically for `LocalSubnet`.
   - Click **Run as Admin** (or leave **Auto-Elevate UAC** checked) whenever you want phone keyboard typing to work inside elevated Admin windows (Task Manager, Admin PowerShell, installers).
   - Click **`Audio Broadcast`** or **`Window Mirror`** (or right-click tray icon → **Audio Broadcast...** / **Window Mirror...**) to stream PC/Phone headphone audio with offline PTT intercom or mirror any single Windows window to your phone over hardware H.264.
4. Optional: check **`Start with Windows (Minimized to Tray)`** in the bottom-left card so SFR starts silently in your System Tray on every boot.

### 2. Android Phone
1. Install **`android-client\app\build\outputs\apk\release\app-release.apk`** (works on all Android 8.0+ devices, including non-GMS / Huawei phones; Phone-as-Audio-Source capture uses Android 10+ `AudioPlaybackCapture`).
2. Open **SFR** (launches in Portrait **Home Hub**):
   - **Wired USB (Lowest Latency, `< 2 ms`):** Plug USB cable, enable Android **USB Tethering** (or USB Debugging + click **Connect via USB** on PC), and tap **1-Tap USB**.
   - **Wireless 5GHz Wi-Fi / Hotspot (`< 5 ms`):** Tap **Scan QR Code** and point at the crisp QR code in the Windows Desktop window (or tap any auto-discovered PC in the list).
   - **Repeat Sessions:** Just open the app — SFR automatically probes USB and your last known Wi-Fi PC in the background!
3. Choose any of the **9 Home Hub Modes** (or tap **Wake PC** when your laptop is asleep/offline):
   - **PS5 DualSense** (with Shooter Gyro Aiming, Live Curve Visualizer & DSU)
   - **F1 Steering** (with Live F1/Forza Telemetry HUD, Live Curve Visualizer & Smart Haptics)
   - **PC Trackpad** (with Windows 11 3-finger & 4-finger gestures + quick 1-tap `Keyb ⇄` switch)
   - **PC Keyboard** (Portrait **IME Typing** for Persian/English + shortcuts, or Landscape **PC Deck** 65%/75% hardware keyboard, with quick 1-tap `Mouse ⇄` switch)
   - **PC Monitor** (Dual-Mode Landscape Desk Stand with Specs, Live FPS & Eco Stand)
   - **Stream Deck** (Two-Way dynamic tiles synced live to Windows Mic/Speaker/Media/Sleep state + timed macros & locally allowlisted launchers)
   - **Audio Broadcast** (Multi-Device Headphone Audio Broadcast with Opt-In Consent, Offline PTT Intercom + Auto-Ducking, and Standalone Phone-to-Phone Hotspot Audio Rooms requiring zero laptop!)
   - **Window Mirror** (Single-Window Hardware H.264 Stream + Touch & 2-Finger Scroll, 4-Orientation + Mode Lock)
   - **Media Remote** (Verified Core Audio Mic & Speaker control, Slides, Screenshot, Lock PC & Cancelable Sleep Timer)
   - Tap **`Lock`** in the top-right corner of any mode to block accidental exits, edits, rotations, auto-profile switches, and Android Back gestures; tap **`Locked`** to unlock.

---

## Building From Source

### Windows Desktop GUI (`sfr_desktop.exe`) & CLI Server (`sfr_server.exe`)
**CMake (MSVC or MinGW):**
```powershell
cd windows-server
cmake -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build --config Release
```
**Direct MinGW-w64 `g++` (zero `-Werror` warnings on all SFR v2.8 sources):**
```powershell
cd windows-server
windres -Isrc src/apexpad.rc -O coff -o build/obj/apexpad_res.o
g++ -std=c++20 -Wall -Wextra -Werror -O2 -s -municode -mwindows `
  -DWIN32_LEAN_AND_MEAN -DNOMINMAX -D_WIN32_WINNT=0x0A00 -DUNICODE -D_UNICODE `
  -Isrc -Ithird_party/ViGEmClient/include `
  src/diag_log.cpp src/qr_console.cpp src/mouse_handler.cpp src/keyboard_handler.cpp `
  src/media_handler.cpp src/clipboard_sync.cpp src/packet_auth.cpp src/authority_manager.cpp `
  src/racing_telemetry.cpp src/config_backup.cpp src/ima_adpcm.cpp src/audio_chime.cpp `
  src/audio_broadcast_engine.cpp src/fps_collector.cpp src/system_monitor.cpp `
  src/system_state_monitor.cpp src/window_mirror.cpp src/active_window_watcher.cpp `
  src/macro_executor.cpp src/dsu_server.cpp src/controller_manager.cpp src/network_server.cpp `
  src/desktop_helpers.cpp src/rules_dialog.cpp src/v25_tools_dialog.cpp `
  src/audio_broadcast_dialog.cpp src/window_mirror_dialog.cpp src/desktop_app.cpp `
  src/desktop_main.cpp build/ViGEmClient.o build/obj/apexpad_res.o `
  -lws2_32 -lsetupapi -liphlpapi -lwinmm -ld2d1 -ldwrite -lwindowscodecs -ldwmapi `
  -lshell32 -lole32 -loleaut32 -luuid -ladvapi32 -lcomdlg32 -lcomctl32 `
  -static-libgcc -static-libstdc++ -o build/sfr_desktop.exe
```

**Automated Self-Tests & Live Local Windows Smoke Test:**
```powershell
.\build\sfr_server.exe --self-test
.\build\sfr_desktop.exe --self-test
.\build\sfr_server.exe --live-smoke-test
```

### Android Release APK (`app-release.apk`)
```powershell
cd android-client
.\gradlew.bat testDebugUnitTest assembleRelease
```

---

## Recommended In-Game Settings for F1 (F1 23 / 24 / 25)

1. Keep Virtual Pad set to **Xbox 360 (16-bit F1)** on the Home Hub or PC Dashboard.
2. In ApexPad **Settings → F1 Physical Steering Wheel**, pick **`F1 Fast (±30°)`** (or tune **Full-Turn Angle**, **Turn-In Speed**, and **Steering Gain** while watching the live test bar; press & hold any **`!`** icon for practical tuning advice).
3. Inside the F1 game (**Controls → Calibration**): set **Steering Deadzone = `0`**, **Steering Linearity = `0`**, **Steering Saturation = `0`**, and **Throttle/Brake Linearity = `0`** so ApexPad's One-Euro filter, Gamma curve, and 8% pedal margins are not double-filtered.
4. Hold the phone in your natural driving angle and tap **RECENTER** once before lights out.
5. **Enable Live F1 RPM/Gear/DRS HUD & Smart Haptics (v2.5):** In the F1 game go to **Settings → Telemetry Settings**, enable **UDP Telemetry = On**, set **UDP IP Address = `127.0.0.1`**, **UDP Port = `20777`**, and **UDP Send Rate = `30Hz` or `60Hz`** (for Forza, set Data Out to `127.0.0.1:5300` and select Forza inside **Security & Sync** on Windows).
