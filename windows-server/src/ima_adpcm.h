#pragma once

#include <cstddef>
#include <cstdint>

namespace apexpad {

// ============================================================================
// Zero-Dependency, Zero-Allocation Stereo/Mono IMA-ADPCM (4-bit) Codec (v2.6)
//  - 48 kHz, 16-bit PCM -> 4:1 compression (~400 kbps stereo).
//  - 10 ms frame = 480 frames/channel:
//      Stereo: 8-byte header (predL, idxL, 0, predR, idxR, 0) + 480 bytes = 488 bytes.
//      Mono:   4-byte header (pred,  idx,  0)                 + 240 bytes = 244 bytes.
//  - Every 10 ms frame carries its own initial predictor & step index -> 100%
//    self-contained and resilient to single-packet UDP drops with zero buzz/drift.
//  - Bit-exact cross-language parity with Kotlin `ImaAdpcmCodec.kt`.
// ============================================================================
struct ImaAdpcmState {
    int32_t predictor = 0; // clamped [-32768, 32767]
    int32_t stepIndex = 0; // clamped [0, 88]
};

class ImaAdpcmCodec {
public:
    static constexpr uint16_t kDefaultSampleRate    = 48000;
    static constexpr uint16_t kDefaultFrameSamples  = 480; // 10 ms @ 48 kHz
    static constexpr std::size_t kStereoHeaderBytes = 8;
    static constexpr std::size_t kMonoHeaderBytes   = 4;
    static constexpr std::size_t kStereo10msBytes   = kStereoHeaderBytes + kDefaultFrameSamples;     // 488 B
    static constexpr std::size_t kMono10msBytes     = kMonoHeaderBytes + (kDefaultFrameSamples / 2); // 244 B

    static void reset(ImaAdpcmState& st) noexcept {
        st.predictor = 0;
        st.stepIndex = 0;
    }

    // Encodes `frameSamples` stereo interleaved int16 frames (`2 * frameSamples` samples)
    // into `dst` (must have capacity >= 8 + frameSamples). Returns exact encoded byte count (488 for 480 frames).
    static std::size_t encodeStereo(const int16_t* pcmInterleaved,
                                    uint16_t frameSamples,
                                    ImaAdpcmState& leftState,
                                    ImaAdpcmState& rightState,
                                    uint8_t* dst,
                                    std::size_t dstCapacity) noexcept;

    // Decodes a self-contained stereo IMA-ADPCM packet back into `frameSamples * 2` int16 PCM samples.
    // Returns decoded frames per channel (`frameSamples`) or 0 on invalid packet.
    static uint16_t decodeStereo(const uint8_t* src,
                                 std::size_t srcLen,
                                 uint16_t frameSamples,
                                 int16_t* dstPcmInterleaved) noexcept;

    // Encodes `frameSamples` (even) mono int16 samples into `dst` (capacity >= 4 + frameSamples / 2).
    static std::size_t encodeMono(const int16_t* pcmMono,
                                  uint16_t frameSamples,
                                  ImaAdpcmState& state,
                                  uint8_t* dst,
                                  std::size_t dstCapacity) noexcept;

    // Decodes a self-contained mono IMA-ADPCM packet back into `frameSamples` int16 PCM samples.
    static uint16_t decodeMono(const uint8_t* src,
                               std::size_t srcLen,
                               uint16_t frameSamples,
                               int16_t* dstPcmMono) noexcept;

    // Computes normalized 0..100 RMS VU meter percentage over an interleaved int16 PCM buffer (zero alloc).
    static uint8_t computeVuPercent(const int16_t* pcm, std::size_t totalSamples) noexcept;
};

} // namespace apexpad
