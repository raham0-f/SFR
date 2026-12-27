package com.apexpad.client.audio

import kotlin.math.roundToInt

/**
 * Pure JVM-testable NTP 4-Timestamp Clock Sync + Adaptive Playout Drift Rate Controller (SFR v2.6).
 *
 * Uses `AudioClockSyncPacket (0x15)` exchanges every 2s:
 *  - `rttUs    = (t4 - t1) - (t3 - t2)`
 *  - `offsetUs = ((t2 - t1) + (t3 - t4)) / 2`  (hostTimeUs ~= clientTimeUs + offsetUs)
 *
 * Computes smooth `AudioTrack.setPlaybackRate()` adjustments clamped strictly to ±1%
 * around 48000 Hz (`47520..48480 Hz`) so crystal drift never causes audible pitch warble
 * or cumulative lip-sync drift during long movies, while supporting `-150..+150 ms` user
 * headphone/Bluetooth TWS sync offsets.
 */
class AudioClockSyncController(
    val nominalRateHz: Int = ImaAdpcmCodec.DEFAULT_SAMPLE_RATE
) {
    @Volatile var smoothedOffsetUs: Long = 0L
        private set
    @Volatile var lastRttUs: Long = 0L
        private set
    @Volatile var hasSync: Boolean = false
        private set

    @Volatile var userSyncOffsetMs: Int = 0
        private set
    @Volatile var targetBufferMs: Int = BUFFER_ULTRA_LOW_MS
        private set

    fun reset() {
        smoothedOffsetUs = 0L
        lastRttUs = 0L
        hasSync = false
    }

    fun setUserSyncOffsetMs(offsetMs: Int) {
        userSyncOffsetMs = clampSyncOffsetMs(offsetMs)
    }

    fun setTargetBufferMs(bufferMs: Int) {
        targetBufferMs = bufferMs.coerceIn(MIN_BUFFER_MS, MAX_BUFFER_MS)
    }

    /** Processes an NTP-style 4-timestamp reply (`0x15`). Rejects outlier spikes gracefully. */
    fun onClockSyncReply(t1Us: Long, t2Us: Long, t3Us: Long, t4Us: Long): Boolean {
        val rtt = (t4Us - t1Us) - (t3Us - t2Us)
        if (rtt < 0L || rtt > 500_000L) return false
        val offset = ((t2Us - t1Us) + (t3Us - t4Us)) / 2L
        lastRttUs = rtt
        if (!hasSync) {
            smoothedOffsetUs = offset
            hasSync = true
        } else {
            // Smooth EMA (alpha = 0.15) ignoring transient Wi-Fi jitter spikes
            smoothedOffsetUs = ((smoothedOffsetUs * 85L) + (offset * 15L)) / 100L
        }
        return true
    }

    fun estimateHostTimeUs(clientNowUs: Long): Long = clientNowUs + smoothedOffsetUs

    /**
     * Effective target playout buffer in ms combining base jitter preset (`20 ms` / `40 ms`)
     * with user's headphone sync offset (`-150..+150 ms`, floored safely to `10 ms` minimum).
     */
    fun effectiveTargetBufferMs(): Int {
        // Positive user offset delays playout (adds buffer); negative offset pulls audio earlier
        return (targetBufferMs + userSyncOffsetMs).coerceIn(10, 220)
    }

    /**
     * Computes imperceptible playback rate adjustment (`±1%` around 48000 Hz) from current
     * queued jitter-buffer fill level in ms vs `effectiveTargetBufferMs()`.
     */
    fun computeAdaptivePlaybackRateHz(currentQueuedMs: Float): Int {
        val targetMs = effectiveTargetBufferMs().toFloat()
        val errorMs = currentQueuedMs - targetMs
        // Deadband ±3ms prevents unnecessary rate micro-oscillations
        if (errorMs > -3.0f && errorMs < 3.0f) {
            return nominalRateHz
        }
        // Proportional gain: 10ms buffer excess -> +0.25% speed-up, clamped strictly to ±1.0%
        val ratioDelta = (errorMs * 0.00025f).coerceIn(-MAX_RATE_DRIFT_RATIO, MAX_RATE_DRIFT_RATIO)
        val rate = (nominalRateHz.toFloat() * (1.0f + ratioDelta)).roundToInt()
        val minRate = (nominalRateHz * (1.0f - MAX_RATE_DRIFT_RATIO)).roundToInt()
        val maxRate = (nominalRateHz * (1.0f + MAX_RATE_DRIFT_RATIO)).roundToInt()
        return rate.coerceIn(minRate, maxRate)
    }

    companion object {
        const val MIN_SYNC_OFFSET_MS: Int = -150
        const val MAX_SYNC_OFFSET_MS: Int = 150
        const val MIN_BUFFER_MS: Int = 15
        const val MAX_BUFFER_MS: Int = 60
        const val BUFFER_ULTRA_LOW_MS: Int = 20
        const val BUFFER_BALANCED_MS: Int = 40
        const val MAX_RATE_DRIFT_RATIO: Float = 0.01f // ±1% -> 47520..48480 Hz

        fun clampSyncOffsetMs(offsetMs: Int): Int =
            offsetMs.coerceIn(MIN_SYNC_OFFSET_MS, MAX_SYNC_OFFSET_MS)
    }
}
