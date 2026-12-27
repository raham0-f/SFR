#include "media_handler.h"
#include "diag_log.h"

#include <endpointvolume.h>
#include <mmdeviceapi.h>
#include <objbase.h>

#include <algorithm>
#include <cmath>

namespace apexpad {

namespace {

// Explicit canonical Windows Core Audio COM GUIDs (avoids MinGW uuid lib discrepancies)
constexpr CLSID kClsidMMDeviceEnumerator = {
    0xBCDE0395, 0xE52F, 0x467C, {0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E}
};
constexpr IID kIidIMMDeviceEnumerator = {
    0xA95664D2, 0x9614, 0x4F35, {0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6}
};
constexpr IID kIidIAudioEndpointVolume = {
    0x5CDF2C82, 0x841E, 0x4546, {0x97, 0x22, 0x0C, 0xF7, 0x40, 0x78, 0x22, 0x9A}
};

// RAII COM apartment guard — safely handles S_OK, S_FALSE, and RPC_E_CHANGED_MODE!
struct ComScope {
    HRESULT hr = E_FAIL;
    bool    shouldUninit = false;
    bool    usable = false;

    ComScope() noexcept {
        hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        if (SUCCEEDED(hr)) {
            shouldUninit = true;
            usable = true;
        } else if (hr == RPC_E_CHANGED_MODE) {
            // Thread is already STA (e.g. Win32 UI thread): Core Audio COM still works cleanly!
            shouldUninit = false;
            usable = true;
        } else {
            DiagLog::instance().logHresult("COREAUDIO", "CoInitializeEx", hr);
        }
    }
    ~ComScope() {
        if (shouldUninit) {
            CoUninitialize();
        }
    }
    ComScope(const ComScope&) = delete;
    ComScope& operator=(const ComScope&) = delete;
};

template <typename T>
struct ComPtr {
    T* p = nullptr;
    ComPtr() = default;
    ~ComPtr() { reset(); }
    ComPtr(const ComPtr&) = delete;
    ComPtr& operator=(const ComPtr&) = delete;
    void reset() noexcept {
        if (p) {
            p->Release();
            p = nullptr;
        }
    }
    T** put() noexcept {
        reset();
        return &p;
    }
    T* operator->() const noexcept { return p; }
    explicit operator bool() const noexcept { return p != nullptr; }
};

INPUT makeVkScanInput(uint16_t vk, bool extended, bool isUp) noexcept {
    INPUT in = {};
    in.type       = INPUT_KEYBOARD;
    in.ki.wVk     = vk;
    in.ki.wScan   = static_cast<WORD>(MapVirtualKeyW(vk, MAPVK_VK_TO_VSC));
    in.ki.dwFlags = (extended ? KEYEVENTF_EXTENDEDKEY : 0u) | (isUp ? KEYEVENTF_KEYUP : 0u);
    return in;
}

INPUT makePureScanInput(uint16_t scan, bool extended, bool isUp) noexcept {
    INPUT in = {};
    in.type       = INPUT_KEYBOARD;
    in.ki.wVk     = 0;
    in.ki.wScan   = scan;
    in.ki.dwFlags = KEYEVENTF_SCANCODE | (extended ? KEYEVENTF_EXTENDEDKEY : 0u) | (isUp ? KEYEVENTF_KEYUP : 0u);
    return in;
}

bool createEnumerator(ComPtr<IMMDeviceEnumerator>& outEnum) noexcept {
    const HRESULT hr = CoCreateInstance(
        kClsidMMDeviceEnumerator, nullptr, CLSCTX_ALL,
        kIidIMMDeviceEnumerator, reinterpret_cast<void**>(outEnum.put()));
    if (FAILED(hr) || !outEnum) {
        DiagLog::instance().logHresult("COREAUDIO", "CoCreateInstance(MMDeviceEnumerator)", hr);
        return false;
    }
    return true;
}

bool activateEndpointVolume(IMMDevice* dev, ComPtr<IAudioEndpointVolume>& outVol) noexcept {
    if (!dev) return false;
    const HRESULT hr = dev->Activate(
        kIidIAudioEndpointVolume, CLSCTX_ALL, nullptr,
        reinterpret_cast<void**>(outVol.put()));
    if (FAILED(hr) || !outVol) {
        DiagLog::instance().logHresult("COREAUDIO", "IMMDevice::Activate(IAudioEndpointVolume)", hr);
        return false;
    }
    return true;
}

bool getDefaultMicEndpoint(IMMDeviceEnumerator* enumerator, ComPtr<IMMDevice>& outDev) noexcept {
    if (!enumerator) return false;
    // Prefer Communications mic (Discord/Zoom/Teams/Games), fall back to Console default mic
    HRESULT hr = enumerator->GetDefaultAudioEndpoint(eCapture, eCommunications, outDev.put());
    if (FAILED(hr) || !outDev) {
        hr = enumerator->GetDefaultAudioEndpoint(eCapture, eConsole, outDev.put());
    }
    return SUCCEEDED(hr) && static_cast<bool>(outDev);
}

} // namespace

bool MediaHandler::checkDuplicateLocked(uint8_t clientId, uint16_t seqNum, uint64_t nowMs) noexcept {
    if (clientId == 0) return false;
    ClientRemoteState* st = nullptr;
    for (auto& c : clients_) {
        if (c.active && c.clientId == clientId) {
            st = &c;
            break;
        }
    }
    if (!st) {
        for (auto& c : clients_) {
            if (!c.active) {
                st = &c;
                break;
            }
        }
        if (!st) st = &clients_[0];
        *st = ClientRemoteState{};
        st->active   = true;
        st->clientId = clientId;
    }

    if (nowMs < st->lastMs || (nowMs - st->lastMs) > 2000) {
        st->head  = 0;
        st->count = 0;
    } else {
        for (uint8_t i = 0; i < st->count; ++i) {
            if (st->seenSeqs[i] == seqNum) {
                return true;
            }
        }
    }

    st->seenSeqs[st->head] = seqNum;
    st->head = static_cast<uint8_t>((st->head + 1u) % kDedupSize);
    if (st->count < kDedupSize) ++st->count;
    st->lastMs = nowMs;
    return false;
}

bool MediaHandler::injectBatch(const INPUT* inputs, UINT count, bool& outUipiBlocked) noexcept {
    outUipiBlocked = false;
    if (count == 0 || !inputs) return false;
    if (dryRun_) {
        if (simulateUipiFailure_) {
            outUipiBlocked = true;
            ++uipiBlockedCount_;
            ++failedActionsCount_;
            if (uipiBlockedCb_) uipiBlockedCb_();
            return false;
        }
        return true;
    }
    const UINT sent = SendInput(count, const_cast<INPUT*>(inputs), sizeof(INPUT));
    if (sent != count) {
        const DWORD err = GetLastError();
        outUipiBlocked = (sent == 0);
        ++uipiBlockedCount_;
        ++failedActionsCount_;
        DiagLog::instance().log("INPUT", "Remote SendInput partial/blocked: sent=" +
                                std::to_string(sent) + "/" + std::to_string(count) +
                                " err=" + std::to_string(err));
        if (uipiBlockedCb_) uipiBlockedCb_();
        return false;
    }
    return true;
}

bool MediaHandler::tapVk(uint16_t vk, bool extended, bool& outUipiBlocked) noexcept {
    INPUT pair[2] = {makeVkScanInput(vk, extended, false), makeVkScanInput(vk, extended, true)};
    return injectBatch(pair, 2, outUipiBlocked);
}

bool MediaHandler::tapScan(uint16_t scanCode, bool extended, bool& outUipiBlocked) noexcept {
    INPUT pair[2] = {makePureScanInput(scanCode, extended, false), makePureScanInput(scanCode, extended, true)};
    return injectBatch(pair, 2, outUipiBlocked);
}

bool MediaHandler::tapWinCombo(uint16_t modVk2, uint16_t keyVk, bool& outUipiBlocked) noexcept {
    // Windows Explorer/Shell strictly requires VK_LWIN + KEYEVENTF_EXTENDEDKEY (with MapVirtualKey scan code)
    INPUT batch[6] = {};
    UINT n = 0;
    batch[n++] = makeVkScanInput(VK_LWIN, true, false);
    if (modVk2 != 0) batch[n++] = makeVkScanInput(modVk2, false, false);
    batch[n++] = makeVkScanInput(keyVk, false, false);
    batch[n++] = makeVkScanInput(keyVk, false, true);
    if (modVk2 != 0) batch[n++] = makeVkScanInput(modVk2, false, true);
    batch[n++] = makeVkScanInput(VK_LWIN, true, true);
    return injectBatch(batch, n, outUipiBlocked);
}

bool MediaHandler::queryDefaultMicMute(bool& outMuted) noexcept {
    if (dryRun_) {
        outMuted = dryRunMicMuted_;
        return true;
    }
    ComScope com;
    if (!com.usable) return false;

    ComPtr<IMMDeviceEnumerator> enumerator;
    if (!createEnumerator(enumerator)) return false;

    ComPtr<IMMDevice> dev;
    if (!getDefaultMicEndpoint(enumerator.p, dev)) return false;

    ComPtr<IAudioEndpointVolume> epVol;
    if (!activateEndpointVolume(dev.p, epVol)) return false;

    BOOL muted = FALSE;
    const HRESULT hr = epVol->GetMute(&muted);
    if (FAILED(hr)) {
        DiagLog::instance().logHresult("COREAUDIO", "Mic GetMute", hr);
        return false;
    }
    outMuted = (muted != FALSE);
    return true;
}

bool MediaHandler::toggleDefaultMicMute(bool& outNewMuted) noexcept {
    if (dryRun_) {
        dryRunMicMuted_ = !dryRunMicMuted_;
        outNewMuted     = dryRunMicMuted_;
        return true;
    }
    ComScope com;
    if (!com.usable) return false;

    ComPtr<IMMDeviceEnumerator> enumerator;
    if (!createEnumerator(enumerator)) return false;

    // 1. Read authoritative mute state from default Communications (fallback Console) capture device
    ComPtr<IMMDevice> primaryMic;
    if (!getDefaultMicEndpoint(enumerator.p, primaryMic)) {
        DiagLog::instance().log("COREAUDIO", "No active default capture endpoint found for Mic Mute");
        return false;
    }
    ComPtr<IAudioEndpointVolume> primaryVol;
    if (!activateEndpointVolume(primaryMic.p, primaryVol)) return false;

    BOOL curMuted = FALSE;
    HRESULT hr = primaryVol->GetMute(&curMuted);
    if (FAILED(hr)) {
        DiagLog::instance().logHresult("COREAUDIO", "Primary Mic GetMute", hr);
        return false;
    }
    const BOOL targetMute = (curMuted == FALSE) ? TRUE : FALSE;

    // 2. Apply SetMute across ALL active capture endpoints (so Discord, Games, Browser & OS stay in sync!)
    int toggledCount = 0;
    ComPtr<IMMDeviceCollection> collection;
    hr = enumerator->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, collection.put());
    if (SUCCEEDED(hr) && collection) {
        UINT count = 0;
        if (SUCCEEDED(collection->GetCount(&count))) {
            for (UINT i = 0; i < count; ++i) {
                ComPtr<IMMDevice> item;
                if (SUCCEEDED(collection->Item(i, item.put())) && item) {
                    ComPtr<IAudioEndpointVolume> vol;
                    if (activateEndpointVolume(item.p, vol)) {
                        const HRESULT setHr = vol->SetMute(targetMute, nullptr);
                        if (SUCCEEDED(setHr)) {
                            ++toggledCount;
                        } else {
                            DiagLog::instance().logHresult("COREAUDIO", "CaptureEndpoint SetMute", setHr);
                        }
                    }
                }
            }
        }
    }

    // Also explicitly ensure both default eConsole & eCommunications endpoints got the mute update
    const ERole roles[2] = {eCommunications, eConsole};
    for (ERole r : roles) {
        ComPtr<IMMDevice> roleDev;
        if (SUCCEEDED(enumerator->GetDefaultAudioEndpoint(eCapture, r, roleDev.put())) && roleDev) {
            ComPtr<IAudioEndpointVolume> vol;
            if (activateEndpointVolume(roleDev.p, vol)) {
                if (SUCCEEDED(vol->SetMute(targetMute, nullptr))) {
                    ++toggledCount;
                }
            }
        }
    }

    // 3. Mandatory Read-Back Verification from primary default mic!
    BOOL verifiedMuted = FALSE;
    hr = primaryVol->GetMute(&verifiedMuted);
    if (FAILED(hr)) {
        DiagLog::instance().logHresult("COREAUDIO", "Mic Read-Back GetMute", hr);
        return false;
    }
    outNewMuted = (verifiedMuted != FALSE);
    const bool matchedTarget = (verifiedMuted == targetMute);
    if (!matchedTarget || toggledCount == 0) {
        DiagLog::instance().log("COREAUDIO", "Mic Mute read-back mismatch (target=" +
                                std::to_string(targetMute) + " actual=" + std::to_string(verifiedMuted) + ")");
        return false;
    }
    return true;
}

bool MediaHandler::queryDefaultSpeakerState(bool& outMuted, uint8_t& outVolumePct) noexcept {
    if (dryRun_) {
        outMuted     = dryRunSpeakerMuted_;
        outVolumePct = dryRunSpeakerVolPct_;
        return true;
    }
    ComScope com;
    if (!com.usable) return false;

    ComPtr<IMMDeviceEnumerator> enumerator;
    if (!createEnumerator(enumerator)) return false;

    ComPtr<IMMDevice> dev;
    HRESULT hr = enumerator->GetDefaultAudioEndpoint(eRender, eConsole, dev.put());
    if (FAILED(hr) || !dev) return false;

    ComPtr<IAudioEndpointVolume> epVol;
    if (!activateEndpointVolume(dev.p, epVol)) return false;

    BOOL muted = FALSE;
    float scalar = 0.0f;
    if (FAILED(epVol->GetMute(&muted))) return false;
    if (FAILED(epVol->GetMasterVolumeLevelScalar(&scalar))) return false;
    outMuted     = (muted != FALSE);
    outVolumePct = static_cast<uint8_t>(std::clamp(static_cast<int>(std::lround(scalar * 100.0f)), 0, 100));
    return true;
}

bool MediaHandler::adjustDefaultSpeakerVolume(float deltaScalar, uint8_t& outVolumePct, bool& outMuted) noexcept {
    if (dryRun_) {
        const int next = std::clamp(static_cast<int>(dryRunSpeakerVolPct_) + static_cast<int>(std::lround(deltaScalar * 100.0f)), 0, 100);
        dryRunSpeakerVolPct_ = static_cast<uint8_t>(next);
        if (deltaScalar > 0.0f && dryRunSpeakerMuted_) dryRunSpeakerMuted_ = false;
        outVolumePct = dryRunSpeakerVolPct_;
        outMuted     = dryRunSpeakerMuted_;
        return true;
    }
    ComScope com;
    if (!com.usable) return false;

    ComPtr<IMMDeviceEnumerator> enumerator;
    if (!createEnumerator(enumerator)) return false;

    ComPtr<IMMDevice> dev;
    if (FAILED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, dev.put())) || !dev) return false;

    ComPtr<IAudioEndpointVolume> epVol;
    if (!activateEndpointVolume(dev.p, epVol)) return false;

    float cur = 0.0f;
    if (FAILED(epVol->GetMasterVolumeLevelScalar(&cur))) return false;
    const float target = std::clamp(cur + deltaScalar, 0.0f, 1.0f);
    HRESULT hr = epVol->SetMasterVolumeLevelScalar(target, nullptr);
    if (FAILED(hr)) {
        DiagLog::instance().logHresult("COREAUDIO", "Speaker SetMasterVolumeLevelScalar", hr);
        return false;
    }
    if (deltaScalar > 0.0f) {
        BOOL wasMuted = FALSE;
        if (SUCCEEDED(epVol->GetMute(&wasMuted)) && wasMuted) {
            epVol->SetMute(FALSE, nullptr);
        }
    }
    float verified = target;
    BOOL m = FALSE;
    epVol->GetMasterVolumeLevelScalar(&verified);
    epVol->GetMute(&m);
    outVolumePct = static_cast<uint8_t>(std::clamp(static_cast<int>(std::lround(verified * 100.0f)), 0, 100));
    outMuted     = (m != FALSE);
    return true;
}

bool MediaHandler::toggleDefaultSpeakerMute(bool& outNewMuted, uint8_t& outVolumePct) noexcept {
    if (dryRun_) {
        dryRunSpeakerMuted_ = !dryRunSpeakerMuted_;
        outNewMuted  = dryRunSpeakerMuted_;
        outVolumePct = dryRunSpeakerVolPct_;
        return true;
    }
    ComScope com;
    if (!com.usable) return false;

    ComPtr<IMMDeviceEnumerator> enumerator;
    if (!createEnumerator(enumerator)) return false;

    ComPtr<IMMDevice> dev;
    if (FAILED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, dev.put())) || !dev) return false;

    ComPtr<IAudioEndpointVolume> epVol;
    if (!activateEndpointVolume(dev.p, epVol)) return false;

    BOOL cur = FALSE;
    if (FAILED(epVol->GetMute(&cur))) return false;
    const BOOL target = (cur == FALSE) ? TRUE : FALSE;
    HRESULT hr = epVol->SetMute(target, nullptr);
    if (FAILED(hr)) {
        DiagLog::instance().logHresult("COREAUDIO", "Speaker SetMute", hr);
        return false;
    }
    BOOL verified = FALSE;
    float scalar = 0.0f;
    if (FAILED(epVol->GetMute(&verified))) return false;
    epVol->GetMasterVolumeLevelScalar(&scalar);
    outNewMuted  = (verified != FALSE);
    outVolumePct = static_cast<uint8_t>(std::clamp(static_cast<int>(std::lround(scalar * 100.0f)), 0, 100));
    return verified == target;
}

uint8_t MediaHandler::buildAudioStateFlags() noexcept {
    uint8_t flags = 0;
    bool micMuted = false;
    if (queryDefaultMicMute(micMuted)) {
        flags |= static_cast<uint8_t>(kRemoteStateMicValid | (micMuted ? kRemoteStateMicMuted : 0u));
    }
    bool spkMuted = false;
    uint8_t spkVol = 0;
    if (queryDefaultSpeakerState(spkMuted, spkVol)) {
        flags |= static_cast<uint8_t>(kRemoteStateSpeakerValid | (spkMuted ? kRemoteStateSpeakerMuted : 0u));
    }
    return flags;
}

void MediaHandler::handlePacket(const RemoteActionPacket& pkt,
                                uint64_t nowMs,
                                uint8_t& outReplyStateFlags,
                                bool& outWasDuplicate) noexcept {
    std::function<void()> notifyStateCb;
    OsdNotifyCallback     osdNotify;
    bool                  emitOsd        = false;
    OsdEventKind          osdKind        = OsdEventKind::MicMute;
    bool                  osdMuted       = false;
    uint8_t               osdVolPct      = 0;
    {
        std::lock_guard<std::mutex> lk(mtx_);
        outWasDuplicate    = false;
        outReplyStateFlags = 0;

        if (pkt.action_id == kRemoteQueryMicState) {
            outReplyStateFlags = buildAudioStateFlags();
            return;
        }

        if (checkDuplicateLocked(pkt.client_id, pkt.seq_num, nowMs)) {
            outWasDuplicate    = true;
            outReplyStateFlags = buildAudioStateFlags();
            return;
        }

        lastActionId_ = pkt.action_id;
        ++executedCount_;

        bool ok = true;
        bool uipiBlocked = false;
        bool stateMutated = false;

        auto executeVolumeWithNativeOsdFirst = [&](uint16_t vk, int dirSign /* +1, -1, 0=mute */) {
            bool beforeMuted = false;
            uint8_t beforeVol = 0;
            const bool hadBefore = queryDefaultSpeakerState(beforeMuted, beforeVol);

            // 1. Dispatch real hardware media key via SendInput FIRST so Windows 11 shows its native Volume OSD!
            bool sendUipi = false;
            const bool sendOk = tapVk(vk, true, sendUipi);
            if (sendOk) {
                ++volumeSendInputCount_;
            }

            bool needCoreAudioFallback = !sendOk;
            if (dryRun_) {
                // In dry-run tests, simulate hardware key effect when SendInput wasn't UIPI-blocked
                if (sendOk) {
                    if (dirSign > 0) {
                        dryRunSpeakerVolPct_ = static_cast<uint8_t>(std::min<int>(dryRunSpeakerVolPct_ + 2, 100));
                        dryRunSpeakerMuted_  = false;
                    } else if (dirSign < 0) {
                        dryRunSpeakerVolPct_ = static_cast<uint8_t>(std::max<int>(static_cast<int>(dryRunSpeakerVolPct_) - 2, 0));
                    } else {
                        dryRunSpeakerMuted_ = !dryRunSpeakerMuted_;
                    }
                    ok = true;
                    stateMutated = true;
                    return;
                }
            } else if (sendOk && hadBefore) {
                // 2. Verify via IAudioEndpointVolume after brief ~15ms OS volume dispatch window
                Sleep(15);
                bool afterMuted = beforeMuted;
                uint8_t afterVol = beforeVol;
                if (queryDefaultSpeakerState(afterMuted, afterVol)) {
                    const bool changed = (afterMuted != beforeMuted) || (afterVol != beforeVol);
                    const bool atUpperBoundary = (dirSign > 0 && beforeVol >= 100 && !beforeMuted);
                    const bool atLowerBoundary = (dirSign < 0 && beforeVol == 0);
                    if (!changed && !atUpperBoundary && !atLowerBoundary) {
                        // Foreground elevated window likely swallowed SendInput via UIPI — fallback to Core Audio!
                        needCoreAudioFallback = true;
                    }
                }
            }

            if (needCoreAudioFallback) {
                uint8_t vol = 0;
                bool spkMuted = false;
                bool caOk = false;
                if (dirSign > 0) caOk = adjustDefaultSpeakerVolume(+0.04f, vol, spkMuted);
                else if (dirSign < 0) caOk = adjustDefaultSpeakerVolume(-0.04f, vol, spkMuted);
                else caOk = toggleDefaultSpeakerMute(spkMuted, vol);

                if (caOk) {
                    ++volumeCoreAudioFallbackCount_;
                    ok = true;
                    uipiBlocked = false; // Handled cleanly via Core Audio + SFR OSD fallback
                    stateMutated = true;
                    emitOsd   = true;
                    osdKind   = OsdEventKind::VolumeFallback;
                    osdMuted  = spkMuted;
                    osdVolPct = vol;
                    osdNotify = osdCb_;
                } else {
                    ok = false;
                    uipiBlocked = sendUipi;
                }
            } else {
                ok = true;
                stateMutated = true;
            }
        };

        switch (pkt.action_id) {
            case kRemoteVolUp:
                executeVolumeWithNativeOsdFirst(VK_VOLUME_UP, +1);
                break;
            case kRemoteVolDown:
                executeVolumeWithNativeOsdFirst(VK_VOLUME_DOWN, -1);
                break;
            case kRemoteVolMute:
                executeVolumeWithNativeOsdFirst(VK_VOLUME_MUTE, 0);
                break;
            case kRemoteMediaPlayPause:
                ok = tapVk(VK_MEDIA_PLAY_PAUSE, true, uipiBlocked);
                stateMutated = ok;
                break;
            case kRemoteMediaNext:
                ok = tapVk(VK_MEDIA_NEXT_TRACK, true, uipiBlocked);
                stateMutated = ok;
                break;
            case kRemoteMediaPrev:
                ok = tapVk(VK_MEDIA_PREV_TRACK, true, uipiBlocked);
                stateMutated = ok;
                break;
            case kRemoteMediaStop:
                ok = tapVk(VK_MEDIA_STOP, true, uipiBlocked);
                stateMutated = ok;
                break;

            case kRemoteMicMuteToggle: {
                bool nowMuted = false;
                ok = toggleDefaultMicMute(nowMuted);
                stateMutated = ok;
                if (ok) {
                    emitOsd   = true;
                    osdKind   = OsdEventKind::MicMute;
                    osdMuted  = nowMuted;
                    osdVolPct = 0;
                    osdNotify = osdCb_;
                } else {
                    ++failedActionsCount_;
                }
                break;
            }

            // Presentation controls (PowerPoint / PDF / Google Slides / LibreOffice)
            case kRemoteSlideNext:         ok = tapVk(VK_RIGHT, true, uipiBlocked);  break;
            case kRemoteSlidePrev:         ok = tapVk(VK_LEFT, true, uipiBlocked);   break;
            case kRemoteSlideStart:        ok = tapVk(VK_F5, false, uipiBlocked);    break;
            case kRemoteSlideStartCurrent: {
                INPUT batch[4] = {
                    makeVkScanInput(VK_LSHIFT, false, false),
                    makeVkScanInput(VK_F5, false, false),
                    makeVkScanInput(VK_F5, false, true),
                    makeVkScanInput(VK_LSHIFT, false, true)
                };
                ok = injectBatch(batch, 4, uipiBlocked);
                break;
            }
            case kRemoteSlideExit:         ok = tapVk(VK_ESCAPE, false, uipiBlocked); break;
            case kRemoteSlideBlackScreen:  ok = tapVk('B', false, uipiBlocked);       break;

            // System Quick Actions (real VK_LWIN + EXTENDEDKEY for Explorer/Shell!)
            case kRemoteScreenshotClip:
                ok = tapWinCombo(VK_LSHIFT, 'S', uipiBlocked); // Win + Shift + S
                break;
            case kRemoteLockPc:
                if (!dryRun_) {
                    ok = (LockWorkStation() != FALSE);
                    if (!ok) {
                        ++failedActionsCount_;
                        DiagLog::instance().log("SYSTEM", "LockWorkStation failed err=" + std::to_string(GetLastError()));
                    }
                }
                break;
            case kRemoteToggleDesktop:
                ok = tapWinCombo(0, 'D', uipiBlocked); // Win + D
                break;
            default:
                ok = false;
                break;
        }

        outReplyStateFlags = buildAudioStateFlags();
        if (!ok) {
            outReplyStateFlags |= kRemoteStateActionFailed;
            if (uipiBlocked) outReplyStateFlags |= kRemoteStateUipiBlocked;
        }
        if (stateMutated) {
            notifyStateCb = stateChangedCb_;
        }
    }

    if (emitOsd && osdNotify) {
        osdNotify(osdKind, osdMuted, osdVolPct);
    }
    if (notifyStateCb) {
        notifyStateCb();
    }
}

} // namespace apexpad
