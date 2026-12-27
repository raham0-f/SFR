#include "audio_broadcast_engine.h"
#include "diag_log.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <audioclient.h>
#include <audiopolicy.h>
#include <endpointvolume.h>
#include <ksmedia.h>
#include <mmdeviceapi.h>
#include <mmreg.h>
#include <propidl.h>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <unordered_map>

namespace apexpad {

// Named namespace (NEVER anonymous!) so GCC 13 -O2 -fdevirtualize keeps COM vtables intact!
namespace wasapi_proc_abi {

constexpr IID kIidIAudioSessionManager2 = {
    0x77AA99A0, 0x1BD6, 0x484F, {0x8B, 0xC7, 0x2C, 0x65, 0x4C, 0x9A, 0x9B, 0x6F}
};
constexpr IID kIidIAudioSessionControl2 = {
    0xBFB7FF88, 0x7239, 0x4FC9, {0x8F, 0xA2, 0x07, 0xC9, 0x50, 0xBE, 0x9C, 0x6D}
};
constexpr IID kIidISimpleAudioVolume = {
    0x87CE5498, 0x68D6, 0x44E5, {0x92, 0x15, 0x6D, 0xA4, 0x7E, 0xF8, 0x83, 0xD8}
};
constexpr IID kIidIActivateAudioInterfaceCompletionHandler = {
    0x41D949AB, 0x9862, 0x444A, {0x80, 0xF6, 0xC2, 0x61, 0x33, 0x4D, 0xA5, 0xEB}
};
constexpr IID kIidIAgileObject = {
    0x94EA2B94, 0xE9CC, 0x49E0, {0xC0, 0xFF, 0xEE, 0x64, 0xCA, 0x8F, 0x5B, 0x90}
};

#ifndef VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK
inline constexpr wchar_t kVirtualAudioDeviceProcessLoopback[] = L"VAD\\Process_Loopback";
#else
inline constexpr const wchar_t* kVirtualAudioDeviceProcessLoopback = VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK;
#endif

#ifndef AUDIOCLIENT_STREAMFLAGS_AUTOCONVERTPCM
inline constexpr DWORD kStreamFlagAutoConvertPcm = 0x80000000u;
#else
inline constexpr DWORD kStreamFlagAutoConvertPcm = AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM;
#endif

#ifndef AUDIOCLIENT_STREAMFLAGS_SRC_DEFAULT_QUALITY
inline constexpr DWORD kStreamFlagSrcDefaultQuality = 0x08000000u;
#else
inline constexpr DWORD kStreamFlagSrcDefaultQuality = AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
#endif

// MinGW-safe local definitions matching Windows SDK 10.0.20348+ audioclientactivationparams.h
enum LocalActivationType : DWORD {
    kActivationTypeDefault         = 0,
    kActivationTypeProcessLoopback = 1
};

enum LocalProcessLoopbackMode : DWORD {
    kLoopbackModeIncludeTargetProcessTree = 0,
    kLoopbackModeExcludeTargetProcessTree = 1
};

struct LocalProcessLoopbackParams {
    DWORD TargetProcessId;
    DWORD ProcessLoopbackMode;
};

struct LocalAudioClientActivationParams {
    DWORD ActivationType;
    union {
        LocalProcessLoopbackParams ProcessLoopbackParams;
    };
};

// Minimal COM interface declarations (MinGW mmdeviceapi.h may omit IActivateAudioInterfaceAsyncOperation)
struct ILocalActivateAudioInterfaceAsyncOperation : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE GetActivateResult(HRESULT* activateResult, IUnknown** activatedInterface) = 0;
};

struct ILocalActivateAudioInterfaceCompletionHandler : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE ActivateCompleted(ILocalActivateAudioInterfaceAsyncOperation* activateOperation) = 0;
};

using ActivateAudioInterfaceAsyncFn = HRESULT(WINAPI*)(
    LPCWSTR deviceInterfacePath,
    REFIID riid,
    PROPVARIANT* activationParams,
    ILocalActivateAudioInterfaceCompletionHandler* completionHandler,
    ILocalActivateAudioInterfaceAsyncOperation** activationOperation);

class LoopbackCompletionHandler final : public ILocalActivateAudioInterfaceCompletionHandler {
public:
    LoopbackCompletionHandler() : evt_(CreateEventW(nullptr, TRUE, FALSE, nullptr)) {}
    ~LoopbackCompletionHandler() { if (evt_) CloseHandle(evt_); }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown ||
            std::memcmp(&riid, &kIidIActivateAudioInterfaceCompletionHandler, sizeof(IID)) == 0 ||
            std::memcmp(&riid, &kIidIAgileObject, sizeof(IID)) == 0) {
            *ppv = static_cast<ILocalActivateAudioInterfaceCompletionHandler*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override {
        return static_cast<ULONG>(refCount_.fetch_add(1, std::memory_order_relaxed) + 1);
    }

    ULONG STDMETHODCALLTYPE Release() override {
        const ULONG n = static_cast<ULONG>(refCount_.fetch_sub(1, std::memory_order_acq_rel) - 1);
        if (n == 0) delete this;
        return n;
    }

    HRESULT STDMETHODCALLTYPE ActivateCompleted(ILocalActivateAudioInterfaceAsyncOperation* op) override {
        if (op) {
            HRESULT hrAct = E_FAIL;
            IUnknown* unk = nullptr;
            const HRESULT hr = op->GetActivateResult(&hrAct, &unk);
            resultHr_ = SUCCEEDED(hr) ? hrAct : hr;
            activatedUnk_ = unk;
        }
        if (evt_) SetEvent(evt_);
        return S_OK;
    }

    bool waitMs(DWORD ms) const noexcept {
        return evt_ && (WaitForSingleObject(evt_, ms) == WAIT_OBJECT_0);
    }

    HRESULT resultHr() const noexcept { return resultHr_; }
    IUnknown* takeUnknown() noexcept {
        IUnknown* p = activatedUnk_;
        activatedUnk_ = nullptr;
        return p;
    }

private:
    std::atomic<LONG> refCount_{1};
    HANDLE            evt_          = nullptr;
    HRESULT           resultHr_     = E_FAIL;
    IUnknown*         activatedUnk_ = nullptr;
};

ActivateAudioInterfaceAsyncFn resolveActivateAudioInterfaceAsync() noexcept {
    static ActivateAudioInterfaceAsyncFn sFn = []() -> ActivateAudioInterfaceAsyncFn {
        HMODULE mod = LoadLibraryW(L"mmdevapi.dll");
        if (!mod) return nullptr;
        void* sym = reinterpret_cast<void*>(GetProcAddress(mod, "ActivateAudioInterfaceAsync"));
        return reinterpret_cast<ActivateAudioInterfaceAsyncFn>(sym);
    }();
    return sFn;
}

uint32_t queryWindowsBuildNumber() noexcept {
    struct LocalOsVersionInfoW {
        ULONG dwOSVersionInfoSize;
        ULONG dwMajorVersion;
        ULONG dwMinorVersion;
        ULONG dwBuildNumber;
        ULONG dwPlatformId;
        WCHAR szCSDVersion[128];
    };
    using RtlGetVersionFn = LONG(WINAPI*)(LocalOsVersionInfoW*);
    static uint32_t sBuild = []() -> uint32_t {
        HMODULE ntdll = GetModuleHandleW(L"ntdll.dll");
        if (!ntdll) return 0;
        void* sym = reinterpret_cast<void*>(GetProcAddress(ntdll, "RtlGetVersion"));
        auto fn = reinterpret_cast<RtlGetVersionFn>(sym);
        if (!fn) return 0;
        LocalOsVersionInfoW info = {};
        info.dwOSVersionInfoSize = sizeof(info);
        if (fn(&info) == 0) return info.dwBuildNumber;
        return 0;
    }();
    return sBuild;
}

std::string wideToUtf8(const wchar_t* w) {
    if (!w || w[0] == L'\0') return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, nullptr, 0, nullptr, nullptr);
    if (n <= 1) return {};
    std::string out(static_cast<std::size_t>(n - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, -1, out.data(), n, nullptr, nullptr);
    return out;
}

std::string toLowerAscii(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}

std::string friendlyAppNameFromExe(const std::string& exeBaseLower, const std::string& rawBase) {
    if (exeBaseLower == "chrome") return "Google Chrome";
    if (exeBaseLower == "msedge") return "Microsoft Edge";
    if (exeBaseLower == "firefox") return "Firefox";
    if (exeBaseLower == "brave") return "Brave";
    if (exeBaseLower == "opera") return "Opera";
    if (exeBaseLower == "vlc") return "VLC Media Player";
    if (exeBaseLower.find("potplayer") != std::string::npos) return "PotPlayer";
    if (exeBaseLower == "mpc-hc64" || exeBaseLower == "mpc-hc") return "MPC-HC";
    if (exeBaseLower == "spotify") return "Spotify";
    if (exeBaseLower == "discord") return "Discord";
    if (exeBaseLower == "telegram") return "Telegram";
    if (exeBaseLower == "steamwebhelper") return "Steam";
    std::string pretty = rawBase;
    if (!pretty.empty()) {
        pretty[0] = static_cast<char>(std::toupper(static_cast<unsigned char>(pretty[0])));
    }
    return pretty.substr(0, 31);
}

bool queryProcessExeBasename(DWORD pid, std::string& outFriendly, std::string& outLower) {
    HANDLE hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!hProc) return false;
    wchar_t pathBuf[MAX_PATH * 2] = {};
    DWORD pathLen = static_cast<DWORD>(std::size(pathBuf));
    const BOOL ok = QueryFullProcessImageNameW(hProc, 0, pathBuf, &pathLen);
    CloseHandle(hProc);
    if (!ok || pathLen == 0) return false;
    std::wstring wp(pathBuf, pathLen);
    const std::size_t slash = wp.find_last_of(L"\\/");
    std::wstring base = (slash != std::wstring::npos) ? wp.substr(slash + 1) : wp;
    const std::size_t dot = base.find_last_of(L'.');
    if (dot != std::wstring::npos) base = base.substr(0, dot);
    const std::string raw = wideToUtf8(base.c_str());
    if (raw.empty()) return false;
    outLower    = toLowerAscii(raw);
    outFriendly = friendlyAppNameFromExe(outLower, raw);
    return true;
}

bool isProcessStillAlive(DWORD pid) noexcept {
    if (pid == 0) return true;
    HANDLE hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!hProc) return false;
    DWORD exitCode = 0;
    const BOOL ok = GetExitCodeProcess(hProc, &exitCode);
    CloseHandle(hProc);
    return ok && (exitCode == STILL_ACTIVE);
}

} // namespace wasapi_proc_abi

namespace {

// Explicit COM GUIDs to avoid extra MSVC/MinGW uuid linker quirks
constexpr CLSID kClsidMMDeviceEnumerator = {
    0xBCDE0395, 0xE52F, 0x467C, {0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E}
};
constexpr IID kIidIMMDeviceEnumerator = {
    0xA95664D2, 0x9614, 0x4F35, {0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6}
};
constexpr IID kIidIAudioClient = {
    0x1CB9AD4C, 0xDBFA, 0x4C32, {0xB1, 0x78, 0xC2, 0xF5, 0x68, 0xA7, 0x03, 0xB2}
};
constexpr IID kIidIAudioCaptureClient = {
    0xC8ADBD64, 0xE71E, 0x48A0, {0xA4, 0xDE, 0x18, 0x5C, 0x39, 0x5C, 0xD3, 0x17}
};
constexpr IID kIidIAudioRenderClient = {
    0xF294ACFC, 0x3146, 0x4483, {0xA7, 0xBF, 0xAD, 0xDC, 0xA7, 0xC2, 0x60, 0xE2}
};
constexpr IID kIidIAudioEndpointVolume = {
    0x5CDF2C82, 0x841E, 0x4546, {0x97, 0x22, 0x0C, 0xF7, 0x40, 0x78, 0x22, 0x9A}
};

constexpr GUID kSubFormatFloat = {
    0x00000003, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}
};

inline int16_t floatToPcm16(float f) noexcept {
    if (!std::isfinite(f)) return 0;
    const float c = std::clamp(f, -1.0f, 1.0f);
    return static_cast<int16_t>(c * 32767.0f);
}

inline int16_t clamp16(int32_t v) noexcept {
    if (v > 32767) return 32767;
    if (v < -32768) return -32768;
    return static_cast<int16_t>(v);
}

bool isWaveFormatFloat(const WAVEFORMATEX* fmt) noexcept {
    if (!fmt) return false;
    if (fmt->wFormatTag == WAVE_FORMAT_IEEE_FLOAT) return true;
    if (fmt->wFormatTag == WAVE_FORMAT_EXTENSIBLE && fmt->cbSize >= 22) {
        const auto* ext = reinterpret_cast<const WAVEFORMATEXTENSIBLE*>(fmt);
        return std::memcmp(&ext->SubFormat, &kSubFormatFloat, sizeof(GUID)) == 0;
    }
    return false;
}

} // namespace

uint64_t AudioBroadcastEngine::nowMonotonicUs() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(
        duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count());
}

AudioBroadcastEngine::AudioBroadcastEngine() {
    devices_[0].deviceId    = kAudioDeviceIdPc;
    devices_[0].clientId    = 0;
    devices_[0].connected   = true;
    devices_[0].displayName = "This PC (Windows Audio)";
    devices_[0].state       = kAudioStateIdle;
    devices_[0].volumePct   = 100;
    devices_[0].syncOffsetMs = 0;

    for (uint8_t i = 1; i <= 4; ++i) {
        devices_[i].deviceId    = i;
        devices_[i].clientId    = 0;
        devices_[i].connected   = false;
        devices_[i].displayName = "Phone P" + std::to_string(i);
        devices_[i].state       = kAudioStateIdle;
        devices_[i].volumePct   = 100;
        devices_[i].syncOffsetMs = 0;
        slotClientIds_[i - 1].store(0, std::memory_order_relaxed);
    }
}

AudioBroadcastEngine::~AudioBroadcastEngine() {
    stopBroadcast();
}

void AudioBroadcastEngine::setCallbacks(ControlSender ctrlSender,
                                        FrameSender frameSender,
                                        AlertCallback alertCb) {
    std::lock_guard<std::mutex> lock(mtx_);
    ctrlSender_  = std::move(ctrlSender);
    frameSender_ = std::move(frameSender);
    alertCb_     = std::move(alertCb);
}

void AudioBroadcastEngine::setProcessPacketSender(ProcessSender procSender) {
    std::lock_guard<std::mutex> lock(mtx_);
    procSender_ = std::move(procSender);
}

bool AudioBroadcastEngine::isProcessLoopbackSupported() noexcept {
    return (wasapi_proc_abi::queryWindowsBuildNumber() >= 20348u) &&
           (wasapi_proc_abi::resolveActivateAudioInterfaceAsync() != nullptr);
}

std::vector<AudioAppSessionInfo> AudioBroadcastEngine::deduplicateAudioSessions(
    const std::vector<AudioAppSessionInfo>& raw) {
    std::vector<AudioAppSessionInfo> out;
    out.reserve(kMaxAudioProcessEntries);

    // Entry 0 is ALWAYS "All System Audio" (PID 0)
    AudioAppSessionInfo allSys;
    allSys.pid      = 0;
    allSys.appName  = "All System Audio";
    allSys.exeLower = "";
    allSys.active   = true;
    out.push_back(allSys);

    std::unordered_map<std::string, std::size_t> seenByKey;
    for (const auto& item : raw) {
        if (item.pid == 0 || item.appName.empty()) continue;
        const std::string key = !item.exeLower.empty()
            ? item.exeLower
            : wasapi_proc_abi::toLowerAscii(item.appName);
        if (key == "idle" || key == "system" || key == "audiodg") continue;

        auto it = seenByKey.find(key);
        if (it != seenByKey.end()) {
            // Prefer an actively playing PID over an inactive sibling process (e.g. Chrome tabs)
            auto& existing = out[it->second];
            if (!existing.active && item.active) {
                existing.pid    = item.pid;
                existing.active = true;
                existing.muted  = item.muted;
            }
            continue;
        }
        if (out.size() >= kMaxAudioProcessEntries) break;
        seenByKey.emplace(key, out.size());
        AudioAppSessionInfo copy = item;
        if (copy.appName.size() > 31) copy.appName.resize(31);
        out.push_back(std::move(copy));
    }
    return out;
}

std::vector<AudioAppSessionInfo> AudioBroadcastEngine::enumerateActiveAudioApps() const {
    std::vector<AudioAppSessionInfo> raw;
    if (dryRun_.load(std::memory_order_acquire)) {
        return deduplicateAudioSessions(raw);
    }

    const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    const bool didInit = (coHr == S_OK || coHr == S_FALSE);

    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* device = nullptr;
    IAudioSessionManager2* mgr = nullptr;
    IAudioSessionEnumerator* sessEnum = nullptr;

    if (SUCCEEDED(CoCreateInstance(kClsidMMDeviceEnumerator, nullptr, CLSCTX_ALL,
                                   kIidIMMDeviceEnumerator, reinterpret_cast<void**>(&enumerator))) && enumerator) {
        if (SUCCEEDED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device)) && device) {
            if (SUCCEEDED(device->Activate(wasapi_proc_abi::kIidIAudioSessionManager2, CLSCTX_ALL, nullptr,
                                           reinterpret_cast<void**>(&mgr))) && mgr) {
                if (SUCCEEDED(mgr->GetSessionEnumerator(&sessEnum)) && sessEnum) {
                    int count = 0;
                    if (SUCCEEDED(sessEnum->GetCount(&count)) && count > 0) {
                        const DWORD selfPid = GetCurrentProcessId();
                        for (int i = 0; i < count; ++i) {
                            IAudioSessionControl* ctrl = nullptr;
                            if (FAILED(sessEnum->GetSession(i, &ctrl)) || !ctrl) continue;

                            AudioSessionState st = AudioSessionStateExpired;
                            (void)ctrl->GetState(&st);
                            if (st != AudioSessionStateExpired) {
                                IAudioSessionControl2* ctrl2 = nullptr;
                                if (SUCCEEDED(ctrl->QueryInterface(wasapi_proc_abi::kIidIAudioSessionControl2,
                                                                   reinterpret_cast<void**>(&ctrl2))) && ctrl2) {
                                    const bool isSys = (ctrl2->IsSystemSoundsSession() == S_OK);
                                    DWORD pid = 0;
                                    if (!isSys && SUCCEEDED(ctrl2->GetProcessId(&pid)) && pid != 0 && pid != selfPid) {
                                        AudioAppSessionInfo info;
                                        info.pid    = static_cast<uint32_t>(pid);
                                        info.active = (st == AudioSessionStateActive);

                                        ISimpleAudioVolume* sVol = nullptr;
                                        if (SUCCEEDED(ctrl->QueryInterface(wasapi_proc_abi::kIidISimpleAudioVolume,
                                                                           reinterpret_cast<void**>(&sVol))) && sVol) {
                                            BOOL m = FALSE;
                                            if (SUCCEEDED(sVol->GetMute(&m))) info.muted = (m != FALSE);
                                            sVol->Release();
                                        }

                                        if (!wasapi_proc_abi::queryProcessExeBasename(pid, info.appName, info.exeLower)) {
                                            LPWSTR disp = nullptr;
                                            if (SUCCEEDED(ctrl->GetDisplayName(&disp)) && disp) {
                                                info.appName = wasapi_proc_abi::wideToUtf8(disp);
                                                CoTaskMemFree(disp);
                                            }
                                            if (info.appName.empty()) {
                                                info.appName = "App PID " + std::to_string(pid);
                                            }
                                            info.exeLower = wasapi_proc_abi::toLowerAscii(info.appName);
                                        }
                                        raw.push_back(std::move(info));
                                    }
                                    ctrl2->Release();
                                }
                            }
                            ctrl->Release();
                        }
                    }
                    sessEnum->Release();
                }
                mgr->Release();
            }
            device->Release();
        }
        enumerator->Release();
    }
    if (didInit) CoUninitialize();

    return deduplicateAudioSessions(raw);
}

AudioProcessControlPacket AudioBroadcastEngine::buildAudioProcessSnapshotPacket(
    uint8_t command, uint8_t extraFlags) const {
    const auto apps = enumerateActiveAudioApps();
    AudioProcessControlPacket pkt = {};
    pkt.packet_type = kPacketTypeAudioProcess;
    pkt.sender_id   = kAudioDeviceIdPc;
    pkt.command     = command;
    pkt.timestamp_ms = static_cast<uint32_t>(nowMonotonicUs() / 1000ULL);

    uint32_t selPid = 0;
    bool fb = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        pkt.seq_num = ++procSeq_;
        selPid = targetCapturePid_;
        fb     = processFallbackActive_;
    }

    pkt.selected_pid = selPid;
    pkt.target_pid   = selPid;
    pkt.flags        = static_cast<uint8_t>(
        extraFlags |
        (isProcessLoopbackSupported() ? static_cast<uint8_t>(kAudioProcFlagLoopbackSupported) : static_cast<uint8_t>(0)) |
        (fb ? static_cast<uint8_t>(kAudioProcFlagActiveFallback) : static_cast<uint8_t>(0)));

    const std::size_t n = std::min<std::size_t>(apps.size(), kMaxAudioProcessEntries);
    pkt.entry_count = static_cast<uint8_t>(n);
    for (std::size_t i = 0; i < n; ++i) {
        auto& dst = pkt.entries[i];
        dst.pid = apps[i].pid;
        uint8_t ef = 0;
        if (apps[i].active) ef |= kAudioProcEntryActive;
        if (apps[i].muted)  ef |= kAudioProcEntryMuted;
        if (apps[i].pid == selPid) ef |= kAudioProcEntrySelected;
        dst.flags = ef;
        const std::size_t cn = std::min<std::size_t>(apps[i].appName.size(), sizeof(dst.app_name) - 1);
        if (cn > 0) std::memcpy(dst.app_name, apps[i].appName.data(), cn);
        dst.app_name[cn] = '\0';
    }
    return pkt;
}

bool AudioBroadcastEngine::selectCaptureProcess(uint32_t targetPid, const std::string& friendlyNameHint) {
    std::string resolvedName = "All System Audio";
    std::string resolvedExeLower;
    if (targetPid != 0) {
        if (!dryRun_.load(std::memory_order_acquire)) {
            if (!wasapi_proc_abi::queryProcessExeBasename(targetPid, resolvedName, resolvedExeLower)) {
                resolvedName = friendlyNameHint.empty() ? ("App PID " + std::to_string(targetPid)) : friendlyNameHint;
                resolvedExeLower = wasapi_proc_abi::toLowerAscii(resolvedName);
            }
        } else {
            resolvedName = friendlyNameHint.empty() ? ("App PID " + std::to_string(targetPid)) : friendlyNameHint;
            resolvedExeLower = wasapi_proc_abi::toLowerAscii(resolvedName);
        }
    }

    bool needMuteReapply = false;
    bool muteVal = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        if (targetCapturePid_ == targetPid && !processFallbackActive_) {
            return true;
        }
        // Restore any previously muted app/endpoint before switching capture target!
        restoreAnyAppliedMutes();
        targetCapturePid_      = targetPid;
        targetCaptureAppName_  = resolvedName;
        targetCaptureExeLower_ = resolvedExeLower;
        processFallbackActive_ = false;
        if (broadcastActive_ && referenceSourceId_ == kAudioDeviceIdPc && muteLocalSource_) {
            needMuteReapply = true;
            muteVal = true;
        }
    }

    if (needMuteReapply) {
        applyWindowsLocalMute(muteVal);
    }
    restartCaptureIfRunning();
    DiagLog::instance().info("Audio", "Selected capture source: " + resolvedName + " (PID=" + std::to_string(targetPid) + ")");
    broadcastAudioAppsSnapshotToAll(kAudioProcCmdAppsSnapshot, 0);
    return true;
}

void AudioBroadcastEngine::broadcastAudioAppsSnapshotToAll(uint8_t command, uint8_t extraFlags) {
    const AudioProcessControlPacket pkt = buildAudioProcessSnapshotPacket(command, extraFlags);
    ProcessSender sender;
    std::array<uint8_t, 4> cids = {};
    std::size_t n = 0;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        sender = procSender_;
        for (int i = 1; i <= 4; ++i) {
            if (devices_[i].connected && devices_[i].clientId != 0) {
                cids[n++] = devices_[i].clientId;
            }
        }
    }
    if (!sender) return;
    for (std::size_t i = 0; i < n; ++i) {
        sender(cids[i], pkt);
    }
}

void AudioBroadcastEngine::handleProcessControlPacket(uint8_t clientId,
                                                      uint8_t /*senderSlotId*/,
                                                      bool senderIsAuthority,
                                                      const AudioProcessControlPacket& pkt) {
    if (pkt.packet_type != kPacketTypeAudioProcess) return;
    if (pkt.command == kAudioProcCmdListApps) {
        const auto snap = buildAudioProcessSnapshotPacket(kAudioProcCmdAppsSnapshot, 0);
        ProcessSender sender;
        {
            std::lock_guard<std::mutex> lock(mtx_);
            sender = procSender_;
        }
        if (sender) sender(clientId, snap);
        return;
    }

    if (pkt.command == kAudioProcCmdSelectApp) {
        if (!senderIsAuthority) {
            const auto rej = buildAudioProcessSnapshotPacket(kAudioProcCmdAppsSnapshot, kAudioProcFlagRejectedNotAuth);
            ProcessSender sender;
            {
                std::lock_guard<std::mutex> lock(mtx_);
                sender = procSender_;
            }
            if (sender) sender(clientId, rej);
            return;
        }
        selectCaptureProcess(pkt.target_pid);
    }
}

void AudioBroadcastEngine::restartCaptureIfRunning() {
    bool shouldRestart = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        shouldRestart = broadcastActive_ && (referenceSourceId_ == kAudioDeviceIdPc) &&
                        !dryRun_.load(std::memory_order_acquire);
    }
    if (!shouldRestart) return;
    captureRestartGen_.fetch_add(1, std::memory_order_acq_rel);
    stopCaptureThread();
    std::lock_guard<std::mutex> lock(mtx_);
    if (broadcastActive_ && referenceSourceId_ == kAudioDeviceIdPc) {
        startCaptureThreadLocked();
    }
}

void AudioBroadcastEngine::recomputeFanoutMaskLocked() {
    uint8_t mask = 0;
    for (int i = 1; i <= 4; ++i) {
        const auto& d = devices_[i];
        slotClientIds_[i - 1].store(d.connected ? d.clientId : 0, std::memory_order_release);
        if (broadcastActive_ && d.connected && d.clientId != 0 &&
            d.state == kAudioStateAccepted && referenceSourceId_ != d.deviceId) {
            mask |= static_cast<uint8_t>(1u << (i - 1));
        }
    }
    acceptedSlotMask_.store(mask, std::memory_order_release);
}

int AudioBroadcastEngine::findSlotIndexByClientIdLocked(uint8_t clientId) const noexcept {
    if (clientId == 0) return -1;
    for (int i = 1; i <= 4; ++i) {
        if (devices_[i].connected && devices_[i].clientId == clientId) {
            return i;
        }
    }
    return -1;
}

void AudioBroadcastEngine::sendControlLocked(uint8_t clientId,
                                             uint8_t command,
                                             uint8_t targetDevId,
                                             uint8_t volPct,
                                             uint8_t vuPct,
                                             int16_t syncMs,
                                             uint8_t flags,
                                             AudioParticipantState st,
                                             const std::string& label) {
    if (!ctrlSender_ || clientId == 0) return;
    AudioControlPacket pkt = {};
    pkt.packet_type       = kPacketTypeAudioControl;
    pkt.sender_id         = kAudioDeviceIdPc;
    pkt.seq_num           = ++ctrlSeq_;
    pkt.command           = command;
    pkt.target_device_id  = targetDevId;
    pkt.volume_pct        = std::min<uint8_t>(volPct, 100);
    pkt.vu_level_pct      = std::min<uint8_t>(vuPct, 100);
    pkt.sync_offset_ms    = std::clamp<int16_t>(syncMs, kAudioMinSyncOffsetMs, kAudioMaxSyncOffsetMs);
    pkt.sample_rate_hz    = kAudioDefaultSampleRateHz;
    pkt.flags             = flags;
    pkt.participant_state = static_cast<uint8_t>(st);
    const std::size_t n   = std::min<std::size_t>(label.size(), sizeof(pkt.label) - 1);
    if (n > 0) std::memcpy(pkt.label, label.data(), n);
    pkt.label[n] = '\0';
    ctrlSender_(clientId, pkt);
}

void AudioBroadcastEngine::emitParticipantLeftLocked(uint8_t departedDeviceId,
                                                     uint8_t departedClientId,
                                                     const std::string& departedName,
                                                     bool wasActiveSource) {
    // 1. Trigger local glitch-free leave chime if PC itself is listening or hosting active broadcast
    if (devices_[0].state == kAudioStateAccepted ||
        devices_[0].state == kAudioStateSourceActive ||
        renderRunning_.load(std::memory_order_acquire)) {
        chimeMixer_.triggerLeaveChime();
    }

    // 2. Notify ALL remaining ACCEPTED phones so each mixes the non-blocking 180ms chime
    //    and shows a subtle Top-Right Alert Pill!
    const uint8_t notifyFlags = static_cast<uint8_t>(
        (ultraLowLatency20ms_ ? static_cast<uint8_t>(kAudioFlagUltraLowLatencyHp) : static_cast<uint8_t>(kAudioFlagBufferBalanced40ms)) |
        (wasActiveSource ? static_cast<uint8_t>(kAudioFlagMuteLocalSource) : 0u));
    for (int i = 1; i <= 4; ++i) {
        const auto& d = devices_[i];
        if (!d.connected || d.clientId == 0 || d.clientId == departedClientId) continue;
        if (d.state == kAudioStateAccepted) {
            AudioControlPacket pkt = {};
            pkt.packet_type       = kPacketTypeAudioControl;
            pkt.sender_id         = departedDeviceId;
            pkt.seq_num           = ++ctrlSeq_;
            pkt.command           = kAudioCmdParticipantLeftNotify;
            pkt.target_device_id  = d.deviceId;
            pkt.sample_rate_hz    = kAudioDefaultSampleRateHz;
            pkt.flags             = notifyFlags;
            pkt.participant_state = static_cast<uint8_t>(wasActiveSource ? kAudioStateSourceActive : kAudioStateAccepted);
            const std::size_t n   = std::min<std::size_t>(departedName.size(), sizeof(pkt.label) - 1);
            if (n > 0) std::memcpy(pkt.label, departedName.data(), n);
            pkt.label[n] = '\0';
            if (ctrlSender_) ctrlSender_(d.clientId, pkt);
        }
    }

    if (alertCb_) {
        const std::string msg = wasActiveSource
            ? (departedName + " stopped sharing audio")
            : (departedName + " left audio");
        alertCb_("audio_left_" + std::to_string(departedDeviceId), 0, msg);
    }
}

void AudioBroadcastEngine::syncConnectedSlot(uint8_t slotNumber,
                                             uint8_t clientId,
                                             const std::string& displayName,
                                             bool occupied) {
    if (slotNumber < 1 || slotNumber > 4) return;
    std::lock_guard<std::mutex> lock(mtx_);
    auto& d = devices_[slotNumber];
    if (!occupied) {
        if (d.connected) {
            const AudioParticipantState prev = d.state;
            const uint8_t prevCid = d.clientId;
            const std::string prevName = d.displayName;
            d.connected = false;
            d.clientId  = 0;
            d.state     = kAudioStateIdle;
            d.vuLevelPct = 0;
            d.drmSilent  = false;
            recomputeFanoutMaskLocked();
            if (prev == kAudioStateAccepted || prev == kAudioStateSourceActive) {
                if (prev == kAudioStateSourceActive && referenceSourceId_ == slotNumber) {
                    referenceSourceId_ = kAudioDeviceIdPc;
                    broadcastActive_   = false;
                    recomputeFanoutMaskLocked();
                }
                emitParticipantLeftLocked(slotNumber, prevCid, prevName, prev == kAudioStateSourceActive);
            }
        }
        return;
    }

    const bool newlyJoined = (!d.connected || d.clientId != clientId);
    d.connected = true;
    d.clientId  = clientId;
    if (!displayName.empty()) {
        d.displayName = displayName;
    } else if (d.displayName.empty()) {
        d.displayName = "Phone P" + std::to_string(slotNumber);
    }
    if (newlyJoined) {
        d.state     = kAudioStateIdle;
        d.drmSilent = false;
        d.vuLevelPct = 0;
    }
    recomputeFanoutMaskLocked();
}

void AudioBroadcastEngine::onClientDisconnected(uint8_t clientId) {
    std::lock_guard<std::mutex> lock(mtx_);
    const int idx = findSlotIndexByClientIdLocked(clientId);
    if (idx < 1) return;
    auto& d = devices_[idx];
    const AudioParticipantState prev = d.state;
    const std::string prevName = d.displayName;
    d.connected  = false;
    d.clientId   = 0;
    d.state      = kAudioStateIdle;
    d.vuLevelPct = 0;
    d.drmSilent  = false;
    if (prev == kAudioStateSourceActive && referenceSourceId_ == static_cast<uint8_t>(idx)) {
        broadcastActive_ = false;
    }
    recomputeFanoutMaskLocked();
    if (prev == kAudioStateAccepted || prev == kAudioStateSourceActive) {
        emitParticipantLeftLocked(static_cast<uint8_t>(idx), clientId, prevName, prev == kAudioStateSourceActive);
    }
}

void AudioBroadcastEngine::startBroadcast() {
    bool shouldStartCapture = false;
    bool shouldStartRender  = false;
    bool applyMute          = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        broadcastActive_   = true;
        drmSilentDetected_ = false;

        const uint8_t presetFlags = kAudioFlagEnabled | kAudioFlagStereo |
            (ultraLowLatency20ms_ ? kAudioFlagUltraLowLatencyHp : kAudioFlagBufferBalanced40ms);

        if (referenceSourceId_ == kAudioDeviceIdPc) {
            devices_[0].state = kAudioStateSourceActive;
            shouldStartCapture = true;
            applyMute = muteLocalSource_;

            // Invite all connected phones that haven't explicitly declined (opt-in required!)
            for (int i = 1; i <= 4; ++i) {
                auto& d = devices_[i];
                if (!d.connected || d.clientId == 0) continue;
                if (d.state == kAudioStateIdle || d.state == kAudioStateInvited) {
                    d.state = kAudioStateInvited;
                    sendControlLocked(d.clientId, kAudioCmdInviteReceiver, d.deviceId,
                                      d.volumePct, 0, d.syncOffsetMs, presetFlags,
                                      d.state, devices_[0].displayName);
                }
            }
        } else if (referenceSourceId_ >= 1 && referenceSourceId_ <= 4) {
            auto& src = devices_[referenceSourceId_];
            if (!src.connected || src.clientId == 0) {
                // Fallback to PC if selected phone disconnected
                referenceSourceId_ = kAudioDeviceIdPc;
                devices_[0].state  = kAudioStateSourceActive;
                shouldStartCapture = true;
            } else {
                // Require explicit opt-in consent from the chosen source phone!
                if (src.state != kAudioStateSourceActive) {
                    src.state = kAudioStateSourcePending;
                    sendControlLocked(src.clientId, kAudioCmdRequestSource, src.deviceId,
                                      100, 0, 0, presetFlags, src.state, devices_[0].displayName);
                }
                if (devices_[0].state == kAudioStateIdle || devices_[0].state == kAudioStateAccepted) {
                    devices_[0].state = kAudioStateAccepted;
                    shouldStartRender = true;
                }
            }
        }
        recomputeFanoutMaskLocked();
    }

    if (shouldStartCapture) {
        stopRenderThread();
        if (applyMute) applyWindowsLocalMute(true);
        std::lock_guard<std::mutex> lock(mtx_);
        startCaptureThreadLocked();
    } else if (shouldStartRender) {
        stopCaptureThread();
        std::lock_guard<std::mutex> lock(mtx_);
        startRenderThreadLocked();
    }
}

void AudioBroadcastEngine::stopBroadcast() {
    {
        std::lock_guard<std::mutex> lock(mtx_);
        const bool wasActive = broadcastActive_;
        broadcastActive_   = false;
        drmSilentDetected_ = false;
        sourceVuPct_       = 0;
        devices_[0].state  = kAudioStateIdle;
        devices_[0].vuLevelPct = 0;

        for (int i = 1; i <= 4; ++i) {
            auto& d = devices_[i];
            if (wasActive && d.connected && d.clientId != 0 && d.state != kAudioStateIdle) {
                sendControlLocked(d.clientId, kAudioCmdStopBroadcast, d.deviceId,
                                  d.volumePct, 0, d.syncOffsetMs, 0, kAudioStateIdle, "SFR");
            }
            d.state      = kAudioStateIdle;
            d.vuLevelPct = 0;
            d.drmSilent  = false;
        }
        recomputeFanoutMaskLocked();
    }
    stopCaptureThread();
    stopRenderThread();
    restoreAnyAppliedMutes();
}

void AudioBroadcastEngine::selectReferenceSource(uint8_t deviceId) {
    if (deviceId > 4) return;
    bool needRestartCapture = false;
    bool needStopCapture    = false;
    bool needStartRender    = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        if (deviceId >= 1 && !devices_[deviceId].connected) return;
        const uint8_t prevSrc = referenceSourceId_;
        if (prevSrc == deviceId && broadcastActive_) return;

        // If a previous phone was active source, politely stop its capture first
        if (prevSrc >= 1 && prevSrc <= 4 && devices_[prevSrc].connected &&
            (devices_[prevSrc].state == kAudioStateSourceActive ||
             devices_[prevSrc].state == kAudioStateSourcePending)) {
            devices_[prevSrc].state = kAudioStateIdle;
            sendControlLocked(devices_[prevSrc].clientId, kAudioCmdStopBroadcast, prevSrc,
                              100, 0, 0, 0, kAudioStateIdle, "SFR");
        }

        referenceSourceId_ = deviceId;
        drmSilentDetected_ = false;
        sourceVuPct_       = 0;

        if (broadcastActive_) {
            const uint8_t presetFlags = kAudioFlagEnabled | kAudioFlagStereo |
                (ultraLowLatency20ms_ ? kAudioFlagUltraLowLatencyHp : kAudioFlagBufferBalanced40ms);
            if (deviceId == kAudioDeviceIdPc) {
                devices_[0].state  = kAudioStateSourceActive;
                needRestartCapture = true;
                for (int i = 1; i <= 4; ++i) {
                    auto& d = devices_[i];
                    if (d.connected && d.clientId != 0 && d.state == kAudioStateIdle) {
                        d.state = kAudioStateInvited;
                        sendControlLocked(d.clientId, kAudioCmdInviteReceiver, d.deviceId,
                                          d.volumePct, 0, d.syncOffsetMs, presetFlags,
                                          d.state, devices_[0].displayName);
                    }
                }
            } else {
                needStopCapture = true;
                auto& src = devices_[deviceId];
                src.state = kAudioStateSourcePending;
                sendControlLocked(src.clientId, kAudioCmdRequestSource, src.deviceId,
                                  100, 0, 0, presetFlags, src.state, devices_[0].displayName);
                if (devices_[0].state != kAudioStateDeclined) {
                    devices_[0].state = kAudioStateAccepted;
                    needStartRender = true;
                }
            }
        }
        recomputeFanoutMaskLocked();
    }

    if (needStopCapture) {
        stopCaptureThread();
        if (appliedLocalMute_) applyWindowsLocalMute(false);
    }
    if (needRestartCapture) {
        stopRenderThread();
        std::lock_guard<std::mutex> lock(mtx_);
        startCaptureThreadLocked();
    } else if (needStartRender) {
        std::lock_guard<std::mutex> lock(mtx_);
        startRenderThreadLocked();
    }
}

void AudioBroadcastEngine::inviteDevice(uint8_t deviceId) {
    if (deviceId > 4) return;
    bool startRenderNow = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        if (deviceId == kAudioDeviceIdPc) {
            if (referenceSourceId_ != kAudioDeviceIdPc) {
                devices_[0].state = kAudioStateAccepted;
                if (broadcastActive_) startRenderNow = true;
            }
            return;
        }
        auto& d = devices_[deviceId];
        if (!d.connected || d.clientId == 0 || referenceSourceId_ == deviceId) return;
        d.state = kAudioStateInvited;
        const uint8_t presetFlags = static_cast<uint8_t>(
            (broadcastActive_ ? static_cast<uint8_t>(kAudioFlagEnabled) : 0u) |
            static_cast<uint8_t>(kAudioFlagStereo) |
            (ultraLowLatency20ms_ ? static_cast<uint8_t>(kAudioFlagUltraLowLatencyHp) : static_cast<uint8_t>(kAudioFlagBufferBalanced40ms)));
        const std::string& srcName = devices_[referenceSourceId_].displayName;
        sendControlLocked(d.clientId, kAudioCmdInviteReceiver, d.deviceId,
                          d.volumePct, 0, d.syncOffsetMs, presetFlags, d.state, srcName);
        recomputeFanoutMaskLocked();
    }
    if (startRenderNow) {
        std::lock_guard<std::mutex> lock(mtx_);
        startRenderThreadLocked();
    }
}

void AudioBroadcastEngine::stopDevice(uint8_t deviceId) {
    if (deviceId > 4) return;
    bool stopRenderNow = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        if (deviceId == kAudioDeviceIdPc) {
            if (referenceSourceId_ != kAudioDeviceIdPc) {
                devices_[0].state = kAudioStateDeclined;
                stopRenderNow = true;
            }
            return;
        }
        auto& d = devices_[deviceId];
        if (!d.connected || d.clientId == 0) return;
        const AudioParticipantState prev = d.state;
        d.state      = kAudioStateIdle;
        d.vuLevelPct = 0;
        recomputeFanoutMaskLocked(); // Atomic removal BEFORE notifying -> 0ms stall!
        sendControlLocked(d.clientId, kAudioCmdStopBroadcast, d.deviceId,
                          d.volumePct, 0, d.syncOffsetMs, 0, kAudioStateIdle, "SFR");
        if (prev == kAudioStateAccepted || prev == kAudioStateSourceActive) {
            emitParticipantLeftLocked(d.deviceId, d.clientId, d.displayName, prev == kAudioStateSourceActive);
        }
    }
    if (stopRenderNow) stopRenderThread();
}

void AudioBroadcastEngine::setDeviceVolume(uint8_t deviceId, uint8_t volumePct) {
    if (deviceId > 4) return;
    const uint8_t clamped = std::min<uint8_t>(volumePct, 100);
    std::lock_guard<std::mutex> lock(mtx_);
    auto& d = devices_[deviceId];
    d.volumePct = clamped;
    if (deviceId == kAudioDeviceIdPc) {
        pcVolumePct_.store(clamped, std::memory_order_release);
        return;
    }
    if (d.connected && d.clientId != 0) {
        const uint8_t flags = static_cast<uint8_t>(
            (broadcastActive_ ? static_cast<uint8_t>(kAudioFlagEnabled) : 0u) |
            (ultraLowLatency20ms_ ? static_cast<uint8_t>(kAudioFlagUltraLowLatencyHp) : static_cast<uint8_t>(kAudioFlagBufferBalanced40ms)));
        sendControlLocked(d.clientId, kAudioCmdSetReceiverConfig, d.deviceId,
                          d.volumePct, d.vuLevelPct, d.syncOffsetMs, flags, d.state, d.displayName);
    }
}

void AudioBroadcastEngine::setDeviceSyncOffsetMs(uint8_t deviceId, int16_t offsetMs) {
    if (deviceId > 4) return;
    const int16_t clamped = std::clamp<int16_t>(offsetMs, kAudioMinSyncOffsetMs, kAudioMaxSyncOffsetMs);
    std::lock_guard<std::mutex> lock(mtx_);
    auto& d = devices_[deviceId];
    d.syncOffsetMs = clamped;
    if (deviceId == kAudioDeviceIdPc) {
        pcSyncOffsetMs_.store(clamped, std::memory_order_release);
        return;
    }
    if (d.connected && d.clientId != 0) {
        const uint8_t flags = static_cast<uint8_t>(
            (broadcastActive_ ? static_cast<uint8_t>(kAudioFlagEnabled) : 0u) |
            (ultraLowLatency20ms_ ? static_cast<uint8_t>(kAudioFlagUltraLowLatencyHp) : static_cast<uint8_t>(kAudioFlagBufferBalanced40ms)));
        sendControlLocked(d.clientId, kAudioCmdSetReceiverConfig, d.deviceId,
                          d.volumePct, d.vuLevelPct, d.syncOffsetMs, flags, d.state, d.displayName);
    }
}

void AudioBroadcastEngine::setUltraLowLatencyPreset(bool ultraLow20ms) {
    std::lock_guard<std::mutex> lock(mtx_);
    ultraLowLatency20ms_ = ultraLow20ms;
    const uint16_t bufMs = ultraLow20ms ? 20 : 40;
    pcTargetBufMs_.store(bufMs, std::memory_order_release);
    const uint8_t flags = static_cast<uint8_t>(
        (broadcastActive_ ? static_cast<uint8_t>(kAudioFlagEnabled) : 0u) |
        (ultraLow20ms ? static_cast<uint8_t>(kAudioFlagUltraLowLatencyHp) : static_cast<uint8_t>(kAudioFlagBufferBalanced40ms)));
    for (int i = 0; i <= 4; ++i) {
        devices_[i].estDelayMs = bufMs;
        if (i >= 1 && devices_[i].connected && devices_[i].clientId != 0 &&
            devices_[i].state == kAudioStateAccepted) {
            sendControlLocked(devices_[i].clientId, kAudioCmdSetReceiverConfig, devices_[i].deviceId,
                              devices_[i].volumePct, devices_[i].vuLevelPct, devices_[i].syncOffsetMs,
                              flags, devices_[i].state, devices_[i].displayName);
        }
    }
}

void AudioBroadcastEngine::setMuteLocalSource(bool mute) {
    bool applyNow = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        muteLocalSource_ = mute;
        applyNow = (broadcastActive_ && referenceSourceId_ == kAudioDeviceIdPc);
    }
    if (applyNow || !mute) {
        applyWindowsLocalMute(applyNow && mute);
    }
}

void AudioBroadcastEngine::handleControlPacket(uint8_t clientId, const AudioControlPacket& pkt) {
    bool startRenderAfter = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        const int idx = findSlotIndexByClientIdLocked(clientId);
        if (idx < 1) return;
        auto& d = devices_[idx];

        // Update phone display name if provided
        if (pkt.label[0] != '\0') {
            char safe[33] = {};
            std::memcpy(safe, pkt.label, 32);
            safe[32] = '\0';
            if (safe[0] != '\0') d.displayName = safe;
        }

        switch (pkt.command) {
            case kAudioCmdAcceptReceiver: {
                if (referenceSourceId_ == d.deviceId) break;
                d.state        = kAudioStateAccepted;
                d.volumePct    = std::min<uint8_t>(pkt.volume_pct, 100);
                d.syncOffsetMs = std::clamp<int16_t>(pkt.sync_offset_ms, kAudioMinSyncOffsetMs, kAudioMaxSyncOffsetMs);
                recomputeFanoutMaskLocked();
                // Send back authoritative config & active source label
                const uint8_t flags = static_cast<uint8_t>(
                    (broadcastActive_ ? static_cast<uint8_t>(kAudioFlagEnabled) : 0u) |
                    static_cast<uint8_t>(kAudioFlagStereo) |
                    (ultraLowLatency20ms_ ? static_cast<uint8_t>(kAudioFlagUltraLowLatencyHp) : static_cast<uint8_t>(kAudioFlagBufferBalanced40ms)));
                sendControlLocked(d.clientId, kAudioCmdSetReceiverConfig, d.deviceId,
                                  d.volumePct, sourceVuPct_, d.syncOffsetMs, flags, d.state,
                                  devices_[referenceSourceId_].displayName);
                break;
            }
            case kAudioCmdDeclineReceiver: {
                const AudioParticipantState prev = d.state;
                d.state      = kAudioStateDeclined;
                d.vuLevelPct = 0;
                recomputeFanoutMaskLocked(); // Atomic removal! Remaining accepted clients unaffected!
                // CRITICAL ADDENDUM RULE: ONLY emit PARTICIPANT_LEFT_NOTIFY when an ACTIVE (ACCEPTED)
                // participant actually leaves — NEVER when an INVITED user declines without joining!
                if (prev == kAudioStateAccepted) {
                    emitParticipantLeftLocked(d.deviceId, d.clientId, d.displayName, false);
                }
                break;
            }
            case kAudioCmdAcceptSource: {
                if (referenceSourceId_ == d.deviceId && d.state == kAudioStateSourcePending) {
                    d.state          = kAudioStateSourceActive;
                    broadcastActive_ = true;
                    const uint8_t flags = kAudioFlagEnabled | kAudioFlagStereo |
                        (ultraLowLatency20ms_ ? kAudioFlagUltraLowLatencyHp : kAudioFlagBufferBalanced40ms);
                    // Invite all other connected idle phones to receive this phone's audio (opt-in!)
                    for (int j = 1; j <= 4; ++j) {
                        if (j == idx) continue;
                        auto& other = devices_[j];
                        if (other.connected && other.clientId != 0 &&
                            (other.state == kAudioStateIdle || other.state == kAudioStateInvited)) {
                            other.state = kAudioStateInvited;
                            sendControlLocked(other.clientId, kAudioCmdInviteReceiver, other.deviceId,
                                              other.volumePct, 0, other.syncOffsetMs, flags,
                                              other.state, d.displayName);
                        }
                    }
                    if (devices_[0].state == kAudioStateAccepted) {
                        startRenderAfter = true;
                    }
                    recomputeFanoutMaskLocked();
                }
                break;
            }
            case kAudioCmdDeclineSource: {
                const AudioParticipantState prev = d.state;
                d.state = kAudioStateDeclined;
                if (referenceSourceId_ == d.deviceId) {
                    broadcastActive_ = false;
                    referenceSourceId_ = kAudioDeviceIdPc;
                }
                recomputeFanoutMaskLocked();
                if (prev == kAudioStateSourceActive) {
                    emitParticipantLeftLocked(d.deviceId, d.clientId, d.displayName, true);
                } else if (alertCb_) {
                    alertCb_("audio_src_declined_" + std::to_string(d.deviceId), 1,
                             d.displayName + " declined audio source request");
                }
                break;
            }
            case kAudioCmdSetReceiverConfig: {
                d.volumePct    = std::min<uint8_t>(pkt.volume_pct, 100);
                d.syncOffsetMs = std::clamp<int16_t>(pkt.sync_offset_ms, kAudioMinSyncOffsetMs, kAudioMaxSyncOffsetMs);
                break;
            }
            case kAudioCmdSourceStatusUpdate: {
                if (referenceSourceId_ == d.deviceId && d.state == kAudioStateSourceActive) {
                    sourceVuPct_       = std::min<uint8_t>(pkt.vu_level_pct, 100);
                    d.vuLevelPct       = sourceVuPct_;
                    const bool drm     = (pkt.flags & kAudioFlagDrmSilentDetected) != 0;
                    d.drmSilent        = drm;
                    drmSilentDetected_ = drm;
                    if (drm && alertCb_) {
                        alertCb_("audio_drm_silent", 1, "Protected DRM app audio cannot be captured");
                    }
                }
                break;
            }
            case kAudioCmdStopBroadcast: {
                if (d.state == kAudioStateSourceActive) {
                    d.state          = kAudioStateIdle;
                    broadcastActive_ = false;
                    recomputeFanoutMaskLocked();
                    emitParticipantLeftLocked(d.deviceId, d.clientId, d.displayName, true);
                }
                break;
            }
            case kAudioCmdPttActive: {
                // v2.7 Offline Intercom Push-to-Talk status broadcast (strictly excludes speaker!)
                const bool speaking = (pkt.flags & kAudioFlagEnabled) != 0;
                const std::string speakerName = (pkt.label[0] != '\0') ? d.displayName : ("Phone P" + std::to_string(d.deviceId));
                if (speaking) {
                    activePttClientId_ = clientId;
                    activePttSpeaker_  = speakerName;
                    if (alertCb_) {
                        alertCb_("audio_ptt_" + std::to_string(d.deviceId), 0,
                                 "PTT: " + speakerName + " speaking...");
                    }
                } else if (activePttClientId_ == clientId) {
                    activePttClientId_ = 0;
                    activePttSpeaker_.clear();
                }

                // Forward PTT speaking badge to all OTHER active participants (never echo back to speaker)
                for (int j = 1; j <= 4; ++j) {
                    const auto& other = devices_[j];
                    if (!other.connected || other.clientId == 0 || other.clientId == clientId) continue;
                    if (other.state == kAudioStateAccepted || other.state == kAudioStateSourceActive) {
                        AudioControlPacket fwd = {};
                        fwd.packet_type       = kPacketTypeAudioControl;
                        fwd.sender_id         = d.deviceId;
                        fwd.seq_num           = ++ctrlSeq_;
                        fwd.command           = kAudioCmdPttActive;
                        fwd.target_device_id  = other.deviceId;
                        fwd.sample_rate_hz    = kAudioDefaultSampleRateHz;
                        fwd.flags             = speaking ? kAudioFlagEnabled : 0;
                        fwd.participant_state = static_cast<uint8_t>(d.state);
                        const std::size_t n   = std::min<std::size_t>(speakerName.size(), sizeof(fwd.label) - 1);
                        if (n > 0) std::memcpy(fwd.label, speakerName.data(), n);
                        fwd.label[n] = '\0';
                        if (ctrlSender_) ctrlSender_(other.clientId, fwd);
                    }
                }
                break;
            }
            default:
                break;
        }
    }
    if (startRenderAfter) {
        std::lock_guard<std::mutex> lock(mtx_);
        startRenderThreadLocked();
    }
}

void AudioBroadcastEngine::handleIncomingAudioFrame(uint8_t clientId, const uint8_t* raw, std::size_t rawLen) {
    if (!raw || rawLen < sizeof(AudioFramePacketHeader)) return;
    AudioFramePacketHeader hdr = {};
    std::memcpy(&hdr, raw, sizeof(hdr));
    if (hdr.packet_type != kPacketTypeAudioFrame) return;
    if (hdr.payload_len > kAudioMaxFramePayload) return;
    if (rawLen != sizeof(AudioFramePacketHeader) + hdr.payload_len) return;

    // v2.7 Offline Push-to-Talk Intercom voice frame path (48 kHz mono IMA-ADPCM)
    // Handled BEFORE Reference Source check so ANY accepted/active listener can talk!
    if ((hdr.codec_flags & kAudioCodecPttVoiceFrame) != 0) {
        std::array<uint8_t, 4> pttRecipients = {};
        std::size_t recipientCount = 0;
        bool shouldEnsureRender = false;
        {
            std::lock_guard<std::mutex> lock(mtx_);
            const int speakerIdx = findSlotIndexByClientIdLocked(clientId);
            if (speakerIdx < 1) return;
            for (int j = 1; j <= 4; ++j) {
                const auto& other = devices_[j];
                if (!other.connected || other.clientId == 0 || other.clientId == clientId) continue;
                // Strictly fan out to OTHER ACCEPTED or SOURCE_ACTIVE participants (NEVER echo to speaker!)
                if (other.state == kAudioStateAccepted || other.state == kAudioStateSourceActive) {
                    pttRecipients[recipientCount++] = other.clientId;
                }
            }
            shouldEnsureRender = (devices_[0].state == kAudioStateAccepted ||
                                  devices_[0].state == kAudioStateSourceActive);
        }

        if (frameSender_ && recipientCount > 0) {
            for (std::size_t i = 0; i < recipientCount; ++i) {
                frameSender_(pttRecipients[i], raw, rawLen);
                framesSentTotal_.fetch_add(1, std::memory_order_relaxed);
            }
        }

        // Decode mono PTT voice frame directly into PC WASAPI Auto-Ducking mixer ring
        if (hdr.frame_samples == ImaAdpcmCodec::kDefaultFrameSamples && hdr.payload_len > 0) {
            std::array<int16_t, ImaAdpcmCodec::kDefaultFrameSamples> mono = {};
            const uint8_t* payload = raw + sizeof(AudioFramePacketHeader);
            const uint16_t okFrames = ImaAdpcmCodec::decodeMono(
                payload, hdr.payload_len, hdr.frame_samples, mono.data());
            if (okFrames == ImaAdpcmCodec::kDefaultFrameSamples) {
                pushPttMonoFrame(mono.data());
                if (shouldEnsureRender && !renderRunning_.load(std::memory_order_acquire)) {
                    std::lock_guard<std::mutex> lock(mtx_);
                    startRenderThreadLocked();
                }
            }
        }
        return;
    }

    // Verify this client is the currently approved Reference Source!
    bool isApprovedSource = false;
    bool feedPcRender     = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        if (!broadcastActive_ || referenceSourceId_ < 1 || referenceSourceId_ > 4) return;
        const auto& src = devices_[referenceSourceId_];
        if (!src.connected || src.clientId != clientId || src.state != kAudioStateSourceActive) return;
        isApprovedSource = true;
        feedPcRender     = (devices_[0].state == kAudioStateAccepted);
    }
    if (!isApprovedSource) return;

    // 1. Relay raw 0x14 frame immediately to ALL other ACCEPTED phones (lock-free atomic mask!)
    const uint8_t mask = acceptedSlotMask_.load(std::memory_order_acquire);
    if (mask != 0 && frameSender_) {
        for (int s = 0; s < 4; ++s) {
            if ((mask & (1u << s)) == 0) continue;
            const uint8_t dstCid = slotClientIds_[s].load(std::memory_order_acquire);
            if (dstCid != 0 && dstCid != clientId) {
                frameSender_(dstCid, raw, rawLen);
                framesSentTotal_.fetch_add(1, std::memory_order_relaxed);
            }
        }
    }

    // 2. Decode into PC local WASAPI render ring if PC output is accepted
    if (feedPcRender && hdr.frame_samples == ImaAdpcmCodec::kDefaultFrameSamples && hdr.payload_len > 0) {
        std::array<int16_t, ImaAdpcmCodec::kDefaultFrameSamples * 2> decoded = {};
        const uint8_t* payload = raw + sizeof(AudioFramePacketHeader);
        uint16_t okFrames = 0;
        if (hdr.channels == 2) {
            okFrames = ImaAdpcmCodec::decodeStereo(payload, hdr.payload_len, hdr.frame_samples, decoded.data());
        } else if (hdr.channels == 1) {
            std::array<int16_t, ImaAdpcmCodec::kDefaultFrameSamples> mono = {};
            okFrames = ImaAdpcmCodec::decodeMono(payload, hdr.payload_len, hdr.frame_samples, mono.data());
            for (uint16_t i = 0; i < okFrames; ++i) {
                decoded[i * 2]     = mono[i];
                decoded[i * 2 + 1] = mono[i];
            }
        }
        if (okFrames == ImaAdpcmCodec::kDefaultFrameSamples) {
            const uint8_t vu = ImaAdpcmCodec::computeVuPercent(decoded.data(), decoded.size());
            {
                std::lock_guard<std::mutex> lock(mtx_);
                sourceVuPct_ = vu;
                devices_[referenceSourceId_].vuLevelPct = vu;
                devices_[0].vuLevelPct = vu;
            }
            pushRenderPcmFrame(decoded.data());
        }
    }
}

AudioClockSyncPacket AudioBroadcastEngine::buildClockSyncReply(const AudioClockSyncPacket& req,
                                                               uint64_t rxNowUs,
                                                               uint64_t txNowUs) const noexcept {
    AudioClockSyncPacket rsp = req;
    rsp.packet_type   = kPacketTypeAudioClock;
    rsp.host_rx_t2_us = rxNowUs;
    rsp.host_tx_t3_us = txNowUs;
    return rsp;
}

int AudioBroadcastEngine::encodeAndFanoutPcm10ms(uint8_t sourceDeviceId,
                                                 const int16_t* pcmStereo480,
                                                 uint32_t hostTimestampUs) {
    if (!pcmStereo480) return 0;
    const uint8_t mask = acceptedSlotMask_.load(std::memory_order_acquire);
    const uint8_t vu   = ImaAdpcmCodec::computeVuPercent(pcmStereo480, ImaAdpcmCodec::kDefaultFrameSamples * 2);
    {
        std::lock_guard<std::mutex> lock(mtx_);
        sourceVuPct_ = vu;
        if (sourceDeviceId <= 4) devices_[sourceDeviceId].vuLevelPct = vu;
        for (int i = 1; i <= 4; ++i) {
            if ((mask & (1u << (i - 1))) != 0) devices_[i].vuLevelPct = vu;
            else if (i != sourceDeviceId) devices_[i].vuLevelPct = 0;
        }
    }

    if (mask == 0 || !frameSender_) return 0;

    uint8_t* payloadDst = txFrameBuf_.data() + sizeof(AudioFramePacketHeader);
    const std::size_t encodedBytes = ImaAdpcmCodec::encodeStereo(
        pcmStereo480,
        ImaAdpcmCodec::kDefaultFrameSamples,
        encLeft_,
        encRight_,
        payloadDst,
        kAudioMaxFramePayload);
    if (encodedBytes == 0) return 0;

    AudioFramePacketHeader hdr = {};
    hdr.packet_type       = kPacketTypeAudioFrame;
    hdr.source_id         = sourceDeviceId;
    hdr.seq_num           = ++frameSeq_;
    hdr.codec_flags       = static_cast<uint8_t>(kAudioCodecImaAdpcm | kAudioCodecStereo);
    hdr.channels          = 2;
    hdr.frame_samples     = ImaAdpcmCodec::kDefaultFrameSamples;
    hdr.host_timestamp_us = hostTimestampUs;
    hdr.payload_len       = static_cast<uint16_t>(encodedBytes);
    hdr.flags             = 0;
    std::memcpy(txFrameBuf_.data(), &hdr, sizeof(hdr));

    const std::size_t totalLen = sizeof(hdr) + encodedBytes;
    int sentCount = 0;
    for (int s = 0; s < 4; ++s) {
        if ((mask & (1u << s)) == 0) continue;
        const uint8_t dstCid = slotClientIds_[s].load(std::memory_order_acquire);
        if (dstCid != 0) {
            frameSender_(dstCid, txFrameBuf_.data(), totalLen);
            ++sentCount;
            framesSentTotal_.fetch_add(1, std::memory_order_relaxed);
        }
    }
    return sentCount;
}

AudioBroadcastSnapshot AudioBroadcastEngine::getSnapshot() const {
    std::lock_guard<std::mutex> lock(mtx_);
    AudioBroadcastSnapshot s;
    s.broadcastActive     = broadcastActive_;
    s.referenceSourceId   = referenceSourceId_;
    s.ultraLowLatency20ms = ultraLowLatency20ms_;
    s.muteLocalSource     = muteLocalSource_;
    s.drmSilentDetected   = drmSilentDetected_;
    s.sourceVuPct         = sourceVuPct_;
    s.framesSentTotal          = framesSentTotal_.load(std::memory_order_relaxed);
    s.activePttSpeaker         = activePttSpeaker_;
    s.selectedCapturePid       = targetCapturePid_;
    s.selectedCaptureAppName   = targetCaptureAppName_;
    s.processLoopbackSupported = isProcessLoopbackSupported();
    s.processFallbackActive    = processFallbackActive_;
    for (std::size_t i = 0; i < 5; ++i) {
        s.devices[i].deviceId     = devices_[i].deviceId;
        s.devices[i].clientId     = devices_[i].clientId;
        s.devices[i].connected    = devices_[i].connected;
        s.devices[i].displayName  = devices_[i].displayName;
        s.devices[i].state        = devices_[i].state;
        s.devices[i].volumePct    = devices_[i].volumePct;
        s.devices[i].syncOffsetMs = devices_[i].syncOffsetMs;
        s.devices[i].vuLevelPct   = devices_[i].vuLevelPct;
        s.devices[i].estDelayMs   = devices_[i].estDelayMs;
        s.devices[i].drmSilent    = devices_[i].drmSilent;
    }
    return s;
}

void AudioBroadcastEngine::pushRenderPcmFrame(const int16_t* stereo480) {
    std::lock_guard<std::mutex> lock(renderRingMtx_);
    if (renderCount_ >= kRenderRingSlots) {
        // Drop-oldest real-time discipline (never accumulates unbounded latency!)
        renderReadIdx_ = (renderReadIdx_ + 1) % kRenderRingSlots;
        --renderCount_;
    }
    std::memcpy(renderRing_[renderWriteIdx_].pcm.data(), stereo480,
                ImaAdpcmCodec::kDefaultFrameSamples * 2 * sizeof(int16_t));
    renderRing_[renderWriteIdx_].valid = true;
    renderWriteIdx_ = (renderWriteIdx_ + 1) % kRenderRingSlots;
    ++renderCount_;
}

bool AudioBroadcastEngine::popRenderPcmFrame(int16_t* outStereo480, std::size_t& outQueuedFrames) {
    std::lock_guard<std::mutex> lock(renderRingMtx_);
    outQueuedFrames = renderCount_;
    if (renderCount_ == 0) return false;
    std::memcpy(outStereo480, renderRing_[renderReadIdx_].pcm.data(),
                ImaAdpcmCodec::kDefaultFrameSamples * 2 * sizeof(int16_t));
    renderRing_[renderReadIdx_].valid = false;
    renderReadIdx_ = (renderReadIdx_ + 1) % kRenderRingSlots;
    --renderCount_;
    outQueuedFrames = renderCount_;
    return true;
}

void AudioBroadcastEngine::pushPttMonoFrame(const int16_t* mono480) {
    if (!mono480) return;
    std::lock_guard<std::mutex> lock(pttRingMtx_);
    if (pttCount_ >= kPttRingSlots) {
        pttReadIdx_ = (pttReadIdx_ + 1) % kPttRingSlots;
        --pttCount_;
    }
    std::memcpy(pttRing_[pttWriteIdx_].pcm.data(), mono480,
                ImaAdpcmCodec::kDefaultFrameSamples * sizeof(int16_t));
    pttWriteIdx_ = (pttWriteIdx_ + 1) % kPttRingSlots;
    ++pttCount_;
}

bool AudioBroadcastEngine::popPttMonoFrame(int16_t* outMono480) {
    std::lock_guard<std::mutex> lock(pttRingMtx_);
    if (pttCount_ == 0) return false;
    std::memcpy(outMono480, pttRing_[pttReadIdx_].pcm.data(),
                ImaAdpcmCodec::kDefaultFrameSamples * sizeof(int16_t));
    pttReadIdx_ = (pttReadIdx_ + 1) % kPttRingSlots;
    --pttCount_;
    return true;
}

void AudioBroadcastEngine::applyWindowsPerAppSessionMute(uint32_t targetPid,
                                                         const std::string& exeLower,
                                                         bool mute) {
    if (dryRun_.load(std::memory_order_acquire) || targetPid == 0) {
        appliedPerAppMute_ = mute;
        return;
    }
    const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    const bool didInit = (coHr == S_OK || coHr == S_FALSE);

    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* device = nullptr;
    IAudioSessionManager2* mgr = nullptr;
    IAudioSessionEnumerator* sessEnum = nullptr;

    if (SUCCEEDED(CoCreateInstance(kClsidMMDeviceEnumerator, nullptr, CLSCTX_ALL,
                                   kIidIMMDeviceEnumerator, reinterpret_cast<void**>(&enumerator))) && enumerator) {
        if (SUCCEEDED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device)) && device) {
            if (SUCCEEDED(device->Activate(wasapi_proc_abi::kIidIAudioSessionManager2, CLSCTX_ALL, nullptr,
                                           reinterpret_cast<void**>(&mgr))) && mgr) {
                if (SUCCEEDED(mgr->GetSessionEnumerator(&sessEnum)) && sessEnum) {
                    int count = 0;
                    if (SUCCEEDED(sessEnum->GetCount(&count))) {
                        for (int i = 0; i < count; ++i) {
                            IAudioSessionControl* ctrl = nullptr;
                            if (FAILED(sessEnum->GetSession(i, &ctrl)) || !ctrl) continue;
                            IAudioSessionControl2* ctrl2 = nullptr;
                            if (SUCCEEDED(ctrl->QueryInterface(wasapi_proc_abi::kIidIAudioSessionControl2,
                                                               reinterpret_cast<void**>(&ctrl2))) && ctrl2) {
                                DWORD pid = 0;
                                if (SUCCEEDED(ctrl2->GetProcessId(&pid)) && pid != 0) {
                                    bool match = (static_cast<uint32_t>(pid) == targetPid);
                                    if (!match && !exeLower.empty()) {
                                        std::string fn, lo;
                                        if (wasapi_proc_abi::queryProcessExeBasename(pid, fn, lo) && lo == exeLower) {
                                            match = true;
                                        }
                                    }
                                    if (match) {
                                        ISimpleAudioVolume* sVol = nullptr;
                                        if (SUCCEEDED(ctrl->QueryInterface(wasapi_proc_abi::kIidISimpleAudioVolume,
                                                                           reinterpret_cast<void**>(&sVol))) && sVol) {
                                            if (SUCCEEDED(sVol->SetMute(mute ? TRUE : FALSE, nullptr))) {
                                                appliedPerAppMute_ = mute;
                                                if (mute) {
                                                    mutedPerAppPid_      = targetPid;
                                                    mutedPerAppExeLower_ = exeLower;
                                                }
                                            }
                                            sVol->Release();
                                        }
                                    }
                                }
                                ctrl2->Release();
                            }
                            ctrl->Release();
                        }
                    }
                    sessEnum->Release();
                }
                mgr->Release();
            }
            device->Release();
        }
        enumerator->Release();
    }
    if (didInit) CoUninitialize();
}

void AudioBroadcastEngine::restoreAnyAppliedMutes() {
    if (appliedPerAppMute_) {
        applyWindowsPerAppSessionMute(mutedPerAppPid_, mutedPerAppExeLower_, false);
        appliedPerAppMute_ = false;
        mutedPerAppPid_ = 0;
        mutedPerAppExeLower_.clear();
    }
    if (appliedLocalMute_) {
        applyWindowsLocalMute(false);
    }
}

void AudioBroadcastEngine::applyWindowsLocalMute(bool mute) {
    if (targetCapturePid_ != 0) {
        if (!mute && appliedLocalMute_) {
            // Also ensure system mute isn't stuck if previously muted
        } else {
            applyWindowsPerAppSessionMute(targetCapturePid_, targetCaptureExeLower_, mute);
            return;
        }
    }
    if (dryRun_.load(std::memory_order_acquire)) {
        appliedLocalMute_ = mute;
        return;
    }
    const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    const bool didInit = (coHr == S_OK || coHr == S_FALSE);
    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* device = nullptr;
    IAudioEndpointVolume* epVol = nullptr;
    if (SUCCEEDED(CoCreateInstance(kClsidMMDeviceEnumerator, nullptr, CLSCTX_ALL,
                                   kIidIMMDeviceEnumerator, reinterpret_cast<void**>(&enumerator))) &&
        enumerator) {
        if (SUCCEEDED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device)) && device) {
            if (SUCCEEDED(device->Activate(kIidIAudioEndpointVolume, CLSCTX_ALL, nullptr,
                                           reinterpret_cast<void**>(&epVol))) && epVol) {
                if (SUCCEEDED(epVol->SetMute(mute ? TRUE : FALSE, nullptr))) {
                    appliedLocalMute_ = mute;
                }
                epVol->Release();
            }
            device->Release();
        }
        enumerator->Release();
    }
    if (didInit) CoUninitialize();
}

void AudioBroadcastEngine::startCaptureThreadLocked() {
    if (dryRun_.load(std::memory_order_acquire)) return;
    if (captureRunning_.load(std::memory_order_acquire)) return;
    ImaAdpcmCodec::reset(encLeft_);
    ImaAdpcmCodec::reset(encRight_);
    captureRunning_.store(true, std::memory_order_release);
    captureThread_ = std::thread(&AudioBroadcastEngine::captureThreadMain, this);
}

void AudioBroadcastEngine::stopCaptureThread() {
    captureRunning_.store(false, std::memory_order_release);
    if (captureThread_.joinable()) {
        captureThread_.join();
    }
}

void AudioBroadcastEngine::captureThreadMain() {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_TIME_CRITICAL);
    const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    const bool didInit = (coHr == S_OK || coHr == S_FALSE);

    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* device = nullptr;
    IAudioClient* audioClient = nullptr;
    IAudioCaptureClient* captureClient = nullptr;
    WAVEFORMATEX* mixFmt = nullptr;
    WAVEFORMATEX procFmt = {};
    bool usingProcessLoopback = false;

    uint32_t requestedPid = 0;
    std::string requestedAppName = "All System Audio";
    {
        std::lock_guard<std::mutex> lock(mtx_);
        requestedPid     = targetCapturePid_;
        requestedAppName = targetCaptureAppName_;
    }

    auto cleanup = [&]() {
        if (audioClient) { audioClient->Stop(); audioClient->Release(); audioClient = nullptr; }
        if (captureClient) { captureClient->Release(); captureClient = nullptr; }
        if (mixFmt) { CoTaskMemFree(mixFmt); mixFmt = nullptr; }
        if (device) { device->Release(); device = nullptr; }
        if (enumerator) { enumerator->Release(); enumerator = nullptr; }
        if (didInit) CoUninitialize();
    };

    auto triggerFallbackToAllSystem = [&](const std::string& reasonLog, const std::string& userMsg) {
        DiagLog::instance().warn("Audio", reasonLog);
        AlertCallback cb;
        {
            std::lock_guard<std::mutex> lock(mtx_);
            restoreAnyAppliedMutes();
            targetCapturePid_      = 0;
            targetCaptureAppName_  = "All System Audio";
            targetCaptureExeLower_.clear();
            processFallbackActive_ = true;
            cb = alertCb_;
        }
        if (cb) cb("audio_proc_fallback", 1, userMsg);
        broadcastAudioAppsSnapshotToAll(kAudioProcCmdFallbackNotice, kAudioProcFlagActiveFallback);
    };

    // v2.9: Attempt Native WASAPI Process Loopback (Windows 10 Build 20348+ / Windows 11) when PID > 0!
    if (requestedPid != 0) {
        auto actFn = wasapi_proc_abi::resolveActivateAudioInterfaceAsync();
        if (!isProcessLoopbackSupported() || !actFn) {
            triggerFallbackToAllSystem(
                "Process Loopback unavailable on this Windows build (<20348); falling back to All System Audio",
                "Per-App Audio requires Windows 10 20348+/11 — using All System Audio");
            requestedPid = 0;
        } else {
            wasapi_proc_abi::LocalAudioClientActivationParams actParams = {};
            actParams.ActivationType = wasapi_proc_abi::kActivationTypeProcessLoopback;
            actParams.ProcessLoopbackParams.TargetProcessId = requestedPid;
            actParams.ProcessLoopbackParams.ProcessLoopbackMode =
                wasapi_proc_abi::kLoopbackModeIncludeTargetProcessTree;

            PROPVARIANT pv = {};
            pv.vt = VT_BLOB;
            pv.blob.cbSize    = sizeof(actParams);
            pv.blob.pBlobData = reinterpret_cast<BYTE*>(&actParams);

            auto* handler = new wasapi_proc_abi::LoopbackCompletionHandler();
            wasapi_proc_abi::ILocalActivateAudioInterfaceAsyncOperation* asyncOp = nullptr;
            const HRESULT hrCall = actFn(
                wasapi_proc_abi::kVirtualAudioDeviceProcessLoopback,
                kIidIAudioClient,
                &pv,
                handler,
                &asyncOp);

            bool okProc = false;
            HRESULT hrDetail = hrCall;
            if (SUCCEEDED(hrCall) && handler->waitMs(2500)) {
                hrDetail = handler->resultHr();
                IUnknown* unk = handler->takeUnknown();
                if (SUCCEEDED(hrDetail) && unk) {
                    hrDetail = unk->QueryInterface(kIidIAudioClient, reinterpret_cast<void**>(&audioClient));
                    unk->Release();
                    if (SUCCEEDED(hrDetail) && audioClient) {
                        // Process Loopback does NOT support GetMixFormat — initialize directly at 48 kHz 16-bit Stereo!
                        procFmt.wFormatTag      = WAVE_FORMAT_PCM;
                        procFmt.nChannels       = 2;
                        procFmt.nSamplesPerSec  = ImaAdpcmCodec::kDefaultSampleRate;
                        procFmt.wBitsPerSample  = 16;
                        procFmt.nBlockAlign     = 4;
                        procFmt.nAvgBytesPerSec = ImaAdpcmCodec::kDefaultSampleRate * 4;
                        procFmt.cbSize          = 0;

                        const DWORD procFlags = AUDCLNT_STREAMFLAGS_LOOPBACK |
                                                wasapi_proc_abi::kStreamFlagAutoConvertPcm |
                                                wasapi_proc_abi::kStreamFlagSrcDefaultQuality;
                        hrDetail = audioClient->Initialize(AUDCLNT_SHAREMODE_SHARED, procFlags, 200000, 0, &procFmt, nullptr);
                        if (SUCCEEDED(hrDetail)) {
                            okProc = true;
                            usingProcessLoopback = true;
                            DiagLog::instance().info("Audio", "WASAPI Process Loopback active for '" +
                                                                  requestedAppName + "' (PID=" + std::to_string(requestedPid) + ")");
                        } else {
                            audioClient->Release();
                            audioClient = nullptr;
                        }
                    }
                } else if (unk) {
                    unk->Release();
                }
            }
            if (asyncOp) asyncOp->Release();
            handler->Release();

            if (!okProc) {
                char hrHex[32] = {};
                std::snprintf(hrHex, sizeof(hrHex), "0x%08lX", static_cast<unsigned long>(hrDetail));
                triggerFallbackToAllSystem(
                    std::string("WASAPI Process Loopback activation failed for PID ") + std::to_string(requestedPid) +
                        " (HR=" + hrHex + "); falling back to All System Audio",
                    "Per-App capture failed (" + requestedAppName + ") — switched to All System Audio");
                requestedPid = 0;
            }
        }
    }

    if (!usingProcessLoopback) {
        if (FAILED(CoCreateInstance(kClsidMMDeviceEnumerator, nullptr, CLSCTX_ALL,
                                    kIidIMMDeviceEnumerator, reinterpret_cast<void**>(&enumerator))) || !enumerator) {
            cleanup();
            return;
        }
        if (FAILED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device)) || !device) {
            cleanup();
            return;
        }
        if (FAILED(device->Activate(kIidIAudioClient, CLSCTX_ALL, nullptr,
                                    reinterpret_cast<void**>(&audioClient))) || !audioClient) {
            cleanup();
            return;
        }
        if (FAILED(audioClient->GetMixFormat(&mixFmt)) || !mixFmt) {
            cleanup();
            return;
        }

        // 20 ms shared loopback buffer (200,000 * 100ns units) for crisp 10 ms frame extraction
        const REFERENCE_TIME bufDur = 200000;
        if (FAILED(audioClient->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK,
                                           bufDur, 0, mixFmt, nullptr))) {
            cleanup();
            return;
        }
    }

    const WAVEFORMATEX* activeFmt = usingProcessLoopback ? &procFmt : mixFmt;
    if (FAILED(audioClient->GetService(kIidIAudioCaptureClient, reinterpret_cast<void**>(&captureClient))) ||
        !captureClient) {
        cleanup();
        return;
    }
    if (FAILED(audioClient->Start())) {
        cleanup();
        return;
    }

    const bool isFloat    = isWaveFormatFloat(activeFmt);
    const uint32_t srcHz  = (activeFmt->nSamplesPerSec > 0) ? activeFmt->nSamplesPerSec : 48000u;
    const uint16_t srcCh  = (activeFmt->nChannels > 0) ? activeFmt->nChannels : 2u;
    const double   step   = static_cast<double>(srcHz) / static_cast<double>(ImaAdpcmCodec::kDefaultSampleRate);

    // Pre-allocated 10ms stereo output accumulator (zero allocations in hot loop!)
    std::array<int16_t, ImaAdpcmCodec::kDefaultFrameSamples * 2> outFrame = {};
    std::size_t outPos = 0;
    double resampPhase = 0.0;
    std::vector<int16_t> scratchStereo;
    scratchStereo.reserve(4096);
    uint64_t lastAliveCheckUs = nowMonotonicUs();
    bool processExitedMidStream = false;

    while (captureRunning_.load(std::memory_order_acquire)) {
        if (usingProcessLoopback && requestedPid != 0) {
            const uint64_t nowUs = nowMonotonicUs();
            if (nowUs - lastAliveCheckUs >= 500000ULL) {
                lastAliveCheckUs = nowUs;
                if (!wasapi_proc_abi::isProcessStillAlive(requestedPid)) {
                    processExitedMidStream = true;
                    break;
                }
            }
        }
        UINT32 packetFrames = 0;
        bool gotAny = false;
        while (captureRunning_.load(std::memory_order_acquire) &&
               SUCCEEDED(captureClient->GetNextPacketSize(&packetFrames)) && packetFrames > 0) {
            BYTE* data = nullptr;
            UINT32 numFrames = 0;
            DWORD flags = 0;
            if (FAILED(captureClient->GetBuffer(&data, &numFrames, &flags, nullptr, nullptr))) {
                break;
            }
            gotAny = true;

            const bool silent = (flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0 || !data;
            scratchStereo.resize(static_cast<std::size_t>(numFrames) * 2);
            if (silent) {
                std::fill(scratchStereo.begin(), scratchStereo.end(), 0);
            } else if (isFloat) {
                const float* f = reinterpret_cast<const float*>(data);
                for (UINT32 i = 0; i < numFrames; ++i) {
                    const float l = f[static_cast<std::size_t>(i) * srcCh];
                    const float r = (srcCh >= 2) ? f[static_cast<std::size_t>(i) * srcCh + 1] : l;
                    scratchStereo[static_cast<std::size_t>(i) * 2]     = floatToPcm16(l);
                    scratchStereo[static_cast<std::size_t>(i) * 2 + 1] = floatToPcm16(r);
                }
            } else if (activeFmt->wBitsPerSample == 16) {
                const int16_t* s = reinterpret_cast<const int16_t*>(data);
                for (UINT32 i = 0; i < numFrames; ++i) {
                    const int16_t l = s[static_cast<std::size_t>(i) * srcCh];
                    const int16_t r = (srcCh >= 2) ? s[static_cast<std::size_t>(i) * srcCh + 1] : l;
                    scratchStereo[static_cast<std::size_t>(i) * 2]     = l;
                    scratchStereo[static_cast<std::size_t>(i) * 2 + 1] = r;
                }
            } else {
                std::fill(scratchStereo.begin(), scratchStereo.end(), 0);
            }
            captureClient->ReleaseBuffer(numFrames);

            // Fast exact path for 48 kHz; linear resampler for 44.1 kHz / 96 kHz mixes
            if (srcHz == ImaAdpcmCodec::kDefaultSampleRate) {
                for (UINT32 i = 0; i < numFrames; ++i) {
                    outFrame[outPos * 2]     = scratchStereo[static_cast<std::size_t>(i) * 2];
                    outFrame[outPos * 2 + 1] = scratchStereo[static_cast<std::size_t>(i) * 2 + 1];
                    if (++outPos >= ImaAdpcmCodec::kDefaultFrameSamples) {
                        encodeAndFanoutPcm10ms(kAudioDeviceIdPc, outFrame.data(),
                                               static_cast<uint32_t>(nowMonotonicUs()));
                        outPos = 0;
                    }
                }
            } else {
                while (resampPhase < static_cast<double>(numFrames)) {
                    const std::size_t i0 = static_cast<std::size_t>(resampPhase);
                    const std::size_t i1 = std::min<std::size_t>(i0 + 1, numFrames - 1);
                    const float frac = static_cast<float>(resampPhase - static_cast<double>(i0));
                    const float l = static_cast<float>(scratchStereo[i0 * 2]) * (1.0f - frac) +
                                    static_cast<float>(scratchStereo[i1 * 2]) * frac;
                    const float r = static_cast<float>(scratchStereo[i0 * 2 + 1]) * (1.0f - frac) +
                                    static_cast<float>(scratchStereo[i1 * 2 + 1]) * frac;
                    outFrame[outPos * 2]     = clamp16(static_cast<int32_t>(l));
                    outFrame[outPos * 2 + 1] = clamp16(static_cast<int32_t>(r));
                    if (++outPos >= ImaAdpcmCodec::kDefaultFrameSamples) {
                        encodeAndFanoutPcm10ms(kAudioDeviceIdPc, outFrame.data(),
                                               static_cast<uint32_t>(nowMonotonicUs()));
                        outPos = 0;
                    }
                    resampPhase += step;
                }
                resampPhase -= static_cast<double>(numFrames);
            }
        }

        if (!gotAny) {
            Sleep(2);
        }
    }

    cleanup();

    // If the target app exited while broadcasting, seamlessly switch back to All System Audio!
    if (processExitedMidStream && captureRunning_.load(std::memory_order_acquire)) {
        triggerFallbackToAllSystem(
            "Target audio process '" + requestedAppName + "' (PID=" + std::to_string(requestedPid) +
                ") exited; switching back to All System Audio",
            requestedAppName + " closed — switched to All System Audio");
        if (captureRunning_.load(std::memory_order_acquire)) {
            captureThreadMain();
        }
    }
}

void AudioBroadcastEngine::startRenderThreadLocked() {
    if (dryRun_.load(std::memory_order_acquire)) return;
    if (renderRunning_.load(std::memory_order_acquire)) return;
    {
        std::lock_guard<std::mutex> rl(renderRingMtx_);
        renderReadIdx_ = renderWriteIdx_ = renderCount_ = 0;
    }
    renderRunning_.store(true, std::memory_order_release);
    renderThread_ = std::thread(&AudioBroadcastEngine::renderThreadMain, this);
}

void AudioBroadcastEngine::stopRenderThread() {
    renderRunning_.store(false, std::memory_order_release);
    if (renderThread_.joinable()) {
        renderThread_.join();
    }
}

void AudioBroadcastEngine::renderThreadMain() {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_TIME_CRITICAL);
    const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    const bool didInit = (coHr == S_OK || coHr == S_FALSE);

    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* device = nullptr;
    IAudioClient* audioClient = nullptr;
    IAudioRenderClient* renderClient = nullptr;
    WAVEFORMATEX* mixFmt = nullptr;

    auto cleanup = [&]() {
        if (audioClient) { audioClient->Stop(); audioClient->Release(); audioClient = nullptr; }
        if (renderClient) { renderClient->Release(); renderClient = nullptr; }
        if (mixFmt) { CoTaskMemFree(mixFmt); mixFmt = nullptr; }
        if (device) { device->Release(); device = nullptr; }
        if (enumerator) { enumerator->Release(); enumerator = nullptr; }
        if (didInit) CoUninitialize();
    };

    if (FAILED(CoCreateInstance(kClsidMMDeviceEnumerator, nullptr, CLSCTX_ALL,
                                kIidIMMDeviceEnumerator, reinterpret_cast<void**>(&enumerator))) || !enumerator) {
        cleanup();
        return;
    }
    if (FAILED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device)) || !device) {
        cleanup();
        return;
    }
    if (FAILED(device->Activate(kIidIAudioClient, CLSCTX_ALL, nullptr,
                                reinterpret_cast<void**>(&audioClient))) || !audioClient) {
        cleanup();
        return;
    }
    if (FAILED(audioClient->GetMixFormat(&mixFmt)) || !mixFmt) {
        cleanup();
        return;
    }

    const REFERENCE_TIME bufDur = 300000; // 30 ms shared WASAPI buffer
    if (FAILED(audioClient->Initialize(AUDCLNT_SHAREMODE_SHARED, 0, bufDur, 0, mixFmt, nullptr))) {
        cleanup();
        return;
    }
    UINT32 bufferFrames = 0;
    if (FAILED(audioClient->GetBufferSize(&bufferFrames)) || bufferFrames == 0) {
        cleanup();
        return;
    }
    if (FAILED(audioClient->GetService(kIidIAudioRenderClient, reinterpret_cast<void**>(&renderClient))) ||
        !renderClient) {
        cleanup();
        return;
    }
    if (FAILED(audioClient->Start())) {
        cleanup();
        return;
    }

    const bool isFloat   = isWaveFormatFloat(mixFmt);
    const uint32_t dstHz = (mixFmt->nSamplesPerSec > 0) ? mixFmt->nSamplesPerSec : 48000u;
    const uint16_t dstCh = (mixFmt->nChannels > 0) ? mixFmt->nChannels : 2u;

    std::array<int16_t, ImaAdpcmCodec::kDefaultFrameSamples * 2> curFrame = {};
    std::array<int16_t, ImaAdpcmCodec::kDefaultFrameSamples> curPttMono = {};
    bool primed = false;

    // Keep render loop alive until renderRunning_ is false AND chime/duck finishes cleanly!
    while (renderRunning_.load(std::memory_order_acquire) || chimeMixer_.isPlaying() || autoDuckMixer_.isDucking()) {
        UINT32 padding = 0;
        if (FAILED(audioClient->GetCurrentPadding(&padding))) break;
        const UINT32 avail = (bufferFrames > padding) ? (bufferFrames - padding) : 0;

        const UINT32 outFramesFor10ms = (dstHz == ImaAdpcmCodec::kDefaultSampleRate)
            ? ImaAdpcmCodec::kDefaultFrameSamples
            : static_cast<UINT32>((static_cast<uint64_t>(ImaAdpcmCodec::kDefaultFrameSamples) * dstHz) /
                                  ImaAdpcmCodec::kDefaultSampleRate);

        if (avail < outFramesFor10ms) {
            Sleep(2);
            continue;
        }

        const int targetMs = std::clamp<int>(
            static_cast<int>(pcTargetBufMs_.load(std::memory_order_acquire)) +
            static_cast<int>(pcSyncOffsetMs_.load(std::memory_order_acquire)),
            10, 220);
        const std::size_t targetPackets = static_cast<std::size_t>(std::max(1, targetMs / 10));

        std::size_t queued = 0;
        bool hasAudio = false;
        if (!primed) {
            {
                std::lock_guard<std::mutex> rl(renderRingMtx_);
                queued = renderCount_;
            }
            if (queued >= targetPackets) primed = true;
        }
        if (primed) {
            // Trim excess latency smoothly if queue drifts > target + 30ms
            {
                std::lock_guard<std::mutex> rl(renderRingMtx_);
                while (renderCount_ > targetPackets + 3) {
                    renderReadIdx_ = (renderReadIdx_ + 1) % kRenderRingSlots;
                    --renderCount_;
                }
            }
            hasAudio = popRenderPcmFrame(curFrame.data(), queued);
            if (!hasAudio) {
                curFrame.fill(0);
            }
        } else {
            curFrame.fill(0);
        }

        // Apply per-device PC volume smoothly
        const int vol = static_cast<int>(pcVolumePct_.load(std::memory_order_acquire));
        if (hasAudio && vol < 100) {
            for (std::size_t i = 0; i < curFrame.size(); ++i) {
                curFrame[i] = static_cast<int16_t>((static_cast<int32_t>(curFrame[i]) * vol) / 100);
            }
        }

        // v2.7 Offline PTT Intercom smooth Auto-Ducking (~60ms duck to 28%, ~200ms release, zero glitches!)
        const bool hasPtt = popPttMonoFrame(curPttMono.data());
        autoDuckMixer_.processStereoFrame(curFrame.data(), hasPtt ? curPttMono.data() : nullptr,
                                          ImaAdpcmCodec::kDefaultFrameSamples);

        // Glitch-free additive Leave Chime overlay (NEVER pauses, flushes, or recreates WASAPI!)
        (void)chimeMixer_.mixIntoStereoPcm(curFrame.data(), ImaAdpcmCodec::kDefaultFrameSamples);

        BYTE* dstBuf = nullptr;
        if (SUCCEEDED(renderClient->GetBuffer(outFramesFor10ms, &dstBuf)) && dstBuf) {
            if (isFloat) {
                float* fOut = reinterpret_cast<float*>(dstBuf);
                for (UINT32 i = 0; i < outFramesFor10ms; ++i) {
                    const std::size_t srcIdx = (dstHz == ImaAdpcmCodec::kDefaultSampleRate)
                        ? i
                        : std::min<std::size_t>(
                              (static_cast<std::size_t>(i) * ImaAdpcmCodec::kDefaultFrameSamples) / outFramesFor10ms,
                              ImaAdpcmCodec::kDefaultFrameSamples - 1);
                    const float l = static_cast<float>(curFrame[srcIdx * 2]) / 32768.0f;
                    const float r = static_cast<float>(curFrame[srcIdx * 2 + 1]) / 32768.0f;
                    for (uint16_t ch = 0; ch < dstCh; ++ch) {
                        fOut[static_cast<std::size_t>(i) * dstCh + ch] = (ch == 0) ? l : (ch == 1 ? r : 0.0f);
                    }
                }
            } else if (mixFmt->wBitsPerSample == 16) {
                int16_t* sOut = reinterpret_cast<int16_t*>(dstBuf);
                for (UINT32 i = 0; i < outFramesFor10ms; ++i) {
                    const std::size_t srcIdx = (dstHz == ImaAdpcmCodec::kDefaultSampleRate)
                        ? i
                        : std::min<std::size_t>(
                              (static_cast<std::size_t>(i) * ImaAdpcmCodec::kDefaultFrameSamples) / outFramesFor10ms,
                              ImaAdpcmCodec::kDefaultFrameSamples - 1);
                    for (uint16_t ch = 0; ch < dstCh; ++ch) {
                        sOut[static_cast<std::size_t>(i) * dstCh + ch] =
                            (ch == 0) ? curFrame[srcIdx * 2] : (ch == 1 ? curFrame[srcIdx * 2 + 1] : 0);
                    }
                }
            } else {
                std::memset(dstBuf, 0, static_cast<std::size_t>(outFramesFor10ms) * mixFmt->nBlockAlign);
            }
            renderClient->ReleaseBuffer(outFramesFor10ms, 0);
        }
    }

    cleanup();
}

} // namespace apexpad
