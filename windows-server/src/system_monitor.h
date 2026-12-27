#pragma once

#include "fps_collector.h"
#include "fps_monitor.h"
#include "protocol.h"

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>

namespace apexpad {

// ============================================================================
// Lightweight On-Demand PC Hardware Telemetry Collector (Part 1 — v2.3)
//  - Runs on a low-priority background thread ONLY when >=1 phone subscribes
//    (sleeps indefinitely on condition_variable at 0% CPU during gaming/typing!).
//  - Dynamic runtime nvml.dll loading via LoadLibraryW + GetProcAddress (zero link dep!).
//  - Dynamic runtime powrprof.dll loading for CallNtPowerInformation CPU MHz.
//  - Graceful N/A (255) fallback when GPU NVML or Admin CPU thermal access is unavailable.
// ============================================================================
class SystemMonitor {
public:
    SystemMonitor() = default;
    ~SystemMonitor();

    SystemMonitor(const SystemMonitor&) = delete;
    SystemMonitor& operator=(const SystemMonitor&) = delete;

    // Starts/stops the dormant collector thread cleanly.
    void start();
    void stop();

    // Wakes or pauses sampling whenever >=1 client is connected (1Hz baseline, 2Hz in PC Monitor).
    void setSubscription(bool active, bool highRate2Hz);

    // Feeds Racing UDP telemetry frame timestamps (Tier 3 FPS fallback).
    void notifyRacingTelemetryFrame(uint64_t nowUs = 0) noexcept { fpsMonitor_.notifyRacingTelemetryFrame(nowUs); }
    bool isFpsNeedsAdminOrRtss() const noexcept { return !fpsMonitor_.isEtwAvailable() && fpsMonitor_.isEtwPermissionDenied(); }

    // Collects a single synchronous sample (safe for --self-test and initial immediate snapshot).
    SystemTelemetryPacket collectSampleNow(uint16_t seqNum, uint32_t timestampMs);

    // Collects static hardware/software specs + current active app (256 B, cached except active_app).
    SystemSpecsPacket collectSystemSpecs(uint16_t seqNum, const std::string& activeApp);

    // Thread-safe copy of the latest collected packet.
    SystemTelemetryPacket latestSnapshot() const;

    bool isSubscribed() const noexcept { return subscribed_.load(std::memory_order_acquire); }
    bool isHighRate2Hz() const noexcept { return highRate2Hz_.load(std::memory_order_acquire); }
    bool hasNvml() const noexcept { return nvmlReady_; }

private:
    struct NvmlApi {
        using InitFn     = int (*)();
        using ShutdownFn = int (*)();
        using HandleFn   = int (*)(unsigned int, void**);
        using NameFn     = int (*)(void*, char*, unsigned int);
        using UtilFn     = int (*)(void*, void*);
        using TempFn     = int (*)(void*, int, unsigned int*);
        using ClockFn    = int (*)(void*, int, unsigned int*);
        using MemFn      = int (*)(void*, void*);
        using PowerFn    = int (*)(void*, unsigned int*);
        using FanFn      = int (*)(void*, unsigned int*);

        void*      module     = nullptr;
        void*      device0    = nullptr;
        InitFn     initV2     = nullptr;
        ShutdownFn shutdown   = nullptr;
        HandleFn   getHandle  = nullptr;
        NameFn     getName    = nullptr;
        UtilFn     getUtil    = nullptr;
        TempFn     getTemp    = nullptr;
        ClockFn    getClock   = nullptr;
        MemFn      getMem     = nullptr;
        PowerFn    getPower   = nullptr;
        FanFn      getFan     = nullptr;
        bool       initialized = false;
    };

    void workerLoop();
    void initNvml();
    void shutdownNvml();
    void initPowrProf();
    void shutdownPowrProf();

    uint8_t  sampleCpuUsagePct();
    uint16_t sampleCpuClockMhz();
    bool     sampleCpuTempC(uint8_t& outTempC);
    void     sampleRamAndDisk(uint8_t& outRamPct, uint16_t& outRamUsedMb, uint16_t& outRamTotalMb, uint8_t& outDiskPct);
    void     sampleNetworkRates(uint64_t nowMs, uint16_t& outDownKbps, uint16_t& outUpKbps);
    void     sampleGpuMetrics(SystemTelemetryPacket& pkt);
    void     ensureStaticSpecsCached();

    static std::string queryCpuName();
    static void        queryCpuTopology(uint16_t& outCores, uint16_t& outThreads);
    std::string        queryGpuName();
    static std::string queryRamSpec();
    static std::string queryOsName();

    static uint64_t monotonicMs() noexcept;

    std::atomic<bool>       running_{false};
    std::atomic<bool>       subscribed_{false};
    std::atomic<bool>       highRate2Hz_{false};
    std::mutex              wakeMtx_;
    std::condition_variable wakeCv_;
    std::thread             worker_;

    mutable std::mutex      snapMtx_;
    SystemTelemetryPacket   latest_ = {};

    // Delta-tracking baselines (accessed only on collector thread or under sampleMtx_)
    std::mutex sampleMtx_;
    bool       hasCpuBaseline_   = false;
    uint64_t   prevIdleTicks_    = 0;
    uint64_t   prevKernelTicks_  = 0;
    uint64_t   prevUserTicks_    = 0;

    bool       hasNetBaseline_   = false;
    uint64_t   prevNetMs_        = 0;
    uint64_t   prevNetInBytes_   = 0;
    uint64_t   prevNetOutBytes_  = 0;

    uint16_t   sampleSeq_        = 0;
    NvmlApi    nvml_             = {};
    bool       nvmlReady_        = false;
    bool       nvmlAttempted_    = false;

    void*      powrProfMod_      = nullptr;
    void*      callNtPowerFn_    = nullptr;

    FpsMonitor   fpsMonitor_;
    uint8_t      lastCpuTempRaw_   = kTelemetryTempUnavailable;
    uint16_t     cpuTempFlatTicks_ = 0;
    bool         staticSpecsReady_ = false;
    std::string  cachedCpuName_;
    std::string  cachedGpuName_;
    std::string  cachedRamSpec_;
    std::string  cachedOsName_;
    uint16_t     cachedCpuCores_   = 0;
    uint16_t     cachedCpuThreads_ = 0;
};

} // namespace apexpad
