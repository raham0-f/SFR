package com.apexpad.client.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.apexpad.client.diag.DiagLog
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexTheme
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure JVM-testable chunked H.264 Annex-B frame reassembler for Smart Window Mirror (`0x19`).
 * Pre-allocates a single 256 KB contiguous buffer (ZERO per-frame heap allocation!).
 */
class MirrorFrameReassembler(maxFrameBytes: Int = 256 * 1024) {

    class CompletedFrame(
        val buffer: ByteArray,
        var length: Int = 0,
        var frameId: Int = 0,
        var width: Int = 0,
        var height: Int = 0,
        var flags: Int = 0,
        var timestampMs: Int = 0
    )

    private val assemblyBuf = ByteArray(maxFrameBytes)
    private val chunkReceived = BooleanArray(MAX_CHUNKS)
    private val chunkLengths = IntArray(MAX_CHUNKS)
    private var currentFrameId: Int = -1
    private var expectedChunks: Int = 0
    private var receivedCount: Int = 0
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var currentFlags: Int = 0
    private var currentTsMs: Int = 0

    var droppedFramesCount: Long = 0L
        private set
    var needsIdrKeyframe: Boolean = false
        private set

    val completedFrame = CompletedFrame(assemblyBuf)

    fun reset() {
        currentFrameId = -1
        expectedChunks = 0
        receivedCount = 0
        needsIdrKeyframe = false
    }

    /**
     * Feeds one `0x19` chunk. Returns `true` when all chunks of `frameId` are assembled
     * cleanly into `completedFrame` (valid until the next call to `feedChunk`).
     */
    fun feedChunk(
        frameId: Int,
        chunkIndex: Int,
        totalChunks: Int,
        width: Int,
        height: Int,
        flags: Int,
        timestampMs: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLen: Int
    ): Boolean {
        if (totalChunks <= 0 || totalChunks > MAX_CHUNKS) return false
        if (chunkIndex < 0 || chunkIndex >= totalChunks) return false
        if (payloadLen <= 0 || payloadLen > Protocol.MIRROR_MAX_CHUNK_PAYLOAD) return false
        if (payloadOffset < 0 || payloadOffset + payloadLen > payload.size) return false

        if (frameId != currentFrameId) {
            if (currentFrameId >= 0 && receivedCount in 1 until expectedChunks) {
                droppedFramesCount++
                needsIdrKeyframe = true
            }
            currentFrameId = frameId
            expectedChunks = totalChunks
            receivedCount = 0
            currentWidth = width
            currentHeight = height
            currentFlags = flags
            currentTsMs = timestampMs
            for (i in 0 until totalChunks) {
                chunkReceived[i] = false
                chunkLengths[i] = 0
            }
        }

        if (totalChunks != expectedChunks) return false
        if (chunkReceived[chunkIndex]) return false

        val dstOffset = chunkIndex * Protocol.MIRROR_MAX_CHUNK_PAYLOAD
        if (dstOffset + payloadLen > assemblyBuf.size) return false

        System.arraycopy(payload, payloadOffset, assemblyBuf, dstOffset, payloadLen)
        chunkReceived[chunkIndex] = true
        chunkLengths[chunkIndex] = payloadLen
        currentFlags = currentFlags or flags
        receivedCount++

        if (receivedCount == expectedChunks) {
            var totalLen = 0
            for (i in 0 until expectedChunks) {
                totalLen += chunkLengths[i]
            }
            // Note: all non-final chunks are exact MIRROR_MAX_CHUNK_PAYLOAD (1400 B), so layout is already contiguous!
            // Compact defensively only if an earlier chunk was shorter than max.
            var writePos = 0
            for (i in 0 until expectedChunks) {
                val srcPos = i * Protocol.MIRROR_MAX_CHUNK_PAYLOAD
                val len = chunkLengths[i]
                if (writePos != srcPos) {
                    System.arraycopy(assemblyBuf, srcPos, assemblyBuf, writePos, len)
                }
                writePos += len
            }
            completedFrame.length = writePos
            completedFrame.frameId = currentFrameId
            completedFrame.width = currentWidth
            completedFrame.height = currentHeight
            completedFrame.flags = currentFlags
            completedFrame.timestampMs = currentTsMs
            if ((currentFlags and Protocol.MIRROR_FRAME_FLAG_IDR) != 0) {
                needsIdrKeyframe = false
            }
            currentFrameId = -1
            receivedCount = 0
            return true
        }
        return false
    }

    companion object {
        const val MAX_CHUNKS = 256
    }
}

/**
 * Pure JVM-testable Aspect-Ratio Letterbox Touch Coordinate Mapper.
 * Maps a raw SurfaceView touch `(touchX, touchY)` cleanly to normalized `(0..65535, 0..65535)`
 * inside the centered letterboxed video rect without distortion.
 */
object LetterboxTouchMapper {

    data class NormalizedPoint(val normX: Int, val normY: Int)

    fun mapTouchToNormalized(
        touchX: Float,
        touchY: Float,
        viewWidth: Float,
        viewHeight: Float,
        videoWidth: Int,
        videoHeight: Int
    ): NormalizedPoint? {
        if (viewWidth <= 1f || viewHeight <= 1f || videoWidth <= 0 || videoHeight <= 0) return null
        val viewAspect = viewWidth / viewHeight
        val vidAspect = videoWidth.toFloat() / videoHeight.toFloat()

        val dstW: Float
        val dstH: Float
        val offX: Float
        val offY: Float
        if (vidAspect >= viewAspect) {
            dstW = viewWidth
            dstH = viewWidth / vidAspect
            offX = 0f
            offY = (viewHeight - dstH) * 0.5f
        } else {
            dstH = viewHeight
            dstW = viewHeight * vidAspect
            offX = (viewWidth - dstW) * 0.5f
            offY = 0f
        }

        if (dstW <= 1f || dstH <= 1f) return null
        val u = ((touchX - offX) / dstW).coerceIn(0f, 1f)
        val v = ((touchY - offY) / dstH).coerceIn(0f, 1f)
        return NormalizedPoint(
            normX = (u * 65535f).roundToInt().coerceIn(0, 65535),
            normY = (v * 65535f).roundToInt().coerceIn(0, 65535)
        )
    }
}

/**
 * Smart Window Mirror View (SFR v2.7 Part 2 — Single-Window Hardware H.264 Stream + Touch).
 *
 * - Hardware-accelerated `MediaCodec` (`video/avc`) rendering zero-copy straight onto `SurfaceView`.
 * - Single-finger tap/drag & two-finger scroll forwarded directly into target Windows window rect (`0x18`).
 * - Monochrome + Turquoise overlay bar: Pick Window, FPS (`15/24/30`), IDR Refresh, Stop Mirror.
 */
class WindowMirrorView(
    context: Context,
    private val callbacks: Callbacks
) : FrameLayout(context) {

    interface Callbacks {
        fun onSendMirrorControl(
            command: Byte,
            actionOrFps: Int = 0,
            param1: Int = 0,
            param2: Int = 0,
            scrollDelta: Int = 0,
            hwndHash: Long = 0L
        )
        fun isModeLocked(): Boolean
        fun onDialogStateChanged(open: Boolean)
    }

    data class RemoteWindowEntry(
        val hwndHash: Long,
        val title: String,
        val widthHint: Int
    )

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reassembler = MirrorFrameReassembler()

    private val surfaceView: SurfaceView
    private val statusOverlay: TextView
    private val controlsBar: LinearLayout
    private val btnPickWindow: Button
    private val btnFpsToggle: Button
    private val btnRefreshIdr: Button
    private val btnStopMirror: Button

    @Volatile private var activeSurface: Surface? = null
    private val codecLock = Any()
    private var decoder: MediaCodec? = null
    private var configuredW: Int = 0
    private var configuredH: Int = 0
    private var waitingForFirstIdr: Boolean = true
    private var lastIdrRequestMs: Long = 0L

    private var videoW: Int = 0
    private var videoH: Int = 0
    private var selectedFps: Int = 24
    private var currentHwndHash: Long = 0L
    private var currentTitle: String = ""
    private var mirrorActive: Boolean = false

    private val discoveredWindows = ArrayList<RemoteWindowEntry>()
    private var twoFingerScrollActive = false
    private var lastScrollY = 0f

    init {
        setBackgroundColor(Color.BLACK)

        surfaceView = SurfaceView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    activeSurface = holder.surface
                    if (mirrorActive) {
                        callbacks.onSendMirrorControl(Protocol.MIRROR_CMD_REQUEST_KEYFRAME)
                    }
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    activeSurface = holder.surface
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    activeSurface = null
                    releaseDecoder()
                }
            })
        }
        addView(surfaceView)

        statusOverlay = TextView(context).apply {
            text = "Tap 'Pick Window' below (or choose Window Mirror on PC) to stream one app"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(ApexTheme.current.textSecondary)
            setPadding(dp(20), dp(14), dp(20), dp(14))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        addView(statusOverlay)

        controlsBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(8))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }

        btnPickWindow = makeBarBtn("Pick Window") {
            if (!callbacks.isModeLocked()) {
                discoveredWindows.clear()
                callbacks.onSendMirrorControl(Protocol.MIRROR_CMD_LIST_WINDOWS)
                statusOverlay.text = "Loading open PC windows..."
                statusOverlay.visibility = View.VISIBLE
                mainHandler.postDelayed({ showWindowPickerDialog() }, 320L)
            }
        }
        btnFpsToggle = makeBarBtn("24 FPS") {
            if (!callbacks.isModeLocked()) {
                selectedFps = when (selectedFps) {
                    15 -> 24
                    24 -> 30
                    else -> 15
                }
                btnFpsToggle.text = "$selectedFps FPS"
                if (mirrorActive && currentHwndHash != 0L) {
                    callbacks.onSendMirrorControl(
                        command = Protocol.MIRROR_CMD_START_MIRROR,
                        actionOrFps = selectedFps,
                        param1 = 720,
                        param2 = if (selectedFps >= 30) 2400 else 1800,
                        hwndHash = currentHwndHash
                    )
                }
            }
        }
        btnRefreshIdr = makeBarBtn("Sync Frame") {
            waitingForFirstIdr = true
            callbacks.onSendMirrorControl(Protocol.MIRROR_CMD_REQUEST_KEYFRAME)
        }
        btnStopMirror = makeBarBtn("Stop", isLast = true) {
            if (!callbacks.isModeLocked()) {
                stopLocalMirror(notifyPc = true)
            }
        }

        controlsBar.addView(btnPickWindow)
        controlsBar.addView(btnFpsToggle)
        controlsBar.addView(btnRefreshIdr)
        controlsBar.addView(btnStopMirror)
        addView(controlsBar)

        surfaceView.setOnTouchListener { v, ev -> handleSurfaceTouch(v, ev) }
        applyTheme()
    }

    fun applyTheme() {
        val pal = ApexTheme.current
        controlsBar.setBackgroundColor(Color.argb(215, Color.red(pal.card), Color.green(pal.card), Color.blue(pal.card)))
        statusOverlay.setTextColor(pal.textSecondary)
        styleBtn(btnPickWindow, pal.accent, pal.accent, pal.onAccent)
        styleBtn(btnFpsToggle, pal.cardSub, pal.border, pal.textPrimary)
        styleBtn(btnRefreshIdr, pal.cardSub, pal.border, pal.textPrimary)
        styleBtn(btnStopMirror, pal.cardSub, pal.alertCrimson, pal.alertCrimson)
    }

    fun onEnterMirrorMode() {
        discoveredWindows.clear()
        callbacks.onSendMirrorControl(Protocol.MIRROR_CMD_LIST_WINDOWS)
    }

    fun stopLocalMirror(notifyPc: Boolean) {
        if (notifyPc && mirrorActive) {
            callbacks.onSendMirrorControl(Protocol.MIRROR_CMD_STOP_MIRROR)
        }
        mirrorActive = false
        videoW = 0
        videoH = 0
        currentTitle = ""
        reassembler.reset()
        releaseDecoder()
        mainHandler.post {
            statusOverlay.text = "Window Mirror stopped — tap 'Pick Window' to start"
            statusOverlay.visibility = View.VISIBLE
        }
    }

    /** Called from network thread on `0x18` control packet from Windows. */
    fun onMirrorControlReceived(ctrl: Protocol.MirrorControl) {
        when (ctrl.command) {
            Protocol.MIRROR_CMD_WINDOW_ENTRY -> {
                mainHandler.post {
                    if (ctrl.actionOrFps == 0) discoveredWindows.clear()
                    if (ctrl.hwndHash != 0L) {
                        discoveredWindows.add(
                            RemoteWindowEntry(
                                hwndHash = ctrl.hwndHash,
                                title = ctrl.label.ifBlank { "Window #${ctrl.actionOrFps + 1}" },
                                widthHint = ctrl.param2
                            )
                        )
                    }
                }
            }
            Protocol.MIRROR_CMD_STATUS -> {
                val active = (ctrl.scrollDelta != 0)
                mirrorActive = active
                if (active) {
                    currentHwndHash = ctrl.hwndHash
                    currentTitle = ctrl.label
                    if (ctrl.actionOrFps in 10..60) selectedFps = ctrl.actionOrFps
                } else {
                    releaseDecoder()
                }
                mainHandler.post {
                    btnFpsToggle.text = "$selectedFps FPS"
                    if (active) {
                        statusOverlay.text = "Connecting H.264 stream: ${currentTitle.ifBlank { "PC Window" }}..."
                        statusOverlay.visibility = View.VISIBLE
                    } else {
                        statusOverlay.text = "Mirror idle — tap 'Pick Window' to stream one app"
                        statusOverlay.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    /** Called directly from network thread on `0x19` chunked H.264 packet (zero-GC!). */
    fun onMirrorFrameChunkReceived(chunk: Protocol.MirrorFrameChunk) {
        val ready = reassembler.feedChunk(
            frameId = chunk.frameId.toInt(),
            chunkIndex = chunk.chunkIndex,
            totalChunks = chunk.totalChunks,
            width = chunk.width,
            height = chunk.height,
            flags = chunk.flags,
            timestampMs = chunk.timestampMs.toInt(),
            payload = chunk.payload,
            payloadOffset = 0,
            payloadLen = chunk.payloadLen
        )

        if (reassembler.needsIdrKeyframe) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastIdrRequestMs >= 650L) {
                lastIdrRequestMs = nowMs
                callbacks.onSendMirrorControl(Protocol.MIRROR_CMD_REQUEST_KEYFRAME)
            }
        }
        if (!ready) return

        val f = reassembler.completedFrame
        if (f.length <= 0 || f.width <= 0 || f.height <= 0) return
        val isIdr = (f.flags and Protocol.MIRROR_FRAME_FLAG_IDR) != 0
        val isSpsPps = (f.flags and Protocol.MIRROR_FRAME_FLAG_SPS_PPS) != 0

        if (waitingForFirstIdr && !isIdr && !isSpsPps) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastIdrRequestMs >= 500L) {
                lastIdrRequestMs = nowMs
                callbacks.onSendMirrorControl(Protocol.MIRROR_CMD_REQUEST_KEYFRAME)
            }
            return
        }

        decodeAnnexBFrame(f.buffer, f.length, f.width, f.height, isIdr, isSpsPps, f.timestampMs)
    }

    private fun decodeAnnexBFrame(
        data: ByteArray,
        length: Int,
        w: Int,
        h: Int,
        isIdr: Boolean,
        isSpsPps: Boolean,
        timestampMs: Int
    ) {
        val surface = activeSurface ?: return
        if (!surface.isValid) return

        synchronized(codecLock) {
            if (decoder == null || configuredW != w || configuredH != h) {
                releaseDecoderLocked()
                try {
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
                    fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    mc.configure(fmt, surface, null, 0)
                    mc.start()
                    decoder = mc
                    configuredW = w
                    configuredH = h
                    videoW = w
                    videoH = h
                    mirrorActive = true
                    mainHandler.post { statusOverlay.visibility = View.GONE }
                } catch (e: Throwable) {
                    DiagLog.error("Mirror", "MediaCodec AVC init failed: ${e.message}")
                    releaseDecoderLocked()
                    return
                }
            }

            val mc = decoder ?: return
            try {
                val inIdx = mc.dequeueInputBuffer(8_000L)
                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx)
                    if (inBuf != null && inBuf.capacity() >= length) {
                        inBuf.clear()
                        inBuf.put(data, 0, length)
                        val flags = if (isSpsPps && !isIdr) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                        mc.queueInputBuffer(inIdx, 0, length, (timestampMs.toLong() and 0xFFFFFFFFL) * 1000L, flags)
                        if (isIdr) waitingForFirstIdr = false
                    } else {
                        mc.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                    }
                }

                val info = MediaCodec.BufferInfo()
                while (true) {
                    val outIdx = mc.dequeueOutputBuffer(info, 0L)
                    if (outIdx >= 0) {
                        // Zero-copy GPU Surface render!
                        mc.releaseOutputBuffer(outIdx, true)
                    } else {
                        break
                    }
                }
            } catch (e: Throwable) {
                DiagLog.warn("Mirror", "MediaCodec frame error, resetting decoder: ${e.message}")
                releaseDecoderLocked()
                waitingForFirstIdr = true
                callbacks.onSendMirrorControl(Protocol.MIRROR_CMD_REQUEST_KEYFRAME)
            }
        }
    }

    private fun releaseDecoder() {
        synchronized(codecLock) { releaseDecoderLocked() }
    }

    private fun releaseDecoderLocked() {
        val mc = decoder
        decoder = null
        configuredW = 0
        configuredH = 0
        if (mc != null) {
            try { mc.stop() } catch (_: Throwable) {}
            try { mc.release() } catch (_: Throwable) {}
        }
    }

    private fun handleSurfaceTouch(v: View, ev: MotionEvent): Boolean {
        if (!mirrorActive || videoW <= 0 || videoH <= 0) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount >= 2) {
                    twoFingerScrollActive = true
                    lastScrollY = (ev.getY(0) + ev.getY(1)) * 0.5f
                }
                return true
            }
            MotionEvent.ACTION_DOWN -> {
                twoFingerScrollActive = false
                val pt = LetterboxTouchMapper.mapTouchToNormalized(
                    ev.x, ev.y, v.width.toFloat(), v.height.toFloat(), videoW, videoH
                ) ?: return true
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                callbacks.onSendMirrorControl(
                    command = Protocol.MIRROR_CMD_TOUCH_EVENT,
                    actionOrFps = Protocol.MIRROR_TOUCH_DOWN.toInt(),
                    param1 = pt.normX,
                    param2 = pt.normY,
                    hwndHash = currentHwndHash
                )
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFingerScrollActive && ev.pointerCount >= 2) {
                    val midY = (ev.getY(0) + ev.getY(1)) * 0.5f
                    val dy = midY - lastScrollY
                    if (abs(dy) >= 14f * density) {
                        val steps = (dy / (14f * density)).toInt().coerceIn(-12, 12)
                        lastScrollY = midY
                        val pt = LetterboxTouchMapper.mapTouchToNormalized(
                            (ev.getX(0) + ev.getX(1)) * 0.5f, midY,
                            v.width.toFloat(), v.height.toFloat(), videoW, videoH
                        )
                        if (pt != null && steps != 0) {
                            callbacks.onSendMirrorControl(
                                command = Protocol.MIRROR_CMD_TOUCH_EVENT,
                                actionOrFps = Protocol.MIRROR_TOUCH_SCROLL.toInt(),
                                param1 = pt.normX,
                                param2 = pt.normY,
                                scrollDelta = steps,
                                hwndHash = currentHwndHash
                            )
                        }
                    }
                    return true
                }
                val pt = LetterboxTouchMapper.mapTouchToNormalized(
                    ev.x, ev.y, v.width.toFloat(), v.height.toFloat(), videoW, videoH
                ) ?: return true
                callbacks.onSendMirrorControl(
                    command = Protocol.MIRROR_CMD_TOUCH_EVENT,
                    actionOrFps = Protocol.MIRROR_TOUCH_MOVE.toInt(),
                    param1 = pt.normX,
                    param2 = pt.normY,
                    hwndHash = currentHwndHash
                )
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!twoFingerScrollActive) {
                    val pt = LetterboxTouchMapper.mapTouchToNormalized(
                        ev.x, ev.y, v.width.toFloat(), v.height.toFloat(), videoW, videoH
                    )
                    if (pt != null) {
                        callbacks.onSendMirrorControl(
                            command = Protocol.MIRROR_CMD_TOUCH_EVENT,
                            actionOrFps = Protocol.MIRROR_TOUCH_UP.toInt(),
                            param1 = pt.normX,
                            param2 = pt.normY,
                            hwndHash = currentHwndHash
                        )
                    }
                }
                twoFingerScrollActive = false
                return true
            }
        }
        return true
    }

    private fun showWindowPickerDialog() {
        if (discoveredWindows.isEmpty()) {
            statusOverlay.text = "No PC windows returned — ensure SFR PC is connected & paired"
            return
        }
        callbacks.onDialogStateChanged(true)
        val labels = discoveredWindows.map { it.title }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("Select PC Window to Mirror")
            .setItems(labels) { _, which ->
                val chosen = discoveredWindows.getOrNull(which) ?: return@setItems
                currentHwndHash = chosen.hwndHash
                currentTitle = chosen.title
                waitingForFirstIdr = true
                reassembler.reset()
                statusOverlay.text = "Starting H.264 stream: ${chosen.title}..."
                statusOverlay.visibility = View.VISIBLE
                callbacks.onSendMirrorControl(
                    command = Protocol.MIRROR_CMD_START_MIRROR,
                    actionOrFps = selectedFps,
                    param1 = 720,
                    param2 = if (selectedFps >= 30) 2400 else 1800,
                    hwndHash = chosen.hwndHash
                )
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { callbacks.onDialogStateChanged(false) }
            .show()
    }

    private fun makeBarBtn(label: String, isLast: Boolean = false, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            paint.isFakeBoldText = true
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(34)
            minimumHeight = dp(34)
            setPadding(dp(10), dp(2), dp(10), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (!isLast) marginEnd = dp(6)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun styleBtn(btn: Button, fill: Int, stroke: Int, txt: Int) {
        btn.setTextColor(txt)
        btn.background = GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = dp(8).toFloat()
        }
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()
}
