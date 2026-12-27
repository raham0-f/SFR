package com.apexpad.client.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.apexpad.client.MainActivity
import com.apexpad.client.R
import com.apexpad.client.audio.AndroidAudioHostEngine
import com.apexpad.client.audio.AudioBroadcastEngine
import com.apexpad.client.audio.StandaloneHostSnapshot
import com.apexpad.client.bluetooth.BluetoothHidEngine
import com.apexpad.client.clipboard.ClipboardSyncManager
import com.apexpad.client.diag.DiagLog
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.security.DeviceIdentityStore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide connection runtime shared between MainActivity and ApexPadConnectionService.
 *
 * Responsibilities:
 *  - Keeps UdpTransportEngine alive when MainActivity minimizes (Part 1.1).
 *  - Samples Android phone battery & charging state safely every 15s (never in hot loops) for v2 Heartbeat.
 *  - Manages PhysicalNetworkMonitor (explicit `NET_CAPABILITY_NOT_VPN` binding & live VPN recovery).
 *  - Executes multi-path Auto-Reconnect on launch & VPN toggles:
 *      ADB 127.0.0.1 -> USB Tethering RNDIS -> Last Known Wi-Fi PC -> Physical-bound LAN Discovery.
 */
object ApexPadRuntime {

    enum class ConnectionPhase {
        OFFLINE,
        PROBING,
        RECONNECTING,
        CONNECTED,
        VPN_BLOCKED
    }

    const val PREFS_NAME = "apexpad_prefs"
    const val KEY_LAST_HOST = "last_host"
    const val KEY_LAST_WIFI_HOST = "last_wifi_host"
    const val KEY_LAST_PORT = "last_port"
    const val KEY_LAST_TCP = "last_tcp"
    const val KEY_LAST_PC_NAME = "last_pc_name"
    const val KEY_LAST_PC_MAC = "last_pc_mac"

    /** Thread-safe UI snapshot of Windows live SystemStatePacket (`0x17`). */
    data class LiveSystemStateSnapshot(
        val valid: Boolean = false,
        val micMuted: Boolean = false,
        val micAvailable: Boolean = false,
        val speakerMuted: Boolean = false,
        val speakerVolumePct: Int = 100,
        val mediaPlaying: Boolean = false,
        val mediaTitle: String = "",
        val powerPlanId: Int = Protocol.POWER_PLAN_UNKNOWN,
        val sleepTimerActive: Boolean = false,
        val sleepRemainingSec: Int = 0,
        val sleepWarning60s: Boolean = false,
        val shutdownMode: Boolean = false,
        val customStatus: String = ""
    )

    data class RosterSnapshot(
        val networkHostId: Int = 0,
        val authorityDeviceId: Int = 0,
        val activeAudioSourceId: Int = 0xFF,
        val myDeviceId: Int = 1,
        val roomModeFlags: Int = Protocol.ROOM_MODE_PC_HUB,
        val entries: List<Protocol.RosterEntry> = emptyList()
    ) {
        val amIAuthority: Boolean get() = entries.isNotEmpty() && myDeviceId == authorityDeviceId
    }

    data class AudioAppsSnapshot(
        val selectedPid: Long = 0L,
        val loopbackSupported: Boolean = true,
        val activeFallback: Boolean = false,
        val entries: List<Protocol.AudioProcessEntry> = listOf(
            Protocol.AudioProcessEntry(pid = 0L, flags = Protocol.AUDIO_PROC_ENTRY_ACTIVE or Protocol.AUDIO_PROC_ENTRY_SELECTED, appName = "All System Audio")
        )
    ) {
        val selectedAppName: String
            get() = entries.firstOrNull { it.pid == selectedPid }?.appName?.ifBlank { "All System Audio" } ?: "All System Audio"
    }

    val transport: UdpTransportEngine = UdpTransportEngine()
    val audioEngine: AudioBroadcastEngine = AudioBroadcastEngine()
    val audioHost: AndroidAudioHostEngine = AndroidAudioHostEngine(audioEngine)
    @Volatile var localHotspot: LocalHotspotManager? = null
        private set
    @Volatile var bluetoothHid: BluetoothHidEngine? = null
        private set
    @Volatile var usbAccessory: UsbAccessoryEngine? = null
        private set
    @Volatile var clipboardSync: ClipboardSyncManager? = null
        private set
    @Volatile var audioAlertListener: ((key: String, severity: Int, message: String) -> Unit)? = null
    @Volatile var systemStateUiListener: ((LiveSystemStateSnapshot) -> Unit)? = null
    @Volatile var rosterUiListener: ((RosterSnapshot) -> Unit)? = null
    @Volatile var miniGameUiListener: ((Protocol.AuthorityMiniGame) -> Unit)? = null
    @Volatile var audioAppsUiListener: ((AudioAppsSnapshot) -> Unit)? = null
    @Volatile var bluetoothHidUiListener: ((BluetoothHidEngine.HidStatusSnapshot) -> Unit)? = null
    @Volatile var latestSystemState: LiveSystemStateSnapshot = LiveSystemStateSnapshot()
        private set
    @Volatile var latestRoster: RosterSnapshot = RosterSnapshot()
        private set
    @Volatile var latestAudioApps: AudioAppsSnapshot = AudioAppsSnapshot()
        private set
    @Volatile var savedPcMac: String = ""
        private set

    @Volatile var phase: ConnectionPhase = ConnectionPhase.OFFLINE
        private set
    @Volatile var connectedPcName: String = ""
        private set
    @Volatile var discoveredServers: List<Protocol.DiscoveredServer> = emptyList()
        private set
    @Volatile var vpnActive: Boolean = false
        private set
    @Volatile var statusNote: String = "Ready to connect"
        private set
    @Volatile var failoverNoticeListener: ((String) -> Unit)? = null
    @Volatile var pairingUiListener: UdpTransportEngine.PairingEventListener? = null

    val isVpnActiveNow: Boolean
        get() = networkMonitor?.isVpnActive ?: vpnActive

    val activeInterfaceSummary: String
        get() {
            val mon = networkMonitor ?: return "N/A"
            return when {
                transport.transportMode == UdpTransportEngine.TransportMode.ADB_TCP -> "lo (127.0.0.1 ADB)"
                mon.ethernetNetwork != null && transport.linkBadge == UdpTransportEngine.LinkBadge.USB -> "USB RNDIS"
                mon.wifiNetwork != null -> "wlan0 (Wi-Fi)"
                mon.ethernetNetwork != null -> "eth/usb0"
                else -> "Default"
            }
        }

    private var appContext: Context? = null
    private var networkMonitor: PhysicalNetworkMonitor? = null
    private val initialized = AtomicBoolean(false)
    private val recoveryBusy = AtomicBoolean(false)
    private val usbUpgradeBusy = AtomicBoolean(false)
    @Volatile private var foregroundActive = true
    private val mainHandler = Handler(Looper.getMainLooper())

    private val batteryPollRunnable = object : Runnable {
        override fun run() {
            samplePhoneBattery()
            mainHandler.postDelayed(this, BATTERY_POLL_INTERVAL_MS)
        }
    }

    // Periodic non-disruptive Make-Before-Break USB plug-in check while connected on Wi-Fi
    private val usbUpgradePollRunnable = object : Runnable {
        override fun run() {
            if (foregroundActive && transport.isConnected && transport.linkBadge == UdpTransportEngine.LinkBadge.WIFI) {
                triggerMakeBeforeBreakUsbUpgradeProbe()
            }
            mainHandler.postDelayed(this, USB_UPGRADE_POLL_INTERVAL_MS)
        }
    }

    fun setForegroundActive(active: Boolean) {
        foregroundActive = active
    }

    fun ensureInitialized(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        DiagLog.init(app)
        DiagLog.info("App", "SFR v2.9 Android runtime initialized")
        localHotspot = LocalHotspotManager(app)
        bluetoothHid = BluetoothHidEngine(app).apply {
            onStatusChanged = { snap ->
                mainHandler.post { bluetoothHidUiListener?.invoke(snap) }
            }
            onAlert = { key, sev, msg ->
                mainHandler.post { audioAlertListener?.invoke(key, sev, msg) }
            }
        }
        transport.bluetoothHidSink = bluetoothHid
        usbAccessory = UsbAccessoryEngine(app).apply {
            onStateChanged = { connected, label ->
                mainHandler.post {
                    statusNote = if (connected) "USB AOA 2.0 Connected ($label)" else "USB AOA disconnected"
                    if (connected) {
                        audioAlertListener?.invoke("usb_aoa_ok", 0, "USB AOA 2.0 connected (No ADB)")
                    }
                }
            }
        }
        savedPcMac = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_PC_MAC, "") ?: ""

        val clipMgr = ClipboardSyncManager(app)
        clipboardSync = clipMgr
        transport.clipboardChunkListener = { chunk ->
            clipMgr.onIncomingChunkFromPc(chunk)
        }

        // v2.6: Wire AudioBroadcastEngine & Standalone Hotspot Host to process-wide transport
        val modelForAudio = (Build.MODEL ?: "Android").trim().ifEmpty { "Android" }
        audioEngine.setDeviceDisplayName(modelForAudio)
        audioEngine.transportCallbacks = object : AudioBroadcastEngine.TransportCallbacks {
            override fun sendAudioControl(
                command: Byte,
                targetDeviceId: Int,
                volumePct: Int,
                vuLevelPct: Int,
                syncOffsetMs: Int,
                flags: Int,
                participantState: Byte,
                label: String
            ) {
                if (audioHost.isHosting) {
                    // When this phone is the Standalone Hotspot Host, route control locally
                    if (command == Protocol.AUDIO_CMD_STOP_BROADCAST) {
                        audioHost.stopBroadcast()
                    }
                } else {
                    transport.enqueueAudioControl(
                        command, targetDeviceId, volumePct, vuLevelPct, syncOffsetMs, flags, participantState, label
                    )
                }
            }

            override fun sendAudioFrame(
                sourceId: Int,
                seqNum: Int,
                codecFlags: Int,
                channels: Int,
                frameSamples: Int,
                hostTimestampUs: Int,
                payload: ByteArray,
                payloadLen: Int
            ) {
                if (audioHost.isHosting) {
                    audioHost.fanOutHostCapturedFrame(
                        seqNum, codecFlags, channels, frameSamples, hostTimestampUs, payload, payloadLen
                    )
                } else {
                    transport.enqueueAudioFrame(
                        sourceId, seqNum, codecFlags, channels, frameSamples, hostTimestampUs, payload, payloadLen
                    )
                }
            }

            override fun sendAudioClockProbe(seqNum: Int, clientT1Us: Long) {
                if (!audioHost.isHosting) {
                    transport.enqueueAudioClockProbe(seqNum, clientT1Us)
                }
            }
        }
        audioEngine.onAlert = { key, sev, msg ->
            mainHandler.post { audioAlertListener?.invoke(key, sev, msg) }
        }
        audioEngine.onLocalPttFrameOut = { seq, tsUs, payload, len ->
            if (audioHost.isHosting) {
                audioHost.fanOutHostPttFrame(seq, tsUs, payload, len)
            }
        }
        audioEngine.onLocalPttStateOut = { speaking, name ->
            if (audioHost.isHosting) {
                audioHost.broadcastHostPttState(speaking, name)
            }
        }
        audioHost.onAlert = { key, sev, msg ->
            mainHandler.post { audioAlertListener?.invoke(key, sev, msg) }
        }
        transport.audioControlListener = { ctrl ->
            audioEngine.onAudioControlReceived(ctrl)
            updateAudioTransportKeepAlive()
        }
        transport.audioFrameListener = { frame ->
            audioEngine.onAudioFrameReceived(frame)
        }
        transport.audioClockReplyListener = { reply ->
            audioEngine.onAudioClockSyncReply(reply)
        }
        // v2.9: Per-App Windows Audio Capture (0x1D) snapshot & fallback listener
        transport.audioProcessListener = { proc ->
            val list = ArrayList<Protocol.AudioProcessEntry>(proc.entryCount)
            for (i in 0 until proc.entryCount) {
                list.add(proc.entries[i].copy())
            }
            val snap = AudioAppsSnapshot(
                selectedPid = proc.selectedPid,
                loopbackSupported = proc.isLoopbackSupported,
                activeFallback = proc.isActiveFallback,
                entries = if (list.isEmpty()) AudioAppsSnapshot().entries else list
            )
            latestAudioApps = snap
            mainHandler.post {
                audioAppsUiListener?.invoke(snap)
                if (proc.isRejectedNotAuth) {
                    audioAlertListener?.invoke("audio_app_rej", 2, "Only Reference can change Windows capture app")
                } else if (proc.command == Protocol.AUDIO_PROC_CMD_FALLBACK_NOTICE) {
                    audioAlertListener?.invoke("audio_app_fb", 1, "Target app unavailable — switched to All System Audio")
                }
            }
        }
        transport.capabilityListener = { cap ->
            if (cap.macValid) {
                val fmt = WolSender.formatMacAddress(cap.primaryMac)
                if (fmt.isNotEmpty() && fmt != savedPcMac) {
                    saveManualPcMac(fmt)
                    DiagLog.info("WOL", "Auto-learned Windows physical MAC: $fmt")
                }
            }
        }
        transport.systemStateListener = { st ->
            val snap = LiveSystemStateSnapshot(
                valid = true,
                micMuted = (st.micMuted == 1),
                micAvailable = (st.micMuted != Protocol.SYS_STATE_UNAVAILABLE),
                speakerMuted = (st.speakerMuted != 0),
                speakerVolumePct = st.speakerVolumePct,
                mediaPlaying = (st.mediaPlaying != 0),
                mediaTitle = st.mediaTitle,
                powerPlanId = st.powerPlanId,
                sleepTimerActive = st.sleepTimerActive,
                sleepRemainingSec = st.sleepRemainingSec,
                sleepWarning60s = (st.flags and Protocol.SYS_STATE_FLAG_SLEEP_WARN_60S) != 0,
                shutdownMode = (st.flags and Protocol.SYS_STATE_FLAG_SHUTDOWN_MODE) != 0,
                customStatus = st.customStatus
            )
            latestSystemState = snap
            mainHandler.post {
                systemStateUiListener?.invoke(snap)
                if (snap.sleepTimerActive && snap.sleepWarning60s) {
                    val verb = if (snap.shutdownMode) "shutting down" else "sleeping"
                    audioAlertListener?.invoke(
                        "sleep_warn_60s", 2,
                        "PC $verb in ${snap.sleepRemainingSec}s — open Remote to Cancel"
                    )
                }
            }
        }
        transport.remoteActionErrorListener = { _, reason ->
            DiagLog.warn("Remote", "Action failed: $reason")
            mainHandler.post {
                audioAlertListener?.invoke("remote_fail", 2, "Action failed: $reason")
            }
        }

        // v2.8: Shared Connected Devices Roster (0x1B) & Authority Mini-Game (0x1C) wiring
        transport.connectedRosterListener = { r ->
            val myId = if (audioHost.isHosting) 0 else transport.assignedSlot.coerceIn(1, 4)
            val list = ArrayList<Protocol.RosterEntry>(r.entryCount)
            for (i in 0 until r.entryCount) {
                list.add(r.entries[i].copy())
            }
            val snap = RosterSnapshot(
                networkHostId = r.networkHostId,
                authorityDeviceId = r.authorityDeviceId,
                activeAudioSourceId = r.activeAudioSourceId,
                myDeviceId = myId,
                roomModeFlags = r.roomModeFlags,
                entries = list
            )
            latestRoster = snap
            mainHandler.post { rosterUiListener?.invoke(snap) }
        }
        transport.authorityMiniGameListener = { g ->
            val copy = Protocol.AuthorityMiniGame(
                senderId = g.senderId,
                seqNum = g.seqNum,
                command = g.command,
                gameType = g.gameType,
                targetDeviceId = g.targetDeviceId,
                targetMask = g.targetMask,
                roundId = g.roundId,
                moveValue = g.moveValue,
                winnerDeviceId = g.winnerDeviceId,
                flags = g.flags,
                newAuthorityId = g.newAuthorityId,
                results = g.results.copyOf(),
                timestampMs = g.timestampMs,
                label = g.label
            )
            mainHandler.post {
                if (copy.command == Protocol.AUTH_CMD_AUTHORITY_COMMIT) {
                    val who = copy.label.ifBlank { "Device ${copy.newAuthorityId}" }
                    audioAlertListener?.invoke("auth_commit", 1, "$who is now Reference")
                } else if (copy.command == Protocol.AUTH_CMD_ACTION_REJECTED) {
                    audioAlertListener?.invoke("auth_rej", 2, copy.label.ifBlank { "Reference permission required" })
                } else if (copy.command == Protocol.AUTH_CMD_GAME_CANCELLED ||
                    copy.command == Protocol.AUTH_CMD_GAME_TIMEOUT
                ) {
                    val fallback = if (copy.command == Protocol.AUTH_CMD_GAME_TIMEOUT) "Challenge timed out" else "Challenge declined"
                    audioAlertListener?.invoke("auth_cancel", 1, copy.label.ifBlank { fallback })
                } else if (copy.command == Protocol.AUTH_CMD_DISCONNECT_PEER &&
                    copy.targetDeviceId == transport.assignedSlot
                ) {
                    audioAlertListener?.invoke("auth_kicked", 2, "Disconnected by Reference device")
                    disconnectExplicit()
                }
                miniGameUiListener?.invoke(copy)
            }
        }
        audioHost.onMiniGameEvent = { ev ->
            val pkt = Protocol.AuthorityMiniGame(
                senderId = 0,
                command = ev.command,
                gameType = ev.gameType,
                targetDeviceId = ev.targetDeviceId,
                targetMask = ev.targetMask,
                roundId = ev.roundId,
                moveValue = ev.moveValue,
                winnerDeviceId = ev.winnerDeviceId,
                flags = ev.flags,
                newAuthorityId = ev.newAuthorityId,
                results = ev.results.copyOf(),
                label = ev.label
            )
            mainHandler.post { miniGameUiListener?.invoke(pkt) }
        }
        audioHost.onSnapshotChanged = { hs ->
            if (hs.hosting) {
                val snap = RosterSnapshot(
                    networkHostId = hs.networkHostId,
                    authorityDeviceId = hs.authorityDeviceId,
                    activeAudioSourceId = hs.referenceSourceId,
                    myDeviceId = 0,
                    roomModeFlags = if (hs.shareInternetMode) Protocol.ROOM_MODE_SHARED_HOTSPOT else Protocol.ROOM_MODE_LOCAL_ONLY,
                    entries = hs.rosterEntries
                )
                latestRoster = snap
                mainHandler.post { rosterUiListener?.invoke(snap) }
            }
        }

        // v2.5: Load persistent 128-bit device identity & paired PC key into transport
        val devId = DeviceIdentityStore.getOrCreateDeviceId(app)
        val savedKey = DeviceIdentityStore.loadSharedKey(app)
        val modelName = (Build.MODEL ?: "Android").trim().ifEmpty { "Android" }
        transport.configureDeviceIdentity(devId, modelName, savedKey)
        transport.pairingEventListener = object : UdpTransportEngine.PairingEventListener {
            override fun onPairingChallenge(pinCode: String) {
                mainHandler.post { pairingUiListener?.onPairingChallenge(pinCode) }
            }

            override fun onPairingApproved(newSharedKey: ByteArray?, viaQr: Boolean) {
                if (newSharedKey != null && newSharedKey.size == 16) {
                    DeviceIdentityStore.saveSharedKey(app, newSharedKey)
                }
                mainHandler.post { pairingUiListener?.onPairingApproved(newSharedKey, viaQr) }
            }

            override fun onPairingRejected() {
                mainHandler.post { pairingUiListener?.onPairingRejected() }
            }
        }

        val monitor = PhysicalNetworkMonitor(app)
        networkMonitor = monitor
        transport.physicalNetworkProvider = { host -> monitor.bestPhysicalNetworkFor(host) }

        monitor.listener = object : PhysicalNetworkMonitor.Listener {
            override fun onUsbEthernetAvailable() {
                if (transport.isConnected && transport.linkBadge == UdpTransportEngine.LinkBadge.WIFI) {
                    // Make-before-break background probe: NEVER disturbs Wi-Fi until USB verifies!
                    triggerMakeBeforeBreakUsbUpgradeProbe()
                }
            }

            override fun onUsbEthernetLost() {
                if (transport.linkBadge == UdpTransportEngine.LinkBadge.USB) {
                    // Instant USB unplug -> seamless Wi-Fi failover (<1s) keeping same client_id & Play Mode!
                    triggerImmediateUsbToWifiFailover()
                }
            }

            override fun onPhysicalOrVpnTopologyChanged(vpnActive: Boolean) {
                this@ApexPadRuntime.vpnActive = vpnActive
                if (transport.isWorkerAlive) {
                    statusNote = if (vpnActive) "VPN toggled — re-binding physical LAN..." else "Network updated — re-binding..."
                    transport.requestSocketRebind()
                } else if (transport.targetHost.isNotEmpty()) {
                    triggerMultiPathRecovery(port = transport.targetPort, silentBackground = true)
                }
            }
        }

        transport.recoveryListener = object : UdpTransportEngine.RecoveryListener {
            override fun onConnectionStalled(host: String, port: Int, mode: UdpTransportEngine.TransportMode) {
                vpnActive = monitor.isVpnActive
                if (transport.linkBadge == UdpTransportEngine.LinkBadge.USB) {
                    // Fast USB stall (>600ms) -> seamless failover directly onto Wi-Fi without leaving Play Mode!
                    triggerImmediateUsbToWifiFailover()
                    return
                }
                if (phase == ConnectionPhase.CONNECTED) {
                    phase = ConnectionPhase.RECONNECTING
                }
                triggerMultiPathRecovery(port = port, silentBackground = true)
            }

            override fun onConnectedStateChanged(connected: Boolean) {
                if (connected) {
                    phase = ConnectionPhase.CONNECTED
                    persistSuccessfulConnection()
                    appContext?.let { ApexPadConnectionService.startOrUpdate(it) }
                } else if (transport.isRunning) {
                    phase = if (monitor.isVpnActive) ConnectionPhase.VPN_BLOCKED else ConnectionPhase.RECONNECTING
                } else {
                    phase = ConnectionPhase.OFFLINE
                }
            }
        }

        monitor.start()
        vpnActive = monitor.isVpnActive
        samplePhoneBattery()
        mainHandler.post(batteryPollRunnable)
        mainHandler.postDelayed(usbUpgradePollRunnable, USB_UPGRADE_POLL_INTERVAL_MS)
    }

    private fun currentLinkKind(): FailoverHandoverPolicy.LinkKind {
        if (!transport.isRunning) return FailoverHandoverPolicy.LinkKind.NONE
        return when {
            transport.transportMode == UdpTransportEngine.TransportMode.ADB_TCP ->
                FailoverHandoverPolicy.LinkKind.USB_ADB_TCP
            transport.linkBadge == UdpTransportEngine.LinkBadge.USB ->
                FailoverHandoverPolicy.LinkKind.USB_RNDIS_UDP
            else ->
                FailoverHandoverPolicy.LinkKind.WIFI_UDP
        }
    }

    /**
     * Immediate USB -> Wi-Fi Failover (<1s, v2.3 Part 3):
     *  - Sends best-effort neutral zero-state before swapping.
     *  - Keeps the user inside their active Play Mode and preserves `transport.clientId`
     *    so Windows server seamlessly reuses the exact same Player Slot (P1..P4)!
     */
    fun triggerImmediateUsbToWifiFailover() {
        val ctx = appContext ?: return
        if (!recoveryBusy.compareAndSet(false, true)) return

        transport.sendNeutralImmediate()
        val curLink = currentLinkKind()
        val mon = networkMonitor
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastWifiHost = prefs.getString(KEY_LAST_WIFI_HOST, "") ?: ""
        val lastPort = prefs.getInt(KEY_LAST_PORT, transport.targetPort)
        val lastName = prefs.getString(KEY_LAST_PC_NAME, "") ?: ""

        val decision = FailoverHandoverPolicy.onUsbLinkLost(
            currentLink = curLink,
            lastKnownWifiHost = lastWifiHost,
            wifiAvailable = mon?.wifiNetwork != null
        )

        Thread({
            try {
                when (decision.action) {
                    FailoverHandoverPolicy.Action.FAILOVER_TO_WIFI_DIRECT -> {
                        connectDirect(
                            decision.targetHost,
                            lastPort,
                            UdpTransportEngine.TransportMode.UDP,
                            lastName.ifEmpty { decision.targetHost }
                        )
                        statusNote = "Switched to Wi-Fi (${decision.targetHost})"
                        notifyFailoverBanner(decision.noticeBanner)
                    }
                    FailoverHandoverPolicy.Action.FAILOVER_TO_WIFI_DISCOVERY -> {
                        val found = DiscoveryClient.discoverServers(
                            port = lastPort,
                            timeoutMs = 550,
                            physicalNetwork = mon?.wifiNetwork,
                            usbOnly = false
                        )
                        if (found.isNotEmpty()) {
                            discoveredServers = found
                            val srv = found.first()
                            connectDirect(srv.ipAddress, srv.udpPort, UdpTransportEngine.TransportMode.UDP, srv.hostName)
                            statusNote = "Switched to Wi-Fi (${srv.hostName})"
                            notifyFailoverBanner(decision.noticeBanner)
                        }
                    }
                    else -> {}
                }
            } finally {
                recoveryBusy.set(false)
            }
        }, "ApexPad-UsbFailover").start()
    }

    /**
     * Make-Before-Break USB Plug-In Upgrade (v2.3 Part 3):
     *  - Runs silently in background while Wi-Fi continues uninterrupted (0ms freeze!).
     *  - ONLY swaps active transport after verifying a real binary 0x04 Heartbeat ping-pong on USB!
     */
    fun triggerMakeBeforeBreakUsbUpgradeProbe() {
        val ctx = appContext ?: return
        if (currentLinkKind() != FailoverHandoverPolicy.LinkKind.WIFI_UDP || !transport.isConnected) return
        if (!usbUpgradeBusy.compareAndSet(false, true)) return

        Thread({
            try {
                val port = transport.targetPort
                val cid = transport.clientId
                val mon = networkMonitor

                // 1. Probe ADB loopback with verified binary Heartbeat (NEVER closes Wi-Fi first!)
                val adbVerified = DiscoveryClient.probeVerifiedHandshake(
                    host = "127.0.0.1",
                    port = port,
                    isTcp = true,
                    clientId = cid,
                    physicalNetwork = null,
                    timeoutMs = 260
                )

                // 2. If ADB unavailable, probe USB Tethering RNDIS if active
                var rndisHost = ""
                var rndisName = "USB PC"
                if (!adbVerified && (mon?.ethernetNetwork != null || DiscoveryClient.hasActiveUsbTetheringInterface())) {
                    val usbFound = DiscoveryClient.discoverServers(
                        port = port,
                        timeoutMs = 350,
                        physicalNetwork = mon?.ethernetNetwork,
                        usbOnly = true
                    )
                    val candidate = usbFound.firstOrNull()
                    if (candidate != null && DiscoveryClient.probeVerifiedHandshake(
                            host = candidate.ipAddress,
                            port = candidate.udpPort,
                            isTcp = false,
                            clientId = cid,
                            physicalNetwork = mon?.ethernetNetwork,
                            timeoutMs = 260
                        )
                    ) {
                        rndisHost = candidate.ipAddress
                        rndisName = candidate.hostName
                    }
                }

                val decision = FailoverHandoverPolicy.evaluateMakeBeforeBreakUsbUpgrade(
                    currentLink = currentLinkKind(),
                    isCurrentLinkConnected = transport.isConnected,
                    usbAdbHandshakeVerified = adbVerified,
                    usbRndisVerifiedHost = rndisHost
                )
                when (decision.action) {
                    FailoverHandoverPolicy.Action.UPGRADE_TO_USB_ADB -> {
                        connectDirect("127.0.0.1", port, UdpTransportEngine.TransportMode.ADB_TCP, "USB ADB PC")
                        statusNote = "Upgraded to USB ADB (127.0.0.1)"
                        notifyFailoverBanner(decision.noticeBanner)
                    }
                    FailoverHandoverPolicy.Action.UPGRADE_TO_USB_RNDIS -> {
                        connectDirect(decision.targetHost, port, UdpTransportEngine.TransportMode.UDP, rndisName)
                        statusNote = "Upgraded to USB Tethering ($rndisName)"
                        notifyFailoverBanner(decision.noticeBanner)
                    }
                    else -> {
                        // Keep working Wi-Fi untouched!
                    }
                }
            } finally {
                usbUpgradeBusy.set(false)
            }
        }, "ApexPad-UsbUpgrade").start()
    }

    private fun notifyFailoverBanner(text: String) {
        if (text.isEmpty()) return
        mainHandler.post {
            failoverNoticeListener?.invoke(text)
        }
    }

    fun connectDirect(
        host: String,
        port: Int = Protocol.DEFAULT_SERVER_PORT,
        mode: UdpTransportEngine.TransportMode = UdpTransportEngine.TransportMode.UDP,
        pcName: String = ""
    ) {
        val ctx = appContext ?: return
        connectedPcName = pcName.ifEmpty { host }
        phase = ConnectionPhase.RECONNECTING
        statusNote = "Connecting to $host:$port..."

        val usbHint = mode == UdpTransportEngine.TransportMode.ADB_TCP ||
            DiscoveryClient.isTargetOnUsbTethering(host)

        transport.connect(host, port, mode, isUsbLinkHint = usbHint)
        saveLastTarget(ctx, host, port, mode == UdpTransportEngine.TransportMode.ADB_TCP, connectedPcName)
        ApexPadConnectionService.startOrUpdate(ctx)
    }

    /** Connects directly with an optional v2.5 128-bit QR Fast-Trust secret (`?k=<32hex>`). */
    fun connectDirectWithQrToken(
        host: String,
        port: Int = Protocol.DEFAULT_SERVER_PORT,
        qrTokenHex: String? = null,
        pcName: String = ""
    ) {
        transport.setPendingQrToken(qrTokenHex)
        connectDirect(host, port, UdpTransportEngine.TransportMode.UDP, pcName)
    }

    fun updateAudioTransportKeepAlive() {
        val snap = audioEngine.getSnapshot()
        val streaming = (snap.participantState == Protocol.AUDIO_STATE_ACCEPTED ||
            snap.participantState == Protocol.AUDIO_STATE_SOURCE_ACTIVE ||
            audioHost.isHosting)
        transport.setAudioStreamingActive(streaming)
        if (streaming) {
            appContext?.let { ApexPadConnectionService.startOrUpdate(it, includeMediaPlayback = true) }
        }
    }

    fun saveManualPcMac(macText: String): Boolean {
        val parsed = WolSender.parseMacAddress(macText) ?: return false
        val formatted = WolSender.formatMacAddress(parsed)
        savedPcMac = formatted
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putString(KEY_LAST_PC_MAC, formatted)
            ?.apply()
        return true
    }

    fun sendWakeOnLanAsync(onResult: (ok: Boolean, message: String) -> Unit) {
        val ctx = appContext ?: return
        val macBytes = WolSender.parseMacAddress(savedPcMac)
        if (macBytes == null) {
            mainHandler.post { onResult(false, "No PC MAC saved yet — connect once or set MAC in Manual IP") }
            return
        }
        val lastWifi = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_WIFI_HOST, "") ?: ""
        val wifiNet = networkMonitor?.wifiNetwork
        Thread({
            val ok = WolSender.sendWakePacket(macBytes, lastWifi, wifiNet)
            mainHandler.post {
                if (ok) {
                    onResult(true, "Wake-on-LAN sent to $savedPcMac")
                } else {
                    onResult(false, "Failed to send Wake-on-LAN (check Wi-Fi)")
                }
            }
        }, "SFR-WOL").start()
    }

    fun disconnectExplicit() {
        audioEngine.stopAll()
        audioHost.stopHosting()
        localHotspot?.stopLocalOnlyHotspot()
        localHotspot?.disconnectGuestLocalRoom()
        transport.localRoomNetworkOverride = null
        transport.setAudioStreamingActive(false)
        transport.disconnect()
        phase = ConnectionPhase.OFFLINE
        statusNote = "Disconnected"
        latestRoster = RosterSnapshot()
        mainHandler.post { rosterUiListener?.invoke(latestRoster) }
        appContext?.let { ApexPadConnectionService.stopService(it) }
    }

    /**
     * Multi-path Auto-Reconnect & Recovery Sequence (Part 1.4 & Part 6.1):
     *  1. Probe USB ADB loopback (127.0.0.1) — VPN-immune
     *  2. Probe USB Tethering RNDIS subnet via physical-bound broadcast
     *  3. Attempt reconnect to last known Wi-Fi PC (bound to wlan0)
     *  4. Run physical-bound LAN Broadcast Discovery simultaneously
     */
    fun triggerMultiPathRecovery(
        port: Int = Protocol.DEFAULT_SERVER_PORT,
        silentBackground: Boolean = false,
        onFinished: (() -> Unit)? = null
    ) {
        val ctx = appContext ?: return
        if (!recoveryBusy.compareAndSet(false, true)) {
            onFinished?.invoke()
            return
        }
        if (!silentBackground && !transport.isConnected) {
            phase = ConnectionPhase.PROBING
            statusNote = "Auto-detecting USB & Wi-Fi PC..."
        }

        Thread({
            try {
                val mon = networkMonitor
                vpnActive = mon?.isVpnActive == true
                val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastHost = prefs.getString(KEY_LAST_HOST, "") ?: ""
                val lastWifiHost = prefs.getString(KEY_LAST_WIFI_HOST, "") ?: ""
                val lastPort = prefs.getInt(KEY_LAST_PORT, port)
                val lastName = prefs.getString(KEY_LAST_PC_NAME, "") ?: ""

                // Step 1: USB ADB loopback (127.0.0.1) — completely immune to TUN VPNs!
                if (DiscoveryClient.probeAdbLoopback(lastPort, timeoutMs = 150)) {
                    if (!(transport.isWorkerAlive && transport.targetHost == "127.0.0.1" && transport.targetPort == lastPort)) {
                        connectDirect("127.0.0.1", lastPort, UdpTransportEngine.TransportMode.ADB_TCP, "USB ADB PC")
                    } else {
                        transport.requestSocketRebind()
                    }
                    statusNote = "Connected via USB ADB (127.0.0.1)"
                    return@Thread
                }

                // Step 2: USB Tethering RNDIS discovery (physical Ethernet network)
                if (DiscoveryClient.hasActiveUsbTetheringInterface()) {
                    val usbFound = DiscoveryClient.discoverServers(
                        port = lastPort,
                        timeoutMs = 450,
                        physicalNetwork = mon?.ethernetNetwork,
                        usbOnly = true
                    )
                    if (usbFound.isNotEmpty()) {
                        val srv = usbFound.first()
                        discoveredServers = usbFound
                        if (!(transport.isWorkerAlive && transport.targetHost == srv.ipAddress && transport.targetPort == srv.udpPort)) {
                            connectDirect(srv.ipAddress, srv.udpPort, UdpTransportEngine.TransportMode.UDP, srv.hostName)
                        } else {
                            transport.requestSocketRebind()
                        }
                        statusNote = "USB Tethering paired (${srv.hostName})"
                        return@Thread
                    }
                }

                // Step 3: Reconnect to last known Wi-Fi PC (never overwritten by 127.0.0.1 ADB!)
                val wifiCandidate = when {
                    lastWifiHost.isNotEmpty() -> lastWifiHost
                    lastHost.isNotEmpty() && !PhysicalNetworkMonitor.isLoopbackHost(lastHost) -> lastHost
                    else -> ""
                }
                if (wifiCandidate.isNotEmpty() && !transport.isConnected) {
                    if (transport.isWorkerAlive && transport.targetHost == wifiCandidate && transport.targetPort == lastPort) {
                        transport.requestSocketRebind()
                    } else {
                        connectDirect(wifiCandidate, lastPort, UdpTransportEngine.TransportMode.UDP, lastName.ifEmpty { wifiCandidate })
                    }
                }

                // Step 4: Physical-bound LAN broadcast discovery (with unbound fallback if OEM blocks bindSocket)
                var lanFound = DiscoveryClient.discoverServers(
                    port = lastPort,
                    timeoutMs = 700,
                    physicalNetwork = mon?.preferredDiscoveryNetwork(),
                    usbOnly = false
                )
                if (lanFound.isEmpty() && mon?.preferredDiscoveryNetwork() != null) {
                    lanFound = DiscoveryClient.discoverServers(
                        port = lastPort,
                        timeoutMs = 500,
                        physicalNetwork = null,
                        usbOnly = false
                    )
                }
                if (lanFound.isNotEmpty()) {
                    discoveredServers = lanFound
                    if (!transport.isConnected) {
                        val preferred = lanFound.firstOrNull { it.ipAddress == wifiCandidate } ?: lanFound.first()
                        if (!(transport.isWorkerAlive && transport.targetHost == preferred.ipAddress && transport.targetPort == preferred.udpPort)) {
                            connectDirect(preferred.ipAddress, preferred.udpPort, UdpTransportEngine.TransportMode.UDP, preferred.hostName)
                        }
                        statusNote = "Found ${preferred.hostName} (${preferred.ipAddress})"
                    }
                } else if (!transport.isConnected) {
                    Thread.sleep(400)
                    if (!transport.isConnected) {
                        if (vpnActive) {
                            phase = ConnectionPhase.VPN_BLOCKED
                            statusNote = "VPN TUN is blocking LAN traffic"
                        } else if (wifiCandidate.isEmpty()) {
                            phase = ConnectionPhase.OFFLINE
                            statusNote = "No PC found — tap Scan QR or Connect via USB"
                        } else {
                            phase = ConnectionPhase.RECONNECTING
                            statusNote = "Waiting for $wifiCandidate:$lastPort..."
                        }
                    }
                }
            } finally {
                recoveryBusy.set(false)
                if (onFinished != null) {
                    mainHandler.post(onFinished)
                }
            }
        }, "ApexPad-AutoReconnect").start()
    }

    /** Refreshes phone battery & charging state safely off the hot loop. */
    fun samplePhoneBattery() {
        val ctx = appContext ?: return
        try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            var pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            var charging = false

            val sticky = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                if (pct !in 0..100) {
                    val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    if (level >= 0) pct = (level * 100) / scale
                }
                val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = (status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL)
            }

            transport.batteryInfoByte = if (pct in 0..100) {
                Protocol.packBatteryInfo(pct, charging)
            } else {
                Protocol.BATTERY_UNKNOWN.toByte()
            }
        } catch (_: Throwable) {
        }
    }

    private fun persistSuccessfulConnection() {
        val ctx = appContext ?: return
        val host = transport.targetHost
        if (host.isEmpty()) return
        saveLastTarget(
            ctx,
            host,
            transport.targetPort,
            transport.transportMode == UdpTransportEngine.TransportMode.ADB_TCP,
            connectedPcName.ifEmpty { host }
        )
    }

    private fun saveLastTarget(ctx: Context, host: String, port: Int, isTcp: Boolean, pcName: String) {
        val editor = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_HOST, host)
            .putInt(KEY_LAST_PORT, port)
            .putBoolean(KEY_LAST_TCP, isTcp)
            .putString(KEY_LAST_PC_NAME, pcName)
        // Preserve Wi-Fi PC IP separately so temporary USB ADB (127.0.0.1) sessions never erase it
        if (!isTcp && !PhysicalNetworkMonitor.isLoopbackHost(host) && !DiscoveryClient.isTargetOnUsbTethering(host)) {
            editor.putString(KEY_LAST_WIFI_HOST, host)
        }
        editor.apply()
    }

    @Volatile var roomShareInternetPref: Boolean = false
    @Volatile var localOnlyConflictBannerMsg: String = ""

    /**
     * Starts (or restarts) a Standalone Audio/Authority Room with strict Host-controlled
     * `Share My Internet` enforcement (v2.8.1 Fix 1):
     *  - When `shareInternet == false` (default Local-Only), NEVER silently falls back to
     *    binding an internet-sharing System Hotspot (`ap0`/`swlan0`).
     */
    fun startStandaloneRoom(
        context: Context,
        shareInternet: Boolean,
        onReady: (StandaloneHostSnapshot) -> Unit,
        onLocalOnlyBlockedBySystemHotspot: (String) -> Unit,
        onNeedSystemHotspot: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        ensureInitialized(context)
        val mgr = localHotspot ?: run { onError("Hotspot manager unavailable"); return }

        // Always tear down any active room / reservation first so live mode switches are clean!
        if (audioHost.isHosting || mgr.isLocalHotspotRunning) {
            stopStandaloneRoom()
        }

        roomShareInternetPref = shareInternet
        localOnlyConflictBannerMsg = ""
        ApexPadConnectionService.startOrUpdate(context, includeMediaPlayback = true)

        when (LocalOnlyPolicyGuard.evaluateStart(shareInternet, mgr.hasActiveSystemHotspotInterface())) {
            LocalOnlyPolicyGuard.Decision.BLOCK_SYSTEM_HOTSPOT_CONFLICT -> {
                localOnlyConflictBannerMsg = LocalOnlyPolicyGuard.CONFLICT_MSG
                audioAlertListener?.invoke("local_hs_conflict", 2, LocalOnlyPolicyGuard.CONFLICT_MSG)
                onLocalOnlyBlockedBySystemHotspot(LocalOnlyPolicyGuard.CONFLICT_MSG)
                return
            }

            LocalOnlyPolicyGuard.Decision.NEED_ENABLE_SYSTEM_HOTSPOT -> {
                mgr.stopLocalOnlyHotspot()
                onNeedSystemHotspot(LocalOnlyPolicyGuard.NEED_SHARED_MSG)
                return
            }

            LocalOnlyPolicyGuard.Decision.ALLOW_START_LOCAL_ONLY -> {
                // Strictly use Android LocalOnlyHotspot (zero NAT / zero Host mobile data shared!)
                mgr.startLocalOnlyHotspot(
                    onStarted = { info ->
                        mainHandler.postDelayed({
                            // Re-verify reservation is still live before binding
                            if (!mgr.isLocalHotspotRunning) {
                                onError("Local-Only Hotspot reservation closed unexpectedly")
                                return@postDelayed
                            }
                            val ok = audioHost.startHosting()
                            if (ok) {
                                localOnlyConflictBannerMsg = ""
                                audioHost.configureHotspotCredentials(false, info.ssid, info.passphrase)
                                onReady(audioHost.getSnapshot())
                            } else {
                                mgr.stopLocalOnlyHotspot()
                                onError("Could not bind local room port")
                            }
                        }, 350L)
                    },
                    onFailed = { reason, isConflict ->
                        if (isConflict) {
                            localOnlyConflictBannerMsg = reason
                            audioAlertListener?.invoke("local_hs_conflict", 2, reason)
                            onLocalOnlyBlockedBySystemHotspot(reason)
                        } else {
                            audioAlertListener?.invoke("local_hs_err", 2, reason)
                            onError(reason)
                        }
                    }
                )
            }

            LocalOnlyPolicyGuard.Decision.ALLOW_START_SHARED_HOTSPOT -> {
                mgr.stopLocalOnlyHotspot()
                val ok = audioHost.startHosting()
                if (ok) {
                    localOnlyConflictBannerMsg = ""
                    audioHost.configureHotspotCredentials(true, "", "")
                    onReady(audioHost.getSnapshot())
                } else {
                    onError("Could not bind shared hotspot port")
                }
            }
        }
    }

    fun clearLocalOnlyConflictBanner() {
        localOnlyConflictBannerMsg = ""
    }

    fun stopStandaloneRoom() {
        audioHost.stopHosting()
        localHotspot?.stopLocalOnlyHotspot()
        if (!transport.isConnected) {
            latestRoster = RosterSnapshot()
            mainHandler.post { rosterUiListener?.invoke(latestRoster) }
        }
    }

    /** Joins an `sfr-room://` (local split-route or shared) or legacy `sfr-audio://` room cleanly! */
    fun joinRoomFromParsedQr(
        parsed: RoomQrUri.ParsedRoomQr,
        onStatus: (String) -> Unit
    ) {
        if (parsed.isLocalOnlyMode && !parsed.ssid.isNullOrBlank()) {
            val mgr = localHotspot ?: return
            onStatus("Joining Local-Only Wi-Fi '${parsed.ssid}' (4G/5G stays active)...")
            mgr.connectGuestToLocalRoom(
                ssid = parsed.ssid,
                passphrase = parsed.passphrase ?: "",
                onConnected = { peerNet ->
                    transport.localRoomNetworkOverride = peerNet
                    transport.setPendingQrToken(parsed.tokenHex)
                    connectDirect(parsed.ip, parsed.port, UdpTransportEngine.TransportMode.UDP, "SFR Room")
                    onStatus("Connected via Local-Only split-route (4G/5G active)")
                },
                onFailed = { reason ->
                    audioAlertListener?.invoke("guest_local_fail", 2, reason)
                    onStatus(reason)
                }
            )
        } else {
            transport.localRoomNetworkOverride = null
            localHotspot?.disconnectGuestLocalRoom()
            transport.setPendingQrToken(parsed.tokenHex)
            connectDirect(parsed.ip, parsed.port, UdpTransportEngine.TransportMode.UDP, "SFR Room")
            onStatus("Joining room ${parsed.ip}:${parsed.port}...")
        }
    }

    /** v2.9: Requests active Windows audio sessions (`0x1D LIST_AUDIO_APPS`). */
    fun requestWindowsAudioApps() {
        if (transport.isConnected) {
            transport.sendAudioProcessCommand(Protocol.AUDIO_PROC_CMD_LIST_APPS, 0L)
        }
    }

    /** v2.9: Selects a Windows audio capture PID (`0` = All System Audio; Reference-enforced on server). */
    fun selectWindowsAudioApp(targetPid: Long) {
        if (transport.isConnected) {
            transport.sendAudioProcessCommand(Protocol.AUDIO_PROC_CMD_SELECT_APP, targetPid)
        }
    }

    /** v2.9 Tier A: Zero-Driver USB Direct connect over RNDIS/CDC-NCM (no ADB required!). */
    fun connectViaUsbDirectNoAdb(
        context: Context,
        onNeedTetheringSettings: () -> Unit,
        onStatus: (String) -> Unit
    ) {
        ensureInitialized(context)
        val link = UsbDirectHelper.detectActiveUsbDirectLink()
        if (link == null) {
            onStatus("Enable USB Tethering for instant Zero-Driver USB Direct (No ADB)")
            onNeedTetheringSettings()
            return
        }
        onStatus("Probing USB Direct (${link.interfaceName}: ${link.localIpv4})...")
        Thread({
            val port = Protocol.DEFAULT_SERVER_PORT
            val found = DiscoveryClient.discoverServers(port = port, timeoutMs = 600, physicalNetwork = null, usbOnly = true)
            if (found.isNotEmpty()) {
                val srv = found.first()
                mainHandler.post {
                    connectDirect(srv.ipAddress, srv.udpPort, UdpTransportEngine.TransportMode.UDP, "${srv.hostName} (USB Direct)")
                    onStatus("Connected via USB Direct (${srv.ipAddress})")
                }
            } else if (link.candidateGateways.isNotEmpty()) {
                val gw = link.candidateGateways.first()
                mainHandler.post {
                    connectDirect(gw, port, UdpTransportEngine.TransportMode.UDP, "PC (USB Direct)")
                    onStatus("Connecting via USB Direct ($gw)...")
                }
            } else {
                mainHandler.post { onStatus("USB Direct interface active — start SFR on PC") }
            }
        }, "SFR-UsbDirect").start()
    }

    /** Routes Authority / Mini-Game actions cleanly whether acting as Local Host or Connected Client. */
    fun dispatchAuthorityAction(
        command: Byte,
        gameType: Int = Protocol.AUTH_GAME_NONE,
        targetDeviceId: Int = 0xFF,
        targetMask: Int = 0,
        roundId: Int = 0,
        moveValue: Int = 0
    ) {
        if (audioHost.isHosting) {
            when (command) {
                Protocol.AUTH_CMD_TRANSFER_DIRECT -> audioHost.hostTransferAuthorityDirect(targetDeviceId)
                Protocol.AUTH_CMD_DISCONNECT_PEER -> audioHost.hostDisconnectPeer(targetDeviceId)
                Protocol.AUTH_CMD_INVITE_GAME -> audioHost.hostStartMiniGame(gameType, targetMask)
                Protocol.AUTH_CMD_ACCEPT_GAME -> audioHost.hostAcceptMiniGame(roundId)
                Protocol.AUTH_CMD_DECLINE_GAME -> audioHost.hostDeclineMiniGame(roundId)
                Protocol.AUTH_CMD_SUBMIT_MOVE -> audioHost.hostSubmitRpsMove(moveValue)
            }
        } else {
            transport.sendAuthorityCommand(
                command = command,
                gameType = gameType,
                targetDeviceId = targetDeviceId,
                targetMask = targetMask,
                roundId = roundId,
                moveValue = moveValue
            )
        }
    }

    private const val BATTERY_POLL_INTERVAL_MS = 15_000L
    private const val USB_UPGRADE_POLL_INTERVAL_MS = 4_000L
}

/**
 * Minimal Android Foreground Service keeping the UDP/TCP socket & low-frequency Heartbeat alive
 * while the user minimizes ApexPad (Part 1.1).
 */
class ApexPadConnectionService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ApexPadRuntime.ensureInitialized(this)

        if (intent?.action == ACTION_DISCONNECT) {
            ApexPadRuntime.disconnectExplicit()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val wantMediaPlayback = intent?.getBooleanExtra(EXTRA_MEDIA_PLAYBACK, false) == true
        val wantMediaProjection = intent?.getBooleanExtra(EXTRA_MEDIA_PROJECTION, false) == true
        val notification = buildOngoingNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                if (wantMediaPlayback) {
                    fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                }
                if (wantMediaProjection) {
                    fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
            // Fallback to basic dataSync if OEM restricts combined foreground type
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } catch (_: Throwable) {}
        }
        return START_STICKY
    }

    override fun onDestroy() {
        ApexPadRuntime.stopStandaloneRoom()
        ApexPadRuntime.bluetoothHid?.stop()
        ApexPadRuntime.usbAccessory?.stop()
        ApexPadRuntime.localHotspot?.disconnectGuestLocalRoom()
        ApexPadRuntime.transport.localRoomNetworkOverride = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "SFR Active Connection",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps controller connection alive while SFR is minimized."
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildOngoingNotification(): Notification {
        val returnIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val returnPi = PendingIntent.getActivity(
            this, 0, returnIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = Intent(this, ApexPadConnectionService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPi = PendingIntent.getService(
            this, 1, disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val t = ApexPadRuntime.transport
        val detail = if (t.isConnected) {
            val link = if (t.linkBadge == UdpTransportEngine.LinkBadge.USB) "USB" else "Wi-Fi"
            "SFR connected (P${t.assignedSlot} • $link) — Tap to return"
        } else {
            "SFR keeping link ready — Tap to return"
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("SFR")
            .setContentText(detail)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(returnPi)
            .addAction(
                Notification.Action.Builder(null, "Disconnect", disconnectPi).build()
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "apexpad_connection"
        private const val NOTIFICATION_ID = 7001
        const val ACTION_DISCONNECT = "com.apexpad.client.ACTION_DISCONNECT"
        const val EXTRA_MEDIA_PLAYBACK = "extra_media_playback"
        const val EXTRA_MEDIA_PROJECTION = "extra_media_projection"

        fun startOrUpdate(
            context: Context,
            includeMediaPlayback: Boolean = false,
            includeMediaProjection: Boolean = false
        ) {
            val intent = Intent(context, ApexPadConnectionService::class.java).apply {
                putExtra(EXTRA_MEDIA_PLAYBACK, includeMediaPlayback)
                putExtra(EXTRA_MEDIA_PROJECTION, includeMediaProjection)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
            }
        }

        fun stopService(context: Context) {
            try {
                context.stopService(Intent(context, ApexPadConnectionService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
