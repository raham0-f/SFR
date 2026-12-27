package com.apexpad.client.network

import kotlin.math.abs
import kotlin.math.min

/**
 * Zero-GC Network & RFC 3550 Jitter Profiler (v2.5 Part 3).
 *
 * - Fixed 120-sample ring buffer (ZERO allocations during live gameplay!).
 * - Computes Live / Min / Avg / P95 RTT (ms) and RFC 3550 Smoothed Jitter:
 *     J_i = J_{i-1} + (|D_i| - J_{i-1}) / 16
 * - Tracks actual TX / RX packet rate (Hz), Packet Loss %, Out-of-Order count,
 *   transport/interface info, Wi-Fi band/RSSI (graceful N/A without location perms),
 *   VPN TUN bypass status, and actionable one-line hints.
 */
class NetworkProfiler {

    class Snapshot(
        val rttHistory: FloatArray = FloatArray(RING_CAP),
        val jitterHistory: FloatArray = FloatArray(RING_CAP)
    ) {
        var sampleCount: Int = 0
        var liveRttMs: Float = 0f
        var minRttMs: Float = 0f
        var avgRttMs: Float = 0f
        var p95RttMs: Float = 0f
        var jitterMs: Float = 0f
        var txHz: Int = 0
        var rxHz: Int = 0
        var packetLossPct: Float = 0f
        var outOfOrderCount: Long = 0L
        var transportLabel: String = "Offline"
        var interfaceName: String = "N/A"
        var wifiInfoLabel: String = "N/A"
        var vpnStatusLabel: String = "None"
        var hint: String = ""

        fun formatSummary(): String = buildString {
            append("SFR Network Diagnostics\n")
            append("Transport: $transportLabel ($interfaceName) | Wi-Fi: $wifiInfoLabel | VPN: $vpnStatusLabel\n")
            append(String.format("RTT: Live %.1f ms | Min %.1f ms | Avg %.1f ms | P95 %.1f ms\n",
                liveRttMs, minRttMs, avgRttMs, p95RttMs))
            append(String.format("RFC 3550 Jitter: %.2f ms | TX: %d Hz | RX: %d Hz | Loss: %.1f%% | OOO: %d\n",
                jitterMs, txHz, rxHz, packetLossPct, outOfOrderCount))
            append("Hint: $hint")
        }
    }

    private val lock = Any()
    private val rttRing = FloatArray(RING_CAP)
    private val jitterRing = FloatArray(RING_CAP)
    private val sortScratch = FloatArray(RING_CAP)

    private var head: Int = 0
    private var count: Int = 0
    private var hasLastRtt: Boolean = false
    private var lastRttMs: Float = 0f
    private var smoothedJitterMs: Float = 0f
    private var lossPct: Float = 0f
    private var outOfOrderCount: Long = 0L

    private var txWindowCount: Int = 0
    private var rxWindowCount: Int = 0
    private var txHz: Int = 0
    private var rxHz: Int = 0
    private var rateWindowStartMs: Long = 0L

    fun reset() = synchronized(lock) {
        head = 0
        count = 0
        hasLastRtt = false
        lastRttMs = 0f
        smoothedJitterMs = 0f
        lossPct = 0f
        outOfOrderCount = 0L
        txWindowCount = 0
        rxWindowCount = 0
        txHz = 0
        rxHz = 0
        rateWindowStartMs = 0L
        rttRing.fill(0f)
        jitterRing.fill(0f)
    }

    /** Records an RTT sample (ms) & updates RFC 3550 smoothed jitter (ZERO allocations!). */
    fun recordRttSample(rttMs: Float, packetLossPct: Float) {
        if (!rttMs.isFinite() || rttMs < 0f) return
        synchronized(lock) {
            if (hasLastRtt) {
                val d = abs(rttMs - lastRttMs)
                smoothedJitterMs += (d - smoothedJitterMs) / 16f
            } else {
                hasLastRtt = true
                smoothedJitterMs = 0f
            }
            lastRttMs = rttMs
            lossPct = packetLossPct.coerceIn(0f, 100f)

            rttRing[head] = rttMs
            jitterRing[head] = smoothedJitterMs
            head = (head + 1) % RING_CAP
            if (count < RING_CAP) count++
        }
    }

    fun recordTxPacket(nowMs: Long) = synchronized(lock) {
        txWindowCount++
        updateRatesLocked(nowMs)
    }

    fun recordRxPacket(nowMs: Long) = synchronized(lock) {
        rxWindowCount++
        updateRatesLocked(nowMs)
    }

    fun recordOutOfOrder() = synchronized(lock) {
        outOfOrderCount++
    }

    private fun updateRatesLocked(nowMs: Long) {
        if (rateWindowStartMs == 0L) {
            rateWindowStartMs = nowMs
            return
        }
        val dt = nowMs - rateWindowStartMs
        if (dt >= 1000L) {
            txHz = ((txWindowCount * 1000L) / dt).toInt()
            rxHz = ((rxWindowCount * 1000L) / dt).toInt()
            txWindowCount = 0
            rxWindowCount = 0
            rateWindowStartMs = nowMs
        }
    }

    /** Populates caller-owned reusable `out` snapshot (zero allocations on refresh!). */
    fun fillSnapshot(
        out: Snapshot,
        isUsb: Boolean,
        transportLabel: String,
        interfaceName: String,
        wifiInfoLabel: String,
        vpnStatusLabel: String
    ) = synchronized(lock) {
        out.sampleCount = count
        out.liveRttMs = lastRttMs
        out.jitterMs = smoothedJitterMs
        out.txHz = txHz
        out.rxHz = rxHz
        out.packetLossPct = lossPct
        out.outOfOrderCount = outOfOrderCount
        out.transportLabel = transportLabel
        out.interfaceName = interfaceName.ifEmpty { "N/A" }
        out.wifiInfoLabel = wifiInfoLabel.ifEmpty { "N/A" }
        out.vpnStatusLabel = vpnStatusLabel.ifEmpty { "None" }

        if (count > 0) {
            val oldest = if (count == RING_CAP) head else 0
            var sum = 0f
            var mn = Float.MAX_VALUE
            for (i in 0 until count) {
                val idx = (oldest + i) % RING_CAP
                val v = rttRing[idx]
                out.rttHistory[i] = v
                out.jitterHistory[i] = jitterRing[idx]
                sortScratch[i] = v
                sum += v
                if (v < mn) mn = v
            }
            sortScratch.sort(0, count)
            val p95Idx = min(count - 1, (count * 95) / 100)
            out.minRttMs = mn
            out.avgRttMs = sum / count.toFloat()
            out.p95RttMs = sortScratch[p95Idx]
        } else {
            out.minRttMs = 0f
            out.avgRttMs = 0f
            out.p95RttMs = 0f
        }

        out.hint = when {
            count == 0 -> "Waiting for active PC link to collect RTT & jitter samples."
            lossPct > 2.0f -> "Packet loss >2% — switch to 5GHz Wi-Fi or wired USB."
            smoothedJitterMs > 4.0f && !isUsb -> "High Wi-Fi jitter detected — try 5GHz Hotspot or USB."
            vpnStatusLabel.contains("Blocked", ignoreCase = true) -> "VPN TUN blocking LAN — enable LAN Bypass or USB ADB."
            isUsb && out.p95RttMs <= 3.0f -> "Optimal wired USB link — ultra-low latency & jitter."
            else -> "Link healthy — low jitter and stable packet delivery."
        }
    }

    companion object {
        const val RING_CAP: Int = 120
    }
}
