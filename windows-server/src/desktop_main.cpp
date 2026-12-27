#include "active_window_watcher.h"
#include "audio_broadcast_dialog.h"
#include "audio_broadcast_engine.h"
#include "audio_chime.h"
#include "clipboard_sync.h"
#include "config_backup.h"
#include "controller_manager.h"
#include "authority_manager.h"
#include "desktop_app.h"
#include "desktop_helpers.h"
#include "diag_log.h"
#include "fps_collector.h"
#include "fps_monitor.h"
#include "ima_adpcm.h"
#include "keyboard_handler.h"
#include "macro_executor.h"
#include "media_handler.h"
#include "mouse_handler.h"
#include "network_profiler.h"
#include "packet_auth.h"
#include "protocol.h"
#include "qr_console.h"
#include "racing_telemetry.h"
#include "system_monitor.h"
#include "system_state_monitor.h"
#include "usb_aoa_transport.h"
#include "usb_direct_transport.h"
#include "window_mirror.h"

#include <shellapi.h>

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <limits>
#include <string>

namespace {

int runDesktopSelfTests() {
    using namespace apexpad;
    int failures = 0;
    auto check = [&](bool cond, const char* name) {
        if (!cond) {
            std::cerr << "[FAIL] " << name << "\n";
            ++failures;
        } else {
            std::cout << "[PASS] " << name << "\n";
        }
    };

    // 1. Exact v2.1 wire sizes (including 16B Heartbeat, 16B KeyboardEvent, 8B KeyboardAck!)
    check(sizeof(ControllerStatePacket) == 32, "ControllerStatePacket == 32 bytes");
    check(sizeof(MouseTrackpadPacket)   == 16, "MouseTrackpadPacket == 16 bytes");
    check(sizeof(HapticFeedbackPacket)  == 8,  "HapticFeedbackPacket == 8 bytes");
    check(sizeof(HeartbeatPacket)       == 16, "HeartbeatPacket v2 == 16 bytes (RTT + battery + flags)");
    check(sizeof(KeyboardEventPacket)   == 16, "KeyboardEventPacket v2.1 == 16 bytes");
    check(sizeof(KeyboardAckPacket)     == 8,  "KeyboardAckPacket v2.1 == 8 bytes");
    check(expectedPacketSize(kPacketTypeKeyboard) == 16 && expectedPacketSize(kPacketTypeKeyboardAck) == 8,
          "expectedPacketSize maps 0x05 -> 16B and 0x06 -> 8B");
    check(kTransportFlagElevated == 0x02, "Heartbeat IS_ELEVATED flag == 0x02");

    // 2. Battery bitfield pack/unpack
    const uint8_t bChg = packBatteryInfo(84, true);
    const uint8_t bDis = packBatteryInfo(15, false);
    const uint8_t bUnk = packBatteryInfo(kBatteryUnknown, false);
    check(unpackBatteryPercent(bChg) == 84 && unpackBatteryCharging(bChg), "Battery pack/unpack 84% charging");
    check(unpackBatteryPercent(bDis) == 15 && !unpackBatteryCharging(bDis), "Battery pack/unpack 15% discharging");
    check(unpackBatteryPercent(bUnk) == kBatteryUnknown && !unpackBatteryCharging(bUnk), "Battery unknown == 127");

    // 3. Startup Registry quoting & --minimized flag formatting
    const std::wstring samplePath = L"C:\\Program Files\\ApexPad\\apexpad_desktop.exe";
    const std::wstring formatted  = StartupRegistry::formatStartupCommand(samplePath);
    check(formatted == L"\"C:\\Program Files\\ApexPad\\apexpad_desktop.exe\" --minimized",
          "HKCU StartupRegistry quotes path with spaces + --minimized");

    // 4. Sequence wrap-around & packet loss window
    check(seqDiff(0, 65535) == 1 && seqDiff(65535, 0) == -1, "seqDiff uint16 wrap-around exact");
    PacketLossTracker tracker;
    for (int i = 0; i < 95; ++i) tracker.record(0);
    tracker.record(5);
    check(tracker.lossPerMille() == 49, "PacketLossTracker computes exact per-mille");

    // 5. Xbox 360 16-bit & DS4 Y-inversion mapping
    check(scaleAxis16ToDs4X(0) == 128 && scaleAxis16ToDs4Y(32767) == 0 && scaleAxis16ToDs4Y(-32768) == 255,
          "DS4 axis scaling & Y-inversion exact");

    // 6. QR Code generation & physical interface scan (excluding TUN fake-IPs)
    QrMatrix qr;
    check(generateQrCode("192.168.137.1:27015", qr) && qr.version == 2 && qr.size == 25,
          "QR Version 2 generated cleanly");
    const auto env = inspectNetworkEnvironment();
    bool anyFakeIp = false;
    for (const auto& ep : env.physicalEndpoints) {
        if (ep.ip.rfind("198.18.", 0) == 0 || ep.ip.rfind("198.19.", 0) == 0) anyFakeIp = true;
    }
    check(!anyFakeIp, "Network inspector excludes 198.18.0.0/15 TUN fake-IPs");

    // 7. v2.1 KeyboardHandler: dedup wrap-around, atomic shortcuts, Unicode, RELEASE_ALL & timeout fail-safe
    {
        KeyboardHandler kh;
        kh.setDryRun(true);

        KeyboardEventPacket kp = {};
        kp.packet_type = kPacketTypeKeyboard;
        kp.client_id   = 7;
        kp.seq_num     = 65535;
        kp.event_kind  = kKeyEventDown;
        kp.key_code    = VK_LCONTROL;
        kp.scan_code   = 0x1D;
        kp.flags       = kKeyFlagUseScancode;

        bool wasDup = true;
        kh.handlePacket(kp, 1000, wasDup);
        check(!wasDup && kh.heldKeyCount(7) == 1 && kh.injectedInputCount() == 1,
              "KeyboardHandler KEY_DOWN tracks held LCtrl (seq 65535)");

        // Retransmit of seq 65535 must be suppressed without double-injecting
        kh.handlePacket(kp, 1015, wasDup);
        check(wasDup && kh.injectedInputCount() == 1,
              "KeyboardHandler suppresses duplicate UDP retransmission");

        // Wrap-around to seq 0: KEY_TAP Ctrl+C while LCtrl is ALREADY held -> only 2 inputs (C down/up)
        kp.seq_num    = 0;
        kp.event_kind = kKeyEventTap;
        kp.modifiers  = kModLCtrl;
        kp.key_code   = 'C';
        kp.scan_code  = 0x2E;
        kh.handlePacket(kp, 1030, wasDup);
        check(!wasDup && kh.injectedInputCount() == 3 && kh.heldKeyCount(7) == 1,
              "KeyboardHandler wrap-around seq 0 & KEY_TAP respects already-held modifier");

        // Duplicate of wrapped seq 0 must be suppressed
        kh.handlePacket(kp, 1045, wasDup);
        check(wasDup && kh.injectedInputCount() == 3,
              "KeyboardHandler suppresses duplicate after uint16 wrap-around");

        // Persian Unicode char 'س' (U+0633) -> 2 inputs (KEYEVENTF_UNICODE down+up)
        kp.seq_num    = 1;
        kp.event_kind = kKeyEventUnicodeChar;
        kp.modifiers  = 0;
        kp.key_code   = 0x0633;
        kp.scan_code  = 0;
        kp.flags      = 0;
        kh.handlePacket(kp, 1060, wasDup);
        check(!wasDup && kh.injectedInputCount() == 5,
              "KeyboardHandler injects UTF-16 Persian UNICODE_CHAR atomically");

        // RELEASE_ALL must release held LCtrl cleanly
        kp.seq_num    = 2;
        kp.event_kind = kKeyEventReleaseAll;
        kh.handlePacket(kp, 1080, wasDup);
        check(!wasDup && kh.heldKeyCount(7) == 0 && kh.injectedInputCount() == 6,
              "KeyboardHandler RELEASE_ALL releases all held keys");

        // Temporary modifier tap (LCtrl NOT held) -> 4 inputs (Ctrl down, V down, V up, Ctrl up)
        kp.seq_num    = 3;
        kp.event_kind = kKeyEventTap;
        kp.modifiers  = kModLCtrl;
        kp.key_code   = 'V';
        kp.scan_code  = 0x2F;
        kp.flags      = kKeyFlagUseScancode;
        kh.handlePacket(kp, 1100, wasDup);
        check(!wasDup && kh.injectedInputCount() == 10 && kh.heldKeyCount(7) == 0,
              "KeyboardHandler KEY_TAP wraps temporary modifiers cleanly");

        // Timeout fail-safe: hold 'W' at t=2000, heartbeat at t=3000 keeps alive, silence at t=4600 releases!
        kp.seq_num    = 4;
        kp.event_kind = kKeyEventDown;
        kp.modifiers  = 0;
        kp.key_code   = 'W';
        kp.scan_code  = 0x11;
        kh.handlePacket(kp, 2000, wasDup);
        kh.touchClientActivity(7, 3000);
        kh.tickTimeout(4400);
        check(kh.heldKeyCount(7) == 1, "KeyboardHandler keeps held key alive within 1500ms of Heartbeat");
        kh.tickTimeout(4600);
        check(kh.heldKeyCount(7) == 0, "KeyboardHandler auto-releases stuck key after >1500ms silence");
    }

    // 8. v2.1 UAC --elevate-handoff CLI parsing & anti-spam ElevationController state machine
    {
        const wchar_t* okArgs[]  = {L"apexpad_desktop.exe", L"--elevate-handoff", L"4821", L"--minimized"};
        const wchar_t* badArgs[] = {L"apexpad_desktop.exe", L"--elevate-handoff", L"notapid"};
        DWORD parsedPid = 0;
        check(parseElevateHandoffPid(4, okArgs, parsedPid) && parsedPid == 4821,
              "parseElevateHandoffPid extracts valid parent PID");
        check(!parseElevateHandoffPid(3, badArgs, parsedPid) && parsedPid == 0,
              "parseElevateHandoffPid rejects malformed PID");
        check(formatElevateHandoffArgs(4821, true) == L"--elevate-handoff 4821 --minimized" &&
              formatElevateHandoffArgs(4821, false) == L"--elevate-handoff 4821",
              "formatElevateHandoffArgs preserves minimized flag accurately");

        ElevationController ec;
        ec.isElevated        = false;
        ec.autoElevateOnType = true;
        check(ec.beginAttempt(ElevationTrigger::TypingPassive),
              "ElevationController allows first passive typing UAC attempt");
        check(!ec.beginAttempt(ElevationTrigger::PhoneRequest),
              "ElevationController blocks concurrent duplicate UAC while in-flight");
        ec.onDeclined();
        check(!ec.beginAttempt(ElevationTrigger::TypingPassive),
              "ElevationController suppresses passive keystroke spam after UAC decline");
        check(ec.beginAttempt(ElevationTrigger::PhoneRequest),
              "ElevationController re-prompts UAC when phone explicitly sends request again after decline");
        ec.onDeclined();
        check(ec.beginAttempt(ElevationTrigger::Manual),
              "ElevationController permits explicit manual Admin retry after decline");
        ec.onSucceeded();
        check(!ec.beginAttempt(ElevationTrigger::Manual),
              "ElevationController stays locked during handoff exit");
        ec.isElevated = true;
        ec.inFlight   = false;
        check(!ec.beginAttempt(ElevationTrigger::Manual) &&
              !ec.beginAttempt(ElevationTrigger::PhoneRequest) &&
              !ec.beginAttempt(ElevationTrigger::TypingPassive),
              "ElevationController is a no-op once process is already elevated");
    }

    // 9. Freeze-bug regression: independent seq trackers, anti-lockout resync, dynamic UDP port & NaN-safe mouse
    {
        ControllerManager cm;
        check(cm.initialize(EmulationMode::Xbox360, true, nullptr, nullptr, [](const std::string&) {}),
              "ControllerManager initializes cleanly in dry-run mode");

        ClientEndpoint ep1 = {};
        ep1.kind = TransportKind::Udp;
        ep1.udpAddr.sin_family = AF_INET;
        ep1.udpAddr.sin_addr.s_addr = htonl(0xC0A80132u); // 192.168.1.50
        ep1.udpAddr.sin_port = htons(50001);

        HeartbeatPacket hb = {};
        hb.packet_type = kPacketTypeHeartbeat;
        hb.client_id   = 42;
        hb.seq_num     = 1;
        HeartbeatPacket hbRsp = {};
        cm.handleHeartbeatPacket(hb, ep1, 1000, hbRsp);
        check(hbRsp.assigned_slot == 1 && cm.activeSlotCount() == 1,
              "Client 42 binds to P1 from port 50001");

        // Advance mouse seq to 500 & controller seq to 300 independently
        for (uint16_t s = 1; s <= 500; ++s) {
            check(cm.validateMouseSequence(42, s, ep1, 1000 + s), "Mouse seq monotonic accepted");
        }
        ControllerStatePacket cp = {};
        cp.packet_type = kPacketTypeController;
        cp.client_id   = 42;
        cp.seq_num     = 300;
        cm.handleControllerPacket(cp, ep1, 1500, 1500000);
        // Verify mouse seq=501 is unaffected by controller seq=300
        check(cm.validateMouseSequence(42, 501, ep1, 1505),
              "Mouse and Controller seq trackers are strictly independent");

        // Simulate UDP source-port change (socket rebind) + sudden seq reset 501 -> 1 within <500ms!
        ClientEndpoint ep2 = ep1;
        ep2.udpAddr.sin_port = htons(54321);
        for (uint16_t s = 1; s <= 5; ++s) {
            (void)cm.validateMouseSequence(42, s, ep2, 1510 + s);
        }
        // Packet #6 after 5 consecutive drops MUST auto-resync instead of locking out forever!
        check(cm.validateMouseSequence(42, 6, ep2, 1520) && cm.activeSlotCount() == 1,
              "Mouse auto-resyncs after >5 consecutive drops & updates UDP port without slot exhaustion");

        // >500ms gap + backwards seq jump resyncs on the very first packet!
        check(cm.validateMouseSequence(42, 1, ep2, 2100),
              "Mouse auto-resyncs immediately on >500ms gap after seq reset");

        // Controller anti-lockout resync after seq reset 300 -> 1..6 within <500ms
        cp.seq_num = 1;
        for (uint16_t s = 1; s <= 6; ++s) {
            cp.seq_num = s;
            cm.handleControllerPacket(cp, ep2, 2110 + s, (2110 + s) * 1000);
        }
        auto snaps = cm.getSlotSnapshots();
        check(snaps[0].occupied && !snaps[0].isNeutralized && cm.activeSlotCount() == 1,
              "Controller auto-resyncs after seq reset and dynamic UDP port change");

        // Keyboard anti-lockout: reconnect resetting keySeq -> 1 after >500ms must NOT be dropped as duplicate!
        KeyboardHandler kh;
        kh.setDryRun(true);
        KeyboardEventPacket kp = {};
        kp.packet_type = kPacketTypeKeyboard;
        kp.client_id   = 42;
        kp.event_kind  = kKeyEventUnicodeChar;
        kp.key_code    = 'A';
        bool dup = false;
        for (uint16_t s = 1; s <= 10; ++s) {
            kp.seq_num = s;
            kh.handlePacket(kp, 1000 + s * 10, dup);
        }
        kp.seq_num = 1;
        kh.handlePacket(kp, 1700, dup); // >500ms later, client reset seq to 1
        check(!dup, "KeyboardHandler auto-resyncs on reconnect seq reset (>500ms gap)");

        // MouseHandler NaN/Inf remainder resilience + rapid interleaved burst
        MouseHandler mh;
        mh.setDryRun(true);
        MouseConfig badCfg;
        badCfg.sensitivity = std::numeric_limits<float>::quiet_NaN();
        badCfg.accelStrength = std::numeric_limits<float>::infinity();
        mh.setConfig(badCfg);
        mh.injectTestRemainder(std::numeric_limits<float>::quiet_NaN(),
                               std::numeric_limits<float>::infinity());
        MouseTrackpadPacket mp = {};
        mp.packet_type = kPacketTypeMouse;
        mp.client_id   = 42;
        mp.dx          = 7;
        mp.dy          = -4;
        mh.handlePacket(mp);
        check(std::isfinite(mh.remX()) && std::isfinite(mh.remY()) && mh.injectedEventsCount() == 1,
              "MouseHandler recovers cleanly from NaN/Infinity config & remainders");

        // Rapid interleaved burst of 50 Mouse + Controller + Keyboard packets
        for (uint16_t i = 0; i < 50; ++i) {
            const uint64_t t = 2200 + i * 5;
            mp.seq_num = static_cast<uint16_t>(2 + i);
            check(cm.validateMouseSequence(42, mp.seq_num, ep2, t), "Interleaved mouse packet accepted");
            mh.handlePacket(mp);
            cp.seq_num = static_cast<uint16_t>(7 + i);
            cm.handleControllerPacket(cp, ep2, t, t * 1000);
            kp.seq_num = static_cast<uint16_t>(2 + i);
            kh.handlePacket(kp, t, dup);
            check(!dup, "Interleaved keyboard packet accepted");
        }
        check(mh.injectedEventsCount() == 51, "All 50 interleaved mouse bursts injected cleanly");
    }

    // 10. v2.2 Shared Clipboard (0x07/0x09) Persian multi-byte chunking, reassembly, anti-echo & MediaHandler (0x08)
    {
        check(sizeof(ClipboardChunkHeader) == 12, "ClipboardChunkHeader == 12 bytes");
        check(sizeof(RemoteActionPacket)   == 12, "RemoteActionPacket == 12 bytes");
        check(sizeof(ClipboardAckPacket)   == 8,  "ClipboardAckPacket == 8 bytes");

        // Build >2500B Persian UTF-8 string so chunk boundaries cut directly across multi-byte UTF-8 chars!
        std::string persian;
        const std::string sample = "\xD8\xB3\xD9\x84\xD8\xA7\xD9\x85 ApexPad \xDA\xA9\xD9\x84\xDB\x8C\xD9\xBE\xE2\x80\x8C\xD8\xA8\xD9\x88\xD8\xB1\xD8\xAF https://example.com/test\n";
        while (persian.size() < 2600) persian += sample;

        auto packets = chunkClipboardUtf8(persian, 5, 101, kClipboardFlagPhoneToPc);
        check(packets.size() == 3, "2600+ B Persian UTF-8 splits cleanly into 3 chunks (<=1024B each)");

        ClipboardReassembler reasm;
        std::string outUtf8;
        uint16_t outFlags = 0;
        bool wasDup = false;
        // Feed out-of-order: chunk 2, chunk 0, duplicate chunk 0, then chunk 1!
        check(!reasm.feedChunk(packets[2].data(), packets[2].size(), outUtf8, outFlags, wasDup) && !wasDup,
              "ClipboardReassembler buffers out-of-order chunk 2");
        check(!reasm.feedChunk(packets[0].data(), packets[0].size(), outUtf8, outFlags, wasDup) && !wasDup,
              "ClipboardReassembler buffers chunk 0");
        check(!reasm.feedChunk(packets[0].data(), packets[0].size(), outUtf8, outFlags, wasDup) && wasDup,
              "ClipboardReassembler suppresses duplicate chunk 0");
        check(reasm.feedChunk(packets[1].data(), packets[1].size(), outUtf8, outFlags, wasDup) && !wasDup,
              "ClipboardReassembler completes on final chunk 1");
        check(outUtf8 == persian && outFlags == kClipboardFlagPhoneToPc,
              "Persian UTF-8 multi-byte text reassembles byte-for-byte identically across chunk splits");

        // Retransmit after completion must be suppressed as duplicate
        check(!reasm.feedChunk(packets[1].data(), packets[1].size(), outUtf8, outFlags, wasDup) && wasDup,
              "ClipboardReassembler suppresses post-completion retransmit");

        // Anti-echo guard prevents PC <-> Phone feedback loop
        ClipboardAntiEcho antiEcho;
        antiEcho.markInjectedFromRemote(sample, 1000);
        check(antiEcho.shouldSuppressLocalUpdate(sample, 1400),
              "ClipboardAntiEcho suppresses remote-injected echo within window");
        check(!antiEcho.shouldSuppressLocalUpdate("Different PC clipboard text", 1450),
              "ClipboardAntiEcho allows genuinely new local PC text");

        // MediaHandler (dry-run): Core Audio Mic Mute toggle + dedup + Presentation/System actions
        MediaHandler media;
        media.setDryRun(true);
        RemoteActionPacket rp = {};
        rp.packet_type = kPacketTypeRemoteAction;
        rp.client_id   = 5;
        rp.seq_num     = 1;
        rp.action_id   = kRemoteMicMuteToggle;
        uint8_t flagsOut = 0;
        bool mediaDup = false;
        media.handlePacket(rp, 1000, flagsOut, mediaDup);
        check(!mediaDup && (flagsOut & kRemoteStateMicValid) != 0 && (flagsOut & kRemoteStateMicMuted) != 0,
              "MediaHandler toggles mic mute ON and returns valid muted state");
        // Duplicate seq must NOT unmute!
        media.handlePacket(rp, 1020, flagsOut, mediaDup);
        check(mediaDup && (flagsOut & kRemoteStateMicMuted) != 0 && media.actionsExecutedCount() == 1,
              "MediaHandler suppresses duplicate UDP retransmit (no double mic toggle)");
        rp.seq_num = 2;
        rp.action_id = kRemoteSlideStartCurrent;
        media.handlePacket(rp, 1050, flagsOut, mediaDup);
        rp.seq_num = 3;
        rp.action_id = kRemoteScreenshotClip;
        media.handlePacket(rp, 1080, flagsOut, mediaDup);
        check(media.actionsExecutedCount() == 3 && media.lastExecutedActionId() == kRemoteScreenshotClip,
              "MediaHandler executes Presentation & Screenshot actions cleanly");
    }

    // 11. v2.3/v2.4 SystemTelemetryPacket (0x0B, 48B), SystemSpecsPacket (0x0E, 256B), ActiveProfileHint (0x0C, 40B),
    //     ActionMacro (0x0A/0x0D), Seamless USB <-> Wi-Fi Slot Continuity, ActiveWindowWatcher & MacroExecutor Security/Order
    {
        check(sizeof(ActionMacroHeader)       == 12,  "ActionMacroHeader == 12 bytes");
        check(sizeof(SystemTelemetryPacket)   == 48,  "SystemTelemetryPacket v2.4 == 48 bytes");
        check(sizeof(SystemSpecsPacket)       == 256, "SystemSpecsPacket v2.4 == 256 bytes");
        check(sizeof(ActiveProfileHintPacket) == 40,  "ActiveProfileHintPacket == 40 bytes");
        check(sizeof(ActionMacroAckPacket)    == 8,   "ActionMacroAckPacket == 8 bytes");
        check(expectedPacketSize(kPacketTypeActionMacro)  == 12 &&
              expectedPacketSize(kPacketTypeSysTelemetry) == 48 &&
              expectedPacketSize(kPacketTypeSysSpecs)     == 256 &&
              expectedPacketSize(kPacketTypeProfileHint)  == 40 &&
              expectedPacketSize(kPacketTypeMacroAck)     == 8,
              "expectedPacketSize maps 0x0A->12B, 0x0B->48B, 0x0C->40B, 0x0D->8B, 0x0E->256B");

        // SystemMonitor live hardware sample + static SystemSpecsPacket (safe NVML / DXGI / SMBIOS / fallback)
        SystemMonitor mon;
        SystemTelemetryPacket tel = mon.collectSampleNow(1, 5000);
        check(tel.packet_type == kPacketTypeSysTelemetry && tel.ram_total_mb > 0 && tel.ram_usage_pct <= 100 &&
              tel.cpu_usage_pct <= 100 && tel.gpu_usage_pct <= 100,
              "SystemMonitor collects valid 48B hardware telemetry snapshot safely");

        SystemSpecsPacket specs = mon.collectSystemSpecs(2, "F1_24.exe");
        check(specs.packet_type == kPacketTypeSysSpecs &&
              specs.cpu_name[sizeof(specs.cpu_name) - 1] == '\0' &&
              specs.gpu_name[sizeof(specs.gpu_name) - 1] == '\0' &&
              specs.ram_spec[sizeof(specs.ram_spec) - 1] == '\0' &&
              specs.os_name[sizeof(specs.os_name) - 1] == '\0' &&
              specs.active_app[sizeof(specs.active_app) - 1] == '\0' &&
              std::string(specs.cpu_name).size() > 0 &&
              std::string(specs.gpu_name).size() > 0 &&
              std::string(specs.ram_spec).size() > 0 &&
              std::string(specs.os_name).size() > 0 &&
              std::string(specs.active_app) == "F1_24.exe" &&
              specs.cpu_cores > 0 && specs.cpu_threads >= specs.cpu_cores,
              "SystemMonitor collects real null-terminated 256B SystemSpecsPacket (CPU/GPU/RAM/OS/App)");

        // v2.4 FpsCollector exact math & graceful N/A fallback (never fabricates fake FPS!)
        uint64_t ts60[61] = {};
        for (int i = 0; i <= 60; ++i) ts60[i] = 1'000'000ULL + static_cast<uint64_t>(i) * 16667ULL;
        const FpsSample s60 = FpsCollector::computeFpsFromTimestampsUs(ts60, 61, ts60[60] + 5000ULL, kTelemetryExtraFpsEtw);
        check(s60.valid && s60.fpsX10 >= 598 && s60.fpsX10 <= 602 &&
              s60.frametimeMsX10 >= 166 && s60.frametimeMsX10 <= 168 &&
              (s60.extraFlags & kTelemetryExtraFpsValid) != 0 &&
              (s60.extraFlags & kTelemetryExtraFpsEtw) != 0,
              "FpsCollector computes accurate 60.0 FPS / 16.7 ms from DXGI Present intervals");

        const FpsSample sStale = FpsCollector::computeFpsFromTimestampsUs(ts60, 61, ts60[60] + 2'500'000ULL, kTelemetryExtraFpsEtw);
        check(!sStale.valid && sStale.fpsX10 == kTelemetryFpsUnavailable && (sStale.extraFlags & kTelemetryExtraFpsValid) == 0,
              "FpsCollector degrades cleanly to FPS_VALID=0 (0xFFFF) when frames are stale >1.5s");

        const FpsSample sSingle = FpsCollector::computeFpsFromTimestampsUs(ts60, 1, ts60[0] + 1000ULL, kTelemetryExtraFpsEtw);
        check(!sSingle.valid && sSingle.fpsX10 == kTelemetryFpsUnavailable,
              "FpsCollector rejects <2 frames cleanly without fabricating FPS");

        // Seamless USB TCP -> Wi-Fi UDP Slot Continuity (same client_id keeps P1 & DS4 mode, ZERO P2!)
        ControllerManager cm;
        check(cm.initialize(EmulationMode::Xbox360, true, nullptr, nullptr, [](const std::string&) {}),
              "ControllerManager initializes for USB <-> Wi-Fi continuity test");
        ClientEndpoint usbTcpEp = {};
        usbTcpEp.kind      = TransportKind::Tcp;
        usbTcpEp.tcpSocket = static_cast<SOCKET>(777);

        HeartbeatPacket hb = {};
        hb.packet_type              = kPacketTypeHeartbeat;
        hb.client_id                = 88;
        hb.seq_num                  = 1;
        hb.requested_emulation_mode = kEmuModeDs4;
        hb.transport_flags          = kTransportFlagUsb | kTransportFlagMonitorSub | kTransportFlagMonitor2Hz;
        HeartbeatPacket rsp = {};
        cm.handleHeartbeatPacket(hb, usbTcpEp, 1000, rsp);
        check(rsp.assigned_slot == 1 && cm.activeSlotCount() == 1 && cm.getMonitorSubscribers().size() == 1,
              "USB TCP client 88 binds P1 in DS4 mode with 2Hz Monitor subscription");

        // Simulate abrupt USB cable unplug (TCP socket closed): slot MUST stay held (not unplugged!)
        cm.onTcpDisconnected(usbTcpEp.tcpSocket);
        auto snapAfterDrop = cm.getSlotSnapshots();
        check(cm.activeSlotCount() == 1 && snapAfterDrop[0].occupied && snapAfterDrop[0].isNeutralized,
              "USB TCP disconnect neutralizes P1 & holds slot for seamless Wi-Fi failover");

        // Phone immediately fails over to Wi-Fi UDP (<1s) with same client_id=88
        ClientEndpoint wifiEp = {};
        wifiEp.kind = TransportKind::Udp;
        wifiEp.udpAddr.sin_family = AF_INET;
        wifiEp.udpAddr.sin_addr.s_addr = htonl(0xC0A80164u); // 192.168.1.100
        wifiEp.udpAddr.sin_port = htons(55123);
        hb.seq_num                  = 2;
        hb.requested_emulation_mode = kEmuModeKeep;
        hb.transport_flags          = 0; // Wi-Fi, Monitor unsubscribed
        cm.handleHeartbeatPacket(hb, wifiEp, 1450, rsp);
        auto snapAfterWifi = cm.getSlotSnapshots();
        check(rsp.assigned_slot == 1 && cm.activeSlotCount() == 1 &&
              snapAfterWifi[0].mode == EmulationMode::DualShock4 &&
              !snapAfterWifi[0].isUsb && cm.getMonitorSubscribers().empty(),
              "Wi-Fi failover reuses exact P1 slot & DS4 mode with zero duplicate P2");

        // ActiveWindowWatcher rule matching & JSON round-trip
        auto rules = ActiveWindowWatcher::defaultRules();
        AutoProfileRule matched = {};
        check(ActiveWindowWatcher::matchRuleForExe(rules, "f1_24.EXE", matched) &&
              matched.targetMode == kHintModeRacing && matched.profileName == "F1 Sim",
              "ActiveWindowWatcher matches F1_24.exe case-insensitively -> F1 Sim");
        check(!ActiveWindowWatcher::matchRuleForExe(rules, "chrome.exe", matched),
              "ActiveWindowWatcher respects disabled browser rule by default");
        const auto hint = ActiveWindowWatcher::buildHintPacket(matched);
        check(hint.packet_type == kPacketTypeProfileHint &&
              hint.target_mode == kHintModeRacing &&
              std::string(hint.profile_name) == "F1 Sim",
              "ActiveProfileHintPacket encodes target_mode and profile_name accurately");
        const std::string rulesJson = ActiveWindowWatcher::serializeRulesJson(true, rules);
        bool parsedEn = false;
        std::vector<AutoProfileRule> parsedRules;
        check(ActiveWindowWatcher::parseRulesJson(rulesJson, parsedEn, parsedRules) &&
              parsedEn && parsedRules.size() == rules.size(),
              "ActiveWindowWatcher JSON serialize/parse round-trip exact");

        // MacroExecutor allowlist security & TIMED_KEY_SEQUENCE execution order
        MacroExecutor mx;
        mx.setDryRun(true);
        mx.setAllowlist({{"notepad", "notepad.exe"}}, false);

        ActionMacroHeader mh = {};
        mh.packet_type = kPacketTypeActionMacro;
        mh.client_id   = 88;
        mh.seq_num     = 1;
        mh.action_type = kMacroLaunchAppOrUrl;
        const std::string evilCmd = "powershell.exe -c whoami";
        mh.payload_len = static_cast<uint16_t>(evilCmd.size());
        bool mDup = false;
        const uint8_t evilStatus = mx.handlePacket(mh, evilCmd.c_str(), 1000, mDup);
        check((evilStatus & kMacroAckFlagBlocked) != 0 && mx.blockedLaunchCount() == 1,
              "MacroExecutor strictly blocks unapproved remote LAUNCH_APP_OR_URL");

        mh.seq_num     = 2;
        const std::string safeId = "notepad";
        mh.payload_len = static_cast<uint16_t>(safeId.size());
        const uint8_t okStatus = mx.handlePacket(mh, safeId.c_str(), 1020, mDup);
        check((okStatus & kMacroAckFlagAccepted) != 0 && !mDup,
              "MacroExecutor accepts locally allowlisted launcher ID");

        mh.seq_num     = 3;
        mh.action_type = kMacroTimedKeySequence;
        const std::string seqSpec = "KEY_DOWN:LCTRL;KEY_TAP:C;DELAY_MS:120;KEY_UP:LCTRL";
        mh.payload_len = static_cast<uint16_t>(seqSpec.size());
        (void)mx.handlePacket(mh, seqSpec.c_str(), 1040, mDup);
        // Duplicate seq 3 must not re-run!
        (void)mx.handlePacket(mh, seqSpec.c_str(), 1055, mDup);
        check(mDup, "MacroExecutor suppresses duplicate UDP macro retry");
        const auto log = mx.takeDryRunExecutedSteps();
        check(log.size() == 5 &&
              log[0] == "LAUNCH:notepad.exe" &&
              log[1] == "KEY_DOWN:LCTRL" &&
              log[2] == "KEY_TAP:C" &&
              log[3] == "DELAY_MS:120" &&
              log[4] == "KEY_UP:LCTRL",
              "MacroExecutor executes allowlisted launch & TIMED_KEY_SEQUENCE in exact order");
    }

    // 12. v2.5 SipHash-2-4 Auth, Pairing (0x0F), F1/Forza Telemetry (0x10), RFC 3550 Profiler & .apexpad Backup/Sync (0x11)
    {
        check(sizeof(PairingHandshakePacket) == 96, "PairingHandshakePacket (0x0F) == 96 bytes");
        check(sizeof(RacingTelemetryPacket)  == 24, "RacingTelemetryPacket (0x10) == 24 bytes");
        check(sizeof(ConfigSyncChunkHeader)  == 12, "ConfigSyncChunkHeader (0x11) == 12 bytes");
        check(sizeof(ConfigSyncAckPacket)    == 8,  "ConfigSyncAckPacket (0x12) == 8 bytes");
        check(sizeof(AuthEnvelopeHeader)     == 8,  "AuthEnvelopeHeader (0xAA) == 8 bytes");

        // Official SipHash-2-4 reference test vector (key=00..0f, msg=00..0e -> 0xa129ca6149be45e5ULL)
        uint8_t tvKey[16], tvMsg[15];
        for (int i = 0; i < 16; ++i) tvKey[i] = static_cast<uint8_t>(i);
        for (int i = 0; i < 15; ++i) tvMsg[i] = static_cast<uint8_t>(i);
        check(sipHash24(tvKey, tvMsg, 15) == 0xa129ca6149be45e5ULL,
              "SipHash-2-4 matches official RFC/reference test vector (0xa129ca6149be45e5)");

        // ReplayWindow64 anti-replay checks
        ReplayWindow64 rw;
        check(!rw.checkAndAccept(0), "ReplayWindow64 rejects counter 0");
        check(rw.checkAndAccept(1) && rw.checkAndAccept(5) && rw.checkAndAccept(3),
              "ReplayWindow64 accepts ascending & in-window out-of-order counters");
        check(!rw.checkAndAccept(3) && !rw.checkAndAccept(5),
              "ReplayWindow64 rejects duplicate replayed counters");
        check(rw.checkAndAccept(70) && !rw.checkAndAccept(2),
              "ReplayWindow64 drops counters older than 64-packet sliding window");

        // PacketAuthManager: QR fast-trust, PIN challenge -> Allow/Deny, re-auth proof & 0xAA tamper rejection
        PacketAuthManager pam;
        pam.initialize("NUL");
        const std::string qrHex = pam.qrSecretHex();
        uint8_t qrRaw[16] = {};
        check(hexToBytes(qrHex, qrRaw, 16), "PacketAuthManager exposes valid 128-bit QR secret");

        PairingHandshakePacket req = {};
        req.packet_type = kPacketTypePairing;
        req.client_id   = 11;
        req.seq_num     = 1;
        req.stage       = kPairStageRequest;
        req.flags       = kPairFlagViaQrPreauth;
        for (int i = 0; i < 16; ++i) req.device_id[i] = static_cast<uint8_t>(0xB0 + i);
        std::strcpy(req.device_name, "Poco X3 GT");
        std::memcpy(req.token_or_key, qrRaw, 16);

        PairingHandshakePacket rsp = {};
        bool newPrompt = false;
        check(pam.handlePairingRequest(req, "192.168.1.55", 1000, rsp, newPrompt) &&
              rsp.stage == kPairStageApproved && !newPrompt && pam.isClientAuthenticated(11),
              "QR Fast-Trust approves phone immediately with zero extra click");
        uint8_t issuedKey[16] = {};
        std::memcpy(issuedKey, rsp.token_or_key, 16);
        check(pam.qrSecretHex() != qrHex, "One-time QR secret rotates immediately after fast-trust grant");

        // Wrap & verify 0xAA envelope + reject tampered byte + reject replay
        ControllerStatePacket inner = {};
        inner.packet_type = kPacketTypeController;
        inner.client_id   = 11;
        inner.seq_num     = 7;
        inner.lx          = 12345;
        uint8_t envBuf[64] = {};
        const std::size_t envLen = sizeof(AuthEnvelopeHeader) + sizeof(inner) + kAuthTagBytes;
        AuthEnvelopeHeader eh = {};
        eh.packet_type  = kPacketTypeAuthEnvelope;
        eh.client_id    = 11;
        eh.inner_len    = sizeof(inner);
        eh.auth_counter = 1;
        std::memcpy(envBuf, &eh, sizeof(eh));
        std::memcpy(envBuf + sizeof(eh), &inner, sizeof(inner));
        const uint64_t tag = sipHash24(issuedKey, envBuf, sizeof(eh) + sizeof(inner));
        std::memcpy(envBuf + sizeof(eh) + sizeof(inner), &tag, sizeof(tag));

        const uint8_t* unwrapped = nullptr;
        std::size_t unwrappedLen = 0;
        uint8_t outCid = 0;
        check(pam.unwrapAndVerify(envBuf, envLen, unwrapped, unwrappedLen, outCid) &&
              unwrappedLen == sizeof(inner) && outCid == 11,
              "0xAA SipHash-2-4 authenticated envelope verifies cleanly");
        check(!pam.unwrapAndVerify(envBuf, envLen, unwrapped, unwrappedLen, outCid),
              "0xAA rejects replayed envelope counter 1");
        // Tamper 1 bit on counter 2 -> must reject!
        eh.auth_counter = 2;
        std::memcpy(envBuf, &eh, sizeof(eh));
        const uint64_t tag2 = sipHash24(issuedKey, envBuf, sizeof(eh) + sizeof(inner));
        std::memcpy(envBuf + sizeof(eh) + sizeof(inner), &tag2, sizeof(tag2));
        envBuf[sizeof(eh) + 6] ^= 0x01; // flip 1 bit in lx
        check(!pam.unwrapAndVerify(envBuf, envLen, unwrapped, unwrappedLen, outCid),
              "0xAA strictly rejects 1-bit tampered payload");

        // Repeat session re-auth proof (zero popups!)
        PairingHandshakePacket reauthReq = {};
        reauthReq.packet_type = kPacketTypePairing;
        reauthReq.client_id   = 22;
        reauthReq.seq_num     = 5;
        reauthReq.stage       = kPairStageRequest;
        reauthReq.flags       = kPairFlagReauthProof;
        std::memcpy(reauthReq.device_id, req.device_id, 16);
        std::strcpy(reauthReq.device_name, "Poco X3 GT");
        const uint64_t proof = PacketAuthManager::computeReauthProof(issuedKey, req.device_id, 5);
        std::memcpy(reauthReq.token_or_key, &proof, sizeof(proof));
        check(pam.handlePairingRequest(reauthReq, "192.168.1.55", 2000, rsp, newPrompt) &&
              rsp.stage == kPairStageApproved && !newPrompt && pam.isClientAuthenticated(22),
              "Paired phone re-authenticates via SipHash proof with zero prompts");

        // First-time unknown LAN device -> 6-digit PIN challenge -> Deny & Allow
        PairingHandshakePacket newReq = {};
        newReq.packet_type = kPacketTypePairing;
        newReq.client_id   = 33;
        newReq.seq_num     = 1;
        newReq.stage       = kPairStageRequest;
        for (int i = 0; i < 16; ++i) newReq.device_id[i] = static_cast<uint8_t>(0xE0 + i);
        std::strcpy(newReq.device_name, "Guest Phone");
        check(pam.handlePairingRequest(newReq, "192.168.1.77", 3000, rsp, newPrompt) &&
              rsp.stage == kPairStageChallenge && newPrompt && rsp.verification_code[0] >= '1',
              "First-time LAN phone triggers 6-digit PIN challenge prompt");
        uint8_t resolvedCid = 0;
        check(pam.resolvePendingPairing(false, resolvedCid, rsp) &&
              rsp.stage == kPairStageRejected && resolvedCid == 33 && !pam.isClientAuthenticated(33),
              "Denying pending pairing rejects phone cleanly");

        // Revoke our test device cleanly
        pam.revokeTrustedDevice(bytesToHexLower(req.device_id, 16));

        // F1 2024 (29B header, IDs 6 & 7) & Forza 311B Dash bounds-checked parsers
        RacingTelemetryListener::ParsedTelemetryState rtState;
        std::vector<uint8_t> shortBad(12, 0);
        check(!RacingTelemetryListener::parseF1UdpPacket(shortBad.data(), shortBad.size(), rtState),
              "F1 parser rejects truncated packet safely");
        std::vector<uint8_t> f1Tel(29 + 22 * 60, 0);
        const uint16_t f1Fmt = 2024;
        std::memcpy(f1Tel.data() + 0, &f1Fmt, 2);
        f1Tel[6]  = 6; // CarTelemetry
        f1Tel[27] = 2; // playerCarIdx = 2
        const std::size_t carBase = 29 + 2 * 60;
        const uint16_t spd = 312;
        const float brake = 0.95f;
        const uint16_t rpm = 11800;
        std::memcpy(f1Tel.data() + carBase + 0, &spd, 2);
        std::memcpy(f1Tel.data() + carBase + 10, &brake, 4);
        f1Tel[carBase + 15] = 7; // 7th gear
        std::memcpy(f1Tel.data() + carBase + 16, &rpm, 2);
        f1Tel[carBase + 18] = 1; // DRS active
        f1Tel[carBase + 19] = 96; // 96% shift point!
        f1Tel[carBase + 56] = 1;  // Rumble strip kerb
        check(RacingTelemetryListener::parseF1UdpPacket(f1Tel.data(), f1Tel.size(), rtState) &&
              rtState.valid && rtState.speedKmh == 312 && rtState.gear == 7 &&
              rtState.revLightsPct == 96 && rtState.drsActive &&
              rtState.kerbIntensity > 150 && rtState.wheelLockIntensity > 100,
              "F1 2024 CarTelemetry parser extracts speed, gear, shift%, DRS, kerb & wheel-lock accurately");

        std::vector<uint8_t> forzaDash(311, 0);
        const int32_t raceOn = 1;
        const float fMaxRpm = 9000.0f, fCurRpm = 8550.0f, fSlip = 1.6f, fRumble = 0.8f, fSpeedMs = 60.0f;
        std::memcpy(forzaDash.data() + 0, &raceOn, 4);
        std::memcpy(forzaDash.data() + 8, &fMaxRpm, 4);
        std::memcpy(forzaDash.data() + 16, &fCurRpm, 4);
        std::memcpy(forzaDash.data() + 84, &fSlip, 4);
        std::memcpy(forzaDash.data() + 148, &fRumble, 4);
        std::memcpy(forzaDash.data() + 232 + 12, &fSpeedMs, 4);
        forzaDash[232 + 72] = 220; // heavy brake
        forzaDash[232 + 75] = 4;   // 4th gear
        RacingTelemetryListener::ParsedTelemetryState fzState;
        check(RacingTelemetryListener::parseForzaUdpPacket(forzaDash.data(), forzaDash.size(), fzState) &&
              fzState.valid && fzState.speedKmh == 216 && fzState.gear == 4 &&
              fzState.revLightsPct == 95 && fzState.kerbIntensity > 150 && fzState.wheelLockIntensity > 100,
              "Forza Dash 311B parser extracts speed, gear, RPM%, kerb & lockup accurately");

        // RFC 3550 Smoothed Jitter & P95 RTT Profiler math
        NetworkProfiler np;
        for (int i = 0; i < 20; ++i) np.recordRttSample((i % 2 == 0) ? 2.0f : 6.0f, 0.5f);
        auto pSnap = np.snapshot(false, false);
        check(pSnap.sampleCount == 20 && pSnap.minRttMs == 2.0f && pSnap.p95RttMs == 6.0f &&
              pSnap.jitterMs > 2.5f && pSnap.jitterMs < 4.0f,
              "NetworkProfiler computes accurate RFC 3550 smoothed jitter & P95 RTT");

        // .apexpad Backup round-trip (MUST exclude private keys!) + 0x11 ConfigSync chunk/reassemble
        DesktopBackupBundle bk;
        bk.autoProfileRules = ActiveWindowWatcher::defaultRules();
        bk.streamDeck       = ConfigBackupManager::defaultDesktopDeck();
        bk.racingTelemetry.f1Port = 20778;
        bk.lightTheme       = true;
        const std::string bkJson = ConfigBackupManager::serializeBundleJson(bk);
        check(bkJson.find("shared_key") == std::string::npos &&
              bkJson.find("trusted_devices") == std::string::npos,
              ".apexpad export strictly excludes private pairing keys");
        DesktopBackupBundle parsedBk;
        check(ConfigBackupManager::parseBundleJson(bkJson, parsedBk) &&
              parsedBk.racingTelemetry.f1Port == 20778 && parsedBk.lightTheme &&
              parsedBk.streamDeck.tiles.size() == bk.streamDeck.tiles.size(),
              ".apexpad backup serialize/parse round-trip exact");

        const std::string deckJson = ConfigBackupManager::serializeStreamDeckSyncJson(bk.streamDeck);
        const auto syncPkts = ConfigBackupManager::chunkConfigSyncUtf8(
            deckJson, 11, 42, kConfigSyncFlagPcToPhone | kConfigSyncFlagStreamDeck);
        ConfigSyncReassembler csReasm;
        std::string outDeck;
        uint16_t outSyncFlags = 0;
        bool syncDone = false, syncDup = false;
        for (const auto& sp : syncPkts) {
            if (csReasm.feedChunk(sp.data(), sp.size(), outDeck, outSyncFlags, syncDup)) syncDone = true;
        }
        check(syncDone && outDeck == deckJson && (outSyncFlags & kConfigSyncFlagStreamDeck) != 0,
              "ConfigSyncChunkPacket (0x11) chunks & reassembles Stream Deck JSON identically");
    }

    // 13. SFR v2.6: Audio Broadcast Protocol (0x13/0x14/0x15), IMA-ADPCM 48kHz 10ms, Glitch-Free Leave Chime,
    //     Strict Per-Device Opt-In Consent & Explicit Phone-as-Source Approval
    {
        check(sizeof(AudioControlPacket)     == 48, "AudioControlPacket (0x13) == 48 bytes");
        check(sizeof(AudioFramePacketHeader) == 16, "AudioFramePacketHeader (0x14) == 16 bytes");
        check(sizeof(AudioClockSyncPacket)   == 32, "AudioClockSyncPacket (0x15) == 32 bytes");
        check(expectedPacketSize(kPacketTypeAudioControl) == 48 &&
              expectedPacketSize(kPacketTypeAudioFrame)   == 16 &&
              expectedPacketSize(kPacketTypeAudioClock)   == 32,
              "expectedPacketSize maps 0x13->48B, 0x14->16B hdr, 0x15->32B");

        // 13a. Deterministic zero-crossing integer stereo triangle wave (375 Hz L / 300 Hz R) for C++ <-> Kotlin parity
        std::array<int16_t, 960> pcmIn = {};
        for (int i = 0; i < 480; ++i) {
            const int pL = i % 128;
            const int sL = (pL < 32) ? (pL * 500) : ((pL < 96) ? (16000 - (pL - 32) * 500) : (-16000 + (pL - 96) * 500));
            const int pR = i % 160;
            const int sR = (pR < 40) ? (pR * 350) : ((pR < 120) ? (14000 - (pR - 40) * 350) : (-14000 + (pR - 120) * 350));
            pcmIn[static_cast<std::size_t>(i * 2)]     = static_cast<int16_t>(sL);
            pcmIn[static_cast<std::size_t>(i * 2 + 1)] = static_cast<int16_t>(sR);
        }
        ImaAdpcmState encL, encR;
        std::array<uint8_t, ImaAdpcmCodec::kStereo10msBytes> adpcm = {};
        const std::size_t encLen = ImaAdpcmCodec::encodeStereo(pcmIn.data(), 480, encL, encR, adpcm.data(), adpcm.size());
        check(encLen == 488, "IMA-ADPCM stereo 48kHz 10ms encodes to exact 488 bytes");

        // Compute FNV-1a 32-bit hash over 488-byte ADPCM frame for cross-language verification
        uint32_t fnv = 2166136261u;
        for (std::size_t i = 0; i < encLen; ++i) {
            fnv ^= adpcm[i];
            fnv *= 16777619u;
        }
        std::cout << "[INFO] IMA-ADPCM 488B Cross-Language FNV-1a = 0x" << std::hex << fnv << std::dec << "\n";

        std::array<int16_t, 960> pcmOut = {};
        const std::size_t decFrames = ImaAdpcmCodec::decodeStereo(adpcm.data(), encLen, 480, pcmOut.data());
        double sigPower = 0.0, errPower = 0.0;
        for (std::size_t i = 0; i < 960; ++i) {
            const double s = static_cast<double>(pcmIn[i]);
            const double e = s - static_cast<double>(pcmOut[i]);
            sigPower += s * s;
            errPower += e * e;
        }
        const double snrDb = 10.0 * std::log10(sigPower / std::max(1.0, errPower));
        std::cout << "[INFO] IMA-ADPCM 48kHz Stereo SNR = " << snrDb << " dB\n";
        check(decFrames == 480 && snrDb > 25.0, "IMA-ADPCM stereo decode achieves >25 dB SNR");

        // Mono 10ms check (244B)
        std::array<int16_t, 480> monoIn = {}, monoOut = {};
        for (int i = 0; i < 480; ++i) monoIn[static_cast<std::size_t>(i)] = pcmIn[static_cast<std::size_t>(i * 2)];
        ImaAdpcmState monoSt;
        std::array<uint8_t, ImaAdpcmCodec::kMono10msBytes> monoEnc = {};
        check(ImaAdpcmCodec::encodeMono(monoIn.data(), 480, monoSt, monoEnc.data(), monoEnc.size()) == 244 &&
              ImaAdpcmCodec::decodeMono(monoEnc.data(), 244, 480, monoOut.data()) == 480,
              "IMA-ADPCM mono 48kHz 10ms round-trips cleanly (244 B)");

        // 13b. Glitch-Free Procedural Leave Chime (180ms = 8640 stereo frames, additive clamp, zero overflow!)
        AudioChimeMixer chime;
        check(chime.totalFrames() == 8640 && !chime.isPlaying(), "AudioChimeMixer precomputes 8640 stereo frames (180 ms)");
        chime.triggerLeaveChime();
        check(chime.isPlaying(), "AudioChimeMixer activates lock-free on triggerLeaveChime()");
        std::array<int16_t, 960> loudBuf = {};
        for (int b = 0; b < 18; ++b) {
            for (std::size_t i = 0; i < 960; ++i) loudBuf[i] = (i % 2 == 0) ? 32767 : -32768;
            const bool mixed = chime.mixIntoStereoPcm(loudBuf.data(), 480);
            check(mixed, "AudioChimeMixer mixes block inside 180 ms window");
        }
        check(!chime.isPlaying(), "AudioChimeMixer finishes cleanly after exactly 8640 frames (18 x 10 ms)");
        std::array<int16_t, 960> cleanBuf = {};
        cleanBuf.fill(12345);
        check(!chime.mixIntoStereoPcm(cleanBuf.data(), 480) && cleanBuf[0] == 12345 && cleanBuf[959] == 12345,
              "AudioChimeMixer leaves underlying PCM untouched after completion");

        // 13c. Strict Per-Device Opt-In Consent + Non-Blocking Leave Chime Routing (3 Connected Devices!)
        AudioBroadcastEngine eng;
        eng.setDryRun(true);
        std::vector<std::pair<uint8_t, AudioControlPacket>> sentCtrls;
        std::vector<uint8_t> frameRecipients;
        std::vector<std::string> alerts;
        eng.setCallbacks(
            [&](uint8_t cid, const AudioControlPacket& p) { sentCtrls.push_back({cid, p}); },
            [&](uint8_t cid, const uint8_t*, std::size_t) { frameRecipients.push_back(cid); },
            [&](const std::string&, int, const std::string& msg) { alerts.push_back(msg); }
        );

        eng.syncConnectedSlot(1, 11, "Phone A", true);
        eng.syncConnectedSlot(2, 22, "Phone B", true);
        eng.syncConnectedSlot(3, 33, "Phone C", true);
        eng.startBroadcast();
        check(eng.acceptedSlotMask() == 0, "Start Broadcast invites phones without forcing audio (mask == 0)");

        // P1 & P2 explicitly ACCEPT; P3 explicitly DECLINES without joining!
        AudioControlPacket ac = {};
        ac.packet_type = kPacketTypeAudioControl;
        ac.command = kAudioCmdAcceptReceiver;
        eng.handleControlPacket(11, ac);
        eng.handleControlPacket(22, ac);
        sentCtrls.clear();
        ac.command = kAudioCmdDeclineReceiver;
        eng.handleControlPacket(33, ac);

        bool anyLeftWhenInvitedDeclined = false;
        for (const auto& sc : sentCtrls) {
            if (sc.second.command == kAudioCmdParticipantLeftNotify) anyLeftWhenInvitedDeclined = true;
        }
        check(!anyLeftWhenInvitedDeclined && !eng.chimeMixer().isPlaying(),
              "Declining an invite without joining emits ZERO leave notifications and ZERO chime");

        // Fan-out 10ms audio frame -> strictly P1 (cid 11) and P2 (cid 22), ZERO packets to declined P3 (cid 33)!
        frameRecipients.clear();
        const int sentCount = eng.encodeAndFanoutPcm10ms(kAudioDeviceIdPc, pcmIn.data(), 1000);
        const bool p1Got = std::find(frameRecipients.begin(), frameRecipients.end(), 11) != frameRecipients.end();
        const bool p2Got = std::find(frameRecipients.begin(), frameRecipients.end(), 22) != frameRecipients.end();
        const bool p3Got = std::find(frameRecipients.begin(), frameRecipients.end(), 33) != frameRecipients.end();
        check(sentCount == 2 && p1Got && p2Got && !p3Got,
              "Audio fan-out streams strictly to 2 ACCEPTED devices and sends 0 frames to DECLINED device");

        // Now active listener P2 leaves -> MUST emit PARTICIPANT_LEFT_NOTIFY strictly to remaining ACCEPTED P1 + trigger chime!
        sentCtrls.clear();
        ac.command = kAudioCmdDeclineReceiver;
        eng.handleControlPacket(22, ac);
        bool leftSentToP1 = false, leftSentToP3 = false;
        for (const auto& sc : sentCtrls) {
            if (sc.second.command == kAudioCmdParticipantLeftNotify) {
                if (sc.first == 11) leftSentToP1 = true;
                if (sc.first == 33) leftSentToP3 = true;
            }
        }
        check(leftSentToP1 && !leftSentToP3 && eng.chimeMixer().isPlaying(),
              "Active participant leaving emits PARTICIPANT_LEFT_NOTIFY strictly to remaining ACCEPTED listeners + chime");

        // P1 continues receiving live 0x14 frames uninterrupted right after P2 leaves!
        frameRecipients.clear();
        check(eng.encodeAndFanoutPcm10ms(kAudioDeviceIdPc, pcmIn.data(), 11000) == 1 &&
              frameRecipients.size() == 1 && frameRecipients[0] == 11,
              "Remaining ACCEPTED listener continues receiving 0x14 frames without dropout");

        // Explicit Phone-as-Source Consent: REQUEST_SOURCE -> DECLINE_SOURCE must NOT start capture!
        alerts.clear();
        eng.selectReferenceSource(1); // P1
        ac.command = kAudioCmdDeclineSource;
        eng.handleControlPacket(11, ac);
        const auto srcSnap = eng.getSnapshot();
        check(srcSnap.devices[1].state != kAudioStateSourceActive && !alerts.empty(),
              "Declined Phone-as-Source request never activates capture and raises Host alert");

        // NTP 0x15 Clock Sync reply preserves client_t1_us verbatim
        AudioClockSyncPacket clkReq = {};
        clkReq.packet_type = kPacketTypeAudioClock;
        clkReq.client_id = 11;
        clkReq.seq_num = 5;
        clkReq.client_t1_us = 123456789ULL;
        const auto clkRsp = eng.buildClockSyncReply(clkReq, 500000ULL, 500050ULL);
        check(clkRsp.client_t1_us == 123456789ULL && clkRsp.host_rx_t2_us == 500000ULL && clkRsp.host_tx_t3_us == 500050ULL,
              "AudioClockSyncPacket (0x15) echoes t1 and stamps t2/t3 accurately");
    }

    // 14. SFR v2.7: Part 0 Core Audio/Remote State + Part 1 PTT Auto-Ducking + Part 2 Window Mirror
    //     + Part 3 SystemState (0x17) + Part 4 Sleep Timer (0x1A) + Part 5 Capabilities (0x16) & DiagLog
    {
        check(sizeof(CapabilityHandshakePacket) == 64 &&
              sizeof(SystemStatePacket)         == 128 &&
              sizeof(WindowMirrorControlPacket) == 48 &&
              sizeof(WindowMirrorFrameHeader)   == 20 &&
              sizeof(PowerControlPacket)        == 32,
              "SFR v2.7 binary packet sizes exact (64B / 128B / 48B / 20B hdr / 32B)");
        check(expectedPacketSize(kPacketTypeCapability)  == 64 &&
              expectedPacketSize(kPacketTypeSystemState) == 128 &&
              expectedPacketSize(kPacketTypeMirrorCtrl)  == 48 &&
              expectedPacketSize(kPacketTypeMirrorFrame) == 20 &&
              expectedPacketSize(kPacketTypePowerCtrl)   == 32,
              "expectedPacketSize maps 0x16..0x1A accurately");

        // Part 0: MediaHandler verified Core Audio speaker/mic + state-changed callback
        MediaHandler mh;
        mh.setDryRun(true);
        int stateChangedCalls = 0;
        mh.setStateChangedCallback([&]() { ++stateChangedCalls; });
        RemoteActionPacket rp = {};
        rp.packet_type = kPacketTypeRemoteAction;
        rp.client_id   = 9;
        rp.seq_num     = 1;
        rp.action_id   = kRemoteVolMute;
        uint8_t stFlags = 0;
        bool dup = false;
        mh.handlePacket(rp, 1000, stFlags, dup);
        check(!dup && (stFlags & kRemoteStateSpeakerValid) != 0 && (stFlags & kRemoteStateSpeakerMuted) != 0 &&
              (stFlags & kRemoteStateActionFailed) == 0 && stateChangedCalls == 1,
              "Part 0: MediaHandler speaker mute reports verified state & triggers stateChangedCallback");

        // Part 1: AutoDuckMixer smooth 60ms duck to 28%, int16 clamp-safe mix, 200ms smooth release
        AutoDuckMixer duck;
        std::array<int16_t, 960> stereo = {};
        std::array<int16_t, 480> voice  = {};
        voice.fill(14000);
        for (int f = 0; f < 6; ++f) {
            stereo.fill(32000);
            duck.processStereoFrame(stereo.data(), voice.data(), 480);
        }
        check(duck.currentGain() >= 0.27f && duck.currentGain() <= 0.29f && duck.isDucking(),
              "Part 1: AutoDuckMixer ramps media smoothly down to ~28% over 60ms (6 x 10ms)");
        // Verify loud mix never wraps int16
        stereo.fill(32767);
        voice.fill(32767);
        duck.processStereoFrame(stereo.data(), voice.data(), 480);
        check(stereo[0] == 32767 && stereo[959] == 32767,
              "Part 1: AutoDuckMixer clamps additive stereo+voice safely without int16 wrap");
        for (int f = 0; f < 30; ++f) {
            stereo.fill(10000);
            duck.processStereoFrame(stereo.data(), nullptr, 480);
        }
        check(duck.currentGain() >= 0.999f && !duck.isDucking(),
              "Part 1: AutoDuckMixer ramps smoothly back to 100% after PTT ends");

        // Part 1: PTT voice fan-out strictly excludes speaker (zero self-echo!)
        AudioBroadcastEngine pttEng;
        pttEng.setDryRun(true);
        std::vector<uint8_t> pttRecips;
        pttEng.setCallbacks(nullptr, [&](uint8_t cid, const uint8_t*, std::size_t) { pttRecips.push_back(cid); }, nullptr);
        pttEng.syncConnectedSlot(1, 11, "P1", true);
        pttEng.syncConnectedSlot(2, 22, "P2", true);
        pttEng.syncConnectedSlot(3, 33, "P3", true);
        pttEng.startBroadcast();
        AudioControlPacket ac = {};
        ac.packet_type = kPacketTypeAudioControl;
        ac.command     = kAudioCmdAcceptReceiver;
        pttEng.handleControlPacket(11, ac);
        pttEng.handleControlPacket(22, ac);
        ac.command     = kAudioCmdDeclineReceiver;
        pttEng.handleControlPacket(33, ac);

        std::array<uint8_t, sizeof(AudioFramePacketHeader) + ImaAdpcmCodec::kMono10msBytes> pttPkt = {};
        ImaAdpcmState pttSt;
        ImaAdpcmCodec::encodeMono(voice.data(), 480, pttSt, pttPkt.data() + sizeof(AudioFramePacketHeader), ImaAdpcmCodec::kMono10msBytes);
        AudioFramePacketHeader pttHdr = {};
        pttHdr.packet_type   = kPacketTypeAudioFrame;
        pttHdr.source_id     = 11;
        pttHdr.seq_num       = 1;
        pttHdr.codec_flags   = kAudioCodecImaAdpcm | kAudioCodecPttVoiceFrame;
        pttHdr.channels      = 1;
        pttHdr.frame_samples = 480;
        pttHdr.payload_len   = static_cast<uint16_t>(ImaAdpcmCodec::kMono10msBytes);
        std::memcpy(pttPkt.data(), &pttHdr, sizeof(pttHdr));
        pttEng.handleIncomingAudioFrame(11, pttPkt.data(), pttPkt.size());
        check(pttRecips.size() == 1 && pttRecips[0] == 22,
              "Part 1: PTT voice frame relays strictly to other ACCEPTED listeners (0 self-echo, 0 to declined)");

        // Part 2: Smart Window Mirror scaling, touch mapping, Annex-B detection & 0x19 chunking
        uint16_t ew = 0, eh = 0;
        WindowMirrorSession::computeEvenScaledSize(1920, 1080, 720, ew, eh);
        check(ew == 720 && (ew % 16) == 0 && (eh % 16) == 0 && eh >= 384 && eh <= 416,
              "Part 2: WindowMirror scales 1920x1080 -> 16px-aligned 720p preserving aspect ratio");
        int sx = 0, sy = 0;
        WindowMirrorSession::mapNormalizedTouchToRect(32768, 65535, 100, 200, 900, 600, sx, sy);
        check(sx >= 499 && sx <= 501 && sy == 599,
              "Part 2: WindowMirror touch coordinate mapping exact inside window bounds");
        const uint8_t sampleAnnexB[] = {0, 0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x65, 0x88};
        const uint8_t annexFlags = WindowMirrorSession::detectAnnexBFlags(sampleAnnexB, sizeof(sampleAnnexB));
        check((annexFlags & kMirrorFrameFlagSpsPps) != 0 && (annexFlags & kMirrorFrameFlagIdr) != 0,
              "Part 2: Annex-B parser detects SPS/PPS and IDR flags accurately");
        std::vector<uint8_t> bigFrame(3200, 0xAB);
        const auto chunks = WindowMirrorSession::chunkVideoFrame(7, 720, 400, annexFlags, 1234, bigFrame.data(), bigFrame.size());
        check(chunks.size() == 3 &&
              chunks[0].size() == sizeof(WindowMirrorFrameHeader) + 1400 &&
              chunks[1].size() == sizeof(WindowMirrorFrameHeader) + 1400 &&
              chunks[2].size() == sizeof(WindowMirrorFrameHeader) + 400,
              "Part 2: WindowMirrorFrameHeader (0x19) chunks 3200B payload into 1400+1400+400 cleanly");
        check(WindowMirrorSession::shortenAdapterName("NVIDIA GeForce RTX 3050 Laptop GPU") == "RTX 3050" &&
              WindowMirrorSession::shortenAdapterName("Intel(R) UHD Graphics") == "Intel UHD",
              "Part 2: WindowMirror adapter name formatter produces crisp short labels");
        check(WindowMirrorSession::formatPipelineReadout("WGC", "Intel UHD", "HW", true) ==
                  "Capture: WGC | Adapter: Intel UHD | Encoder: HW | Zero-Copy: YES",
              "Part 2: WindowMirror pipeline readout string matches transparent diagnostic format");
        WindowMirrorSession prefSession;
        prefSession.setGpuPreference(MirrorGpuPreference::DiscreteNvenc);
        check(prefSession.gpuPreference() == MirrorGpuPreference::DiscreteNvenc,
              "Part 2: WindowMirror GPU preference switches cleanly between Auto and Discrete (NVENC)");

        // Part 4: SleepTimerController 60s warning, cancel & expiry
        SleepTimerController stc;
        stc.setTimer(2, false, 10000); // 120 seconds -> expires at 130000 ms
        auto s1 = stc.tick(50000);     // 80s left -> active, NOT yet in 60s warning
        check(s1.active && !s1.warning60s && s1.remainingSec == 80 && !s1.expiredNow,
              "Part 4: SleepTimerController active at 80s without premature warning");
        auto s2 = stc.tick(75000);     // 55s left -> warning60s == true!
        check(s2.active && s2.warning60s && s2.remainingSec == 55 && !s2.expiredNow,
              "Part 4: SleepTimerController triggers 60-second warning accurately");
        check(stc.cancel() && !stc.peek(80000).active,
              "Part 4: SleepTimerController cancels cleanly before expiry");
        stc.setTimer(1, false, 100000); // 60s -> expires at 160000
        auto s3 = stc.tick(160000);
        check(s3.expiredNow && !s3.active,
              "Part 4: SleepTimerController fires expiredNow once at t=0");

        // Part 5: Capability compatibility & 64KB DiagLog circular wrap-around
        CapabilityHandshakePacket oldPeer = {};
        oldPeer.packet_type    = kPacketTypeCapability;
        oldPeer.protocol_major = 2;
        oldPeer.protocol_minor = 6;
        oldPeer.feature_bitmask = kCapAudioBroadcast;
        std::string reason;
        check(!SystemStateMonitor::isCapabilityCompatible(oldPeer, kCapWindowMirror, reason) && !reason.empty(),
              "Part 5: Capability handshake detects missing Window Mirror capability cleanly");
        oldPeer.feature_bitmask = kSfrV27AllCapabilities;
        check(SystemStateMonitor::isCapabilityCompatible(oldPeer, kCapWindowMirror, reason),
              "Part 5: Capability handshake accepts full v2.7 capability bitmask");

        DiagLog& dlog = DiagLog::instance();
        dlog.clearRingForTest();
        const std::string line(512, 'X');
        for (int i = 0; i < 160; ++i) {
            dlog.info("Test", "entry_" + std::to_string(i) + "_" + line);
        }
        const std::string dump = dlog.dumpRingText();
        check(dump.size() <= DiagLog::kRingCapacityBytes &&
              dump.find("entry_159_") != std::string::npos &&
              dump.find("entry_0_") == std::string::npos,
              "Part 5: DiagLog 64KB circular ring wraps cleanly keeping newest entries");
    }

    // 15. SFR v2.8: ConnectedRoster (0x1B), AuthorityMiniGame (0x1C), Decoupled Host/Authority, Dice & RPS
    {
        check(sizeof(RosterDeviceEntry) == 40 &&
              sizeof(ConnectedRosterPacket) == 216 &&
              sizeof(AuthorityMiniGamePacket) == 64,
              "v2.8 binary packet sizes exact (40B entry / 216B roster / 64B mini-game)");
        check(expectedPacketSize(kPacketTypeConnectedRoster) == 216 &&
              expectedPacketSize(kPacketTypeAuthorityGame) == 64,
              "expectedPacketSize maps 0x1B->216B and 0x1C->64B accurately");

        AuthorityManager am;
        am.setHostDisplayName("Laptop Hub");
        std::array<AuthorityPeerInfo, kMaxPlayerSlots> peers = {};
        peers[0] = {1, kRosterDeviceAndroidPhone, kRosterTransportWifi, 85, 22, true, true, false, "Phone B"};
        peers[1] = {2, kRosterDeviceAndroidPhone, kRosterTransportWifi, 70, 35, true, true, false, "Phone C"};
        check(am.syncConnectedPeers(peers, 0), "AuthorityManager registers connected peers cleanly");

        // Access control: non-authority Phone B (1) attempting DISCONNECT_PEER or TRANSFER_DIRECT MUST be rejected!
        AuthorityMiniGamePacket unauth = {};
        unauth.packet_type      = kPacketTypeAuthorityGame;
        unauth.sender_id        = 1;
        unauth.command          = kAuthCmdDisconnectPeer;
        unauth.target_device_id = 2;
        auto rej = am.handleCommand(unauth, 1000);
        check(!rej.accepted && rej.hasDirectReply &&
              rej.directReply.command == kAuthCmdActionRejected &&
              (rej.directReply.flags & kAuthFlagRejectedNotAuthority) != 0,
              "v2.8 Access Control: non-reference peer DISCONNECT_PEER strictly rejected");

        // Direct Authority Transfer (no game required): PC (0) hands Reference Authority to Phone B (1)
        auto xfer = am.requestDirectTransferFromPc(1, 2000);
        check(xfer.accepted && xfer.rosterChanged &&
              am.networkHostId() == 0 && am.authorityDeviceId() == 1,
              "v2.8 Decoupled Roles: networkHostId stays 0 while authorityDeviceId moves to Phone B (1)");

        // While Phone B holds authority, Network Host PC (0) attempting disconnect is REJECTED!
        auto pcBlocked = am.requestDisconnectPeerFromPc(2, 2100);
        check(!pcBlocked.accepted && pcBlocked.hasDirectReply &&
              pcBlocked.directReply.command == kAuthCmdActionRejected,
              "v2.8 Decoupled Roles: Network Host (0) rejected while Phone B (1) holds Reference");

        // Phone B (now Reference) disconnects Phone C (2) cleanly while Hotspot/Host stays intact!
        AuthorityMiniGamePacket kickC = {};
        kickC.packet_type      = kPacketTypeAuthorityGame;
        kickC.sender_id        = 1;
        kickC.command          = kAuthCmdDisconnectPeer;
        kickC.target_device_id = 2;
        auto kicked = am.handleCommand(kickC, 2200);
        check(kicked.accepted && kicked.disconnectSlotId == 2 && am.networkHostId() == 0,
              "v2.8 Decoupled Roles: active Reference Phone B disconnects Phone C cleanly");

        // Re-add Phone C and verify roster flags distinguish IS_NETWORK_HOST vs IS_AUTHORITY
        am.syncConnectedPeers(peers, 1);
        const ConnectedRosterPacket ros = am.buildRosterPacket(2500);
        check(ros.entry_count == 3 && ros.network_host_id == 0 && ros.authority_device_id == 1 &&
              (ros.entries[0].flags & kRosterFlagIsNetworkHost) != 0 &&
              (ros.entries[0].flags & kRosterFlagIsAuthority) == 0 &&
              (ros.entries[1].flags & kRosterFlagIsAuthority) != 0,
              "v2.8 ConnectedRosterPacket (0x1B) accurately tags decoupled Host vs Reference");

        // Dice Mini-Game (v2.8.1 Fix 5): INVITE_GAME MUST hold in AWAITING_CONSENT (zero rolls, authority unchanged!)
        // until BOTH current Reference (Phone B=1) AND peer (Phone C=2) explicitly approve!
        const uint8_t scriptedRolls[] = {4, 4, 2, 6};
        std::size_t rollIdx = 0;
        am.setCustomRngForTest([&](uint8_t, uint8_t) -> uint8_t {
            return scriptedRolls[rollIdx < 4 ? rollIdx++ : 3];
        });
        AuthorityMiniGamePacket diceReq = {};
        diceReq.packet_type      = kPacketTypeAuthorityGame;
        diceReq.sender_id        = 1; // Phone B (active Reference) requests Dice vs Phone C (2)
        diceReq.command          = kAuthCmdInviteGame;
        diceReq.game_type        = kAuthGameDice;
        diceReq.target_device_id = 2;
        diceReq.target_mask      = static_cast<uint8_t>((1u << 1) | (1u << 2));
        auto dicePending = am.handleCommand(diceReq, 3000);
        check(dicePending.accepted && !dicePending.rosterChanged &&
              am.getActiveMiniGame().consentPending && !am.getActiveMiniGame().active &&
              rollIdx == 0 && am.authorityDeviceId() == 1 &&
              dicePending.broadcastPackets.size() == 1 &&
              (dicePending.broadcastPackets[0].flags & kAuthFlagAwaitingConsent) != 0,
              "v2.8.1 Fix 5: INVITE_GAME holds in AWAITING_CONSENT with zero rolls & unchanged authority");

        // Now Phone C explicitly sends ACCEPT_GAME -> tie (4 vs 4) triggers sudden-death -> Phone C (6) beats Phone B (2)!
        AuthorityMiniGamePacket accC = {};
        accC.packet_type = kPacketTypeAuthorityGame;
        accC.sender_id   = 2;
        accC.command     = kAuthCmdAcceptGame;
        accC.round_id    = am.getActiveMiniGame().roundId;
        auto diceOut = am.handleCommand(accC, 3100);
        bool sawTie = false, sawCommit = false;
        for (const auto& bp : diceOut.broadcastPackets) {
            if (bp.command == kAuthCmdRoundResult && (bp.flags & kAuthFlagIsTie) != 0) sawTie = true;
            if (bp.command == kAuthCmdAuthorityCommit && bp.new_authority_id == 2) sawCommit = true;
        }
        check(diceOut.accepted && sawTie && sawCommit && am.authorityDeviceId() == 2 && !am.getActiveMiniGame().consentPending,
              "v2.8.1 Dice Mini-Game: explicit ACCEPT_GAME triggers tie reroll & winner takes Reference");

        // Rock-Paper-Scissors: verify ALL 9 combinations + tie auto-rematch + automatic authority commit!
        check(AuthorityManager::evaluateRpsPair(kRpsMoveRock, kRpsMoveRock) == 0 &&
              AuthorityManager::evaluateRpsPair(kRpsMovePaper, kRpsMovePaper) == 0 &&
              AuthorityManager::evaluateRpsPair(kRpsMoveScissors, kRpsMoveScissors) == 0 &&
              AuthorityManager::evaluateRpsPair(kRpsMoveRock, kRpsMoveScissors) == +1 &&
              AuthorityManager::evaluateRpsPair(kRpsMovePaper, kRpsMoveRock) == +1 &&
              AuthorityManager::evaluateRpsPair(kRpsMoveScissors, kRpsMovePaper) == +1 &&
              AuthorityManager::evaluateRpsPair(kRpsMoveScissors, kRpsMoveRock) == -1 &&
              AuthorityManager::evaluateRpsPair(kRpsMoveRock, kRpsMovePaper) == -1 &&
              AuthorityManager::evaluateRpsPair(kRpsMovePaper, kRpsMoveScissors) == -1,
              "v2.8 Rock-Paper-Scissors evaluates all 9 combinations accurately");

        // Live RPS match with mandatory consent: Phone C (2, Reference) invites PC (0) -> PC accepts -> Tie -> Rematch -> PC wins!
        AuthorityMiniGamePacket rpsInv = {};
        rpsInv.packet_type = kPacketTypeAuthorityGame;
        rpsInv.sender_id   = 2;
        rpsInv.command     = kAuthCmdInviteGame;
        rpsInv.game_type   = kAuthGameRps;
        rpsInv.target_mask = static_cast<uint8_t>((1u << 0) | (1u << 2));
        auto invOut = am.handleCommand(rpsInv, 4000);
        check(invOut.accepted && am.getActiveMiniGame().consentPending && !am.getActiveMiniGame().active,
              "v2.8.1 RPS invite holds in AWAITING_CONSENT until peer accepts");

        auto pcAccept = am.acceptMiniGameFromPc(am.getActiveMiniGame().roundId, 4050);
        check(pcAccept.accepted && am.getActiveMiniGame().active && !am.getActiveMiniGame().consentPending,
              "v2.8.1 RPS round opens strictly after explicit ACCEPT_GAME");

        AuthorityMiniGamePacket mC = {};
        mC.packet_type = kPacketTypeAuthorityGame; mC.sender_id = 2; mC.command = kAuthCmdSubmitMove; mC.move_value = kRpsMoveRock;
        AuthorityMiniGamePacket mPc = mC; mPc.sender_id = 0; mPc.move_value = kRpsMoveRock;
        am.handleCommand(mC, 4100);
        auto tieOut = am.handleCommand(mPc, 4200);
        check(tieOut.accepted && am.getActiveMiniGame().active && am.getActiveMiniGame().isTie,
              "v2.8 RPS tie triggers automatic rematch without changing authority");

        mC.move_value = kRpsMoveScissors;
        mPc.move_value = kRpsMoveRock;
        am.handleCommand(mC, 4300);
        auto winOut = am.handleCommand(mPc, 4400);
        check(winOut.accepted && winOut.rosterChanged && am.authorityDeviceId() == 0 && !am.getActiveMiniGame().active,
              "v2.8 RPS winner automatically receives Reference authority");

        // 16. SFR v2.8.1 Targeted Hotfix Regression Tests (Fix 2 FPS, Fix 4 Native Volume OSD + Mic HUD, Fix 5 Decline & 15s Timeout)
        // Fix 5a: Non-Reference peer challenges Reference -> Reference DECLINES -> cancelled, 0 rolls, authority unchanged!
        rollIdx = 0;
        AuthorityMiniGamePacket peerChall = {};
        peerChall.packet_type = kPacketTypeAuthorityGame;
        peerChall.sender_id   = 1; // Phone B (peer) challenges PC (0, current Reference)
        peerChall.command     = kAuthCmdInviteGame;
        peerChall.game_type   = kAuthGameDice;
        peerChall.target_mask = static_cast<uint8_t>((1u << 0) | (1u << 1));
        auto chPending = am.handleCommand(peerChall, 5000);
        check(chPending.accepted && am.getActiveMiniGame().consentPending && rollIdx == 0 && am.authorityDeviceId() == 0,
              "v2.8.1 Fix 5: Peer challenge holds in AWAITING_CONSENT without touching Reference authority");
        auto refDecline = am.declineMiniGameFromPc(am.getActiveMiniGame().roundId, 5200);
        check(refDecline.accepted && !am.getActiveMiniGame().consentPending && !am.getActiveMiniGame().active &&
              rollIdx == 0 && am.authorityDeviceId() == 0 &&
              refDecline.broadcastPackets.size() == 1 &&
              refDecline.broadcastPackets[0].command == kAuthCmdGameCancelled,
              "v2.8.1 Fix 5: Reference DECLINE_GAME aborts cleanly (0 rolls, authority unchanged)");

        // Fix 5b: Peer challenges Reference -> 15-second consent window expires -> GAME_TIMEOUT, 0 rolls, authority unchanged!
        auto chPending2 = am.handleCommand(peerChall, 6000);
        check(chPending2.accepted && am.getActiveMiniGame().consentPending,
              "v2.8.1 Fix 5: Second challenge enters 15s consent window");
        auto earlyTick = am.tick(20999);
        check(!earlyTick.accepted && am.getActiveMiniGame().consentPending,
              "v2.8.1 Fix 5: Consent stays pending before 15,000 ms deadline");
        auto expTick = am.tick(21000);
        check(expTick.accepted && !am.getActiveMiniGame().consentPending && rollIdx == 0 &&
              am.authorityDeviceId() == 0 && expTick.broadcastPackets.size() == 1 &&
              expTick.broadcastPackets[0].command == kAuthCmdGameTimeout,
              "v2.8.1 Fix 5: 15-second timeout cancels challenge cleanly with zero rolls & unchanged authority");

        // Fix 2: FpsMonitor multi-tier timestamp calculation & transparent Admin/RTSS status bit
        uint64_t ts60[61] = {};
        for (int i = 0; i < 61; ++i) ts60[i] = 1000000ULL + static_cast<uint64_t>(i) * 16667ULL;
        const auto s60 = FpsMonitor::computeFpsFromTimestampsUs(ts60, 61, ts60[60] + 5000ULL, kTelemetryExtraFpsEtw);
        check(s60.valid && s60.fpsX10 >= 580 && s60.fpsX10 <= 620 &&
              (s60.extraFlags & kTelemetryExtraFpsValid) != 0 &&
              (s60.extraFlags & kTelemetryExtraFpsEtw) != 0,
              "v2.8.1 Fix 2: FpsMonitor computes ~60.0 FPS accurately from ETW Present timestamps");
        check(FpsMonitor::resolveUnavailableExtraFlags(false, false) == kTelemetryExtraFpsNeedsAdminOrRtss &&
              FpsMonitor::resolveUnavailableExtraFlags(false, true) == 0 &&
              FpsMonitor::resolveUnavailableExtraFlags(true, false) == 0,
              "v2.8.1 Fix 2: FpsMonitor sets kTelemetryExtraFpsNeedsAdminOrRtss strictly when neither RTSS nor ETW is active");

        // Fix 4: MediaHandler Volume uses SendInput first (for native Windows 11 OSD) and falls back to Core Audio + SFR OSD ONLY on UIPI!
        MediaHandler osdMh;
        osdMh.setDryRun(true);
        int micOsdCalls = 0;
        int volFallbackOsdCalls = 0;
        osdMh.setOsdCallback([&](MediaHandler::OsdEventKind kind, bool, uint8_t) {
            if (kind == MediaHandler::OsdEventKind::MicMute) ++micOsdCalls;
            else if (kind == MediaHandler::OsdEventKind::VolumeFallback) ++volFallbackOsdCalls;
        });
        RemoteActionPacket vp = {};
        vp.packet_type = kPacketTypeRemoteAction;
        vp.client_id   = 5;
        vp.seq_num     = 1;
        vp.action_id   = kRemoteVolUp;
        uint8_t vFlags = 0;
        bool vDup = false;
        osdMh.handlePacket(vp, 1000, vFlags, vDup);
        check(osdMh.volumeSendInputCount() == 1 && osdMh.volumeCoreAudioFallbackCount() == 0 &&
              volFallbackOsdCalls == 0,
              "v2.8.1 Fix 4: Volume Up uses SendInput FIRST (native Windows 11 OSD) with zero unnecessary fallback");

        osdMh.setSimulateUipiFailure(true);
        vp.seq_num = 2;
        vp.action_id = kRemoteVolDown;
        osdMh.handlePacket(vp, 1100, vFlags, vDup);
        check(osdMh.volumeCoreAudioFallbackCount() == 1 && volFallbackOsdCalls == 1,
              "v2.8.1 Fix 4: UIPI-blocked Volume Down falls back to Core Audio + triggers SFR fallback OSD");

        osdMh.setSimulateUipiFailure(false);
        vp.seq_num = 3;
        vp.action_id = kRemoteMicMuteToggle;
        osdMh.handlePacket(vp, 1200, vFlags, vDup);
        check(micOsdCalls == 1,
              "v2.8.1 Fix 4: Verified Core Audio Mic Mute toggle triggers SFR click-through Mic HUD");

        // 17. SFR v2.9: Per-App Windows Audio (0x1D, 504B, 0xAA Auth, Dedup) & No-ADB USB (RNDIS/NCM + AOA 2.0)
        check(sizeof(AudioProcessEntry) == 40 && sizeof(AudioProcessControlPacket) == 504 &&
              expectedPacketSize(kPacketTypeAudioProcess) == 504,
              "v2.9 Per-App Audio 0x1D binary sizes exact (40B entry / 504B packet)");

        // Session deduplication: always keeps PID 0 "All System Audio", collapses multi-process Chrome preferring active PID
        std::vector<AudioAppSessionInfo> rawApps = {
            {1001, "Google Chrome", "chrome", false, false},
            {1002, "Google Chrome", "chrome", true,  false},
            {2001, "VLC Media Player", "vlc", true,  false},
            {0,    "Idle", "idle", true, false}
        };
        const auto dedup = AudioBroadcastEngine::deduplicateAudioSessions(rawApps);
        check(dedup.size() == 3 && dedup[0].pid == 0 && dedup[0].appName == "All System Audio" &&
              dedup[1].pid == 1002 && dedup[1].appName == "Google Chrome" && dedup[1].active &&
              dedup[2].pid == 2001 && dedup[2].appName == "VLC Media Player",
              "v2.9 Per-App Audio deduplicates multi-process browsers preferring active PID & preserves PID 0");

        // Reference authority enforcement on SELECT_AUDIO_APP (0x1D)
        AudioBroadcastEngine procEng;
        procEng.setDryRun(true);
        AudioProcessControlPacket lastProcSent = {};
        int procSentCount = 0;
        procEng.setProcessPacketSender([&](uint8_t, const AudioProcessControlPacket& p) {
            lastProcSent = p;
            ++procSentCount;
        });
        procEng.syncConnectedSlot(1, 11, "Phone 1", true);
        AudioProcessControlPacket selReq = {};
        selReq.packet_type = kPacketTypeAudioProcess;
        selReq.sender_id   = 1;
        selReq.command     = kAudioProcCmdSelectApp;
        selReq.target_pid  = 2001;
        // Non-reference peer MUST be rejected with kAudioProcFlagRejectedNotAuth!
        procEng.handleProcessControlPacket(11, 1, false, selReq);
        check(procSentCount == 1 && (lastProcSent.flags & kAudioProcFlagRejectedNotAuth) != 0 &&
              procEng.getSnapshot().selectedCapturePid == 0,
              "v2.9 Per-App Audio rejects SELECT_AUDIO_APP from non-Reference peer");
        // Reference peer succeeds cleanly!
        procEng.handleProcessControlPacket(11, 1, true, selReq);
        check(procEng.getSnapshot().selectedCapturePid == 2001 &&
              (lastProcSent.flags & kAudioProcFlagRejectedNotAuth) == 0,
              "v2.9 Per-App Audio accepts SELECT_AUDIO_APP from active Reference peer");

        // SipHash-2-4 0xAA envelope wraps & verifies 504B AudioProcessControlPacket cleanly
        const uint8_t v29Key[16] = {1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16};
        std::array<uint8_t, 600> wrapped1D = {};
        std::size_t wrapped1DLen = 0;
        check(PacketAuthManager::wrapWithKey(v29Key, 11, 99,
                                             reinterpret_cast<const uint8_t*>(&selReq), sizeof(selReq),
                                             wrapped1D.data(), wrapped1D.size(), wrapped1DLen) &&
              wrapped1DLen == sizeof(AuthEnvelopeHeader) + sizeof(AudioProcessControlPacket) + kAuthTagBytes,
              "v2.9 SipHash 0xAA wraps 504B 0x1D packet cleanly (520B)");
        const uint8_t* inner1D = nullptr;
        std::size_t inner1DLen = 0;
        uint32_t outCtr1D = 0;
        check(PacketAuthManager::verifyWithKey(v29Key, wrapped1D.data(), wrapped1DLen,
                                               outCtr1D, inner1D, inner1DLen) &&
              inner1DLen == 504 && outCtr1D == 99,
              "v2.9 SipHash 0xAA verifies 504B 0x1D packet accurately");

        // Tier A: USB Direct RNDIS/NCM classifier (accepts RNDIS/NCM, rejects VPN/TUN/Wi-Fi)
        check(UsbDirectTransport::classifyUsbDirectAdapter("Ethernet 3", "Remote NDIS based Internet Sharing Device", "192.168.42.55", 6),
              "v2.9 USB Direct accepts Windows RNDIS adapter");
        check(UsbDirectTransport::classifyUsbDirectAdapter("USB Ethernet", "USB NCM Host Device", "192.168.137.2", 6),
              "v2.9 USB Direct accepts CDC-NCM adapter");
        check(!UsbDirectTransport::classifyUsbDirectAdapter("Wi-Fi", "Intel(R) Wi-Fi 6E AX211", "192.168.1.25", 71),
              "v2.9 USB Direct strictly rejects Wi-Fi adapters");
        check(!UsbDirectTransport::classifyUsbDirectAdapter("wg0", "WireGuard Tunnel", "198.18.0.1", 53),
              "v2.9 USB Direct strictly rejects WireGuard/VPN TUN adapters");

        // Tier B: AOA 2.0 VID/PID & null-terminated string formatting
        check(UsbAoaTransport::isGoogleAoaVidPid(0x18D1, 0x2D00) &&
              UsbAoaTransport::isGoogleAoaVidPid(0x18D1, 0x2D01) &&
              !UsbAoaTransport::isGoogleAoaVidPid(0x18D1, 0x4EE7),
              "v2.9 AOA 2.0 recognizes Google AOA PIDs 0x2D00/0x2D01 accurately");
        const auto aoaStr = UsbAoaTransport::formatAoaStringPayload("SFR-Link");
        check(aoaStr.size() == 9 && aoaStr.back() == 0 && std::memcmp(aoaStr.data(), "SFR-Link", 8) == 0,
              "v2.9 AOA 2.0 formats null-terminated UTF-8 identification strings accurately");

        // 18. SFR v2.9.1 UI Smoke Test: Hidden/off-screen AudioBroadcastDialog lifecycle (Dark & Light)
        //     Exercises WM_CREATE, child creation, ComboBox population, WM_ERASEBKGND, WM_CTLCOLORSTATIC,
        //     5x WM_TIMER ticks, Per-App Refresh, WM_PAINT & clean WM_DESTROY with GDI leak check!
        {
            NetworkServer uiTestServer;
            uiTestServer.audioBroadcast().setDryRun(false); // Exercise REAL IAudioSessionManager2 enum!
            const HINSTANCE hInst = GetModuleHandleW(nullptr);
            check(runAudioBroadcastDialogSmokeTest(hInst, uiTestServer, /*lightTheme=*/false),
                  "v2.9.1 UI Smoke Test: AudioBroadcastDialog (Dark Mode) opens, ticks 5x, refreshes apps & destroys cleanly");
            check(runAudioBroadcastDialogSmokeTest(hInst, uiTestServer, /*lightTheme=*/true),
                  "v2.9.1 UI Smoke Test: AudioBroadcastDialog (Light Mode) opens, ticks 5x, refreshes apps & destroys cleanly");
        }
    }

    std::cout << "\nSFR Desktop v2.9.1 Self-Test: " << (failures == 0 ? "ALL PASSED" : "FAILED") << "\n";
    return failures == 0 ? 0 : 1;
}

} // namespace

int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE, PWSTR, int) {
    int argc = 0;
    LPWSTR* argv = CommandLineToArgvW(GetCommandLineW(), &argc);

    apexpad::DesktopLaunchOptions opts;
    bool  selfTest        = false;
    DWORD handoffParentPid = 0;
    apexpad::parseElevateHandoffPid(argc, const_cast<const wchar_t* const*>(argv), handoffParentPid);

    for (int i = 1; i < argc; ++i) {
        std::wstring arg = argv[i];
        auto nextStr = [&]() -> std::wstring {
            return (i + 1 < argc) ? std::wstring(argv[++i]) : std::wstring();
        };

        if (arg == L"--minimized") {
            opts.startMinimized = true;
        } else if (arg == L"--elevate-handoff") {
            (void)nextStr(); // Already parsed cleanly above before single-instance lock
        } else if (arg == L"--self-test") {
            selfTest = true;
        } else if (arg == L"--port") {
            opts.serverCfg.port = static_cast<uint16_t>(_wtoi(nextStr().c_str()));
        } else if (arg == L"--mode") {
            std::wstring m = nextStr();
            opts.serverCfg.defaultMode = (m == L"ds4" || m == L"DS4")
                                             ? apexpad::EmulationMode::DualShock4
                                             : apexpad::EmulationMode::Xbox360;
        } else if (arg == L"--no-dsu") {
            opts.serverCfg.enableDsu = false;
        } else if (arg == L"--no-vigem") {
            opts.serverCfg.dryRunNoVigem = true;
        }
    }
    if (argv) LocalFree(argv);

    if (selfTest) {
        // Only redirect to CONOUT$ if stdout is not already piped/redirected to a file!
        if (GetFileType(GetStdHandle(STD_OUTPUT_HANDLE)) == FILE_TYPE_UNKNOWN &&
            AttachConsole(ATTACH_PARENT_PROCESS)) {
            FILE* fOut = nullptr;
            FILE* fErr = nullptr;
            freopen_s(&fOut, "CONOUT$", "w", stdout);
            freopen_s(&fErr, "CONOUT$", "w", stderr);
        }
        return runDesktopSelfTests();
    }

    // Race-free UAC handoff: wait up to 5000ms for old non-elevated instance to release
    // mutex, sockets, ViGEmBus, and tray icon before acquiring Global\ApexPadDesktopSingleInstance!
    if (handoffParentPid != 0) {
        apexpad::waitForParentExit(handoffParentPid, 5000);
    }

    // Enforce Single-Instance Named Mutex (Global\ApexPadDesktopSingleInstance)
    apexpad::SingleInstanceGuard singleInstance;
    if (!singleInstance.acquireOrSignalExisting()) {
        return 0; // Existing tray/window instance has been signaled to foreground
    }

    apexpad::DesktopApp app;
    return app.run(hInstance, opts);
}
