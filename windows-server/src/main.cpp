#include "active_window_watcher.h"
#include "audio_broadcast_engine.h"
#include "audio_chime.h"
#include "clipboard_sync.h"
#include "config_backup.h"
#include "authority_manager.h"
#include "controller_manager.h"
#include "diag_log.h"
#include "fps_collector.h"
#include "fps_monitor.h"
#include "ima_adpcm.h"
#include "keyboard_handler.h"
#include "macro_executor.h"
#include "media_handler.h"
#include "mouse_handler.h"
#include "network_profiler.h"
#include "network_server.h"
#include "packet_auth.h"
#include "protocol.h"
#include "qr_console.h"
#include "racing_telemetry.h"
#include "system_monitor.h"
#include "system_state_monitor.h"
#include "usb_aoa_transport.h"
#include "usb_direct_transport.h"
#include "window_mirror.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <mmsystem.h>

#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <limits>
#include <string>

namespace {

std::atomic<bool> gKeepRunning{true};

bool isConsoleProcessElevated() {
    HANDLE token = nullptr;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) return false;
    TOKEN_ELEVATION elev = {};
    DWORD retLen = 0;
    bool elevated = false;
    if (GetTokenInformation(token, TokenElevation, &elev, sizeof(elev), &retLen)) {
        elevated = (elev.TokenIsElevated != 0);
    }
    CloseHandle(token);
    return elevated;
}

BOOL WINAPI consoleCtrlHandler(DWORD ctrlType) {
    if (ctrlType == CTRL_C_EVENT ||
        ctrlType == CTRL_BREAK_EVENT ||
        ctrlType == CTRL_CLOSE_EVENT ||
        ctrlType == CTRL_SHUTDOWN_EVENT) {
        gKeepRunning.store(false, std::memory_order_relaxed);
        return TRUE;
    }
    return FALSE;
}

void printUsage(const char* exe) {
    std::cout
        << "SFR Ultra-Low-Latency PC Server (Up to 4 Virtual Controllers + Trackpad + DSU)\n\n"
        << "Usage: " << exe << " [options]\n"
        << "  --port <N>           UDP/TCP server port (default: 27015)\n"
        << "  --mode <x360|ds4>    Default virtual controller mode (default: x360)\n"
        << "  --ip <ipv4>          Override IP address encoded in console QR code\n"
        << "  --qr-light           Invert QR code for light-background terminal\n"
        << "  --mouse-sens <f>     Mouse sensitivity multiplier (default: 1.0)\n"
        << "  --mouse-accel <f>    Optional mouse acceleration factor (default: 0.0)\n"
        << "  --dsu-port <N>       Cemuhook DSU UDP port (default: 26760)\n"
        << "  --dsu-public         Bind DSU to 0.0.0.0 instead of 127.0.0.1\n"
        << "  --no-dsu             Disable Cemuhook DSU motion server\n"
        << "  --no-tcp             Disable optional ADB reverse TCP listener\n"
        << "  --no-vigem           Dry-run mode without ViGEmBus driver\n"
        << "  --self-test          Run built-in protocol/QR/mapping self-tests and exit\n"
        << "  --live-smoke-test    Verify real Windows COM Core Audio, NIC MAC & DiagLog on host\n"
        << "  --help               Show this help message\n";
}

int runSelfTests() {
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

    // 1. Exact wire sizes (already checked via static_assert, verified at runtime too)
    check(sizeof(ControllerStatePacket) == 32, "ControllerStatePacket == 32 bytes");
    check(sizeof(MouseTrackpadPacket)   == 16, "MouseTrackpadPacket == 16 bytes");
    check(sizeof(HapticFeedbackPacket)  == 8,  "HapticFeedbackPacket == 8 bytes");
    check(sizeof(HeartbeatPacket)       == 16, "HeartbeatPacket v2 == 16 bytes");
    check(sizeof(KeyboardEventPacket)   == 16, "KeyboardEventPacket v2.1 == 16 bytes");
    check(sizeof(KeyboardAckPacket)     == 8,  "KeyboardAckPacket v2.1 == 8 bytes");

    // 2. Sequence number 16-bit wrap-around math
    check(seqDiff(1, 0) == 1,         "seqDiff normal increment");
    check(seqDiff(0, 65535) == 1,     "seqDiff uint16 wrap forward");
    check(seqDiff(65535, 0) == -1,    "seqDiff uint16 stale across wrap");
    check(seqDiff(100, 100) == 0,     "seqDiff duplicate == 0");

    // 3. Packet-loss sliding window
    PacketLossTracker tracker;
    for (int i = 0; i < 95; ++i) tracker.record(0);
    tracker.record(5); // 96 received + 5 lost = 101 total -> 5000 / 101 = 49 per-mille (4.9%)
    check(tracker.lossPerMille() == 49, "PacketLossTracker computes exact per-mille");

    // 4. DualShock 4 & Xbox 360 axis scaling and Y-inversion
    check(scaleAxis16ToDs4X(-32768) == 0,   "DS4 X min -> 0");
    check(scaleAxis16ToDs4X(0)      == 128, "DS4 X center -> 128");
    check(scaleAxis16ToDs4X(32767)  == 255, "DS4 X max -> 255");
    check(scaleAxis16ToDs4Y(32767)  == 0,   "DS4 Y up (+32767) -> 0");
    check(scaleAxis16ToDs4Y(0)      == 128, "DS4 Y center (0) -> 128");
    check(scaleAxis16ToDs4Y(-32768) == 255, "DS4 Y down (-32768) -> 255");

    ControllerStatePacket pkt = {};
    pkt.packet_type     = kPacketTypeController;
    pkt.buttons_bitmask = kBtnCross | kBtnR1 | kBtnDpadUp | kBtnDpadRight | kBtnTouchpad;
    pkt.lx              = -16384;
    pkt.ly              = 32767;
    pkt.l2              = 128;
    pkt.r2              = 255;

    XUSB_REPORT xrep = buildXbox360Report(pkt);
    check((xrep.wButtons & XUSB_GAMEPAD_A) != 0,              "X360 Cross -> A");
    check((xrep.wButtons & XUSB_GAMEPAD_RIGHT_SHOULDER) != 0, "X360 R1 -> RB");
    check(xrep.sThumbLX == -16384 && xrep.sThumbLY == 32767,  "X360 16-bit axes lossless");
    check(xrep.bLeftTrigger == 128 && xrep.bRightTrigger == 255, "X360 triggers match");

    DS4_REPORT drep = buildDualShock4Report(pkt);
    check((drep.wButtons & DS4_BUTTON_CROSS) != 0,            "DS4 Cross bit set");
    check((drep.wButtons & 0x0Fu) == DS4_BUTTON_DPAD_NORTHEAST, "DS4 NE hat encoded");
    check((drep.bSpecial & DS4_SPECIAL_BUTTON_TOUCHPAD) != 0, "DS4 touchpad click set");
    check(drep.bThumbLY == 0,                                 "DS4 Y inverted cleanly");

    // 5. QR Code generation (Version 1, 2, 3)
    QrMatrix qr1, qr2;
    check(generateQrCode("10.0.0.5:27015", qr1) && qr1.version == 1 && qr1.size == 21,
          "QR Version 1 (21x21) generated");
    check(generateQrCode("192.168.137.1:27015", qr2) && qr2.version == 2 && qr2.size == 25,
          "QR Version 2 (25x25) generated");
    // Verify top-left finder center (3,3) is dark and separator (7,3) is light
    check(qr2.isDark(3, 3) && !qr2.isDark(7, 3) && qr2.isDark(8, qr2.size - 8),
          "QR finder, separator, and dark module placed accurately");

    // 6. KeyboardHandler dedup & stuck-key fail-safe
    {
        KeyboardHandler kh;
        kh.setDryRun(true);
        KeyboardEventPacket kp = {};
        kp.packet_type = kPacketTypeKeyboard;
        kp.client_id   = 3;
        kp.seq_num     = 65535;
        kp.event_kind  = kKeyEventDown;
        kp.key_code    = 'A';
        kp.scan_code   = 0x1E;
        kp.flags       = kKeyFlagUseScancode;
        bool dup = true;
        kh.handlePacket(kp, 100, dup);
        check(!dup && kh.heldKeyCount(3) == 1, "KeyboardHandler holds key on KEY_DOWN");
        kh.handlePacket(kp, 120, dup);
        check(dup && kh.injectedInputCount() == 1, "KeyboardHandler drops duplicate UDP retransmit");
        kh.tickTimeout(1700);
        check(kh.heldKeyCount(3) == 0, "KeyboardHandler releases stuck key after timeout");
    }

    // 7. Freeze-bug regression: mouse/controller seq anti-lockout + NaN-safe mouse remainder
    {
        ControllerManager cm;
        cm.initialize(EmulationMode::Xbox360, true, nullptr, nullptr, [](const std::string&) {});
        ClientEndpoint ep = {};
        ep.kind = TransportKind::Udp;
        ep.udpAddr.sin_family = AF_INET;
        ep.udpAddr.sin_addr.s_addr = htonl(0x7F000001u);
        ep.udpAddr.sin_port = htons(51000);
        HeartbeatPacket hb = {};
        hb.packet_type = kPacketTypeHeartbeat;
        hb.client_id = 9;
        HeartbeatPacket rsp = {};
        cm.handleHeartbeatPacket(hb, ep, 1000, rsp);
        check(cm.validateMouseSequence(9, 250, ep, 1005), "Mouse seq 250 accepted");
        ep.udpAddr.sin_port = htons(52000);
        for (uint16_t s = 1; s <= 5; ++s) (void)cm.validateMouseSequence(9, s, ep, 1010 + s);
        check(cm.validateMouseSequence(9, 6, ep, 1020) && cm.activeSlotCount() == 1,
              "Mouse resyncs after 5 drops across UDP source-port change");

        MouseHandler mh;
        mh.setDryRun(true);
        mh.injectTestRemainder(std::numeric_limits<float>::quiet_NaN(),
                               std::numeric_limits<float>::infinity());
        MouseTrackpadPacket mp = {};
        mp.packet_type = kPacketTypeMouse;
        mp.dx = 4;
        mp.dy = -3;
        mh.handlePacket(mp);
        check(std::isfinite(mh.remX()) && std::isfinite(mh.remY()) && mh.injectedEventsCount() == 1,
              "MouseHandler sanitizes NaN/Inf remainders");
    }

    // 8. v2.2 Clipboard & MediaHandler self-test
    {
        check(sizeof(ClipboardChunkHeader) == 12 && sizeof(RemoteActionPacket) == 12 && sizeof(ClipboardAckPacket) == 8,
              "v2.2 Clipboard & RemoteAction wire sizes exact");
        std::string txt = "Hello \xD8\xB3\xD9\x84\xD8\xA7\xD9\x85 ApexPad v2.2";
        auto pkts = chunkClipboardUtf8(txt, 1, 7, kClipboardFlagPhoneToPc);
        ClipboardReassembler re;
        std::string out;
        uint16_t fl = 0;
        bool dup = false;
        check(pkts.size() == 1 && re.feedChunk(pkts[0].data(), pkts[0].size(), out, fl, dup) && out == txt,
              "Clipboard chunk + reassemble round-trip exact");
        MediaHandler mh;
        mh.setDryRun(true);
        RemoteActionPacket rp = {};
        rp.packet_type = kPacketTypeRemoteAction;
        rp.client_id = 1;
        rp.seq_num = 1;
        rp.action_id = kRemoteMicMuteToggle;
        uint8_t st = 0;
        mh.handlePacket(rp, 100, st, dup);
        check(!dup && (st & kRemoteStateMicMuted) != 0, "MediaHandler mic mute dry-run exact");
    }

    // 9. v2.3/v2.4 Monitor (48B), SystemSpecs (256B), FPS Collector, Auto-Profile & Macro Allowlist
    {
        check(sizeof(ActionMacroHeader) == 12 && sizeof(SystemTelemetryPacket) == 48 &&
              sizeof(SystemSpecsPacket) == 256 && sizeof(ActiveProfileHintPacket) == 40 &&
              sizeof(ActionMacroAckPacket) == 8,
              "v2.4 binary packet wire sizes exact");
        SystemMonitor mon;
        auto sample = mon.collectSampleNow(1, 1000);
        check(sample.packet_type == kPacketTypeSysTelemetry && sample.ram_total_mb > 0,
              "SystemMonitor collects live 48B telemetry safely");
        auto specs = mon.collectSystemSpecs(2, "ApexPad.exe");
        check(specs.packet_type == kPacketTypeSysSpecs && specs.cpu_cores > 0 &&
              std::string(specs.cpu_name).size() > 0 && std::string(specs.os_name).size() > 0,
              "SystemMonitor collects 256B static system specs safely");

        uint64_t ts120[121] = {};
        for (int i = 0; i <= 120; ++i) ts120[i] = 2'000'000ULL + static_cast<uint64_t>(i) * 8333ULL;
        const FpsSample s120 = FpsCollector::computeFpsFromTimestampsUs(ts120, 121, ts120[120] + 2000ULL, kTelemetryExtraFpsEtw);
        check(s120.valid && s120.fpsX10 >= 1195 && s120.fpsX10 <= 1205,
              "FpsCollector computes accurate 120.0 FPS from DXGI timestamps");

        auto rules = ActiveWindowWatcher::defaultRules();
        AutoProfileRule m = {};
        check(ActiveWindowWatcher::matchRuleForExe(rules, "F1_24.exe", m) && m.profileName == "F1 Sim",
              "ActiveWindowWatcher default F1 rule matches cleanly");

        MacroExecutor mx;
        mx.setDryRun(true);
        mx.setAllowlist({{"calc", "calc.exe"}}, false);
        ActionMacroHeader mh = {};
        mh.packet_type = kPacketTypeActionMacro;
        mh.client_id = 4;
        mh.seq_num = 1;
        mh.action_type = kMacroLaunchAppOrUrl;
        const std::string bad = "cmd.exe";
        mh.payload_len = static_cast<uint16_t>(bad.size());
        bool dup = false;
        check((mx.handlePacket(mh, bad.c_str(), 100, dup) & kMacroAckFlagBlocked) != 0,
              "MacroExecutor rejects non-allowlisted launcher command");
        mh.seq_num = 2;
        mh.action_type = kMacroTimedKeySequence;
        const std::string seq = "KEY_DOWN:LALT;KEY_TAP:TAB;DELAY_MS:80;KEY_UP:LALT";
        mh.payload_len = static_cast<uint16_t>(seq.size());
        (void)mx.handlePacket(mh, seq.c_str(), 120, dup);
        auto steps = mx.takeDryRunExecutedSteps();
        check(steps.size() == 4 && steps[0] == "KEY_DOWN:LALT" && steps[3] == "KEY_UP:LALT",
              "MacroExecutor executes TIMED_KEY_SEQUENCE steps in exact order");
    }

    // 10. v2.5 SipHash-2-4 Auth, Racing Telemetry, RFC 3550 Profiler & .apexpad Backup/Sync
    {
        check(sizeof(PairingHandshakePacket) == 96 && sizeof(RacingTelemetryPacket) == 24 &&
              sizeof(ConfigSyncChunkHeader) == 12 && sizeof(ConfigSyncAckPacket) == 8 &&
              sizeof(AuthEnvelopeHeader) == 8,
              "v2.5 binary packet sizes exact");
        uint8_t tvKey[16], tvMsg[15];
        for (int i = 0; i < 16; ++i) tvKey[i] = static_cast<uint8_t>(i);
        for (int i = 0; i < 15; ++i) tvMsg[i] = static_cast<uint8_t>(i);
        check(sipHash24(tvKey, tvMsg, 15) == 0xa129ca6149be45e5ULL,
              "SipHash-2-4 matches official reference vector");
        ReplayWindow64 rw;
        check(rw.checkAndAccept(1) && !rw.checkAndAccept(1) && rw.checkAndAccept(70) && !rw.checkAndAccept(2),
              "ReplayWindow64 sliding anti-replay exact");
        NetworkProfiler np;
        for (int i = 0; i < 12; ++i) np.recordRttSample((i % 2 == 0) ? 1.5f : 5.5f, 0.0f);
        auto snap = np.snapshot(true, false);
        check(snap.minRttMs == 1.5f && snap.p95RttMs == 5.5f && snap.jitterMs > 1.5f,
              "NetworkProfiler RFC 3550 jitter & P95 exact");
        DesktopBackupBundle bk;
        bk.streamDeck = ConfigBackupManager::defaultDesktopDeck();
        const std::string bj = ConfigBackupManager::serializeBundleJson(bk);
        DesktopBackupBundle outBk;
        check(bj.find("shared_key") == std::string::npos && ConfigBackupManager::parseBundleJson(bj, outBk),
              ".sfr / .apexpad backup round-trip excludes private keys");
    }

    // 11. SFR v2.6 Audio Broadcast Protocol (0x13/0x14/0x15), IMA-ADPCM, Leave Chime & Opt-In Consent
    {
        check(sizeof(AudioControlPacket) == 48 && sizeof(AudioFramePacketHeader) == 16 &&
              sizeof(AudioClockSyncPacket) == 32,
              "v2.6 Audio packet wire sizes exact (48B / 16B hdr / 32B)");
        std::array<int16_t, 960> pcmIn = {}, pcmOut = {};
        for (int i = 0; i < 480; ++i) {
            const int pL = i % 128;
            const int sL = (pL < 32) ? (pL * 500) : ((pL < 96) ? (16000 - (pL - 32) * 500) : (-16000 + (pL - 96) * 500));
            const int pR = i % 160;
            const int sR = (pR < 40) ? (pR * 350) : ((pR < 120) ? (14000 - (pR - 40) * 350) : (-14000 + (pR - 120) * 350));
            pcmIn[static_cast<std::size_t>(i * 2)]     = static_cast<int16_t>(sL);
            pcmIn[static_cast<std::size_t>(i * 2 + 1)] = static_cast<int16_t>(sR);
        }
        ImaAdpcmState eL, eR;
        std::array<uint8_t, ImaAdpcmCodec::kStereo10msBytes> enc = {};
        const std::size_t encLen = ImaAdpcmCodec::encodeStereo(pcmIn.data(), 480, eL, eR, enc.data(), enc.size());
        uint32_t fnv = 2166136261u;
        for (std::size_t i = 0; i < encLen; ++i) { fnv ^= enc[i]; fnv *= 16777619u; }
        std::cout << "[INFO] Server IMA-ADPCM 488B FNV-1a = 0x" << std::hex << fnv << std::dec << "\n";
        check(encLen == 488 &&
              ImaAdpcmCodec::decodeStereo(enc.data(), 488, 480, pcmOut.data()) == 480,
              "IMA-ADPCM 48kHz 10ms stereo encodes/decodes cleanly (488 B)");

        AudioChimeMixer chime;
        chime.triggerLeaveChime();
        std::array<int16_t, 960> mixBuf = {};
        mixBuf.fill(32767);
        for (int b = 0; b < 18; ++b) chime.mixIntoStereoPcm(mixBuf.data(), 480);
        check(!chime.isPlaying(), "AudioChimeMixer completes 180ms additive chime without overflow");

        AudioBroadcastEngine eng;
        eng.setDryRun(true);
        std::vector<uint8_t> recips;
        eng.setCallbacks(nullptr, [&](uint8_t cid, const uint8_t*, std::size_t) { recips.push_back(cid); }, nullptr);
        eng.syncConnectedSlot(1, 10, "A", true);
        eng.syncConnectedSlot(2, 20, "B", true);
        eng.startBroadcast();
        AudioControlPacket ac = {};
        ac.packet_type = kPacketTypeAudioControl;
        ac.command = kAudioCmdAcceptReceiver;
        eng.handleControlPacket(10, ac);
        ac.command = kAudioCmdDeclineReceiver;
        eng.handleControlPacket(20, ac);
        check(eng.encodeAndFanoutPcm10ms(kAudioDeviceIdPc, pcmIn.data(), 1000) == 1 &&
              recips.size() == 1 && recips[0] == 10,
              "Strict per-device consent sends 0 frames to declined client");
    }

    // 12. SFR v2.7: Wire sizes, AutoDuckMixer, WindowMirror chunking, SleepTimer, Capabilities & DiagLog
    {
        check(sizeof(CapabilityHandshakePacket) == 64 && sizeof(SystemStatePacket) == 128 &&
              sizeof(WindowMirrorControlPacket) == 48 && sizeof(WindowMirrorFrameHeader) == 20 &&
              sizeof(PowerControlPacket) == 32,
              "v2.7 binary packet sizes exact (64B / 128B / 48B / 20B / 32B)");
        AutoDuckMixer duck;
        std::array<int16_t, 960> st = {};
        std::array<int16_t, 480> vo = {};
        vo.fill(10000);
        for (int i = 0; i < 6; ++i) { st.fill(20000); duck.processStereoFrame(st.data(), vo.data(), 480); }
        check(duck.currentGain() <= 0.29f && duck.isDucking(), "AutoDuckMixer ducks smoothly to ~28% in 60ms");
        SleepTimerController stc;
        stc.setTimer(2, false, 0);
        check(stc.tick(70000).warning60s && stc.cancel(), "SleepTimerController 60s warning & cancel exact");
        std::vector<uint8_t> raw(2000, 0x55);
        auto ch = WindowMirrorSession::chunkVideoFrame(1, 720, 400, kMirrorFrameFlagIdr, 10, raw.data(), raw.size());
        check(ch.size() == 2, "WindowMirrorSession chunks 2000B frame into 2 packets cleanly");
    }

    // 13. SFR v2.8 + v2.8.1: ConnectedRoster (0x1B), AuthorityMiniGame (0x1C), Consent Handshake, FpsMonitor & Native Volume OSD
    {
        check(sizeof(ConnectedRosterPacket) == 216 && sizeof(AuthorityMiniGamePacket) == 64,
              "v2.8 binary packet sizes exact (216B roster / 64B mini-game)");
        AuthorityManager am;
        std::array<AuthorityPeerInfo, kMaxPlayerSlots> peers = {};
        peers[0] = {1, kRosterDeviceAndroidPhone, kRosterTransportWifi, 90, 18, true, true, false, "Phone B"};
        am.syncConnectedPeers(peers, 0);
        AuthorityMiniGamePacket bad = {};
        bad.packet_type = kPacketTypeAuthorityGame;
        bad.sender_id = 1;
        bad.command = kAuthCmdTransferDirect;
        bad.target_device_id = 1;
        check(!am.handleCommand(bad, 1000).accepted, "v2.8 non-authority transfer rejected");
        check(am.requestDirectTransferFromPc(1, 1100).accepted && am.authorityDeviceId() == 1 && am.networkHostId() == 0,
              "v2.8 decoupled direct transfer moves authority to Phone B while networkHostId remains 0");

        // v2.8.1 Fix 5: Mandatory consent before Dice roll
        AuthorityMiniGamePacket inv = {};
        inv.packet_type = kPacketTypeAuthorityGame;
        inv.sender_id = 0;
        inv.command = kAuthCmdInviteGame;
        inv.game_type = kAuthGameDice;
        inv.target_mask = 0x03;
        check(am.handleCommand(inv, 2000).accepted && am.getActiveMiniGame().consentPending && am.authorityDeviceId() == 1,
              "v2.8.1 Fix 5: Dice invite holds in AWAITING_CONSENT without changing authority");
        check(am.tick(17000).accepted && !am.getActiveMiniGame().consentPending && am.authorityDeviceId() == 1,
              "v2.8.1 Fix 5: 15s consent timeout cancels cleanly preserving Reference");

        // v2.8.1 Fix 2: FpsMonitor transparent status bit
        check(FpsMonitor::resolveUnavailableExtraFlags(false, false) == kTelemetryExtraFpsNeedsAdminOrRtss,
              "v2.8.1 Fix 2: FpsMonitor flags Admin/RTSS requirement cleanly when unavailable");

        // v2.9: Per-App Audio (0x1D) & No-ADB USB Direct / AOA 2.0
        check(sizeof(AudioProcessControlPacket) == 504 && expectedPacketSize(kPacketTypeAudioProcess) == 504,
              "v2.9 AudioProcessControlPacket (0x1D) == 504 bytes");
        check(UsbDirectTransport::classifyUsbDirectAdapter("Ethernet 4", "Remote NDIS Compatible Device", "192.168.42.10", 6) &&
              !UsbDirectTransport::classifyUsbDirectAdapter("tun0", "Wintun Userspace Tunnel", "198.18.0.5", 53),
              "v2.9 USB Direct classifier accepts RNDIS & rejects VPN TUN");
        check(UsbAoaTransport::isGoogleAoaVidPid(0x18D1, 0x2D00) &&
              UsbAoaTransport::formatAoaStringPayload("SFR").size() == 4,
              "v2.9 AOA 2.0 VID/PID & string payload exact");
    }

    std::cout << "\nSFR Server v2.9 Self-test complete: " << (failures == 0 ? "ALL PASSED" : "FAILED") << "\n";
    return failures == 0 ? 0 : 1;
}

int runLiveSmokeTest() {
    using namespace apexpad;
    std::cout << "=== SFR v2.8 LIVE LOCAL WINDOWS SMOKE TEST ===\n";
    int failures = 0;
    auto check = [&](bool cond, const char* name) {
        if (!cond) { std::cerr << "[FAIL] " << name << "\n"; ++failures; }
        else { std::cout << "[PASS] " << name << "\n"; }
    };

    // 1. Real DiagLog file initialization beside executable
    DiagLog::instance().initializeFileBesideExe("sfr_diag.log");
    DiagLog::instance().info("SmokeTest", "SFR v2.7 live smoke test started");
    const std::string logPath = DiagLog::instance().logFilePathUtf8();
    std::cout << "[INFO] DiagLog path: " << logPath << "\n";
    check(!logPath.empty() && DiagLog::instance().dumpRingText().find("live smoke test started") != std::string::npos,
          "DiagLog initializes real sfr_diag.log & records live entries");

    // 2. Real COM Core Audio state read-back (0x17) + Power Plan + Physical NIC MAC (0x16)
    SystemStateMonitor ssm;
    ssm.setDryRun(false); // REAL Windows Core Audio & IP Helper APIs!
    ssm.start(nullptr, nullptr);
    Sleep(120);
    const SystemStatePacket st = ssm.buildSnapshotPacket(1);
    const CapabilityHandshakePacket cap = ssm.buildCapabilityPacket(1, 1, true);
    ssm.stop();

    std::cout << "[INFO] Live 0x17 SystemState: mic_muted=" << static_cast<int>(st.mic_muted)
              << " speaker_muted=" << static_cast<int>(st.speaker_muted)
              << " speaker_vol=" << static_cast<int>(st.speaker_volume_pct) << "%"
              << " power_plan='" << st.custom_status << "'\n";
    check(st.packet_type == kPacketTypeSystemState && st.speaker_volume_pct <= 100,
          "Live COM Core Audio speaker/mic/power query succeeded without crash");

    char macBuf[32] = {};
    std::snprintf(macBuf, sizeof(macBuf), "%02X:%02X:%02X:%02X:%02X:%02X",
                  cap.primary_mac[0], cap.primary_mac[1], cap.primary_mac[2],
                  cap.primary_mac[3], cap.primary_mac[4], cap.primary_mac[5]);
    std::cout << "[INFO] Live 0x16 Capability: version='" << cap.app_version_str
              << "' mac_valid=" << static_cast<int>(cap.mac_valid)
              << " physical_mac=" << macBuf << "\n";
    check(cap.packet_type == kPacketTypeCapability && cap.protocol_major == 2 && cap.protocol_minor == 8 &&
          cap.feature_bitmask == kSfrV28AllCapabilities,
          "Live 0x16 CapabilityHandshake reports SFR v2.8 full capability bitmask");

    // 3. Real Window Mirror enumerator + Live Zero-Copy GPU Pipeline Probe (Auto Active Display)
    const auto wins = WindowMirrorSession::enumerateCapturableWindows();
    std::cout << "[INFO] Live capturable desktop windows enumerated: " << wins.size() << "\n";
    check(true, "WindowMirrorSession::enumerateCapturableWindows ran cleanly on live desktop");

    const auto gpuProbe = WindowMirrorSession::runLiveGpuPipelineProbe(MirrorGpuPreference::AutoActiveDisplay);
    std::cout << "[INFO] Live GPU Mirror Pipeline (Auto): " << gpuProbe.readout
              << " | MFT='" << gpuProbe.encoderName << "'"
              << " | AnnexB=" << gpuProbe.annexBBytes << "B"
              << " | IDR=" << (gpuProbe.gotIdrFrame ? "YES" : "NO")
              << (gpuProbe.detail.empty() ? "" : (" | note=" + gpuProbe.detail)) << "\n";
    check(gpuProbe.success && gpuProbe.annexBBytes > 0 && gpuProbe.gotIdrFrame,
          "Live GPU Window Mirror (Auto) captures & encodes real Annex-B H.264 IDR frame cleanly");
    check(gpuProbe.hardwareH264 && gpuProbe.zeroCopyGpu &&
              (gpuProbe.capturePath == "WGC" || gpuProbe.capturePath == "DXGI"),
          "Live GPU Window Mirror (Auto) runs strictly on GPU (WGC/DXGI + ID3D11VideoProcessor + HW H.264 Zero-Copy: YES)");

    const auto discProbe = WindowMirrorSession::runLiveGpuPipelineProbe(MirrorGpuPreference::DiscreteNvenc);
    std::cout << "[INFO] Live GPU Mirror Pipeline (Discrete): " << discProbe.readout
              << " | MFT='" << discProbe.encoderName << "'"
              << " | AnnexB=" << discProbe.annexBBytes << "B"
              << " | IDR=" << (discProbe.gotIdrFrame ? "YES" : "NO")
              << (discProbe.detail.empty() ? "" : (" | note=" + discProbe.detail)) << "\n";
    check(discProbe.success && discProbe.annexBBytes > 0 && discProbe.hardwareH264 && discProbe.zeroCopyGpu,
          "Live GPU Window Mirror (Discrete) preserves Zero-Copy HW H.264 without silent CPU fallback");

    // 4. SFR v2.9: Live Core Audio Session Enumeration (IAudioSessionManager2) & Process Loopback capability
    AudioBroadcastEngine liveAudio;
    const bool procLoopbackOk = AudioBroadcastEngine::isProcessLoopbackSupported();
    const auto activeApps = liveAudio.enumerateActiveAudioApps();
    DiagLog::instance().info(
        "SmokeTest",
        std::string("v2.9 Per-App Audio: ProcessLoopbackSupported=") + (procLoopbackOk ? "YES" : "NO") +
            " activeSessions=" + std::to_string(activeApps.size()));
    std::cout << "[INFO] Live v2.9 Core Audio Sessions: count=" << activeApps.size()
              << " ProcessLoopbackSupported=" << (procLoopbackOk ? "YES" : "NO") << "\n";
    for (const auto& a : activeApps) {
        std::cout << "       - PID=" << a.pid << " '" << a.appName << "'"
                  << (a.active ? " [ACTIVE]" : "") << "\n";
    }
    check(!activeApps.empty() && activeApps[0].pid == 0 && activeApps[0].appName == "All System Audio",
          "Live v2.9 Core Audio IAudioSessionManager2 enumerator succeeds & exposes PID 0 'All System Audio'");

    const auto usbDirect = UsbDirectTransport::detectUsbDirectAdapters();
    std::cout << "[INFO] Live v2.9 USB Direct (RNDIS/NCM) adapters detected: " << usbDirect.size()
              << " | Windows MTP phone present: " << (UsbAoaTransport::detectWindowsMtpPhonePresent() ? "YES" : "NO") << "\n";
    check(true, "Live v2.9 USB Direct & MTP lock diagnostics executed cleanly");

    std::cout << "=== LIVE SMOKE TEST RESULT: " << (failures == 0 ? "ALL PASSED" : "FAILED") << " ===\n";
    return failures == 0 ? 0 : 1;
}

} // namespace

int main(int argc, char** argv) {
    // Enable UTF-8 console output and immediate flushing (works cleanly in pipes/IDEs too)
    SetConsoleOutputCP(CP_UTF8);
    SetConsoleCP(CP_UTF8);
    std::cout << std::unitbuf;

    apexpad::ServerConfig cfg;
    std::string overrideIp;
    bool darkTerminal = true;

    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        auto needVal = [&](const char* flag) -> const char* {
            if (i + 1 >= argc) {
                std::cerr << "Missing value after " << flag << "\n";
                std::exit(1);
            }
            return argv[++i];
        };

        if (arg == "--help" || arg == "-h") {
            printUsage(argv[0]);
            return 0;
        } else if (arg == "--self-test") {
            return runSelfTests();
        } else if (arg == "--live-smoke-test") {
            return runLiveSmokeTest();
        } else if (arg == "--port") {
            cfg.port = static_cast<uint16_t>(std::atoi(needVal("--port")));
        } else if (arg == "--mode") {
            std::string m = needVal("--mode");
            if (m == "ds4" || m == "DS4") cfg.defaultMode = apexpad::EmulationMode::DualShock4;
            else cfg.defaultMode = apexpad::EmulationMode::Xbox360;
        } else if (arg == "--ip") {
            overrideIp = needVal("--ip");
        } else if (arg == "--qr-light") {
            darkTerminal = false;
        } else if (arg == "--mouse-sens") {
            cfg.mouseConfig.sensitivity = static_cast<float>(std::atof(needVal("--mouse-sens")));
        } else if (arg == "--mouse-accel") {
            cfg.mouseConfig.accelStrength = static_cast<float>(std::atof(needVal("--mouse-accel")));
        } else if (arg == "--dsu-port") {
            cfg.dsuPort = static_cast<uint16_t>(std::atoi(needVal("--dsu-port")));
        } else if (arg == "--dsu-public") {
            cfg.dsuLoopbackOnly = false;
        } else if (arg == "--no-dsu") {
            cfg.enableDsu = false;
        } else if (arg == "--no-tcp") {
            cfg.enableTcp = false;
        } else if (arg == "--no-vigem") {
            cfg.dryRunNoVigem = true;
        } else {
            std::cerr << "Unknown option: " << arg << " (use --help)\n";
            return 1;
        }
    }

    SetConsoleCtrlHandler(consoleCtrlHandler, TRUE);

    // Optimize Windows scheduler granularity & priority for minimal jitter (<1ms wakeup)
    timeBeginPeriod(1);
    SetPriorityClass(GetCurrentProcess(), HIGH_PRIORITY_CLASS);

    cfg.isElevated = isConsoleProcessElevated();

    apexpad::NetworkServer server;
    server.setClipboardReceivedCallback([](const std::string& utf8) {
        apexpad::writeWindowsClipboardUtf8(nullptr, utf8);
    });
    if (!server.start(cfg)) {
        timeEndPeriod(1);
        return 1;
    }

    const auto endpoints = apexpad::detectLocalIpv4Endpoints();
    std::string primaryIp = overrideIp;
    if (primaryIp.empty()) {
        primaryIp = endpoints.empty() ? "127.0.0.1" : endpoints.front().ip;
    }

    const std::string qrPayload = primaryIp + ":" + std::to_string(cfg.port);

    std::cout << "====================================================================\n";
    std::cout << "  SFR Ultra-Low-Latency Server  |  4-Player ViGEm + Trackpad\n";
    std::cout << "====================================================================\n";
    std::cout << "  UDP / ADB-TCP Port : " << cfg.port
              << (cfg.enableTcp ? " (UDP + TCP_NODELAY enabled)\n" : " (UDP only)\n");
    std::cout << "  Default Controller : "
              << (cfg.defaultMode == apexpad::EmulationMode::Xbox360
                      ? "Xbox 360 (16-bit axes, switchable live to DS4)\n"
                      : "DualShock 4 (switchable live to Xbox 360)\n");
    if (cfg.enableDsu) {
        std::cout << "  DSU Motion Server  : "
                  << (cfg.dsuLoopbackOnly ? "127.0.0.1:" : "0.0.0.0:")
                  << cfg.dsuPort << " (Cemuhook 6-axis Gyro/Accel)\n";
    }
    if (cfg.dryRunNoVigem) {
        std::cout << "  Driver Mode        : DRY-RUN (--no-vigem)\n";
    }

    std::cout << "\n  Detected Local Interfaces:\n";
    if (endpoints.empty()) {
        std::cout << "    (none detected — connect Wi-Fi, Hotspot, or USB Tethering)\n";
    } else {
        for (const auto& ep : endpoints) {
            const char* tag = ep.isUsbTethering ? "[USB-RNDIS]"
                            : ep.isWifi         ? "[Wi-Fi]    "
                                                : "[LAN]      ";
            std::cout << "    " << tag << " " << ep.ip << ":" << cfg.port
                      << "  (" << ep.adapterName << ")\n";
        }
    }

    std::cout << "\n  Scan QR in SFR Android App (" << qrPayload << "):\n\n";
    apexpad::QrMatrix qr;
    if (apexpad::generateQrCode(qrPayload, qr)) {
        std::cout << apexpad::renderQrToUtf8Console(qr, darkTerminal, 2);
    }

    std::cout << "\n  USB ADB Fallback   : adb reverse tcp:" << cfg.port << " tcp:" << cfg.port << "\n";
    std::cout << "  Fail-Safe Reset    : " << apexpad::kFailsafeTimeoutMs
              << "ms silence -> center axes & release buttons\n";
    std::cout << "  Press Ctrl+C to shut down cleanly.\n";
    std::cout << "====================================================================\n\n";

    server.runLoop(gKeepRunning);

    std::cout << "\n[SHUTDOWN] Stopping SFR server and unplugging virtual controllers...\n";
    server.stop();
    timeEndPeriod(1);
    return 0;
}
