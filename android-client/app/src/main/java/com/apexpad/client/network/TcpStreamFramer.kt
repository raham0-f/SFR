package com.apexpad.client.network

import com.apexpad.client.protocol.Protocol
import com.apexpad.client.security.PacketAuth
import com.apexpad.client.security.ReplayWindow64
import java.nio.ByteBuffer

/**
 * Zero-allocation TCP stream frame assembler matching windows-server/src/network_server.cpp.
 *
 * Server -> Client TCP frames:
 *  - 0x03 (HapticFeedbackPacket):  8 bytes
 *  - 0x04 (HeartbeatPacket):      16 bytes
 *  - 0x06 (KeyboardAckPacket):     8 bytes
 *  - 0x07 (ClipboardChunkPacket): 12 + payload_len bytes (payload_len <= 1024)
 *  - 0x08 (RemoteActionReply):    12 bytes
 *  - 0x09 (ClipboardAckPacket):    8 bytes
 *  - 0x0B (SystemTelemetryPacket):48 bytes
 *  - 0x0C (ActiveProfileHint):    40 bytes
 *  - 0x0D (ActionMacroAckPacket):  8 bytes
 *  - 0x0E (SystemSpecsPacket):   256 bytes
 *  - 0x0F (PairingHandshake):     96 bytes
 *  - 0x10 (RacingTelemetry):      24 bytes
 *  - 0x11 (ConfigSyncChunk):      12 + payload_len bytes (payload_len <= 1024)
 *  - 0x12 (ConfigSyncAck):         8 bytes
 *  - 0x13 (AudioControlPacket):   48 bytes (SipHash-2-4 authenticated via 0xAA)
 *  - 0x14 (AudioFramePacket):     16 + payload_len bytes (payload_len <= 1024)
 *  - 0x15 (AudioClockSyncPacket): 32 bytes
 *  - 0x16 (CapabilityHandshake):  64 bytes
 *  - 0x17 (SystemStatePacket):   128 bytes
 *  - 0x18 (WindowMirrorControl):  48 bytes
 *  - 0x19 (WindowMirrorFrame):    20 + payload_len bytes (payload_len <= 1400)
 *  - 0x1A (PowerControlPacket):   32 bytes
 *  - 0x1B (ConnectedRosterPacket):216 bytes
 *  - 0x1C (AuthorityMiniGame):    64 bytes (SipHash-2-4 authenticated via 0xAA)
 *  - 0xAA (AuthEnvelope):          8 + inner_len + 8 bytes (SipHash-2-4 authenticated wrapper)
 *
 * Properly handles both TCP coalescing and arbitrary fragmentation using ByteBuffer.compact()
 * with ZERO heap allocations.
 */
class TcpStreamFramer(
    private val hapticHolder: Protocol.HapticFeedback = Protocol.HapticFeedback(),
    private val heartbeatHolder: Protocol.HeartbeatReply = Protocol.HeartbeatReply(),
    private val kbAckHolder: Protocol.KeyboardAck = Protocol.KeyboardAck(),
    private val clipChunkHolder: Protocol.ClipboardChunk = Protocol.ClipboardChunk(),
    private val remoteReplyHolder: Protocol.RemoteActionReply = Protocol.RemoteActionReply(),
    private val clipAckHolder: Protocol.ClipboardAck = Protocol.ClipboardAck(),
    private val sysTelemetryHolder: Protocol.SystemTelemetry = Protocol.SystemTelemetry(),
    private val profileHintHolder: Protocol.ActiveProfileHint = Protocol.ActiveProfileHint(),
    private val macroAckHolder: Protocol.ActionMacroAck = Protocol.ActionMacroAck(),
    private val sysSpecsHolder: Protocol.SystemSpecs = Protocol.SystemSpecs(),
    private val pairingHolder: Protocol.PairingHandshake = Protocol.PairingHandshake(),
    private val racingTelHolder: Protocol.RacingTelemetry = Protocol.RacingTelemetry(),
    private val configSyncChunkHolder: Protocol.ConfigSyncChunk = Protocol.ConfigSyncChunk(),
    private val configSyncAckHolder: Protocol.ConfigSyncAck = Protocol.ConfigSyncAck(),
    private val audioControlHolder: Protocol.AudioControl = Protocol.AudioControl(),
    private val audioFrameHolder: Protocol.AudioFrame = Protocol.AudioFrame(),
    private val audioClockHolder: Protocol.AudioClockSync = Protocol.AudioClockSync(),
    private val capabilityHolder: Protocol.CapabilityHandshake = Protocol.CapabilityHandshake(),
    private val systemStateHolder: Protocol.SystemState = Protocol.SystemState(),
    private val mirrorCtrlHolder: Protocol.MirrorControl = Protocol.MirrorControl(),
    private val mirrorFrameHolder: Protocol.MirrorFrameChunk = Protocol.MirrorFrameChunk(),
    private val powerCtrlHolder: Protocol.PowerControl = Protocol.PowerControl(),
    private val rosterHolder: Protocol.ConnectedRoster = Protocol.ConnectedRoster(),
    private val authorityGameHolder: Protocol.AuthorityMiniGame = Protocol.AuthorityMiniGame(),
    private val audioProcessHolder: Protocol.AudioProcessControl = Protocol.AudioProcessControl(),
    private val authKeyProvider: (() -> ByteArray?)? = null,
    private val authReplayWindow: ReplayWindow64? = null
) {
    private val profileNameScratch = ByteArray(36)
    private val specsScratch64 = ByteArray(64)
    private val pairScratch32 = ByteArray(32)
    private val authCounterScratch = IntArray(1)

    interface FrameConsumer {
        fun onHapticFrame(haptic: Protocol.HapticFeedback)
        fun onHeartbeatFrame(heartbeat: Protocol.HeartbeatReply)
        fun onKeyboardAckFrame(ack: Protocol.KeyboardAck) {}
        fun onClipboardChunkFrame(chunk: Protocol.ClipboardChunk) {}
        fun onRemoteActionReplyFrame(reply: Protocol.RemoteActionReply) {}
        fun onClipboardAckFrame(ack: Protocol.ClipboardAck) {}
        fun onSystemTelemetryFrame(telemetry: Protocol.SystemTelemetry) {}
        fun onProfileHintFrame(hint: Protocol.ActiveProfileHint) {}
        fun onActionMacroAckFrame(ack: Protocol.ActionMacroAck) {}
        fun onSystemSpecsFrame(specs: Protocol.SystemSpecs) {}
        fun onPairingFrame(pairing: Protocol.PairingHandshake) {}
        fun onRacingTelemetryFrame(racing: Protocol.RacingTelemetry) {}
        fun onConfigSyncChunkFrame(chunk: Protocol.ConfigSyncChunk) {}
        fun onConfigSyncAckFrame(ack: Protocol.ConfigSyncAck) {}
        fun onAudioControlFrame(ctrl: Protocol.AudioControl) {}
        fun onAudioFrame(frame: Protocol.AudioFrame) {}
        fun onAudioClockSyncFrame(clock: Protocol.AudioClockSync) {}
        fun onCapabilityFrame(cap: Protocol.CapabilityHandshake) {}
        fun onSystemStateFrame(state: Protocol.SystemState) {}
        fun onMirrorControlFrame(ctrl: Protocol.MirrorControl) {}
        fun onMirrorFrameChunk(chunk: Protocol.MirrorFrameChunk) {}
        fun onPowerControlFrame(power: Protocol.PowerControl) {}
        fun onConnectedRosterFrame(roster: Protocol.ConnectedRoster) {}
        fun onAuthorityMiniGameFrame(game: Protocol.AuthorityMiniGame) {}
        fun onAudioProcessFrame(proc: Protocol.AudioProcessControl) {}
    }

    enum class Result {
        OK,
        DESYNC
    }

    fun drainCompleteFrames(rxBuf: ByteBuffer, consumer: FrameConsumer): Result {
        rxBuf.flip()
        try {
            while (rxBuf.hasRemaining()) {
                val pos = rxBuf.position()
                val packetType = rxBuf.get(pos)
                val expectedLen: Int

                if (packetType == Protocol.PACKET_TYPE_AUTH_ENVELOPE) {
                    if (rxBuf.remaining() < Protocol.SIZE_AUTH_ENVELOPE_HEADER) {
                        break
                    }
                    val innerLen = rxBuf.getShort(pos + 2).toInt() and 0xFFFF
                    if (innerLen <= 0 || innerLen > Protocol.AUTH_MAX_INNER_BYTES) {
                        rxBuf.clear()
                        return Result.DESYNC
                    }
                    expectedLen = Protocol.SIZE_AUTH_ENVELOPE_HEADER + innerLen + Protocol.SIZE_AUTH_TAG_BYTES
                    if (rxBuf.remaining() < expectedLen) {
                        break
                    }
                    val key = authKeyProvider?.invoke()
                    if (key != null) {
                        val verifiedInner = PacketAuth.verifyBuffer(key, rxBuf, authCounterScratch)
                        if (verifiedInner == innerLen) {
                            val replayOk = authReplayWindow?.checkAndAccept(authCounterScratch[0]) ?: true
                            if (replayOk) {
                                val savedLimit = rxBuf.limit()
                                rxBuf.position(pos + Protocol.SIZE_AUTH_ENVELOPE_HEADER)
                                rxBuf.limit(pos + Protocol.SIZE_AUTH_ENVELOPE_HEADER + innerLen)
                                dispatchInnerFrame(rxBuf, consumer)
                                rxBuf.limit(savedLimit)
                            }
                        }
                    }
                    rxBuf.position(pos + expectedLen)
                    continue
                } else if (packetType == Protocol.PACKET_TYPE_CLIPBOARD ||
                    packetType == Protocol.PACKET_TYPE_CONFIG_SYNC
                ) {
                    if (rxBuf.remaining() < Protocol.SIZE_CLIPBOARD_HEADER) {
                        break
                    }
                    val payloadLen = rxBuf.getShort(pos + 8).toInt() and 0xFFFF
                    if (payloadLen > Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD) {
                        rxBuf.clear()
                        return Result.DESYNC
                    }
                    expectedLen = Protocol.SIZE_CLIPBOARD_HEADER + payloadLen
                } else if (packetType == Protocol.PACKET_TYPE_AUDIO_FRAME) {
                    if (rxBuf.remaining() < Protocol.SIZE_AUDIO_FRAME_HEADER) {
                        break
                    }
                    val payloadLen = rxBuf.getShort(pos + 12).toInt() and 0xFFFF
                    if (payloadLen > Protocol.AUDIO_MAX_FRAME_PAYLOAD) {
                        rxBuf.clear()
                        return Result.DESYNC
                    }
                    expectedLen = Protocol.SIZE_AUDIO_FRAME_HEADER + payloadLen
                } else if (packetType == Protocol.PACKET_TYPE_MIRROR_FRAME) {
                    if (rxBuf.remaining() < Protocol.SIZE_MIRROR_FRAME_HEADER) {
                        break
                    }
                    val payloadLen = rxBuf.getShort(pos + 2).toInt() and 0xFFFF
                    if (payloadLen > Protocol.MIRROR_MAX_CHUNK_PAYLOAD) {
                        rxBuf.clear()
                        return Result.DESYNC
                    }
                    expectedLen = Protocol.SIZE_MIRROR_FRAME_HEADER + payloadLen
                } else {
                    expectedLen = expectedServerPacketSize(packetType)
                    if (expectedLen == 0) {
                        rxBuf.clear()
                        return Result.DESYNC
                    }
                }

                if (rxBuf.remaining() < expectedLen) {
                    break
                }

                dispatchInnerFrame(rxBuf, consumer)
                rxBuf.position(pos + expectedLen)
            }
        } finally {
            rxBuf.compact()
        }
        return Result.OK
    }

    private fun dispatchInnerFrame(rxBuf: ByteBuffer, consumer: FrameConsumer) {
        if (!rxBuf.hasRemaining()) return
        when (rxBuf.get(rxBuf.position())) {
            Protocol.PACKET_TYPE_HAPTIC -> {
                if (Protocol.decodeHapticFeedback(rxBuf, hapticHolder)) {
                    consumer.onHapticFrame(hapticHolder)
                }
            }
            Protocol.PACKET_TYPE_HEARTBEAT -> {
                if (Protocol.decodeHeartbeatReply(rxBuf, heartbeatHolder)) {
                    consumer.onHeartbeatFrame(heartbeatHolder)
                }
            }
            Protocol.PACKET_TYPE_KEYBOARD_ACK -> {
                if (Protocol.decodeKeyboardAck(rxBuf, kbAckHolder)) {
                    consumer.onKeyboardAckFrame(kbAckHolder)
                }
            }
            Protocol.PACKET_TYPE_CLIPBOARD -> {
                if (Protocol.decodeClipboardChunk(rxBuf, clipChunkHolder)) {
                    consumer.onClipboardChunkFrame(clipChunkHolder)
                }
            }
            Protocol.PACKET_TYPE_REMOTE_ACTION -> {
                if (Protocol.decodeRemoteActionReply(rxBuf, remoteReplyHolder)) {
                    consumer.onRemoteActionReplyFrame(remoteReplyHolder)
                }
            }
            Protocol.PACKET_TYPE_CLIPBOARD_ACK -> {
                if (Protocol.decodeClipboardAck(rxBuf, clipAckHolder)) {
                    consumer.onClipboardAckFrame(clipAckHolder)
                }
            }
            Protocol.PACKET_TYPE_SYS_TELEMETRY -> {
                if (Protocol.decodeSystemTelemetry(rxBuf, sysTelemetryHolder)) {
                    consumer.onSystemTelemetryFrame(sysTelemetryHolder)
                }
            }
            Protocol.PACKET_TYPE_PROFILE_HINT -> {
                if (Protocol.decodeActiveProfileHint(rxBuf, profileHintHolder, profileNameScratch)) {
                    consumer.onProfileHintFrame(profileHintHolder)
                }
            }
            Protocol.PACKET_TYPE_MACRO_ACK -> {
                if (Protocol.decodeActionMacroAck(rxBuf, macroAckHolder)) {
                    consumer.onActionMacroAckFrame(macroAckHolder)
                }
            }
            Protocol.PACKET_TYPE_SYS_SPECS -> {
                if (Protocol.decodeSystemSpecs(rxBuf, sysSpecsHolder, specsScratch64)) {
                    consumer.onSystemSpecsFrame(sysSpecsHolder)
                }
            }
            Protocol.PACKET_TYPE_PAIRING -> {
                if (Protocol.decodePairingHandshake(rxBuf, pairingHolder, pairScratch32)) {
                    consumer.onPairingFrame(pairingHolder)
                }
            }
            Protocol.PACKET_TYPE_RACING_TEL -> {
                if (Protocol.decodeRacingTelemetry(rxBuf, racingTelHolder)) {
                    consumer.onRacingTelemetryFrame(racingTelHolder)
                }
            }
            Protocol.PACKET_TYPE_CONFIG_SYNC -> {
                if (Protocol.decodeConfigSyncChunk(rxBuf, configSyncChunkHolder)) {
                    consumer.onConfigSyncChunkFrame(configSyncChunkHolder)
                }
            }
            Protocol.PACKET_TYPE_CONFIG_SYNC_ACK -> {
                if (Protocol.decodeConfigSyncAck(rxBuf, configSyncAckHolder)) {
                    consumer.onConfigSyncAckFrame(configSyncAckHolder)
                }
            }
            Protocol.PACKET_TYPE_AUDIO_CONTROL -> {
                if (Protocol.decodeAudioControl(rxBuf, audioControlHolder, pairScratch32)) {
                    consumer.onAudioControlFrame(audioControlHolder)
                }
            }
            Protocol.PACKET_TYPE_AUDIO_FRAME -> {
                if (Protocol.decodeAudioFrame(rxBuf, audioFrameHolder)) {
                    consumer.onAudioFrame(audioFrameHolder)
                }
            }
            Protocol.PACKET_TYPE_AUDIO_CLOCK -> {
                if (Protocol.decodeAudioClockSync(rxBuf, audioClockHolder)) {
                    consumer.onAudioClockSyncFrame(audioClockHolder)
                }
            }
            Protocol.PACKET_TYPE_CAPABILITY -> {
                if (Protocol.decodeCapabilityHandshake(rxBuf, capabilityHolder, pairScratch32)) {
                    consumer.onCapabilityFrame(capabilityHolder)
                }
            }
            Protocol.PACKET_TYPE_SYSTEM_STATE -> {
                if (Protocol.decodeSystemState(rxBuf, systemStateHolder, specsScratch64)) {
                    consumer.onSystemStateFrame(systemStateHolder)
                }
            }
            Protocol.PACKET_TYPE_MIRROR_CTRL -> {
                if (Protocol.decodeMirrorControl(rxBuf, mirrorCtrlHolder, pairScratch32)) {
                    consumer.onMirrorControlFrame(mirrorCtrlHolder)
                }
            }
            Protocol.PACKET_TYPE_MIRROR_FRAME -> {
                if (Protocol.decodeMirrorFrameChunk(rxBuf, mirrorFrameHolder)) {
                    consumer.onMirrorFrameChunk(mirrorFrameHolder)
                }
            }
            Protocol.PACKET_TYPE_POWER_CTRL -> {
                if (Protocol.decodePowerControl(rxBuf, powerCtrlHolder)) {
                    consumer.onPowerControlFrame(powerCtrlHolder)
                }
            }
            Protocol.PACKET_TYPE_CONNECTED_ROSTER -> {
                if (Protocol.decodeConnectedRoster(rxBuf, rosterHolder, pairScratch32)) {
                    consumer.onConnectedRosterFrame(rosterHolder)
                }
            }
            Protocol.PACKET_TYPE_AUTHORITY_GAME -> {
                if (Protocol.decodeAuthorityMiniGame(rxBuf, authorityGameHolder, pairScratch32)) {
                    consumer.onAuthorityMiniGameFrame(authorityGameHolder)
                }
            }
            Protocol.PACKET_TYPE_AUDIO_PROCESS -> {
                if (Protocol.decodeAudioProcessControl(rxBuf, audioProcessHolder, pairScratch32)) {
                    consumer.onAudioProcessFrame(audioProcessHolder)
                }
            }
        }
    }

    companion object {
        fun expectedServerPacketSize(packetType: Byte): Int = when (packetType) {
            Protocol.PACKET_TYPE_HAPTIC -> Protocol.SIZE_HAPTIC_PACKET
            Protocol.PACKET_TYPE_HEARTBEAT -> Protocol.SIZE_HEARTBEAT_PACKET
            Protocol.PACKET_TYPE_KEYBOARD_ACK -> Protocol.SIZE_KEYBOARD_ACK_PACKET
            Protocol.PACKET_TYPE_CLIPBOARD -> Protocol.SIZE_CLIPBOARD_HEADER
            Protocol.PACKET_TYPE_REMOTE_ACTION -> Protocol.SIZE_REMOTE_ACTION_PACKET
            Protocol.PACKET_TYPE_CLIPBOARD_ACK -> Protocol.SIZE_CLIPBOARD_ACK_PACKET
            Protocol.PACKET_TYPE_SYS_TELEMETRY -> Protocol.SIZE_SYS_TELEMETRY_PACKET
            Protocol.PACKET_TYPE_PROFILE_HINT -> Protocol.SIZE_PROFILE_HINT_PACKET
            Protocol.PACKET_TYPE_MACRO_ACK -> Protocol.SIZE_MACRO_ACK_PACKET
            Protocol.PACKET_TYPE_SYS_SPECS -> Protocol.SIZE_SYS_SPECS_PACKET
            Protocol.PACKET_TYPE_PAIRING -> Protocol.SIZE_PAIRING_PACKET
            Protocol.PACKET_TYPE_RACING_TEL -> Protocol.SIZE_RACING_TEL_PACKET
            Protocol.PACKET_TYPE_CONFIG_SYNC -> Protocol.SIZE_CONFIG_SYNC_HEADER
            Protocol.PACKET_TYPE_CONFIG_SYNC_ACK -> Protocol.SIZE_CONFIG_SYNC_ACK_PACKET
            Protocol.PACKET_TYPE_AUDIO_CONTROL -> Protocol.SIZE_AUDIO_CONTROL_PACKET
            Protocol.PACKET_TYPE_AUDIO_FRAME -> Protocol.SIZE_AUDIO_FRAME_HEADER
            Protocol.PACKET_TYPE_AUDIO_CLOCK -> Protocol.SIZE_AUDIO_CLOCK_PACKET
            Protocol.PACKET_TYPE_CAPABILITY -> Protocol.SIZE_CAPABILITY_PACKET
            Protocol.PACKET_TYPE_SYSTEM_STATE -> Protocol.SIZE_SYSTEM_STATE_PACKET
            Protocol.PACKET_TYPE_MIRROR_CTRL -> Protocol.SIZE_MIRROR_CTRL_PACKET
            Protocol.PACKET_TYPE_MIRROR_FRAME -> Protocol.SIZE_MIRROR_FRAME_HEADER
            Protocol.PACKET_TYPE_POWER_CTRL -> Protocol.SIZE_POWER_CTRL_PACKET
            Protocol.PACKET_TYPE_CONNECTED_ROSTER -> Protocol.SIZE_CONNECTED_ROSTER_PACKET
            Protocol.PACKET_TYPE_AUTHORITY_GAME -> Protocol.SIZE_AUTHORITY_GAME_PACKET
            Protocol.PACKET_TYPE_AUDIO_PROCESS -> Protocol.SIZE_AUDIO_PROCESS_PACKET
            else -> 0
        }
    }
}
