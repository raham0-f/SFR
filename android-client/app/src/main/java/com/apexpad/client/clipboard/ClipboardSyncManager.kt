package com.apexpad.client.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.apexpad.client.network.UdpTransportEngine
import com.apexpad.client.protocol.Protocol
import java.nio.charset.StandardCharsets

/**
 * Pure Kotlin, JVM-testable UTF-8 clipboard chunking, reassembly, URL detection, and anti-echo helpers.
 * Byte-compatible with windows-server/src/clipboard_sync.cpp.
 */
object ClipboardCodec {

    fun fnv1a64(bytes: ByteArray, length: Int = bytes.size): Long {
        var h = -3750763034362895579L // 14695981039346656037 unsigned
        val lim = length.coerceAtMost(bytes.size)
        for (i in 0 until lim) {
            h = h xor (bytes[i].toInt() and 0xFF).toLong()
            h *= 1099511628211L
        }
        return h
    }

    /** Truncates UTF-8 byte array cleanly to <= maxBytes without slicing a multi-byte character. */
    fun truncateUtf8Safe(utf8: ByteArray, maxBytes: Int = Protocol.CLIPBOARD_MAX_TOTAL_BYTES): ByteArray {
        if (utf8.size <= maxBytes) return utf8
        var cut = maxBytes
        while (cut > 0 && (utf8[cut].toInt() and 0xC0) == 0x80) {
            cut--
        }
        return utf8.copyOf(cut)
    }

    /** Detects a clean http:// or https:// URL inside copied clipboard text (for 1-tap Open URL). */
    fun extractFirstUrl(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val start = listOf(
            trimmed.indexOf("https://", ignoreCase = true),
            trimmed.indexOf("http://", ignoreCase = true)
        ).filter { it >= 0 }.minOrNull() ?: return null

        var end = start
        while (end < trimmed.length && !trimmed[end].isWhitespace()) {
            end++
        }
        val candidate = trimmed.substring(start, end).trimEnd('.', ',', ';', ')', ']', '>')
        return if (candidate.length >= 10) candidate else null
    }
}

/** Anti-echo guard preventing PC <-> Phone clipboard ping-pong loops. */
class ClipboardAntiEcho {
    private var lastInjectedHash: Long = 0L
    private var lastInjectedMs: Long = 0L
    private var hasInjected: Boolean = false

    fun markInjectedFromRemote(utf8: ByteArray, nowMs: Long) {
        lastInjectedHash = ClipboardCodec.fnv1a64(utf8)
        lastInjectedMs = nowMs
        hasInjected = true
    }

    fun shouldSuppressEcho(utf8: ByteArray, nowMs: Long): Boolean {
        if (utf8.isEmpty()) return true
        val h = ClipboardCodec.fnv1a64(utf8)
        if (hasInjected && h == lastInjectedHash && nowMs >= lastInjectedMs &&
            (nowMs - lastInjectedMs) <= ANTI_ECHO_WINDOW_MS
        ) {
            return true
        }
        return false
    }

    fun reset() {
        hasInjected = false
        lastInjectedHash = 0L
    }

    companion object {
        const val ANTI_ECHO_WINDOW_MS: Long = 2500L
    }
}

/**
 * Reassembles chunked 0x07 UTF-8 clipboard packets across multi-byte Persian/UTF-8 boundaries
 * with 64-chunk bitmask duplicate suppression and hard 64 KB total transfer cap.
 */
class ClipboardReassembler {
    private var active: Boolean = false
    private var transferId: Int = 0
    private var totalChunks: Int = 0
    private var flags: Int = 0
    private var receivedMask: Long = 0L
    private var accumulatedBytes: Int = 0
    private var hasCompletedId: Boolean = false
    private var lastCompletedId: Int = 0
    private val chunks = arrayOfNulls<ByteArray>(Protocol.CLIPBOARD_MAX_CHUNKS)

    var lastCompletedFlags: Int = 0
        private set
    var lastWasDuplicate: Boolean = false
        private set

    fun reset() {
        active = false
        transferId = 0
        totalChunks = 0
        flags = 0
        receivedMask = 0L
        accumulatedBytes = 0
        for (i in chunks.indices) chunks[i] = null
    }

    fun feedChunk(chunk: Protocol.ClipboardChunk): String? {
        lastWasDuplicate = false
        if (chunk.totalChunks <= 0 || chunk.totalChunks > Protocol.CLIPBOARD_MAX_CHUNKS) return null
        if (chunk.chunkIndex < 0 || chunk.chunkIndex >= chunk.totalChunks) return null
        if (chunk.payloadLen < 0 || chunk.payloadLen > Protocol.CLIPBOARD_MAX_CHUNK_PAYLOAD) return null

        if (hasCompletedId && chunk.transferId == lastCompletedId) {
            lastWasDuplicate = true
            return null
        }

        if (!active || chunk.transferId != transferId || chunk.totalChunks != totalChunks) {
            reset()
            active = true
            transferId = chunk.transferId
            totalChunks = chunk.totalChunks
            flags = chunk.flags
        }

        val bit = 1L shl chunk.chunkIndex
        if ((receivedMask and bit) != 0L) {
            lastWasDuplicate = true
            return null
        }

        if (accumulatedBytes + chunk.payloadLen > Protocol.CLIPBOARD_MAX_TOTAL_BYTES) {
            reset()
            return null
        }

        chunks[chunk.chunkIndex] = chunk.payload.copyOf(chunk.payloadLen)
        receivedMask = receivedMask or bit
        accumulatedBytes += chunk.payloadLen

        val fullMask = if (totalChunks == 64) -1L else ((1L shl totalChunks) - 1L)
        if (receivedMask != fullMask) return null

        val merged = ByteArray(accumulatedBytes)
        var offset = 0
        for (i in 0 until totalChunks) {
            val part = chunks[i] ?: continue
            System.arraycopy(part, 0, merged, offset, part.size)
            offset += part.size
        }

        lastCompletedFlags = flags
        hasCompletedId = true
        lastCompletedId = transferId
        reset()
        return String(merged, StandardCharsets.UTF_8)
    }
}

/**
 * Android-side Two-Way Shared Clipboard manager (PC <-> Phone) respecting Android 10+
 * clipboard privacy restrictions with anti-echo protection and URL quick-open detection.
 */
class ClipboardSyncManager(private val appContext: Context) {

    interface Listener {
        fun onPcClipboardReceived(text: String, url: String?)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val reassembler = ClipboardReassembler()
    private val antiEcho = ClipboardAntiEcho()

    @Volatile var listener: Listener? = null
    @Volatile var latestPcText: String = ""
        private set
    @Volatile var latestPcUrl: String? = null
        private set
    @Volatile var latestPcReceivedMs: Long = 0L
        private set

    /** Called directly on ApexPad-NetIO when a 0x07 chunk arrives from PC. */
    fun onIncomingChunkFromPc(chunk: Protocol.ClipboardChunk) {
        val completed = synchronized(reassembler) {
            reassembler.feedChunk(chunk)
        } ?: return

        if (completed.isEmpty()) return
        val bytes = completed.toByteArray(StandardCharsets.UTF_8)
        antiEcho.markInjectedFromRemote(bytes, SystemClock.elapsedRealtime())

        latestPcText = completed
        latestPcUrl = ClipboardCodec.extractFirstUrl(completed)
        latestPcReceivedMs = SystemClock.elapsedRealtime()

        mainHandler.post {
            writeToAndroidClipboard(completed)
            listener?.onPcClipboardReceived(completed, latestPcUrl)
        }
    }

    /** Copies the most recent PC clipboard text into Android's system clipboard on user tap. */
    fun copyLatestPcTextToAndroid(): Boolean {
        val txt = latestPcText
        if (txt.isEmpty()) return false
        return writeToAndroidClipboard(txt)
    }

    /** Reads Android's current clipboard (on explicit user tap) and sends chunked UTF-8 to PC. */
    fun sendPhoneClipboardToPc(transport: UdpTransportEngine): String? {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val text = clip.getItemAt(0).coerceToText(appContext)?.toString().orEmpty()
        if (text.isEmpty()) return null

        transport.enqueueClipboardText(text, isAutoSync = false)
        return text
    }

    private fun writeToAndroidClipboard(text: String): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return false
            cm.setPrimaryClip(ClipData.newPlainText("SFR PC", text))
            true
        } catch (_: Throwable) {
            false
        }
    }
}
