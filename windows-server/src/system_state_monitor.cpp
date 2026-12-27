#include "system_state_monitor.h"
#include "diag_log.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <windows.h>
#include <endpointvolume.h>
#include <iphlpapi.h>
#include <mmdeviceapi.h>
#include <objbase.h>
#include <psapi.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

namespace apexpad {

namespace {

constexpr CLSID kClsidMMDevEnum = {
    0xBCDE0395, 0xE52F, 0x467C, {0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E}
};
constexpr IID kIidMMDevEnum = {
    0xA95664D2, 0x9614, 0x4F35, {0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6}
};
constexpr IID kIidAudioEpVol = {
    0x5CDF2C82, 0x841E, 0x4546, {0x97, 0x22, 0x0C, 0xF7, 0x40, 0x78, 0x22, 0x9A}
};
constexpr IID kIidIUnknown = {
    0x00000000, 0x0000, 0x0000, {0xC0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46}
};
constexpr IID kIidAudioEpVolCb = {
    0x657804FA, 0xD6AD, 0x4496, {0x8A, 0x60, 0x35, 0x27, 0x52, 0xAF, 0x4F, 0x89}
};

// Standard Windows Power Scheme GUIDs
constexpr GUID kGuidPowerSaver = {0xA1841308, 0x3541, 0x4FAB, {0xBC, 0x81, 0xF7, 0x15, 0x56, 0xF2, 0x0B, 0x4A}};
constexpr GUID kGuidBalanced   = {0x381B4222, 0xF694, 0x41F0, {0x96, 0x85, 0xFF, 0x5B, 0xB2, 0x60, 0xDF, 0x2E}};
constexpr GUID kGuidHighPerf   = {0x8C5E7FDA, 0xE8BF, 0x4A96, {0x9A, 0x85, 0xA6, 0xE2, 0x3A, 0x8C, 0x63, 0x5C}};

uint64_t nowMsMonotonic() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

std::string wideToUtf8(const std::wstring& w) {
    if (w.empty()) return {};
    const int needed = WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<std::size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), out.data(), needed, nullptr, nullptr);
    return out;
}

bool containsCaseInsensitive(const std::wstring& hay, const wchar_t* needle) {
    std::wstring h = hay;
    std::wstring n = needle;
    std::transform(h.begin(), h.end(), h.begin(), ::towlower);
    std::transform(n.begin(), n.end(), n.begin(), ::towlower);
    return h.find(n) != std::wstring::npos;
}

// Event-driven Core Audio callback (fires immediately on OS/app mute or volume change — ZERO polling!)
class EndpointVolCallback final : public IAudioEndpointVolumeCallback {
public:
    using NotifyFn = std::function<void(bool muted, uint8_t volPct)>;

    explicit EndpointVolCallback(NotifyFn fn) : fn_(std::move(fn)) {}

    ULONG STDMETHODCALLTYPE AddRef() override {
        return static_cast<ULONG>(refCount_.fetch_add(1, std::memory_order_relaxed) + 1);
    }
    ULONG STDMETHODCALLTYPE Release() override {
        const ULONG n = static_cast<ULONG>(refCount_.fetch_sub(1, std::memory_order_acq_rel) - 1);
        if (n == 0) delete this;
        return n;
    }
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (IsEqualIID(riid, kIidIUnknown) || IsEqualIID(riid, kIidAudioEpVolCb)) {
            *ppv = static_cast<IAudioEndpointVolumeCallback*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    HRESULT STDMETHODCALLTYPE OnNotify(PAUDIO_VOLUME_NOTIFICATION_DATA data) override {
        if (data && fn_) {
            const bool muted = (data->bMuted != FALSE);
            const uint8_t pct = static_cast<uint8_t>(
                std::clamp(static_cast<int>(std::lround(data->fMasterVolume * 100.0f)), 0, 100));
            fn_(muted, pct);
        }
        return S_OK;
    }

private:
    std::atomic<long> refCount_{1};
    NotifyFn          fn_;
};

// Lightweight active media window title probe (Spotify, VLC, YouTube browser tabs, Music players)
struct MediaProbeCtx {
    std::string title;
    bool        playing = false;
};

BOOL CALLBACK enumMediaWindowProc(HWND hwnd, LPARAM lp) {
    auto* ctx = reinterpret_cast<MediaProbeCtx*>(lp);
    if (!ctx || !IsWindowVisible(hwnd)) return TRUE;

    wchar_t titleBuf[256] = {};
    const int tlen = GetWindowTextW(hwnd, titleBuf, 255);
    if (tlen <= 0) return TRUE;

    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid == 0) return TRUE;

    std::wstring exeName;
    HANDLE hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (hProc) {
        wchar_t path[MAX_PATH] = {};
        DWORD sz = MAX_PATH;
        if (QueryFullProcessImageNameW(hProc, 0, path, &sz)) {
            std::wstring full(path, sz);
            const std::size_t sl = full.find_last_of(L"\\/");
            exeName = (sl == std::wstring::npos) ? full : full.substr(sl + 1);
        }
        CloseHandle(hProc);
    }

    const std::wstring wTitle(titleBuf, static_cast<std::size_t>(tlen));
    if (containsCaseInsensitive(exeName, L"spotify.exe")) {
        if (wTitle != L"Spotify" && wTitle != L"Spotify Free" && wTitle != L"Spotify Premium") {
            ctx->title   = wideToUtf8(wTitle);
            ctx->playing = true;
            return FALSE;
        }
    } else if (containsCaseInsensitive(exeName, L"vlc.exe") ||
               containsCaseInsensitive(exeName, L"foobar2000.exe") ||
               containsCaseInsensitive(exeName, L"mpc-hc") ||
               containsCaseInsensitive(exeName, L"potplayer")) {
        if (wTitle.find(L" - ") != std::wstring::npos) {
            ctx->title   = wideToUtf8(wTitle);
            ctx->playing = true;
            return FALSE;
        }
    } else if (containsCaseInsensitive(wTitle, L" - YouTube") ||
               containsCaseInsensitive(wTitle, L" - SoundCloud") ||
               containsCaseInsensitive(wTitle, L" - Twitch")) {
        ctx->title   = wideToUtf8(wTitle);
        ctx->playing = true;
        return FALSE;
    }
    return TRUE;
}

uint8_t queryWindowsPowerPlan(std::string& outLabel) {
    outLabel = "Balanced";
    using PowerGetActiveSchemeFn = DWORD(WINAPI*)(HKEY, GUID**);
    HMODULE hPowr = LoadLibraryW(L"powrprof.dll");
    if (!hPowr) return kPowerPlanUnknown;

    uint8_t id = kPowerPlanUnknown;
    void* rawSym = reinterpret_cast<void*>(GetProcAddress(hPowr, "PowerGetActiveScheme"));
    auto fn = reinterpret_cast<PowerGetActiveSchemeFn>(rawSym);
    if (fn) {
        GUID* active = nullptr;
        if (fn(nullptr, &active) == ERROR_SUCCESS && active) {
            if (IsEqualGUID(*active, kGuidHighPerf)) {
                id = kPowerPlanHighPerf;
                outLabel = "High Performance";
            } else if (IsEqualGUID(*active, kGuidPowerSaver)) {
                id = kPowerPlanPowerSaver;
                outLabel = "Power Saver";
            } else if (IsEqualGUID(*active, kGuidBalanced)) {
                id = kPowerPlanBalanced;
                outLabel = "Balanced";
            } else {
                id = kPowerPlanBalanced;
                outLabel = "Custom Plan";
            }
            LocalFree(active);
        }
    }
    FreeLibrary(hPowr);
    return id;
}

} // namespace

// ============================================================================
// SleepTimerController
// ============================================================================
void SleepTimerController::setTimer(uint16_t minutes, bool shutdownMode, uint64_t nowMs) noexcept {
    const uint16_t clamped = std::clamp<uint16_t>(minutes, 1, 480);
    active_       = true;
    shutdownMode_ = shutdownMode;
    targetMs_     = nowMs + static_cast<uint64_t>(clamped) * 60'000ULL;
}

bool SleepTimerController::cancel() noexcept {
    const bool was = active_;
    active_   = false;
    targetMs_ = 0;
    return was;
}

SleepTimerController::Status SleepTimerController::peek(uint64_t nowMs) const noexcept {
    Status st;
    st.active       = active_;
    st.shutdownMode = shutdownMode_;
    if (!active_) return st;
    if (nowMs >= targetMs_) {
        st.remainingSec = 0;
        st.warning60s   = true;
        st.expiredNow   = true;
        return st;
    }
    const uint64_t remSec = (targetMs_ - nowMs + 999ULL) / 1000ULL;
    st.remainingSec = static_cast<uint16_t>(std::min<uint64_t>(remSec, 65535ULL));
    st.warning60s   = (remSec <= 60ULL);
    return st;
}

SleepTimerController::Status SleepTimerController::tick(uint64_t nowMs) noexcept {
    Status st = peek(nowMs);
    if (st.expiredNow) {
        active_   = false;
        targetMs_ = 0;
        st.active = false;
    }
    return st;
}

// ============================================================================
// SystemStateMonitor
// ============================================================================
SystemStateMonitor::~SystemStateMonitor() {
    stop();
}

void SystemStateMonitor::start(StateBroadcastCb broadcastCb, AlertCb alertCb) {
    stop();
    {
        std::lock_guard<std::mutex> lk(mtx_);
        broadcastCb_ = std::move(broadcastCb);
        alertCb_     = std::move(alertCb);
        macValid_    = detectPrimaryPhysicalMac(primaryMac_);
    }
    running_.store(true, std::memory_order_release);
    dirty_.store(true, std::memory_order_release);
    worker_ = std::thread([this]() { workerThreadMain(); });
}

void SystemStateMonitor::stop() {
    if (!running_.exchange(false, std::memory_order_acq_rel)) return;
    if (worker_.joinable()) {
        worker_.join();
    }
}

void SystemStateMonitor::forceRefreshAndBroadcast() {
    dirty_.store(true, std::memory_order_release);
}

SystemStatePacket SystemStateMonitor::buildSnapshotPacket(uint8_t clientId) {
    SystemStatePacket pkt = {};
    pkt.packet_type = kPacketTypeSystemState;
    pkt.client_id   = clientId;

    const uint64_t nowMs = nowMsMonotonic();
    std::lock_guard<std::mutex> lk(mtx_);
    pkt.seq_num            = ++stateSeq_;
    pkt.mic_muted          = micMuted_;
    pkt.speaker_muted      = speakerMuted_;
    pkt.speaker_volume_pct = speakerVolPct_;
    pkt.media_playing      = mediaPlaying_;
    pkt.power_plan_id      = powerPlanId_;

    const auto slp = sleepTimer_.peek(nowMs);
    pkt.sleep_timer_active  = slp.active ? 1 : 0;
    pkt.sleep_remaining_sec = slp.remainingSec;
    uint8_t fl = 0;
    if (slp.active && slp.warning60s) fl |= kSysStateFlagSleepWarn60;
    if (slp.active && slp.shutdownMode) fl |= kSysStateFlagShutdownMode;
    if (!mediaTitle_.empty()) fl |= kSysStateFlagSmtcAvail;
    pkt.flags = fl;

    std::strncpy(pkt.media_title, mediaTitle_.c_str(), sizeof(pkt.media_title) - 1);
    std::strncpy(pkt.custom_status, customStatus_.c_str(), sizeof(pkt.custom_status) - 1);
    return pkt;
}

PowerControlPacket SystemStateMonitor::handlePowerControl(const PowerControlPacket& req, uint64_t nowMs) {
    PowerControlPacket ack = {};
    ack.packet_type  = kPacketTypePowerCtrl;
    ack.client_id    = req.client_id;
    ack.seq_num      = req.seq_num;
    ack.command      = kPowerCmdAckState;
    ack.mode         = req.mode;
    ack.timestamp_ms = req.timestamp_ms;

    AlertCb alertCopy;
    bool executeImmediate = false;
    bool immediateShutdown = (req.mode == kPowerModeShutdown);

    {
        std::lock_guard<std::mutex> lk(mtx_);
        alertCopy = alertCb_;
        switch (req.command) {
            case kPowerCmdSetSleepTimer: {
                const uint16_t mins = std::clamp<uint16_t>(req.minutes, 1, 480);
                sleepTimer_.setTimer(mins, req.mode == kPowerModeShutdown, nowMs);
                warned60sSent_ = false;
                DiagLog::instance().log("POWER", std::string("Sleep timer armed: ") +
                                        std::to_string(mins) + " min (" +
                                        (req.mode == kPowerModeShutdown ? "Shutdown" : "Sleep") + ")");
                break;
            }
            case kPowerCmdCancelSleepTimer:
                if (sleepTimer_.cancel()) {
                    warned60sSent_ = false;
                    DiagLog::instance().log("POWER", "Sleep timer cancelled remotely");
                }
                break;
            case kPowerCmdSleepNow:
                sleepTimer_.cancel();
                executeImmediate = true;
                DiagLog::instance().log("POWER", "Immediate Sleep/Shutdown requested remotely");
                break;
            case kPowerCmdQueryState:
            default:
                break;
        }
        const auto st = sleepTimer_.peek(nowMs);
        ack.remaining_sec = st.remainingSec;
        ack.flags = static_cast<uint8_t>(
            (st.active ? kPowerFlagTimerActive : 0u) |
            (st.warning60s ? kPowerFlagWarning60s : 0u));
    }

    dirty_.store(true, std::memory_order_release);
    if (alertCopy && req.command == kPowerCmdSetSleepTimer) {
        alertCopy("sleep_armed", 1, "PC Sleep Timer set: " + std::to_string(std::clamp<uint16_t>(req.minutes, 1, 480)) + " min");
    } else if (alertCopy && req.command == kPowerCmdCancelSleepTimer) {
        alertCopy("sleep_cancel", 1, "PC Sleep Timer cancelled");
    }

    if (executeImmediate && !dryRun_.load(std::memory_order_acquire)) {
        executePowerAction(immediateShutdown);
    }
    return ack;
}

void SystemStateMonitor::cancelSleepTimerFromDesktop() {
    bool cancelled = false;
    AlertCb alertCopy;
    {
        std::lock_guard<std::mutex> lk(mtx_);
        cancelled      = sleepTimer_.cancel();
        warned60sSent_ = false;
        alertCopy      = alertCb_;
    }
    if (cancelled) {
        dirty_.store(true, std::memory_order_release);
        DiagLog::instance().log("POWER", "Sleep timer cancelled from Windows Desktop");
        if (alertCopy) alertCopy("sleep_cancel", 1, "Sleep timer cancelled");
    }
}

SleepTimerController::Status SystemStateMonitor::currentSleepStatus(uint64_t nowMs) const {
    std::lock_guard<std::mutex> lk(mtx_);
    return sleepTimer_.peek(nowMs);
}

CapabilityHandshakePacket SystemStateMonitor::buildCapabilityPacket(uint8_t clientId, uint16_t seqNum, bool isReply) const {
    CapabilityHandshakePacket pkt = {};
    pkt.packet_type     = kPacketTypeCapability;
    pkt.client_id       = clientId;
    pkt.seq_num         = seqNum;
    pkt.protocol_major  = kProtocolMajor;
    pkt.protocol_minor  = kProtocolMinor;
    pkt.platform_type   = kPlatformWindows;
    pkt.flags           = isReply ? 1u : 0u;
    pkt.feature_bitmask = kSfrV28AllCapabilities;
    std::strncpy(pkt.app_version_str, "SFR v2.8", sizeof(pkt.app_version_str) - 1);
    std::lock_guard<std::mutex> lk(mtx_);
    std::memcpy(pkt.primary_mac, primaryMac_.data(), 6);
    pkt.mac_valid = macValid_ ? 1u : 0u;
    return pkt;
}

bool SystemStateMonitor::detectPrimaryPhysicalMac(std::array<uint8_t, 6>& outMac, std::string* outAdapterName) {
    outMac.fill(0);
    ULONG bufLen = 16 * 1024;
    std::vector<uint8_t> buf(bufLen);
    ULONG ret = GetAdaptersAddresses(AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
                                     nullptr, reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()), &bufLen);
    if (ret == ERROR_BUFFER_OVERFLOW) {
        buf.resize(bufLen);
        ret = GetAdaptersAddresses(AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
                                   nullptr, reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()), &bufLen);
    }
    if (ret != NO_ERROR) return false;

    int bestScore = -1;
    for (auto* a = reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()); a != nullptr; a = a->Next) {
        if (a->OperStatus != IfOperStatusUp) continue;
        if (a->PhysicalAddressLength != 6) continue;
        if (a->IfType == IF_TYPE_SOFTWARE_LOOPBACK || a->IfType == IF_TYPE_TUNNEL) continue;

        std::wstring desc = a->Description ? a->Description : L"";
        std::wstring name = a->FriendlyName ? a->FriendlyName : L"";
        if (containsCaseInsensitive(desc, L"wintun") ||
            containsCaseInsensitive(desc, L"wireguard") ||
            containsCaseInsensitive(desc, L"openvpn") ||
            containsCaseInsensitive(desc, L"sing-box") ||
            containsCaseInsensitive(desc, L"clash") ||
            containsCaseInsensitive(desc, L"virtual") ||
            containsCaseInsensitive(desc, L"vmware") ||
            containsCaseInsensitive(desc, L"hyper-v") ||
            containsCaseInsensitive(desc, L"tailscale") ||
            containsCaseInsensitive(desc, L"zerotier") ||
            containsCaseInsensitive(desc, L"loopback") ||
            containsCaseInsensitive(desc, L"bluetooth")) {
            continue;
        }

        // Skip all-zero MACs
        bool nonZero = false;
        for (int i = 0; i < 6; ++i) if (a->PhysicalAddress[i] != 0) nonZero = true;
        if (!nonZero) continue;

        int score = 10;
        if (a->IfType == IF_TYPE_ETHERNET_CSMACD) score = 90;
        if (a->IfType == IF_TYPE_IEEE80211)       score = 100; // Prefer active Wi-Fi/Ethernet NIC
        if (containsCaseInsensitive(desc, L"rndis") || containsCaseInsensitive(name, L"usb")) score = 20;

        if (score > bestScore) {
            bestScore = score;
            std::memcpy(outMac.data(), a->PhysicalAddress, 6);
            if (outAdapterName) *outAdapterName = wideToUtf8(name);
        }
    }
    return bestScore >= 0;
}

bool SystemStateMonitor::isCapabilityCompatible(const CapabilityHandshakePacket& peer,
                                                uint64_t requiredBit,
                                                std::string& outReason) {
    if (peer.protocol_major != kProtocolMajor) {
        outReason = "Protocol major mismatch (peer v" + std::to_string(peer.protocol_major) +
                    "." + std::to_string(peer.protocol_minor) + ")";
        return false;
    }
    if (requiredBit != 0 && (peer.feature_bitmask & requiredBit) == 0) {
        outReason = "Update SFR on both devices to enable this feature";
        return false;
    }
    return true;
}

void SystemStateMonitor::workerThreadMain() {
    const HRESULT comHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    const bool didCom = SUCCEEDED(comHr);

    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* micDev = nullptr;
    IMMDevice* spkDev = nullptr;
    IAudioEndpointVolume* micVol = nullptr;
    IAudioEndpointVolume* spkVol = nullptr;
    EndpointVolCallback* micCb = nullptr;
    EndpointVolCallback* spkCb = nullptr;

    if (!dryRun_.load(std::memory_order_acquire) && (didCom || comHr == RPC_E_CHANGED_MODE)) {
        if (SUCCEEDED(CoCreateInstance(kClsidMMDevEnum, nullptr, CLSCTX_ALL,
                                       kIidMMDevEnum, reinterpret_cast<void**>(&enumerator))) && enumerator) {
            // 1. Register event-driven Core Audio callback on default Microphone
            if (FAILED(enumerator->GetDefaultAudioEndpoint(eCapture, eCommunications, &micDev)) || !micDev) {
                enumerator->GetDefaultAudioEndpoint(eCapture, eConsole, &micDev);
            }
            if (micDev && SUCCEEDED(micDev->Activate(kIidAudioEpVol, CLSCTX_ALL, nullptr,
                                                     reinterpret_cast<void**>(&micVol))) && micVol) {
                BOOL m = FALSE;
                if (SUCCEEDED(micVol->GetMute(&m))) {
                    std::lock_guard<std::mutex> lk(mtx_);
                    micMuted_ = m ? 1 : 0;
                }
                micCb = new EndpointVolCallback([this](bool muted, uint8_t) {
                    {
                        std::lock_guard<std::mutex> lk(mtx_);
                        micMuted_ = muted ? 1 : 0;
                    }
                    dirty_.store(true, std::memory_order_release);
                });
                const HRESULT rHr = micVol->RegisterControlChangeNotify(micCb);
                if (FAILED(rHr)) DiagLog::instance().logHresult("COREAUDIO", "Mic RegisterControlChangeNotify", rHr);
            }

            // 2. Register event-driven Core Audio callback on default Speaker
            if (SUCCEEDED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &spkDev)) && spkDev) {
                if (SUCCEEDED(spkDev->Activate(kIidAudioEpVol, CLSCTX_ALL, nullptr,
                                               reinterpret_cast<void**>(&spkVol))) && spkVol) {
                    BOOL m = FALSE;
                    float sc = 1.0f;
                    if (SUCCEEDED(spkVol->GetMute(&m)) && SUCCEEDED(spkVol->GetMasterVolumeLevelScalar(&sc))) {
                        std::lock_guard<std::mutex> lk(mtx_);
                        speakerMuted_  = m ? 1 : 0;
                        speakerVolPct_ = static_cast<uint8_t>(std::clamp(static_cast<int>(std::lround(sc * 100.0f)), 0, 100));
                    }
                    spkCb = new EndpointVolCallback([this](bool muted, uint8_t pct) {
                        {
                            std::lock_guard<std::mutex> lk(mtx_);
                            speakerMuted_  = muted ? 1 : 0;
                            speakerVolPct_ = pct;
                        }
                        dirty_.store(true, std::memory_order_release);
                    });
                    const HRESULT rHr = spkVol->RegisterControlChangeNotify(spkCb);
                    if (FAILED(rHr)) DiagLog::instance().logHresult("COREAUDIO", "Speaker RegisterControlChangeNotify", rHr);
                }
            }
        }
    }

    uint64_t lastSlowPollMs = 0;
    uint64_t lastSleepBroadcastMs = 0;

    while (running_.load(std::memory_order_acquire)) {
        const uint64_t nowMs = nowMsMonotonic();

        // Check Sleep Timer countdown & 60s warning every 250ms
        bool shouldExecuteSleep = false;
        bool execShutdown = false;
        bool fire60sAlert = false;
        uint16_t remForAlert = 0;
        AlertCb alertCopy;

        {
            std::lock_guard<std::mutex> lk(mtx_);
            const auto st = sleepTimer_.tick(nowMs);
            if (st.active) {
                if (nowMs - lastSleepBroadcastMs >= 1000ULL) {
                    lastSleepBroadcastMs = nowMs;
                    dirty_.store(true, std::memory_order_release);
                }
                if (st.warning60s && !warned60sSent_) {
                    warned60sSent_ = true;
                    fire60sAlert   = true;
                    remForAlert    = st.remainingSec;
                    alertCopy      = alertCb_;
                    dirty_.store(true, std::memory_order_release);
                }
            }
            if (st.expiredNow) {
                shouldExecuteSleep = true;
                execShutdown       = st.shutdownMode;
                warned60sSent_     = false;
                dirty_.store(true, std::memory_order_release);
            }
        }

        if (fire60sAlert && alertCopy) {
            alertCopy("sleep_warn_60", 2, "PC entering sleep in " + std::to_string(remForAlert) + "s — click Cancel");
        }
        if (shouldExecuteSleep && !dryRun_.load(std::memory_order_acquire)) {
            executePowerAction(execShutdown);
        }

        // Slow non-intrusive refresh of media title & power plan every 1500ms
        if (nowMs - lastSlowPollMs >= 1500ULL) {
            lastSlowPollMs = nowMs;
            pollSlowState(nowMs);
        }

        if (dirty_.exchange(false, std::memory_order_acq_rel)) {
            emitBroadcastIfChanged(true);
        }

        Sleep(120);
    }

    if (micVol && micCb) micVol->UnregisterControlChangeNotify(micCb);
    if (spkVol && spkCb) spkVol->UnregisterControlChangeNotify(spkCb);
    if (micCb) micCb->Release();
    if (spkCb) spkCb->Release();
    if (micVol) micVol->Release();
    if (spkVol) spkVol->Release();
    if (micDev) micDev->Release();
    if (spkDev) spkDev->Release();
    if (enumerator) enumerator->Release();
    if (didCom) CoUninitialize();
}

void SystemStateMonitor::pollSlowState(uint64_t) {
    if (dryRun_.load(std::memory_order_acquire)) return;

    std::string planLabel;
    const uint8_t planId = queryWindowsPowerPlan(planLabel);

    MediaProbeCtx mctx;
    EnumWindows(enumMediaWindowProc, reinterpret_cast<LPARAM>(&mctx));
    if (mctx.title.size() > 63) mctx.title.resize(63);

    bool changed = false;
    {
        std::lock_guard<std::mutex> lk(mtx_);
        if (powerPlanId_ != planId || customStatus_ != planLabel) {
            powerPlanId_  = planId;
            customStatus_ = planLabel;
            changed = true;
        }
        const uint8_t nextPlaying = mctx.playing ? 1 : 0;
        if (mediaPlaying_ != nextPlaying || mediaTitle_ != mctx.title) {
            mediaPlaying_ = nextPlaying;
            mediaTitle_   = mctx.title;
            changed = true;
        }
    }
    if (changed) {
        dirty_.store(true, std::memory_order_release);
    }
}

void SystemStateMonitor::emitBroadcastIfChanged(bool force) {
    if (!force) return;
    StateBroadcastCb cb;
    {
        std::lock_guard<std::mutex> lk(mtx_);
        cb = broadcastCb_;
    }
    if (!cb) return;
    const SystemStatePacket pkt = buildSnapshotPacket(0);
    cb(pkt);
}

void SystemStateMonitor::executePowerAction(bool shutdownMode) {
    if (shutdownMode) {
        // Requires SeShutdownPrivilege; cleanly fall back to Suspend if denied
        HANDLE hTok = nullptr;
        if (OpenProcessToken(GetCurrentProcess(), TOKEN_ADJUST_PRIVILEGES | TOKEN_QUERY, &hTok)) {
            TOKEN_PRIVILEGES tp = {};
            if (LookupPrivilegeValueW(nullptr, SE_SHUTDOWN_NAME, &tp.Privileges[0].Luid)) {
                tp.PrivilegeCount = 1;
                tp.Privileges[0].Attributes = SE_PRIVILEGE_ENABLED;
                AdjustTokenPrivileges(hTok, FALSE, &tp, 0, nullptr, nullptr);
            }
            CloseHandle(hTok);
        }
        if (ExitWindowsEx(EWX_SHUTDOWN | EWX_POWEROFF, SHTDN_REASON_MINOR_OTHER)) return;
    }

    using SetSuspendStateFn = BOOLEAN(WINAPI*)(BOOLEAN, BOOLEAN, BOOLEAN);
    if (HMODULE hPowr = LoadLibraryW(L"powrprof.dll")) {
        void* rawSym = reinterpret_cast<void*>(GetProcAddress(hPowr, "SetSuspendState"));
        auto fn = reinterpret_cast<SetSuspendStateFn>(rawSym);
        if (fn) {
            if (!fn(FALSE, FALSE, FALSE)) {
                DiagLog::instance().log("POWER", "SetSuspendState returned FALSE err=" + std::to_string(GetLastError()));
            }
        }
        FreeLibrary(hPowr);
    }
}

} // namespace apexpad
