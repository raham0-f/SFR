#pragma once

#include "audio_chime.h"
#include "ima_adpcm.h"
#include "protocol.h"

#include <array>
#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace apexpad {

struct AudioDeviceSnapshot {
    uint8_t               deviceId     = 0; // 0 = PC, 1..4 = Slot P1..P4
    uint8_t               clientId     = 0;
    bool                  connected    = false;
    std::string           displayName;
    AudioParticipantState state        = kAudioStateIdle;
    uint8_t               volumePct    = 100;
    int16_t               syncOffsetMs = 0;
    uint8_t               vuLevelPct   = 0;
    uint16_t              estDelayMs   = 20;
    bool                  drmSilent    = false;
};

// ============================================================================
// Pure, Zero-GC Smooth Auto-Ducking & PTT Voice Overlay Mixer (SFR v2.7)
//  - Ramps ongoing media gain down to ~28% over ~60 ms (2880 samples @ 48 kHz)
//    whenever Push-to-Talk voice frames are active.
//  - Mixes decoded mono PTT voice cleanly onto stereo PCM with int16 clamping
//    (-32768..+32767) and NEVER pauses/flushes/recreates the audio stream.
//  - Smoothly restores media gain back to 100% over ~200 ms (9600 samples)
//    after PTT voice ends.
// ============================================================================
class AutoDuckMixer {
public:
    static constexpr float kDuckFloorGain      = 0.28f; // 28% media gain during intercom
    static constexpr float kDuckDownPerSample  = (1.0f - kDuckFloorGain) / 2880.0f; // ~60 ms @ 48 kHz
    static constexpr float kDuckUpPerSample    = (1.0f - kDuckFloorGain) / 9600.0f; // ~200 ms @ 48 kHz
    static constexpr int   kHoldFramesAfterPtt = 6;     // 60 ms jitter hang before releasing duck

    void reset() noexcept {
        currentGain_   = 1.0f;
        pttHoldFrames_ = 0;
    }

    // Mixes optional mono PTT voice (nullptr when no PTT frame arrived this 10ms tick)
    // onto interleaved stereo PCM (frameCount * 2 int16_t samples) in-place.
    void processStereoFrame(int16_t* stereoPcm,
                            const int16_t* pttMonoOrNull,
                            std::size_t frameCount) noexcept {
        if (!stereoPcm || frameCount == 0) return;

        if (pttMonoOrNull != nullptr) {
            pttHoldFrames_ = kHoldFramesAfterPtt;
        } else if (pttHoldFrames_ > 0) {
            --pttHoldFrames_;
        }

        const bool duckActive = (pttMonoOrNull != nullptr) || (pttHoldFrames_ > 0);
        if (!duckActive && currentGain_ >= 0.9999f) {
            currentGain_ = 1.0f;
            return;
        }

        for (std::size_t i = 0; i < frameCount; ++i) {
            if (duckActive) {
                currentGain_ -= kDuckDownPerSample;
                if (currentGain_ < kDuckFloorGain) currentGain_ = kDuckFloorGain;
            } else {
                currentGain_ += kDuckUpPerSample;
                if (currentGain_ > 1.0f) currentGain_ = 1.0f;
            }

            const int32_t voice = (pttMonoOrNull != nullptr) ? static_cast<int32_t>(pttMonoOrNull[i]) : 0;
            const int32_t l = static_cast<int32_t>(static_cast<float>(stereoPcm[i * 2]) * currentGain_) + voice;
            const int32_t r = static_cast<int32_t>(static_cast<float>(stereoPcm[i * 2 + 1]) * currentGain_) + voice;

            stereoPcm[i * 2]     = clampS16(l);
            stereoPcm[i * 2 + 1] = clampS16(r);
        }
    }

    float currentGain() const noexcept { return currentGain_; }
    bool isDucking() const noexcept { return pttHoldFrames_ > 0 || currentGain_ < 0.999f; }

private:
    static int16_t clampS16(int32_t v) noexcept {
        if (v > 32767) return 32767;
        if (v < -32768) return -32768;
        return static_cast<int16_t>(v);
    }

    float currentGain_   = 1.0f;
    int   pttHoldFrames_ = 0;
};

struct AudioAppSessionInfo {
    uint32_t    pid      = 0;     // 0 = All System Audio
    std::string appName;          // Friendly display name (<=31 chars)
    std::string exeLower;         // Lowercase exe basename for multi-process dedup
    bool        active   = false;
    bool        muted    = false;
};

struct AudioBroadcastSnapshot {
    bool                 broadcastActive         = false;
    uint8_t              referenceSourceId       = kAudioDeviceIdPc; // 0=PC, 1..4=Phone Slot
    bool                 ultraLowLatency20ms     = true;
    bool                 muteLocalSource         = false;
    bool                 drmSilentDetected       = false;
    uint8_t              sourceVuPct             = 0;
    uint64_t             framesSentTotal         = 0;
    std::string          activePttSpeaker;       // v2.7: non-empty while a participant holds PTT
    uint32_t             selectedCapturePid      = 0;    // v2.9: 0 = All System Audio
    std::string          selectedCaptureAppName  = "All System Audio";
    bool                 processLoopbackSupported= false;
    bool                 processFallbackActive   = false;
    std::array<AudioDeviceSnapshot, 5> devices;  // [0]=PC, [1..4]=P1..P4
};

// ============================================================================
// Windows Native WASAPI Multi-Device Headphone Audio Broadcast Engine (SFR v2.6)
//  - Zero external audio/codec libraries (pure Win32 WASAPI + IMA-ADPCM 4-bit 48kHz).
//  - Strict per-device opt-in consent enforced at routing level:
//      Only devices in state `kAudioStateAccepted` receive 0x14 audio frames!
//  - Any device (PC or connected Phone P1..P4) can be selected as Reference Source
//    with explicit source opt-in (`REQUEST_SOURCE` -> `ACCEPT_SOURCE` / `DECLINE_SOURCE`).
//  - Non-blocking atomic fan-out removal + glitch-free procedural Leave Chime
//    (`PARTICIPANT_LEFT_NOTIFY` + additive PCM overlay on WASAPI render).
// ============================================================================
class AudioBroadcastEngine {
public:
    using ControlSender = std::function<void(uint8_t clientId, const AudioControlPacket& pkt)>;
    using FrameSender   = std::function<void(uint8_t clientId, const uint8_t* raw, std::size_t len)>;
    using AlertCallback = std::function<void(const std::string& key, int severity, const std::string& msg)>;
    using ProcessSender = std::function<void(uint8_t clientId, const AudioProcessControlPacket& pkt)>;

    AudioBroadcastEngine();
    ~AudioBroadcastEngine();

    AudioBroadcastEngine(const AudioBroadcastEngine&) = delete;
    AudioBroadcastEngine& operator=(const AudioBroadcastEngine&) = delete;

    void setCallbacks(ControlSender ctrlSender, FrameSender frameSender, AlertCallback alertCb);
    void setProcessPacketSender(ProcessSender procSender);
    void setDryRun(bool dryRun) noexcept { dryRun_.store(dryRun, std::memory_order_release); }

    // Keeps slot occupancy & names synchronized with ControllerManager (call periodically or on connect)
    void syncConnectedSlot(uint8_t slotNumber, uint8_t clientId, const std::string& displayName, bool occupied);
    void onClientDisconnected(uint8_t clientId);

    // ---- Host UI Controls (called from Windows Desktop GUI) ----
    void startBroadcast();
    void stopBroadcast();
    void selectReferenceSource(uint8_t deviceId); // 0 = PC, 1..4 = Phone Slot
    void inviteDevice(uint8_t deviceId);
    void stopDevice(uint8_t deviceId);
    void setDeviceVolume(uint8_t deviceId, uint8_t volumePct);
    void setDeviceSyncOffsetMs(uint8_t deviceId, int16_t offsetMs);
    void setUltraLowLatencyPreset(bool ultraLow20ms);
    void setMuteLocalSource(bool mute);

    // ---- v2.9 Per-App Windows Audio Capture (WASAPI Process Loopback + 0x1D) ----
    static bool isProcessLoopbackSupported() noexcept;
    static std::vector<AudioAppSessionInfo> deduplicateAudioSessions(const std::vector<AudioAppSessionInfo>& raw);
    std::vector<AudioAppSessionInfo> enumerateActiveAudioApps() const;
    AudioProcessControlPacket buildAudioProcessSnapshotPacket(uint8_t command = kAudioProcCmdAppsSnapshot,
                                                              uint8_t extraFlags = 0) const;
    bool selectCaptureProcess(uint32_t targetPid, const std::string& friendlyNameHint = "");
    void broadcastAudioAppsSnapshotToAll(uint8_t command = kAudioProcCmdAppsSnapshot, uint8_t extraFlags = 0);
    // Called from NetworkServer thread on incoming 0x1D (enforces authorityDeviceId strictly on SELECT_APP!)
    void handleProcessControlPacket(uint8_t clientId,
                                    uint8_t senderSlotId,
                                    bool senderIsAuthority,
                                    const AudioProcessControlPacket& pkt);

    // ---- Wire Packet Handlers (called from NetworkServer thread) ----
    void handleControlPacket(uint8_t clientId, const AudioControlPacket& pkt);
    void handleIncomingAudioFrame(uint8_t clientId, const uint8_t* raw, std::size_t rawLen);
    AudioClockSyncPacket buildClockSyncReply(const AudioClockSyncPacket& req, uint64_t rxNowUs, uint64_t txNowUs) const noexcept;

    // Pure test/relay helper: encodes 480 stereo PCM samples & fans out strictly to ACCEPTED slots.
    // Returns number of clients that received the frame.
    int encodeAndFanoutPcm10ms(uint8_t sourceDeviceId, const int16_t* pcmStereo480, uint32_t hostTimestampUs);

    AudioBroadcastSnapshot getSnapshot() const;
    uint8_t acceptedSlotMask() const noexcept { return acceptedSlotMask_.load(std::memory_order_acquire); }
    AudioChimeMixer& chimeMixer() noexcept { return chimeMixer_; }
    AutoDuckMixer& autoDuckMixer() noexcept { return autoDuckMixer_; }

    static uint64_t nowMonotonicUs() noexcept;

private:
    struct DeviceSlot {
        uint8_t               deviceId     = 0;
        uint8_t               clientId     = 0;
        bool                  connected    = false;
        std::string           displayName;
        AudioParticipantState state        = kAudioStateIdle;
        uint8_t               volumePct    = 100;
        int16_t               syncOffsetMs = 0;
        uint8_t               vuLevelPct   = 0;
        uint16_t              estDelayMs   = 20;
        bool                  drmSilent    = false;
    };

    // Pre-allocated lock-free-style jitter ring for incoming Phone-as-Source audio -> PC WASAPI Render
    static constexpr std::size_t kRenderRingSlots = 32; // 320 ms max ring
    struct RenderPcmSlot {
        std::array<int16_t, ImaAdpcmCodec::kDefaultFrameSamples * 2> pcm = {};
        bool valid = false;
    };

    void recomputeFanoutMaskLocked();
    int  findSlotIndexByClientIdLocked(uint8_t clientId) const noexcept;
    void sendControlLocked(uint8_t clientId,
                           uint8_t command,
                           uint8_t targetDevId,
                           uint8_t volPct,
                           uint8_t vuPct,
                           int16_t syncMs,
                           uint8_t flags,
                           AudioParticipantState st,
                           const std::string& label);
    void emitParticipantLeftLocked(uint8_t departedDeviceId,
                                   uint8_t departedClientId,
                                   const std::string& departedName,
                                   bool wasActiveSource);

    void startCaptureThreadLocked();
    void stopCaptureThread();
    void captureThreadMain();

    void startRenderThreadLocked();
    void stopRenderThread();
    void renderThreadMain();
    void pushRenderPcmFrame(const int16_t* stereo480);
    bool popRenderPcmFrame(int16_t* outStereo480, std::size_t& outQueuedFrames);
    void pushPttMonoFrame(const int16_t* mono480);
    bool popPttMonoFrame(int16_t* outMono480);

    void applyWindowsLocalMute(bool mute);
    void applyWindowsPerAppSessionMute(uint32_t targetPid, const std::string& exeLower, bool mute);
    void restoreAnyAppliedMutes();
    void restartCaptureIfRunning();

    mutable std::mutex mtx_;
    std::array<DeviceSlot, 5> devices_ = {}; // [0]=PC, [1..4]=P1..P4

    bool     broadcastActive_     = false;
    uint8_t  referenceSourceId_   = kAudioDeviceIdPc;
    bool     ultraLowLatency20ms_ = true;
    bool     muteLocalSource_     = false;
    bool     appliedLocalMute_    = false;
    bool     drmSilentDetected_   = false;
    uint8_t  sourceVuPct_         = 0;
    uint16_t ctrlSeq_             = 0;
    uint16_t frameSeq_            = 0;
    std::atomic<uint64_t> framesSentTotal_{0};

    // Atomic non-blocking routing cache (read in hot 10ms audio fan-out without stalling!)
    std::atomic<uint8_t> acceptedSlotMask_{0}; // bits 0..3 -> slots P1..P4
    std::array<std::atomic<uint8_t>, 4> slotClientIds_{};

    std::atomic<bool> dryRun_{false};
    std::atomic<bool> captureRunning_{false};
    std::atomic<bool> renderRunning_{false};
    std::atomic<uint8_t> pcVolumePct_{100};
    std::atomic<int16_t> pcSyncOffsetMs_{0};
    std::atomic<uint16_t> pcTargetBufMs_{20};

    std::thread captureThread_;
    std::thread renderThread_;

    ImaAdpcmState encLeft_;
    ImaAdpcmState encRight_;
    std::array<uint8_t, sizeof(AudioFramePacketHeader) + kAudioMaxFramePayload> txFrameBuf_ = {};

    std::mutex renderRingMtx_;
    std::array<RenderPcmSlot, kRenderRingSlots> renderRing_ = {};
    std::size_t renderReadIdx_  = 0;
    std::size_t renderWriteIdx_ = 0;
    std::size_t renderCount_    = 0;

    // v2.7 Push-to-Talk Intercom ring (16x10ms mono PCM, zero GC) + Auto-Ducking mixer
    static constexpr std::size_t kPttRingSlots = 16;
    struct PttMonoSlot {
        std::array<int16_t, ImaAdpcmCodec::kDefaultFrameSamples> pcm = {};
    };
    std::mutex pttRingMtx_;
    std::array<PttMonoSlot, kPttRingSlots> pttRing_ = {};
    std::size_t pttReadIdx_  = 0;
    std::size_t pttWriteIdx_ = 0;
    std::size_t pttCount_    = 0;
    uint8_t     activePttClientId_ = 0;
    std::string activePttSpeaker_;

    AudioChimeMixer chimeMixer_;
    AutoDuckMixer   autoDuckMixer_;

    ControlSender ctrlSender_;
    FrameSender   frameSender_;
    AlertCallback alertCb_;
    ProcessSender procSender_;

    // v2.9 Per-App Process Loopback state
    uint32_t    targetCapturePid_      = 0; // 0 = All System Audio
    std::string targetCaptureAppName_  = "All System Audio";
    std::string targetCaptureExeLower_;
    bool        processFallbackActive_ = false;
    bool        appliedPerAppMute_     = false;
    uint32_t    mutedPerAppPid_        = 0;
    std::string mutedPerAppExeLower_;
    mutable uint16_t procSeq_          = 0;
    std::atomic<uint32_t> captureRestartGen_{0};
};

} // namespace apexpad
