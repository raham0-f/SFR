#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace apexpad {

// ============================================================================
// Zero-Asset Procedural "Participant Left" Chime & Non-Blocking PCM Mixer (v2.6 Addendum)
//  - Pre-generates once at init a minimalist ~180 ms descending two-tone soft chime:
//      Tone 1: 660 Hz (0..90 ms), smooth raised-cosine attack/release, ~18% peak amplitude
//      Tone 2: 440 Hz (90..180 ms), smooth raised-cosine attack/release, ~16% peak amplitude
//  - 48 kHz Stereo int16 buffer -> ZERO asset files, ZERO clicks/pops, ZERO per-frame allocs.
//  - Mixes additively on top of live decoded PCM without ever pausing, flushing, or
//    recreating WASAPI IAudioRenderClient:
//      mixed = clamp16((sample * 9) / 10 + chime_sample)
// ============================================================================
class AudioChimeMixer {
public:
    static constexpr uint32_t kSampleRate  = 48000;
    static constexpr uint32_t kDurationMs  = 180;
    static constexpr std::size_t kTotalFrames = (kSampleRate * kDurationMs) / 1000; // 8640 stereo frames

    AudioChimeMixer();

    // Lock-free trigger from control/network thread (never blocks audio thread!)
    void triggerLeaveChime() noexcept;

    bool isPlaying() const noexcept { return active_.load(std::memory_order_acquire); }

    // Non-blocking additive overlay onto an interleaved stereo int16 PCM buffer (`stereoFrames * 2` samples).
    // Returns true if chime contributed samples during this call.
    bool mixIntoStereoPcm(int16_t* pcmInterleaved, std::size_t stereoFrames) noexcept;

    const int16_t* precomputedStereoSamples() const noexcept { return chimeStereo_.data(); }
    std::size_t totalFrames() const noexcept { return kTotalFrames; }

private:
    std::vector<int16_t>   chimeStereo_; // kTotalFrames * 2
    std::atomic<bool>      active_{false};
    std::atomic<uint32_t>  playheadFrame_{0};
};

} // namespace apexpad
