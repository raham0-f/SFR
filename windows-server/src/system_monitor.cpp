#include "system_monitor.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <dxgi.h>
#include <iphlpapi.h>
#include <netioapi.h>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstring>
#include <sstream>
#include <vector>

namespace apexpad {

namespace {

// Exact Win32 PROCESSOR_POWER_INFORMATION layout (often omitted from MinGW powrprof.h)
struct WinProcessorPowerInfo {
    ULONG Number;
    ULONG MaxMhz;
    ULONG CurrentMhz;
    ULONG MhzLimit;
    ULONG MaxIdleState;
    ULONG CurrentIdleState;
};

// NVML ABI structures (identical across 64-bit Windows NVIDIA drivers)
struct NvmlUtilization {
    unsigned int gpu;
    unsigned int memory;
};

struct NvmlMemory {
    unsigned long long total;
    unsigned long long free;
    unsigned long long used;
};

constexpr int kNvmlSuccess       = 0;
constexpr int kNvmlTempGpu       = 0;
constexpr int kNvmlClockGraphics = 0;

// Exact Win32 CallNtPowerInformation signature
using CallNtPowerInfoFn = LONG(WINAPI*)(int, PVOID, ULONG, PVOID, ULONG);
constexpr int kProcessorInformation = 11;

uint64_t fileTimeToU64(const FILETIME& ft) noexcept {
    return (static_cast<uint64_t>(ft.dwHighDateTime) << 32) | static_cast<uint64_t>(ft.dwLowDateTime);
}

template <typename Fn>
Fn loadProc(HMODULE mod, const char* name) noexcept {
    void* raw = reinterpret_cast<void*>(GetProcAddress(mod, name));
    return reinterpret_cast<Fn>(raw);
}

std::string wideToUtf8Local(const std::wstring& ws) {
    if (ws.empty()) return {};
    const int needed = WideCharToMultiByte(CP_UTF8, 0, ws.data(), static_cast<int>(ws.size()),
                                           nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<std::size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, ws.data(), static_cast<int>(ws.size()),
                        out.data(), needed, nullptr, nullptr);
    return out;
}

std::string collapseSpaces(const std::string& raw) {
    std::string out;
    out.reserve(raw.size());
    bool prevSpace = true;
    for (char c : raw) {
        if (std::isspace(static_cast<unsigned char>(c))) {
            if (!prevSpace) {
                out.push_back(' ');
                prevSpace = true;
            }
        } else {
            out.push_back(c);
            prevSpace = false;
        }
    }
    while (!out.empty() && out.back() == ' ') out.pop_back();
    return out;
}

std::string readRegistryString(HKEY root, const wchar_t* subKey, const wchar_t* valueName) {
    HKEY hKey = nullptr;
    if (RegOpenKeyExW(root, subKey, 0, KEY_READ, &hKey) != ERROR_SUCCESS) return {};
    wchar_t buf[256] = {};
    DWORD type = 0;
    DWORD bytes = sizeof(buf) - sizeof(wchar_t);
    std::string result;
    if (RegQueryValueExW(hKey, valueName, nullptr, &type, reinterpret_cast<LPBYTE>(buf), &bytes) == ERROR_SUCCESS &&
        (type == REG_SZ || type == REG_EXPAND_SZ)) {
        result = collapseSpaces(wideToUtf8Local(buf));
    }
    RegCloseKey(hKey);
    return result;
}

struct RtlOsVersionInfoExW {
    ULONG dwOSVersionInfoSize;
    ULONG dwMajorVersion;
    ULONG dwMinorVersion;
    ULONG dwBuildNumber;
    ULONG dwPlatformId;
    WCHAR szCSDVersion[128];
    USHORT wServicePackMajor;
    USHORT wServicePackMinor;
    USHORT wSuiteMask;
    BYTE  wProductType;
    BYTE  wReserved;
};

constexpr GUID kIidIdxgifactory1 = {
    0x770aae78, 0xf26f, 0x4dba, {0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87}
};

} // namespace

SystemMonitor::~SystemMonitor() {
    stop();
}

uint64_t SystemMonitor::monotonicMs() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

void SystemMonitor::start() {
    if (running_.exchange(true, std::memory_order_acq_rel)) return;
    worker_ = std::thread([this]() { workerLoop(); });
}

void SystemMonitor::stop() {
    fpsMonitor_.setActive(false);
    if (!running_.exchange(false, std::memory_order_acq_rel)) return;
    {
        std::lock_guard<std::mutex> lk(wakeMtx_);
    }
    wakeCv_.notify_all();
    if (worker_.joinable()) {
        worker_.join();
    }
    shutdownNvml();
    shutdownPowrProf();
}

void SystemMonitor::setSubscription(bool active, bool highRate2Hz) {
    fpsMonitor_.setActive(active);
    const bool prevActive = subscribed_.exchange(active, std::memory_order_acq_rel);
    const bool prevRate   = highRate2Hz_.exchange(highRate2Hz, std::memory_order_acq_rel);
    if (prevActive != active || prevRate != highRate2Hz) {
        std::lock_guard<std::mutex> lk(wakeMtx_);
        wakeCv_.notify_all();
    }
}

SystemTelemetryPacket SystemMonitor::latestSnapshot() const {
    std::lock_guard<std::mutex> lk(snapMtx_);
    return latest_;
}

void SystemMonitor::initNvml() {
    if (nvmlAttempted_) return;
    nvmlAttempted_ = true;

    HMODULE mod = LoadLibraryW(L"nvml.dll");
    if (!mod) {
        // Fallback standard NVIDIA driver path on Windows 10/11
        mod = LoadLibraryW(L"C:\\Windows\\System32\\nvml.dll");
    }
    if (!mod) return;

    nvml_.module    = mod;
    nvml_.initV2    = loadProc<NvmlApi::InitFn>(mod, "nvmlInit_v2");
    nvml_.shutdown  = loadProc<NvmlApi::ShutdownFn>(mod, "nvmlShutdown");
    nvml_.getHandle = loadProc<NvmlApi::HandleFn>(mod, "nvmlDeviceGetHandleByIndex_v2");
    nvml_.getName   = loadProc<NvmlApi::NameFn>(mod, "nvmlDeviceGetName");
    nvml_.getUtil   = loadProc<NvmlApi::UtilFn>(mod, "nvmlDeviceGetUtilizationRates");
    nvml_.getTemp   = loadProc<NvmlApi::TempFn>(mod, "nvmlDeviceGetTemperature");
    nvml_.getClock  = loadProc<NvmlApi::ClockFn>(mod, "nvmlDeviceGetClockInfo");
    nvml_.getMem    = loadProc<NvmlApi::MemFn>(mod, "nvmlDeviceGetMemoryInfo");
    nvml_.getPower  = loadProc<NvmlApi::PowerFn>(mod, "nvmlDeviceGetPowerUsage");
    nvml_.getFan    = loadProc<NvmlApi::FanFn>(mod, "nvmlDeviceGetFanSpeed");

    if (!nvml_.initV2 || !nvml_.getHandle) {
        shutdownNvml();
        return;
    }

    if (nvml_.initV2() != kNvmlSuccess) {
        shutdownNvml();
        return;
    }
    nvml_.initialized = true;

    void* dev = nullptr;
    if (nvml_.getHandle(0, &dev) != kNvmlSuccess || !dev) {
        shutdownNvml();
        return;
    }
    nvml_.device0 = dev;
    nvmlReady_    = true;
}

void SystemMonitor::shutdownNvml() {
    if (nvml_.initialized && nvml_.shutdown) {
        nvml_.shutdown();
    }
    if (nvml_.module) {
        FreeLibrary(static_cast<HMODULE>(nvml_.module));
    }
    nvml_      = {};
    nvmlReady_ = false;
}

void SystemMonitor::initPowrProf() {
    if (powrProfMod_) return;
    HMODULE mod = LoadLibraryW(L"powrprof.dll");
    if (!mod) return;
    void* sym = reinterpret_cast<void*>(GetProcAddress(mod, "CallNtPowerInformation"));
    if (!sym) {
        FreeLibrary(mod);
        return;
    }
    powrProfMod_   = mod;
    callNtPowerFn_ = sym;
}

void SystemMonitor::shutdownPowrProf() {
    if (powrProfMod_) {
        FreeLibrary(static_cast<HMODULE>(powrProfMod_));
        powrProfMod_   = nullptr;
        callNtPowerFn_ = nullptr;
    }
}

uint8_t SystemMonitor::sampleCpuUsagePct() {
    FILETIME idleFt = {}, kernelFt = {}, userFt = {};
    if (!GetSystemTimes(&idleFt, &kernelFt, &userFt)) {
        return 0;
    }
    const uint64_t idle   = fileTimeToU64(idleFt);
    const uint64_t kernel = fileTimeToU64(kernelFt);
    const uint64_t user   = fileTimeToU64(userFt);

    if (!hasCpuBaseline_) {
        hasCpuBaseline_  = true;
        prevIdleTicks_   = idle;
        prevKernelTicks_ = kernel;
        prevUserTicks_   = user;
        return 0;
    }

    const uint64_t dIdle   = (idle >= prevIdleTicks_) ? (idle - prevIdleTicks_) : 0;
    const uint64_t dKernel = (kernel >= prevKernelTicks_) ? (kernel - prevKernelTicks_) : 0;
    const uint64_t dUser   = (user >= prevUserTicks_) ? (user - prevUserTicks_) : 0;

    prevIdleTicks_   = idle;
    prevKernelTicks_ = kernel;
    prevUserTicks_   = user;

    // Note: kernel time INCLUDES idle time on Windows
    const uint64_t total = dKernel + dUser;
    if (total == 0) return 0;
    const uint64_t busy = (total > dIdle) ? (total - dIdle) : 0;
    const uint64_t pct  = (busy * 100ULL + total / 2ULL) / total;
    return static_cast<uint8_t>(std::min<uint64_t>(pct, 100ULL));
}

uint16_t SystemMonitor::sampleCpuClockMhz() {
    initPowrProf();
    if (!callNtPowerFn_) return 0;

    SYSTEM_INFO si = {};
    GetSystemInfo(&si);
    const DWORD cpuCount = std::clamp<DWORD>(si.dwNumberOfProcessors, 1, 128);
    std::vector<WinProcessorPowerInfo> info(cpuCount);

    auto fn = reinterpret_cast<CallNtPowerInfoFn>(callNtPowerFn_);
    const LONG status = fn(
        kProcessorInformation,
        nullptr,
        0,
        info.data(),
        static_cast<ULONG>(info.size() * sizeof(WinProcessorPowerInfo)));
    if (status != 0) return 0;

    uint64_t sumMhz = 0;
    uint32_t valid  = 0;
    for (const auto& p : info) {
        if (p.CurrentMhz > 0 && p.CurrentMhz < 20000) {
            sumMhz += p.CurrentMhz;
            ++valid;
        }
    }
    if (valid == 0) return 0;
    return static_cast<uint16_t>(std::min<uint64_t>(sumMhz / valid, 65535ULL));
}

bool SystemMonitor::sampleCpuTempC(uint8_t& outTempC) {
    // Graceful best-effort probe for LibreHardwareMonitor / OpenHardwareMonitor / CoreTemp shared memory.
    // Never fabricates fake zero temperatures when Windows blocks ACPI thermal zone without Admin!
    HANDLE hMap = OpenFileMappingW(FILE_MAP_READ, FALSE, L"CoreTempMappingObject");
    if (hMap) {
        // CoreTemp exposes float fTemp[256] starting at offset 256*4 + 256*4 = 2048? Actually CoreTemp
        // shared struct is: unsigned int uiLoad[256], unsigned int uiTjMax[128], unsigned int uiCoreCnt,
        // unsigned int uiCPUCnt, float fTemp[256] -> offset = (256 + 128 + 2) * 4 = 1544 bytes.
        const void* view = MapViewOfFile(hMap, FILE_MAP_READ, 0, 0, 2048);
        bool ok = false;
        if (view) {
            const uint8_t* bytes = static_cast<const uint8_t*>(view);
            uint32_t coreCnt = 0;
            std::memcpy(&coreCnt, bytes + (256 + 128) * 4, sizeof(uint32_t));
            if (coreCnt >= 1 && coreCnt <= 64) {
                float maxT = 0.0f;
                const uint32_t limit = std::min<uint32_t>(coreCnt, 32);
                for (uint32_t i = 0; i < limit; ++i) {
                    float t = 0.0f;
                    std::memcpy(&t, bytes + (256 + 128 + 2) * 4 + i * 4, sizeof(float));
                    if (std::isfinite(t) && t >= 15.0f && t <= 125.0f && t > maxT) {
                        maxT = t;
                    }
                }
                if (maxT >= 15.0f) {
                    const uint8_t reading = static_cast<uint8_t>(std::clamp(static_cast<int>(std::lround(maxT)), 0, 125));
                    // Reject stuck/bogus static sensor values (e.g. frozen 99°C/100°C ACPI thermal stub)
                    if (reading >= 98 && reading == lastCpuTempRaw_) {
                        if (++cpuTempFlatTicks_ >= 5) {
                            ok = false;
                        } else {
                            outTempC = reading;
                            ok = true;
                        }
                    } else {
                        lastCpuTempRaw_   = reading;
                        cpuTempFlatTicks_ = 0;
                        outTempC = reading;
                        ok = true;
                    }
                }
            }
            UnmapViewOfFile(view);
        }
        CloseHandle(hMap);
        if (ok) return true;
    }

    outTempC = kTelemetryTempUnavailable;
    return false;
}

void SystemMonitor::sampleRamAndDisk(uint8_t& outRamPct,
                                     uint16_t& outRamUsedMb,
                                     uint16_t& outRamTotalMb,
                                     uint8_t& outDiskPct) {
    MEMORYSTATUSEX mem = {};
    mem.dwLength = sizeof(mem);
    if (GlobalMemoryStatusEx(&mem) && mem.ullTotalPhys > 0) {
        const uint64_t totalMb = mem.ullTotalPhys / (1024ULL * 1024ULL);
        const uint64_t usedBytes = (mem.ullTotalPhys >= mem.ullAvailPhys)
            ? (mem.ullTotalPhys - mem.ullAvailPhys) : 0ULL;
        const uint64_t usedMb = usedBytes / (1024ULL * 1024ULL);
        outRamPct     = static_cast<uint8_t>(std::min<DWORD>(mem.dwMemoryLoad, 100));
        outRamTotalMb = static_cast<uint16_t>(std::min<uint64_t>(totalMb, 65535ULL));
        outRamUsedMb  = static_cast<uint16_t>(std::min<uint64_t>(usedMb, 65535ULL));
    } else {
        outRamPct     = 0;
        outRamUsedMb  = 0;
        outRamTotalMb = 0;
    }

    // Active OS volume usage % (C:\ or %SystemDrive%\)
    wchar_t sysDir[MAX_PATH] = {};
    wchar_t rootDrive[4] = L"C:\\";
    if (GetSystemDirectoryW(sysDir, MAX_PATH) >= 3 && sysDir[1] == L':') {
        rootDrive[0] = sysDir[0];
    }
    ULARGE_INTEGER avail = {}, total = {}, freeBytes = {};
    if (GetDiskFreeSpaceExW(rootDrive, &avail, &total, &freeBytes) && total.QuadPart > 0) {
        const uint64_t used = (total.QuadPart >= freeBytes.QuadPart)
            ? (total.QuadPart - freeBytes.QuadPart) : 0ULL;
        const uint64_t pct = (used * 100ULL + total.QuadPart / 2ULL) / total.QuadPart;
        outDiskPct = static_cast<uint8_t>(std::min<uint64_t>(pct, 100ULL));
    } else {
        outDiskPct = 0;
    }
}

void SystemMonitor::sampleNetworkRates(uint64_t nowMs, uint16_t& outDownKbps, uint16_t& outUpKbps) {
    outDownKbps = 0;
    outUpKbps   = 0;

    PMIB_IF_TABLE2 table = nullptr;
    if (GetIfTable2(&table) != NO_ERROR || !table) {
        return;
    }

    uint64_t totalIn  = 0;
    uint64_t totalOut = 0;
    for (ULONG i = 0; i < table->NumEntries; ++i) {
        const MIB_IF_ROW2& row = table->Table[i];
        if (row.OperStatus != IfOperStatusUp) continue;
        if (row.Type == IF_TYPE_SOFTWARE_LOOPBACK || row.Type == IF_TYPE_TUNNEL) continue;
        if (!row.InterfaceAndOperStatusFlags.HardwareInterface) continue;
        totalIn  += row.InOctets;
        totalOut += row.OutOctets;
    }
    FreeMibTable(table);

    if (!hasNetBaseline_) {
        hasNetBaseline_  = true;
        prevNetMs_       = nowMs;
        prevNetInBytes_  = totalIn;
        prevNetOutBytes_ = totalOut;
        return;
    }

    const uint64_t dtMs = (nowMs > prevNetMs_) ? (nowMs - prevNetMs_) : 0;
    if (dtMs >= 100) {
        const uint64_t dIn  = (totalIn >= prevNetInBytes_) ? (totalIn - prevNetInBytes_) : 0;
        const uint64_t dOut = (totalOut >= prevNetOutBytes_) ? (totalOut - prevNetOutBytes_) : 0;
        // Bytes per dtMs -> KB/s = (bytes * 1000) / (dtMs * 1024)
        const uint64_t downKbps = (dIn * 1000ULL) / (dtMs * 1024ULL);
        const uint64_t upKbps   = (dOut * 1000ULL) / (dtMs * 1024ULL);
        outDownKbps = static_cast<uint16_t>(std::min<uint64_t>(downKbps, 65535ULL));
        outUpKbps   = static_cast<uint16_t>(std::min<uint64_t>(upKbps, 65535ULL));
    }

    prevNetMs_       = nowMs;
    prevNetInBytes_  = totalIn;
    prevNetOutBytes_ = totalOut;
}

void SystemMonitor::sampleGpuMetrics(SystemTelemetryPacket& pkt) {
    pkt.gpu_usage_pct     = 0;
    pkt.gpu_temp_c        = kTelemetryTempUnavailable;
    pkt.gpu_clock_mhz     = 0;
    pkt.gpu_vram_used_mb  = 0;
    pkt.gpu_vram_total_mb = 0;
    pkt.power_watts_x10   = 0;

    initNvml();
    if (!nvmlReady_ || !nvml_.device0) {
        return;
    }

    pkt.flags |= kTelemetryFlagGpuNvidia;

    if (nvml_.getUtil) {
        NvmlUtilization util = {};
        if (nvml_.getUtil(nvml_.device0, &util) == kNvmlSuccess) {
            pkt.gpu_usage_pct = static_cast<uint8_t>(std::min<unsigned int>(util.gpu, 100u));
        }
    }
    if (nvml_.getTemp) {
        unsigned int temp = 0;
        if (nvml_.getTemp(nvml_.device0, kNvmlTempGpu, &temp) == kNvmlSuccess && temp <= 125u) {
            pkt.gpu_temp_c = static_cast<uint8_t>(temp);
            pkt.flags |= kTelemetryFlagGpuTempOk;
        }
    }
    if (nvml_.getClock) {
        unsigned int clk = 0;
        if (nvml_.getClock(nvml_.device0, kNvmlClockGraphics, &clk) == kNvmlSuccess) {
            pkt.gpu_clock_mhz = static_cast<uint16_t>(std::min<unsigned int>(clk, 65535u));
        }
    }
    if (nvml_.getMem) {
        NvmlMemory mem = {};
        if (nvml_.getMem(nvml_.device0, &mem) == kNvmlSuccess) {
            pkt.gpu_vram_used_mb  = static_cast<uint16_t>(std::min<uint64_t>(mem.used / (1024ULL * 1024ULL), 65535ULL));
            pkt.gpu_vram_total_mb = static_cast<uint16_t>(std::min<uint64_t>(mem.total / (1024ULL * 1024ULL), 65535ULL));
        }
    }
    if (nvml_.getPower) {
        unsigned int mW = 0;
        if (nvml_.getPower(nvml_.device0, &mW) == kNvmlSuccess) {
            // Convert milliwatts to tenths of a watt (mW / 100)
            pkt.power_watts_x10 = static_cast<uint16_t>(std::min<unsigned int>((mW + 50u) / 100u, 65535u));
        }
    }
    if (nvml_.getFan) {
        unsigned int fan = 0;
        if (nvml_.getFan(nvml_.device0, &fan) == kNvmlSuccess && fan <= 100u) {
            pkt.gpu_fan_pct = static_cast<uint8_t>(fan);
        }
    }
}

std::string SystemMonitor::queryCpuName() {
    std::string name = readRegistryString(
        HKEY_LOCAL_MACHINE,
        L"HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0",
        L"ProcessorNameString");
    if (name.empty()) name = "PC Processor";
    return name;
}

void SystemMonitor::queryCpuTopology(uint16_t& outCores, uint16_t& outThreads) {
    outThreads = static_cast<uint16_t>(std::clamp<DWORD>(GetActiveProcessorCount(ALL_PROCESSOR_GROUPS), 1, 512));
    outCores = outThreads;

    DWORD len = 0;
    GetLogicalProcessorInformationEx(RelationProcessorCore, nullptr, &len);
    if (len > 0 && len < 262144) {
        std::vector<uint8_t> buf(len, 0);
        if (GetLogicalProcessorInformationEx(
                RelationProcessorCore,
                reinterpret_cast<PSYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX>(buf.data()),
                &len)) {
            uint16_t cores = 0;
            DWORD offset = 0;
            while (offset < len) {
                auto* info = reinterpret_cast<const SYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX*>(buf.data() + offset);
                if (info->Size == 0) break;
                if (info->Relationship == RelationProcessorCore) ++cores;
                offset += info->Size;
            }
            if (cores > 0) outCores = cores;
        }
    }
}

std::string SystemMonitor::queryGpuName() {
    initNvml();
    if (nvmlReady_ && nvml_.device0 && nvml_.getName) {
        char buf[96] = {};
        if (nvml_.getName(nvml_.device0, buf, sizeof(buf) - 1) == kNvmlSuccess && buf[0] != '\0') {
            return collapseSpaces(buf);
        }
    }

    // Dynamic DXGI fallback (zero link-time dependency)
    HMODULE dxgiMod = LoadLibraryW(L"dxgi.dll");
    if (dxgiMod) {
        using CreateDxgiFn = HRESULT(WINAPI*)(REFIID, void**);
        auto fn = loadProc<CreateDxgiFn>(dxgiMod, "CreateDXGIFactory1");
        std::string found;
        if (fn) {
            IDXGIFactory1* factory = nullptr;
            if (SUCCEEDED(fn(kIidIdxgifactory1, reinterpret_cast<void**>(&factory))) && factory) {
                IDXGIAdapter1* bestAdapter = nullptr;
                SIZE_T bestVram = 0;
                for (UINT i = 0; i < 8; ++i) {
                    IDXGIAdapter1* adapter = nullptr;
                    if (factory->EnumAdapters1(i, &adapter) != S_OK || !adapter) break;
                    DXGI_ADAPTER_DESC1 desc = {};
                    if (SUCCEEDED(adapter->GetDesc1(&desc))) {
                        const bool isSoftware = (desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) != 0;
                        if (!isSoftware && (!bestAdapter || desc.DedicatedVideoMemory > bestVram)) {
                            if (bestAdapter) bestAdapter->Release();
                            bestAdapter = adapter;
                            bestVram = desc.DedicatedVideoMemory;
                            found = collapseSpaces(wideToUtf8Local(desc.Description));
                            continue;
                        }
                    }
                    adapter->Release();
                }
                if (bestAdapter) bestAdapter->Release();
                factory->Release();
            }
        }
        FreeLibrary(dxgiMod);
        if (!found.empty()) return found;
    }
    return "Graphics Adapter";
}

std::string SystemMonitor::queryRamSpec() {
    MEMORYSTATUSEX mem = {};
    mem.dwLength = sizeof(mem);
    uint64_t totalGb = 0;
    if (GlobalMemoryStatusEx(&mem) && mem.ullTotalPhys > 0) {
        totalGb = static_cast<uint64_t>(std::llround(static_cast<double>(mem.ullTotalPhys) / (1024.0 * 1024.0 * 1024.0)));
    }

    // Best-effort SMBIOS Type 17 (Memory Device) parsing for DDR type & speed MHz
    // 'RSMB' signature encoded without multi-char literal to stay -Werror=multichar clean
    constexpr DWORD kRsmbSignature = 0x52534D42u;
    std::string ddrType;
    uint16_t maxSpeedMhz = 0;
    const UINT sz = GetSystemFirmwareTable(kRsmbSignature, 0, nullptr, 0);
    if (sz > 8 && sz < 262144) {
        std::vector<uint8_t> raw(sz, 0);
        if (GetSystemFirmwareTable(kRsmbSignature, 0, raw.data(), sz) == sz) {
            // RawSMBIOSData header is 8 bytes before SMBIOS table payload
            std::size_t off = 8;
            while (off + 4 <= sz) {
                const uint8_t type = raw[off];
                const uint8_t len  = raw[off + 1];
                if (len < 4 || off + len > sz) break;
                if (type == 17 && len >= 23) {
                    uint16_t sizeField = 0;
                    std::memcpy(&sizeField, raw.data() + off + 12, 2);
                    if (sizeField != 0 && sizeField != 0xFFFF) {
                        const uint8_t memType = raw[off + 18];
                        if (ddrType.empty()) {
                            switch (memType) {
                                case 0x18: ddrType = "DDR3"; break;
                                case 0x1A: ddrType = "DDR4"; break;
                                case 0x1C: ddrType = "LPDDR3"; break;
                                case 0x1E: ddrType = "LPDDR4"; break;
                                case 0x22: ddrType = "DDR5"; break;
                                case 0x23: ddrType = "LPDDR5"; break;
                                default: break;
                            }
                        }
                        uint16_t speed = 0;
                        std::memcpy(&speed, raw.data() + off + 21, 2);
                        // Prefer configured speed (offset 32) when SMBIOS >= 2.7
                        if (len >= 34) {
                            uint16_t cfgSpeed = 0;
                            std::memcpy(&cfgSpeed, raw.data() + off + 32, 2);
                            if (cfgSpeed >= 800 && cfgSpeed <= 16000) speed = cfgSpeed;
                        }
                        if (speed >= 800 && speed <= 16000 && speed > maxSpeedMhz) {
                            maxSpeedMhz = speed;
                        }
                    }
                }
                // Advance past formatted area + double-NUL string terminator
                off += len;
                while (off + 1 < sz && !(raw[off] == 0 && raw[off + 1] == 0)) ++off;
                off += 2;
            }
        }
    }

    std::ostringstream oss;
    if (totalGb > 0) oss << totalGb << " GB";
    else oss << "RAM";
    if (!ddrType.empty()) oss << " " << ddrType;
    else if (totalGb > 0) oss << " RAM";
    if (maxSpeedMhz > 0) oss << " " << maxSpeedMhz;
    return oss.str();
}

std::string SystemMonitor::queryOsName() {
    ULONG major = 10, build = 0;
    if (HMODULE ntdll = GetModuleHandleW(L"ntdll.dll")) {
        using RtlGetVerFn = LONG(WINAPI*)(RtlOsVersionInfoExW*);
        auto fn = loadProc<RtlGetVerFn>(ntdll, "RtlGetVersion");
        if (fn) {
            RtlOsVersionInfoExW vi = {};
            vi.dwOSVersionInfoSize = sizeof(vi);
            if (fn(&vi) == 0) {
                major = vi.dwMajorVersion;
                build = vi.dwBuildNumber;
            }
        }
    }

    std::string edition = readRegistryString(
        HKEY_LOCAL_MACHINE, L"SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion", L"EditionID");
    std::string displayVer = readRegistryString(
        HKEY_LOCAL_MACHINE, L"SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion", L"DisplayVersion");
    if (edition == "Professional") edition = "Pro";
    else if (edition == "Core") edition = "Home";

    std::ostringstream oss;
    if (major == 10 && build >= 22000) oss << "Windows 11";
    else if (major == 10) oss << "Windows 10";
    else oss << "Windows";
    if (!edition.empty()) oss << " " << edition;
    if (!displayVer.empty()) oss << " " << displayVer;
    return oss.str();
}

void SystemMonitor::ensureStaticSpecsCached() {
    if (staticSpecsReady_) return;
    cachedCpuName_ = queryCpuName();
    queryCpuTopology(cachedCpuCores_, cachedCpuThreads_);
    cachedGpuName_ = queryGpuName();
    cachedRamSpec_ = queryRamSpec();
    cachedOsName_  = queryOsName();
    staticSpecsReady_ = true;
}

SystemSpecsPacket SystemMonitor::collectSystemSpecs(uint16_t seqNum, const std::string& activeApp) {
    std::lock_guard<std::mutex> lk(sampleMtx_);
    ensureStaticSpecsCached();

    SystemSpecsPacket pkt = {};
    pkt.packet_type = kPacketTypeSysSpecs;
    pkt.client_id   = 0;
    pkt.seq_num     = seqNum;
    std::strncpy(pkt.cpu_name,   cachedCpuName_.c_str(), sizeof(pkt.cpu_name) - 1);
    std::strncpy(pkt.gpu_name,   cachedGpuName_.c_str(), sizeof(pkt.gpu_name) - 1);
    std::strncpy(pkt.ram_spec,   cachedRamSpec_.c_str(), sizeof(pkt.ram_spec) - 1);
    std::strncpy(pkt.os_name,    cachedOsName_.c_str(),  sizeof(pkt.os_name) - 1);
    if (!activeApp.empty()) {
        std::strncpy(pkt.active_app, activeApp.c_str(), sizeof(pkt.active_app) - 1);
    }
    pkt.cpu_cores   = cachedCpuCores_;
    pkt.cpu_threads = cachedCpuThreads_;
    return pkt;
}

SystemTelemetryPacket SystemMonitor::collectSampleNow(uint16_t seqNum, uint32_t timestampMs) {
    std::lock_guard<std::mutex> lk(sampleMtx_);

    SystemTelemetryPacket pkt = {};
    pkt.packet_type      = kPacketTypeSysTelemetry;
    pkt.client_id        = 0;
    pkt.seq_num          = seqNum;
    pkt.cpu_temp_c       = kTelemetryTempUnavailable;
    pkt.gpu_temp_c       = kTelemetryTempUnavailable;
    pkt.fps_x10          = kTelemetryFpsUnavailable;
    pkt.frametime_ms_x10 = kTelemetryFpsUnavailable;
    pkt.cpu_power_watts  = kTelemetryByteUnavailable;
    pkt.gpu_fan_pct      = kTelemetryByteUnavailable;
    pkt.extra_flags      = 0;
    pkt.flags            = subscribed_.load(std::memory_order_acquire) ? kTelemetryFlagSubscribed : 0u;
    pkt.timestamp_ms     = timestampMs;
    pkt.uptime_sec       = static_cast<uint32_t>(GetTickCount64() / 1000ULL);

    pkt.cpu_usage_pct = sampleCpuUsagePct();
    pkt.cpu_clock_mhz = sampleCpuClockMhz();
    uint8_t cpuT = kTelemetryTempUnavailable;
    if (sampleCpuTempC(cpuT)) {
        pkt.cpu_temp_c = cpuT;
        pkt.flags |= kTelemetryFlagCpuTempOk;
    }

    sampleRamAndDisk(pkt.ram_usage_pct, pkt.ram_used_mb, pkt.ram_total_mb, pkt.disk_usage_pct);
    sampleNetworkRates(monotonicMs(), pkt.net_down_kbps, pkt.net_up_kbps);
    sampleGpuMetrics(pkt);

    const FpsMonitorSample fps = fpsMonitor_.sampleForegroundFps();
    if (fps.valid) {
        pkt.fps_x10          = fps.fpsX10;
        pkt.frametime_ms_x10 = fps.frametimeMsX10;
        pkt.extra_flags      = fps.extraFlags;
    } else {
        pkt.extra_flags      = fps.extraFlags; // Preserves kTelemetryExtraFpsNeedsAdminOrRtss when applicable!
    }

    {
        std::lock_guard<std::mutex> snapLk(snapMtx_);
        latest_ = pkt;
    }
    return pkt;
}

void SystemMonitor::workerLoop() {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_BELOW_NORMAL);

    while (running_.load(std::memory_order_acquire)) {
        {
            std::unique_lock<std::mutex> lk(wakeMtx_);
            wakeCv_.wait(lk, [this]() {
                return !running_.load(std::memory_order_acquire) ||
                       subscribed_.load(std::memory_order_acquire);
            });
        }
        if (!running_.load(std::memory_order_acquire)) break;

        ++sampleSeq_;
        const uint32_t now32 = static_cast<uint32_t>(monotonicMs() & 0xFFFFFFFFULL);
        (void)collectSampleNow(sampleSeq_, now32);

        const auto sleepMs = highRate2Hz_.load(std::memory_order_acquire)
            ? std::chrono::milliseconds(500)
            : std::chrono::milliseconds(1000);

        std::unique_lock<std::mutex> lk(wakeMtx_);
        wakeCv_.wait_for(lk, sleepMs, [this]() {
            return !running_.load(std::memory_order_acquire) ||
                   !subscribed_.load(std::memory_order_acquire);
        });
    }
}

} // namespace apexpad
