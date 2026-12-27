#include "fps_collector.h"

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
constexpr wchar_t kApexEtwSessionName[] = L"ApexPadLiveFpsTrace";

// RTSSSharedMemoryV2 binary ABI header & entry prefix (unchanged across RTSS 2.x/7.x)
constexpr uint32_t kRtssSignature = 0x52545353u; // 'RTSS'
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
    DWORD dwTime0;      // First frame timestamp (ms)
    DWORD dwTime1;      // Last frame timestamp (ms)
    DWORD dwFrames;     // Frame count in [dwTime0, dwTime1]
    DWORD dwFrameTime;  // Instantaneous frametime in microseconds!
};

FpsCollector* gActiveEtwCollector = nullptr;
std::mutex    gEtwGlobalMtx;

} // namespace

FpsCollector::~FpsCollector() {
    setActive(false);
}

uint64_t FpsCollector::monotonicUs() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count());
}

uint32_t FpsCollector::queryForegroundPid() noexcept {
    HWND fg = GetForegroundWindow();
    if (!fg) return 0;
    DWORD pid = 0;
    GetWindowThreadProcessId(fg, &pid);
    return static_cast<uint32_t>(pid);
}

FpsSample FpsCollector::computeFpsFromTimestampsUs(const uint64_t* sortedTimestampsUs,
                                                   std::size_t count,
                                                   uint64_t nowUs,
                                                   uint8_t sourceFlag) noexcept {
    FpsSample out;
    if (!sortedTimestampsUs || count < 2) return out;

    // Require recent Present activity within the last 1.5 seconds so stale games return N/A!
    const uint64_t latest = sortedTimestampsUs[count - 1];
    if (nowUs > latest && (nowUs - latest) > 1500000ULL) {
        return out;
    }

    // Use events within the most recent ~1.0 second rolling window for smooth, responsive FPS
    const uint64_t windowStart = (latest > 1000000ULL) ? (latest - 1000000ULL) : 0ULL;
    std::size_t firstIdx = count - 1;
    while (firstIdx > 0 && sortedTimestampsUs[firstIdx - 1] >= windowStart) {
        --firstIdx;
    }
    const std::size_t intervals = (count - 1) - firstIdx;
    if (intervals < 1) return out;

    const uint64_t spanUs = latest - sortedTimestampsUs[firstIdx];
    if (spanUs < 5000ULL) return out; // Guard against divide-by-zero / duplicate bursts

    const double fps = (static_cast<double>(intervals) * 1000000.0) / static_cast<double>(spanUs);
    const double ftMs = (static_cast<double>(spanUs) / static_cast<double>(intervals)) / 1000.0;
    if (!std::isfinite(fps) || fps < 1.0 || fps > 2000.0) return out;

    out.valid          = true;
    out.fpsX10         = static_cast<uint16_t>(std::clamp(static_cast<int>(std::lround(fps * 10.0)), 10, 20000));
    out.frametimeMsX10 = static_cast<uint16_t>(std::clamp(static_cast<int>(std::lround(ftMs * 10.0)), 1, 60000));
    out.extraFlags     = static_cast<uint8_t>(kTelemetryExtraFpsValid | sourceFlag);
    return out;
}

bool FpsCollector::tryReadRtssSharedMemory(uint32_t fgPid, FpsSample& outSample) {
    HANDLE hMap = OpenFileMappingW(FILE_MAP_READ, FALSE, L"RTSSSharedMemoryV2");
    if (!hMap) return false;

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
        const DWORD nowTick = GetTickCount();

        // Prefer exact foreground PID; fallback to most recently active RTSS 3D process
        RtssAppEntryPrefix best = {};
        bool hasBest = false;
        bool exactMatch = false;

        for (DWORD i = 0; i < hdr.dwAppArrSize; ++i) {
            RtssAppEntryPrefix entry = {};
            std::memcpy(&entry, bytes + hdr.dwAppArrOffset + i * hdr.dwAppEntrySize, sizeof(entry));
            if (entry.dwProcessID == 0 || entry.dwFrames == 0 || entry.dwTime1 <= entry.dwTime0) continue;
            if ((nowTick - entry.dwTime1) > 2000u) continue; // Stale entry

            if (fgPid != 0 && entry.dwProcessID == fgPid) {
                best = entry;
                hasBest = true;
                exactMatch = true;
                break;
            }
            if (!hasBest || entry.dwTime1 > best.dwTime1) {
                best = entry;
                hasBest = true;
            }
        }
        (void)exactMatch;

        if (hasBest) {
            const DWORD spanMs = best.dwTime1 - best.dwTime0;
            double fps = (spanMs > 0) ? (static_cast<double>(best.dwFrames) * 1000.0 / static_cast<double>(spanMs)) : 0.0;
            double ftMs = (best.dwFrameTime > 0)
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

void FpsCollector::recordPresentEvent(uint32_t pid, uint64_t nowUs) noexcept {
    if (pid == 0) return;
    std::lock_guard<std::mutex> lk(ringMtx_);
    if (pid != ringPid_) {
        // Track only the foreground PID to keep lock time ~nanoseconds and memory O(1)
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

bool FpsCollector::trySampleEtwRing(uint32_t fgPid, uint64_t nowUs, FpsSample& outSample) {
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

void FpsCollector::setActive(bool active) {
    const bool prev = active_.exchange(active, std::memory_order_acq_rel);
    if (prev == active) return;
    if (active) {
        startEtwSession();
    } else {
        stopEtwSession();
    }
}

void FpsCollector::startEtwSession() {
    if (etwRunning_.exchange(true, std::memory_order_acq_rel)) return;
    {
        std::lock_guard<std::mutex> lk(gEtwGlobalMtx);
        gActiveEtwCollector = this;
    }
    etwThread_ = std::thread([this]() { etwThreadLoop(); });
}

void FpsCollector::stopEtwSession() {
    if (!etwRunning_.exchange(false, std::memory_order_acq_rel)) return;

    if (etwTraceHandle_ != 0 && etwTraceHandle_ != static_cast<uint64_t>(INVALID_PROCESSTRACE_HANDLE)) {
        CloseTrace(static_cast<TRACEHANDLE>(etwTraceHandle_));
        etwTraceHandle_ = 0;
    }

    // Stop the named ETW session cleanly so ProcessTrace unblocks immediately
    const std::size_t propsSize = sizeof(EVENT_TRACE_PROPERTIES) + sizeof(kApexEtwSessionName) + 64;
    std::vector<uint8_t> propBuf(propsSize, 0);
    auto* props = reinterpret_cast<EVENT_TRACE_PROPERTIES*>(propBuf.data());
    props->Wnode.BufferSize = static_cast<ULONG>(propsSize);
    props->LoggerNameOffset = sizeof(EVENT_TRACE_PROPERTIES);
    ControlTraceW(static_cast<TRACEHANDLE>(etwSessionHandle_), kApexEtwSessionName, props, EVENT_TRACE_CONTROL_STOP);
    etwSessionHandle_ = 0;
    etwAvailable_.store(false, std::memory_order_release);

    if (etwThread_.joinable()) {
        etwThread_.join();
    }

    std::lock_guard<std::mutex> lk(gEtwGlobalMtx);
    if (gActiveEtwCollector == this) {
        gActiveEtwCollector = nullptr;
    }
}

void FpsCollector::etwThreadLoop() {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_BELOW_NORMAL);

    const std::size_t propsSize = sizeof(EVENT_TRACE_PROPERTIES) + sizeof(kApexEtwSessionName) + 64;
    std::vector<uint8_t> propBuf(propsSize, 0);
    auto* props = reinterpret_cast<EVENT_TRACE_PROPERTIES*>(propBuf.data());

    auto resetProps = [&]() {
        std::memset(propBuf.data(), 0, propsSize);
        props->Wnode.BufferSize    = static_cast<ULONG>(propsSize);
        props->Wnode.Flags         = WNODE_FLAG_TRACED_GUID;
        props->Wnode.ClientContext = 1; // QPC clock
        props->LogFileMode         = EVENT_TRACE_REAL_TIME_MODE;
        props->BufferSize          = 16; // 16 KB compact buffers
        props->MinimumBuffers      = 2;
        props->MaximumBuffers      = 4;
        props->FlushTimer          = 1;
        props->LoggerNameOffset    = sizeof(EVENT_TRACE_PROPERTIES);
    };

    // Clean up any stale session left over from a hard crash
    resetProps();
    ControlTraceW(0, kApexEtwSessionName, props, EVENT_TRACE_CONTROL_STOP);

    resetProps();
    TRACEHANDLE sessHandle = 0;
    ULONG status = StartTraceW(&sessHandle, kApexEtwSessionName, props);
    if (status != ERROR_SUCCESS) {
        // Expected when running non-elevated without Performance Log Users rights -> graceful N/A!
        etwAvailable_.store(false, std::memory_order_release);
        return;
    }
    etwSessionHandle_ = static_cast<uint64_t>(sessHandle);

    // Enable ONLY Microsoft-Windows-DXGI Present events (low overhead, anti-cheat safe!)
    status = EnableTraceEx2(sessHandle, &kDxgiProviderGuid, EVENT_CONTROL_CODE_ENABLE_PROVIDER,
                            TRACE_LEVEL_INFORMATION, 0xFFFFFFFFFFFFFFFFULL, 0, 0, nullptr);
    if (status != ERROR_SUCCESS) {
        ControlTraceW(sessHandle, kApexEtwSessionName, props, EVENT_TRACE_CONTROL_STOP);
        etwSessionHandle_ = 0;
        etwAvailable_.store(false, std::memory_order_release);
        return;
    }

    EVENT_TRACE_LOGFILEW logFile = {};
    logFile.LoggerName          = const_cast<LPWSTR>(kApexEtwSessionName);
    logFile.ProcessTraceMode    = PROCESS_TRACE_MODE_REAL_TIME | PROCESS_TRACE_MODE_EVENT_RECORD;
    logFile.EventRecordCallback = [](PEVENT_RECORD rec) {
        if (!rec) return;
        // Microsoft-Windows-DXGI PresentStart = Event ID 42 (Present), 54 (PresentMultiplaneOverlay)
        const USHORT evId = rec->EventHeader.EventDescriptor.Id;
        if (evId == 42 || evId == 54) {
            FpsCollector* self = gActiveEtwCollector;
            if (self && self->etwRunning_.load(std::memory_order_relaxed)) {
                self->recordPresentEvent(rec->EventHeader.ProcessId, monotonicUs());
            }
        }
    };

    TRACEHANDLE traceH = OpenTraceW(&logFile);
    if (traceH == INVALID_PROCESSTRACE_HANDLE) {
        ControlTraceW(sessHandle, kApexEtwSessionName, props, EVENT_TRACE_CONTROL_STOP);
        etwSessionHandle_ = 0;
        etwAvailable_.store(false, std::memory_order_release);
        return;
    }

    etwTraceHandle_ = static_cast<uint64_t>(traceH);
    etwAvailable_.store(true, std::memory_order_release);

    // Blocks until stopEtwSession() stops the trace cleanly
    ProcessTrace(&traceH, 1, nullptr, nullptr);

    etwAvailable_.store(false, std::memory_order_release);
    if (etwTraceHandle_ != 0) {
        CloseTrace(traceH);
        etwTraceHandle_ = 0;
    }
}

FpsSample FpsCollector::sampleForegroundFps() {
    FpsSample out;
    const uint32_t fgPid = queryForegroundPid();

    // 1. Primary fast path: RivaTuner Statistics Server shared memory (works without Admin!)
    if (tryReadRtssSharedMemory(fgPid, out)) {
        return out;
    }

    // 2. Native built-in fallback: passive ETW DXGI Present trace (anti-cheat safe!)
    if (trySampleEtwRing(fgPid, monotonicUs(), out)) {
        return out;
    }

    // 3. Clean unavailable state (FPS_VALID = 0, 0xFFFF) — never fabricate fake FPS!
    return out;
}

} // namespace apexpad
