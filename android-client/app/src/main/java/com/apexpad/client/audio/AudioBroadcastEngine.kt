package com.apexpad.client.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import com.apexpad.client.protocol.Protocol
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Pure JVM-testable Smooth Auto-Ducking & Push-to-Talk Voice Mixer (SFR v2.7).
 *  - Smoothly ramps media audio gain down to 28% over ~60 ms (2880 samples @ 48 kHz) while PTT voice arrives.
 *  - Mixes decoded mono PTT voice cleanly onto stereo PCM with int16 clamping (-32768..32767).
 *  - Smoothly restores media gain back to 100% over ~200 ms (9600 samples) after PTT ends.
 *  - Zero allocations in hot audio loop; NEVER pauses or flushes AudioTrack!
 */
class AutoDuckMixer {
    var currentGain: Float = 1.0f
        private set
    private var pttHoldFrames: Int = 0

    val isDucking: Boolean
        get() = pttHoldFrames > 0 || currentGain < 0.999f

    fun reset() {
        currentGain = 1.0f
        pttHoldFrames = 0
    }

    fun processStereoFrame(stereoPcm: ShortArray, pttMonoOrNull: ShortArray?, frameCount: Int) {
        if (frameCount <= 0) return
        if (pttMonoOrNull != null) {
            pttHoldFrames = HOLD_FRAMES_AFTER_PTT
        } else if (pttHoldFrames > 0) {
            pttHoldFrames--
        }

        val duckActive = (pttMonoOrNull != null) || (pttHoldFrames > 0)
        if (!duckActive && currentGain >= 0.9999f) {
            currentGain = 1.0f
            return
        }

        var g = currentGain
        for (i in 0 until frameCount) {
            if (duckActive) {
                g -= DUCK_DOWN_PER_SAMPLE
                if (g < DUCK_FLOOR_GAIN) g = DUCK_FLOOR_GAIN
            } else {
                g += DUCK_UP_PER_SAMPLE
                if (g > 1.0f) g = 1.0f
            }
            val voice = pttMonoOrNull?.get(i)?.toInt() ?: 0
            val idx = i * 2
            val l = (stereoPcm[idx].toFloat() * g).toInt() + voice
            val r = (stereoPcm[idx + 1].toFloat() * g).toInt() + voice
            stereoPcm[idx] = clamp16(l)
            stereoPcm[idx + 1] = clamp16(r)
        }
        currentGain = g
    }

    companion object {
        const val DUCK_FLOOR_GAIN: Float = 0.28f
        const val DUCK_DOWN_PER_SAMPLE: Float = (1.0f - DUCK_FLOOR_GAIN) / 2880.0f // ~60 ms @ 48 kHz
        const val DUCK_UP_PER_SAMPLE: Float = (1.0f - DUCK_FLOOR_GAIN) / 9600.0f   // ~200 ms @ 48 kHz
        const val HOLD_FRAMES_AFTER_PTT: Int = 6 // 60 ms jitter hang

        private fun clamp16(v: Int): Short = when {
            v > 32767 -> 32767
            v < -32768 -> -32768
            else -> v.toShort()
        }
    }
}

/**
 * Snapshot of client-side Audio Broadcast state for reactive UI rendering (zero allocation in audio hot loop).
 */
data class AudioClientSnapshot(
    val participantState: Byte = Protocol.AUDIO_STATE_IDLE,
    val broadcastActive: Boolean = false,
    val sourceDeviceId: Int = Protocol.AUDIO_DEVICE_ID_PC,
    val sourceLabel: String = "PC",
    val invitedByLabel: String = "",
    val sourceRequestHostLabel: String = "",
    val sourceVuPct: Int = 0,
    val localVolumePct: Int = 100,
    val syncOffsetMs: Int = 0,
    val ultraLowLatency20ms: Boolean = true,
    val drmSilentDetected: Boolean = false,
    val clockOffsetMs: Float = 0f,
    val bufferFillMs: Float = 0f,
    val rxFramesCount: Long = 0L,
    val txFramesCount: Long = 0L,
    val pttLocalActive: Boolean = false,
    val remotePttSpeaker: String = ""
)

/**
 * Ultra-Low-Latency Android Audio Broadcast Client Engine (SFR v2.6).
 *
 * Capabilities:
 *  - Receiver: Headphone-optimized `AudioTrack` (`USAGE_MEDIA`, `CONTENT_TYPE_MOVIE`,
 *    `PERFORMANCE_MODE_LOW_LATENCY`, 48 kHz stereo PCM 16-bit), pre-allocated 32-slot
 *    drop-oldest jitter ring (zero GC), `AudioClockSyncController` ±1% adaptive playback rate,
 *    and lock-free additive `AudioChimeMixer` overlay (NEVER pauses/flushes/recreates AudioTrack!).
 *  - Phone-as-Reference-Source: Android 10+ `AudioPlaybackCaptureConfiguration` + `MediaProjection`,
 *    strictly gated behind explicit in-app consent (`ACCEPT_SOURCE`) before OS permission prompt,
 *    encoding 10 ms stereo IMA-ADPCM frames (488 B) + live RMS VU + DRM-silence detection.
 */
class AudioBroadcastEngine {

    interface TransportCallbacks {
        fun sendAudioControl(
            command: Byte,
            targetDeviceId: Int = Protocol.AUDIO_DEVICE_ID_PC,
            volumePct: Int = 100,
            vuLevelPct: Int = 0,
            syncOffsetMs: Int = 0,
            flags: Int = 0,
            participantState: Byte = Protocol.AUDIO_STATE_IDLE,
            label: String = ""
        )

        fun sendAudioFrame(
            sourceId: Int,
            seqNum: Int,
            codecFlags: Int,
            channels: Int,
            frameSamples: Int,
            hostTimestampUs: Int,
            payload: ByteArray,
            payloadLen: Int
        )

        fun sendAudioClockProbe(seqNum: Int, clientT1Us: Long)
    }

    var transportCallbacks: TransportCallbacks? = null
    var onStateChanged: ((AudioClientSnapshot) -> Unit)? = null
    var onAlert: ((key: String, severity: Int, message: String) -> Unit)? = null

    val clockSync: AudioClockSyncController = AudioClockSyncController()
    val chimeMixer: AudioChimeMixer = AudioChimeMixer()
    val autoDuckMixer: AutoDuckMixer = AutoDuckMixer()

    // Lock-free pre-allocated drop-oldest 32-slot audio jitter ring (ZERO GC in hot loop!)
    private class FrameSlot {
        var seqNum: Int = 0
        var channels: Int = 2
        var frameSamples: Int = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES
        var codecFlags: Int = Protocol.AUDIO_CODEC_IMA_ADPCM or Protocol.AUDIO_CODEC_STEREO
        var payloadLen: Int = 0
        val payload: ByteArray = ByteArray(Protocol.AUDIO_MAX_FRAME_PAYLOAD)
    }

    private val ringSlots = Array(RING_CAPACITY) { FrameSlot() }
    private val ringWrite = AtomicInteger(0)
    private val ringRead = AtomicInteger(0)
    private val ringLock = Any()

    // v2.7 Pre-allocated 16-slot Push-to-Talk voice ring (isolated from media jitter ring!)
    private class PttFrameSlot {
        var frameSamples: Int = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES
        var payloadLen: Int = 0
        val payload: ByteArray = ByteArray(ImaAdpcmCodec.MONO_10MS_BYTES + 16)
    }
    private val pttSlots = Array(PTT_RING_CAPACITY) { PttFrameSlot() }
    private val pttWrite = AtomicInteger(0)
    private val pttRead = AtomicInteger(0)
    private val pttLock = Any()

    // Mutable runtime state
    @Volatile private var participantState: Byte = Protocol.AUDIO_STATE_IDLE
    @Volatile private var broadcastActive: Boolean = false
    @Volatile private var sourceDeviceId: Int = Protocol.AUDIO_DEVICE_ID_PC
    @Volatile private var sourceLabel: String = "PC"
    @Volatile private var invitedByLabel: String = ""
    @Volatile private var sourceRequestHostLabel: String = ""
    @Volatile private var sourceVuPct: Int = 0
    @Volatile private var localVolumePct: Int = 100
    @Volatile private var ultraLowLatency20ms: Boolean = true
    @Volatile private var drmSilentDetected: Boolean = false
    @Volatile private var myDeviceName: String = Build.MODEL ?: "Android"
    @Volatile private var lastBufferFillMs: Float = 0f
    @Volatile private var remotePttSpeaker: String = ""

    private val rxFramesCount = AtomicLong(0L)
    private val txFramesCount = AtomicLong(0L)
    private val clockSeq = AtomicInteger(0)
    private val captureSeq = AtomicInteger(0)
    private val pttSeq = AtomicInteger(0)
    private val lastClockProbeMs = AtomicLong(0L)

    // Receiver playback thread
    private val playbackRunning = AtomicBoolean(false)
    private var playbackThread: Thread? = null

    // Capture (Phone-as-Source) thread
    private val captureRunning = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var activeProjection: MediaProjection? = null

    // v2.7 Offline Push-to-Talk Intercom capture thread
    private val pttRunning = AtomicBoolean(false)
    private var pttThread: Thread? = null
    var onLocalPttFrameOut: ((seqNum: Int, hostTsUs: Int, payload: ByteArray, payloadLen: Int) -> Unit)? = null
    var onLocalPttStateOut: ((speaking: Boolean, speakerName: String) -> Unit)? = null

    fun setDeviceDisplayName(name: String) {
        if (name.isNotBlank()) myDeviceName = name.take(31)
    }

    fun getSnapshot(): AudioClientSnapshot {
        return AudioClientSnapshot(
            participantState = participantState,
            broadcastActive = broadcastActive,
            sourceDeviceId = sourceDeviceId,
            sourceLabel = sourceLabel,
            invitedByLabel = invitedByLabel,
            sourceRequestHostLabel = sourceRequestHostLabel,
            sourceVuPct = sourceVuPct,
            localVolumePct = localVolumePct,
            syncOffsetMs = clockSync.userSyncOffsetMs,
            ultraLowLatency20ms = ultraLowLatency20ms,
            drmSilentDetected = drmSilentDetected,
            clockOffsetMs = clockSync.smoothedOffsetUs / 1000.0f,
            bufferFillMs = lastBufferFillMs,
            rxFramesCount = rxFramesCount.get(),
            txFramesCount = txFramesCount.get(),
            pttLocalActive = pttRunning.get(),
            remotePttSpeaker = remotePttSpeaker
        )
    }

    fun setLocalVolume(volumePct: Int, syncToHost: Boolean = true) {
        localVolumePct = volumePct.coerceIn(0, 100)
        if (syncToHost) sendReceiverConfigToHost()
        notifyStateChanged()
    }

    fun setSyncOffsetMs(offsetMs: Int, syncToHost: Boolean = true) {
        clockSync.setUserSyncOffsetMs(offsetMs)
        if (syncToHost) sendReceiverConfigToHost()
        notifyStateChanged()
    }

    fun setUltraLowLatencyPreset(ultraLow20ms: Boolean, syncToHost: Boolean = true) {
        ultraLowLatency20ms = ultraLow20ms
        clockSync.setTargetBufferMs(
            if (ultraLow20ms) AudioClockSyncController.BUFFER_ULTRA_LOW_MS
            else AudioClockSyncController.BUFFER_BALANCED_MS
        )
        if (syncToHost) sendReceiverConfigToHost()
        notifyStateChanged()
    }

    private fun sendReceiverConfigToHost() {
        val flags = (if (ultraLowLatency20ms) Protocol.AUDIO_FLAG_ULTRA_LOW_LATENCY_HP else Protocol.AUDIO_FLAG_BUFFER_BALANCED_40MS) or
            Protocol.AUDIO_FLAG_STEREO
        transportCallbacks?.sendAudioControl(
            command = Protocol.AUDIO_CMD_SET_RECEIVER_CONFIG,
            targetDeviceId = Protocol.AUDIO_DEVICE_ID_PC,
            volumePct = localVolumePct,
            syncOffsetMs = clockSync.userSyncOffsetMs,
            flags = flags,
            participantState = participantState,
            label = myDeviceName
        )
    }

    // -------------------------------------------------------------------------
    // Explicit User Opt-In Consent Actions (Called strictly from UI taps)
    // -------------------------------------------------------------------------

    /** User tapped [Accept] or [Join Broadcast] — enables receiving & starts AudioTrack. */
    fun acceptReceive() {
        stopCaptureInternal(notifyHost = false)
        participantState = Protocol.AUDIO_STATE_ACCEPTED
        broadcastActive = true
        invitedByLabel = ""
        clearRing()
        clockSync.reset()
        startPlaybackIfNeeded()

        val flags = Protocol.AUDIO_FLAG_ENABLED or Protocol.AUDIO_FLAG_STEREO or
            if (ultraLowLatency20ms) Protocol.AUDIO_FLAG_ULTRA_LOW_LATENCY_HP else Protocol.AUDIO_FLAG_BUFFER_BALANCED_40MS
        transportCallbacks?.sendAudioControl(
            command = Protocol.AUDIO_CMD_ACCEPT_RECEIVER,
            targetDeviceId = Protocol.AUDIO_DEVICE_ID_PC,
            volumePct = localVolumePct,
            syncOffsetMs = clockSync.userSyncOffsetMs,
            flags = flags,
            participantState = Protocol.AUDIO_STATE_ACCEPTED,
            label = myDeviceName
        )
        sendClockProbeNow()
        notifyStateChanged()
    }

    /** User tapped [Decline] or [Leave Broadcast] — stops audio cleanly & notifies Host. */
    fun declineOrLeaveReceive() {
        val wasAccepted = (participantState == Protocol.AUDIO_STATE_ACCEPTED)
        participantState = Protocol.AUDIO_STATE_DECLINED
        invitedByLabel = ""
        if (wasAccepted) {
            stopPlayback()
        }
        transportCallbacks?.sendAudioControl(
            command = Protocol.AUDIO_CMD_DECLINE_RECEIVER,
            targetDeviceId = Protocol.AUDIO_DEVICE_ID_PC,
            volumePct = localVolumePct,
            syncOffsetMs = clockSync.userSyncOffsetMs,
            participantState = Protocol.AUDIO_STATE_DECLINED,
            label = myDeviceName
        )
        notifyStateChanged()
    }

    /** User tapped [Deny] on a Reference Source request (never prompts MediaProjection). */
    fun declineSourceRequest() {
        sourceRequestHostLabel = ""
        stopCaptureInternal(notifyHost = false)
        participantState = Protocol.AUDIO_STATE_IDLE
        transportCallbacks?.sendAudioControl(
            command = Protocol.AUDIO_CMD_DECLINE_SOURCE,
            targetDeviceId = Protocol.AUDIO_DEVICE_ID_PC,
            participantState = Protocol.AUDIO_STATE_IDLE,
            label = myDeviceName
        )
        notifyStateChanged()
    }

    /**
     * Called ONLY AFTER user tapped [Allow] in SFR's in-app consent prompt AND granted
     * Android's MediaProjection + RECORD_AUDIO permission.
     */
    fun startPhoneAsSource(projection: MediaProjection, myAssignedSlotId: Int = 1): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onAlert?.invoke("audio_api", 2, "Phone audio capture requires Android 10+")
            declineSourceRequest()
            return false
        }
        stopPlayback()
        stopCaptureInternal(notifyHost = false)

        activeProjection = projection
        sourceRequestHostLabel = ""
        participantState = Protocol.AUDIO_STATE_SOURCE_ACTIVE
        broadcastActive = true
        drmSilentDetected = false

        transportCallbacks?.sendAudioControl(
            command = Protocol.AUDIO_CMD_ACCEPT_SOURCE,
            targetDeviceId = Protocol.AUDIO_DEVICE_ID_PC,
            flags = Protocol.AUDIO_FLAG_ENABLED or Protocol.AUDIO_FLAG_STEREO,
            participantState = Protocol.AUDIO_STATE_SOURCE_ACTIVE,
            label = myDeviceName
        )

        captureRunning.set(true)
        val srcId = myAssignedSlotId.coerceIn(1, 254)
        captureThread = Thread({ runCaptureLoop(projection, srcId) }, "SFR-AudioCapture").apply {
            isDaemon = true
            start()
        }
        notifyStateChanged()
        return true
    }

    fun stopPhoneAsSource() {
        if (participantState == Protocol.AUDIO_STATE_SOURCE_ACTIVE || captureRunning.get()) {
            stopCaptureInternal(notifyHost = true)
            participantState = Protocol.AUDIO_STATE_IDLE
            broadcastActive = false
            notifyStateChanged()
        }
    }

    // -------------------------------------------------------------------------
    // v2.7 Offline Local Intercom — Push-to-Talk (Hold-to-Talk) Capture
    // -------------------------------------------------------------------------

    /**
     * Starts Hold-to-Talk voice capture (48 kHz mono IMA-ADPCM 10ms frames, ~244 B).
     * Requires `RECORD_AUDIO` permission to be checked by the UI before calling.
     */
    @SuppressLint("MissingPermission")
    fun startPttCapture(myAssignedSlotId: Int = 1): Boolean {
        if (!pttRunning.compareAndSet(false, true)) return true
        val srcId = myAssignedSlotId.coerceIn(0, 254)
        transportCallbacks?.sendAudioControl(
            command = Protocol.AUDIO_CMD_PTT_ACTIVE,
            targetDeviceId = Protocol.AUDIO_DEVICE_ID_ALL,
            flags = Protocol.AUDIO_FLAG_ENABLED,
            participantState = participantState,
            label = myDeviceName
        )
        onLocalPttStateOut?.invoke(true, myDeviceName)
        pttThread = Thread({ runPttCaptureLoop(srcId) }, "SFR-PttCapture").apply {
            isDaemon = true
            start()
        }
        notifyStateChanged()
        return true
    }

    fun stopPttCapture() {
        if (!pttRunning.getAndSet(false)) return
        pttThread?.let { t ->
            if (t !== Thread.currentThread()) {
                try { t.join(250) } catch (_: InterruptedException) {}
            }
        }
        pttThread = null
        transportCallbacks?.sendAudioControl(
            command = Protocol.AUDIO_CMD_PTT_ACTIVE,
            targetDeviceId = Protocol.AUDIO_DEVICE_ID_ALL,
            flags = 0,
            participantState = participantState,
            label = myDeviceName
        )
        onLocalPttStateOut?.invoke(false, myDeviceName)
        notifyStateChanged()
    }

    fun onRemotePttState(speaking: Boolean, speakerName: String) {
        if (speaking) {
            val who = speakerName.ifBlank { "Participant" }
            remotePttSpeaker = who
            onAlert?.invoke("audio_ptt_rx", 1, "PTT: $who speaking...")
        } else {
            remotePttSpeaker = ""
        }
        notifyStateChanged()
    }

    fun injectLocalPttFrame(frameSamples: Int, payload: ByteArray, payloadLen: Int) {
        if (payloadLen <= 0 || payloadLen > ImaAdpcmCodec.MONO_10MS_BYTES + 16) return
        if (!playbackRunning.get()) {
            startPlaybackIfNeeded()
        }
        synchronized(pttLock) {
            val w = pttWrite.get()
            var r = pttRead.get()
            while (w - r >= PTT_RING_CAPACITY - 2) r++
            pttRead.set(r)
            val slot = pttSlots[w and PTT_RING_MASK]
            slot.frameSamples = frameSamples.coerceIn(64, ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES)
            slot.payloadLen = payloadLen
            System.arraycopy(payload, 0, slot.payload, 0, payloadLen)
            pttWrite.set(w + 1)
        }
    }

    // -------------------------------------------------------------------------
    // Inbound Protocol Handlers (Called from network thread — zero blocking!)
    // -------------------------------------------------------------------------

    fun onAudioControlReceived(pkt: Protocol.AudioControl) {
        when (pkt.command) {
            Protocol.AUDIO_CMD_INVITE_RECEIVER -> {
                if (participantState == Protocol.AUDIO_STATE_ACCEPTED) {
                    // Already accepted — just refresh label & preset
                    if (pkt.label.isNotBlank()) sourceLabel = pkt.label
                    return
                }
                if (pkt.label.isNotBlank()) {
                    sourceLabel = pkt.label
                    invitedByLabel = pkt.label
                } else {
                    invitedByLabel = "PC"
                }
                broadcastActive = true
                participantState = Protocol.AUDIO_STATE_INVITED
                onAlert?.invoke("audio_invite", 1, "$invitedByLabel wants to share live audio")
                notifyStateChanged()
            }

            Protocol.AUDIO_CMD_REQUEST_SOURCE -> {
                sourceRequestHostLabel = pkt.label.ifBlank { "Host" }
                participantState = Protocol.AUDIO_STATE_SOURCE_PENDING
                onAlert?.invoke("audio_src_req", 1, "$sourceRequestHostLabel requests audio from this phone")
                notifyStateChanged()
            }

            Protocol.AUDIO_CMD_STOP_BROADCAST -> {
                val wasListening = (participantState == Protocol.AUDIO_STATE_ACCEPTED)
                stopCaptureInternal(notifyHost = false)
                broadcastActive = false
                invitedByLabel = ""
                sourceRequestHostLabel = ""
                participantState = Protocol.AUDIO_STATE_IDLE
                sourceVuPct = 0
                if (wasListening && !chimeMixer.isPlaying) {
                    stopPlayback()
                }
                notifyStateChanged()
            }

            Protocol.AUDIO_CMD_SET_RECEIVER_CONFIG -> {
                localVolumePct = pkt.volumePct.coerceIn(0, 100)
                clockSync.setUserSyncOffsetMs(pkt.syncOffsetMs)
                if ((pkt.flags and Protocol.AUDIO_FLAG_BUFFER_BALANCED_40MS) != 0) {
                    ultraLowLatency20ms = false
                    clockSync.setTargetBufferMs(AudioClockSyncController.BUFFER_BALANCED_MS)
                } else if ((pkt.flags and Protocol.AUDIO_FLAG_ULTRA_LOW_LATENCY_HP) != 0) {
                    ultraLowLatency20ms = true
                    clockSync.setTargetBufferMs(AudioClockSyncController.BUFFER_ULTRA_LOW_MS)
                }
                notifyStateChanged()
            }

            Protocol.AUDIO_CMD_SOURCE_STATUS_UPDATE -> {
                broadcastActive = (pkt.flags and Protocol.AUDIO_FLAG_ENABLED) != 0
                sourceVuPct = pkt.vuLevelPct.coerceIn(0, 100)
                sourceDeviceId = pkt.senderId
                if (pkt.label.isNotBlank()) sourceLabel = pkt.label
                val drmNow = (pkt.flags and Protocol.AUDIO_FLAG_DRM_SILENT_DETECTED) != 0
                if (drmNow && !drmSilentDetected) {
                    onAlert?.invoke("audio_drm", 2, "Source app blocks audio capture (DRM silence)")
                }
                drmSilentDetected = drmNow
                notifyStateChanged()
            }

            Protocol.AUDIO_CMD_PARTICIPANT_LEFT_NOTIFY -> {
                // v2.6 Addendum: Play glitch-free additive leave chime ONLY if we are active,
                // NEVER pausing/flushing/recreating AudioTrack!
                val who = pkt.label.ifBlank { "A participant" }
                val wasSource = (pkt.participantState == Protocol.AUDIO_STATE_SOURCE_ACTIVE)
                val msg = if (wasSource) "$who stopped sharing audio" else "$who left audio"
                if (participantState == Protocol.AUDIO_STATE_ACCEPTED ||
                    participantState == Protocol.AUDIO_STATE_SOURCE_ACTIVE
                ) {
                    chimeMixer.triggerLeaveChime()
                    onAlert?.invoke("audio_left", 1, msg)
                }
                notifyStateChanged()
            }

            Protocol.AUDIO_CMD_PTT_ACTIVE -> {
                val speaking = (pkt.flags and Protocol.AUDIO_FLAG_ENABLED) != 0
                onRemotePttState(speaking, pkt.label)
            }
        }
    }

    /** Zero-GC enqueue of incoming 0x14 audio frame directly from network receive thread. */
    fun onAudioFrameReceived(frame: Protocol.AudioFrame) {
        if (frame.payloadLen <= 0 || frame.payloadLen > Protocol.AUDIO_MAX_FRAME_PAYLOAD) return

        // v2.7 Offline PTT voice frames bypass media jitter ring -> dedicated PTT ring + Auto-Ducking!
        if ((frame.codecFlags and Protocol.AUDIO_CODEC_PTT_VOICE_FRAME) != 0) {
            if (participantState == Protocol.AUDIO_STATE_ACCEPTED ||
                participantState == Protocol.AUDIO_STATE_SOURCE_ACTIVE
            ) {
                injectLocalPttFrame(frame.frameSamples, frame.payload, frame.payloadLen)
            }
            return
        }

        // Strict consent enforcement on receiver too: ignore media frames unless ACCEPTED!
        if (participantState != Protocol.AUDIO_STATE_ACCEPTED) return

        synchronized(ringLock) {
            var w = ringWrite.get()
            var r = ringRead.get()
            var queued = w - r
            // Drop-oldest discipline so buffer never builds lag under Wi-Fi jitter spikes
            val maxAllowed = if (ultraLowLatency20ms) 14 else 22
            while (queued >= maxAllowed) {
                r++
                queued = w - r
            }
            ringRead.set(r)

            val slot = ringSlots[w and RING_MASK]
            slot.seqNum = frame.seqNum
            slot.channels = if (frame.channels == 1) 1 else 2
            slot.frameSamples = if (frame.frameSamples in 64..960) frame.frameSamples else ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES
            slot.codecFlags = frame.codecFlags
            slot.payloadLen = frame.payloadLen
            System.arraycopy(frame.payload, 0, slot.payload, 0, frame.payloadLen)
            ringWrite.set(w + 1)
        }
        rxFramesCount.incrementAndGet()

        // Periodic 2-second NTP clock sync probe while receiving
        val nowMs = System.currentTimeMillis()
        val prev = lastClockProbeMs.get()
        if (nowMs - prev >= 2000L && lastClockProbeMs.compareAndSet(prev, nowMs)) {
            sendClockProbeNow()
        }
    }

    fun onAudioClockSyncReply(reply: Protocol.AudioClockSync) {
        val t4Us = System.nanoTime() / 1000L
        if (clockSync.onClockSyncReply(reply.clientT1Us, reply.hostRxT2Us, reply.hostTxT3Us, t4Us)) {
            notifyStateChanged()
        }
    }

    /** Triggered externally (e.g. when Standalone Host runs locally and plays Host chime). */
    fun triggerLocalLeaveChimeAndAlert(message: String) {
        if (playbackRunning.get()) {
            chimeMixer.triggerLeaveChime()
        }
        onAlert?.invoke("audio_left", 1, message)
    }

    /** Play an already-encoded frame directly into local AudioTrack (used when this phone is Host playing Guest audio!). */
    fun injectLocalMonitorFrame(
        seqNum: Int,
        channels: Int,
        frameSamples: Int,
        codecFlags: Int,
        payload: ByteArray,
        payloadLen: Int
    ) {
        if (participantState != Protocol.AUDIO_STATE_ACCEPTED) {
            participantState = Protocol.AUDIO_STATE_ACCEPTED
            broadcastActive = true
            startPlaybackIfNeeded()
        }
        synchronized(ringLock) {
            val w = ringWrite.get()
            var r = ringRead.get()
            while (w - r >= 16) r++
            ringRead.set(r)
            val slot = ringSlots[w and RING_MASK]
            slot.seqNum = seqNum
            slot.channels = if (channels == 1) 1 else 2
            slot.frameSamples = frameSamples.coerceIn(64, 960)
            slot.codecFlags = codecFlags
            slot.payloadLen = payloadLen.coerceAtMost(Protocol.AUDIO_MAX_FRAME_PAYLOAD)
            System.arraycopy(payload, 0, slot.payload, 0, slot.payloadLen)
            ringWrite.set(w + 1)
        }
        rxFramesCount.incrementAndGet()
    }

    fun stopAll() {
        stopPttCapture()
        stopCaptureInternal(notifyHost = false)
        stopPlayback()
        participantState = Protocol.AUDIO_STATE_IDLE
        broadcastActive = false
        invitedByLabel = ""
        sourceRequestHostLabel = ""
        remotePttSpeaker = ""
        sourceVuPct = 0
        autoDuckMixer.reset()
        notifyStateChanged()
    }

    // -------------------------------------------------------------------------
    // Internal Real-Time Playback Loop (Zero GC, Additive Chime Overlay)
    // -------------------------------------------------------------------------

    private fun startPlaybackIfNeeded() {
        if (playbackRunning.compareAndSet(false, true)) {
            playbackThread = Thread({ runPlaybackLoop() }, "SFR-AudioPlay").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun stopPlayback() {
        playbackRunning.set(false)
        playbackThread?.let { t ->
            if (t !== Thread.currentThread()) {
                try { t.join(300) } catch (_: InterruptedException) {}
            }
        }
        playbackThread = null
        clearRing()
    }

    private fun clearRing() {
        synchronized(ringLock) {
            ringRead.set(0)
            ringWrite.set(0)
        }
        synchronized(pttLock) {
            pttRead.set(0)
            pttWrite.set(0)
        }
    }

    private fun sendClockProbeNow() {
        val seq = clockSeq.incrementAndGet() and 0xFFFF
        val t1Us = System.nanoTime() / 1000L
        transportCallbacks?.sendAudioClockProbe(seq, t1Us)
    }

    private fun runPlaybackLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {}

        val sampleRate = ImaAdpcmCodec.DEFAULT_SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3840)
        // Low-latency headphone buffer (~20ms..40ms)
        val targetBytes = maxOf(minBuf, ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES * 2 * 2 * 2)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val fmt = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(targetBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (_: Throwable) {
            try {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(targetBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (_: Throwable) {
                playbackRunning.set(false)
                return
            }
        }

        // Pre-allocated zero-GC decode & mix buffers
        val scratchPayload = ByteArray(Protocol.AUDIO_MAX_FRAME_PAYLOAD)
        val scratchPttPayload = ByteArray(ImaAdpcmCodec.MONO_10MS_BYTES + 16)
        val pcmStereo = ShortArray(ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES * 2)
        val pcmMono = ShortArray(ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES)
        val pttMono = ShortArray(ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES)
        val decLeft = ImaAdpcmCodec.State()
        val decRight = ImaAdpcmCodec.State()
        val decPtt = ImaAdpcmCodec.State()

        var primed = false
        var appliedRate = sampleRate
        var idleSilentFrames = 0

        try {
            track.play()
            while (playbackRunning.get()) {
                var hasFrame = false
                var channels = 2
                var frameSamples = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES
                var codecFlags = 0
                var payloadLen = 0
                var queuedAfterPop = 0

                synchronized(ringLock) {
                    val w = ringWrite.get()
                    val r = ringRead.get()
                    val avail = w - r
                    val targetFrames = (clockSync.effectiveTargetBufferMs() / 10).coerceIn(1, 20)
                    if (!primed) {
                        if (avail >= targetFrames) primed = true
                    }
                    if (primed && avail > 0) {
                        val slot = ringSlots[r and RING_MASK]
                        channels = slot.channels
                        frameSamples = slot.frameSamples
                        codecFlags = slot.codecFlags
                        payloadLen = slot.payloadLen
                        System.arraycopy(slot.payload, 0, scratchPayload, 0, payloadLen)
                        ringRead.set(r + 1)
                        queuedAfterPop = avail - 1
                        hasFrame = true
                    } else {
                        queuedAfterPop = avail
                    }
                }

                // Pop optional PTT voice frame (independent of media jitter ring!)
                var hasPttFrame = false
                var pttLen = 0
                var pttSamples = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES
                synchronized(pttLock) {
                    val pw = pttWrite.get()
                    val pr = pttRead.get()
                    if (pw - pr > 0) {
                        val ps = pttSlots[pr and PTT_RING_MASK]
                        pttLen = ps.payloadLen
                        pttSamples = ps.frameSamples
                        System.arraycopy(ps.payload, 0, scratchPttPayload, 0, pttLen)
                        pttRead.set(pr + 1)
                        hasPttFrame = true
                    }
                }
                if (hasPttFrame) {
                    val dec = ImaAdpcmCodec.decodeMono(scratchPttPayload, 0, pttLen, pttSamples, pttMono, decPtt)
                    if (dec <= 0) hasPttFrame = false
                }

                lastBufferFillMs = queuedAfterPop * 10.0f

                if (!hasFrame) {
                    // Render PTT voice or leave chime seamlessly over silence without touching AudioTrack!
                    if (hasPttFrame || chimeMixer.isPlaying || autoDuckMixer.isDucking) {
                        pcmStereo.fill(0)
                        autoDuckMixer.processStereoFrame(
                            pcmStereo, if (hasPttFrame) pttMono else null, ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES
                        )
                        chimeMixer.mixIntoStereoPcm(pcmStereo, ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES)
                        track.write(pcmStereo, 0, ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES * 2, AudioTrack.WRITE_BLOCKING)
                        idleSilentFrames = 0
                    } else {
                        idleSilentFrames++
                        if (idleSilentFrames > 12) primed = false
                        if (!broadcastActive && participantState != Protocol.AUDIO_STATE_ACCEPTED &&
                            participantState != Protocol.AUDIO_STATE_SOURCE_ACTIVE
                        ) {
                            break
                        }
                        try { Thread.sleep(3) } catch (_: InterruptedException) { break }
                    }
                    continue
                }

                idleSilentFrames = 0
                val nFrames = frameSamples.coerceAtMost(ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES)

                if ((codecFlags and Protocol.AUDIO_CODEC_SILENCE_FRAME) != 0) {
                    pcmStereo.fill(0)
                } else if (channels == 1) {
                    val decoded = ImaAdpcmCodec.decodeMono(scratchPayload, 0, payloadLen, nFrames, pcmMono, decLeft)
                    if (decoded <= 0) {
                        pcmStereo.fill(0)
                    } else {
                        for (i in 0 until decoded) {
                            val s = pcmMono[i]
                            pcmStereo[i * 2] = s
                            pcmStereo[i * 2 + 1] = s
                        }
                    }
                } else {
                    val decoded = ImaAdpcmCodec.decodeStereo(
                        scratchPayload, 0, payloadLen, nFrames, pcmStereo, decLeft, decRight
                    )
                    if (decoded <= 0) pcmStereo.fill(0)
                }

                // Apply local headphone volume (0..100%)
                val vol = localVolumePct
                if (vol < 100) {
                    val totalShorts = nFrames * 2
                    for (i in 0 until totalShorts) {
                        pcmStereo[i] = ((pcmStereo[i].toInt() * vol) / 100).toShort()
                    }
                }

                // Update live VU if playing local monitor or receiving
                sourceVuPct = ImaAdpcmCodec.computeVuPercent(pcmStereo, nFrames * 2)

                // v2.7 Smooth Auto-Ducking (~60ms to 28%, ~200ms release) + PTT voice mix!
                autoDuckMixer.processStereoFrame(pcmStereo, if (hasPttFrame) pttMono else null, nFrames)

                // Glitch-free additive Leave Chime overlay (ZERO pause/flush/recreate!)
                chimeMixer.mixIntoStereoPcm(pcmStereo, nFrames)

                // Imperceptible ±1% clock-drift rate compensation (47520..48480 Hz)
                val desiredRate = clockSync.computeAdaptivePlaybackRateHz(lastBufferFillMs)
                if (abs(desiredRate - appliedRate) >= 6) {
                    try {
                        track.playbackRate = desiredRate
                        appliedRate = desiredRate
                    } catch (_: Throwable) {}
                }

                track.write(pcmStereo, 0, nFrames * 2, AudioTrack.WRITE_BLOCKING)
            }
        } catch (_: Throwable) {
            // Exit cleanly on audio focus / device teardown
        } finally {
            try { track.stop() } catch (_: Throwable) {}
            try { track.release() } catch (_: Throwable) {}
            playbackRunning.set(false)
        }
    }

    // -------------------------------------------------------------------------
    // Phone-as-Reference-Source Loop (Android 10+ AudioPlaybackCapture)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop(projection: MediaProjection, sourceId: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            captureRunning.set(false)
            return
        }
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {}

        val sampleRate = ImaAdpcmCodec.DEFAULT_SAMPLE_RATE
        val frameSamples = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES // 480 frames = 10 ms
        val shortsPerFrame = frameSamples * 2 // 960 shorts stereo

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(shortsPerFrame * 4)

        val record = try {
            val captureCfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf, shortsPerFrame * 2 * 4))
                .setAudioPlaybackCaptureConfig(captureCfg)
                .build()
        } catch (_: Throwable) {
            onAlert?.invoke("audio_cap_err", 2, "Unable to start system audio capture")
            captureRunning.set(false)
            return
        }

        val pcmIn = ShortArray(shortsPerFrame)
        val adpcmOut = ByteArray(ImaAdpcmCodec.STEREO_10MS_BYTES)
        val encLeft = ImaAdpcmCodec.State()
        val encRight = ImaAdpcmCodec.State()

        var consecutiveSilentFrames = 0
        var lastStatusSentMs = 0L

        try {
            record.startRecording()
            while (captureRunning.get()) {
                var offset = 0
                while (offset < shortsPerFrame && captureRunning.get()) {
                    val got = record.read(pcmIn, offset, shortsPerFrame - offset, AudioRecord.READ_BLOCKING)
                    if (got <= 0) break
                    offset += got
                }
                if (offset < shortsPerFrame) continue

                var peak = 0
                for (i in 0 until shortsPerFrame) {
                    val v = abs(pcmIn[i].toInt())
                    if (v > peak) peak = v
                }

                val vu = ImaAdpcmCodec.computeVuPercent(pcmIn, shortsPerFrame)
                sourceVuPct = vu

                if (peak <= 2) {
                    consecutiveSilentFrames++
                    if (consecutiveSilentFrames == 250 && !drmSilentDetected) {
                        // ~2.5s of pure digital zero during active capture -> warn about DRM/protected apps
                        drmSilentDetected = true
                        onAlert?.invoke("audio_drm", 2, "No audio detected — some apps block playback capture (DRM)")
                        notifyStateChanged()
                    }
                } else {
                    consecutiveSilentFrames = 0
                    if (drmSilentDetected) {
                        drmSilentDetected = false
                        notifyStateChanged()
                    }
                }

                val encBytes = ImaAdpcmCodec.encodeStereo(pcmIn, frameSamples, encLeft, encRight, adpcmOut, 0)
                if (encBytes > 0) {
                    val seq = captureSeq.incrementAndGet() and 0xFFFF
                    val tsUs = (System.nanoTime() / 1000L).toInt()
                    val codecFlags = Protocol.AUDIO_CODEC_IMA_ADPCM or Protocol.AUDIO_CODEC_STEREO or
                        (if (peak <= 2) Protocol.AUDIO_CODEC_SILENCE_FRAME else 0)
                    transportCallbacks?.sendAudioFrame(
                        sourceId = sourceId,
                        seqNum = seq,
                        codecFlags = codecFlags,
                        channels = 2,
                        frameSamples = frameSamples,
                        hostTimestampUs = tsUs,
                        payload = adpcmOut,
                        payloadLen = encBytes
                    )
                    txFramesCount.incrementAndGet()
                }

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastStatusSentMs >= 200L) {
                    lastStatusSentMs = nowMs
                    val flags = Protocol.AUDIO_FLAG_ENABLED or Protocol.AUDIO_FLAG_STEREO or
                        (if (drmSilentDetected) Protocol.AUDIO_FLAG_DRM_SILENT_DETECTED else 0)
                    transportCallbacks?.sendAudioControl(
                        command = Protocol.AUDIO_CMD_SOURCE_STATUS_UPDATE,
                        targetDeviceId = Protocol.AUDIO_DEVICE_ID_PC,
                        vuLevelPct = vu,
                        flags = flags,
                        participantState = Protocol.AUDIO_STATE_SOURCE_ACTIVE,
                        label = myDeviceName
                    )
                    notifyStateChanged()
                }
            }
        } catch (_: Throwable) {
            // Stop cleanly on projection revoke
        } finally {
            try { record.stop() } catch (_: Throwable) {}
            try { record.release() } catch (_: Throwable) {}
            captureRunning.set(false)
        }
    }

    private fun stopCaptureInternal(notifyHost: Boolean) {
        captureRunning.set(false)
        captureThread?.let { t ->
            if (t !== Thread.currentThread()) {
                try { t.join(350) } catch (_: InterruptedException) {}
            }
        }
        captureThread = null
        try { activeProjection?.stop() } catch (_: Throwable) {}
        activeProjection = null
        drmSilentDetected = false

        if (notifyHost) {
            transportCallbacks?.sendAudioControl(
                command = Protocol.AUDIO_CMD_STOP_BROADCAST,
                targetDeviceId = Protocol.AUDIO_DEVICE_ID_PC,
                participantState = Protocol.AUDIO_STATE_IDLE,
                label = myDeviceName
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun runPttCaptureLoop(sourceId: Int) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {}

        val sampleRate = ImaAdpcmCodec.DEFAULT_SAMPLE_RATE
        val frameSamples = ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES // 480 mono samples = 10 ms
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSamples * 4)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, frameSamples * 2 * 4)
            )
        } catch (_: Throwable) {
            onAlert?.invoke("ptt_mic_err", 2, "Unable to open microphone for Push-to-Talk")
            pttRunning.set(false)
            notifyStateChanged()
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            try { record.release() } catch (_: Throwable) {}
            onAlert?.invoke("ptt_mic_err", 2, "Microphone unavailable for Push-to-Talk")
            pttRunning.set(false)
            notifyStateChanged()
            return
        }

        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Throwable) {}
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Throwable) {}

        val monoIn = ShortArray(frameSamples)
        val adpcmOut = ByteArray(ImaAdpcmCodec.MONO_10MS_BYTES)
        val encState = ImaAdpcmCodec.State()

        try {
            record.startRecording()
            while (pttRunning.get()) {
                var offset = 0
                while (offset < frameSamples && pttRunning.get()) {
                    val got = record.read(monoIn, offset, frameSamples - offset, AudioRecord.READ_BLOCKING)
                    if (got <= 0) break
                    offset += got
                }
                if (offset < frameSamples) continue

                val encBytes = ImaAdpcmCodec.encodeMono(monoIn, frameSamples, encState, adpcmOut, 0)
                if (encBytes > 0) {
                    val seq = pttSeq.incrementAndGet() and 0xFFFF
                    val tsUs = (System.nanoTime() / 1000L).toInt()
                    val codecFlags = Protocol.AUDIO_CODEC_IMA_ADPCM or Protocol.AUDIO_CODEC_PTT_VOICE_FRAME
                    transportCallbacks?.sendAudioFrame(
                        sourceId = sourceId,
                        seqNum = seq,
                        codecFlags = codecFlags,
                        channels = 1,
                        frameSamples = frameSamples,
                        hostTimestampUs = tsUs,
                        payload = adpcmOut,
                        payloadLen = encBytes
                    )
                    onLocalPttFrameOut?.invoke(seq, tsUs, adpcmOut, encBytes)
                    txFramesCount.incrementAndGet()
                }
            }
        } catch (_: Throwable) {
            // Clean exit on mic revoke
        } finally {
            try { aec?.release() } catch (_: Throwable) {}
            try { ns?.release() } catch (_: Throwable) {}
            try { record.stop() } catch (_: Throwable) {}
            try { record.release() } catch (_: Throwable) {}
            pttRunning.set(false)
        }
    }

    private fun notifyStateChanged() {
        onStateChanged?.invoke(getSnapshot())
    }

    companion object {
        private const val RING_CAPACITY = 32
        private const val RING_MASK = RING_CAPACITY - 1
        private const val PTT_RING_CAPACITY = 16
        private const val PTT_RING_MASK = PTT_RING_CAPACITY - 1
    }
}
