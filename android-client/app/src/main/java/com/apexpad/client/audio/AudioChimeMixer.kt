package com.apexpad.client.audio

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zero-Asset Procedural "Participant Left" Chime & Non-Blocking Additive PCM Mixer (v2.6 Addendum).
 * Exact mirror of `windows-server/src/audio_chime.cpp`:
 *  - Pre-generates once at initialization a crisp ~180 ms descending soft two-tone chime:
 *      Tone 1: 660 Hz (0..90 ms), smooth raised-cosine attack/release, ~18% peak amplitude
 *      Tone 2: 440 Hz (90..180 ms), smooth raised-cosine attack/release, ~16% peak amplitude
 *  - NEVER pauses, flushes, mutes, or recreates AudioTrack.
 *  - Mixes additively on top of live decoded PCM inside the real-time AudioTrack write loop:
 *      mixed = clamp16((sample * 9) / 10 + chimeSample)
 */
class AudioChimeMixer {

    private val chimeStereo = ShortArray(TOTAL_FRAMES * 2)
    private val active = AtomicBoolean(false)
    private val playheadFrame = AtomicInteger(0)

    init {
        val halfFrames = TOTAL_FRAMES / 2 // 4320 frames = 90 ms
        val attack1 = 480
        val release1 = 864
        val attack2 = 384
        val release2 = 1680

        for (i in 0 until halfFrames) {
            val t = i.toDouble() / SAMPLE_RATE.toDouble()
            val env = raisedCosineEnv(i, halfFrames, attack1, release1)
            val s = clamp16((0.18 * 32767.0 * env * sin(2.0 * PI * 660.0 * t)).roundToInt())
            chimeStereo[i * 2] = s
            chimeStereo[i * 2 + 1] = s
        }

        val seg2Len = TOTAL_FRAMES - halfFrames
        for (j in 0 until seg2Len) {
            val t = j.toDouble() / SAMPLE_RATE.toDouble()
            val env = raisedCosineEnv(j, seg2Len, attack2, release2)
            val s = clamp16((0.16 * 32767.0 * env * sin(2.0 * PI * 440.0 * t)).roundToInt())
            val idx = halfFrames + j
            chimeStereo[idx * 2] = s
            chimeStereo[idx * 2 + 1] = s
        }
    }

    /** Lock-free trigger from UI/network thread (never blocks audio thread). */
    fun triggerLeaveChime() {
        playheadFrame.set(0)
        active.set(true)
    }

    val isPlaying: Boolean
        get() = active.get()

    /**
     * Non-blocking additive overlay onto interleaved stereo PCM (`stereoFrames * 2` shorts).
     * Returns true if chime samples were mixed during this call.
     */
    fun mixIntoStereoPcm(pcmInterleaved: ShortArray, stereoFrames: Int): Boolean {
        if (stereoFrames <= 0 || !active.get()) return false
        var pos = playheadFrame.get()
        if (pos >= TOTAL_FRAMES) {
            active.set(false)
            return false
        }

        val remaining = TOTAL_FRAMES - pos
        val toMix = if (stereoFrames < remaining) stereoFrames else remaining
        for (i in 0 until toMix) {
            val dstIdx = i * 2
            val chimeIdx = (pos + i) * 2
            val l = (pcmInterleaved[dstIdx].toInt() * 9) / 10 + chimeStereo[chimeIdx].toInt()
            val r = (pcmInterleaved[dstIdx + 1].toInt() * 9) / 10 + chimeStereo[chimeIdx + 1].toInt()
            pcmInterleaved[dstIdx] = clamp16(l)
            pcmInterleaved[dstIdx + 1] = clamp16(r)
        }

        pos += toMix
        if (pos >= TOTAL_FRAMES) {
            playheadFrame.set(TOTAL_FRAMES)
            active.set(false)
        } else {
            playheadFrame.set(pos)
        }
        return true
    }

    private fun raisedCosineEnv(idx: Int, segLen: Int, attackFrames: Int, releaseFrames: Int): Double {
        if (idx < attackFrames && attackFrames > 0) {
            val t = idx.toDouble() / attackFrames.toDouble()
            return 0.5 * (1.0 - cos(PI * t))
        }
        if (idx + releaseFrames >= segLen && releaseFrames > 0) {
            val rem = ((segLen - 1 - idx).coerceAtLeast(0)).toDouble() / releaseFrames.toDouble()
            return 0.5 * (1.0 - cos(PI * rem))
        }
        return 1.0
    }

    private fun clamp16(v: Int): Short = when {
        v > 32767 -> 32767
        v < -32768 -> -32768
        else -> v.toShort()
    }

    companion object {
        const val SAMPLE_RATE: Int = 48000
        const val DURATION_MS: Int = 180
        const val TOTAL_FRAMES: Int = (SAMPLE_RATE * DURATION_MS) / 1000 // 8640 stereo frames
    }
}
