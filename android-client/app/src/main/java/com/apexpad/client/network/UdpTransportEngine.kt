package com.apexpad.client.network

import android.net.Network
import android.os.Process
import com.apexpad.client.clipboard.ClipboardCodec
import com.apexpad.client.keyboard.UdpKeyboardRetryQueue
import com.apexpad.client.model.ConfigBackupManager
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.security.PacketAuth
import com.apexpad.client.security.ReplayWindow64
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * Dedicated high-priority, zero-GC v2 network transport thread supporting:
 *  1. Raw UDP over 5GHz Wi-Fi LAN / Hotspot / USB Tethering (RNDIS) with explicit physical
 *     non-VPN Android Network socket binding (`physicalNetwork.bindSocket`) to bypass TUN VPNs.
 *  2. Optional ADB reverse TCP fallback (`127.0.0.1:27015`, TCP_NODELAY) — NEVER bound to Wi-Fi.
 *  3. v2 16-byte Heartbeat carrying 0.1 ms precision RTT (`client_rtt_ms_x10`), phone battery
 *     percentage + charging state, and USB/Wi-Fi transport flags.
 *  4. Seamless Background Keep-Alive (1 Hz low-power Heartbeat when minimized) and automatic
 *     socket re-bind on VPN toggles or >1.2s silent stalls.
 */
class UdpTransportEngine {

    enum class TransportMode {
        UDP,
        ADB_TCP
    }

    enum class LinkBadge {
        DISCONNECTED,
        WIFI,
        USB
    }

    interface FeedbackListener {
        /** Called directly on the network thread with zero allocations. */
        fun onHapticFeedback(
            assignedSlot: Int,
            largeMotor: Int,
            smallMotor: Int,
            ledR: Int,
            ledG: Int,
            ledB: Int,
            isXbox360Mode: Boolean
        )
    }

    interface RecoveryListener {
        /** Fired on the network thread when connection stalls >1.2s so service can probe fallback paths. */
        fun onConnectionStalled(host: String, port: Int, mode: TransportMode)
        fun onConnectedStateChanged(connected: Boolean)
    }

    interface PairingEventListener {
        fun onPairingChallenge(pinCode: String)
        fun onPairingApproved(newSharedKey: ByteArray?, viaQr: Boolean)
        fun onPairingRejected()
    }

    val clientId: Int = ThreadLocalRandom.current().nextInt(1, 256)
    val profiler: NetworkProfiler = NetworkProfiler()

    @Volatile var feedbackListener: FeedbackListener? = null
    @Volatile var recoveryListener: RecoveryListener? = null
    @Volatile var pairingEventListener: PairingEventListener? = null
    @Volatile var physicalNetworkProvider: ((hostIp: String) -> Network?)? = null
    @Volatile var clipboardChunkListener: ((Protocol.ClipboardChunk) -> Unit)? = null
    @Volatile var remoteStateListener: ((micMuted: Boolean, micValid: Boolean) -> Unit)? = null
    @Volatile var systemTelemetryListener: ((Protocol.SystemTelemetry) -> Unit)? = null
    @Volatile var systemSpecsListener: ((Protocol.SystemSpecs) -> Unit)? = null
    @Volatile var profileHintListener: ((Protocol.ActiveProfileHint) -> Unit)? = null
    @Volatile var macroAckListener: ((seqNum: Int, statusFlags: Int) -> Unit)? = null
    @Volatile var racingTelemetryListener: ((Protocol.RacingTelemetry) -> Unit)? = null
    @Volatile var configSyncChunkListener: ((Protocol.ConfigSyncChunk) -> Unit)? = null
    @Volatile var configSyncAckListener: ((transferId: Int, chunkIndex: Int) -> Unit)? = null
    @Volatile var audioControlListener: ((Protocol.AudioControl) -> Unit)? = null
    @Volatile var audioFrameListener: ((Protocol.AudioFrame) -> Unit)? = null
    @Volatile var audioClockReplyListener: ((Protocol.AudioClockSync) -> Unit)? = null
    @Volatile var capabilityListener: ((Protocol.CapabilityHandshake) -> Unit)? = null
    @Volatile var systemStateListener: ((Protocol.SystemState) -> Unit)? = null
    @Volatile var mirrorControlListener: ((Protocol.MirrorControl) -> Unit)? = null
    @Volatile var mirrorFrameListener: ((Protocol.MirrorFrameChunk) -> Unit)? = null
    @Volatile var powerControlListener: ((Protocol.PowerControl) -> Unit)? = null
    @Volatile var connectedRosterListener: ((Protocol.ConnectedRoster) -> Unit)? = null
    @Volatile var authorityMiniGameListener: ((Protocol.AuthorityMiniGame) -> Unit)? = null
    @Volatile var audioProcessListener: ((Protocol.AudioProcessControl) -> Unit)? = null
    @Volatile var remoteActionErrorListener: ((actionId: Byte, reason: String) -> Unit)? = null
    /** Split-route override for Android 10+ Local-Only Hotspot peer Wi-Fi (preserves Guest 4G/5G!). */
    @Volatile var localRoomNetworkOverride: Network? = null
    /** v2.9: Serverless Bluetooth HID direct sink (routes Trackpad/Keyboard/Remote/Gamepad/F1 Wheel when connected!). */
    @Volatile var bluetoothHidSink: com.apexpad.client.bluetooth.BluetoothHidEngine? = null

    // ---- Live connection & HUD telemetry (read lock-free) ----
    @Volatile var isConnected: Boolean = false
        private set
    @Volatile var assignedSlot: Int = 0
        private set
    @Volatile var rttMs: Int = 0
        private set
    @Volatile var rttMsX10: Int = 0
        private set
    @Volatile var packetLossPerMille: Int = 0
        private set
    @Volatile var activeEmulationMode: Byte = Protocol.EMU_MODE_XBOX360
        private set
    @Volatile var ledR: Int = 0
        private set
    @Volatile var ledG: Int = 110
        private set
    @Volatile var ledB: Int = 255
        private set
    @Volatile var linkBadge: LinkBadge = LinkBadge.DISCONNECTED
        private set
    @Volatile var targetHost: String = ""
        private set
    @Volatile var targetPort: Int = Protocol.DEFAULT_SERVER_PORT
        private set
    @Volatile var transportMode: TransportMode = TransportMode.UDP
        private set
    @Volatile var isServerElevated: Boolean = false
        private set
    @Volatile var isServerAuthRequired: Boolean = false
        private set
    @Volatile var isSessionAuthenticated: Boolean = false
        private set
    @Volatile var activePairingPin: String = ""
        private set
    @Volatile var isPcMicMuted: Boolean = false
        private set
    @Volatile var isPcMicStateValid: Boolean = false
        private set
    @Volatile var isPcSpeakerMuted: Boolean = false
        private set
    @Volatile var pcSpeakerVolPct: Int = 100
        private set
    @Volatile var peerCapabilityReceived: Boolean = false
        private set
    @Volatile var peerFeatureBitmask: Long = Protocol.SFR_V28_ALL_CAPABILITIES
        private set
    @Volatile var peerVersionStr: String = ""
        private set
    @Volatile var peerPrimaryMacStr: String = ""
        private set
    @Volatile var lastServerResponseMs: Long = 0L
        private set
    @Volatile var lastSendSuccessMs: Long = 0L
        private set
    @Volatile var batteryInfoByte: Byte = Protocol.BATTERY_UNKNOWN.toByte()

    // ---- Lock-free staged Controller input state ----
    @Volatile private var stagedButtons: Int = 0
    @Volatile private var stagedLx: Short = 0
    @Volatile private var stagedLy: Short = 0
    @Volatile private var stagedRx: Short = 0
    @Volatile private var stagedRy: Short = 0
    @Volatile private var stagedL2: Int = 0
    @Volatile private var stagedR2: Int = 0
    @Volatile private var stagedGyroX: Short = 0
    @Volatile private var stagedGyroY: Short = 0
    @Volatile private var stagedGyroZ: Short = 0
    @Volatile private var stagedAccelX: Short = 0
    @Volatile private var stagedAccelY: Short = 0
    @Volatile private var stagedAccelZ: Short = 0

    // ---- Lock-free staged Mouse relative accumulators ----
    private val pendingMouseDx = AtomicInteger(0)
    private val pendingMouseDy = AtomicInteger(0)
    private val pendingScrollX = AtomicInteger(0)
    private val pendingScrollY = AtomicInteger(0)
    @Volatile private var stagedMouseButtons: Int = 0

    // ---- Wakeup & control flags ----
    private val running = AtomicBoolean(false)
    @Volatile private var transmitPaused: Boolean = false
    @Volatile private var backgroundKeepAlive: Boolean = false
    @Volatile private var controllerActiveMode: Boolean = true
    @Volatile private var controllerDirty: Boolean = false
    @Volatile private var mouseDirty: Boolean = false
    @Volatile private var forceNeutralPending: Boolean = false
    @Volatile private var pendingEmulationModeReq: Byte = Protocol.EMU_MODE_KEEP
    @Volatile private var forceHeartbeatPending: Boolean = false
    @Volatile private var rebindSocketPending: Boolean = false
    @Volatile private var monitorSubscribed: Boolean = false
    @Volatile private var monitorHighRate2Hz: Boolean = false
    @Volatile private var racingModeActive: Boolean = false
    @Volatile private var audioStreamingActive: Boolean = false
    @Volatile private var forcePairingRequestPending: Boolean = false
    @Volatile private var forceCapabilityPending: Boolean = false

    // ---- v2.7 Window Mirror Control (0x18) & Power Control (0x1A) Queues ----
    private class OutMirrorCtrl(
        val seqNum: Int,
        val command: Byte,
        val actionOrFps: Int,
        val param1: Int,
        val param2: Int,
        val scrollDelta: Int,
        val hwndHash: Long,
        val label: String
    )
    private val mirrorCtrlLock = Any()
    private val outMirrorCtrlQueue = ArrayDeque<OutMirrorCtrl>()
    @Volatile private var hasPendingMirrorCtrl = false
    private var mirrorCtrlSeq = 0

    private class OutPowerCtrl(
        val seqNum: Int,
        val command: Byte,
        val mode: Int,
        val minutes: Int
    )
    private val powerCtrlLock = Any()
    private val outPowerCtrlQueue = ArrayDeque<OutPowerCtrl>()
    @Volatile private var hasPendingPowerCtrl = false
    private var powerCtrlSeq = 0
    private var capabilitySeq = 0

    // ---- v2.8 Authority & Graphical Mini-Game Queue (0x1C, SipHash 0xAA authenticated) ----
    private class OutAuthorityGame(
        val seqNum: Int,
        val command: Byte,
        val gameType: Int,
        val targetDeviceId: Int,
        val targetMask: Int,
        val roundId: Int,
        val moveValue: Int,
        val label: String
    )
    private val authGameLock = Any()
    private val outAuthGameQueue = ArrayDeque<OutAuthorityGame>()

    private data class OutAudioProcess(
        val seqNum: Int,
        val command: Byte,
        val targetPid: Long
    )
    private val audioProcLock = Any()
    private var audioProcSeq = 0
    @Volatile private var hasPendingAudioProc = false
    private val outAudioProcQueue = ArrayDeque<OutAudioProcess>()
    @Volatile private var hasPendingAuthGame = false
    private var authGameSeq = 0

    // ---- v2.5 SipHash-2-4 Auth & Pairing State (zero GC on hot path) ----
    @Volatile private var deviceId16: ByteArray = ByteArray(16)
    @Volatile private var deviceNameStr: String = "Android"
    @Volatile private var sharedKey16: ByteArray? = null
    @Volatile private var pendingQrToken16: ByteArray? = null
    private var pairSeq: Int = 0
    private var lastPairReqMs: Long = 0L
    private var authApprovedAtMs: Long = 0L
    private var pairRejectedCooldownUntilMs: Long = 0L
    private var txAuthCounter: Int = 0
    private val rxAuthReplay = ReplayWindow64()
    private val authCounterScratch = IntArray(1)
    private val pairScratch32 = ByteArray(32)
    private val reauthProofScratch = ByteArray(32)

    @Volatile private var workerThread: Thread? = null

    // ---- Zero-GC Keyboard Submit Ring (64 primitive slots) ----
    private val keySubmitLock = Any()
    private val keyQKind = ByteArray(KEY_QUEUE_CAP)
    private val keyQMods = IntArray(KEY_QUEUE_CAP)
    private val keyQCode = IntArray(KEY_QUEUE_CAP)
    private val keyQScan = IntArray(KEY_QUEUE_CAP)
    private val keyQFlags = IntArray(KEY_QUEUE_CAP)
    private var keyQReadIdx = 0
    private var keyQWriteIdx = 0
    @Volatile private var keyQCount = 0
    private val udpKeyRetryQueue = UdpKeyboardRetryQueue()
    private var activeUdpChannelForRetry: DatagramChannel? = null
    private val udpRetrySender = UdpKeyboardRetryQueue.PacketSender { seq, kind, mods, vk, sc, flg, ts ->
        val ch = activeUdpChannelForRetry ?: return@PacketSender
        Protocol.encodeKeyboardEvent(txKeyBuf, clientId, seq, kind, mods, vk, sc, flg, ts)
        if (!safeUdpWrite(ch, txKeyBuf, monotonicMs())) {
            rebindSocketPending = true
        }
    }

    // ---- Lightweight Remote Action Queue (0x08, 8-slot zero-GC primitive ring + UDP retry) ----
    private val remoteLock = Any()
    private val remoteQAction = ByteArray(16)
    private var remoteQRead = 0
    private var remoteQWrite = 0
    @Volatile private var remoteQCount = 0
    private val pendingRemoteActive = BooleanArray(8)
    private val pendingRemoteSeq = IntArray(8)
    private val pendingRemoteAction = ByteArray(8)
    private val pendingRemoteTs = IntArray(8)
    private val pendingRemoteRetries = IntArray(8)
    private val pendingRemoteNextMs = LongArray(8)
    private var pendingRemoteCount = 0
    private var remoteSeq = 0

    // ---- Paced Outbound Clipboard Chunk Queue (0x07, off real-time gameplay path) ----
    private class OutClipChunk(
        val transferId: Int,
        val chunkIndex: Int,
        val totalChunks: Int,
        val flags: Int,
        val payload: ByteArray,
        var retriesLeft: Int,
        var nextSendMs: Long
    )
    private val clipLock = Any()
    private val outClipQueue = ArrayDeque<OutClipChunk>()
    @Volatile private var hasPendingClipOut = false
    private var clipTransferSeq = 0

    // ---- Stream Deck / Timed Action Macro Queue (0x0A + 0x0D reliable UDP ACK) ----
    private class OutMacroItem(
        val seqNum: Int,
        val actionType: Byte,
        val payload: ByteArray,
        var retriesLeft: Int,
        var nextSendMs: Long
    )
    private val macroLock = Any()
    private val outMacroQueue = ArrayDeque<OutMacroItem>()
    @Volatile private var hasPendingMacroOut = false
    private var macroSeq = 0

    // ---- Paced Outbound Config/Stream Deck Sync Queue (0x11 + 0x12 reliable ACK) ----
    private class OutConfigSyncChunk(
        val transferId: Int,
        val chunkIndex: Int,
        val totalChunks: Int,
        val flags: Int,
        val payload: ByteArray,
        var retriesLeft: Int,
        var nextSendMs: Long
    )
    private val configSyncLock = Any()
    private val outConfigSyncQueue = ArrayDeque<OutConfigSyncChunk>()
    @Volatile private var hasPendingConfigSyncOut = false
    private var configSyncTransferSeq = 0

    // ---- Audio Broadcast v2.6 Queues (0x13 control, 0x14 zero-GC drop-oldest frame ring, 0x15 NTP probe) ----
    private class OutAudioCtrl(
        val seqNum: Int,
        val command: Byte,
        val targetDeviceId: Int,
        val volumePct: Int,
        val vuLevelPct: Int,
        val syncOffsetMs: Int,
        val flags: Int,
        val participantState: Byte,
        val label: String
    )
    private val audioCtrlLock = Any()
    private val outAudioCtrlQueue = ArrayDeque<OutAudioCtrl>()
    @Volatile private var hasPendingAudioCtrl = false
    private var audioCtrlSeq = 0

    private class OutAudioFrameSlot {
        var sourceId: Int = 1
        var seqNum: Int = 0
        var codecFlags: Int = 0
        var channels: Int = 2
        var frameSamples: Int = Protocol.AUDIO_DEFAULT_FRAME_SAMPLES
        var hostTimestampUs: Int = 0
        var payloadLen: Int = 0
        val payload: ByteArray = ByteArray(Protocol.AUDIO_MAX_FRAME_PAYLOAD)
    }
    private val audioFrameLock = Any()
    private val outAudioFrameSlots = Array(8) { OutAudioFrameSlot() }
    private var outAudioFrameRead = 0
    private var outAudioFrameWrite = 0
    @Volatile private var hasPendingAudioFrame = false

    @Volatile private var pendingAudioClockProbe = false
    @Volatile private var pendingAudioClockSeq = 0
    @Volatile private var pendingAudioClockT1Us = 0L

    // ---- Pre-allocated Direct ByteBuffers & reusable holders (ZERO GC!) ----
    private val txCtrlBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_CONTROLLER_PACKET)
    private val txMouseBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_MOUSE_PACKET)
    private val txHbBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_HEARTBEAT_PACKET)
    private val txKeyBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_KEYBOARD_PACKET)
    private val txRemoteBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_REMOTE_ACTION_PACKET)
    private val txMacroBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(
        Protocol.SIZE_ACTION_MACRO_HEADER + Protocol.MACRO_MAX_PAYLOAD_BYTES
    )
    private val txClipBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(
        Protocol.SIZE_CLIPBOARD_HEADER + Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD
    )
    private val txClipAckBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_CLIPBOARD_ACK_PACKET)
    private val txPairBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_PAIRING_PACKET)
    private val txConfigSyncBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(
        Protocol.SIZE_CONFIG_SYNC_HEADER + Protocol.CONFIG_SYNC_MAX_CHUNK_PAYLOAD
    )
    private val txConfigSyncAckBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_CONFIG_SYNC_ACK_PACKET)
    private val txAudioCtrlBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_AUDIO_CONTROL_PACKET)
    private val txAudioFrameBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(
        Protocol.SIZE_AUDIO_FRAME_HEADER + Protocol.AUDIO_MAX_FRAME_PAYLOAD
    )
    private val txAudioClockBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_AUDIO_CLOCK_PACKET)
    private val txCapBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_CAPABILITY_PACKET)
    private val txMirrorCtrlBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_MIRROR_CTRL_PACKET)
    private val txPowerCtrlBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_POWER_CTRL_PACKET)
    private val txAuthGameBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_AUTHORITY_GAME_PACKET)
    private val txAudioProcBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(Protocol.SIZE_AUDIO_PROCESS_PACKET)
    private val txAuthBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(
        Protocol.SIZE_AUTH_ENVELOPE_HEADER + Protocol.AUTH_MAX_INNER_BYTES + Protocol.SIZE_AUTH_TAG_BYTES
    )
    private val rxBuf: ByteBuffer = Protocol.allocateDirectLittleEndian(4096)

    // Pre-allocated 16-entry ring for 0.1 ms precision RTT measurement via System.nanoTime()
    private val hbSeqRing = IntArray(16) { -1 }
    private val hbSentNsRing = LongArray(16)
    private var hbRingHead = 0

    private val hapticHolder = Protocol.HapticFeedback()
    private val heartbeatHolder = Protocol.HeartbeatReply()
    private val keyAckHolder = Protocol.KeyboardAck()
    private val clipChunkHolder = Protocol.ClipboardChunk()
    private val remoteReplyHolder = Protocol.RemoteActionReply()
    private val clipAckHolder = Protocol.ClipboardAck()
    private val sysTelemetryHolder = Protocol.SystemTelemetry()
    private val profileHintHolder = Protocol.ActiveProfileHint()
    private val macroAckHolder = Protocol.ActionMacroAck()
    private val sysSpecsHolder = Protocol.SystemSpecs()
    private val pairingHolder = Protocol.PairingHandshake()
    private val racingTelHolder = Protocol.RacingTelemetry()
    private val configSyncChunkHolder = Protocol.ConfigSyncChunk()
    private val configSyncAckHolder = Protocol.ConfigSyncAck()
    private val audioCtrlHolder = Protocol.AudioControl()
    private val audioFrameHolder = Protocol.AudioFrame()
    private val audioClockHolder = Protocol.AudioClockSync()
    private val capabilityHolder = Protocol.CapabilityHandshake()
    private val systemStateHolder = Protocol.SystemState()
    private val mirrorCtrlHolder = Protocol.MirrorControl()
    private val mirrorFrameHolder = Protocol.MirrorFrameChunk()
    private val powerCtrlHolder = Protocol.PowerControl()
    private val rosterHolder = Protocol.ConnectedRoster()
    private val authorityGameHolder = Protocol.AuthorityMiniGame()
    private val audioProcessHolder = Protocol.AudioProcessControl()
    private val profileNameScratch = ByteArray(36)
    private val specsScratch64 = ByteArray(64)
    private val tcpFramer = TcpStreamFramer(
        hapticHolder = hapticHolder,
        heartbeatHolder = heartbeatHolder,
        kbAckHolder = keyAckHolder,
        clipChunkHolder = clipChunkHolder,
        remoteReplyHolder = remoteReplyHolder,
        clipAckHolder = clipAckHolder,
        sysTelemetryHolder = sysTelemetryHolder,
        profileHintHolder = profileHintHolder,
        macroAckHolder = macroAckHolder,
        sysSpecsHolder = sysSpecsHolder,
        pairingHolder = pairingHolder,
        racingTelHolder = racingTelHolder,
        configSyncChunkHolder = configSyncChunkHolder,
        configSyncAckHolder = configSyncAckHolder,
        audioControlHolder = audioCtrlHolder,
        audioFrameHolder = audioFrameHolder,
        audioClockHolder = audioClockHolder,
        capabilityHolder = capabilityHolder,
        systemStateHolder = systemStateHolder,
        mirrorCtrlHolder = mirrorCtrlHolder,
        mirrorFrameHolder = mirrorFrameHolder,
        powerCtrlHolder = powerCtrlHolder,
        rosterHolder = rosterHolder,
        authorityGameHolder = authorityGameHolder,
        audioProcessHolder = audioProcessHolder,
        authKeyProvider = { sharedKey16 },
        authReplayWindow = rxAuthReplay
    )
    private var activeTcpChannelForAck: SocketChannel? = null

    private var ctrlSeq: Int = 0
    private var mouseSeq: Int = 0
    private var hbSeq: Int = 0
    private var keySeq: Int = 0
    private var rttEmaMs: Float = -1.0f

    private val tcpFrameConsumer = object : TcpStreamFramer.FrameConsumer {
        override fun onHapticFrame(haptic: Protocol.HapticFeedback) {
            handleHapticDecoded(haptic)
        }

        override fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply) {
            handleHeartbeatDecoded(heartbeat, monotonicMs(), System.nanoTime())
        }

        override fun onKeyboardAckFrame(ack: Protocol.KeyboardAck) {
            udpKeyRetryQueue.onAckReceived(ack.ackSeqNum)
        }

        override fun onClipboardChunkFrame(chunk: Protocol.ClipboardChunk) {
            val ch = activeTcpChannelForAck
            if (ch != null) {
                Protocol.encodeClipboardAck(txClipAckBuf, clientId, chunk.transferId, chunk.chunkIndex, chunk.flags)
                writeAllTcp(ch, txClipAckBuf, monotonicMs())
            }
            clipboardChunkListener?.invoke(chunk)
        }

        override fun onRemoteActionReplyFrame(reply: Protocol.RemoteActionReply) {
            handleRemoteActionReply(reply)
        }

        override fun onClipboardAckFrame(ack: Protocol.ClipboardAck) {
            clearPendingClipboardChunk(ack.transferId, ack.chunkIndex)
        }

        override fun onSystemTelemetryFrame(telemetry: Protocol.SystemTelemetry) {
            systemTelemetryListener?.invoke(telemetry)
        }

        override fun onProfileHintFrame(hint: Protocol.ActiveProfileHint) {
            profileHintListener?.invoke(hint)
        }

        override fun onActionMacroAckFrame(ack: Protocol.ActionMacroAck) {
            handleActionMacroAck(ack)
        }

        override fun onSystemSpecsFrame(specs: Protocol.SystemSpecs) {
            profiler.recordRxPacket(monotonicMs())
            systemSpecsListener?.invoke(specs)
        }

        override fun onPairingFrame(pairing: Protocol.PairingHandshake) {
            profiler.recordRxPacket(monotonicMs())
            handlePairingDecoded(pairing, monotonicMs())
        }

        override fun onRacingTelemetryFrame(racing: Protocol.RacingTelemetry) {
            profiler.recordRxPacket(monotonicMs())
            racingTelemetryListener?.invoke(racing)
        }

        override fun onConfigSyncChunkFrame(chunk: Protocol.ConfigSyncChunk) {
            profiler.recordRxPacket(monotonicMs())
            val ch = activeTcpChannelForAck
            if (ch != null) {
                Protocol.encodeConfigSyncAck(txConfigSyncAckBuf, clientId, chunk.transferId, chunk.chunkIndex, chunk.flags)
                writeAllTcp(ch, txConfigSyncAckBuf, monotonicMs())
            }
            configSyncChunkListener?.invoke(chunk)
        }

        override fun onConfigSyncAckFrame(ack: Protocol.ConfigSyncAck) {
            profiler.recordRxPacket(monotonicMs())
            clearPendingConfigSyncChunk(ack.transferId, ack.chunkIndex)
            configSyncAckListener?.invoke(ack.transferId, ack.chunkIndex)
        }

        override fun onAudioControlFrame(ctrl: Protocol.AudioControl) {
            profiler.recordRxPacket(monotonicMs())
            audioControlListener?.invoke(ctrl)
        }

        override fun onAudioFrame(frame: Protocol.AudioFrame) {
            profiler.recordRxPacket(monotonicMs())
            audioFrameListener?.invoke(frame)
        }

        override fun onAudioClockSyncFrame(clock: Protocol.AudioClockSync) {
            profiler.recordRxPacket(monotonicMs())
            audioClockReplyListener?.invoke(clock)
        }

        override fun onCapabilityFrame(cap: Protocol.CapabilityHandshake) {
            profiler.recordRxPacket(monotonicMs())
            handleCapabilityDecoded(cap)
        }

        override fun onSystemStateFrame(state: Protocol.SystemState) {
            profiler.recordRxPacket(monotonicMs())
            handleSystemStateDecoded(state)
        }

        override fun onMirrorControlFrame(ctrl: Protocol.MirrorControl) {
            profiler.recordRxPacket(monotonicMs())
            mirrorControlListener?.invoke(ctrl)
        }

        override fun onMirrorFrameChunk(chunk: Protocol.MirrorFrameChunk) {
            profiler.recordRxPacket(monotonicMs())
            mirrorFrameListener?.invoke(chunk)
        }

        override fun onPowerControlFrame(power: Protocol.PowerControl) {
            profiler.recordRxPacket(monotonicMs())
            powerControlListener?.invoke(power)
        }

        override fun onConnectedRosterFrame(roster: Protocol.ConnectedRoster) {
            profiler.recordRxPacket(monotonicMs())
            connectedRosterListener?.invoke(roster)
        }

        override fun onAuthorityMiniGameFrame(game: Protocol.AuthorityMiniGame) {
            profiler.recordRxPacket(monotonicMs())
            authorityMiniGameListener?.invoke(game)
        }

        override fun onAudioProcessFrame(proc: Protocol.AudioProcessControl) {
            profiler.recordRxPacket(monotonicMs())
            audioProcessListener?.invoke(proc)
        }
    }

    val isRunning: Boolean
        get() = running.get()

    val isWorkerAlive: Boolean
        get() = running.get() && (workerThread?.isAlive == true)

    fun connect(
        host: String,
        port: Int = Protocol.DEFAULT_SERVER_PORT,
        mode: TransportMode = TransportMode.UDP,
        isUsbLinkHint: Boolean = false
    ) {
        disconnect()

        targetHost = host.trim()
        targetPort = port
        transportMode = mode
        linkBadge = when {
            mode == TransportMode.ADB_TCP || isUsbLinkHint -> LinkBadge.USB
            else -> LinkBadge.WIFI
        }

        isConnected = false
        isServerElevated = false
        isServerAuthRequired = false
        isSessionAuthenticated = false
        activePairingPin = ""
        rxAuthReplay.reset()
        assignedSlot = 0
        rttMs = 0
        rttMsX10 = 0
        rttEmaMs = -1.0f
        packetLossPerMille = 0
        lastServerResponseMs = 0L
        lastSendSuccessMs = 0L
        lastPairReqMs = 0L
        authApprovedAtMs = 0L
        pairRejectedCooldownUntilMs = 0L
        // Keep sequence counters strictly monotonic across reconnects (never reset to 0!)
        // so server-side anti-replay never drops packets after brief reconnects.
        synchronized(keySubmitLock) {
            keyQReadIdx = 0
            keyQWriteIdx = 0
            keyQCount = 0
        }
        udpKeyRetryQueue.clear()
        rebindSocketPending = false
        forceHeartbeatPending = true
        forceCapabilityPending = true
        peerCapabilityReceived = false
        // Immediately trigger 0x0F re-auth proof on reconnect for paired LAN devices (zero unauth burst!)
        forcePairingRequestPending = (pendingQrToken16 != null) ||
            (sharedKey16 != null && mode == TransportMode.UDP && !isUsbLinkHint)
        for (i in 0 until 16) hbSeqRing[i] = -1

        running.set(true)
        val t = Thread(::ioLoop, "ApexPad-NetIO")
        t.priority = Thread.MAX_PRIORITY
        t.isDaemon = true
        workerThread = t
        t.start()
    }

    fun disconnect() {
        if (!running.getAndSet(false)) {
            updateConnectedFlag(false)
            linkBadge = LinkBadge.DISCONNECTED
            return
        }
        forceNeutralPending = true
        val t = workerThread
        if (t != null) {
            LockSupport.unpark(t)
            try {
                t.join(350L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        workerThread = null
        updateConnectedFlag(false)
        isServerElevated = false
        assignedSlot = 0
        linkBadge = LinkBadge.DISCONNECTED
    }

    /** Triggers live socket rebuild & physical non-VPN re-binding (called on VPN toggle). */
    fun requestSocketRebind() {
        if (!running.get()) return
        rebindSocketPending = true
        forceHeartbeatPending = true
        wakeWorker()
    }

    /** Pauses high-frequency gameplay packets when minimized while keeping 1Hz Heartbeat alive. */
    fun setBackgroundKeepAlive(background: Boolean) {
        if (background && !backgroundKeepAlive) {
            sendNeutralImmediate()
        }
        backgroundKeepAlive = background
        if (!background) {
            forceHeartbeatPending = true
        }
        wakeWorker()
    }

    fun setTransmitPaused(paused: Boolean) {
        if (paused && !transmitPaused) {
            sendNeutralImmediate()
        }
        transmitPaused = paused
    }

    fun setControllerModeActive(active: Boolean) {
        controllerActiveMode = active
        if (!active) {
            sendNeutralImmediate()
        }
    }

    fun requestEmulationMode(emuMode: Byte) {
        pendingEmulationModeReq = emuMode
        forceHeartbeatPending = true
        wakeWorker()
    }

    /** Subscribes or unsubscribes live PC hardware telemetry (0x0B) on demand (0% overhead when false). */
    fun setMonitorSubscription(subscribed: Boolean, highRate2Hz: Boolean = false) {
        val changed = (monitorSubscribed != subscribed) || (monitorHighRate2Hz != highRate2Hz)
        monitorSubscribed = subscribed
        monitorHighRate2Hz = highRate2Hz
        if (changed) {
            forceHeartbeatPending = true
            wakeWorker()
        }
    }

    /** Subscribes or unsubscribes live F1/Forza Racing Telemetry (0x10) on demand (0% overhead outside F1 Mode). */
    fun setRacingModeActive(active: Boolean) {
        if (racingModeActive != active) {
            racingModeActive = active
            forceHeartbeatPending = true
            wakeWorker()
        }
    }

    /** Keeps socket poll loop ultra-responsive (2ms) even with screen off while Audio Broadcast is active. */
    fun setAudioStreamingActive(active: Boolean) {
        audioStreamingActive = active
        if (active) wakeWorker()
    }

    /** Enqueues a 48-byte AudioControlPacket (0x13 — automatically SipHash-2-4 wrapped when paired). */
    fun enqueueAudioControl(
        command: Byte,
        targetDeviceId: Int = Protocol.AUDIO_DEVICE_ID_PC,
        volumePct: Int = 100,
        vuLevelPct: Int = 0,
        syncOffsetMs: Int = 0,
        flags: Int = 0,
        participantState: Byte = Protocol.AUDIO_STATE_IDLE,
        label: String = ""
    ) {
        synchronized(audioCtrlLock) {
            audioCtrlSeq = (audioCtrlSeq + 1) and 0xFFFF
            if (audioCtrlSeq == 0) audioCtrlSeq = 1
            if (outAudioCtrlQueue.size >= 16) outAudioCtrlQueue.removeFirst()
            outAudioCtrlQueue.addLast(
                OutAudioCtrl(
                    seqNum = audioCtrlSeq,
                    command = command,
                    targetDeviceId = targetDeviceId,
                    volumePct = volumePct,
                    vuLevelPct = vuLevelPct,
                    syncOffsetMs = syncOffsetMs,
                    flags = flags,
                    participantState = participantState,
                    label = label
                )
            )
            hasPendingAudioCtrl = true
        }
        wakeWorker()
    }

    /** Zero-GC drop-oldest enqueue of a real-time 10 ms IMA-ADPCM AudioFramePacket (0x14). */
    fun enqueueAudioFrame(
        sourceId: Int,
        seqNum: Int,
        codecFlags: Int,
        channels: Int,
        frameSamples: Int,
        hostTimestampUs: Int,
        payload: ByteArray,
        payloadLen: Int
    ) {
        if (payloadLen <= 0 || payloadLen > Protocol.AUDIO_MAX_FRAME_PAYLOAD) return
        synchronized(audioFrameLock) {
            while (outAudioFrameWrite - outAudioFrameRead >= 8) {
                outAudioFrameRead++
            }
            val slot = outAudioFrameSlots[outAudioFrameWrite and 7]
            slot.sourceId = sourceId
            slot.seqNum = seqNum
            slot.codecFlags = codecFlags
            slot.channels = channels
            slot.frameSamples = frameSamples
            slot.hostTimestampUs = hostTimestampUs
            slot.payloadLen = payloadLen
            System.arraycopy(payload, 0, slot.payload, 0, payloadLen)
            outAudioFrameWrite++
            hasPendingAudioFrame = true
        }
        wakeWorker()
    }

    /** Enqueues a 32-byte NTP-style AudioClockSyncPacket (0x15) probe. */
    fun enqueueAudioClockProbe(seqNum: Int, clientT1Us: Long) {
        pendingAudioClockSeq = seqNum and 0xFFFF
        pendingAudioClockT1Us = clientT1Us
        pendingAudioClockProbe = true
        wakeWorker()
    }

    /** Enqueues a 48-byte WindowMirrorControlPacket (0x18 — SipHash-2-4 authenticated when paired). */
    fun enqueueMirrorControl(
        command: Byte,
        actionOrFps: Int = 0,
        param1: Int = 0,
        param2: Int = 0,
        scrollDelta: Int = 0,
        hwndHash: Long = 0L,
        label: String = ""
    ) {
        synchronized(mirrorCtrlLock) {
            mirrorCtrlSeq = (mirrorCtrlSeq + 1) and 0xFFFF
            if (mirrorCtrlSeq == 0) mirrorCtrlSeq = 1
            if (outMirrorCtrlQueue.size >= 24) outMirrorCtrlQueue.removeFirst()
            outMirrorCtrlQueue.addLast(
                OutMirrorCtrl(mirrorCtrlSeq, command, actionOrFps, param1, param2, scrollDelta, hwndHash, label)
            )
            hasPendingMirrorCtrl = true
        }
        wakeWorker()
    }

    /** Enqueues a 32-byte PowerControlPacket (0x1A — SipHash-2-4 authenticated when paired). */
    fun enqueuePowerControl(command: Byte, mode: Int = Protocol.POWER_MODE_SLEEP, minutes: Int = 0) {
        synchronized(powerCtrlLock) {
            powerCtrlSeq = (powerCtrlSeq + 1) and 0xFFFF
            if (powerCtrlSeq == 0) powerCtrlSeq = 1
            if (outPowerCtrlQueue.size >= 8) outPowerCtrlQueue.removeFirst()
            outPowerCtrlQueue.addLast(OutPowerCtrl(powerCtrlSeq, command, mode, minutes))
            hasPendingPowerCtrl = true
        }
        wakeWorker()
    }

    /** Checks whether connected PC peer advertises a v2.7 capability bit; returns clear upgrade message if missing. */
    fun checkFeatureSupported(capBit: Long, featureName: String): String? {
        if (!isConnected || !peerCapabilityReceived) return null
        return if ((peerFeatureBitmask and capBit) == 0L) {
            "Update PC SFR to use $featureName"
        } else {
            null
        }
    }

    /** Configures persistent 128-bit Android device identity & previously paired 128-bit session key. */
    fun configureDeviceIdentity(deviceId: ByteArray, deviceName: String, savedSharedKey: ByteArray?) {
        if (deviceId.size == 16) {
            deviceId16 = deviceId.copyOf()
        }
        deviceNameStr = deviceName.trim().ifEmpty { "Android" }.take(31)
        sharedKey16 = if (savedSharedKey != null && savedSharedKey.size == 16) savedSharedKey.copyOf() else null
    }

    /** Sets an optional one-time 128-bit QR Fast-Trust secret parsed from the Desktop QR code (`?k=<32hex>`). */
    fun setPendingQrToken(qrTokenHex: String?) {
        val parsed = qrTokenHex?.let { PacketAuth.hexToBytes(it, 16) }
        pendingQrToken16 = parsed
        if (parsed != null) {
            pairRejectedCooldownUntilMs = 0L
            forcePairingRequestPending = true
            wakeWorker()
        }
    }

    /** Manually retries LAN pairing handshake (e.g. after user closed a prior prompt). */
    fun requestPairingNow() {
        pairRejectedCooldownUntilMs = 0L
        activePairingPin = ""
        forcePairingRequestPending = true
        wakeWorker()
    }

    /** Enqueues chunked UTF-8 JSON (<= 64 KB) for `ConfigSyncChunkPacket (0x11)` with reliable UDP ACK. */
    fun enqueueConfigSyncJson(
        jsonUtf8: String,
        flags: Int = Protocol.CONFIG_SYNC_FLAG_PHONE_TO_PC or Protocol.CONFIG_SYNC_FLAG_STREAM_DECK
    ) {
        val parts = ConfigBackupManager.splitUtf8Chunks(jsonUtf8)
        if (parts.isEmpty()) return
        synchronized(configSyncLock) {
            configSyncTransferSeq = (configSyncTransferSeq + 1) and 0xFFFF
            if (configSyncTransferSeq == 0) configSyncTransferSeq = 1
            val tid = configSyncTransferSeq
            outConfigSyncQueue.clear()
            for (idx in parts.indices) {
                outConfigSyncQueue.addLast(
                    OutConfigSyncChunk(
                        transferId = tid,
                        chunkIndex = idx,
                        totalChunks = parts.size,
                        flags = flags,
                        payload = parts[idx],
                        retriesLeft = 4,
                        nextSendMs = 0L
                    )
                )
            }
            hasPendingConfigSyncOut = outConfigSyncQueue.isNotEmpty()
        }
        wakeWorker()
    }

    /** Enqueues a Stream Deck / Timed Action Macro packet (0x0A) with reliable UDP retry until 0x0D ACK. */
    fun enqueueActionMacro(actionType: Byte, payloadUtf8: String): Int {
        val raw = payloadUtf8.toByteArray(StandardCharsets.UTF_8)
        val trimmed = if (raw.size > Protocol.MACRO_MAX_PAYLOAD_BYTES) {
            raw.copyOf(Protocol.MACRO_MAX_PAYLOAD_BYTES)
        } else {
            raw
        }
        val assignedSeq: Int
        synchronized(macroLock) {
            macroSeq = (macroSeq + 1) and 0xFFFF
            if (macroSeq == 0) macroSeq = 1
            assignedSeq = macroSeq
            if (outMacroQueue.size >= 12) outMacroQueue.removeFirst()
            outMacroQueue.addLast(
                OutMacroItem(
                    seqNum = assignedSeq,
                    actionType = actionType,
                    payload = trimmed,
                    retriesLeft = 4,
                    nextSendMs = 0L
                )
            )
            hasPendingMacroOut = true
        }
        wakeWorker()
        return assignedSeq
    }

    // ---- Hot-Path Input Setters (ZERO heap allocations) ----

    fun updateControllerControls(
        buttonsBitmask: Int,
        lx: Short,
        ly: Short,
        rx: Short,
        ry: Short,
        l2: Int,
        r2: Int
    ) {
        stagedButtons = buttonsBitmask
        stagedLx = lx
        stagedLy = ly
        stagedRx = rx
        stagedRy = ry
        stagedL2 = l2
        stagedR2 = r2
        bluetoothHidSink?.let { bt ->
            if (bt.isConnected) {
                bt.sendGamepad(buttonsBitmask, lx, ly, rx, ry, l2, r2)
                return
            }
        }
        controllerDirty = true
        wakeWorker()
    }

    fun updateSteeringAndImu(
        lx: Short,
        gyroX: Short,
        gyroY: Short,
        gyroZ: Short,
        accelX: Short,
        accelY: Short,
        accelZ: Short
    ) {
        stagedLx = lx
        stagedGyroX = gyroX
        stagedGyroY = gyroY
        stagedGyroZ = gyroZ
        stagedAccelX = accelX
        stagedAccelY = accelY
        stagedAccelZ = accelZ
        bluetoothHidSink?.let { bt ->
            if (bt.isConnected) {
                bt.sendGamepad(stagedButtons, lx, stagedLy, stagedRx, stagedRy, stagedL2, stagedR2)
                return
            }
        }
        controllerDirty = true
        wakeWorker()
    }

    fun updateRacingTouchControls(
        buttonsBitmask: Int,
        rx: Short,
        ry: Short,
        l2: Int,
        r2: Int
    ) {
        stagedButtons = buttonsBitmask
        stagedRx = rx
        stagedRy = ry
        stagedL2 = l2
        stagedR2 = r2
        bluetoothHidSink?.let { bt ->
            if (bt.isConnected) {
                bt.sendGamepad(buttonsBitmask, stagedLx, stagedLy, rx, ry, l2, r2)
                return
            }
        }
        controllerDirty = true
        wakeWorker()
    }

    fun queueMouseInput(
        dx: Int,
        dy: Int,
        scrollX: Int,
        scrollY: Int,
        mouseButtonsMask: Int
    ) {
        bluetoothHidSink?.let { bt ->
            if (bt.isConnected) {
                bt.sendMouse(mouseButtonsMask, dx, dy, scrollY)
                return
            }
        }
        if (dx != 0) pendingMouseDx.addAndGet(dx)
        if (dy != 0) pendingMouseDy.addAndGet(dy)
        if (scrollX != 0) pendingScrollX.addAndGet(scrollX)
        if (scrollY != 0) pendingScrollY.addAndGet(scrollY)
        stagedMouseButtons = mouseButtonsMask
        mouseDirty = true
        wakeWorker()
    }

    /** Zero-GC enqueue of a KeyboardEventPacket (0x05) onto the dedicated high-priority network thread. */
    fun enqueueKeyboardEvent(
        eventKind: Byte,
        modifiers: Int,
        keyCode: Int,
        scanCode: Int,
        flags: Int
    ) {
        bluetoothHidSink?.let { bt ->
            if (bt.isConnected) {
                bt.sendKeyboardEvent(eventKind, modifiers, keyCode)
                return
            }
        }
        synchronized(keySubmitLock) {
            if (keyQCount >= KEY_QUEUE_CAP) {
                // Drop oldest entry to keep newest interactive keystrokes & RELEASE_ALL responsive
                keyQReadIdx = (keyQReadIdx + 1) and (KEY_QUEUE_CAP - 1)
                keyQCount--
            }
            val w = keyQWriteIdx
            keyQKind[w] = eventKind
            keyQMods[w] = modifiers and 0xFF
            keyQCode[w] = keyCode and 0xFFFF
            keyQScan[w] = scanCode and 0xFFFF
            keyQFlags[w] = flags and 0xFFFF
            keyQWriteIdx = (w + 1) and (KEY_QUEUE_CAP - 1)
            keyQCount++
        }
        wakeWorker()
    }

    fun sendKeyboardReleaseAll() {
        enqueueKeyboardEvent(Protocol.KEY_EVENT_RELEASE_ALL, 0, 0, 0, 0)
    }

    fun sendRequestAdminElevation(manual: Boolean) {
        enqueueKeyboardEvent(
            eventKind = Protocol.KEY_EVENT_REQUEST_ADMIN_ELEVATION,
            modifiers = 0,
            keyCode = if (manual) 1 else 0,
            scanCode = 0,
            flags = 0
        )
    }

    /** Zero-GC enqueue of a Media / Mic-Mute / Presentation Remote action (0x08). */
    fun enqueueRemoteAction(actionId: Byte) {
        bluetoothHidSink?.let { bt ->
            if (bt.isConnected) {
                bt.sendRemoteAction(actionId)
                return
            }
        }
        synchronized(remoteLock) {
            if (remoteQCount >= 16) {
                remoteQRead = (remoteQRead + 1) and 15
                remoteQCount--
            }
            remoteQAction[remoteQWrite] = actionId
            remoteQWrite = (remoteQWrite + 1) and 15
            remoteQCount++
        }
        wakeWorker()
    }

    /** Chunks a UTF-8 clipboard string (<= 64 KB) into 0x07 packets paced smoothly off hot loops. */
    fun enqueueClipboardText(text: String, isAutoSync: Boolean = false) {
        if (text.isEmpty()) return
        val raw = text.toByteArray(StandardCharsets.UTF_8)
        val safe = ClipboardCodec.truncateUtf8Safe(raw, Protocol.CLIPBOARD_MAX_TOTAL_BYTES)
        val totalChunks = ((safe.size + Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD - 1) / Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD)
            .coerceIn(1, Protocol.CLIPBOARD_MAX_CHUNKS)
        val flags = Protocol.CLIPBOARD_FLAG_PHONE_TO_PC or (if (isAutoSync) Protocol.CLIPBOARD_FLAG_AUTO_SYNC else 0)

        synchronized(clipLock) {
            clipTransferSeq = (clipTransferSeq + 1) and 0xFFFF
            if (clipTransferSeq == 0) clipTransferSeq = 1
            val tid = clipTransferSeq
            // Replace any older unfinished transfer so newest clipboard wins immediately
            outClipQueue.clear()
            for (idx in 0 until totalChunks) {
                val offset = idx * Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD
                val len = (safe.size - offset).coerceIn(0, Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD)
                val part = safe.copyOfRange(offset, offset + len)
                outClipQueue.addLast(
                    OutClipChunk(
                        transferId = tid,
                        chunkIndex = idx,
                        totalChunks = totalChunks,
                        flags = flags,
                        payload = part,
                        retriesLeft = 4,
                        nextSendMs = 0L
                    )
                )
            }
            hasPendingClipOut = outClipQueue.isNotEmpty()
        }
        wakeWorker()
    }

    /** Updates controller inputs including live 6-axis IMU for DSU + additive gyro aiming. */
    fun updateControllerWithImu(
        buttonsBitmask: Int,
        lx: Short,
        ly: Short,
        rx: Short,
        ry: Short,
        l2: Int,
        r2: Int,
        gyroX: Short,
        gyroY: Short,
        gyroZ: Short,
        accelX: Short,
        accelY: Short,
        accelZ: Short
    ) {
        stagedButtons = buttonsBitmask
        stagedLx = lx
        stagedLy = ly
        stagedRx = rx
        stagedRy = ry
        stagedL2 = l2
        stagedR2 = r2
        stagedGyroX = gyroX
        stagedGyroY = gyroY
        stagedGyroZ = gyroZ
        stagedAccelX = accelX
        stagedAccelY = accelY
        stagedAccelZ = accelZ
        controllerDirty = true
        wakeWorker()
    }

    /** Enqueues an authenticated v2.8 Authority / Mini-Game command (`0x1C`, wrapped in `0xAA`). */
    fun sendAuthorityCommand(
        command: Byte,
        gameType: Int = Protocol.AUTH_GAME_NONE,
        targetDeviceId: Int = 0xFF,
        targetMask: Int = 0,
        roundId: Int = 0,
        moveValue: Int = 0,
        label: String = ""
    ) {
        synchronized(authGameLock) {
            authGameSeq = (authGameSeq + 1) and 0xFFFF
            if (authGameSeq == 0) authGameSeq = 1
            if (outAuthGameQueue.size >= 16) outAuthGameQueue.removeFirst()
            outAuthGameQueue.addLast(
                OutAuthorityGame(authGameSeq, command, gameType, targetDeviceId, targetMask, roundId, moveValue, label)
            )
            hasPendingAuthGame = true
        }
        wakeWorker()
    }

    /** Enqueues an authenticated v2.9 Per-App Audio Capture command (`0x1D`, wrapped in `0xAA`). */
    fun sendAudioProcessCommand(command: Byte, targetPid: Long = 0L) {
        synchronized(audioProcLock) {
            audioProcSeq = (audioProcSeq + 1) and 0xFFFF
            if (audioProcSeq == 0) audioProcSeq = 1
            if (outAudioProcQueue.size >= 8) outAudioProcQueue.removeFirst()
            outAudioProcQueue.addLast(OutAudioProcess(audioProcSeq, command, targetPid))
            hasPendingAudioProc = true
        }
        wakeWorker()
    }

    fun sendNeutralImmediate() {
        stagedButtons = 0
        stagedLx = 0
        stagedLy = 0
        stagedRx = 0
        stagedRy = 0
        stagedL2 = 0
        stagedR2 = 0
        stagedMouseButtons = 0
        pendingMouseDx.set(0)
        pendingMouseDy.set(0)
        pendingScrollX.set(0)
        pendingScrollY.set(0)
        bluetoothHidSink?.let { bt ->
            if (bt.isConnected) bt.releaseAllInputs()
        }
        forceNeutralPending = true
        wakeWorker()
    }

    private fun wakeWorker() {
        val t = workerThread
        if (t != null) LockSupport.unpark(t)
    }

    private fun updateConnectedFlag(nowConnected: Boolean) {
        if (isConnected != nowConnected) {
            isConnected = nowConnected
            recoveryListener?.onConnectedStateChanged(nowConnected)
        }
    }

    // ---- Dedicated High-Priority I/O Loop ----

    private fun ioLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        try {
            val remote = InetSocketAddress(targetHost, targetPort)
            if (transportMode == TransportMode.UDP) {
                runUdpLoop(remote)
            } else {
                runAdbTcpLoop(remote)
            }
        } finally {
            if (workerThread === Thread.currentThread()) {
                workerThread = null
            }
        }
    }

    private fun openBoundUdpChannel(remote: InetSocketAddress, bindPhysical: Boolean): DatagramChannel {
        val ch = DatagramChannel.open()
        ch.configureBlocking(false)
        try {
            ch.setOption(StandardSocketOptions.SO_SNDBUF, 65536)
            ch.setOption(StandardSocketOptions.SO_RCVBUF, 65536)
            ch.setOption(StandardSocketOptions.IP_TOS, 0xB8) // DSCP EF
        } catch (_: Throwable) {
        }
        // Explicitly bind unbound UDP socket to split-route local room OR physical non-VPN network (except loopback!)
        if (!PhysicalNetworkMonitor.isLoopbackHost(targetHost)) {
            val roomNet = localRoomNetworkOverride
            val physNet = roomNet ?: if (bindPhysical) physicalNetworkProvider?.invoke(targetHost) else null
            if (physNet != null) {
                try {
                    physNet.bindSocket(ch.socket())
                } catch (_: Throwable) {
                }
            }
        }
        ch.connect(remote)
        return ch
    }

    private fun runUdpLoop(remote: InetSocketAddress) {
        var usePhysicalBind = true
        var lastStallNotifyMs = 0L

        // Resilient outer loop: transient IOException / ENETUNREACH / EPIPE NEVER kills ApexPad-NetIO!
        while (running.get()) {
            var activeChannel: DatagramChannel? = null
            try {
                var channel: DatagramChannel = openBoundUdpChannel(remote, usePhysicalBind)
                activeChannel = channel

                var lastCtrlSendNs = 0L
                var lastHbSendMs = 0L
                var lastRxMs = monotonicMs()
                var consecutiveWriteErrors = 0
                forceHeartbeatPending = true

                while (running.get()) {
                    val nowNs = System.nanoTime()
                    val nowMs = monotonicMs()

                    // 0. Live physical-network re-bind on topology change, write error, or stall
                    if (rebindSocketPending) {
                        rebindSocketPending = false
                        if (!isConnected || consecutiveWriteErrors > 0) {
                            // Alternate physical-bound vs default route only if disconnected or failing
                            usePhysicalBind = !usePhysicalBind
                        }
                        consecutiveWriteErrors = 0
                        try {
                            flushNeutralUdp(channel, nowMs)
                        } catch (_: Throwable) {
                        }
                        try { channel.close() } catch (_: IOException) {}
                        activeChannel = null
                        activeUdpChannelForRetry = null
                        channel = openBoundUdpChannel(remote, usePhysicalBind)
                        activeChannel = channel
                        lastRxMs = nowMs
                        forceHeartbeatPending = true
                    }

                    // 1. Drain incoming feedback, heartbeat replies & keyboard ACKs
                    val rxRes = drainUdpReceive(channel, nowMs)
                    if (rxRes < 0) {
                        rebindSocketPending = true
                        continue
                    } else if (rxRes > 0) {
                        lastRxMs = nowMs
                        lastServerResponseMs = nowMs
                    }

                    // 2. Heartbeat (250ms on USB for <1s failover, 500ms Wi-Fi, 1000ms background)
                    val hbInterval = when {
                        backgroundKeepAlive -> BG_HEARTBEAT_INTERVAL_MS
                        linkBadge == LinkBadge.USB -> USB_HEARTBEAT_INTERVAL_MS
                        else -> HEARTBEAT_INTERVAL_MS
                    }
                    if (forceHeartbeatPending || (nowMs - lastHbSendMs) >= hbInterval) {
                        forceHeartbeatPending = false
                        lastHbSendMs = nowMs
                        encodeAndRecordHeartbeat(nowMs, nowNs)
                        if (safeUdpWrite(channel, txHbBuf, nowMs)) {
                            consecutiveWriteErrors = 0
                        } else if (++consecutiveWriteErrors >= 2) {
                            rebindSocketPending = true
                        }
                    }

                    // 3. Immediate fail-safe neutral flush
                    if (forceNeutralPending) {
                        forceNeutralPending = false
                        flushNeutralUdp(channel, nowMs)
                        lastCtrlSendNs = nowNs
                    }

                    // 3b. Reliable UDP Keyboard, Remote Action & Paced Clipboard transfers
                    if (keyQCount > 0) {
                        if (!drainKeyboardQueueUdp(channel, nowMs)) {
                            rebindSocketPending = true
                        }
                    }
                    if (udpKeyRetryQueue.activeCount() > 0) {
                        activeUdpChannelForRetry = channel
                        udpKeyRetryQueue.tickRetransmits(nowMs, udpRetrySender)
                    }
                    if (remoteQCount > 0 || pendingRemoteCount > 0) {
                        drainAndRetryRemoteUdp(channel, nowMs)
                    }
                    if (hasPendingClipOut) {
                        drainOutboundClipboardUdp(channel, nowMs)
                    }
                    if (hasPendingMacroOut) {
                        drainOutboundMacroUdp(channel, nowMs)
                    }
                    if (forcePairingRequestPending) {
                        forcePairingRequestPending = false
                        lastPairReqMs = nowMs
                        encodePairingRequestPacket()
                        safeUdpWrite(channel, txPairBuf, nowMs)
                    }
                    if (hasPendingConfigSyncOut) {
                        drainOutboundConfigSyncUdp(channel, nowMs)
                    }
                    if (hasPendingAudioCtrl) {
                        drainOutboundAudioCtrlUdp(channel, nowMs)
                    }
                    if (hasPendingAudioFrame) {
                        drainOutboundAudioFrameUdp(channel, nowMs)
                    }
                    if (pendingAudioClockProbe) {
                        pendingAudioClockProbe = false
                        Protocol.encodeAudioClockSync(
                            txAudioClockBuf, clientId, pendingAudioClockSeq, pendingAudioClockT1Us
                        )
                        safeUdpWrite(channel, txAudioClockBuf, nowMs)
                    }
                    if (forceCapabilityPending) {
                        forceCapabilityPending = false
                        capabilitySeq = (capabilitySeq + 1) and 0xFFFF
                        Protocol.encodeCapabilityHandshake(txCapBuf, clientId, capabilitySeq)
                        safeUdpWrite(channel, txCapBuf, nowMs)
                    }
                    if (hasPendingMirrorCtrl) {
                        drainOutboundMirrorCtrlUdp(channel, nowMs)
                    }
                    if (hasPendingPowerCtrl) {
                        drainOutboundPowerCtrlUdp(channel, nowMs)
                    }
                    if (hasPendingAuthGame) {
                        drainOutboundAuthGameUdp(channel, nowMs)
                    }
                    if (hasPendingAudioProc) {
                        drainOutboundAudioProcUdp(channel, nowMs)
                    }

                    if (!transmitPaused && !backgroundKeepAlive) {
                        // 4. Relative Mouse / Trackpad packets
                        if (mouseDirty) {
                            mouseDirty = false
                            if (!sendMousePacketIfNeeded(channel, null, nowMs)) {
                                if (++consecutiveWriteErrors >= 2) rebindSocketPending = true
                            } else {
                                consecutiveWriteErrors = 0
                            }
                        }

                        // 5. Controller / Racing packets (~250Hz on change or 25Hz idle keepalive)
                        if (controllerActiveMode) {
                            val elapsedNs = nowNs - lastCtrlSendNs
                            val shouldSend =
                                (controllerDirty && elapsedNs >= MIN_CTRL_INTERVAL_NS) ||
                                (elapsedNs >= KEEPALIVE_CTRL_INTERVAL_NS)
                            if (shouldSend) {
                                controllerDirty = false
                                lastCtrlSendNs = nowNs
                                ctrlSeq = (ctrlSeq + 1) and 0xFFFF
                                encodeCurrentControllerPacket(nowMs)
                                if (safeUdpWrite(channel, txCtrlBuf, nowMs)) {
                                    consecutiveWriteErrors = 0
                                } else if (++consecutiveWriteErrors >= 2) {
                                    rebindSocketPending = true
                                }
                            }
                        }
                    }

                    // 6. Bidirectional stall watchdog (600ms on USB for <1s Wi-Fi failover; 1500ms Wi-Fi)
                    val silenceMs = nowMs - lastRxMs
                    val stallMs = when {
                        backgroundKeepAlive -> BG_STALL_DETECT_MS
                        linkBadge == LinkBadge.USB -> USB_STALL_DETECT_MS
                        else -> STALL_DETECT_MS
                    }
                    val cooldownMs = if (linkBadge == LinkBadge.USB) USB_STALL_COOLDOWN_MS else STALL_COOLDOWN_MS
                    val timeoutMs = if (backgroundKeepAlive) BG_CONNECTION_TIMEOUT_MS else CONNECTION_TIMEOUT_MS
                    if (silenceMs > stallMs && (nowMs - lastStallNotifyMs) > cooldownMs) {
                        lastStallNotifyMs = nowMs
                        rebindSocketPending = true
                        recoveryListener?.onConnectionStalled(targetHost, targetPort, TransportMode.UDP)
                    }
                    if (isConnected && silenceMs > timeoutMs) {
                        updateConnectedFlag(false)
                        assignedSlot = 0
                    }

                    LockSupport.parkNanos(
                        if (backgroundKeepAlive && !audioStreamingActive) BG_LOOP_PARK_NS else LOOP_PARK_NS
                    )
                }

                flushNeutralUdp(channel, monotonicMs())
            } catch (_: Throwable) {
                updateConnectedFlag(false)
                assignedSlot = 0
                usePhysicalBind = !usePhysicalBind
                val nowMs = monotonicMs()
                if (running.get() && (nowMs - lastStallNotifyMs) > STALL_COOLDOWN_MS) {
                    lastStallNotifyMs = nowMs
                    recoveryListener?.onConnectionStalled(targetHost, targetPort, TransportMode.UDP)
                }
            } finally {
                activeUdpChannelForRetry = null
                try { activeChannel?.close() } catch (_: IOException) {}
            }

            if (running.get()) {
                LockSupport.parkNanos(UDP_REBUILD_DELAY_NS)
            }
        }
    }

    private fun runAdbTcpLoop(remote: InetSocketAddress) {
        while (running.get()) {
            var channel: SocketChannel? = null
            try {
                channel = SocketChannel.open()
                channel.socket().tcpNoDelay = true
                channel.socket().sendBufferSize = 65536
                channel.socket().receiveBufferSize = 65536

                // CRITICAL: NEVER call bindSocket on 127.0.0.1 loopback (ADB USB)!
                if (!PhysicalNetworkMonitor.isLoopbackHost(targetHost)) {
                    val physNet = localRoomNetworkOverride ?: physicalNetworkProvider?.invoke(targetHost)
                    if (physNet != null) {
                        try { physNet.bindSocket(channel.socket()) } catch (_: Throwable) {}
                    }
                }

                channel.socket().connect(remote, 1200)
                channel.configureBlocking(false)

                rxBuf.clear()
                var lastCtrlSendNs = 0L
                var lastHbSendMs = 0L
                var lastRxMs = monotonicMs()
                forceHeartbeatPending = true

                while (running.get()) {
                    val nowNs = System.nanoTime()
                    val nowMs = monotonicMs()

                    if (rebindSocketPending) {
                        rebindSocketPending = false
                        break // Reconnect TCP socket cleanly
                    }

                    val readRes = drainTcpReceive(channel)
                    if (readRes < 0) break
                    if (readRes > 0) {
                        lastRxMs = nowMs
                        lastServerResponseMs = nowMs
                    }

                    val tcpHbInterval = if (backgroundKeepAlive) BG_HEARTBEAT_INTERVAL_MS else USB_HEARTBEAT_INTERVAL_MS
                    if (forceHeartbeatPending || (nowMs - lastHbSendMs) >= tcpHbInterval) {
                        forceHeartbeatPending = false
                        lastHbSendMs = nowMs
                        encodeAndRecordHeartbeat(nowMs, nowNs)
                        if (!writeAllTcp(channel, txHbBuf, nowMs)) break
                    }

                    if (forceNeutralPending) {
                        forceNeutralPending = false
                        if (!flushNeutralTcp(channel, nowMs)) break
                        lastCtrlSendNs = nowNs
                    }
                    if (keyQCount > 0) {
                        if (!drainKeyboardQueueTcp(channel, nowMs)) break
                    }
                    if (remoteQCount > 0) {
                        if (!drainRemoteQueueTcp(channel, nowMs)) break
                    }
                    if (hasPendingClipOut) {
                        if (!drainOutboundClipboardTcp(channel, nowMs)) break
                    }
                    if (hasPendingMacroOut) {
                        if (!drainOutboundMacroTcp(channel, nowMs)) break
                    }
                    if (forcePairingRequestPending) {
                        forcePairingRequestPending = false
                        lastPairReqMs = nowMs
                        encodePairingRequestPacket()
                        if (!writeAllTcp(channel, txPairBuf, nowMs)) break
                    }
                    if (hasPendingConfigSyncOut) {
                        if (!drainOutboundConfigSyncTcp(channel, nowMs)) break
                    }
                    if (hasPendingAudioCtrl) {
                        if (!drainOutboundAudioCtrlTcp(channel, nowMs)) break
                    }
                    if (hasPendingAudioFrame) {
                        if (!drainOutboundAudioFrameTcp(channel, nowMs)) break
                    }
                    if (pendingAudioClockProbe) {
                        pendingAudioClockProbe = false
                        Protocol.encodeAudioClockSync(
                            txAudioClockBuf, clientId, pendingAudioClockSeq, pendingAudioClockT1Us
                        )
                        if (!writeAllTcp(channel, txAudioClockBuf, nowMs)) break
                    }
                    if (forceCapabilityPending) {
                        forceCapabilityPending = false
                        capabilitySeq = (capabilitySeq + 1) and 0xFFFF
                        Protocol.encodeCapabilityHandshake(txCapBuf, clientId, capabilitySeq)
                        if (!writeAllTcp(channel, txCapBuf, nowMs)) break
                    }
                    if (hasPendingMirrorCtrl) {
                        if (!drainOutboundMirrorCtrlTcp(channel, nowMs)) break
                    }
                    if (hasPendingPowerCtrl) {
                        if (!drainOutboundPowerCtrlTcp(channel, nowMs)) break
                    }
                    if (hasPendingAuthGame) {
                        if (!drainOutboundAuthGameTcp(channel, nowMs)) break
                    }
                    if (hasPendingAudioProc) {
                        if (!drainOutboundAudioProcTcp(channel, nowMs)) break
                    }

                    if (!transmitPaused && !backgroundKeepAlive) {
                        if (mouseDirty) {
                            mouseDirty = false
                            if (!sendMousePacketIfNeeded(null, channel, nowMs)) break
                        }

                        if (controllerActiveMode) {
                            val elapsedNs = nowNs - lastCtrlSendNs
                            val shouldSend =
                                (controllerDirty && elapsedNs >= MIN_CTRL_INTERVAL_NS) ||
                                (elapsedNs >= KEEPALIVE_CTRL_INTERVAL_NS)
                            if (shouldSend) {
                                controllerDirty = false
                                lastCtrlSendNs = nowNs
                                ctrlSeq = (ctrlSeq + 1) and 0xFFFF
                                encodeCurrentControllerPacket(nowMs)
                                if (!writeAllTcp(channel, txCtrlBuf, nowMs)) break
                            }
                        }
                    }

                    // Detect silent USB cable unplug within 700ms for <1s seamless Wi-Fi failover!
                    val tcpTimeout = if (backgroundKeepAlive) BG_CONNECTION_TIMEOUT_MS else USB_TCP_SILENCE_MS
                    if ((nowMs - lastRxMs) > tcpTimeout) {
                        updateConnectedFlag(false)
                        assignedSlot = 0
                        break
                    }

                    LockSupport.parkNanos(
                        if (backgroundKeepAlive && !audioStreamingActive) BG_LOOP_PARK_NS else LOOP_PARK_NS
                    )
                }

                if (channel.isOpen) {
                    flushNeutralTcp(channel, monotonicMs())
                }
            } catch (_: Throwable) {
                updateConnectedFlag(false)
                assignedSlot = 0
            } finally {
                try { channel?.close() } catch (_: IOException) {}
            }

            if (running.get()) {
                updateConnectedFlag(false)
                assignedSlot = 0
                recoveryListener?.onConnectionStalled(targetHost, targetPort, TransportMode.ADB_TCP)
                LockSupport.parkNanos(TCP_RECONNECT_DELAY_NS)
            }
        }
    }

    private fun encodeAndRecordHeartbeat(nowMs: Long, nowNs: Long) {
        val reqMode = pendingEmulationModeReq
        pendingEmulationModeReq = Protocol.EMU_MODE_KEEP
        hbSeq = (hbSeq + 1) and 0xFFFF

        // Record exact nanosecond send time in fixed ring for 0.1 ms precision RTT
        val slot = hbRingHead and 15
        hbSeqRing[slot] = hbSeq
        hbSentNsRing[slot] = nowNs
        hbRingHead = (hbRingHead + 1) and 15

        var tFlags = if (linkBadge == LinkBadge.USB) Protocol.TRANSPORT_FLAG_USB else 0
        if (monitorSubscribed && !backgroundKeepAlive) {
            tFlags = tFlags or Protocol.TRANSPORT_FLAG_MONITOR_SUB
            if (monitorHighRate2Hz) {
                tFlags = tFlags or Protocol.TRANSPORT_FLAG_MONITOR_2HZ
            }
        }
        if (racingModeActive && !backgroundKeepAlive) {
            tFlags = tFlags or Protocol.TRANSPORT_FLAG_RACING_SUB
        }
        Protocol.encodeHeartbeat(
            dst = txHbBuf,
            clientId = clientId,
            seqNum = hbSeq,
            requestedEmulationMode = reqMode,
            timestampMs = nowMs.toInt(),
            clientRttMsX10 = rttMsX10,
            batteryInfo = batteryInfoByte,
            transportFlags = tFlags
        )
    }

    private fun drainUdpReceive(channel: DatagramChannel, nowMs: Long): Int {
        var receivedCount = 0
        for (i in 0 until 16) {
            rxBuf.clear()
            val n = try {
                channel.read(rxBuf)
            } catch (_: java.net.PortUnreachableException) {
                // Transient ICMP unreachable while server restarts/rebinds; let stall watchdog handle cleanly
                return receivedCount
            } catch (_: IOException) {
                return -1
            }
            if (n <= 0) break
            receivedCount++
            profiler.recordRxPacket(nowMs)
            rxBuf.flip()
            var type = rxBuf.get(0)

            // v2.5: Unwrap SipHash-2-4 authenticated envelope (0xAA) in-place (ZERO GC!)
            if (type == Protocol.PACKET_TYPE_AUTH_ENVELOPE) {
                val key = sharedKey16 ?: continue
                val innerLen = PacketAuth.verifyBuffer(key, rxBuf, authCounterScratch)
                if (innerLen <= 0) continue
                if (!rxAuthReplay.checkAndAccept(authCounterScratch[0])) continue
                rxBuf.position(Protocol.SIZE_AUTH_ENVELOPE_HEADER)
                rxBuf.limit(Protocol.SIZE_AUTH_ENVELOPE_HEADER + innerLen)
                if (!rxBuf.hasRemaining()) continue
                type = rxBuf.get(rxBuf.position())
            }

            if (type == Protocol.PACKET_TYPE_HAPTIC) {
                if (Protocol.decodeHapticFeedback(rxBuf, hapticHolder)) {
                    handleHapticDecoded(hapticHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_HEARTBEAT) {
                if (Protocol.decodeHeartbeatReply(rxBuf, heartbeatHolder)) {
                    handleHeartbeatDecoded(heartbeatHolder, nowMs, System.nanoTime())
                }
            } else if (type == Protocol.PACKET_TYPE_KEYBOARD_ACK) {
                if (Protocol.decodeKeyboardAck(rxBuf, keyAckHolder)) {
                    udpKeyRetryQueue.onAckReceived(keyAckHolder.ackSeqNum)
                }
            } else if (type == Protocol.PACKET_TYPE_CLIPBOARD) {
                if (Protocol.decodeClipboardChunk(rxBuf, clipChunkHolder)) {
                    Protocol.encodeClipboardAck(
                        txClipAckBuf, clientId, clipChunkHolder.transferId,
                        clipChunkHolder.chunkIndex, clipChunkHolder.flags
                    )
                    safeUdpWrite(channel, txClipAckBuf, nowMs)
                    clipboardChunkListener?.invoke(clipChunkHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_CLIPBOARD_ACK) {
                if (Protocol.decodeClipboardAck(rxBuf, clipAckHolder)) {
                    clearPendingClipboardChunk(clipAckHolder.transferId, clipAckHolder.chunkIndex)
                }
            } else if (type == Protocol.PACKET_TYPE_REMOTE_ACTION) {
                if (Protocol.decodeRemoteActionReply(rxBuf, remoteReplyHolder)) {
                    handleRemoteActionReply(remoteReplyHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_SYS_TELEMETRY) {
                if (Protocol.decodeSystemTelemetry(rxBuf, sysTelemetryHolder)) {
                    systemTelemetryListener?.invoke(sysTelemetryHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_PROFILE_HINT) {
                if (Protocol.decodeActiveProfileHint(rxBuf, profileHintHolder, profileNameScratch)) {
                    profileHintListener?.invoke(profileHintHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_MACRO_ACK) {
                if (Protocol.decodeActionMacroAck(rxBuf, macroAckHolder)) {
                    handleActionMacroAck(macroAckHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_SYS_SPECS) {
                if (Protocol.decodeSystemSpecs(rxBuf, sysSpecsHolder, specsScratch64)) {
                    systemSpecsListener?.invoke(sysSpecsHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_PAIRING) {
                if (Protocol.decodePairingHandshake(rxBuf, pairingHolder, pairScratch32)) {
                    handlePairingDecoded(pairingHolder, nowMs)
                }
            } else if (type == Protocol.PACKET_TYPE_RACING_TEL) {
                if (Protocol.decodeRacingTelemetry(rxBuf, racingTelHolder)) {
                    racingTelemetryListener?.invoke(racingTelHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_CONFIG_SYNC) {
                if (Protocol.decodeConfigSyncChunk(rxBuf, configSyncChunkHolder)) {
                    Protocol.encodeConfigSyncAck(
                        txConfigSyncAckBuf, clientId, configSyncChunkHolder.transferId,
                        configSyncChunkHolder.chunkIndex, configSyncChunkHolder.flags
                    )
                    safeUdpWrite(channel, txConfigSyncAckBuf, nowMs)
                    configSyncChunkListener?.invoke(configSyncChunkHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_CONFIG_SYNC_ACK) {
                if (Protocol.decodeConfigSyncAck(rxBuf, configSyncAckHolder)) {
                    clearPendingConfigSyncChunk(configSyncAckHolder.transferId, configSyncAckHolder.chunkIndex)
                    configSyncAckListener?.invoke(configSyncAckHolder.transferId, configSyncAckHolder.chunkIndex)
                }
            } else if (type == Protocol.PACKET_TYPE_AUDIO_CONTROL) {
                if (Protocol.decodeAudioControl(rxBuf, audioCtrlHolder, pairScratch32)) {
                    audioControlListener?.invoke(audioCtrlHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_AUDIO_FRAME) {
                if (Protocol.decodeAudioFrame(rxBuf, audioFrameHolder)) {
                    audioFrameListener?.invoke(audioFrameHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_AUDIO_CLOCK) {
                if (Protocol.decodeAudioClockSync(rxBuf, audioClockHolder)) {
                    audioClockReplyListener?.invoke(audioClockHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_CAPABILITY) {
                if (Protocol.decodeCapabilityHandshake(rxBuf, capabilityHolder, pairScratch32)) {
                    handleCapabilityDecoded(capabilityHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_SYSTEM_STATE) {
                if (Protocol.decodeSystemState(rxBuf, systemStateHolder, specsScratch64)) {
                    handleSystemStateDecoded(systemStateHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_MIRROR_CTRL) {
                if (Protocol.decodeMirrorControl(rxBuf, mirrorCtrlHolder, pairScratch32)) {
                    mirrorControlListener?.invoke(mirrorCtrlHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_MIRROR_FRAME) {
                if (Protocol.decodeMirrorFrameChunk(rxBuf, mirrorFrameHolder)) {
                    mirrorFrameListener?.invoke(mirrorFrameHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_POWER_CTRL) {
                if (Protocol.decodePowerControl(rxBuf, powerCtrlHolder)) {
                    powerControlListener?.invoke(powerCtrlHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_CONNECTED_ROSTER) {
                if (Protocol.decodeConnectedRoster(rxBuf, rosterHolder, pairScratch32)) {
                    connectedRosterListener?.invoke(rosterHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_AUTHORITY_GAME) {
                if (Protocol.decodeAuthorityMiniGame(rxBuf, authorityGameHolder, pairScratch32)) {
                    authorityMiniGameListener?.invoke(authorityGameHolder)
                }
            } else if (type == Protocol.PACKET_TYPE_AUDIO_PROCESS) {
                if (Protocol.decodeAudioProcessControl(rxBuf, audioProcessHolder, pairScratch32)) {
                    audioProcessListener?.invoke(audioProcessHolder)
                }
            }
        }
        return receivedCount
    }

    private fun drainTcpReceive(channel: SocketChannel): Int {
        var totalRead = 0
        for (i in 0 until 8) {
            if (!rxBuf.hasRemaining()) return -1
            val n = try {
                channel.read(rxBuf)
            } catch (_: IOException) {
                return -1
            }
            if (n < 0) return -1
            if (n == 0) break
            totalRead += n
            activeTcpChannelForAck = channel
            val frameRes = tcpFramer.drainCompleteFrames(rxBuf, tcpFrameConsumer)
            activeTcpChannelForAck = null
            if (frameRes == TcpStreamFramer.Result.DESYNC) {
                return -1
            }
        }
        return totalRead
    }

    private fun handleHapticDecoded(h: Protocol.HapticFeedback) {
        if (h.assignedSlot in 1..Protocol.MAX_PLAYER_SLOTS) {
            assignedSlot = h.assignedSlot
            updateConnectedFlag(true)
        }
        ledR = h.ledR
        ledG = h.ledG
        ledB = h.ledB
        activeEmulationMode = if (h.isXbox360Mode) Protocol.EMU_MODE_XBOX360 else Protocol.EMU_MODE_DS4

        feedbackListener?.onHapticFeedback(
            assignedSlot = h.assignedSlot,
            largeMotor = h.largeMotor,
            smallMotor = h.smallMotor,
            ledR = h.ledR,
            ledG = h.ledG,
            ledB = h.ledB,
            isXbox360Mode = h.isXbox360Mode
        )
    }

    private fun handleHeartbeatDecoded(hb: Protocol.HeartbeatReply, nowMs: Long, nowNs: Long) {
        val ok = (hb.assignedSlot in 1..Protocol.MAX_PLAYER_SLOTS)
        assignedSlot = hb.assignedSlot
        packetLossPerMille = hb.packetLossPerMille.coerceIn(0, 1000)
        isServerElevated = (hb.transportFlags and Protocol.TRANSPORT_FLAG_ELEVATED) != 0
        isServerAuthRequired = (hb.transportFlags and Protocol.TRANSPORT_FLAG_AUTH_REQUIRED) != 0
        val hbAuthed = (hb.transportFlags and Protocol.TRANSPORT_FLAG_AUTHENTICATED) != 0
        if (hbAuthed) {
            isSessionAuthenticated = true
        } else if (authApprovedAtMs == 0L || (nowMs - authApprovedAtMs) >= 1_000L) {
            // Only clear auth after 1s grace so delayed pre-auth UDP heartbeats never clobber fresh PAIR_STAGE_APPROVED!
            isSessionAuthenticated = false
        }
        if (hb.activeEmulationMode == Protocol.EMU_MODE_DS4 ||
            hb.activeEmulationMode == Protocol.EMU_MODE_XBOX360
        ) {
            activeEmulationMode = hb.activeEmulationMode
        }

        // Lookup exact nanosecond timestamp for 0.1 ms precision RTT (fallback to echoed ms)
        var rawRttMs = -1.0f
        for (i in 0 until 16) {
            if (hbSeqRing[i] == hb.seqNum) {
                val deltaNs = (nowNs - hbSentNsRing[i]).coerceAtLeast(0L)
                rawRttMs = (deltaNs / 1_000_000.0).toFloat().coerceAtMost(9999.0f)
                break
            }
        }
        if (rawRttMs < 0.0f) {
            val now32 = nowMs and 0xFFFFFFFFL
            rawRttMs = ((now32 - hb.echoedTimestampMs) and 0xFFFFFFFFL).coerceAtMost(9999L).toFloat()
        }

        rttEmaMs = if (rttEmaMs < 0.0f) rawRttMs else (0.70f * rttEmaMs + 0.30f * rawRttMs)
        rttMsX10 = (rttEmaMs * 10.0f + 0.5f).toInt().coerceIn(0, 65535)
        rttMs = (rttEmaMs + 0.5f).toInt()
        profiler.recordRttSample(rawRttMs, packetLossPerMille / 10.0f)

        // Automatically trigger one-time pairing or seamless re-auth proof when PC requires LAN auth!
        val needPair = (isServerAuthRequired && !isSessionAuthenticated) || (pendingQrToken16 != null)
        if (needPair && nowMs >= pairRejectedCooldownUntilMs) {
            val retryIntervalMs = if (activePairingPin.isNotEmpty()) 5_000L else 1_200L
            if (lastPairReqMs == 0L || (nowMs - lastPairReqMs) >= retryIntervalMs) {
                forcePairingRequestPending = true
            }
        }

        if (ok && !peerCapabilityReceived) {
            forceCapabilityPending = true
        }
        updateConnectedFlag(ok)
    }

    private fun handleCapabilityDecoded(cap: Protocol.CapabilityHandshake) {
        peerCapabilityReceived = true
        peerFeatureBitmask = cap.featureBitmask
        peerVersionStr = cap.appVersionStr
        if (cap.macValid) {
            peerPrimaryMacStr = WolSender.formatMacAddress(cap.primaryMac)
        }
        capabilityListener?.invoke(cap)
    }

    private fun handleSystemStateDecoded(st: Protocol.SystemState) {
        if (st.micMuted != Protocol.SYS_STATE_UNAVAILABLE) {
            isPcMicStateValid = true
            isPcMicMuted = (st.micMuted != 0)
            remoteStateListener?.invoke(isPcMicMuted, true)
        }
        isPcSpeakerMuted = (st.speakerMuted != 0)
        pcSpeakerVolPct = st.speakerVolumePct
        systemStateListener?.invoke(st)
    }

    private fun encodePairingRequestPacket() {
        pairSeq = (pairSeq + 1) and 0xFFFF
        if (pairSeq == 0) pairSeq = 1
        val qrTok = pendingQrToken16
        val savedKey = sharedKey16
        when {
            qrTok != null -> {
                Protocol.encodePairingHandshake(
                    dst = txPairBuf,
                    clientId = clientId,
                    seqNum = pairSeq,
                    stage = Protocol.PAIR_STAGE_REQUEST,
                    flags = Protocol.PAIR_FLAG_VIA_QR_PREAUTH,
                    deviceId = deviceId16,
                    deviceName = deviceNameStr,
                    tokenOrKey = qrTok
                )
            }
            savedKey != null -> {
                reauthProofScratch.fill(0)
                val proof = PacketAuth.computeReauthProof(savedKey, deviceId16, pairSeq)
                PacketAuth.writeLe64(reauthProofScratch, 0, proof)
                Protocol.encodePairingHandshake(
                    dst = txPairBuf,
                    clientId = clientId,
                    seqNum = pairSeq,
                    stage = Protocol.PAIR_STAGE_REQUEST,
                    flags = Protocol.PAIR_FLAG_REAUTH_PROOF,
                    deviceId = deviceId16,
                    deviceName = deviceNameStr,
                    tokenOrKey = reauthProofScratch
                )
            }
            else -> {
                Protocol.encodePairingHandshake(
                    dst = txPairBuf,
                    clientId = clientId,
                    seqNum = pairSeq,
                    stage = Protocol.PAIR_STAGE_REQUEST,
                    flags = 0,
                    deviceId = deviceId16,
                    deviceName = deviceNameStr,
                    tokenOrKey = null
                )
            }
        }
    }

    private fun handlePairingDecoded(p: Protocol.PairingHandshake, nowMs: Long) {
        when (p.stage) {
            Protocol.PAIR_STAGE_CHALLENGE -> {
                isSessionAuthenticated = false
                activePairingPin = p.verificationCode
                pendingQrToken16 = null // Clear expired/mismatched QR secret so user sees PIN banner
                pairingEventListener?.onPairingChallenge(p.verificationCode)
            }
            Protocol.PAIR_STAGE_APPROVED -> {
                val isReauth = (p.flags and Protocol.PAIR_FLAG_REAUTH_PROOF) != 0
                val viaQr = (p.flags and Protocol.PAIR_FLAG_VIA_QR_PREAUTH) != 0
                if (isReauth) {
                    val key = sharedKey16 ?: return
                    val expected = PacketAuth.computeReauthProof(key, deviceId16, p.seqNum xor 0xA55A)
                    var got = 0L
                    for (i in 0 until 8) {
                        got = got or ((p.tokenOrKey[i].toLong() and 0xFFL) shl (i * 8))
                    }
                    if (got != expected) return
                    txAuthCounter = 0
                    rxAuthReplay.reset()
                    isSessionAuthenticated = true
                    authApprovedAtMs = nowMs
                    activePairingPin = ""
                    pendingQrToken16 = null
                    forceHeartbeatPending = true
                    pairingEventListener?.onPairingApproved(null, false)
                } else {
                    val issuedKey = p.tokenOrKey.copyOf(16)
                    if (issuedKey.all { it == 0.toByte() }) return
                    sharedKey16 = issuedKey
                    txAuthCounter = 0
                    rxAuthReplay.reset()
                    isSessionAuthenticated = true
                    authApprovedAtMs = nowMs
                    activePairingPin = ""
                    pendingQrToken16 = null
                    forceHeartbeatPending = true
                    pairingEventListener?.onPairingApproved(issuedKey, viaQr)
                }
            }
            Protocol.PAIR_STAGE_REJECTED -> {
                isSessionAuthenticated = false
                activePairingPin = ""
                pendingQrToken16 = null
                pairRejectedCooldownUntilMs = nowMs + 15_000L
                pairingEventListener?.onPairingRejected()
            }
            Protocol.PAIR_STAGE_UNPAIR -> {
                isSessionAuthenticated = false
                activePairingPin = ""
                sharedKey16 = null
            }
        }
    }

    private fun encodeCurrentControllerPacket(nowMs: Long) {
        Protocol.encodeControllerState(
            dst = txCtrlBuf,
            clientId = clientId,
            seqNum = ctrlSeq,
            buttonsBitmask = stagedButtons,
            lx = stagedLx,
            ly = stagedLy,
            rx = stagedRx,
            ry = stagedRy,
            l2 = stagedL2,
            r2 = stagedR2,
            gyroX = stagedGyroX,
            gyroY = stagedGyroY,
            gyroZ = stagedGyroZ,
            accelX = stagedAccelX,
            accelY = stagedAccelY,
            accelZ = stagedAccelZ,
            timestampMs = nowMs.toInt()
        )
    }

    private fun sendMousePacketIfNeeded(
        udp: DatagramChannel?,
        tcp: SocketChannel?,
        nowMs: Long
    ): Boolean {
        val dx = pendingMouseDx.getAndSet(0).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        val dy = pendingMouseDy.getAndSet(0).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        val sx = pendingScrollX.getAndSet(0).coerceIn(Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt()).toByte()
        val sy = pendingScrollY.getAndSet(0).coerceIn(Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt()).toByte()
        val btns = stagedMouseButtons

        mouseSeq = (mouseSeq + 1) and 0xFFFF
        Protocol.encodeMouseTrackpad(
            dst = txMouseBuf,
            clientId = clientId,
            seqNum = mouseSeq,
            dx = dx,
            dy = dy,
            scrollY = sy,
            scrollX = sx,
            mouseButtons = btns,
            timestampMs = nowMs.toInt()
        )
        return if (udp != null) {
            safeUdpWrite(udp, txMouseBuf, nowMs)
        } else if (tcp != null) {
            writeAllTcp(tcp, txMouseBuf, nowMs)
        } else {
            true
        }
    }

    private fun drainKeyboardQueueUdp(channel: DatagramChannel, nowMs: Long): Boolean {
        val ts = nowMs.toInt()
        var allOk = true
        for (i in 0 until 16) {
            var kind: Byte = 0
            var mods = 0
            var code = 0
            var scan = 0
            var flags = 0
            var hasItem = false
            synchronized(keySubmitLock) {
                if (keyQCount > 0) {
                    val r = keyQReadIdx
                    kind = keyQKind[r]
                    mods = keyQMods[r]
                    code = keyQCode[r]
                    scan = keyQScan[r]
                    flags = keyQFlags[r]
                    keyQReadIdx = (r + 1) and (KEY_QUEUE_CAP - 1)
                    keyQCount--
                    hasItem = true
                }
            }
            if (!hasItem) break
            keySeq = (keySeq + 1) and 0xFFFF
            Protocol.encodeKeyboardEvent(txKeyBuf, clientId, keySeq, kind, mods, code, scan, flags, ts)
            if (!safeUdpWrite(channel, txKeyBuf, nowMs)) {
                allOk = false
            }
            udpKeyRetryQueue.trackSent(keySeq, kind, mods, code, scan, flags, ts, nowMs)
        }
        return allOk
    }

    private fun drainKeyboardQueueTcp(channel: SocketChannel, nowMs: Long): Boolean {
        val ts = nowMs.toInt()
        for (i in 0 until 16) {
            var kind: Byte = 0
            var mods = 0
            var code = 0
            var scan = 0
            var flags = 0
            var hasItem = false
            synchronized(keySubmitLock) {
                if (keyQCount > 0) {
                    val r = keyQReadIdx
                    kind = keyQKind[r]
                    mods = keyQMods[r]
                    code = keyQCode[r]
                    scan = keyQScan[r]
                    flags = keyQFlags[r]
                    keyQReadIdx = (r + 1) and (KEY_QUEUE_CAP - 1)
                    keyQCount--
                    hasItem = true
                }
            }
            if (!hasItem) break
            keySeq = (keySeq + 1) and 0xFFFF
            Protocol.encodeKeyboardEvent(txKeyBuf, clientId, keySeq, kind, mods, code, scan, flags, ts)
            if (!writeAllTcp(channel, txKeyBuf, nowMs)) return false
        }
        return true
    }

    private fun handleRemoteActionReply(reply: Protocol.RemoteActionReply) {
        val masked = reply.seqNum and 0xFFFF
        for (i in 0 until 8) {
            if (pendingRemoteActive[i] && pendingRemoteSeq[i] == masked) {
                pendingRemoteActive[i] = false
                if (pendingRemoteCount > 0) pendingRemoteCount--
            }
        }
        val valid = (reply.stateFlags and Protocol.REMOTE_STATE_MIC_VALID) != 0
        if (valid) {
            val muted = (reply.stateFlags and Protocol.REMOTE_STATE_MIC_MUTED) != 0
            isPcMicStateValid = true
            isPcMicMuted = muted
            remoteStateListener?.invoke(muted, true)
        }
        if ((reply.stateFlags and Protocol.REMOTE_STATE_SPEAKER_VALID) != 0) {
            isPcSpeakerMuted = (reply.stateFlags and Protocol.REMOTE_STATE_SPEAKER_MUTED) != 0
        }
        if ((reply.stateFlags and Protocol.REMOTE_STATE_ACTION_FAILED) != 0) {
            val reason = if ((reply.stateFlags and Protocol.REMOTE_STATE_UIPI_BLOCKED) != 0) {
                "Admin needed on PC (UIPI)"
            } else if (reply.actionId == Protocol.REMOTE_MIC_MUTE_TOGGLE || reply.actionId == Protocol.REMOTE_QUERY_MIC_STATE) {
                "No active PC microphone found"
            } else {
                "Windows blocked or rejected action"
            }
            remoteActionErrorListener?.invoke(reply.actionId, reason)
        }
    }

    private fun drainAndRetryRemoteUdp(channel: DatagramChannel, nowMs: Long) {
        val ts = nowMs.toInt()
        for (k in 0 until 8) {
            var action: Byte = 0
            var has = false
            synchronized(remoteLock) {
                if (remoteQCount > 0) {
                    action = remoteQAction[remoteQRead]
                    remoteQRead = (remoteQRead + 1) and 15
                    remoteQCount--
                    has = true
                }
            }
            if (!has) break
            remoteSeq = (remoteSeq + 1) and 0xFFFF
            Protocol.encodeRemoteAction(txRemoteBuf, clientId, remoteSeq, action, 0, ts)
            safeUdpWrite(channel, txRemoteBuf, nowMs)
            // Track for lightweight UDP retransmission (15ms x 4 until 0x08 reply arrives)
            var slot = -1
            for (i in 0 until 8) if (!pendingRemoteActive[i]) { slot = i; break }
            if (slot < 0) slot = 0
            if (!pendingRemoteActive[slot]) pendingRemoteCount++
            pendingRemoteActive[slot] = true
            pendingRemoteSeq[slot] = remoteSeq
            pendingRemoteAction[slot] = action
            pendingRemoteTs[slot] = ts
            pendingRemoteRetries[slot] = 4
            pendingRemoteNextMs[slot] = nowMs + 20L
        }
        if (pendingRemoteCount > 0) {
            for (i in 0 until 8) {
                if (!pendingRemoteActive[i]) continue
                if (nowMs >= pendingRemoteNextMs[i]) {
                    Protocol.encodeRemoteAction(
                        txRemoteBuf, clientId, pendingRemoteSeq[i],
                        pendingRemoteAction[i], 0, pendingRemoteTs[i]
                    )
                    safeUdpWrite(channel, txRemoteBuf, nowMs)
                    pendingRemoteRetries[i]--
                    if (pendingRemoteRetries[i] <= 0) {
                        pendingRemoteActive[i] = false
                        if (pendingRemoteCount > 0) pendingRemoteCount--
                    } else {
                        pendingRemoteNextMs[i] = nowMs + 20L
                    }
                }
            }
        }
    }

    private fun drainRemoteQueueTcp(channel: SocketChannel, nowMs: Long): Boolean {
        val ts = nowMs.toInt()
        for (k in 0 until 8) {
            var action: Byte = 0
            var has = false
            synchronized(remoteLock) {
                if (remoteQCount > 0) {
                    action = remoteQAction[remoteQRead]
                    remoteQRead = (remoteQRead + 1) and 15
                    remoteQCount--
                    has = true
                }
            }
            if (!has) break
            remoteSeq = (remoteSeq + 1) and 0xFFFF
            Protocol.encodeRemoteAction(txRemoteBuf, clientId, remoteSeq, action, 0, ts)
            if (!writeAllTcp(channel, txRemoteBuf, nowMs)) return false
        }
        return true
    }

    private fun drainOutboundClipboardUdp(channel: DatagramChannel, nowMs: Long) {
        var sentCount = 0
        synchronized(clipLock) {
            val it = outClipQueue.iterator()
            while (it.hasNext() && sentCount < 4) {
                val c = it.next()
                if (nowMs >= c.nextSendMs) {
                    if (Protocol.encodeClipboardChunk(
                            txClipBuf, clientId, c.transferId, c.chunkIndex,
                            c.totalChunks, c.payload, 0, c.payload.size, c.flags
                        )
                    ) {
                        safeUdpWrite(channel, txClipBuf, nowMs)
                        sentCount++
                    }
                    c.retriesLeft--
                    if (c.retriesLeft <= 0) {
                        it.remove()
                    } else {
                        c.nextSendMs = nowMs + 40L
                    }
                }
            }
            hasPendingClipOut = outClipQueue.isNotEmpty()
        }
    }

    private fun drainOutboundClipboardTcp(channel: SocketChannel, nowMs: Long): Boolean {
        var sentCount = 0
        while (sentCount < 4) {
            val chunk: OutClipChunk? = synchronized(clipLock) {
                val item = outClipQueue.pollFirst()
                hasPendingClipOut = outClipQueue.isNotEmpty()
                item
            }
            if (chunk == null) break
            if (Protocol.encodeClipboardChunk(
                    txClipBuf, clientId, chunk.transferId, chunk.chunkIndex,
                    chunk.totalChunks, chunk.payload, 0, chunk.payload.size, chunk.flags
                )
            ) {
                if (!writeAllTcp(channel, txClipBuf, nowMs)) return false
                sentCount++
            }
        }
        return true
    }

    private fun clearPendingClipboardChunk(transferId: Int, chunkIndex: Int) {
        synchronized(clipLock) {
            val it = outClipQueue.iterator()
            while (it.hasNext()) {
                val c = it.next()
                if (c.transferId == transferId && c.chunkIndex == chunkIndex) {
                    it.remove()
                    break
                }
            }
            hasPendingClipOut = outClipQueue.isNotEmpty()
        }
    }

    private fun handleActionMacroAck(ack: Protocol.ActionMacroAck) {
        synchronized(macroLock) {
            val it = outMacroQueue.iterator()
            while (it.hasNext()) {
                if (it.next().seqNum == ack.ackSeqNum) {
                    it.remove()
                    break
                }
            }
            hasPendingMacroOut = outMacroQueue.isNotEmpty()
        }
        macroAckListener?.invoke(ack.ackSeqNum, ack.statusFlags)
    }

    private fun drainOutboundMacroUdp(channel: DatagramChannel, nowMs: Long) {
        val ts = nowMs.toInt()
        synchronized(macroLock) {
            val it = outMacroQueue.iterator()
            var sent = 0
            while (it.hasNext() && sent < 4) {
                val item = it.next()
                if (nowMs >= item.nextSendMs) {
                    if (Protocol.encodeActionMacro(
                            txMacroBuf, clientId, item.seqNum, item.actionType, 0,
                            item.payload, item.payload.size, ts
                        )
                    ) {
                        safeUdpWrite(channel, txMacroBuf, nowMs)
                        sent++
                    }
                    item.retriesLeft--
                    if (item.retriesLeft <= 0) {
                        it.remove()
                    } else {
                        item.nextSendMs = nowMs + 25L
                    }
                }
            }
            hasPendingMacroOut = outMacroQueue.isNotEmpty()
        }
    }

    private fun drainOutboundMacroTcp(channel: SocketChannel, nowMs: Long): Boolean {
        val ts = nowMs.toInt()
        var sent = 0
        while (sent < 4) {
            val item: OutMacroItem? = synchronized(macroLock) {
                val first = outMacroQueue.pollFirst()
                hasPendingMacroOut = outMacroQueue.isNotEmpty()
                first
            }
            if (item == null) break
            if (Protocol.encodeActionMacro(
                    txMacroBuf, clientId, item.seqNum, item.actionType, 0,
                    item.payload, item.payload.size, ts
                )
            ) {
                if (!writeAllTcp(channel, txMacroBuf, nowMs)) return false
                sent++
            }
        }
        return true
    }

    private fun flushNeutralUdp(channel: DatagramChannel, nowMs: Long) {
        ctrlSeq = (ctrlSeq + 1) and 0xFFFF
        Protocol.encodeControllerState(
            dst = txCtrlBuf, clientId = clientId, seqNum = ctrlSeq,
            buttonsBitmask = 0, lx = 0, ly = 0, rx = 0, ry = 0, l2 = 0, r2 = 0,
            gyroX = 0, gyroY = 0, gyroZ = 0, accelX = 0, accelY = 0, accelZ = 0,
            timestampMs = nowMs.toInt()
        )
        safeUdpWrite(channel, txCtrlBuf, nowMs)

        mouseSeq = (mouseSeq + 1) and 0xFFFF
        Protocol.encodeMouseTrackpad(
            dst = txMouseBuf, clientId = clientId, seqNum = mouseSeq,
            dx = 0, dy = 0, scrollY = 0, scrollX = 0, mouseButtons = 0,
            timestampMs = nowMs.toInt()
        )
        safeUdpWrite(channel, txMouseBuf, nowMs)

        keySeq = (keySeq + 1) and 0xFFFF
        Protocol.encodeKeyboardEvent(
            dst = txKeyBuf, clientId = clientId, seqNum = keySeq,
            eventKind = Protocol.KEY_EVENT_RELEASE_ALL,
            modifiers = 0, keyCode = 0, scanCode = 0, flags = 0,
            timestampMs = nowMs.toInt()
        )
        safeUdpWrite(channel, txKeyBuf, nowMs)
    }

    private fun flushNeutralTcp(channel: SocketChannel, nowMs: Long): Boolean {
        ctrlSeq = (ctrlSeq + 1) and 0xFFFF
        Protocol.encodeControllerState(
            dst = txCtrlBuf, clientId = clientId, seqNum = ctrlSeq,
            buttonsBitmask = 0, lx = 0, ly = 0, rx = 0, ry = 0, l2 = 0, r2 = 0,
            gyroX = 0, gyroY = 0, gyroZ = 0, accelX = 0, accelY = 0, accelZ = 0,
            timestampMs = nowMs.toInt()
        )
        if (!writeAllTcp(channel, txCtrlBuf, nowMs)) return false

        mouseSeq = (mouseSeq + 1) and 0xFFFF
        Protocol.encodeMouseTrackpad(
            dst = txMouseBuf, clientId = clientId, seqNum = mouseSeq,
            dx = 0, dy = 0, scrollY = 0, scrollX = 0, mouseButtons = 0,
            timestampMs = nowMs.toInt()
        )
        if (!writeAllTcp(channel, txMouseBuf, nowMs)) return false

        keySeq = (keySeq + 1) and 0xFFFF
        Protocol.encodeKeyboardEvent(
            dst = txKeyBuf, clientId = clientId, seqNum = keySeq,
            eventKind = Protocol.KEY_EVENT_RELEASE_ALL,
            modifiers = 0, keyCode = 0, scanCode = 0, flags = 0,
            timestampMs = nowMs.toInt()
        )
        return writeAllTcp(channel, txKeyBuf, nowMs)
    }

    private fun clearPendingConfigSyncChunk(transferId: Int, chunkIndex: Int) {
        synchronized(configSyncLock) {
            val it = outConfigSyncQueue.iterator()
            while (it.hasNext()) {
                val c = it.next()
                if (c.transferId == transferId && c.chunkIndex == chunkIndex) {
                    it.remove()
                    break
                }
            }
            hasPendingConfigSyncOut = outConfigSyncQueue.isNotEmpty()
        }
    }

    private fun drainOutboundConfigSyncUdp(channel: DatagramChannel, nowMs: Long) {
        var sentCount = 0
        synchronized(configSyncLock) {
            val it = outConfigSyncQueue.iterator()
            while (it.hasNext() && sentCount < 4) {
                val c = it.next()
                if (nowMs >= c.nextSendMs) {
                    if (Protocol.encodeConfigSyncChunk(
                            txConfigSyncBuf, clientId, c.transferId, c.chunkIndex,
                            c.totalChunks, c.payload, 0, c.payload.size, c.flags
                        )
                    ) {
                        safeUdpWrite(channel, txConfigSyncBuf, nowMs)
                        sentCount++
                    }
                    c.retriesLeft--
                    if (c.retriesLeft <= 0) {
                        it.remove()
                    } else {
                        c.nextSendMs = nowMs + 45L
                    }
                }
            }
            hasPendingConfigSyncOut = outConfigSyncQueue.isNotEmpty()
        }
    }

    private fun drainOutboundConfigSyncTcp(channel: SocketChannel, nowMs: Long): Boolean {
        var sentCount = 0
        while (sentCount < 4) {
            val chunk: OutConfigSyncChunk? = synchronized(configSyncLock) {
                val item = outConfigSyncQueue.pollFirst()
                hasPendingConfigSyncOut = outConfigSyncQueue.isNotEmpty()
                item
            }
            if (chunk == null) break
            if (Protocol.encodeConfigSyncChunk(
                    txConfigSyncBuf, clientId, chunk.transferId, chunk.chunkIndex,
                    chunk.totalChunks, chunk.payload, 0, chunk.payload.size, chunk.flags
                )
            ) {
                if (!writeAllTcp(channel, txConfigSyncBuf, nowMs)) return false
                sentCount++
            }
        }
        return true
    }

    private fun drainOutboundAudioCtrlUdp(channel: DatagramChannel, nowMs: Long) {
        var sent = 0
        while (sent < 8) {
            val item: OutAudioCtrl? = synchronized(audioCtrlLock) {
                val first = outAudioCtrlQueue.pollFirst()
                hasPendingAudioCtrl = outAudioCtrlQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodeAudioControl(
                txAudioCtrlBuf, clientId, item.seqNum, item.command, item.targetDeviceId,
                item.volumePct, item.vuLevelPct, item.syncOffsetMs,
                Protocol.AUDIO_DEFAULT_SAMPLE_RATE_HZ, item.flags, item.participantState, item.label
            )
            safeUdpWrite(channel, txAudioCtrlBuf, nowMs)
            sent++
        }
    }

    private fun drainOutboundAudioCtrlTcp(channel: SocketChannel, nowMs: Long): Boolean {
        var sent = 0
        while (sent < 8) {
            val item: OutAudioCtrl? = synchronized(audioCtrlLock) {
                val first = outAudioCtrlQueue.pollFirst()
                hasPendingAudioCtrl = outAudioCtrlQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodeAudioControl(
                txAudioCtrlBuf, clientId, item.seqNum, item.command, item.targetDeviceId,
                item.volumePct, item.vuLevelPct, item.syncOffsetMs,
                Protocol.AUDIO_DEFAULT_SAMPLE_RATE_HZ, item.flags, item.participantState, item.label
            )
            if (!writeAllTcp(channel, txAudioCtrlBuf, nowMs)) return false
            sent++
        }
        return true
    }

    private fun drainOutboundAudioFrameUdp(channel: DatagramChannel, nowMs: Long) {
        var sent = 0
        while (sent < 4) {
            var ok = false
            synchronized(audioFrameLock) {
                if (outAudioFrameRead < outAudioFrameWrite) {
                    val slot = outAudioFrameSlots[outAudioFrameRead and 7]
                    ok = Protocol.encodeAudioFrame(
                        txAudioFrameBuf, slot.sourceId, slot.seqNum, slot.codecFlags,
                        slot.channels, slot.frameSamples, slot.hostTimestampUs,
                        slot.payload, 0, slot.payloadLen, 0
                    )
                    outAudioFrameRead++
                    hasPendingAudioFrame = (outAudioFrameRead < outAudioFrameWrite)
                } else {
                    hasPendingAudioFrame = false
                }
            }
            if (!ok) break
            safeUdpWrite(channel, txAudioFrameBuf, nowMs)
            sent++
        }
    }

    private fun drainOutboundAudioFrameTcp(channel: SocketChannel, nowMs: Long): Boolean {
        var sent = 0
        while (sent < 4) {
            var ok = false
            synchronized(audioFrameLock) {
                if (outAudioFrameRead < outAudioFrameWrite) {
                    val slot = outAudioFrameSlots[outAudioFrameRead and 7]
                    ok = Protocol.encodeAudioFrame(
                        txAudioFrameBuf, slot.sourceId, slot.seqNum, slot.codecFlags,
                        slot.channels, slot.frameSamples, slot.hostTimestampUs,
                        slot.payload, 0, slot.payloadLen, 0
                    )
                    outAudioFrameRead++
                    hasPendingAudioFrame = (outAudioFrameRead < outAudioFrameWrite)
                } else {
                    hasPendingAudioFrame = false
                }
            }
            if (!ok) break
            if (!writeAllTcp(channel, txAudioFrameBuf, nowMs)) return false
            sent++
        }
        return true
    }

    private fun drainOutboundMirrorCtrlUdp(channel: DatagramChannel, nowMs: Long) {
        var sent = 0
        while (sent < 12) {
            val item: OutMirrorCtrl? = synchronized(mirrorCtrlLock) {
                val first = outMirrorCtrlQueue.pollFirst()
                hasPendingMirrorCtrl = outMirrorCtrlQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodeMirrorControl(
                txMirrorCtrlBuf, clientId, item.seqNum, item.command,
                item.actionOrFps, item.param1, item.param2, item.scrollDelta, item.hwndHash, item.label
            )
            safeUdpWrite(channel, txMirrorCtrlBuf, nowMs)
            sent++
        }
    }

    private fun drainOutboundMirrorCtrlTcp(channel: SocketChannel, nowMs: Long): Boolean {
        var sent = 0
        while (sent < 12) {
            val item: OutMirrorCtrl? = synchronized(mirrorCtrlLock) {
                val first = outMirrorCtrlQueue.pollFirst()
                hasPendingMirrorCtrl = outMirrorCtrlQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodeMirrorControl(
                txMirrorCtrlBuf, clientId, item.seqNum, item.command,
                item.actionOrFps, item.param1, item.param2, item.scrollDelta, item.hwndHash, item.label
            )
            if (!writeAllTcp(channel, txMirrorCtrlBuf, nowMs)) return false
            sent++
        }
        return true
    }

    private fun drainOutboundPowerCtrlUdp(channel: DatagramChannel, nowMs: Long) {
        val ts = nowMs.toInt()
        var sent = 0
        while (sent < 4) {
            val item: OutPowerCtrl? = synchronized(powerCtrlLock) {
                val first = outPowerCtrlQueue.pollFirst()
                hasPendingPowerCtrl = outPowerCtrlQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodePowerControl(
                txPowerCtrlBuf, clientId, item.seqNum, item.command, item.mode, item.minutes, 0, 0, ts
            )
            safeUdpWrite(channel, txPowerCtrlBuf, nowMs)
            sent++
        }
    }

    private fun drainOutboundPowerCtrlTcp(channel: SocketChannel, nowMs: Long): Boolean {
        val ts = nowMs.toInt()
        var sent = 0
        while (sent < 4) {
            val item: OutPowerCtrl? = synchronized(powerCtrlLock) {
                val first = outPowerCtrlQueue.pollFirst()
                hasPendingPowerCtrl = outPowerCtrlQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodePowerControl(
                txPowerCtrlBuf, clientId, item.seqNum, item.command, item.mode, item.minutes, 0, 0, ts
            )
            if (!writeAllTcp(channel, txPowerCtrlBuf, nowMs)) return false
            sent++
        }
        return true
    }

    private fun drainOutboundAuthGameUdp(channel: DatagramChannel, nowMs: Long) {
        val ts = nowMs.toInt()
        val mySlot = assignedSlot.coerceIn(0, 4)
        var sent = 0
        while (sent < 6) {
            val item: OutAuthorityGame? = synchronized(authGameLock) {
                val first = outAuthGameQueue.pollFirst()
                hasPendingAuthGame = outAuthGameQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodeAuthorityMiniGame(
                txAuthGameBuf, mySlot, item.seqNum, item.command, item.gameType,
                item.targetDeviceId, item.targetMask, item.roundId, item.moveValue,
                timestampMs = ts, label = item.label
            )
            safeUdpWrite(channel, txAuthGameBuf, nowMs)
            sent++
        }
    }

    private fun drainOutboundAuthGameTcp(channel: SocketChannel, nowMs: Long): Boolean {
        val ts = nowMs.toInt()
        val mySlot = assignedSlot.coerceIn(0, 4)
        var sent = 0
        while (sent < 6) {
            val item: OutAuthorityGame? = synchronized(authGameLock) {
                val first = outAuthGameQueue.pollFirst()
                hasPendingAuthGame = outAuthGameQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodeAuthorityMiniGame(
                txAuthGameBuf, mySlot, item.seqNum, item.command, item.gameType,
                item.targetDeviceId, item.targetMask, item.roundId, item.moveValue,
                timestampMs = ts, label = item.label
            )
            if (!writeAllTcp(channel, txAuthGameBuf, nowMs)) return false
            sent++
        }
        return true
    }

    private fun drainOutboundAudioProcUdp(channel: DatagramChannel, nowMs: Long) {
        val ts = nowMs.toInt()
        val mySlot = assignedSlot.coerceIn(0, 4)
        var sent = 0
        while (sent < 4) {
            val item: OutAudioProcess? = synchronized(audioProcLock) {
                val first = outAudioProcQueue.pollFirst()
                hasPendingAudioProc = outAudioProcQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodeAudioProcessControl(
                txAudioProcBuf, mySlot, item.seqNum, item.command,
                selectedPid = 0L, targetPid = item.targetPid, flags = 0, timestampMs = ts
            )
            safeUdpWrite(channel, txAudioProcBuf, nowMs)
            sent++
        }
    }

    private fun drainOutboundAudioProcTcp(channel: SocketChannel, nowMs: Long): Boolean {
        val ts = nowMs.toInt()
        val mySlot = assignedSlot.coerceIn(0, 4)
        var sent = 0
        while (sent < 4) {
            val item: OutAudioProcess? = synchronized(audioProcLock) {
                val first = outAudioProcQueue.pollFirst()
                hasPendingAudioProc = outAudioProcQueue.isNotEmpty()
                first
            }
            if (item == null) break
            Protocol.encodeAudioProcessControl(
                txAudioProcBuf, mySlot, item.seqNum, item.command,
                selectedPid = 0L, targetPid = item.targetPid, flags = 0, timestampMs = ts
            )
            if (!writeAllTcp(channel, txAudioProcBuf, nowMs)) return false
            sent++
        }
        return true
    }

    private fun isSensitiveControlPacket(packetType: Byte): Boolean = when (packetType) {
        Protocol.PACKET_TYPE_CONTROLLER,
        Protocol.PACKET_TYPE_MOUSE,
        Protocol.PACKET_TYPE_KEYBOARD,
        Protocol.PACKET_TYPE_CLIPBOARD,
        Protocol.PACKET_TYPE_REMOTE_ACTION,
        Protocol.PACKET_TYPE_ACTION_MACRO,
        Protocol.PACKET_TYPE_CONFIG_SYNC,
        Protocol.PACKET_TYPE_AUDIO_CONTROL,
        Protocol.PACKET_TYPE_MIRROR_CTRL,
        Protocol.PACKET_TYPE_POWER_CTRL,
        Protocol.PACKET_TYPE_AUTHORITY_GAME,
        Protocol.PACKET_TYPE_AUDIO_PROCESS -> true
        else -> false
    }

    /** Zero-GC SipHash-2-4 envelope wrapping when paired & session authenticated. */
    private fun prepareWireBuffer(buf: ByteBuffer): ByteBuffer {
        if (!buf.hasRemaining()) return buf
        val key = sharedKey16 ?: return buf
        if (!isSessionAuthenticated) return buf
        val type = buf.get(buf.position())
        if (!isSensitiveControlPacket(type)) return buf
        txAuthCounter++
        if (txAuthCounter == 0) txAuthCounter = 1
        return if (PacketAuth.wrapBuffer(key, clientId, txAuthCounter, buf, txAuthBuf)) {
            txAuthBuf
        } else {
            buf
        }
    }

    /**
     * Prevents sending raw unwrapped 0x01/0x02/0x05/etc. over LAN while the PC requires SipHash auth
     * (or while a paired Wi-Fi device is completing its 2ms 0x0F re-auth handshake).
     */
    private fun shouldGateUnauthenticatedSensitivePacket(buf: ByteBuffer, nowMs: Long): Boolean {
        if (!buf.hasRemaining()) return false
        if (isSessionAuthenticated || linkBadge == LinkBadge.USB) return false
        val type = buf.get(buf.position())
        if (!isSensitiveControlPacket(type)) return false
        val awaitingAuth = isServerAuthRequired || (sharedKey16 != null && !isConnected)
        if (!awaitingAuth) return false
        if (nowMs >= pairRejectedCooldownUntilMs && (lastPairReqMs == 0L || (nowMs - lastPairReqMs) >= 1_000L)) {
            forcePairingRequestPending = true
        }
        return true
    }

    private fun safeUdpWrite(channel: DatagramChannel, buf: ByteBuffer, nowMs: Long): Boolean {
        if (shouldGateUnauthenticatedSensitivePacket(buf, nowMs)) return true
        val wireBuf = prepareWireBuffer(buf)
        return try {
            val n = channel.write(wireBuf)
            if (n > 0) {
                lastSendSuccessMs = nowMs
                profiler.recordTxPacket(nowMs)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun writeAllTcp(channel: SocketChannel, buf: ByteBuffer, nowMs: Long): Boolean {
        if (shouldGateUnauthenticatedSensitivePacket(buf, nowMs)) return true
        val wireBuf = prepareWireBuffer(buf)
        var spins = 0
        while (wireBuf.hasRemaining()) {
            val written = try {
                channel.write(wireBuf)
            } catch (_: IOException) {
                return false
            }
            if (written < 0) return false
            if (written == 0) {
                if (++spins > 50) return false
                LockSupport.parkNanos(500_000L)
            }
        }
        lastSendSuccessMs = nowMs
        profiler.recordTxPacket(nowMs)
        return true
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    companion object {
        private const val KEY_QUEUE_CAP: Int = 64
        private const val MIN_CTRL_INTERVAL_NS: Long = 3_800_000L        // ~260 Hz cap
        private const val KEEPALIVE_CTRL_INTERVAL_NS: Long = 40_000_000L // 25 Hz idle keepalive
        private const val HEARTBEAT_INTERVAL_MS: Long = 500L
        private const val USB_HEARTBEAT_INTERVAL_MS: Long = 250L
        private const val BG_HEARTBEAT_INTERVAL_MS: Long = 1_000L        // Low-power 1 Hz keepalive in background
        private const val STALL_DETECT_MS: Long = 1_500L                 // Foreground Wi-Fi stall watchdog (1.5s)
        private const val USB_STALL_DETECT_MS: Long = 600L               // Fast USB unplug detection (<1s failover)
        private const val USB_TCP_SILENCE_MS: Long = 700L                // Fast ADB TCP silence detection
        private const val BG_STALL_DETECT_MS: Long = 3_800L              // Background keep-alive stall threshold
        private const val STALL_COOLDOWN_MS: Long = 2_500L               // Avoid rapid re-bind thrashing
        private const val USB_STALL_COOLDOWN_MS: Long = 700L             // Fast USB failover trigger
        private const val CONNECTION_TIMEOUT_MS: Long = 3_200L
        private const val BG_CONNECTION_TIMEOUT_MS: Long = 6_500L
        private const val LOOP_PARK_NS: Long = 2_000_000L
        private const val BG_LOOP_PARK_NS: Long = 40_000_000L
        private const val UDP_REBUILD_DELAY_NS: Long = 250_000_000L
        private const val TCP_RECONNECT_DELAY_NS: Long = 1_200_000_000L
    }
}
