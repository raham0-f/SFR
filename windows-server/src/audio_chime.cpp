#include "audio_chime.h"

#include <cmath>

namespace apexpad {

namespace {

constexpr double kTwoPi = 6.28318530717958647692;
constexpr double kPi    = 3.14159265358979323846;

inline double raisedCosineEnv(std::size_t idx,
                              std::size_t segLen,
                              std::size_t attackFrames,
                              std::size_t releaseFrames) noexcept {
    if (idx < attackFrames && attackFrames > 0) {
        const double t = static_cast<double>(idx) / static_cast<double>(attackFrames);
        return 0.5 * (1.0 - std::cos(kPi * t));
    }
    if (idx + releaseFrames >= segLen && releaseFrames > 0) {
        const double rem = static_cast<double>(segLen - 1 - idx) / static_cast<double>(releaseFrames);
        return 0.5 * (1.0 - std::cos(kPi * (rem < 0.0 ? 0.0 : rem)));
    }
    return 1.0;
}

inline int16_t clamp16(int32_t v) noexcept {
    if (v > 32767) return 32767;
    if (v < -32768) return -32768;
    return static_cast<int16_t>(v);
}

} // namespace

AudioChimeMixer::AudioChimeMixer()
    : chimeStereo_(kTotalFrames * 2, 0) {
    // 180 ms descending soft two-tone chime: 660 Hz (90 ms) -> 440 Hz (90 ms) @ ~18% / ~16% amplitude
    const std::size_t halfFrames = kTotalFrames / 2; // 4320 frames = 90 ms
    const std::size_t attack1    = 480;  // 10 ms
    const std::size_t release1   = 864;  // 18 ms
    const std::size_t attack2    = 384;  // 8 ms
    const std::size_t release2   = 1680; // 35 ms smooth tail

    for (std::size_t i = 0; i < halfFrames; ++i) {
        const double t   = static_cast<double>(i) / static_cast<double>(kSampleRate);
        const double env = raisedCosineEnv(i, halfFrames, attack1, release1);
        const double amp = 0.18 * 32767.0 * env;
        const int16_t s  = clamp16(static_cast<int32_t>(std::lround(amp * std::sin(kTwoPi * 660.0 * t))));
        chimeStereo_[i * 2]     = s;
        chimeStereo_[i * 2 + 1] = s;
    }

    for (std::size_t j = 0; j < kTotalFrames - halfFrames; ++j) {
        const std::size_t segLen = kTotalFrames - halfFrames;
        const double t   = static_cast<double>(j) / static_cast<double>(kSampleRate);
        const double env = raisedCosineEnv(j, segLen, attack2, release2);
        const double amp = 0.16 * 32767.0 * env;
        const int16_t s  = clamp16(static_cast<int32_t>(std::lround(amp * std::sin(kTwoPi * 440.0 * t))));
        const std::size_t idx = halfFrames + j;
        chimeStereo_[idx * 2]     = s;
        chimeStereo_[idx * 2 + 1] = s;
    }
}

void AudioChimeMixer::triggerLeaveChime() noexcept {
    playheadFrame_.store(0u, std::memory_order_release);
    active_.store(true, std::memory_order_release);
}

bool AudioChimeMixer::mixIntoStereoPcm(int16_t* pcmInterleaved, std::size_t stereoFrames) noexcept {
    if (!pcmInterleaved || stereoFrames == 0) return false;
    if (!active_.load(std::memory_order_acquire)) return false;

    uint32_t pos = playheadFrame_.load(std::memory_order_acquire);
    if (pos >= kTotalFrames) {
        active_.store(false, std::memory_order_release);
        return false;
    }

    const std::size_t remaining = kTotalFrames - static_cast<std::size_t>(pos);
    const std::size_t toMix     = (stereoFrames < remaining) ? stereoFrames : remaining;

    for (std::size_t i = 0; i < toMix; ++i) {
        const std::size_t dstIdx   = i * 2;
        const std::size_t chimeIdx = (static_cast<std::size_t>(pos) + i) * 2;

        const int32_t l = (static_cast<int32_t>(pcmInterleaved[dstIdx]) * 9) / 10 +
                          static_cast<int32_t>(chimeStereo_[chimeIdx]);
        const int32_t r = (static_cast<int32_t>(pcmInterleaved[dstIdx + 1]) * 9) / 10 +
                          static_cast<int32_t>(chimeStereo_[chimeIdx + 1]);

        pcmInterleaved[dstIdx]     = clamp16(l);
        pcmInterleaved[dstIdx + 1] = clamp16(r);
    }

    pos += static_cast<uint32_t>(toMix);
    if (pos >= kTotalFrames) {
        playheadFrame_.store(static_cast<uint32_t>(kTotalFrames), std::memory_order_release);
        active_.store(false, std::memory_order_release);
    } else {
        playheadFrame_.store(pos, std::memory_order_release);
    }
    return true;
}

} // namespace apexpad
