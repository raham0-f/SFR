#pragma once

#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <array>
#include <cstdint>
#include <functional>
#include <mutex>

namespace apexpad {

// ============================================================================
// Hardened Media, Native Volume OSD + Core Audio Mic/Speaker & Presentation Handler (v2.8.1)
//  - RAII COM initialization (`COINIT_MULTITHREADED`, handling `RPC_E_CHANGED_MODE`).
//  - Volume Up / Down / Mute dispatches hardware `SendInput` (`VK_VOLUME_*`) FIRST so
//    Windows 11's official native Volume OSD flyout animates cleanly, verifies via
//    `IAudioEndpointVolume`, and falls back to Core Audio + SFR OSD ONLY if UIPI blocks it!
//  - Microphone Mute toggles ALL `DEVICE_STATE_ACTIVE` `eCapture` endpoints PLUS
//    default `eConsole` & `eCommunications` roles with immediate `GetMute` read-back
//    and triggers the sleek click-through SFR Mic Mute HUD!
//  - Proper `wVk` + `MapVirtualKeyW` scan codes + `KEYEVENTF_EXTENDEDKEY` for Win+Shift+S,
//    Win+D, Media keys, and Slideshow keys, returning explicit failure / UIPI bits on error.
// ============================================================================
class MediaHandler {
public:
    enum class OsdEventKind : uint8_t {
        MicMute        = 0,
        VolumeFallback = 1
    };
    using OsdNotifyCallback = std::function<void(OsdEventKind kind, bool muted, uint8_t volumePct)>;

    MediaHandler() = default;

    void setDryRun(bool dryRun) noexcept { dryRun_ = dryRun; }
    bool isDryRun() const noexcept { return dryRun_; }
    void setUipiBlockedCallback(std::function<void()> cb) {
        std::lock_guard<std::mutex> lk(mtx_);
        uipiBlockedCb_ = std::move(cb);
    }
    void setStateChangedCallback(std::function<void()> cb) {
        std::lock_guard<std::mutex> lk(mtx_);
        stateChangedCb_ = std::move(cb);
    }
    void setOsdCallback(OsdNotifyCallback cb) {
        std::lock_guard<std::mutex> lk(mtx_);
        osdCb_ = std::move(cb);
    }

    // Processes an incoming 0x08 RemoteActionPacket and populates verified state & error flags.
    void handlePacket(const RemoteActionPacket& pkt,
                      uint64_t nowMs,
                      uint8_t& outReplyStateFlags,
                      bool& outWasDuplicate) noexcept;

    bool queryDefaultMicMute(bool& outMuted) noexcept;
    bool toggleDefaultMicMute(bool& outNewMuted) noexcept;
    bool queryDefaultSpeakerState(bool& outMuted, uint8_t& outVolumePct) noexcept;
    bool adjustDefaultSpeakerVolume(float deltaScalar, uint8_t& outVolumePct, bool& outMuted) noexcept;
    bool toggleDefaultSpeakerMute(bool& outNewMuted, uint8_t& outVolumePct) noexcept;

    uint64_t actionsExecutedCount() const noexcept { return executedCount_; }
    uint64_t uipiBlockedCount() const noexcept { return uipiBlockedCount_; }
    uint64_t failedActionsCount() const noexcept { return failedActionsCount_; }
    uint64_t volumeSendInputCount() const noexcept { return volumeSendInputCount_; }
    uint64_t volumeCoreAudioFallbackCount() const noexcept { return volumeCoreAudioFallbackCount_; }
    uint8_t  lastExecutedActionId() const noexcept { return lastActionId_; }

    // Test hook: simulate UIPI SendInput failure in dry-run unit tests
    void setSimulateUipiFailure(bool sim) noexcept { simulateUipiFailure_ = sim; }

private:
    static constexpr std::size_t kDedupSize = 16;

    struct ClientRemoteState {
        bool     active      = false;
        uint8_t  clientId    = 0;
        uint64_t lastMs      = 0;
        uint8_t  head        = 0;
        uint8_t  count       = 0;
        std::array<uint16_t, kDedupSize> seenSeqs = {};
    };

    bool checkDuplicateLocked(uint8_t clientId, uint16_t seqNum, uint64_t nowMs) noexcept;
    bool injectBatch(const INPUT* inputs, UINT count, bool& outUipiBlocked) noexcept;
    bool tapVk(uint16_t vk, bool extended, bool& outUipiBlocked) noexcept;
    bool tapScan(uint16_t scanCode, bool extended, bool& outUipiBlocked) noexcept;
    bool tapWinCombo(uint16_t modVk2, uint16_t keyVk, bool& outUipiBlocked) noexcept;
    uint8_t buildAudioStateFlags() noexcept;

    mutable std::mutex mtx_;
    std::array<ClientRemoteState, kMaxPlayerSlots> clients_ = {};
    bool                  dryRun_              = false;
    bool                  simulateUipiFailure_ = false;
    bool                  dryRunMicMuted_      = false;
    bool                  dryRunSpeakerMuted_  = false;
    uint8_t               dryRunSpeakerVolPct_ = 65;
    uint64_t              executedCount_               = 0;
    uint64_t              uipiBlockedCount_            = 0;
    uint64_t              failedActionsCount_          = 0;
    uint64_t              volumeSendInputCount_        = 0;
    uint64_t              volumeCoreAudioFallbackCount_= 0;
    uint8_t               lastActionId_                = 0;
    std::function<void()> uipiBlockedCb_;
    std::function<void()> stateChangedCb_;
    OsdNotifyCallback     osdCb_;
};

} // namespace apexpad
