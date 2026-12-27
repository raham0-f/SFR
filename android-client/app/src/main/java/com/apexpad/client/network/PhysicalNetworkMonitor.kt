package com.apexpad.client.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks active non-VPN physical Android networks (USB Ethernet/RNDIS first, then Wi-Fi)
 * alongside live TUN VPN status using ConnectivityManager.NetworkCallback (Part 6.1).
 *
 * Enables explicit `physicalNetwork.bindSocket(socket)` for LAN/USB sockets so traffic
 * bypasses Android `tun0` VPN routes whenever allowed, while STRICTLY preserving `127.0.0.1`
 * loopback untouched for VPN-immune ADB USB connections.
 */
class PhysicalNetworkMonitor(context: Context) {

    interface Listener {
        fun onPhysicalOrVpnTopologyChanged(vpnActive: Boolean)
        fun onUsbEthernetAvailable() {}
        fun onUsbEthernetLost() {}
    }

    private val cm: ConnectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val registered = AtomicBoolean(false)

    @Volatile var listener: Listener? = null
    @Volatile var ethernetNetwork: Network? = null
        private set
    @Volatile var wifiNetwork: Network? = null
        private set
    @Volatile var isVpnActive: Boolean = false
        private set
    @Volatile private var lastEthIpv4Sig: String = ""
    @Volatile private var lastWifiIpv4Sig: String = ""

    private val ethernetCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val changed = (ethernetNetwork != network)
            ethernetNetwork = network
            if (changed) {
                lastEthIpv4Sig = ipv4Signature(tryGetLinkProperties(network))
                listener?.onUsbEthernetAvailable()
                listener?.onPhysicalOrVpnTopologyChanged(isVpnActive)
            }
        }

        override fun onLost(network: Network) {
            if (ethernetNetwork == network) {
                ethernetNetwork = null
                lastEthIpv4Sig = ""
                listener?.onUsbEthernetLost()
                listener?.onPhysicalOrVpnTopologyChanged(isVpnActive)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val sig = ipv4Signature(linkProperties)
            val changed = (ethernetNetwork != network) || (sig != lastEthIpv4Sig)
            ethernetNetwork = network
            if (changed) {
                lastEthIpv4Sig = sig
                listener?.onPhysicalOrVpnTopologyChanged(isVpnActive)
            }
        }
    }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val changed = (wifiNetwork != network)
            wifiNetwork = network
            if (changed) {
                lastWifiIpv4Sig = ipv4Signature(tryGetLinkProperties(network))
                listener?.onPhysicalOrVpnTopologyChanged(isVpnActive)
            }
        }

        override fun onLost(network: Network) {
            if (wifiNetwork == network) {
                wifiNetwork = null
                lastWifiIpv4Sig = ""
                listener?.onPhysicalOrVpnTopologyChanged(isVpnActive)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            // Filter out noisy Android notification/DNS/IPv6 link-property updates when IPv4 did not change!
            val sig = ipv4Signature(linkProperties)
            val changed = (wifiNetwork != network) || (sig != lastWifiIpv4Sig)
            wifiNetwork = network
            if (changed) {
                lastWifiIpv4Sig = sig
                listener?.onPhysicalOrVpnTopologyChanged(isVpnActive)
            }
        }
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!isVpnActive) {
                isVpnActive = true
                listener?.onPhysicalOrVpnTopologyChanged(true)
            }
        }

        override fun onLost(network: Network) {
            val nowVpn = checkAnyActiveVpn()
            if (nowVpn != isVpnActive) {
                isVpnActive = nowVpn
                listener?.onPhysicalOrVpnTopologyChanged(isVpnActive)
            }
        }
    }

    fun start() {
        if (!registered.compareAndSet(false, true)) return
        isVpnActive = checkAnyActiveVpn()

        try {
            val ethReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(ethReq, ethernetCallback)
        } catch (_: Throwable) {
        }

        try {
            val wifiReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(wifiReq, wifiCallback)
        } catch (_: Throwable) {
        }

        try {
            val vpnReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(vpnReq, vpnCallback)
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        try { cm.unregisterNetworkCallback(ethernetCallback) } catch (_: Throwable) {}
        try { cm.unregisterNetworkCallback(wifiCallback) } catch (_: Throwable) {}
        try { cm.unregisterNetworkCallback(vpnCallback) } catch (_: Throwable) {}
        ethernetNetwork = null
        wifiNetwork = null
    }

    /**
     * Selects the best non-VPN physical network to bind sockets for `targetHost`.
     *
     * CRITICAL LOOPBACK EXCEPTION: Always returns `null` for `127.0.0.1` / `localhost`
     * so ADB USB reverse stays strictly on loopback `lo` (never bound to Wi-Fi!).
     */
    fun bestPhysicalNetworkFor(targetHost: String): Network? {
        if (isLoopbackHost(targetHost)) return null

        val eth = ethernetNetwork
        if (eth != null) {
            if (isOnNetworkSubnet(eth, targetHost) || DiscoveryClient.isTargetOnUsbTethering(targetHost)) {
                return eth
            }
        }
        val wifi = wifiNetwork
        if (wifi != null && isOnNetworkSubnet(wifi, targetHost)) {
            return wifi
        }
        // Fallback priority: Ethernet (USB RNDIS) first, then Wi-Fi
        return eth ?: wifi
    }

    /** Returns best physical network for LAN UDP broadcast discovery (USB Ethernet first, then Wi-Fi). */
    fun preferredDiscoveryNetwork(): Network? = ethernetNetwork ?: wifiNetwork

    private fun isOnNetworkSubnet(net: Network, targetIp: String): Boolean {
        val targetParts = targetIp.split('.')
        if (targetParts.size != 4) return false
        return try {
            val lp = cm.getLinkProperties(net) ?: return false
            for (la in lp.linkAddresses) {
                val addr = la.address as? Inet4Address ?: continue
                val localParts = addr.hostAddress?.split('.') ?: continue
                if (localParts.size == 4 &&
                    localParts[0] == targetParts[0] &&
                    localParts[1] == targetParts[1] &&
                    localParts[2] == targetParts[2]
                ) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryGetLinkProperties(net: Network): LinkProperties? = try {
        cm.getLinkProperties(net)
    } catch (_: Throwable) {
        null
    }

    private fun ipv4Signature(lp: LinkProperties?): String {
        if (lp == null) return ""
        val sb = StringBuilder(32)
        for (la in lp.linkAddresses) {
            val addr = la.address as? Inet4Address ?: continue
            val host = addr.hostAddress ?: continue
            if (sb.isNotEmpty()) sb.append(',')
            sb.append(host)
        }
        return sb.toString()
    }

    private fun checkAnyActiveVpn(): Boolean {
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        fun isLoopbackHost(host: String): Boolean {
            val h = host.trim().lowercase()
            return h == "127.0.0.1" || h == "localhost" || h == "::1"
        }
    }
}
