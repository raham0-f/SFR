#include "fps_monitor.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <evntrace.h>
#include <evntcons.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <vector>

namespace apexpad {

namespace {

// Microsoft-Windows-DXGI ETW Provider GUID: {CA11C036-0102-4A2D-A6AD-F03CFED5D3C9}
constexpr GUID kDxgiProviderGuid = {
    0xCA11C036, 0x0102, 0x4A2D, {0xA6, 0xAD, 0xF0, 0x3C, 0xFE, 0xD5, 0xD3, 0xC9}
};
// Microsoft-Windows-DxgKrnl ETW Provider GUID: {802EC45A-1E99-4B83-9920-87C98277BA9D}
constexpr GUID kDxgKrnlProviderGuid = {
    0x802EC45A, 0x1E99, 0x4B83, {0x99, 0x20, 0x87, 0xC9, 0x82, 0x77, 0xBA, 0x9D}
};

constexpr wchar_t kSfrEtwSessionName[] = L"SfrLiveFpsTrace";
constexpr uint32_t kRtssSignature      = 0x52545353u; // 'RTSS'

struct RtssHeaderPrefix {
    DWORD dwSignature;
    DWORD dwVersion;
    DWORD dwAppEntrySize;
    DWORD dwAppArrOffset;
    DWORD dwAppArrSize;
    DWORD dwOSDEntrySize;
    DWORD dwOSDArrOffset;
    DWORD dwOSDArrSize;
    DWORD dwOSDFrame;
};

struct RtssAppEntryPrefix {
    DWORD dwProcessID;
    char  szName[260];
    DWORD dwFlags;
    DWORD dwTime0;
    DWORD dwTime1;
    DWORD dwFrames;
    DWORD dwFrameTime;
};

FpsMonitor* gActiveFpsMonitor = nullptr;
std::mutex  gFpsMonGlobalMtx;

bool guidEqual(const GUID& a, const GUID& b) noexcept {
    return std::memcmp(&a, &b, sizeof(GUID)) == 0;
}

} // namespace

FpsMonitor::~FpsMonitor() {
    setActive(false);
}

uint64_t FpsMonitor::monotonicUs() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count());
}

uint32_t FpsMonitor::queryForegroundPid() noexcept {
    HWND fg = GetForegroundWindow();
    if (!fg) return 0;
    DWORD pid = 0;
    GetWindowThreadProcessId(fg, &pid);
    return static_cast<uint32_t>(pid);
}

uint8_t FpsMonitor::resolveUnavailableExtraFlags(bool rtssDetected, bool etwAvailable) noexcept {
    if (!rtssDetected && !etwAvailable) {
        return kTelemetryExtraFpsNeedsAdminOrRtss;
    }
    return 0;
}

FpsMonitorSample FpsMonitor::computeFpsFromTimestampsUs(const uint64_t* sortedTimestampsUs,
                                                        std::size_t count,
                                                        uint64_t nowUs,
                                                        uint8_t sourceFlag) noexcept {
    FpsMonitorSample out;
    if (!sortedTimestampsUs || count < 2) return out;

    const uint64_t latest = sortedTimestampsUs[count - 1];
    if (nowUs > latest && (nowUs - latest) > 1500000ULL) {
        return out;
    }

    const uint64_t windowStart = (latest > 1000000ULL) ? (latest - 1000000ULL) : 0ULL;
    std::size_t firstIdx = count - 1;
    while (firstIdx > 0 && sortedTimestampsUs[firstIdx - 1] >= windowStart) {
        --firstIdx;
    }
    const std::size_t intervals = (count - 1) - firstIdx;
    if (intervals < 1) return out;

    const uint64_t spanUs = latest - sortedTimestampsUs[firstIdx];
    if (spanUs < 5000ULL) return out;

    const double fps  = (static_cast<double>(intervals) * 1000000.0) / static_cast<double>(spanUs);
    const double ftMs = (static_cast<double>(spanUs) / static_cast<double>(intervals)) / 1000.0;
    if (!std::isfinite(fps) || fps < 1.0 || fps > 2000.0) return out;

    out.valid          = true;
    out.fpsX10         = static_cast<uint16_t>(std::clamp(static_cast<int>(std::lround(fps * 10.0)), 10, 20000));
    out.frametimeMsX10 = static_cast<uint16_t>(std::clamp(static_cast<int>(std::lround(ftMs * 10.0)), 1, 60000));
    out.extraFlags     = static_cast<uint8_t>(kTelemetryExtraFpsValid | sourceFlag);
    return out;
}

bool FpsMonitor::tryReadRtssSharedMemory(uint32_t fgPid, FpsMonitorSample& outSample, bool& outRtssPresent) {
    outRtssPresent = false;
    HANDLE hMap = OpenFileMappingW(FILE_MAP_READ, FALSE, L"RTSSSharedMemoryV2");
    if (!hMap) return false;
    outRtssPresent = true;

    const void* base = MapViewOfFile(hMap, FILE_MAP_READ, 0, 0, 0);
    if (!base) {
        CloseHandle(hMap);
        return false;
    }

    bool found = false;
    RtssHeaderPrefix hdr = {};
    std::memcpy(&hdr, base, sizeof(hdr));

    if (hdr.dwSignature == kRtssSignature &&
        hdr.dwAppEntrySize >= sizeof(RtssAppEntryPrefix) &&
        hdr.dwAppArrSize <= 256 &&
        hdr.dwAppArrOffset >= sizeof(RtssHeaderPrefix)) {

        const uint8_t* bytes = static_cast<const uint8_t*>(base);
        const DWORD nowTick  = GetTickCount();

        RtssAppEntryPrefix best = {};
        bool hasBest = false;
        for (DWORD i = 0; i < hdr.dwAppArrSize; ++i) {
            RtssAppEntryPrefix entry = {};
            std::memcpy(&entry, bytes + hdr.dwAppArrOffset + i * hdr.dwAppEntrySize, sizeof(entry));
            if (entry.dwProcessID == 0 || entry.dwFrames == 0 || entry.dwTime1 <= entry.dwTime0) continue;
            if ((nowTick - entry.dwTime1) > 2000u) continue;

            if (fgPid != 0 && entry.dwProcessID == fgPid) {
                best    = entry;
                hasBest = true;
                break;
            }
            if (!hasBest || entry.dwTime1 > best.dwTime1) {
                best    = entry;
                hasBest = true;
            }
        }

        if (hasBest) {
            const DWORD spanMs = best.dwTime1 - best.dwTime0;
            const double fps   = (spanMs > 0) ? (static_cast<double>(best.dwFrames) * 1000.0 / static_cast<double>(spanMs)) : 0.0;
            const double ftMs  = (best.dwFrameTime > 0)
                ? (static_cast<double>(best.dwFrameTime) / 1000.0)
                : ((fps > 0.1) ? (1000.0 / fps) : 0.0);
            if (std::isfinite(fps) && fps >= 1.0 && fps <= 2000.0) {
                outSample.valid          = true;
                outSample.fpsX10         = static_cast<uint16_t>(std::clamp(static_cast<int>(std::lround(fps * 10.0)), 10, 20000));
                outSample.frametimeMsX10 = static_cast<uint16_t>(std::clamp(static_cast<int>(std::lround(ftMs * 10.0)), 1, 60000));
                outSample.extraFlags     = static_cast<uint8_t>(kTelemetryExtraFpsValid | kTelemetryExtraFpsRtss);
                found = true;
            }
        }
    }

    UnmapViewOfFile(base);
    CloseHandle(hMap);
    return found;
}

void FpsMonitor::notifyRacingTelemetryFrame(uint64_t nowUs) noexcept {
    std::lock_guard<std::mutex> lk(racingMtx_);
    racingTimes_[racingHead_] = (nowUs == 0) ? monotonicUs() : nowUs;
    racingHead_ = (racingHead_ + 1) % kRingCap;
    if (racingCount_ < kRingCap) ++racingCount_;
}

bool FpsMonitor::trySampleRacingRing(uint64_t nowUs, FpsMonitorSample& outSample) {
    uint64_t ordered[kRingCap];
    std::size_t n = 0;
    {
        std::lock_guard<std::mutex> lk(racingMtx_);
        if (racingCount_ < 2) return false;
        const std::size_t oldest = (racingHead_ + kRingCap - racingCount_) % kRingCap;
        for (std::size_t i = 0; i < racingCount_; ++i) {
            ordered[i] = racingTimes_[(oldest + i) % kRingCap];
        }
        n = racingCount_;
    }
    outSample = computeFpsFromTimestampsUs(ordered, n, nowUs, kTelemetryExtraFpsRacing);
    return outSample.valid;
}

void FpsMonitor::recordPresentEvent(uint32_t pid, uint64_t nowUs) noexcept {
    if (pid == 0) return;
    std::lock_guard<std::mutex> lk(ringMtx_);
    if (pid != ringPid_) {
        const uint32_t fg = queryForegroundPid();
        if (fg == 0 || pid != fg) return;
        ringPid_   = pid;
        ringHead_  = 0;
        ringCount_ = 0;
    }
    ringTimes_[ringHead_] = nowUs;
    ringHead_ = (ringHead_ + 1) % kRingCap;
    if (ringCount_ < kRingCap) ++ringCount_;
}

bool FpsMonitor::trySampleEtwRing(uint32_t fgPid, uint64_t nowUs, FpsMonitorSample& outSample) {
    if (!etwAvailable_.load(std::memory_order_acquire) || fgPid == 0) return false;
    uint64_t ordered[kRingCap];
    std::size_t n = 0;
    {
        std::lock_guard<std::mutex> lk(ringMtx_);
        if (ringPid_ != fgPid || ringCount_ < 2) return false;
        const std::size_t oldest = (ringHead_ + kRingCap - ringCount_) % kRingCap;
        for (std::size_t i = 0; i < ringCount_; ++i) {
            ordered[i] = ringTimes_[(oldest + i) % kRingCap];
        }
        n = ringCount_;
    }
    outSample = computeFpsFromTimestampsUs(ordered, n, nowUs, kTelemetryExtraFpsEtw);
    return outSample.valid;
}

void FpsMonitor::setActive(bool active) {
    const bool prev = active_.exchange(active, std::memory_order_acq_rel);
    if (prev == active) return;
    if (active) {
        startEtwSession();
    } else {
        stopEtwSession();
    }
}

void FpsMonitor::startEtwSession() {
    if (etwRunning_.exchange(true, std::memory_order_acq_rel)) return;
    {
        std::lock_guard<std::mutex> lk(gFpsMonGlobalMtx);
        gActiveFpsMonitor = this;
    }
    etwThread_ = std::thread([this]() { etwThreadLoop(); });
}

void FpsMonitor::stopEtwSession() {
    if (!etwRunning_.exchange(false, std::memory_order_acq_rel)) return;

    if (etwTraceHandle_ != 0 && etwTraceHandle_ != static_cast<uint64_t>(INVALID_PROCESSTRACE_HANDLE)) {
        CloseTrace(static_cast<TRACEHANDLE>(etwTraceHandle_));
        etwTraceHandle_ = 0;
    }

    const std::size_t propsSize = sizeof(EVENT_TRACE_PROPERTIES) + sizeof(kSfrEtwSessionName) + 64;
    std::vector<uint8_t> propBuf(propsSize, 0);
    auto* props = reinterpret_cast<EVENT_TRACE_PROPERTIES*>(propBuf.data());
    props->Wnode.BufferSize = static_cast<ULONG>(propsSize);
    props->LoggerNameOffset = sizeof(EVENT_TRACE_PROPERTIES);
    ControlTraceW(static_cast<TRACEHANDLE>(etwSessionHandle_), kSfrEtwSessionName, props, EVENT_TRACE_CONTROL_STOP);
    etwSessionHandle_ = 0;
    etwAvailable_.store(false, std::memory_order_release);

    if (etwThread_.joinable()) {
        etwThread_.join();
    }

    std::lock_guard<std::mutex> lk(gFpsMonGlobalMtx);
    if (gActiveFpsMonitor == this) {
        gActiveFpsMonitor = nullptr;
    }
}

void FpsMonitor::etwThreadLoop() {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_BELOW_NORMAL);

    const std::size_t propsSize = sizeof(EVENT_TRACE_PROPERTIES) + sizeof(kSfrEtwSessionName) + 64;
    std::vector<uint8_t> propBuf(propsSize, 0);
    auto* props = reinterpret_cast<EVENT_TRACE_PROPERTIES*>(propBuf.data());

    auto resetProps = [&]() {
        std::memset(propBuf.data(), 0, propsSize);
        props->Wnode.BufferSize    = static_cast<ULONG>(propsSize);
        props->Wnode.Flags         = WNODE_FLAG_TRACED_GUID;
        props->Wnode.ClientContext = 1; // QPC
        props->LogFileMode         = EVENT_TRACE_REAL_TIME_MODE;
        props->BufferSize          = 16;
        props->MinimumBuffers      = 2;
        props->MaximumBuffers      = 4;
        props->FlushTimer          = 1;
        props->LoggerNameOffset    = sizeof(EVENT_TRACE_PROPERTIES);
    };

    resetProps();
    ControlTraceW(0, kSfrEtwSessionName, props, EVENT_TRACE_CONTROL_STOP);

    resetProps();
    TRACEHANDLE sessHandle = 0;
    ULONG status = StartTraceW(&sessHandle, kSfrEtwSessionName, props);
    if (status != ERROR_SUCCESS) {
        etwPermissionDenied_.store(status == ERROR_ACCESS_DENIED, std::memory_order_release);
        etwAvailable_.store(false, std::memory_order_release);
        return;
    }
    etwPermissionDenied_.store(false, std::memory_order_release);
    etwSessionHandle_ = static_cast<uint64_t>(sessHandle);

    // Enable DXGI (DirectX) + DxgKrnl (Vulkan / DirectX kernel flip) Present events!
    const ULONG s1 = EnableTraceEx2(sessHandle, &kDxgiProviderGuid, EVENT_CONTROL_CODE_ENABLE_PROVIDER,
                                    TRACE_LEVEL_INFORMATION, 0xFFFFFFFFFFFFFFFFULL, 0, 0, nullptr);
    // DxgKrnl Keyword 0x0000000000000040 = Base/Present events (low overhead, never floods trace)
    (void)EnableTraceEx2(sessHandle, &kDxgKrnlProviderGuid, EVENT_CONTROL_CODE_ENABLE_PROVIDER,
                         TRACE_LEVEL_INFORMATION, 0x0000000000000040ULL, 0, 0, nullptr);

    if (s1 != ERROR_SUCCESS) {
        ControlTraceW(sessHandle, kSfrEtwSessionName, props, EVENT_TRACE_CONTROL_STOP);
        etwSessionHandle_ = 0;
        etwAvailable_.store(false, std::memory_order_release);
        return;
    }

    EVENT_TRACE_LOGFILEW logFile = {};
    logFile.LoggerName          = const_cast<LPWSTR>(kSfrEtwSessionName);
    logFile.ProcessTraceMode    = PROCESS_TRACE_MODE_REAL_TIME | PROCESS_TRACE_MODE_EVENT_RECORD;
    logFile.EventRecordCallback = [](PEVENT_RECORD rec) {
        if (!rec) return;
        const USHORT evId = rec->EventHeader.EventDescriptor.Id;
        const bool isDxgiPresent = guidEqual(rec->EventHeader.ProviderId, kDxgiProviderGuid) &&
                                   (evId == 42 || evId == 54);
        // DxgKrnl Present (184) / Blt / Flip (168) covers Vulkan & OpenGL apps too
        const bool isDxgKrnlPresent = guidEqual(rec->EventHeader.ProviderId, kDxgKrnlProviderGuid) &&
                                      (evId == 184 || evId == 168);
        if (isDxgiPresent || isDxgKrnlPresent) {
            FpsMonitor* self = gActiveFpsMonitor;
            if (self && self->etwRunning_.load(std::memory_order_relaxed)) {
                self->recordPresentEvent(rec->EventHeader.ProcessId, monotonicUs());
            }
        }
    };

    TRACEHANDLE traceH = OpenTraceW(&logFile);
    if (traceH == INVALID_PROCESSTRACE_HANDLE) {
        ControlTraceW(sessHandle, kSfrEtwSessionName, props, EVENT_TRACE_CONTROL_STOP);
        etwSessionHandle_ = 0;
        etwAvailable_.store(false, std::memory_order_release);
        return;
    }

    etwTraceHandle_ = static_cast<uint64_t>(traceH);
    etwAvailable_.store(true, std::memory_order_release);

    ProcessTrace(&traceH, 1, nullptr, nullptr);

    etwAvailable_.store(false, std::memory_order_release);
    if (etwTraceHandle_ != 0) {
        CloseTrace(traceH);
        etwTraceHandle_ = 0;
    }
}

FpsMonitorSample FpsMonitor::sampleForegroundFps() {
    FpsMonitorSample out;
    const uint32_t fgPid = queryForegroundPid();
    const uint64_t nowUs = monotonicUs();

    // Tier 1: RTSS Shared Memory (MSI Afterburner / RivaTuner — works without Admin!)
    bool rtssPresent = false;
    if (tryReadRtssSharedMemory(fgPid, out, rtssPresent)) {
        return out;
    }

    // Tier 2: Native Windows ETW DXGI/DxgKrnl Present Consumer (works natively when Admin / PerfLogUsers)
    if (trySampleEtwRing(fgPid, nowUs, out)) {
        return out;
    }

    // Tier 3: Racing UDP Telemetry (0x10) frame-rate fallback when active
    if (trySampleRacingRing(nowUs, out)) {
        return out;
    }

    // Transparent status: never emit a silent 0! Tell Android if Admin or RTSS is needed.
    out.extraFlags = resolveUnavailableExtraFlags(rtssPresent, etwAvailable_.load(std::memory_order_acquire));
    return out;
}

} // namespace apexpad
