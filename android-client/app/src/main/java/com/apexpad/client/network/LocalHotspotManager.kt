package com.apexpad.client.network

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.apexpad.client.diag.DiagLog
import com.apexpad.client.protocol.Protocol
import java.net.DatagramSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Pure JVM-testable Unified Room QR URI Codec (SFR v2.8 Addendum 1 & 2).
 *
 * Seamlessly encodes & decodes:
 *  1. Unified v2.8 `sfr-room://host?ip=<ip>&port=<port>&k=<32hex>&mode=local&ssid=<enc>&pwd=<enc>`
 *  2. Unified v2.8 `sfr-room://host?ip=<ip>&port=<port>&k=<32hex>&mode=shared`
 *  3. Backward-compatible v2.6 `sfr-audio://<ip>:<port>?k=<32hex>`
 */
object RoomQrUri {

    data class ParsedRoomQr(
        val ip: String,
        val port: Int,
        val tokenHex: String?,
        val isLocalOnlyMode: Boolean,
        val ssid: String? = null,
        val passphrase: String? = null,
        val legacyAudioPrefix: Boolean = false
    )

    fun isRoomOrAudioQr(raw: String?): Boolean {
        val t = raw?.trim() ?: return false
        return t.startsWith("sfr-room://", ignoreCase = true) ||
            t.startsWith("sfr-audio://", ignoreCase = true)
    }

    fun encodeRoomUri(
        ip: String,
        port: Int,
        tokenHex: String,
        localOnlyMode: Boolean,
        ssid: String? = null,
        passphrase: String? = null
    ): String {
        val sb = StringBuilder(128)
        sb.append("sfr-room://host?ip=").append(ip.trim())
        sb.append("&port=").append(port)
        if (tokenHex.length == 32) {
            sb.append("&k=").append(tokenHex.lowercase())
        }
        if (localOnlyMode) {
            sb.append("&mode=local")
            if (!ssid.isNullOrEmpty()) {
                sb.append("&ssid=").append(pctEncode(ssid))
            }
            if (!passphrase.isNullOrEmpty()) {
                sb.append("&pwd=").append(pctEncode(passphrase))
            }
        } else {
            sb.append("&mode=shared")
        }
        return sb.toString()
    }

    fun parseRoomUri(raw: String?): ParsedRoomQr? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null

        // Case 1: Unified v2.8 `sfr-room://host?ip=...&port=...&k=...&mode=local|shared&ssid=...&pwd=...`
        if (trimmed.startsWith("sfr-room://", ignoreCase = true)) {
            val rest = trimmed.substring(11)
            val qIdx = rest.indexOf('?')
            val query = if (qIdx >= 0) rest.substring(qIdx + 1) else return null
            val params = parseQueryParams(query)
            val ip = params["ip"]?.trim() ?: return null
            if (!isValidIpv4(ip)) return null
            val port = params["port"]?.toIntOrNull()?.takeIf { it in 1024..65535 }
                ?: Protocol.DEFAULT_SERVER_PORT
            val token = params["k"]?.trim()?.takeIf { isValidHex32(it) }?.lowercase()
            val modeLocal = (params["mode"]?.lowercase() == "local")
            val ssid = params["ssid"]?.takeIf { it.isNotEmpty() }
            val pwd = params["pwd"]?.takeIf { it.isNotEmpty() }
            return ParsedRoomQr(
                ip = ip,
                port = port,
                tokenHex = token,
                isLocalOnlyMode = modeLocal,
                ssid = ssid,
                passphrase = pwd,
                legacyAudioPrefix = false
            )
        }

        // Case 2: Backward-compatible v2.6 `sfr-audio://<ip>:<port>?k=<32hex>`
        if (trimmed.startsWith("sfr-audio://", ignoreCase = true)) {
            val rest = trimmed.substring(12)
            val qIdx = rest.indexOf('?')
            val hostPort = if (qIdx >= 0) rest.substring(0, qIdx) else rest
            val query = if (qIdx >= 0) rest.substring(qIdx + 1) else ""
            val parts = hostPort.split(':')
            val ip = parts[0].trim()
            if (!isValidIpv4(ip)) return null
            val port = if (parts.size >= 2) {
                parts[1].trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: Protocol.DEFAULT_SERVER_PORT
            } else {
                Protocol.DEFAULT_SERVER_PORT
            }
            val params = if (query.isNotEmpty()) parseQueryParams(query) else emptyMap()
            val token = params["k"]?.trim()?.takeIf { isValidHex32(it) }?.lowercase()
            return ParsedRoomQr(
                ip = ip,
                port = port,
                tokenHex = token,
                isLocalOnlyMode = false,
                ssid = null,
                passphrase = null,
                legacyAudioPrefix = true
            )
        }

        return null
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq).trim().lowercase()
            val v = pctDecode(pair.substring(eq + 1))
            map[k] = v
        }
        return map
    }

    private fun pctEncode(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun pctDecode(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (_: Throwable) {
        s
    }

    private fun isValidIpv4(ip: String): Boolean {
        if (ip.count { it == '.' } != 3) return false
        return ip.split('.').all { (it.toIntOrNull() ?: -1) in 0..255 }
    }

    private fun isValidHex32(s: String): Boolean =
        s.length == 32 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}

/**
 * Pure JVM-testable Split-Routing State Machine (SFR v2.8 Addendum 1).
 *
 * Guarantees Guest cellular 4G/5G stays untouched:
 *  - `processWideNetworkBound` is ALWAYS `false` (never hijacks global process routing).
 *  - Only SFR's local UDP & TCP sockets bind explicitly to the peer-to-peer Wi-Fi `Network` handle.
 */
class SplitRouteStateMachine {
    enum class State {
        IDLE,
        REQUESTING_LOCAL_WIFI,
        BOUND_SPLIT_ROUTE,
        RELEASED
    }

    var state: State = State.IDLE
        private set
    var activeSsid: String = ""
        private set
    var cellularInternetPreserved: Boolean = true
        private set
    val processWideNetworkBound: Boolean = false // Strictly NEVER calls bindProcessToNetwork!
    var boundSocketsCount: Int = 0
        private set

    fun beginLocalJoin(ssid: String) {
        state = State.REQUESTING_LOCAL_WIFI
        activeSsid = ssid
        cellularInternetPreserved = true
    }

    fun onLocalNetworkAvailable() {
        if (state == State.REQUESTING_LOCAL_WIFI || state == State.IDLE) {
            state = State.BOUND_SPLIT_ROUTE
            cellularInternetPreserved = true
        }
    }

    fun recordSocketBound(): Boolean {
        if (state != State.BOUND_SPLIT_ROUTE) return false
        boundSocketsCount++
        return true
    }

    fun onLeaveOrLost() {
        state = State.RELEASED
        activeSsid = ""
        boundSocketsCount = 0
        cellularInternetPreserved = true
    }
}

/**
 * Pure JVM-testable Host Policy Guard enforcing strict Local-Only isolation (SFR v2.8.1 Fix 1).
 *
 * Guarantees that when `shareInternet == false`, SFR NEVER silently falls back to binding an
 * internet-sharing System Hotspot (`ap0`/`swlan0`).
 */
object LocalOnlyPolicyGuard {

    enum class Decision {
        ALLOW_START_LOCAL_ONLY,
        ALLOW_START_SHARED_HOTSPOT,
        BLOCK_SYSTEM_HOTSPOT_CONFLICT,
        NEED_ENABLE_SYSTEM_HOTSPOT
    }

    const val CONFLICT_MSG =
        "Turn off your phone's System Hotspot first to use Local-Only mode without sharing internet"
    const val NEED_SHARED_MSG =
        "Enable your phone's System Hotspot to share internet with this room"

    fun evaluateStart(shareInternet: Boolean, systemHotspotActive: Boolean): Decision {
        return if (!shareInternet) {
            if (systemHotspotActive) Decision.BLOCK_SYSTEM_HOTSPOT_CONFLICT
            else Decision.ALLOW_START_LOCAL_ONLY
        } else {
            if (systemHotspotActive) Decision.ALLOW_START_SHARED_HOTSPOT
            else Decision.NEED_ENABLE_SYSTEM_HOTSPOT
        }
    }
}

/**
 * Host Local-Only Hotspot & Guest Split-Route Wi-Fi Controller (SFR v2.8 Addendum 1 + v2.8.1 Fix 1).
 *
 * - Host (`Share My Internet` = OFF, default): strictly starts Android `WifiManager.startLocalOnlyHotspot`
 *   (zero NAT / zero mobile data shared; reservation kept alive inside `ApexPadConnectionService`).
 *   If System Hotspot is active, aborts cleanly with conflict flag — NEVER silently binds system AP!
 * - Host (`Share My Internet` = ON): detects existing system Hotspot SoftAP or deep-links cleanly
 *   into Android Tethering settings.
 * - Guest (joining `mode=local`): requests peer Wi-Fi via `WifiNetworkSpecifier` with
 *   `removeCapability(NET_CAPABILITY_INTERNET)` and binds ONLY SFR sockets via `network.bindSocket(...)`,
 *   preserving the Guest phone's own 4G/5G mobile internet uninterrupted!
 */
class LocalHotspotManager(context: Context) {

    data class LocalHotspotInfo(
        val ssid: String,
        val passphrase: String
    )

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    val splitRouteState = SplitRouteStateMachine()

    @Volatile private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile var activeLocalHotspotInfo: LocalHotspotInfo? = null
        private set

    private var guestNetCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile var activeGuestRoomNetwork: Network? = null
        private set

    val isLocalHotspotRunning: Boolean
        get() = reservation != null

    @SuppressLint("MissingPermission")
    fun startLocalOnlyHotspot(
        onStarted: (LocalHotspotInfo) -> Unit,
        onFailed: (reason: String, isSystemHotspotConflict: Boolean) -> Unit
    ) {
        if (reservation != null && activeLocalHotspotInfo != null) {
            onStarted(activeLocalHotspotInfo!!)
            return
        }
        // Strict v2.8.1 policy: NEVER silently bind an already-running System Hotspot!
        if (hasActiveSystemHotspotInterface()) {
            DiagLog.warn("Hotspot", "Blocked Local-Only start: System Hotspot interface already active")
            onFailed(LocalOnlyPolicyGuard.CONFLICT_MSG, true)
            return
        }
        val wifiMgr = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiMgr == null) {
            onFailed("Wi-Fi service unavailable on this device", false)
            return
        }
        try {
            wifiMgr.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation?) {
                    if (res == null) {
                        onFailed("System returned empty Local-Only Hotspot reservation", false)
                        return
                    }
                    reservation = res
                    val info = extractCredentials(res)
                    activeLocalHotspotInfo = info
                    DiagLog.info("Hotspot", "Local-Only Hotspot started (SSID='${info.ssid}', zero internet shared)")
                    onStarted(info)
                }

                override fun onStopped() {
                    DiagLog.info("Hotspot", "Local-Only Hotspot stopped by system")
                    reservation = null
                    activeLocalHotspotInfo = null
                }

                override fun onFailed(reason: Int) {
                    val isConflict = (reason == ERROR_INCOMPATIBLE_MODE)
                    val msg = when (reason) {
                        ERROR_NO_CHANNEL -> "No free Wi-Fi channel for Local-Only Hotspot"
                        ERROR_INCOMPATIBLE_MODE -> LocalOnlyPolicyGuard.CONFLICT_MSG
                        ERROR_TETHERING_DISALLOWED -> "Hotspot disallowed by device policy"
                        else -> "Local-Only Hotspot unavailable (code $reason)"
                    }
                    DiagLog.warn("Hotspot", msg)
                    reservation = null
                    activeLocalHotspotInfo = null
                    onFailed(msg, isConflict)
                }
            }, mainHandler)
        } catch (se: SecurityException) {
            DiagLog.warn("Hotspot", "Missing permission for Local-Only Hotspot: ${se.message}")
            onFailed("Grant Nearby Wi-Fi permission to host Local-Only rooms", false)
        } catch (t: Throwable) {
            DiagLog.warn("Hotspot", "Local-Only Hotspot exception: ${t.message}")
            onFailed(t.message ?: "Local-Only Hotspot failed", false)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractCredentials(res: WifiManager.LocalOnlyHotspotReservation): LocalHotspotInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cfg = res.softApConfiguration
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cfg.wifiSsid?.toString()?.trim('"') ?: cfg.ssid ?: "SFR-Room"
            } else {
                cfg.ssid ?: "SFR-Room"
            }
            val pwd = cfg.passphrase ?: ""
            return LocalHotspotInfo(ssid, pwd)
        }
        val legacy = res.wifiConfiguration
        val ssid = legacy?.SSID?.trim('"') ?: "SFR-Room"
        val pwd = legacy?.preSharedKey?.trim('"') ?: ""
        return LocalHotspotInfo(ssid, pwd)
    }

    fun stopLocalOnlyHotspot() {
        try {
            reservation?.close()
        } catch (_: Throwable) {}
        reservation = null
        activeLocalHotspotInfo = null
    }

    /**
     * Guest split-route join for `mode=local` rooms (Android 10+):
     * Connects to the local peer Wi-Fi WITHOUT `NET_CAPABILITY_INTERNET` and stores the `Network`
     * strictly for SFR socket binding (never calling `bindProcessToNetwork`), preserving 4G/5G!
     */
    fun connectGuestToLocalRoom(
        ssid: String,
        passphrase: String,
        onConnected: (Network) -> Unit,
        onFailed: (reason: String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onFailed("Auto-joining Local-Only Wi-Fi requires Android 10+; connect to '$ssid' manually in Wi-Fi settings")
            return
        }
        disconnectGuestLocalRoom()
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            onFailed("ConnectivityManager unavailable")
            return
        }
        splitRouteState.beginLocalJoin(ssid)
        try {
            val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            if (passphrase.isNotEmpty()) {
                specBuilder.setWpa2Passphrase(passphrase)
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specBuilder.build())
                .build()

            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    activeGuestRoomNetwork = network
                    splitRouteState.onLocalNetworkAvailable()
                    DiagLog.info("Hotspot", "Guest split-route Wi-Fi connected to '$ssid' (4G/5G preserved)")
                    mainHandler.post { onConnected(network) }
                }

                override fun onUnavailable() {
                    activeGuestRoomNetwork = null
                    splitRouteState.onLeaveOrLost()
                    mainHandler.post { onFailed("Could not join Local-Only room '$ssid'") }
                }

                override fun onLost(network: Network) {
                    if (activeGuestRoomNetwork == network) {
                        activeGuestRoomNetwork = null
                        splitRouteState.onLeaveOrLost()
                    }
                }
            }
            guestNetCallback = cb
            cm.requestNetwork(request, cb, 15_000)
        } catch (t: Throwable) {
            splitRouteState.onLeaveOrLost()
            onFailed(t.message ?: "Failed to request Local-Only Wi-Fi")
        }
    }

    fun disconnectGuestLocalRoom() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        guestNetCallback?.let { cb ->
            try { cm?.unregisterNetworkCallback(cb) } catch (_: Throwable) {}
        }
        guestNetCallback = null
        activeGuestRoomNetwork = null
        splitRouteState.onLeaveOrLost()
    }

    /** Explicitly binds ONLY a single SFR socket to the local peer room Wi-Fi. */
    fun bindSocketToGuestRoom(socket: DatagramSocket): Boolean {
        val net = activeGuestRoomNetwork ?: return false
        return try {
            net.bindSocket(socket)
            splitRouteState.recordSocketBound()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun bindTcpSocketToGuestRoom(socket: Socket): Boolean {
        val net = activeGuestRoomNetwork ?: return false
        return try {
            net.bindSocket(socket)
            splitRouteState.recordSocketBound()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Checks whether a standard System Hotspot SoftAP interface is currently active. */
    fun hasActiveSystemHotspotInterface(): Boolean {
        val ranked = com.apexpad.client.audio.HotspotInterfaceSelector.enumerateDeviceCandidates()
        return ranked.any { c ->
            val low = c.name.lowercase()
            low.startsWith("ap") || low.startsWith("swlan") || low.startsWith("softap") ||
                low == "wlan1" || low == "wlan2" ||
                c.ipv4.startsWith("192.168.43.") || c.ipv4.startsWith("192.168.137.")
        }
    }

    fun openSystemHotspotSettings(context: Context) {
        val candidates = listOf(
            Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (_: Throwable) {}
        }
    }
}
