package com.apexpad.client.network

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import com.apexpad.client.diag.DiagLog
import com.apexpad.client.protocol.Protocol
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure JVM-testable stream bridge feeding arbitrary USB Bulk InputStream/OutputStream through
 * SFR's exact zero-GC `TcpStreamFramer` (used by both live Android AOA 2.0 and JUnit mock-pipe tests!).
 */
class AoaPipeBridge(
    private val framer: TcpStreamFramer,
    private val consumer: TcpStreamFramer.FrameConsumer
) {
    private val rxBuf: ByteBuffer = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
    private val tmpRead = ByteArray(1024)

    /** Reads bytes from `input` until EOF or error, dispatching all complete SFR frames to `consumer`. */
    fun pumpUntilEof(input: InputStream, keepRunning: AtomicBoolean): Int {
        var chunksRead = 0
        rxBuf.clear()
        while (keepRunning.get()) {
            val avail = minOf(tmpRead.size, rxBuf.remaining())
            if (avail <= 0) {
                rxBuf.clear()
                continue
            }
            val n = try {
                input.read(tmpRead, 0, avail)
            } catch (_: Throwable) {
                -1
            }
            if (n <= 0) break
            chunksRead++
            rxBuf.put(tmpRead, 0, n)
            if (framer.drainCompleteFrames(rxBuf, consumer) == TcpStreamFramer.Result.DESYNC) {
                rxBuf.clear()
            }
        }
        return chunksRead
    }

    companion object {
        fun writeFrame(output: OutputStream, bytes: ByteArray, offset: Int = 0, len: Int = bytes.size): Boolean {
            return try {
                output.write(bytes, offset, len)
                output.flush()
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}

/**
 * Tier B: Native Android Open Accessory (AOA 1.0 / 2.0) Raw USB Bulk Transport (SFR v2.9 Part 3).
 *
 * Opens `UsbManager.openAccessory(accessory)` -> `ParcelFileDescriptor` -> dedicated non-blocking
 * reader/writer threads reusing `TcpStreamFramer` so ALL SFR packets work over raw USB without ADB!
 */
class UsbAccessoryEngine(context: Context) {

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private var pfd: ParcelFileDescriptor? = null
    private var readerThread: Thread? = null
    private var writerThread: Thread? = null
    private val txQueue = ArrayBlockingQueue<ByteArray>(64)

    @Volatile var isConnected: Boolean = false
        private set
    @Volatile var accessoryLabel: String = ""
        private set
    @Volatile var onStateChanged: ((connected: Boolean, label: String) -> Unit)? = null

    fun openAttachedAccessoryIfPermitted(
        accessory: UsbAccessory,
        framer: TcpStreamFramer,
        consumer: TcpStreamFramer.FrameConsumer
    ): Boolean {
        val usbMgr = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        if (!usbMgr.hasPermission(accessory)) {
            DiagLog.warn("USB-AOA", "Accessory attached without USB permission yet")
            return false
        }
        stop()

        val fd = try {
            usbMgr.openAccessory(accessory)
        } catch (t: Throwable) {
            DiagLog.warn("USB-AOA", "openAccessory failed: ${t.message}")
            null
        } ?: return false

        pfd = fd
        accessoryLabel = "${accessory.manufacturer ?: "SFR"} ${accessory.model ?: "AOA"}".trim()
        running.set(true)
        isConnected = true
        onStateChanged?.invoke(true, accessoryLabel)
        DiagLog.info("USB-AOA", "Opened USB Accessory bulk pipe: $accessoryLabel")

        val inStream = FileInputStream(fd.fileDescriptor)
        val outStream = FileOutputStream(fd.fileDescriptor)
        val bridge = AoaPipeBridge(framer, consumer)

        readerThread = Thread({
            try {
                bridge.pumpUntilEof(inStream, running)
            } finally {
                stop()
            }
        }, "SFR-AoaReader").apply {
            isDaemon = true
            start()
        }

        writerThread = Thread({
            while (running.get()) {
                val frame = try {
                    txQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                if (!AoaPipeBridge.writeFrame(outStream, frame)) {
                    break
                }
            }
        }, "SFR-AoaWriter").apply {
            isDaemon = true
            start()
        }

        return true
    }

    fun enqueueRawFrame(buf: ByteBuffer): Boolean {
        if (!isConnected || !running.get()) return false
        val len = buf.remaining()
        if (len <= 0) return false
        val copy = ByteArray(len)
        val pos = buf.position()
        for (i in 0 until len) copy[i] = buf.get(pos + i)
        if (!txQueue.offer(copy)) {
            txQueue.poll()
            txQueue.offer(copy)
        }
        return true
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        isConnected = false
        txQueue.clear()
        writerThread?.interrupt()
        try { pfd?.close() } catch (_: Throwable) {}
        pfd = null
        readerThread = null
        writerThread = null
        if (wasRunning) {
            onStateChanged?.invoke(false, "")
        }
    }

    companion object {
        const val EXPECTED_MANUFACTURER = "SFR"
        const val EXPECTED_MODEL = "SFR-Link"

        fun matchesSfrAccessory(accessory: UsbAccessory?): Boolean {
            if (accessory == null) return false
            return EXPECTED_MANUFACTURER.equals(accessory.manufacturer, ignoreCase = true) &&
                EXPECTED_MODEL.equals(accessory.model, ignoreCase = true)
        }
    }
}
