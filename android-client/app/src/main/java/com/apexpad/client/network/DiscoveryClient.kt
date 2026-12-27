package com.apexpad.client.network

import android.net.Network
import com.apexpad.client.protocol.Protocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Zero-dependency LAN & USB Tethering (RNDIS) UDP broadcast auto-discovery client
 * plus lightweight ADB USB loopback (`127.0.0.1`) reachability probe.
 *
 * Accepts an optional physical non-VPN Android `Network` so discovery broadcasts
 * bind explicitly to `wlan0` / `rndis0` and bypass Android TUN VPN routes.
 */
object DiscoveryClient {

    /**
     * Quickly checks whether an ApexPad Windows Server is reachable via `adb reverse`
     * on loopback `127.0.0.1:port` (immune to TUN VPNs). Never binds to Wi-Fi!
     */
    fun probeAdbLoopback(port: Int = Protocol.DEFAULT_SERVER_PORT, timeoutMs: Int = 180): Boolean {
        var sock: Socket? = null
        return try {
            sock = Socket()
            sock.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            true
        } catch (_: Throwable) {
            false
        } finally {
            try { sock?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Make-Before-Break verified binary Heartbeat (0x04) probe on a temporary socket WITHOUT
     * disturbing any currently active transport connection (v2.3 Part 3).
     *
     * Returns true ONLY if the remote ApexPad server replies with a valid 16-byte HeartbeatPacket
     * carrying an assigned player slot (1..4).
     */
    fun probeVerifiedHandshake(
        host: String,
        port: Int,
        isTcp: Boolean,
        clientId: Int,
        physicalNetwork: Network? = null,
        timeoutMs: Int = 350
    ): Boolean {
        val txBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_HEARTBEAT_PACKET)
        Protocol.encodeHeartbeat(
            dst = txBuf,
            clientId = clientId,
            seqNum = 1,
            requestedEmulationMode = Protocol.EMU_MODE_KEEP,
            timestampMs = (System.nanoTime() / 1_000_000L).toInt(),
            clientRttMsX10 = 0,
            batteryInfo = Protocol.BATTERY_UNKNOWN.toByte(),
            transportFlags = Protocol.TRANSPORT_FLAG_USB
        )
        val txBytes = ByteArray(Protocol.SIZE_HEARTBEAT_PACKET)
        txBuf.get(txBytes)
        val replyHolder = Protocol.HeartbeatReply()

        if (isTcp) {
            var sock: Socket? = null
            return try {
                sock = Socket()
                sock.tcpNoDelay = true
                sock.soTimeout = timeoutMs
                sock.connect(InetSocketAddress(host, port), timeoutMs)
                sock.getOutputStream().write(txBytes)
                sock.getOutputStream().flush()

                val rxArr = ByteArray(64)
                val inp = sock.getInputStream()
                var total = 0
                val deadline = System.currentTimeMillis() + timeoutMs
                while (total < Protocol.SIZE_HEARTBEAT_PACKET && System.currentTimeMillis() < deadline) {
                    val n = inp.read(rxArr, total, rxArr.size - total)
                    if (n <= 0) break
                    total += n
                    // Scan framing in case an 8-byte HapticFeedbackPacket precedes the 16-byte Heartbeat!
                    var off = 0
                    while (off < total) {
                        val t = rxArr[off]
                        val need = TcpStreamFramer.expectedServerPacketSize(t)
                        if (need == 0) return false
                        if (off + need > total) break
                        if (t == Protocol.PACKET_TYPE_HEARTBEAT) {
                            val bb = ByteBuffer.wrap(rxArr, off, need).order(ByteOrder.LITTLE_ENDIAN)
                            if (Protocol.decodeHeartbeatReply(bb, replyHolder) &&
                                replyHolder.assignedSlot in 1..Protocol.MAX_PLAYER_SLOTS
                            ) {
                                return true
                            }
                        }
                        off += need
                    }
                }
                false
            } catch (_: Throwable) {
                false
            } finally {
                try { sock?.close() } catch (_: Throwable) {}
            }
        } else {
            var sock: DatagramSocket? = null
            return try {
                sock = DatagramSocket()
                if (physicalNetwork != null && !PhysicalNetworkMonitor.isLoopbackHost(host)) {
                    try { physicalNetwork.bindSocket(sock) } catch (_: Throwable) {}
                }
                sock.soTimeout = timeoutMs
                val addr = InetAddress.getByName(host)
                sock.send(DatagramPacket(txBytes, txBytes.size, addr, port))
                val rxArr = ByteArray(64)
                val rxPkt = DatagramPacket(rxArr, rxArr.size)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    sock.receive(rxPkt)
                    if (rxPkt.length >= Protocol.SIZE_HEARTBEAT_PACKET && rxArr[0] == Protocol.PACKET_TYPE_HEARTBEAT) {
                        val bb = ByteBuffer.wrap(rxArr, 0, rxPkt.length).order(ByteOrder.LITTLE_ENDIAN)
                        if (Protocol.decodeHeartbeatReply(bb, replyHolder) &&
                            replyHolder.assignedSlot in 1..Protocol.MAX_PLAYER_SLOTS
                        ) {
                            return true
                        }
                    }
                }
                false
            } catch (_: Throwable) {
                false
            } finally {
                try { sock?.close() } catch (_: Throwable) {}
            }
        }
    }

    /**
     * Scans local networks for running ApexPad Windows servers for up to `timeoutMs`.
     * Call on a background thread (never on the UI thread).
     */
    fun discoverServers(
        port: Int = Protocol.DEFAULT_SERVER_PORT,
        timeoutMs: Int = 850,
        physicalNetwork: Network? = null,
        usbOnly: Boolean = false
    ): List<Protocol.DiscoveredServer> {
        val found = LinkedHashMap<String, Protocol.DiscoveredServer>()
        val reqBuf = Protocol.allocateDirectLittleEndian(Protocol.SIZE_DISCOVERY_REQ_PACKET)
        Protocol.encodeDiscoveryRequest(reqBuf)
        val reqBytes = ByteArray(Protocol.SIZE_DISCOVERY_REQ_PACKET)
        reqBuf.get(reqBytes)

        val targets = collectBroadcastAddresses(usbOnly)
        if (targets.isEmpty()) return emptyList()

        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            if (physicalNetwork != null) {
                try {
                    physicalNetwork.bindSocket(socket)
                } catch (_: Throwable) {
                    // Continue unbound if OS blocks bindSocket (strict kill switch)
                }
            }
            socket.broadcast = true
            socket.soTimeout = 140

            sendBurst(socket, reqBytes, targets, port)

            val rxArr = ByteArray(128)
            val rxPacket = DatagramPacket(rxArr, rxArr.size)
            val rxByteBuf = ByteBuffer.wrap(rxArr).order(ByteOrder.LITTLE_ENDIAN)

            val deadline = System.currentTimeMillis() + timeoutMs
            var secondBurstSent = false

            while (System.currentTimeMillis() < deadline) {
                if (!secondBurstSent && (deadline - System.currentTimeMillis()) < (timeoutMs / 2)) {
                    secondBurstSent = true
                    sendBurst(socket, reqBytes, targets, port)
                }
                try {
                    socket.receive(rxPacket)
                    val senderIp = rxPacket.address?.hostAddress ?: continue
                    rxByteBuf.position(0)
                    rxByteBuf.limit(rxPacket.length)
                    val parsed = Protocol.decodeDiscoveryResponse(rxByteBuf, senderIp)
                    if (parsed != null) {
                        found[parsed.ipAddress] = parsed
                    }
                } catch (_: java.net.SocketTimeoutException) {
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { socket?.close() } catch (_: Throwable) {}
        }

        return found.values.toList()
    }

    /**
     * Detects whether the target IPv4 address belongs to an active Android USB Tethering
     * (RNDIS / NCM / USB Ethernet) interface so the HUD displays the `USB` badge.
     */
    fun isTargetOnUsbTethering(targetIp: String): Boolean {
        if (PhysicalNetworkMonitor.isLoopbackHost(targetIp)) return true
        val targetParts = targetIp.split('.')
        if (targetParts.size != 4) return false

        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val nameLower = (nif.name ?: "").lowercase()
                val isUsbIface = isUsbInterfaceName(nameLower)
                if (!isUsbIface) continue

                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address as? Inet4Address ?: continue
                    val localParts = addr.hostAddress?.split('.') ?: continue
                    if (localParts.size == 4 &&
                        localParts[0] == targetParts[0] &&
                        localParts[1] == targetParts[1] &&
                        localParts[2] == targetParts[2]
                    ) {
                        return true
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return false
    }

    fun hasActiveUsbTetheringInterface(): Boolean {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (nif.isUp && !nif.isLoopback && isUsbInterfaceName((nif.name ?: "").lowercase())) {
                    if (nif.interfaceAddresses.any { it.address is Inet4Address }) return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun isUsbInterfaceName(nameLower: String): Boolean =
        nameLower.contains("rndis") || nameLower.contains("usb") ||
            nameLower.contains("ncm") || nameLower.contains("ecm")

    private fun sendBurst(
        socket: DatagramSocket,
        payload: ByteArray,
        targets: List<InetAddress>,
        port: Int
    ) {
        for (addr in targets) {
            try {
                socket.send(DatagramPacket(payload, payload.size, addr, port))
            } catch (_: Throwable) {
            }
        }
    }

    private fun collectBroadcastAddresses(usbOnly: Boolean): List<InetAddress> {
        val list = ArrayList<InetAddress>(6)
        if (!usbOnly) {
            try {
                list.add(InetAddress.getByName("255.255.255.255"))
            } catch (_: Throwable) {
            }
        }
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val nameLower = (nif.name ?: "").lowercase()
                    // Skip VPN tun interfaces completely
                    if (nameLower.startsWith("tun") || nameLower.startsWith("ppp") || nameLower.contains("wg")) {
                        continue
                    }
                    if (usbOnly && !isUsbInterfaceName(nameLower)) continue
                    for (ia in nif.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address && !list.contains(bcast)) {
                            list.add(bcast)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }
}
