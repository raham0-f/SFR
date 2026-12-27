package com.apexpad.client.diag

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight 64 KB In-Memory Ring-Buffer Diagnostic & Crash Logger (SFR v2.7).
 *
 * - Strictly fixed 64 KB circular buffer in memory (zero unbounded RAM growth).
 * - Backed by a capped 256 KB rotating file (`sfr_diag.log` inside app `filesDir`).
 * - Chains `Thread.setDefaultUncaughtExceptionHandler` to record full crash stack traces
 *   before delegating cleanly to Android's system handler.
 * - Call ONLY on key diagnostic events (MediaCodec init, auth failures, failover, capability
 *   mismatches, errors) — NEVER inside hot Canvas/touch/audio loops!
 */
class DiagRingBuffer(
    val capacityBytes: Int = DEFAULT_RING_CAPACITY_BYTES
) {
    private val buf = ByteArray(capacityBytes)
    private var writePos = 0
    private var totalWritten = 0L

    @Synchronized
    fun append(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        for (b in bytes) {
            buf[writePos] = b
            writePos = (writePos + 1) % capacityBytes
            totalWritten++
        }
    }

    @Synchronized
    fun usedBytes(): Int = minOf(totalWritten, capacityBytes.toLong()).toInt()

    @Synchronized
    fun dumpText(): String {
        if (totalWritten == 0L) return ""
        if (totalWritten < capacityBytes.toLong()) {
            return String(buf, 0, totalWritten.toInt(), Charsets.UTF_8)
        }
        val out = ByteArray(capacityBytes)
        val tailLen = capacityBytes - writePos
        System.arraycopy(buf, writePos, out, 0, tailLen)
        System.arraycopy(buf, 0, out, tailLen, writePos)
        return String(out, Charsets.UTF_8)
    }

    @Synchronized
    fun clear() {
        writePos = 0
        totalWritten = 0L
    }

    companion object {
        const val DEFAULT_RING_CAPACITY_BYTES = 64 * 1024
        const val MAX_FILE_BYTES = 256 * 1024L
    }
}

object DiagLog {
    private val ring = DiagRingBuffer()
    private val fileLock = Any()
    @Volatile private var logFile: File? = null
    @Volatile private var crashHandlerInstalled = false

    fun init(context: Context) = initialize(context)

    fun initialize(context: Context) {
        val f = File(context.applicationContext.filesDir, "sfr_diag.log")
        logFile = f
        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    log("CRASH", "Uncaught on ${thread.name}: ${sw.toString().take(4096)}")
                } catch (_: Throwable) {
                }
                prev?.uncaughtException(thread, throwable)
            }
        }
    }

    fun log(category: String, message: String) {
        val ts = try {
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        } catch (_: Throwable) {
            "00:00:00.000"
        }
        val line = "[$ts] [$category] $message\n"
        ring.append(line)
        val f = logFile ?: return
        synchronized(fileLock) {
            try {
                if (f.exists() && f.length() >= DiagRingBuffer.MAX_FILE_BYTES) {
                    val prev = File(f.parentFile, "sfr_diag.log.prev")
                    if (prev.exists()) prev.delete()
                    f.renameTo(prev)
                }
                FileOutputStream(f, true).use { fos ->
                    fos.write(line.toByteArray(Charsets.UTF_8))
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun info(category: String, message: String) = log(category, message)

    fun warn(category: String, message: String) = log("WARN/$category", message)

    fun error(category: String, message: String) = log("ERR/$category", message)

    fun getLogFile(): File? = logFile

    fun dumpRingText(): String = ring.dumpText()

    fun exportToFile(dstFile: File): Boolean {
        return try {
            dstFile.parentFile?.mkdirs()
            val text = dumpText()
            FileOutputStream(dstFile, false).use { fos ->
                fos.write(text.toByteArray(Charsets.UTF_8))
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun dumpText(): String = ring.dumpText().ifEmpty { "(No diagnostic events recorded yet)" }

    fun usedBytes(): Int = ring.usedBytes()

    fun clear() {
        ring.clear()
        val f = logFile ?: return
        synchronized(fileLock) {
            try { if (f.exists()) f.delete() } catch (_: Throwable) {}
        }
    }
}
