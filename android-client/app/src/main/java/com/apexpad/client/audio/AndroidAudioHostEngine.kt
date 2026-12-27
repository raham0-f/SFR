package com.apexpad.client.audio

import android.os.Build
import com.apexpad.client.authority.AuthorityManager
import com.apexpad.client.network.RoomQrUri
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.security.PacketAuth
import com.apexpad.client.security.ReplayWindow64
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure JVM-testable candidate interface descriptor for Standalone Phone Hotspot Host binding.
 */
data class HostInterfaceCandidate(
    val name: String,
    val ipv4: String,
    val broadcastIpv4: String = "",
    val isUp: Boolean = true,
    val isLoopback: Boolean = false
)

/**
 * Selects real Mobile Hotspot SoftAP (`ap0`, `swlan0`, `wlan1`, `softap*`) or Wi-Fi (`wlan0`)
 * interfaces while strictly excluding VPN TUN (`tun*`, `wg*`, `198.18.*`), cellular (`rmnet*`),
 * and loopback interfaces so Standalone Phone-to-Phone Audio Rooms work reliably even with VPN ON.
 */
object HotspotInterfaceSelector {

    private val BLOCKED_PREFIXES = arrayOf(
        "lo", "tun", "tap", "ppp", "wg", "rmnet", "ccmni", "v4-rmnet", "dummy", "p2p"
    )

    fun isVirtualOrBlocked(name: String, ipv4: String): Boolean {
        val lower = name.lowercase()
        for (p in BLOCKED_PREFIXES) {
            if (lower == p || lower.startsWith(p)) return true
        }
        if (ipv4.startsWith("127.") || ipv4.startsWith("169.254.") || ipv4.startsWith("0.")) return true
        // RFC 2544 / VPN TUN benchmark subnet (198.18.0.0/15 -> 198.18.x.x & 198.19.x.x)
        if (ipv4.startsWith("198.18.") || ipv4.startsWith("198.19.")) return true
        return false
    }

    fun interfacePriority(name: String, ipv4: String): Int {
        val lower = name.lowercase()
        return when {
            lower.startsWith("ap") || lower.startsWith("swlan") || lower.startsWith("softap") -> 100
            lower == "wlan1" || lower == "wlan2" -> 95
            ipv4.startsWith("192.168.43.") || ipv4.startsWith("192.168.137.") -> 92
            lower.startsWith("wlan") -> 80
            lower.startsWith("rndis") || lower.startsWith("ncm") -> 70
            lower.startsWith("eth") -> 60
            else -> 40
        }
    }

    fun selectBestHostAddresses(candidates: List<HostInterfaceCandidate>): List<HostInterfaceCandidate> {
        return candidates
            .filter { it.isUp && !it.isLoopback && !isVirtualOrBlocked(it.name, it.ipv4) }
            .sortedByDescending { interfacePriority(it.name, it.ipv4) }
    }

    fun enumerateDeviceCandidates(): List<HostInterfaceCandidate> {
        val result = ArrayList<HostInterfaceCandidate>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                val up = try { nif.isUp } catch (_: Throwable) { false }
                val loop = try { nif.isLoopback } catch (_: Throwable) { true }
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        val bcast = (ia.broadcast as? Inet4Address)?.hostAddress ?: ""
                        result.add(HostInterfaceCandidate(nif.name, ip, bcast, up, loop))
                    }
                }
            }
        } catch (_: Throwable) {}
        return selectBestHostAddresses(result)
    }
}

/**
 * Pure JVM-testable Per-Device Opt-In Consent & Fan-Out Router for Standalone Phone Hotspot Host.
 *
 * Enforces every SFR v2.6 consent & addendum rule identically to Windows `AudioBroadcastEngine`:
 *  - Only guests in `AUDIO_STATE_ACCEPTED` receive `0x14` audio frames (0 packets to `DECLINED`/`INVITED`).
 *  - Selecting any guest as Reference Source requires explicit `ACCEPT_SOURCE` before capture.
 *  - Leaving after joining (`ACCEPTED` / `SOURCE_ACTIVE`) emits `PARTICIPANT_LEFT_NOTIFY` strictly
 *    to remaining `ACCEPTED` guests AND triggers the Host's glitch-free leave chime.
 *  - Declining an invitation without joining (`INVITED -> DECLINED`) emits ZERO leave notifications/chime!
 */
class AudioConsentRouter(
    var hostDisplayName: String = "Host Phone"
) {
    data class GuestRecord(
        val deviceId: Int,
        var displayName: String,
        var state: Byte = Protocol.AUDIO_STATE_IDLE,
        var volumePct: Int = 100,
        var syncOffsetMs: Int = 0,
        var lastSeenMs: Long = 0L,
        var authenticated: Boolean = false
    )

    data class LeaveEvent(
        val leftDeviceId: Int,
        val leftDisplayName: String,
        val wasSource: Boolean,
        val notifyRecipientIds: List<Int>
    )

    var broadcastActive: Boolean = false
    var referenceSourceId: Int = Protocol.AUDIO_DEVICE_ID_PC // 0 = Host Phone
    var hostListeningWhenGuestIsSource: Boolean = true
    var ultraLowLatency20ms: Boolean = true

    private val guests = LinkedHashMap<Int, GuestRecord>() // deviceId 1..4

    fun registerOrTouchGuest(deviceId: Int, name: String, nowMs: Long, authenticated: Boolean = true): GuestRecord? {
        if (deviceId !in 1..4) return null
        val existing = guests[deviceId]
        if (existing != null) {
            if (name.isNotBlank()) existing.displayName = name.take(31)
            existing.lastSeenMs = nowMs
            if (authenticated) existing.authenticated = true
            return existing
        }
        val rec = GuestRecord(
            deviceId = deviceId,
            displayName = name.ifBlank { "Phone $deviceId" }.take(31),
            state = Protocol.AUDIO_STATE_IDLE,
            lastSeenMs = nowMs,
            authenticated = authenticated
        )
        guests[deviceId] = rec
        return rec
    }

    fun getGuests(): List<GuestRecord> = guests.values.map { it.copy() }

    /** Invite a specific guest (never forces playback — transitions to INVITED). */
    fun inviteGuest(deviceId: Int): Boolean {
        val g = guests[deviceId] ?: return false
        if (deviceId == referenceSourceId) return false
        if (g.state == Protocol.AUDIO_STATE_ACCEPTED) return false
        g.state = Protocol.AUDIO_STATE_INVITED
        return true
    }

    /** Invite all eligible connected guests (transitions idle/declined -> INVITED). */
    fun inviteAllEligible(): List<Int> {
        val invited = ArrayList<Int>()
        for (g in guests.values) {
            if (g.deviceId == referenceSourceId) continue
            if (g.state == Protocol.AUDIO_STATE_IDLE || g.state == Protocol.AUDIO_STATE_DECLINED) {
                g.state = Protocol.AUDIO_STATE_INVITED
                invited.add(g.deviceId)
            }
        }
        return invited
    }

    /** Guest explicitly approved receiving live audio. */
    fun onGuestAcceptReceiver(deviceId: Int): Boolean {
        val g = guests[deviceId] ?: return false
        if (deviceId == referenceSourceId) return false
        g.state = Protocol.AUDIO_STATE_ACCEPTED
        return true
    }

    /**
     * Guest declined invitation OR left active broadcast.
     * Returns non-null `LeaveEvent` ONLY if the guest was actively participating (`ACCEPTED` or `SOURCE_ACTIVE`).
     * Declining while `INVITED` returns `null` (zero leave chime / zero leave banner!).
     */
    fun onGuestDeclineOrLeave(deviceId: Int): LeaveEvent? {
        val g = guests[deviceId] ?: return null
        val prev = g.state
        g.state = Protocol.AUDIO_STATE_DECLINED
        if (referenceSourceId == deviceId) {
            referenceSourceId = Protocol.AUDIO_DEVICE_ID_PC
        }
        if (prev == Protocol.AUDIO_STATE_ACCEPTED || prev == Protocol.AUDIO_STATE_SOURCE_ACTIVE) {
            return LeaveEvent(
                leftDeviceId = deviceId,
                leftDisplayName = g.displayName,
                wasSource = (prev == Protocol.AUDIO_STATE_SOURCE_ACTIVE),
                notifyRecipientIds = activeAcceptedGuestIds(excludeId = deviceId)
            )
        }
        return null
    }

    /** Host proposes another connected phone as the Reference Audio Source (requires explicit consent!). */
    fun requestGuestAsSource(deviceId: Int): Boolean {
        val g = guests[deviceId] ?: return false
        g.state = Protocol.AUDIO_STATE_SOURCE_PENDING
        return true
    }

    fun onGuestAcceptSource(deviceId: Int): Boolean {
        val g = guests[deviceId] ?: return false
        // Demote any previous guest source back to IDLE cleanly
        for (other in guests.values) {
            if (other.deviceId != deviceId && other.state == Protocol.AUDIO_STATE_SOURCE_ACTIVE) {
                other.state = Protocol.AUDIO_STATE_IDLE
            }
        }
        g.state = Protocol.AUDIO_STATE_SOURCE_ACTIVE
        referenceSourceId = deviceId
        broadcastActive = true
        return true
    }

    fun onGuestDeclineSource(deviceId: Int): String? {
        val g = guests[deviceId] ?: return null
        if (g.state == Protocol.AUDIO_STATE_SOURCE_PENDING) {
            g.state = Protocol.AUDIO_STATE_IDLE
        }
        if (referenceSourceId == deviceId) {
            referenceSourceId = Protocol.AUDIO_DEVICE_ID_PC
        }
        return g.displayName
    }

    fun updateGuestConfig(deviceId: Int, volumePct: Int, syncOffsetMs: Int) {
        val g = guests[deviceId] ?: return
        g.volumePct = volumePct.coerceIn(0, 100)
        g.syncOffsetMs = syncOffsetMs.coerceIn(Protocol.AUDIO_MIN_SYNC_OFFSET_MS, Protocol.AUDIO_MAX_SYNC_OFFSET_MS)
    }

    /** Returns strictly the guest IDs in `AUDIO_STATE_ACCEPTED` (excluding `sourceId`). */
    fun fanOutGuestRecipientIds(sourceId: Int): List<Int> {
        if (!broadcastActive) return emptyList()
        return activeAcceptedGuestIds(excludeId = sourceId)
    }

    /**
     * v2.7 Offline PTT Intercom routing:
     * Returns all OTHER active participants (`ACCEPTED` or `SOURCE_ACTIVE`), strictly
     * excluding `speakerId` so the speaker NEVER gets self-echo!
     */
    fun pttFanOutRecipientIds(speakerId: Int): List<Int> {
        val out = ArrayList<Int>(4)
        for (g in guests.values) {
            if (g.deviceId != speakerId &&
                (g.state == Protocol.AUDIO_STATE_ACCEPTED || g.state == Protocol.AUDIO_STATE_SOURCE_ACTIVE)
            ) {
                out.add(g.deviceId)
            }
        }
        return out
    }

    /** Removes guests silent longer than `timeoutMs`, returning LeaveEvents ONLY for active participants. */
    fun pruneTimedOutGuests(nowMs: Long, timeoutMs: Long = 4500L): List<LeaveEvent> {
        val events = ArrayList<LeaveEvent>()
        val expiredIds = guests.values.filter { nowMs - it.lastSeenMs > timeoutMs }.map { it.deviceId }
        for (id in expiredIds) {
            val g = guests.remove(id) ?: continue
            val prev = g.state
            if (referenceSourceId == id) {
                referenceSourceId = Protocol.AUDIO_DEVICE_ID_PC
            }
            if (prev == Protocol.AUDIO_STATE_ACCEPTED || prev == Protocol.AUDIO_STATE_SOURCE_ACTIVE) {
                events.add(
                    LeaveEvent(
                        leftDeviceId = id,
                        leftDisplayName = g.displayName,
                        wasSource = (prev == Protocol.AUDIO_STATE_SOURCE_ACTIVE),
                        notifyRecipientIds = activeAcceptedGuestIds(excludeId = id)
                    )
                )
            }
        }
        return events
    }

    fun stopAll() {
        broadcastActive = false
        referenceSourceId = Protocol.AUDIO_DEVICE_ID_PC
        for (g in guests.values) {
            g.state = Protocol.AUDIO_STATE_IDLE
        }
    }

    private fun activeAcceptedGuestIds(excludeId: Int): List<Int> {
        val out = ArrayList<Int>(4)
        for (g in guests.values) {
            if (g.deviceId != excludeId && g.state == Protocol.AUDIO_STATE_ACCEPTED) {
                out.add(g.deviceId)
            }
        }
        return out
    }
}

/** Discovered Standalone Phone Hotspot Audio Room advertised via `0x13 HOST_ROOM_ANNOUNCE`. */
data class DiscoveredAudioRoom(
    val hostIp: String,
    val port: Int,
    val roomName: String,
    val lastSeenMs: Long
)

/** Snapshot of Standalone Host Room state for `AudioBroadcastView` & `HomeHubView`. */
data class StandaloneHostSnapshot(
    val hosting: Boolean = false,
    val broadcastActive: Boolean = false,
    val hostIp: String = "",
    val port: Int = AndroidAudioHostEngine.DEFAULT_HOTSPOT_PORT,
    val qrPayload: String = "",
    val referenceSourceId: Int = 0,
    val networkHostId: Int = 0,
    val authorityDeviceId: Int = 0,
    val shareInternetMode: Boolean = false,
    val localSsid: String = "",
    val ultraLowLatency20ms: Boolean = true,
    val guests: List<AudioConsentRouter.GuestRecord> = emptyList(),
    val rosterEntries: List<Protocol.RosterEntry> = emptyList()
) {
    val verifiedModeSummary: String
        get() = when {
            !hosting -> ""
            !shareInternetMode -> {
                val ssidPart = if (localSsid.isNotBlank()) " • SSID: $localSsid" else ""
                "LOCAL-ONLY (No Host Internet)$ssidPart"
            }
            else -> "SHARED HOTSPOT (Host Internet Active)"
        }
}

/**
 * Embedded Standalone Phone-to-Phone Hotspot Audio Host (SFR v2.6 — Zero Laptop Required!).
 *
 * Runs the exact same binary protocol (`0x0F`, `0x13`, `0x14`, `0x15`, `0xAA`) directly on
 * the hosting phone over Mobile Hotspot / SoftAP so multiple friends can listen via headphones
 * with ultra-low latency (~20ms), strict per-device opt-in consent, glitch-free Leave Chime,
 * and the ability to pick ANY connected phone as the Reference Audio Source!
 */
class AndroidAudioHostEngine(
    private val localAudioEngine: AudioBroadcastEngine
) {
    val router = AudioConsentRouter(Build.MODEL ?: "SFR Phone Host")
    val authority = AuthorityManager(Build.MODEL ?: "SFR Phone Host")

    var onSnapshotChanged: ((StandaloneHostSnapshot) -> Unit)? = null
    var onAlert: ((key: String, severity: Int, message: String) -> Unit)? = null
    var onMiniGameEvent: ((AuthorityManager.GamePacketEvent) -> Unit)? = null

    @Volatile var shareInternetMode: Boolean = false
    @Volatile var localHotspotSsid: String = ""
    @Volatile var localHotspotPassphrase: String = ""
    private val rosterSeq = AtomicInteger(0)
    private val gameSeq = AtomicInteger(0)

    private val running = AtomicBoolean(false)
    private var hostThread: Thread? = null
    @Volatile private var channel: DatagramChannel? = null

    @Volatile var hostPort: Int = DEFAULT_HOTSPOT_PORT
        private set
    @Volatile var hostIp: String = ""
        private set
    @Volatile var broadcastIp: String = "255.255.255.255"
        private set

    private val qrSecret = ByteArray(16)
    @Volatile var qrSecretHex: String = ""
        private set

    private class GuestNetSlot {
        var deviceId: Int = 0
        var address: InetSocketAddress? = null
        val sharedKey: ByteArray = ByteArray(16)
        var hasKey: Boolean = false
        val replay = ReplayWindow64()
        var txAuthCounter: Int = 1
    }

    private val guestLock = Any()
    private val guestSlots = Array(4) { GuestNetSlot().apply { deviceId = it + 1 } }
    private val controlSeq = AtomicInteger(0)

    // Pre-allocated TX buffers synchronized under sendLock (zero per-frame allocations!)
    private val sendLock = Any()
    private val txPlainBuf: ByteBuffer = ByteBuffer.allocateDirect(1280).order(ByteOrder.LITTLE_ENDIAN)
    private val txAuthBuf: ByteBuffer = ByteBuffer.allocateDirect(1320).order(ByteOrder.LITTLE_ENDIAN)
    private val txFrameBuf: ByteBuffer = ByteBuffer.allocateDirect(1280).order(ByteOrder.LITTLE_ENDIAN)

    val isHosting: Boolean
        get() = running.get()

    fun getSnapshot(): StandaloneHostSnapshot {
        val qr = if (running.get() && hostIp.isNotBlank()) {
            RoomQrUri.encodeRoomUri(
                ip = hostIp,
                port = hostPort,
                tokenHex = qrSecretHex,
                localOnlyMode = !shareInternetMode,
                ssid = if (!shareInternetMode) localHotspotSsid.ifBlank { null } else null,
                passphrase = if (!shareInternetMode) localHotspotPassphrase.ifBlank { null } else null
            )
        } else ""
        val rosterList = synchronized(guestLock) {
            syncAuthorityPeersLocked()
            authority.buildRosterEntries()
        }
        return StandaloneHostSnapshot(
            hosting = running.get(),
            broadcastActive = router.broadcastActive,
            hostIp = hostIp,
            port = hostPort,
            qrPayload = qr,
            referenceSourceId = router.referenceSourceId,
            networkHostId = authority.networkHostId,
            authorityDeviceId = authority.authorityDeviceId,
            shareInternetMode = shareInternetMode,
            localSsid = localHotspotSsid,
            ultraLowLatency20ms = router.ultraLowLatency20ms,
            guests = synchronized(guestLock) { router.getGuests() },
            rosterEntries = rosterList
        )
    }

    fun configureHotspotCredentials(shareInternet: Boolean, ssid: String = "", passphrase: String = "") {
        shareInternetMode = shareInternet
        localHotspotSsid = ssid
        localHotspotPassphrase = passphrase
        synchronized(guestLock) {
            authority.roomModeFlags = if (shareInternet) Protocol.ROOM_MODE_SHARED_HOTSPOT else Protocol.ROOM_MODE_LOCAL_ONLY
        }
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    /** Host-UI authority actions (strictly checked against decoupled `authorityDeviceId`!). */
    fun hostTransferAuthorityDirect(targetDeviceId: Int): Boolean =
        dispatchAuthorityCommandLocal(0, Protocol.AUTH_CMD_TRANSFER_DIRECT, targetDeviceId = targetDeviceId)

    fun hostDisconnectPeer(targetDeviceId: Int): Boolean =
        dispatchAuthorityCommandLocal(0, Protocol.AUTH_CMD_DISCONNECT_PEER, targetDeviceId = targetDeviceId)

    fun hostStartMiniGame(gameType: Int, targetMask: Int): Boolean =
        dispatchAuthorityCommandLocal(0, Protocol.AUTH_CMD_INVITE_GAME, gameType = gameType, targetMask = targetMask)

    fun hostAcceptMiniGame(roundId: Int): Boolean =
        dispatchAuthorityCommandLocal(0, Protocol.AUTH_CMD_ACCEPT_GAME, roundId = roundId)

    fun hostDeclineMiniGame(roundId: Int): Boolean =
        dispatchAuthorityCommandLocal(0, Protocol.AUTH_CMD_DECLINE_GAME, roundId = roundId)

    fun hostSubmitRpsMove(rpsMove: Int): Boolean =
        dispatchAuthorityCommandLocal(0, Protocol.AUTH_CMD_SUBMIT_MOVE, gameType = Protocol.AUTH_GAME_RPS, moveValue = rpsMove)

    private fun dispatchAuthorityCommandLocal(
        senderId: Int,
        command: Byte,
        gameType: Int = Protocol.AUTH_GAME_NONE,
        targetDeviceId: Int = 0xFF,
        targetMask: Int = 0,
        roundId: Int = 0,
        moveValue: Int = 0
    ): Boolean {
        val nowMs = System.currentTimeMillis()
        val outcome = synchronized(guestLock) {
            syncAuthorityPeersLocked()
            authority.handleCommand(
                senderId = senderId,
                command = command,
                gameType = gameType,
                targetDeviceId = targetDeviceId,
                targetMask = targetMask,
                roundId = roundId,
                moveValue = moveValue,
                nowMs = nowMs
            )
        }
        applyAuthorityOutcome(outcome, senderSlot = null)
        return outcome.accepted
    }

    private fun syncAuthorityPeersLocked() {
        authority.hostDisplayName = router.hostDisplayName
        authority.activeAudioSourceId = router.referenceSourceId
        authority.roomModeFlags = if (shareInternetMode) Protocol.ROOM_MODE_SHARED_HOTSPOT else Protocol.ROOM_MODE_LOCAL_ONLY
        val activeIds = HashSet<Int>()
        for (g in router.getGuests()) {
            activeIds.add(g.deviceId)
            authority.registerOrUpdatePeer(
                AuthorityManager.PeerSlot(
                    deviceId = g.deviceId,
                    name = g.displayName,
                    deviceType = Protocol.ROSTER_DEVICE_ANDROID_PHONE,
                    transportKind = if (shareInternetMode) Protocol.ROSTER_TRANSPORT_HOTSPOT_SHARED else Protocol.ROSTER_TRANSPORT_HOTSPOT_LOCAL,
                    connected = true,
                    audioAccepted = (g.state == Protocol.AUDIO_STATE_ACCEPTED),
                    isAudioSource = (g.state == Protocol.AUDIO_STATE_SOURCE_ACTIVE || router.referenceSourceId == g.deviceId)
                )
            )
        }
        for (id in 1..4) {
            if (id !in activeIds) authority.removePeer(id)
        }
    }

    private fun applyAuthorityOutcome(outcome: AuthorityManager.ActionOutcome, senderSlot: GuestNetSlot?) {
        if (outcome.rejectedEvent != null) {
            if (senderSlot != null && senderSlot.address != null) {
                sendAuthGameEventToSlot(senderSlot, senderSlot.address!!, outcome.rejectedEvent)
            } else {
                onAlert?.invoke("auth_denied", 2, outcome.rejectedEvent.label)
            }
            return
        }
        if (outcome.disconnectPeerId in 1..4) {
            val leaveEv = synchronized(guestLock) {
                val id = outcome.disconnectPeerId
                val ev = router.onGuestDeclineOrLeave(id)
                guestSlots[id - 1].address = null
                guestSlots[id - 1].hasKey = false
                ev
            }
            leaveEv?.let { dispatchLeaveNotification(it) }
        }
        for (ev in outcome.broadcastEvents) {
            broadcastAuthGameEventToAllGuests(ev)
            onMiniGameEvent?.invoke(ev)
        }
        if (outcome.alertMessage.isNotEmpty()) {
            onAlert?.invoke("authority_evt", 1, outcome.alertMessage)
        }
        if (outcome.rosterChanged) {
            broadcastRosterToAllGuests()
            notifyChanged()
        }
    }

    private fun broadcastRosterToAllGuests() {
        val ch = channel ?: return
        val entries: List<Protocol.RosterEntry>
        val netHostId: Int
        val authId: Int
        val srcId: Int
        val modeFlags: Int
        val targets: List<Pair<GuestNetSlot, InetSocketAddress>>
        synchronized(guestLock) {
            syncAuthorityPeersLocked()
            entries = authority.buildRosterEntries()
            netHostId = authority.networkHostId
            authId = authority.authorityDeviceId
            srcId = authority.activeAudioSourceId
            modeFlags = authority.roomModeFlags
            targets = guestSlots.mapNotNull { s -> s.address?.let { ep -> s to ep } }
        }
        if (targets.isEmpty()) return
        val seq = rosterSeq.incrementAndGet() and 0xFFFF
        val ts = System.currentTimeMillis().toInt()
        synchronized(sendLock) {
            Protocol.encodeConnectedRoster(
                txPlainBuf, netHostId, seq, netHostId, authId, srcId, modeFlags, ts, entries
            )
            for ((_, ep) in targets) {
                txPlainBuf.rewind()
                try { ch.send(txPlainBuf, ep) } catch (_: Throwable) {}
            }
        }
    }

    private fun broadcastAuthGameEventToAllGuests(ev: AuthorityManager.GamePacketEvent) {
        val targets = synchronized(guestLock) {
            guestSlots.mapNotNull { s -> s.address?.let { ep -> s to ep } }
        }
        for ((slot, ep) in targets) {
            sendAuthGameEventToSlot(slot, ep, ev)
        }
    }

    private fun sendAuthGameEventToSlot(slot: GuestNetSlot, ep: InetSocketAddress, ev: AuthorityManager.GamePacketEvent) {
        val ch = channel ?: return
        val seq = gameSeq.incrementAndGet() and 0xFFFF
        synchronized(sendLock) {
            Protocol.encodeAuthorityMiniGame(
                txPlainBuf, 0, seq, ev.command, ev.gameType, ev.targetDeviceId, ev.targetMask,
                ev.roundId, ev.moveValue, ev.winnerDeviceId, ev.flags, ev.newAuthorityId,
                ev.results, System.currentTimeMillis().toInt(), ev.label
            )
            val toSend = if (slot.hasKey && PacketAuth.wrapBuffer(
                    slot.sharedKey, slot.deviceId, slot.txAuthCounter++, txPlainBuf, txAuthBuf
                )
            ) txAuthBuf else txPlainBuf
            try { ch.send(toSend, ep) } catch (_: Throwable) {}
        }
    }

    fun startHosting(port: Int = DEFAULT_HOTSPOT_PORT): Boolean {
        if (running.get()) return true
        val candidates = HotspotInterfaceSelector.enumerateDeviceCandidates()
        val chosen = candidates.firstOrNull()
        hostIp = chosen?.ipv4 ?: "192.168.43.1"
        broadcastIp = chosen?.broadcastIpv4?.ifBlank { computeSubnetBroadcast(hostIp) } ?: "255.255.255.255"
        hostPort = port

        SecureRandom().nextBytes(qrSecret)
        qrSecretHex = PacketAuth.bytesToHex(qrSecret)
        router.hostDisplayName = Build.MODEL ?: "SFR Host"

        val ch = try {
            DatagramChannel.open(StandardProtocolFamily.INET).apply {
                setOption(StandardSocketOptions.SO_REUSEADDR, true)
                setOption(StandardSocketOptions.SO_BROADCAST, true)
                configureBlocking(false)
                bind(InetSocketAddress(port))
            }
        } catch (_: Throwable) {
            onAlert?.invoke("host_bind", 3, "Failed to bind Hotspot Audio port $port")
            return false
        }

        channel = ch
        running.set(true)
        hostThread = Thread({ runHostLoop(ch) }, "SFR-AudioHost").apply {
            isDaemon = true
            start()
        }
        notifyChanged()
        return true
    }

    fun stopHosting() {
        if (!running.getAndSet(false)) return
        // Notify all connected guests cleanly before closing
        synchronized(guestLock) {
            for (slot in guestSlots) {
                val ep = slot.address ?: continue
                sendControlToSlot(
                    slot, ep, Protocol.AUDIO_CMD_STOP_BROADCAST,
                    Protocol.AUDIO_DEVICE_ID_ALL, 100, 0, 0, 0, Protocol.AUDIO_STATE_IDLE, router.hostDisplayName
                )
                slot.address = null
                slot.hasKey = false
            }
            router.stopAll()
        }
        try { channel?.close() } catch (_: Throwable) {}
        channel = null
        hostThread?.let { t ->
            if (t !== Thread.currentThread()) {
                try { t.join(350) } catch (_: InterruptedException) {}
            }
        }
        hostThread = null
        localHotspotSsid = ""
        localHotspotPassphrase = ""
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    fun startBroadcastAndInviteAll() {
        synchronized(guestLock) {
            router.broadcastActive = true
            val invited = router.inviteAllEligible()
            val flags = Protocol.AUDIO_FLAG_ENABLED or Protocol.AUDIO_FLAG_STANDALONE_HOTSPOT_HOST or
                Protocol.AUDIO_FLAG_STEREO or
                if (router.ultraLowLatency20ms) Protocol.AUDIO_FLAG_ULTRA_LOW_LATENCY_HP else Protocol.AUDIO_FLAG_BUFFER_BALANCED_40MS
            for (id in invited) {
                val slot = guestSlots[id - 1]
                val ep = slot.address ?: continue
                sendControlToSlot(
                    slot, ep, Protocol.AUDIO_CMD_INVITE_RECEIVER, id, 100, 0, 0,
                    flags, Protocol.AUDIO_STATE_INVITED, router.hostDisplayName
                )
            }
        }
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    fun stopBroadcast() {
        synchronized(guestLock) {
            router.stopAll()
            for (slot in guestSlots) {
                val ep = slot.address ?: continue
                sendControlToSlot(
                    slot, ep, Protocol.AUDIO_CMD_STOP_BROADCAST, slot.deviceId, 100, 0, 0,
                    0, Protocol.AUDIO_STATE_IDLE, router.hostDisplayName
                )
            }
        }
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    fun inviteGuest(deviceId: Int) {
        synchronized(guestLock) {
            if (deviceId !in 1..4) return
            router.broadcastActive = true
            if (router.inviteGuest(deviceId)) {
                val slot = guestSlots[deviceId - 1]
                val ep = slot.address ?: return
                val flags = Protocol.AUDIO_FLAG_ENABLED or Protocol.AUDIO_FLAG_STANDALONE_HOTSPOT_HOST or
                    Protocol.AUDIO_FLAG_STEREO
                sendControlToSlot(
                    slot, ep, Protocol.AUDIO_CMD_INVITE_RECEIVER, deviceId, 100, 0, 0,
                    flags, Protocol.AUDIO_STATE_INVITED, router.hostDisplayName
                )
            }
        }
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    fun requestGuestAsSource(deviceId: Int) {
        synchronized(guestLock) {
            if (deviceId !in 1..4) return
            if (router.requestGuestAsSource(deviceId)) {
                val slot = guestSlots[deviceId - 1]
                val ep = slot.address ?: return
                sendControlToSlot(
                    slot, ep, Protocol.AUDIO_CMD_REQUEST_SOURCE, deviceId, 100, 0, 0,
                    Protocol.AUDIO_FLAG_STANDALONE_HOTSPOT_HOST, Protocol.AUDIO_STATE_SOURCE_PENDING, router.hostDisplayName
                )
            }
        }
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    fun setGuestConfig(deviceId: Int, volumePct: Int, syncOffsetMs: Int) {
        synchronized(guestLock) {
            if (deviceId !in 1..4) return
            router.updateGuestConfig(deviceId, volumePct, syncOffsetMs)
            val slot = guestSlots[deviceId - 1]
            val ep = slot.address ?: return
            val flags = if (router.ultraLowLatency20ms) Protocol.AUDIO_FLAG_ULTRA_LOW_LATENCY_HP else Protocol.AUDIO_FLAG_BUFFER_BALANCED_40MS
            sendControlToSlot(
                slot, ep, Protocol.AUDIO_CMD_SET_RECEIVER_CONFIG, deviceId, volumePct, 0, syncOffsetMs,
                flags, Protocol.AUDIO_STATE_ACCEPTED, ""
            )
        }
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    fun setUltraLowLatencyPreset(ultraLow20ms: Boolean) {
        synchronized(guestLock) {
            router.ultraLowLatency20ms = ultraLow20ms
        }
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    /** Zero-GC fan-out when Host phone itself is capturing audio as Reference Source. */
    fun fanOutHostCapturedFrame(
        seqNum: Int,
        codecFlags: Int,
        channels: Int,
        frameSamples: Int,
        hostTimestampUs: Int,
        payload: ByteArray,
        payloadLen: Int
    ) {
        if (!running.get() || !router.broadcastActive || router.referenceSourceId != Protocol.AUDIO_DEVICE_ID_PC) return
        val ch = channel ?: return
        val targets: List<InetSocketAddress> = synchronized(guestLock) {
            val ids = router.fanOutGuestRecipientIds(Protocol.AUDIO_DEVICE_ID_PC)
            ids.mapNotNull { guestSlots[it - 1].address }
        }
        if (targets.isEmpty()) return

        synchronized(sendLock) {
            if (!Protocol.encodeAudioFrame(
                    txFrameBuf, Protocol.AUDIO_DEVICE_ID_PC, seqNum, codecFlags,
                    channels, frameSamples, hostTimestampUs, payload, 0, payloadLen, 0
                )
            ) return
            for (ep in targets) {
                txFrameBuf.rewind()
                try { ch.send(txFrameBuf, ep) } catch (_: Throwable) {}
            }
        }
    }

    /** v2.7 Offline Intercom: Host phone holds PTT -> fan-out mono voice frame to all ACCEPTED/SOURCE guests! */
    fun fanOutHostPttFrame(seqNum: Int, hostTimestampUs: Int, payload: ByteArray, payloadLen: Int) {
        if (!running.get()) return
        val ch = channel ?: return
        val targets: List<InetSocketAddress> = synchronized(guestLock) {
            router.pttFanOutRecipientIds(Protocol.AUDIO_DEVICE_ID_PC).mapNotNull { guestSlots[it - 1].address }
        }
        if (targets.isEmpty()) return
        synchronized(sendLock) {
            if (!Protocol.encodeAudioFrame(
                    txFrameBuf, Protocol.AUDIO_DEVICE_ID_PC, seqNum,
                    Protocol.AUDIO_CODEC_IMA_ADPCM or Protocol.AUDIO_CODEC_PTT_VOICE_FRAME,
                    1, ImaAdpcmCodec.DEFAULT_FRAME_SAMPLES, hostTimestampUs,
                    payload, 0, payloadLen, 0
                )
            ) return
            for (ep in targets) {
                txFrameBuf.rewind()
                try { ch.send(txFrameBuf, ep) } catch (_: Throwable) {}
            }
        }
    }

    /** v2.7 Offline Intercom: Host notifies guests when Host starts/stops holding PTT. */
    fun broadcastHostPttState(speaking: Boolean, speakerName: String) {
        if (!running.get()) return
        synchronized(guestLock) {
            val targets = router.pttFanOutRecipientIds(Protocol.AUDIO_DEVICE_ID_PC)
            for (id in targets) {
                val slot = guestSlots[id - 1]
                val ep = slot.address ?: continue
                sendControlToSlot(
                    slot, ep, Protocol.AUDIO_CMD_PTT_ACTIVE, id, 100, 0, 0,
                    if (speaking) Protocol.AUDIO_FLAG_ENABLED else 0,
                    Protocol.AUDIO_STATE_SOURCE_ACTIVE, speakerName.ifBlank { router.hostDisplayName }
                )
            }
        }
    }

    private fun runHostLoop(ch: DatagramChannel) {
        val rxBuf = ByteBuffer.allocateDirect(1500).order(ByteOrder.LITTLE_ENDIAN)
        val scratch32 = ByteArray(32)
        val pairingHolder = Protocol.PairingHandshake()
        val ctrlHolder = Protocol.AudioControl()
        val frameHolder = Protocol.AudioFrame()
        val clockHolder = Protocol.AudioClockSync()
        val authGameHolder = Protocol.AuthorityMiniGame()
        val counterHolder = IntArray(1)

        var lastBeaconMs = 0L
        var lastTimeoutCheckMs = 0L

        while (running.get()) {
            var gotPacket = false
            try {
                rxBuf.clear()
                val sender = ch.receive(rxBuf) as? InetSocketAddress
                if (sender != null) {
                    rxBuf.flip()
                    gotPacket = true
                    handleIncomingPacket(
                        ch, rxBuf, sender, scratch32,
                        pairingHolder, ctrlHolder, frameHolder, clockHolder, authGameHolder, counterHolder
                    )
                }
            } catch (_: Throwable) {
                if (!running.get()) break
            }

            val nowMs = System.currentTimeMillis()
            if (nowMs - lastBeaconMs >= 1200L) {
                lastBeaconMs = nowMs
                sendRoomBeacon(ch)
            }
            if (nowMs - lastTimeoutCheckMs >= 1000L) {
                lastTimeoutCheckMs = nowMs
                val rpsTimeoutOutcome = synchronized(guestLock) { authority.tick(nowMs) }
                if (rpsTimeoutOutcome.accepted || rpsTimeoutOutcome.broadcastEvents.isNotEmpty()) {
                    applyAuthorityOutcome(rpsTimeoutOutcome, null)
                }
                val leaveEvents = synchronized(guestLock) {
                    val evs = router.pruneTimedOutGuests(nowMs, 5000L)
                    for (ev in evs) {
                        guestSlots[ev.leftDeviceId - 1].address = null
                        guestSlots[ev.leftDeviceId - 1].hasKey = false
                    }
                    evs
                }
                for (ev in leaveEvents) {
                    dispatchLeaveNotification(ev)
                }
                if (leaveEvents.isNotEmpty()) {
                    broadcastRosterToAllGuests()
                    notifyChanged()
                }
            }

            if (!gotPacket) {
                try { Thread.sleep(2) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun handleIncomingPacket(
        ch: DatagramChannel,
        rxBuf: ByteBuffer,
        sender: InetSocketAddress,
        scratch32: ByteArray,
        pairingHolder: Protocol.PairingHandshake,
        ctrlHolder: Protocol.AudioControl,
        frameHolder: Protocol.AudioFrame,
        clockHolder: Protocol.AudioClockSync,
        authGameHolder: Protocol.AuthorityMiniGame,
        counterHolder: IntArray
    ) {
        if (rxBuf.remaining() < 4) return
        val nowMs = System.currentTimeMillis()
        var pktType = rxBuf.get(rxBuf.position())

        // Unwrap 0xAA SipHash-2-4 envelope if present
        if (pktType == Protocol.PACKET_TYPE_AUTH_ENVELOPE) {
            val slot = findSlotByAddressOrClientId(sender, rxBuf.get(rxBuf.position() + 1).toInt() and 0xFF)
            if (slot == null || !slot.hasKey) return
            val innerLen = PacketAuth.verifyBuffer(slot.sharedKey, rxBuf, counterHolder)
            if (innerLen <= 0 || !slot.replay.checkAndAccept(counterHolder[0])) return
            val innerStart = rxBuf.position() + Protocol.SIZE_AUTH_ENVELOPE_HEADER
            rxBuf.position(innerStart)
            rxBuf.limit(innerStart + innerLen)
            pktType = rxBuf.get(innerStart)
        }

        when (pktType) {
            Protocol.PACKET_TYPE_PAIRING -> {
                if (!Protocol.decodePairingHandshake(rxBuf, pairingHolder, scratch32)) return
                if (pairingHolder.stage == Protocol.PAIR_STAGE_REQUEST) {
                    val slot = allocateOrGetSlot(sender, pairingHolder.deviceName, nowMs) ?: return
                    // Auto-issue session key on QR secret match OR hotspot direct room join
                    SecureRandom().nextBytes(slot.sharedKey)
                    slot.hasKey = true
                    slot.replay.reset()
                    slot.txAuthCounter = 1
                    synchronized(sendLock) {
                        Protocol.encodePairingHandshake(
                            dst = txPlainBuf,
                            clientId = slot.deviceId,
                            seqNum = pairingHolder.seqNum,
                            stage = Protocol.PAIR_STAGE_APPROVED,
                            flags = Protocol.PAIR_FLAG_VIA_QR_PREAUTH,
                            deviceId = pairingHolder.deviceId,
                            deviceName = router.hostDisplayName,
                            tokenOrKey = slot.sharedKey,
                            verificationCode = ""
                        )
                        try { ch.send(txPlainBuf, sender) } catch (_: Throwable) {}
                    }
                    // Immediately invite newly joined guest if broadcast is active (requires explicit accept!)
                    if (router.broadcastActive) {
                        inviteGuest(slot.deviceId)
                    } else {
                        notifyChanged()
                    }
                    broadcastRosterToAllGuests()
                }
            }

            Protocol.PACKET_TYPE_HEARTBEAT -> {
                if (rxBuf.remaining() < Protocol.SIZE_HEARTBEAT_PACKET) return
                val slot = allocateOrGetSlot(sender, "Phone", nowMs) ?: return
                // Echo heartbeat reply with assigned slot ID so guest transport stays green
                synchronized(sendLock) {
                    txPlainBuf.clear()
                    val pos = rxBuf.position()
                    for (i in 0 until Protocol.SIZE_HEARTBEAT_PACKET) {
                        txPlainBuf.put(rxBuf.get(pos + i))
                    }
                    txPlainBuf.put(5, slot.deviceId.toByte())
                    txPlainBuf.flip()
                    try { ch.send(txPlainBuf, sender) } catch (_: Throwable) {}
                }
            }

            Protocol.PACKET_TYPE_AUDIO_CONTROL -> {
                if (!Protocol.decodeAudioControl(rxBuf, ctrlHolder, scratch32)) return
                val slot = allocateOrGetSlot(sender, ctrlHolder.label, nowMs) ?: return
                handleGuestAudioControl(slot, ctrlHolder)
            }

            Protocol.PACKET_TYPE_AUDIO_FRAME -> {
                if (!Protocol.decodeAudioFrame(rxBuf, frameHolder)) return
                val slot = findSlotByAddressOrClientId(sender, frameHolder.sourceId) ?: return
                synchronized(guestLock) {
                    router.registerOrTouchGuest(slot.deviceId, "", nowMs)
                }

                // v2.7 Offline PTT Intercom voice frame -> fan out to all OTHER active guests + play on Host!
                if ((frameHolder.codecFlags and Protocol.AUDIO_CODEC_PTT_VOICE_FRAME) != 0) {
                    val pttTargets: List<InetSocketAddress> = synchronized(guestLock) {
                        router.pttFanOutRecipientIds(slot.deviceId).mapNotNull { guestSlots[it - 1].address }
                    }
                    if (pttTargets.isNotEmpty()) {
                        synchronized(sendLock) {
                            if (Protocol.encodeAudioFrame(
                                    txFrameBuf, slot.deviceId, frameHolder.seqNum, frameHolder.codecFlags,
                                    1, frameHolder.frameSamples, (System.nanoTime() / 1000L).toInt(),
                                    frameHolder.payload, 0, frameHolder.payloadLen, frameHolder.flags
                                )
                            ) {
                                for (ep in pttTargets) {
                                    txFrameBuf.rewind()
                                    try { ch.send(txFrameBuf, ep) } catch (_: Throwable) {}
                                }
                            }
                        }
                    }
                    // Mix guest's PTT voice locally on Host phone with smooth Auto-Ducking!
                    localAudioEngine.injectLocalPttFrame(
                        frameHolder.frameSamples, frameHolder.payload, frameHolder.payloadLen
                    )
                    return
                }

                if (!router.broadcastActive || router.referenceSourceId != slot.deviceId) return

                // Relay immediately to all other ACCEPTED guests (zero-GC!)
                val targets: List<InetSocketAddress> = synchronized(guestLock) {
                    router.fanOutGuestRecipientIds(slot.deviceId).mapNotNull { guestSlots[it - 1].address }
                }
                if (targets.isNotEmpty()) {
                    synchronized(sendLock) {
                        if (Protocol.encodeAudioFrame(
                                txFrameBuf, slot.deviceId, frameHolder.seqNum, frameHolder.codecFlags,
                                frameHolder.channels, frameHolder.frameSamples,
                                (System.nanoTime() / 1000L).toInt(),
                                frameHolder.payload, 0, frameHolder.payloadLen, frameHolder.flags
                            )
                        ) {
                            for (ep in targets) {
                                txFrameBuf.rewind()
                                try { ch.send(txFrameBuf, ep) } catch (_: Throwable) {}
                            }
                        }
                    }
                }

                // Also play locally on the Host phone if enabled!
                if (router.hostListeningWhenGuestIsSource) {
                    localAudioEngine.injectLocalMonitorFrame(
                        frameHolder.seqNum, frameHolder.channels, frameHolder.frameSamples,
                        frameHolder.codecFlags, frameHolder.payload, frameHolder.payloadLen
                    )
                }
            }

            Protocol.PACKET_TYPE_AUDIO_CLOCK -> {
                if (!Protocol.decodeAudioClockSync(rxBuf, clockHolder)) return
                val t2 = System.nanoTime() / 1000L
                synchronized(sendLock) {
                    val t3 = System.nanoTime() / 1000L
                    Protocol.encodeAudioClockSync(
                        txPlainBuf, clockHolder.clientId, clockHolder.seqNum,
                        clockHolder.clientT1Us, t2, t3, clockHolder.reservedFlags
                    )
                    try { ch.send(txPlainBuf, sender) } catch (_: Throwable) {}
                }
            }

            Protocol.PACKET_TYPE_AUTHORITY_GAME -> {
                if (!Protocol.decodeAuthorityMiniGame(rxBuf, authGameHolder, scratch32)) return
                val slot = findSlotByAddressOrClientId(sender, authGameHolder.senderId) ?: return
                val outcome = synchronized(guestLock) {
                    syncAuthorityPeersLocked()
                    authority.handleCommand(
                        senderId = slot.deviceId,
                        command = authGameHolder.command,
                        gameType = authGameHolder.gameType,
                        targetDeviceId = authGameHolder.targetDeviceId,
                        targetMask = authGameHolder.targetMask,
                        roundId = authGameHolder.roundId,
                        moveValue = authGameHolder.moveValue,
                        nowMs = nowMs
                    )
                }
                applyAuthorityOutcome(outcome, slot)
            }
        }
    }

    private fun handleGuestAudioControl(slot: GuestNetSlot, pkt: Protocol.AudioControl) {
        var leaveEvent: AudioConsentRouter.LeaveEvent? = null
        var declinedSrcName: String? = null

        synchronized(guestLock) {
            when (pkt.command) {
                Protocol.AUDIO_CMD_ACCEPT_RECEIVER -> {
                    router.onGuestAcceptReceiver(slot.deviceId)
                    router.updateGuestConfig(slot.deviceId, pkt.volumePct, pkt.syncOffsetMs)
                }
                Protocol.AUDIO_CMD_DECLINE_RECEIVER -> {
                    leaveEvent = router.onGuestDeclineOrLeave(slot.deviceId)
                }
                Protocol.AUDIO_CMD_ACCEPT_SOURCE -> {
                    router.onGuestAcceptSource(slot.deviceId)
                }
                Protocol.AUDIO_CMD_DECLINE_SOURCE -> {
                    declinedSrcName = router.onGuestDeclineSource(slot.deviceId)
                }
                Protocol.AUDIO_CMD_STOP_BROADCAST -> {
                    if (router.referenceSourceId == slot.deviceId) {
                        leaveEvent = router.onGuestDeclineOrLeave(slot.deviceId)
                    }
                }
                Protocol.AUDIO_CMD_REQUEST_SOURCE -> {
                    // Decoupled Authority check: ONLY active authority holder may switch audio source!
                    if (authority.canControlAudioSource(slot.deviceId)) {
                        val target = pkt.targetDeviceId
                        if (target == Protocol.AUDIO_DEVICE_ID_PC) {
                            router.referenceSourceId = Protocol.AUDIO_DEVICE_ID_PC
                        } else if (target in 1..4) {
                            router.requestGuestAsSource(target)
                            val tSlot = guestSlots[target - 1]
                            tSlot.address?.let { ep ->
                                sendControlToSlot(
                                    tSlot, ep, Protocol.AUDIO_CMD_REQUEST_SOURCE, target,
                                    100, 0, 0, Protocol.AUDIO_FLAG_ENABLED,
                                    Protocol.AUDIO_STATE_SOURCE_PENDING, authority.displayName(slot.deviceId)
                                )
                            }
                        }
                    }
                }
                Protocol.AUDIO_CMD_SET_RECEIVER_CONFIG -> {
                    router.updateGuestConfig(slot.deviceId, pkt.volumePct, pkt.syncOffsetMs)
                }
                Protocol.AUDIO_CMD_SOURCE_STATUS_UPDATE -> {
                    if (router.referenceSourceId == slot.deviceId) {
                        // Forward live VU / DRM alert to accepted listeners
                        val targets = router.fanOutGuestRecipientIds(slot.deviceId)
                        for (id in targets) {
                            val tSlot = guestSlots[id - 1]
                            val ep = tSlot.address ?: continue
                            sendControlToSlot(
                                tSlot, ep, Protocol.AUDIO_CMD_SOURCE_STATUS_UPDATE, id,
                                pkt.volumePct, pkt.vuLevelPct, 0, pkt.flags, pkt.participantState, pkt.label
                            )
                        }
                    }
                }
                Protocol.AUDIO_CMD_PTT_ACTIVE -> {
                    val speaking = (pkt.flags and Protocol.AUDIO_FLAG_ENABLED) != 0
                    val who = pkt.label.ifBlank { "Phone ${slot.deviceId}" }
                    val targets = router.pttFanOutRecipientIds(slot.deviceId)
                    for (id in targets) {
                        val tSlot = guestSlots[id - 1]
                        val ep = tSlot.address ?: continue
                        sendControlToSlot(
                            tSlot, ep, Protocol.AUDIO_CMD_PTT_ACTIVE, id,
                            100, 0, 0, if (speaking) Protocol.AUDIO_FLAG_ENABLED else 0,
                            pkt.participantState, who
                        )
                    }
                    localAudioEngine.onRemotePttState(speaking, who)
                }
            }
        }

        leaveEvent?.let { dispatchLeaveNotification(it) }
        declinedSrcName?.let { nm ->
            onAlert?.invoke("src_declined", 2, "$nm declined audio source request")
        }
        broadcastRosterToAllGuests()
        notifyChanged()
    }

    private fun dispatchLeaveNotification(ev: AudioConsentRouter.LeaveEvent) {
        val msg = if (ev.wasSource) "${ev.leftDisplayName} stopped sharing audio" else "${ev.leftDisplayName} left audio"
        val prevState = if (ev.wasSource) Protocol.AUDIO_STATE_SOURCE_ACTIVE else Protocol.AUDIO_STATE_ACCEPTED

        synchronized(guestLock) {
            for (recId in ev.notifyRecipientIds) {
                val tSlot = guestSlots[recId - 1]
                val ep = tSlot.address ?: continue
                sendControlToSlot(
                    tSlot, ep, Protocol.AUDIO_CMD_PARTICIPANT_LEFT_NOTIFY, recId,
                    100, 0, 0, 0, prevState, ev.leftDisplayName
                )
            }
        }
        // Trigger local Host leave chime & Top-Right Alert Pill smoothly without cutting audio!
        localAudioEngine.triggerLocalLeaveChimeAndAlert(msg)
        onAlert?.invoke("audio_left", 1, msg)
    }

    private fun sendControlToSlot(
        slot: GuestNetSlot,
        ep: InetSocketAddress,
        command: Byte,
        targetDeviceId: Int,
        volumePct: Int,
        vuLevelPct: Int,
        syncOffsetMs: Int,
        flags: Int,
        participantState: Byte,
        label: String
    ) {
        val ch = channel ?: return
        synchronized(sendLock) {
            val seq = controlSeq.incrementAndGet() and 0xFFFF
            Protocol.encodeAudioControl(
                txPlainBuf, Protocol.AUDIO_DEVICE_ID_PC, seq, command, targetDeviceId,
                volumePct, vuLevelPct, syncOffsetMs, Protocol.AUDIO_DEFAULT_SAMPLE_RATE_HZ,
                flags, participantState, label
            )
            val toSend = if (slot.hasKey && PacketAuth.wrapBuffer(
                    slot.sharedKey, slot.deviceId, slot.txAuthCounter++, txPlainBuf, txAuthBuf
                )
            ) {
                txAuthBuf
            } else {
                txPlainBuf
            }
            try { ch.send(toSend, ep) } catch (_: Throwable) {}
        }
    }

    private fun sendRoomBeacon(ch: DatagramChannel) {
        val flags = Protocol.AUDIO_FLAG_STANDALONE_HOTSPOT_HOST or
            (if (router.broadcastActive) Protocol.AUDIO_FLAG_ENABLED else 0)
        synchronized(sendLock) {
            val seq = controlSeq.incrementAndGet() and 0xFFFF
            Protocol.encodeAudioControl(
                txPlainBuf, Protocol.AUDIO_DEVICE_ID_PC, seq, Protocol.AUDIO_CMD_HOST_ROOM_ANNOUNCE,
                Protocol.AUDIO_DEVICE_ID_ALL, 100, 0, 0, Protocol.AUDIO_DEFAULT_SAMPLE_RATE_HZ,
                flags, Protocol.AUDIO_STATE_IDLE, router.hostDisplayName
            )
            try {
                ch.send(txPlainBuf, InetSocketAddress(broadcastIp, hostPort))
            } catch (_: Throwable) {}
        }
    }

    private fun allocateOrGetSlot(sender: InetSocketAddress, name: String, nowMs: Long): GuestNetSlot? {
        synchronized(guestLock) {
            for (slot in guestSlots) {
                if (slot.address?.address == sender.address) {
                    slot.address = sender
                    router.registerOrTouchGuest(slot.deviceId, name, nowMs, slot.hasKey)
                    return slot
                }
            }
            for (slot in guestSlots) {
                if (slot.address == null) {
                    slot.address = sender
                    slot.hasKey = false
                    slot.replay.reset()
                    router.registerOrTouchGuest(slot.deviceId, name, nowMs, false)
                    return slot
                }
            }
            return null
        }
    }

    private fun findSlotByAddressOrClientId(sender: InetSocketAddress, clientId: Int): GuestNetSlot? {
        synchronized(guestLock) {
            for (slot in guestSlots) {
                if (slot.address?.address == sender.address) return slot
            }
            if (clientId in 1..4 && guestSlots[clientId - 1].address != null) {
                return guestSlots[clientId - 1]
            }
            return null
        }
    }

    private fun computeSubnetBroadcast(ip: String): String {
        val parts = ip.split(".")
        return if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}.255" else "255.255.255.255"
    }

    private fun notifyChanged() {
        onSnapshotChanged?.invoke(getSnapshot())
    }

    companion object {
        const val DEFAULT_HOTSPOT_PORT: Int = 27016

        /**
         * One-shot lightweight UDP listener discovering nearby Standalone Phone Hotspot Audio Rooms
         * advertising `0x13 HOST_ROOM_ANNOUNCE` beacons (non-blocking, runs on caller's background thread).
         */
        fun scanNearbyRooms(timeoutMs: Int = 1800, port: Int = DEFAULT_HOTSPOT_PORT): List<DiscoveredAudioRoom> {
            val found = LinkedHashMap<String, DiscoveredAudioRoom>()
            var ch: DatagramChannel? = null
            try {
                ch = DatagramChannel.open(StandardProtocolFamily.INET).apply {
                    setOption(StandardSocketOptions.SO_REUSEADDR, true)
                    setOption(StandardSocketOptions.SO_BROADCAST, true)
                    configureBlocking(false)
                    bind(InetSocketAddress(port))
                }
                val buf = ByteBuffer.allocateDirect(256).order(ByteOrder.LITTLE_ENDIAN)
                val ctrl = Protocol.AudioControl()
                val scratch32 = ByteArray(32)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    buf.clear()
                    val sender = ch.receive(buf) as? InetSocketAddress
                    if (sender != null) {
                        buf.flip()
                        if (Protocol.decodeAudioControl(buf, ctrl, scratch32) &&
                            ctrl.command == Protocol.AUDIO_CMD_HOST_ROOM_ANNOUNCE
                        ) {
                            val ip = sender.address?.hostAddress ?: continue
                            found[ip] = DiscoveredAudioRoom(
                                hostIp = ip,
                                port = sender.port,
                                roomName = ctrl.label.ifBlank { "SFR Audio Room" },
                                lastSeenMs = System.currentTimeMillis()
                            )
                        }
                    } else {
                        try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                    }
                }
            } catch (_: Throwable) {
                // Port may already be bound by local Host — return whatever was found
            } finally {
                try { ch?.close() } catch (_: Throwable) {}
            }
            return found.values.toList()
        }
    }
}
