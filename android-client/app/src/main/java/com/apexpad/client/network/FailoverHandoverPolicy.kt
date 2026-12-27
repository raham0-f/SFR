package com.apexpad.client.network

/**
 * Pure Kotlin, JVM-testable decision policy for Seamless USB <-> Wi-Fi Failover (v2.3 Part 3).
 *
 * Enforces:
 *  1. USB Unplug / Link Loss -> Fast Automatic Wi-Fi Failover (<1s) using last known Wi-Fi PC IP
 *     (or LAN broadcast fallback) while preserving the active Play Mode & clientId.
 *  2. USB Plug-In while on Wi-Fi -> Strict Make-Before-Break upgrade:
 *     the working Wi-Fi socket is NEVER closed or disturbed until the candidate USB transport
 *     completes a real verified Heartbeat ping-pong (assigned_slot in 1..4)!
 */
object FailoverHandoverPolicy {

    enum class LinkKind {
        NONE,
        WIFI_UDP,
        USB_ADB_TCP,
        USB_RNDIS_UDP
    }

    enum class Action {
        KEEP_CURRENT,
        FAILOVER_TO_WIFI_DIRECT,
        FAILOVER_TO_WIFI_DISCOVERY,
        UPGRADE_TO_USB_ADB,
        UPGRADE_TO_USB_RNDIS
    }

    data class Decision(
        val action: Action,
        val targetHost: String = "",
        val noticeBanner: String = ""
    )

    /**
     * Called when an active USB link fails (socket error, USB interface lost, or >600ms silence).
     */
    fun onUsbLinkLost(
        currentLink: LinkKind,
        lastKnownWifiHost: String,
        wifiAvailable: Boolean
    ): Decision {
        if (currentLink != LinkKind.USB_ADB_TCP && currentLink != LinkKind.USB_RNDIS_UDP) {
            return Decision(Action.KEEP_CURRENT)
        }
        if (!wifiAvailable) {
            return Decision(Action.FAILOVER_TO_WIFI_DISCOVERY, "", "Switched to Wi-Fi")
        }
        val cleaned = lastKnownWifiHost.trim()
        return if (cleaned.isNotEmpty() && !PhysicalNetworkMonitor.isLoopbackHost(cleaned)) {
            Decision(Action.FAILOVER_TO_WIFI_DIRECT, cleaned, "Switched to Wi-Fi")
        } else {
            Decision(Action.FAILOVER_TO_WIFI_DISCOVERY, "", "Switched to Wi-Fi")
        }
    }

    /**
     * Make-Before-Break check when currently connected on Wi-Fi and a USB path appears.
     * ONLY approves swapping the active socket if `usbHandshakeVerified == true`!
     */
    fun evaluateMakeBeforeBreakUsbUpgrade(
        currentLink: LinkKind,
        isCurrentLinkConnected: Boolean,
        usbAdbHandshakeVerified: Boolean,
        usbRndisVerifiedHost: String
    ): Decision {
        if (currentLink != LinkKind.WIFI_UDP || !isCurrentLinkConnected) {
            return Decision(Action.KEEP_CURRENT)
        }
        if (usbAdbHandshakeVerified) {
            return Decision(Action.UPGRADE_TO_USB_ADB, "127.0.0.1", "Upgraded to USB")
        }
        if (usbRndisVerifiedHost.isNotBlank()) {
            return Decision(Action.UPGRADE_TO_USB_RNDIS, usbRndisVerifiedHost.trim(), "Upgraded to USB")
        }
        // Probe failed or not verified -> keep working Wi-Fi untouched (zero input freeze!)
        return Decision(Action.KEEP_CURRENT)
    }
}
