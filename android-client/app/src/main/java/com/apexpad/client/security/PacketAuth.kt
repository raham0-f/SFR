package com.apexpad.client.security

import android.content.Context
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.protocol.Protocol
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Zero-Dependency SipHash-2-4 (64-bit MAC) + 64-Packet Anti-Replay Window +
 * Persistent Device Identity & Pairing Key Store (v2.5 Part 1).
 *
 * Exact byte-for-byte mirror of windows-server/src/packet_auth.cpp:
 *  - ZERO heap allocations in hot wrap/unwrap paths (operates directly on ByteBuffers).
 *  - ~2 microseconds per packet on mobile ARM CPUs.
 */
object PacketAuth {

    private fun rotl64(x: Long, b: Int): Long = (x shl b) or (x ushr (64 - b))

    private fun loadLe64(b: ByteArray, off: Int): Long {
        return (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24) or
            ((b[off + 4].toLong() and 0xFFL) shl 32) or
            ((b[off + 5].toLong() and 0xFFL) shl 40) or
            ((b[off + 6].toLong() and 0xFFL) shl 48) or
            ((b[off + 7].toLong() and 0xFFL) shl 56)
    }

    private fun loadLe64Buf(buf: ByteBuffer, off: Int): Long {
        return (buf.get(off).toLong() and 0xFFL) or
            ((buf.get(off + 1).toLong() and 0xFFL) shl 8) or
            ((buf.get(off + 2).toLong() and 0xFFL) shl 16) or
            ((buf.get(off + 3).toLong() and 0xFFL) shl 24) or
            ((buf.get(off + 4).toLong() and 0xFFL) shl 32) or
            ((buf.get(off + 5).toLong() and 0xFFL) shl 40) or
            ((buf.get(off + 6).toLong() and 0xFFL) shl 48) or
            ((buf.get(off + 7).toLong() and 0xFFL) shl 56)
    }

    /** Reference SipHash-2-4 over ByteArray slice (matches windows-server/src/packet_auth.cpp). */
    fun sipHash24(key16: ByteArray, data: ByteArray, offset: Int = 0, len: Int = data.size - offset): Long {
        val k0 = loadLe64(key16, 0)
        val k1 = loadLe64(key16, 8)
        var v0 = 0x736f6d6570736575L xor k0
        var v1 = 0x646f72616e646f6dL xor k1
        var v2 = 0x6c7967656e657261L xor k0
        var v3 = 0x7465646279746573L xor k1

        val blocks = len ushr 3
        for (i in 0 until blocks) {
            val m = loadLe64(data, offset + (i shl 3))
            v3 = v3 xor m
            // 2 c-rounds
            v0 += v1; v1 = rotl64(v1, 13); v1 = v1 xor v0; v0 = rotl64(v0, 32)
            v2 += v3; v3 = rotl64(v3, 16); v3 = v3 xor v2
            v0 += v3; v3 = rotl64(v3, 21); v3 = v3 xor v0
            v2 += v1; v1 = rotl64(v1, 17); v1 = v1 xor v2; v2 = rotl64(v2, 32)
            v0 += v1; v1 = rotl64(v1, 13); v1 = v1 xor v0; v0 = rotl64(v0, 32)
            v2 += v3; v3 = rotl64(v3, 16); v3 = v3 xor v2
            v0 += v3; v3 = rotl64(v3, 21); v3 = v3 xor v0
            v2 += v1; v1 = rotl64(v1, 17); v1 = v1 xor v2; v2 = rotl64(v2, 32)
            v0 = v0 xor m
        }

        var b = (len.toLong() and 0xFFL) shl 56
        val tail = offset + (blocks shl 3)
        val rem = len and 7
        if (rem >= 7) b = b or ((data[tail + 6].toLong() and 0xFFL) shl 48)
        if (rem >= 6) b = b or ((data[tail + 5].toLong() and 0xFFL) shl 40)
        if (rem >= 5) b = b or ((data[tail + 4].toLong() and 0xFFL) shl 32)
        if (rem >= 4) b = b or ((data[tail + 3].toLong() and 0xFFL) shl 24)
        if (rem >= 3) b = b or ((data[tail + 2].toLong() and 0xFFL) shl 16)
        if (rem >= 2) b = b or ((data[tail + 1].toLong() and 0xFFL) shl 8)
        if (rem >= 1) b = b or (data[tail].toLong() and 0xFFL)

        v3 = v3 xor b
        for (r in 0 until 2) {
            v0 += v1; v1 = rotl64(v1, 13); v1 = v1 xor v0; v0 = rotl64(v0, 32)
            v2 += v3; v3 = rotl64(v3, 16); v3 = v3 xor v2
            v0 += v3; v3 = rotl64(v3, 21); v3 = v3 xor v0
            v2 += v1; v1 = rotl64(v1, 17); v1 = v1 xor v2; v2 = rotl64(v2, 32)
        }
        v0 = v0 xor b

        v2 = v2 xor 0xFFL
        for (r in 0 until 4) {
            v0 += v1; v1 = rotl64(v1, 13); v1 = v1 xor v0; v0 = rotl64(v0, 32)
            v2 += v3; v3 = rotl64(v3, 16); v3 = v3 xor v2
            v0 += v3; v3 = rotl64(v3, 21); v3 = v3 xor v0
            v2 += v1; v1 = rotl64(v1, 17); v1 = v1 xor v2; v2 = rotl64(v2, 32)
        }
        return v0 xor v1 xor v2 xor v3
    }

    /** Zero-GC SipHash-2-4 directly over a direct ByteBuffer slice `[offset .. offset + len)`. */
    fun sipHash24Buffer(key16: ByteArray, buf: ByteBuffer, offset: Int, len: Int): Long {
        val k0 = loadLe64(key16, 0)
        val k1 = loadLe64(key16, 8)
        var v0 = 0x736f6d6570736575L xor k0
        var v1 = 0x646f72616e646f6dL xor k1
        var v2 = 0x6c7967656e657261L xor k0
        var v3 = 0x7465646279746573L xor k1

        val blocks = len ushr 3
        for (i in 0 until blocks) {
            val m = loadLe64Buf(buf, offset + (i shl 3))
            v3 = v3 xor m
            for (r in 0 until 2) {
                v0 += v1; v1 = rotl64(v1, 13); v1 = v1 xor v0; v0 = rotl64(v0, 32)
                v2 += v3; v3 = rotl64(v3, 16); v3 = v3 xor v2
                v0 += v3; v3 = rotl64(v3, 21); v3 = v3 xor v0
                v2 += v1; v1 = rotl64(v1, 17); v1 = v1 xor v2; v2 = rotl64(v2, 32)
            }
            v0 = v0 xor m
        }

        var b = (len.toLong() and 0xFFL) shl 56
        val tail = offset + (blocks shl 3)
        val rem = len and 7
        if (rem >= 7) b = b or ((buf.get(tail + 6).toLong() and 0xFFL) shl 48)
        if (rem >= 6) b = b or ((buf.get(tail + 5).toLong() and 0xFFL) shl 40)
        if (rem >= 5) b = b or ((buf.get(tail + 4).toLong() and 0xFFL) shl 32)
        if (rem >= 4) b = b or ((buf.get(tail + 3).toLong() and 0xFFL) shl 24)
        if (rem >= 3) b = b or ((buf.get(tail + 2).toLong() and 0xFFL) shl 16)
        if (rem >= 2) b = b or ((buf.get(tail + 1).toLong() and 0xFFL) shl 8)
        if (rem >= 1) b = b or (buf.get(tail).toLong() and 0xFFL)

        v3 = v3 xor b
        for (r in 0 until 2) {
            v0 += v1; v1 = rotl64(v1, 13); v1 = v1 xor v0; v0 = rotl64(v0, 32)
            v2 += v3; v3 = rotl64(v3, 16); v3 = v3 xor v2
            v0 += v3; v3 = rotl64(v3, 21); v3 = v3 xor v0
            v2 += v1; v1 = rotl64(v1, 17); v1 = v1 xor v2; v2 = rotl64(v2, 32)
        }
        v0 = v0 xor b

        v2 = v2 xor 0xFFL
        for (r in 0 until 4) {
            v0 += v1; v1 = rotl64(v1, 13); v1 = v1 xor v0; v0 = rotl64(v0, 32)
            v2 += v3; v3 = rotl64(v3, 16); v3 = v3 xor v2
            v0 += v3; v3 = rotl64(v3, 21); v3 = v3 xor v0
            v2 += v1; v1 = rotl64(v1, 17); v1 = v1 xor v2; v2 = rotl64(v2, 32)
        }
        return v0 xor v1 xor v2 xor v3
    }

    /** Zero-GC wrapper: wraps flipped `innerBuf` into `dstBuf` as `0xAA` AuthEnvelope (8B hdr + inner + 8B tag). */
    fun wrapBuffer(
        key16: ByteArray,
        clientId: Int,
        counter: Int,
        innerBuf: ByteBuffer,
        dstBuf: ByteBuffer
    ): Boolean {
        val innerLen = innerBuf.remaining()
        if (innerLen <= 0 || innerLen > Protocol.AUTH_MAX_INNER_BYTES) return false
        val total = Protocol.SIZE_AUTH_ENVELOPE_HEADER + innerLen + Protocol.SIZE_AUTH_TAG_BYTES
        if (dstBuf.capacity() < total) return false

        dstBuf.clear()
        dstBuf.put(Protocol.PACKET_TYPE_AUTH_ENVELOPE)
        dstBuf.put((clientId and 0xFF).toByte())
        dstBuf.putShort((innerLen and 0xFFFF).toShort())
        dstBuf.putInt(counter)
        val savedPos = innerBuf.position()
        dstBuf.put(innerBuf)
        innerBuf.position(savedPos)

        val tag = sipHash24Buffer(key16, dstBuf, 0, Protocol.SIZE_AUTH_ENVELOPE_HEADER + innerLen)
        dstBuf.putLong(tag)
        dstBuf.flip()
        return true
    }

    /** Zero-GC verifier: validates `0xAA` frame at `srcBuf.position()` and returns innerLen (>0) or -1 if invalid. */
    fun verifyBuffer(
        key16: ByteArray,
        srcBuf: ByteBuffer,
        outCounterHolder: IntArray
    ): Int {
        val start = srcBuf.position()
        val rem = srcBuf.remaining()
        val overhead = Protocol.SIZE_AUTH_ENVELOPE_HEADER + Protocol.SIZE_AUTH_TAG_BYTES
        if (rem < overhead + 1) return -1
        if (srcBuf.get(start) != Protocol.PACKET_TYPE_AUTH_ENVELOPE) return -1
        val innerLen = srcBuf.getShort(start + 2).toInt() and 0xFFFF
        if (innerLen <= 0 || innerLen > Protocol.AUTH_MAX_INNER_BYTES) return -1
        if (rem < overhead + innerLen) return -1

        val expectedTag = sipHash24Buffer(key16, srcBuf, start, Protocol.SIZE_AUTH_ENVELOPE_HEADER + innerLen)
        val receivedTag = srcBuf.getLong(start + Protocol.SIZE_AUTH_ENVELOPE_HEADER + innerLen)
        if (expectedTag != receivedTag) return -1

        if (outCounterHolder.isNotEmpty()) {
            outCounterHolder[0] = srcBuf.getInt(start + 4)
        }
        return innerLen
    }

    /** Computes 8-byte re-auth proof matching C++ `PacketAuthManager::computeReauthProof`. */
    fun computeReauthProof(key16: ByteArray, deviceId16: ByteArray, seqNum: Int): Long {
        val msg = ByteArray(18)
        System.arraycopy(deviceId16, 0, msg, 0, 16)
        msg[16] = (seqNum and 0xFF).toByte()
        msg[17] = ((seqNum ushr 8) and 0xFF).toByte()
        return sipHash24(key16, msg, 0, 18)
    }

    fun writeLe64(dst: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) dst[off + i] = ((v ushr (i * 8)) and 0xFFL).toByte()
    }

    fun bytesToHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(hexChars[v ushr 4])
            sb.append(hexChars[v and 0x0F])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String, expectedLen: Int): ByteArray? {
        if (hex.length != expectedLen * 2) return null
        val out = ByteArray(expectedLen)
        fun nib(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> 10 + (c - 'a')
            in 'A'..'F' -> 10 + (c - 'A')
            else -> -1
        }
        for (i in 0 until expectedLen) {
            val hi = nib(hex[i * 2])
            val lo = nib(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

/** 64-packet sliding anti-replay bitmap (O(1), zero heap allocations). */
class ReplayWindow64 {
    private var initialized: Boolean = false
    private var highest: Long = 0L
    private var bitmap: Long = 0L

    fun reset() {
        initialized = false
        highest = 0L
        bitmap = 0L
    }

    fun checkAndAccept(counterUnsigned32: Int): Boolean {
        val c = counterUnsigned32.toLong() and 0xFFFFFFFFL
        if (c == 0L) return false
        if (!initialized) {
            initialized = true
            highest = c
            bitmap = 1L
            return true
        }
        if (c > highest) {
            val shift = (c - highest).toInt()
            bitmap = if (shift >= 64) 1L else (bitmap shl shift) or 1L
            highest = c
            return true
        }
        val diff = (highest - c).toInt()
        if (diff >= 64) return false
        val bit = 1L shl diff
        if ((bitmap and bit) != 0L) return false
        bitmap = bitmap or bit
        return true
    }
}

/**
 * Persistent Android Device ID (128-bit SecureRandom UUID) & Paired PC Shared Key store.
 */
object DeviceIdentityStore {
    private const val KEY_DEVICE_ID_HEX = "auth_device_id_hex"
    private const val KEY_SHARED_KEY_HEX = "auth_shared_key_hex"

    @Volatile private var cachedDeviceId: ByteArray? = null
    @Volatile private var cachedSharedKey: ByteArray? = null

    fun getOrCreateDeviceId(context: Context): ByteArray {
        cachedDeviceId?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_DEVICE_ID_HEX, null)
        val parsed = saved?.let { PacketAuth.hexToBytes(it, 16) }
        if (parsed != null) {
            cachedDeviceId = parsed
            return parsed
        }
        val fresh = ByteArray(16)
        SecureRandom().nextBytes(fresh)
        prefs.edit().putString(KEY_DEVICE_ID_HEX, PacketAuth.bytesToHex(fresh)).apply()
        cachedDeviceId = fresh
        return fresh
    }

    fun loadSharedKey(context: Context): ByteArray? {
        cachedSharedKey?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SHARED_KEY_HEX, null) ?: return null
        val parsed = PacketAuth.hexToBytes(saved, 16)
        cachedSharedKey = parsed
        return parsed
    }

    fun saveSharedKey(context: Context, key16: ByteArray) {
        if (key16.size != 16) return
        val copy = key16.copyOf()
        cachedSharedKey = copy
        val prefs = context.applicationContext.getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SHARED_KEY_HEX, PacketAuth.bytesToHex(copy)).apply()
    }

    fun clearSharedKey(context: Context) {
        cachedSharedKey = null
        val prefs = context.applicationContext.getSharedPreferences(ApexPadRuntime.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_SHARED_KEY_HEX).apply()
    }
}
