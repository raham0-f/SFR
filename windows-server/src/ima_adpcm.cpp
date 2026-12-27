#include "ima_adpcm.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace apexpad {

namespace {

constexpr int8_t kIndexTable[16] = {
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8
};

constexpr int16_t kStepTable[89] = {
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
    19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
    130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
    876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
    5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
};

inline int32_t clamp16(int32_t v) noexcept {
    if (v > 32767) return 32767;
    if (v < -32768) return -32768;
    return v;
}

inline int32_t clampIdx(int32_t idx) noexcept {
    if (idx < 0) return 0;
    if (idx > 88) return 88;
    return idx;
}

inline uint8_t encodeSample(int16_t sample, ImaAdpcmState& st) noexcept {
    const int32_t step = kStepTable[st.stepIndex];
    int32_t diff = static_cast<int32_t>(sample) - st.predictor;
    uint8_t nibble = 0;
    if (diff < 0) {
        nibble = 8;
        diff = -diff;
    }

    int32_t vpdiff = step >> 3;
    if (diff >= step) {
        nibble |= 4;
        diff -= step;
        vpdiff += step;
    }
    if (diff >= (step >> 1)) {
        nibble |= 2;
        diff -= (step >> 1);
        vpdiff += (step >> 1);
    }
    if (diff >= (step >> 2)) {
        nibble |= 1;
        vpdiff += (step >> 2);
    }

    if (nibble & 8) {
        st.predictor = clamp16(st.predictor - vpdiff);
    } else {
        st.predictor = clamp16(st.predictor + vpdiff);
    }
    st.stepIndex = clampIdx(st.stepIndex + kIndexTable[nibble]);
    return nibble;
}

inline int16_t decodeSample(uint8_t nibble, ImaAdpcmState& st) noexcept {
    const uint8_t code = nibble & 0x0Fu;
    const int32_t step = kStepTable[st.stepIndex];
    int32_t vpdiff = step >> 3;
    if (code & 4u) vpdiff += step;
    if (code & 2u) vpdiff += (step >> 1);
    if (code & 1u) vpdiff += (step >> 2);

    if (code & 8u) {
        st.predictor = clamp16(st.predictor - vpdiff);
    } else {
        st.predictor = clamp16(st.predictor + vpdiff);
    }
    st.stepIndex = clampIdx(st.stepIndex + kIndexTable[code]);
    return static_cast<int16_t>(st.predictor);
}

inline void writeHeader4(uint8_t* dst, const ImaAdpcmState& st) noexcept {
    const int16_t pred = static_cast<int16_t>(clamp16(st.predictor));
    dst[0] = static_cast<uint8_t>(pred & 0xFF);
    dst[1] = static_cast<uint8_t>((static_cast<uint16_t>(pred) >> 8) & 0xFFu);
    dst[2] = static_cast<uint8_t>(clampIdx(st.stepIndex));
    dst[3] = 0;
}

inline void readHeader4(const uint8_t* src, ImaAdpcmState& st) noexcept {
    const uint16_t u = static_cast<uint16_t>(src[0]) | (static_cast<uint16_t>(src[1]) << 8);
    st.predictor = static_cast<int16_t>(u);
    st.stepIndex = clampIdx(static_cast<int32_t>(src[2]));
}

} // namespace

std::size_t ImaAdpcmCodec::encodeStereo(const int16_t* pcmInterleaved,
                                        uint16_t frameSamples,
                                        ImaAdpcmState& leftState,
                                        ImaAdpcmState& rightState,
                                        uint8_t* dst,
                                        std::size_t dstCapacity) noexcept {
    if (!pcmInterleaved || !dst || frameSamples == 0) return 0;
    const std::size_t needed = kStereoHeaderBytes + static_cast<std::size_t>(frameSamples);
    if (dstCapacity < needed) return 0;

    // Write starting state into packet header so packet is 100% self-contained
    leftState.predictor  = clamp16(leftState.predictor);
    leftState.stepIndex  = clampIdx(leftState.stepIndex);
    rightState.predictor = clamp16(rightState.predictor);
    rightState.stepIndex = clampIdx(rightState.stepIndex);
    writeHeader4(dst + 0, leftState);
    writeHeader4(dst + 4, rightState);

    uint8_t* out = dst + kStereoHeaderBytes;
    for (uint16_t i = 0; i < frameSamples; ++i) {
        const uint8_t nL = encodeSample(pcmInterleaved[static_cast<std::size_t>(i) * 2], leftState);
        const uint8_t nR = encodeSample(pcmInterleaved[static_cast<std::size_t>(i) * 2 + 1], rightState);
        out[i] = static_cast<uint8_t>((nL & 0x0Fu) | ((nR & 0x0Fu) << 4));
    }
    return needed;
}

uint16_t ImaAdpcmCodec::decodeStereo(const uint8_t* src,
                                     std::size_t srcLen,
                                     uint16_t frameSamples,
                                     int16_t* dstPcmInterleaved) noexcept {
    if (!src || !dstPcmInterleaved || frameSamples == 0) return 0;
    const std::size_t needed = kStereoHeaderBytes + static_cast<std::size_t>(frameSamples);
    if (srcLen < needed) return 0;

    ImaAdpcmState leftState, rightState;
    readHeader4(src + 0, leftState);
    readHeader4(src + 4, rightState);

    const uint8_t* in = src + kStereoHeaderBytes;
    for (uint16_t i = 0; i < frameSamples; ++i) {
        const uint8_t b = in[i];
        dstPcmInterleaved[static_cast<std::size_t>(i) * 2]     = decodeSample(b & 0x0Fu, leftState);
        dstPcmInterleaved[static_cast<std::size_t>(i) * 2 + 1] = decodeSample((b >> 4) & 0x0Fu, rightState);
    }
    return frameSamples;
}

std::size_t ImaAdpcmCodec::encodeMono(const int16_t* pcmMono,
                                      uint16_t frameSamples,
                                      ImaAdpcmState& state,
                                      uint8_t* dst,
                                      std::size_t dstCapacity) noexcept {
    if (!pcmMono || !dst || frameSamples == 0 || (frameSamples & 1u) != 0u) return 0;
    const std::size_t needed = kMonoHeaderBytes + static_cast<std::size_t>(frameSamples / 2);
    if (dstCapacity < needed) return 0;

    state.predictor = clamp16(state.predictor);
    state.stepIndex = clampIdx(state.stepIndex);
    writeHeader4(dst, state);

    uint8_t* out = dst + kMonoHeaderBytes;
    const uint16_t pairs = static_cast<uint16_t>(frameSamples / 2);
    for (uint16_t k = 0; k < pairs; ++k) {
        const uint8_t n0 = encodeSample(pcmMono[static_cast<std::size_t>(k) * 2], state);
        const uint8_t n1 = encodeSample(pcmMono[static_cast<std::size_t>(k) * 2 + 1], state);
        out[k] = static_cast<uint8_t>((n0 & 0x0Fu) | ((n1 & 0x0Fu) << 4));
    }
    return needed;
}

uint16_t ImaAdpcmCodec::decodeMono(const uint8_t* src,
                                   std::size_t srcLen,
                                   uint16_t frameSamples,
                                   int16_t* dstPcmMono) noexcept {
    if (!src || !dstPcmMono || frameSamples == 0 || (frameSamples & 1u) != 0u) return 0;
    const std::size_t needed = kMonoHeaderBytes + static_cast<std::size_t>(frameSamples / 2);
    if (srcLen < needed) return 0;

    ImaAdpcmState state;
    readHeader4(src, state);

    const uint8_t* in = src + kMonoHeaderBytes;
    const uint16_t pairs = static_cast<uint16_t>(frameSamples / 2);
    for (uint16_t k = 0; k < pairs; ++k) {
        const uint8_t b = in[k];
        dstPcmMono[static_cast<std::size_t>(k) * 2]     = decodeSample(b & 0x0Fu, state);
        dstPcmMono[static_cast<std::size_t>(k) * 2 + 1] = decodeSample((b >> 4) & 0x0Fu, state);
    }
    return frameSamples;
}

uint8_t ImaAdpcmCodec::computeVuPercent(const int16_t* pcm, std::size_t totalSamples) noexcept {
    if (!pcm || totalSamples == 0) return 0;
    double sumSq = 0.0;
    for (std::size_t i = 0; i < totalSamples; ++i) {
        const double s = static_cast<double>(pcm[i]) / 32768.0;
        sumSq += s * s;
    }
    const double rms = std::sqrt(sumSq / static_cast<double>(totalSamples));
    // Perceptual boost so normal speech/movie levels read clearly in 0..100%
    const double pct = std::min(100.0, std::pow(rms, 0.55) * 125.0);
    return static_cast<uint8_t>(pct + 0.5);
}

} // namespace apexpad
