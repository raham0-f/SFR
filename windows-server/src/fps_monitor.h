#pragma once

#include "protocol.h"

#include <atomic>
#include <cstdint>
#include <mutex>
#include <thread>

namespace apexpad {

struct FpsMonitorSample {
    bool     valid            = false;
    uint16_t fpsX10           = kTelemetryFpsUnavailable; // e.g. 1185 => 118.5 FPS
    uint16_t frametimeMsX10   = kTelemetryFpsUnavailable; // e.g. 84 => 8.4 ms
    uint8_t  extraFlags       = 0;                        // kTelemetryExtraFps*
};

// ============================================================================
// Multi-Tier Real-Time Live FPS Engine (SFR v2.8.1 Fix 2)
//  Tier 1: RTSSSharedMemoryV2 (MSI Afterburner / RivaTuner — zero elevation, ~0% CPU)
//  Tier 2: Native Windows ETW Present Consumer (Microsoft-Windows-DXGI + DxgKrnl)
//          counting real Present events per second for the foreground window PID
//          (works natively for any DX11/DX12/Vulkan game when elevated or in
//          Performance Log Users — zero DLL injection, anti-cheat safe!).
//  Tier 3: Racing UDP Telemetry (0x10) frame-rate fallback when active.
//  Transparent Status: Sets `kTelemetryExtraFpsNeedsAdminOrRtss` whenever neither
//  RTSS nor ETW trace permission is active (never silently fakes 0 FPS!).
// ============================================================================
class FpsMonitor {
public:
    FpsMonitor() = default;
    ~FpsMonitor();

    FpsMonitor(const FpsMonitor&) = delete;
    FpsMonitor& operator=(const FpsMonitor&) = delete;

    void setActive(bool active);
    bool isActive() const noexcept { return active_.load(std::memory_order_acquire); }
    bool isEtwAvailable() const noexcept { return etwAvailable_.load(std::memory_order_acquire); }
    bool isEtwPermissionDenied() const noexcept { return etwPermissionDenied_.load(std::memory_order_acquire); }

    // Feeds live Racing UDP telemetry ticks (Tier 3 fallback when RTSS & ETW are absent)
    void notifyRacingTelemetryFrame(uint64_t nowUs) noexcept;

    // Samples current live FPS/frametime for the active foreground window PID.
    FpsMonitorSample sampleForegroundFps();

    // Pure testable helpers for --self-test
    static FpsMonitorSample computeFpsFromTimestampsUs(const uint64_t* sortedTimestampsUs,
                                                       std::size_t count,
                                                       uint64_t nowUs,
                                                       uint8_t sourceFlag) noexcept;
    static uint8_t resolveUnavailableExtraFlags(bool rtssDetected, bool etwAvailable) noexcept;

private:
    static constexpr std::size_t kRingCap = 128;

    bool tryReadRtssSharedMemory(uint32_t fgPid, FpsMonitorSample& outSample, bool& outRtssPresent);
    void startEtwSession();
    void stopEtwSession();
    void etwThreadLoop();
    void recordPresentEvent(uint32_t pid, uint64_t nowUs) noexcept;
    bool trySampleEtwRing(uint32_t fgPid, uint64_t nowUs, FpsMonitorSample& outSample);
    bool trySampleRacingRing(uint64_t nowUs, FpsMonitorSample& outSample);

    static uint32_t queryForegroundPid() noexcept;
    static uint64_t monotonicUs() noexcept;

    std::atomic<bool> active_{false};
    std::atomic<bool> etwRunning_{false};
    std::atomic<bool> etwAvailable_{false};
    std::atomic<bool> etwPermissionDenied_{false};
    uint64_t          etwSessionHandle_ = 0;
    uint64_t          etwTraceHandle_   = 0;
    std::thread       etwThread_;

    std::mutex        ringMtx_;
    uint32_t          ringPid_ = 0;
    uint64_t          ringTimes_[kRingCap] = {};
    std::size_t       ringHead_ = 0;
    std::size_t       ringCount_ = 0;

    std::mutex        racingMtx_;
    uint64_t          racingTimes_[kRingCap] = {};
    std::size_t       racingHead_ = 0;
    std::size_t       racingCount_ = 0;
};

} // namespace apexpad
