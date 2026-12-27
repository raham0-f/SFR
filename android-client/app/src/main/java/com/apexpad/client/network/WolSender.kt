package com.apexpad.client.network

import android.net.Network
import com.apexpad.client.diag.DiagLog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Zero-dependency Wake-on-LAN (WOL) Magic Packet Builder & Sender (SFR v2.7 Part 4).
 *
 * - Builds exact RFC/AMD 102-byte Magic Packet (`6 x 0xFF` + `16 x 6-byte MAC`).
 * - Binds explicitly to the physical Wi-Fi `Network` (bypassing Android VPN TUN!) and
 *   transmits 3x spaced 30 ms apart to both subnet broadcast (`x.y.z.255:9`) and `255.255.255.255:9`.
 */
object WolSender {

    const val WOL_UDP_PORT: Int = 9
    const val MAGIC_PACKET_BYTES: Int = 102

    /** Parses `AA:BB:CC:DD:EE:FF`, `AA-BB-CC-DD-EE-FF`, or `AABBCCDDEEFF` into 6 bytes (or null). */
    fun parseMacAddress(macText: String?): ByteArray? {
        if (macText.isNullOrBlank()) return null
        val hexOnly = macText.trim().replace(":", "").replace("-", "").replace(" ", "")
        if (hexOnly.length != 12) return null
        val out = ByteArray(6)
        for (i in 0 until 6) {
            val hi = Character.digit(hexOnly[i * 2], 16)
            val lo = Character.digit(hexOnly[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return if (out.all { it == 0.toByte() }) null else out
    }

    fun formatMacAddress(mac: ByteArray?): String {
        if (mac == null || mac.size != 6) return ""
        val sb = StringBuilder(17)
        for (i in 0 until 6) {
            if (i > 0) sb.append(':')
            val b = mac[i].toInt() and 0xFF
            val hi = HEX_CHARS[(b ushr 4) and 0x0F]
            val lo = HEX_CHARS[b and 0x0F]
            sb.append(hi).append(lo)
        }
        return sb.toString()
    }

    /** Constructs the exact 102-byte Wake-on-LAN Magic Packet (`6 x 0xFF` followed by `16 x MAC`). */
    fun buildMagicPacket(mac: ByteArray): ByteArray? {
        if (mac.size != 6) return null
        val pkt = ByteArray(MAGIC_PACKET_BYTES)
        for (i in 0 until 6) pkt[i] = 0xFF.toByte()
        for (rep in 0 until 16) {
            System.arraycopy(mac, 0, pkt, 6 + rep * 6, 6)
        }
        return pkt
    }

    /** Computes `/24` directed broadcast IPv4 from a saved PC LAN IP (e.g. `192.168.1.42 -> 192.168.1.255`). */
    fun computeSubnetBroadcast(lastPcIp: String?): String? {
        if (lastPcIp.isNullOrBlank()) return null
        val parts = lastPcIp.trim().split('.')
        if (parts.size != 4) return null
        val o0 = parts[0].toIntOrNull() ?: return null
        val o1 = parts[1].toIntOrNull() ?: return null
        val o2 = parts[2].toIntOrNull() ?: return null
        if (o0 !in 1..223 || o0 == 127 || o1 !in 0..255 || o2 !in 0..255) return null
        return "$o0.$o1.$o2.255"
    }

    /** Sends WOL Magic Packet 3 times over physical Wi-Fi (run on background thread!). */
    fun sendWakePacket(mac: ByteArray, lastPcIp: String?, physicalWifiNetwork: Network?): Boolean {
        val payload = buildMagicPacket(mac) ?: return false
        val targets = ArrayList<String>(2)
        computeSubnetBroadcast(lastPcIp)?.let { targets.add(it) }
        targets.add("255.255.255.255")

        var sentAny = false
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.broadcast = true
            if (physicalWifiNetwork != null) {
                try {
                    physicalWifiNetwork.bindSocket(sock)
                } catch (_: Throwable) {
                    // Fallback cleanly to default routing if OEM blocks bindSocket
                }
            }
            for (attempt in 0 until 3) {
                for (ip in targets) {
                    try {
                        val addr = InetAddress.getByName(ip)
                        sock.send(DatagramPacket(payload, payload.size, addr, WOL_UDP_PORT))
                        sentAny = true
                    } catch (_: Throwable) {}
                }
                if (attempt < 2) {
                    try { Thread.sleep(30L) } catch (_: InterruptedException) { break }
                }
            }
            DiagLog.info("WOL", "Sent Magic Packet to ${formatMacAddress(mac)} via ${targets.joinToString()}")
        } catch (e: Throwable) {
            DiagLog.warn("WOL", "Failed to send WOL Magic Packet: ${e.message}")
        } finally {
            try { sock?.close() } catch (_: Throwable) {}
        }
        return sentAny
    }

    private const val HEX_CHARS = "0123456789ABCDEF"
}
