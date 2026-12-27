#pragma once

#include "protocol.h"

#include <array>
#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <thread>

namespace apexpad {

// ============================================================================
// Pure Testable Sleep Timer & Power Control State Machine (v2.7 Part 4)
//  - Safe countdown with explicit 60-second warning window (`warning60s`).
//  - Cancelable anytime before t=0 from either Windows Desktop or Android!
// ============================================================================
class SleepTimerController {
public:
    struct Status {
        bool     active        = false;
        bool     shutdownMode  = false;
        uint16_t remainingSec  = 0;
        bool     warning60s    = false;
        bool     expiredNow    = false;
    };

    void setTimer(uint16_t minutes, bool shutdownMode, uint64_t nowMs) noexcept;
    bool cancel() noexcept;
    Status tick(uint64_t nowMs) noexcept;
    Status peek(uint64_t nowMs) const noexcept;

private:
    bool     active_       = false;
    bool     shutdownMode_ = false;
    uint64_t targetMs_     = 0;
};

// ============================================================================
// Event-Driven Windows Live System State Monitor (v2.7 Part 3, 4 & 5)
//  - Registers Core Audio `IAudioEndpointVolumeCallback` on default Capture (Mic)
//    & Render (Speaker) endpoints -> ZERO polling for mic/speaker changes!
//  - Reads active Windows Power Plan via dynamic `powrprof.dll::PowerGetActiveScheme`.
//  - Reads active Media title/state cleanly from running media players.
//  - Runs safe Sleep Timer countdown + executes `SetSuspendState` only when expired.
//  - Detects primary physical NIC MAC address (`GetAdaptersAddresses`, skipping VPN/TUN)
//    for automatic Wake-on-LAN (`0x16 CapabilityHandshakePacket`).
// ============================================================================
class SystemStateMonitor {
public:
    using StateBroadcastCb = std::function<void(const SystemStatePacket& pkt)>;
    using AlertCb          = std::function<void(const std::string& key, int severity, const std::string& msg)>;

    SystemStateMonitor() = default;
    ~SystemStateMonitor();

    SystemStateMonitor(const SystemStateMonitor&) = delete;
    SystemStateMonitor& operator=(const SystemStateMonitor&) = delete;

    void setDryRun(bool dryRun) noexcept { dryRun_.store(dryRun, std::memory_order_release); }
    void start(StateBroadcastCb broadcastCb, AlertCb alertCb);
    void stop();

    // Immediately refreshes & returns an authoritative 128-byte SystemStatePacket (0x17)
    SystemStatePacket buildSnapshotPacket(uint8_t clientId = 0);
    void forceRefreshAndBroadcast();

    // Remote PowerControl (0x1A) handler
    PowerControlPacket handlePowerControl(const PowerControlPacket& req, uint64_t nowMs);
    void cancelSleepTimerFromDesktop();
    SleepTimerController::Status currentSleepStatus(uint64_t nowMs) const;

    // Capability Handshake (0x16) builder with auto-detected physical NIC MAC for WOL
    CapabilityHandshakePacket buildCapabilityPacket(uint8_t clientId, uint16_t seqNum, bool isReply) const;
    static bool detectPrimaryPhysicalMac(std::array<uint8_t, 6>& outMac, std::string* outAdapterName = nullptr);
    static bool isCapabilityCompatible(const CapabilityHandshakePacket& peer, uint64_t requiredBit, std::string& outReason);

private:
    void workerThreadMain();
    void pollSlowState(uint64_t nowMs);
    void emitBroadcastIfChanged(bool force);
    void executePowerAction(bool shutdownMode);

    std::atomic<bool> running_{false};
    std::atomic<bool> dryRun_{false};
    std::atomic<bool> dirty_{true};
    std::thread       worker_;

    mutable std::mutex mtx_;
    StateBroadcastCb   broadcastCb_;
    AlertCb            alertCb_;

    uint8_t            micMuted_       = kSysStateUnavailable;
    uint8_t            speakerMuted_   = 0;
    uint8_t            speakerVolPct_  = 100;
    uint8_t            mediaPlaying_   = 0;
    uint8_t            powerPlanId_    = kPowerPlanUnknown;
    std::string        mediaTitle_;
    std::string        customStatus_;
    uint16_t           stateSeq_       = 0;
    bool               warned60sSent_  = false;
    SleepTimerController sleepTimer_;

    std::array<uint8_t, 6> primaryMac_ = {};
    bool                   macValid_   = false;
};

} // namespace apexpad
