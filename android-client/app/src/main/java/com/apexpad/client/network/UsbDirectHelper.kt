package com.apexpad.client.network

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Pure JVM-testable Classifier & Helper for Tier A Zero-Driver USB Direct Link (RNDIS / CDC-NCM).
 *
 * Works out-of-the-box with ZERO ADB and ZERO WinUSB drivers:
 *  - Detects Android USB Tethering interfaces (`rndis0`, `usb0`, `ncm0`, `eth*` on USB subnet).
 *  - Strictly rejects VPN/TUN (`tun*`, `wg*`, `198.18.*`), cellular (`rmnet*`), Wi-Fi, and loopback.
 */
object UsbDirectClassifier {

    private val BLOCKED_IFACE_PREFIXES = arrayOf(
        "lo", "tun", "tap", "wg", "ppp", "rmnet", "ccmni", "v4-rmnet", "wlan", "ap", "swlan", "p2p", "dummy"
    )

    fun isUsbDirectInterface(name: String, ipv4: String): Boolean {
        if (name.isBlank() || ipv4.isBlank()) return false
        val low = name.lowercase()
        for (p in BLOCKED_IFACE_PREFIXES) {
            if (low == p || low.startsWith(p)) return false
        }
        if (ipv4.startsWith("127.") || ipv4.startsWith("169.254.") || ipv4.startsWith("0.") ||
            ipv4.startsWith("198.18.") || ipv4.startsWith("198.19.")
        ) {
            return false
        }
        return low.startsWith("rndis") ||
            low.startsWith("usb") ||
            low.startsWith("ncm") ||
            ipv4.startsWith("192.168.42.")
    }

    /** Computes standard /24 subnet gateway candidates (usually `.1` or Windows ICS `.129`/`.137`). */
    fun guessPcGatewayCandidates(localIpv4: String): List<String> {
        val parts = localIpv4.split('.')
        if (parts.size != 4) return emptyList()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
        val out = ArrayList<String>(3)
        val selfLast = parts[3].toIntOrNull() ?: -1
        for (host in intArrayOf(1, 2, 129)) {
            if (host != selfLast) out.add("$prefix$host")
        }
        return out
    }
}

object UsbDirectHelper {

    data class ActiveUsbDirectLink(
        val interfaceName: String,
        val localIpv4: String,
        val candidateGateways: List<String>
    )

    fun detectActiveUsbDirectLink(): ActiveUsbDirectLink? {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                val up = try { nif.isUp } catch (_: Throwable) { false }
                val loop = try { nif.isLoopback } catch (_: Throwable) { true }
                if (!up || loop) continue
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address as? Inet4Address ?: continue
                    val ip = addr.hostAddress ?: continue
                    if (UsbDirectClassifier.isUsbDirectInterface(nif.name, ip)) {
                        return ActiveUsbDirectLink(
                            interfaceName = nif.name,
                            localIpv4 = ip,
                            candidateGateways = UsbDirectClassifier.guessPcGatewayCandidates(ip)
                        )
                    }
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    /** Opens Android's USB Tethering / Tether Settings screen cleanly in 1 tap (zero ADB required!). */
    fun openUsbTetheringSettings(context: Context) {
        val intents = listOf(
            Intent().apply {
                component = ComponentName("com.android.settings", "com.android.settings.TetherSettings")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        for (it in intents) {
            try {
                context.startActivity(it)
                return
            } catch (_: Throwable) {}
        }
    }
}
