#pragma once

#include "protocol.h"

#include <atomic>
#include <cstdint>
#include <mutex>
#include <thread>

namespace apexpad {

struct FpsSample {
    bool     valid          = false;
    uint16_t fpsX10         = kTelemetryFpsUnavailable; // e.g. 1185 => 118.5 FPS
    uint16_t frametimeMsX10 = kTelemetryFpsUnavailable; // e.g. 84 => 8.4 ms
    uint8_t  extraFlags     = 0;                        // kTelemetryExtraFps*
};

// ============================================================================
// Zero-Bloat, Anti-Cheat-Safe Live FPS & Frametime Collector (v2.4 Part 3.2)
//  - Runs ONLY while at least one client is actively subscribed to Monitor Mode.
//  - Primary Fast Path (Zero Elevation): reads RTSSSharedMemoryV2 directly (~0% CPU).
//  - Native Built-In Fallback (Zero 3rd-party apps, no DLL injection): passive ETW
//    Microsoft-Windows-DXGI Present event counter for the active foreground PID.
//  - Graceful N/A (FPS_VALID = 0, 0xFFFF) if neither RTSS nor ETW permission exists;
//    NEVER fabricates fake FPS numbers.
// ============================================================================
class FpsCollector {
public:
    FpsCollector() = default;
    ~FpsCollector();

    FpsCollector(const FpsCollector&) = delete;
    FpsCollector& operator=(const FpsCollector&) = delete;

    // Enables or pauses passive ETW tracing on demand (0% overhead when inactive).
    void setActive(bool active);
    bool isActive() const noexcept { return active_.load(std::memory_order_acquire); }

    // Samples current live FPS/frametime for the foreground window PID.
    FpsSample sampleForegroundFps();

    // Pure testable math helper used by both ETW ring and --self-test.
    static FpsSample computeFpsFromTimestampsUs(const uint64_t* sortedTimestampsUs,
                                                std::size_t count,
                                                uint64_t nowUs,
                                                uint8_t sourceFlag) noexcept;

private:
    static constexpr std::size_t kRingCap = 128;

    bool tryReadRtssSharedMemory(uint32_t fgPid, FpsSample& outSample);
    void startEtwSession();
    void stopEtwSession();
    void etwThreadLoop();
    void recordPresentEvent(uint32_t pid, uint64_t nowUs) noexcept;
    bool trySampleEtwRing(uint32_t fgPid, uint64_t nowUs, FpsSample& outSample);

    static uint32_t queryForegroundPid() noexcept;
    static uint64_t monotonicUs() noexcept;

    std::atomic<bool> active_{false};
    std::atomic<bool> etwRunning_{false};
    std::atomic<bool> etwAvailable_{false};
    uint64_t          etwSessionHandle_ = 0;
    uint64_t          etwTraceHandle_   = 0;
    std::thread       etwThread_;

    std::mutex        ringMtx_;
    uint32_t          ringPid_        = 0;
    uint64_t          ringTimes_[kRingCap] = {};
    std::size_t       ringHead_       = 0;
    std::size_t       ringCount_      = 0;
};

} // namespace apexpad
