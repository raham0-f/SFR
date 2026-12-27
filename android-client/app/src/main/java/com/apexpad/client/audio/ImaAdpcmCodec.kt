package com.apexpad.client.audio

import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Zero-Dependency, Zero-Allocation Stereo/Mono IMA-ADPCM (4-bit) Codec (SFR v2.6).
 * Exact bit-for-bit mirror of `windows-server/src/ima_adpcm.cpp`:
 *  - 48 kHz, 16-bit PCM -> 4:1 compression (~400 kbps stereo).
 *  - 10 ms frame = 480 frames/channel:
 *      Stereo: 8-byte header (predL, idxL, 0, predR, idxR, 0) + 480 bytes = 488 bytes.
 *      Mono:   4-byte header (pred,  idx,  0)                 + 240 bytes = 244 bytes.
 *  - Every 10 ms packet carries its own starting predictor & step index (packet-loss resilient!).
 */
object ImaAdpcmCodec {

    const val DEFAULT_SAMPLE_RATE: Int = 48000
    const val DEFAULT_FRAME_SAMPLES: Int = 480
    const val STEREO_HEADER_BYTES: Int = 8
    const val MONO_HEADER_BYTES: Int = 4
    const val STEREO_10MS_BYTES: Int = STEREO_HEADER_BYTES + DEFAULT_FRAME_SAMPLES      // 488 B
    const val MONO_10MS_BYTES: Int = MONO_HEADER_BYTES + (DEFAULT_FRAME_SAMPLES / 2)    // 244 B

    class State(
        var predictor: Int = 0,
        var stepIndex: Int = 0
    ) {
        fun reset() {
            predictor = 0
            stepIndex = 0
        }
    }

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    private fun clamp16(v: Int): Int = when {
        v > 32767 -> 32767
        v < -32768 -> -32768
        else -> v
    }

    private fun clampIdx(idx: Int): Int = when {
        idx < 0 -> 0
        idx > 88 -> 88
        else -> idx
    }

    private fun encodeSample(sample: Int, st: State): Int {
        val step = STEP_TABLE[st.stepIndex]
        var diff = sample - st.predictor
        var nibble = 0
        if (diff < 0) {
            nibble = 8
            diff = -diff
        }

        var vpdiff = step shr 3
        if (diff >= step) {
            nibble = nibble or 4
            diff -= step
            vpdiff += step
        }
        val half = step shr 1
        if (diff >= half) {
            nibble = nibble or 2
            diff -= half
            vpdiff += half
        }
        val quarter = step shr 2
        if (diff >= quarter) {
            nibble = nibble or 1
            vpdiff += quarter
        }

        st.predictor = if ((nibble and 8) != 0) {
            clamp16(st.predictor - vpdiff)
        } else {
            clamp16(st.predictor + vpdiff)
        }
        st.stepIndex = clampIdx(st.stepIndex + INDEX_TABLE[nibble])
        return nibble
    }

    private fun decodeSample(nibble: Int, st: State): Short {
        val code = nibble and 0x0F
        val step = STEP_TABLE[st.stepIndex]
        var vpdiff = step shr 3
        if ((code and 4) != 0) vpdiff += step
        if ((code and 2) != 0) vpdiff += (step shr 1)
        if ((code and 1) != 0) vpdiff += (step shr 2)

        st.predictor = if ((code and 8) != 0) {
            clamp16(st.predictor - vpdiff)
        } else {
            clamp16(st.predictor + vpdiff)
        }
        st.stepIndex = clampIdx(st.stepIndex + INDEX_TABLE[code])
        return st.predictor.toShort()
    }

    private fun writeHeader4(dst: ByteArray, offset: Int, st: State) {
        val pred = clamp16(st.predictor)
        dst[offset] = (pred and 0xFF).toByte()
        dst[offset + 1] = ((pred ushr 8) and 0xFF).toByte()
        dst[offset + 2] = clampIdx(st.stepIndex).toByte()
        dst[offset + 3] = 0
    }

    private fun readHeader4(src: ByteArray, offset: Int, st: State) {
        val lo = src[offset].toInt() and 0xFF
        val hi = src[offset + 1].toInt() and 0xFF
        st.predictor = ((hi shl 8) or lo).toShort().toInt()
        st.stepIndex = clampIdx(src[offset + 2].toInt() and 0xFF)
    }

    /** Encodes `frameSamples` interleaved stereo PCM samples into `dst[dstOffset..]`. Returns bytes written (488 for 480). */
    fun encodeStereo(
        pcmInterleaved: ShortArray,
        frameSamples: Int,
        leftState: State,
        rightState: State,
        dst: ByteArray,
        dstOffset: Int = 0
    ): Int {
        if (frameSamples <= 0) return 0
        val needed = STEREO_HEADER_BYTES + frameSamples
        if (dst.size - dstOffset < needed || pcmInterleaved.size < frameSamples * 2) return 0

        leftState.predictor = clamp16(leftState.predictor)
        leftState.stepIndex = clampIdx(leftState.stepIndex)
        rightState.predictor = clamp16(rightState.predictor)
        rightState.stepIndex = clampIdx(rightState.stepIndex)
        writeHeader4(dst, dstOffset, leftState)
        writeHeader4(dst, dstOffset + 4, rightState)

        val outBase = dstOffset + STEREO_HEADER_BYTES
        for (i in 0 until frameSamples) {
            val nL = encodeSample(pcmInterleaved[i * 2].toInt(), leftState)
            val nR = encodeSample(pcmInterleaved[i * 2 + 1].toInt(), rightState)
            dst[outBase + i] = ((nL and 0x0F) or ((nR and 0x0F) shl 4)).toByte()
        }
        return needed
    }

    /** Zero-GC stereo decode using caller-owned scratch states. Returns decoded frames per channel or 0 on error. */
    fun decodeStereo(
        src: ByteArray,
        srcOffset: Int,
        srcLen: Int,
        frameSamples: Int,
        dstPcmInterleaved: ShortArray,
        scratchLeft: State = State(),
        scratchRight: State = State()
    ): Int {
        if (frameSamples <= 0) return 0
        val needed = STEREO_HEADER_BYTES + frameSamples
        if (srcLen < needed || dstPcmInterleaved.size < frameSamples * 2) return 0

        readHeader4(src, srcOffset, scratchLeft)
        readHeader4(src, srcOffset + 4, scratchRight)

        val inBase = srcOffset + STEREO_HEADER_BYTES
        for (i in 0 until frameSamples) {
            val b = src[inBase + i].toInt() and 0xFF
            dstPcmInterleaved[i * 2] = decodeSample(b and 0x0F, scratchLeft)
            dstPcmInterleaved[i * 2 + 1] = decodeSample((b ushr 4) and 0x0F, scratchRight)
        }
        return frameSamples
    }

    /** Encodes `frameSamples` (even) mono PCM samples into `dst[dstOffset..]`. */
    fun encodeMono(
        pcmMono: ShortArray,
        frameSamples: Int,
        state: State,
        dst: ByteArray,
        dstOffset: Int = 0
    ): Int {
        if (frameSamples <= 0 || (frameSamples and 1) != 0) return 0
        val needed = MONO_HEADER_BYTES + (frameSamples / 2)
        if (dst.size - dstOffset < needed || pcmMono.size < frameSamples) return 0

        state.predictor = clamp16(state.predictor)
        state.stepIndex = clampIdx(state.stepIndex)
        writeHeader4(dst, dstOffset, state)

        val outBase = dstOffset + MONO_HEADER_BYTES
        val pairs = frameSamples / 2
        for (k in 0 until pairs) {
            val n0 = encodeSample(pcmMono[k * 2].toInt(), state)
            val n1 = encodeSample(pcmMono[k * 2 + 1].toInt(), state)
            dst[outBase + k] = ((n0 and 0x0F) or ((n1 and 0x0F) shl 4)).toByte()
        }
        return needed
    }

    /** Zero-GC mono decode using caller-owned scratch state. */
    fun decodeMono(
        src: ByteArray,
        srcOffset: Int,
        srcLen: Int,
        frameSamples: Int,
        dstPcmMono: ShortArray,
        scratchState: State = State()
    ): Int {
        if (frameSamples <= 0 || (frameSamples and 1) != 0) return 0
        val needed = MONO_HEADER_BYTES + (frameSamples / 2)
        if (srcLen < needed || dstPcmMono.size < frameSamples) return 0

        readHeader4(src, srcOffset, scratchState)
        val inBase = srcOffset + MONO_HEADER_BYTES
        val pairs = frameSamples / 2
        for (k in 0 until pairs) {
            val b = src[inBase + k].toInt() and 0xFF
            dstPcmMono[k * 2] = decodeSample(b and 0x0F, scratchState)
            dstPcmMono[k * 2 + 1] = decodeSample((b ushr 4) and 0x0F, scratchState)
        }
        return frameSamples
    }

    /** Computes 0..100 RMS VU meter percentage over PCM samples (zero allocations). */
    fun computeVuPercent(pcm: ShortArray, totalSamples: Int): Int {
        if (totalSamples <= 0) return 0
        var sumSq = 0.0
        for (i in 0 until totalSamples) {
            val s = pcm[i].toDouble() / 32768.0
            sumSq += s * s
        }
        val rms = sqrt(sumSq / totalSamples.toDouble())
        val pct = min(100.0, rms.pow(0.55) * 125.0)
        return (pct + 0.5).toInt().coerceIn(0, 100)
    }
}
