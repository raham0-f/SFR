package com.apexpad.client.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import com.apexpad.client.network.RoomQrUri
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.theme.ApexTheme
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight GMS-Free QR Scanner Dialog powered strictly by Android Camera2 API
 * (Y luminance plane from YUV_420_888) and minimal `com.google.zxing:core` QRCodeReader.
 *
 * - Zero Google Play Services / ML Kit / CameraX dependencies.
 * - Handles Camera2 rowStride cleanly via a single pre-allocated Y buffer (zero per-frame GC).
 * - Decodes BOTH normal and inverted console QR codes (dark & light Windows terminals).
 * - Safely closes CameraDevice, CaptureSession, ImageReader, and HandlerThread on dismiss or onPause.
 */
class QrScannerDialog(
    context: Context,
    private val onQrEndpointDecoded: (ip: String, port: Int) -> Unit,
    private val onClosed: () -> Unit,
    private val onQrEndpointWithTokenDecoded: ((ip: String, port: Int, qrTokenHex: String?) -> Unit)? = null,
    private val onRoomQrDecoded: ((RoomQrUri.ParsedRoomQr) -> Unit)? = null
) : Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val decodedOnce = AtomicBoolean(false)

    private lateinit var textureView: TextureView
    private lateinit var statusText: TextView

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var yPlaneBuffer: ByteArray? = null

    private val qrReader = QRCodeReader()
    private val decodeHints: Map<DecodeHintType, Any> = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
        put(DecodeHintType.TRY_HARDER, true)
        put(DecodeHintType.ALSO_INVERTED, true) // Scans both dark-mode & light-mode Windows consoles!
        put(DecodeHintType.CHARACTER_SET, "UTF-8")
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCancelable(true)
        setContentView(buildContentView(context))
        setOnDismissListener {
            closeCameraSafely()
            onClosed()
        }
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        decodedOnce.set(false)
        startCameraThread()
        if (textureView.isAvailable) {
            openBackCamera(textureView.surfaceTexture!!)
        } else {
            textureView.surfaceTextureListener = surfaceListener
        }
    }

    /** Called immediately by MainActivity.onPause() so CameraDevice is never leaked in background. */
    fun pauseAndClose() {
        closeCameraSafely()
        if (isShowing) {
            dismiss()
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openBackCamera(surface)
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            closeCameraSafely()
            return true
        }
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        val thread = HandlerThread("ApexPad-QrCamera")
        thread.start()
        cameraThread = thread
        cameraHandler = Handler(thread.looper)
    }

    @SuppressLint("MissingPermission")
    private fun openBackCamera(surfaceTexture: SurfaceTexture) {
        val handler = cameraHandler ?: return
        try {
            val cameraId = selectBackCameraId() ?: run {
                showError("No rear camera found on this device.")
                return
            }

            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
            val chosenSize = chooseOptimalScanSize(yuvSizes)

            surfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)
            previewSurface = Surface(surfaceTexture)

            yPlaneBuffer = ByteArray(chosenSize.width * chosenSize.height)
            imageReader = ImageReader.newInstance(chosenSize.width, chosenSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener(onImageAvailable, handler)
            }

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createCaptureSession(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                    showError("Camera error ($error). Use LAN Discovery or Manual IP.")
                }
            }, handler)
        } catch (t: Throwable) {
            showError("Failed to open camera: ${t.message ?: "permission denied"}")
        }
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(camera: CameraDevice) {
        val pSurface = previewSurface ?: return
        val rSurface = imageReader?.surface ?: return
        val handler = cameraHandler ?: return

        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                addTarget(rSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }

            camera.createCaptureSession(
                listOf(pSurface, rSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) {
                            session.close()
                            return
                        }
                        captureSession = session
                        try {
                            session.setRepeatingRequest(builder.build(), null, handler)
                        } catch (_: Throwable) {
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        showError("Camera session configuration failed.")
                    }
                },
                handler
            )
        } catch (_: Throwable) {
            showError("Unable to start camera preview.")
        }
    }

    private val onImageAvailable = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
        try {
            if (decodedOnce.get()) return@OnImageAvailableListener
            val width = image.width
            val height = image.height
            val yPlane = image.planes[0]
            val yBuf = yPlane.buffer
            val rowStride = yPlane.rowStride
            val pixelStride = yPlane.pixelStride

            var dst = yPlaneBuffer
            if (dst == null || dst.size != width * height) {
                dst = ByteArray(width * height)
                yPlaneBuffer = dst
            }

            // Copy Y luminance plane safely handling Camera2 rowStride padding (zero allocations)
            if (pixelStride == 1 && rowStride == width) {
                yBuf.get(dst, 0, width * height)
            } else {
                var dstOffset = 0
                for (row in 0 until height) {
                    val rowStart = row * rowStride
                    if (pixelStride == 1) {
                        yBuf.position(rowStart)
                        yBuf.get(dst, dstOffset, width)
                        dstOffset += width
                    } else {
                        for (col in 0 until width) {
                            dst[dstOffset++] = yBuf.get(rowStart + col * pixelStride)
                        }
                    }
                }
            }

            val source = PlanarYUVLuminanceSource(
                dst, width, height, 0, 0, width, height, false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val text = try {
                qrReader.decode(bitmap, decodeHints).text
            } catch (_: ReaderException) {
                null
            } finally {
                qrReader.reset()
            }

            if (text != null) {
                val roomParsed = RoomQrUri.parseRoomUri(text)
                val parsed = parseQrEndpointWithToken(text)
                if ((roomParsed != null || parsed != null) && decodedOnce.compareAndSet(false, true)) {
                    mainHandler.post {
                        dismiss()
                        if (roomParsed != null && onRoomQrDecoded != null) {
                            onRoomQrDecoded.invoke(roomParsed)
                        } else if (parsed != null && onQrEndpointWithTokenDecoded != null) {
                            onQrEndpointWithTokenDecoded.invoke(parsed.first, parsed.second, parsed.third)
                        } else if (parsed != null) {
                            onQrEndpointDecoded(parsed.first, parsed.second)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            image.close()
        }
    }

    private fun closeCameraSafely() {
        try {
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null

        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null

        try {
            previewSurface?.release()
        } catch (_: Throwable) {
        }
        previewSurface = null

        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    private fun selectBackCameraId(): String? {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return cameraManager.cameraIdList.firstOrNull()
    }

    private fun chooseOptimalScanSize(sizes: Array<Size>): Size {
        if (sizes.isEmpty()) return Size(640, 480)
        // Prefer ~720p / VGA resolution for instant low-CPU QR decoding
        return sizes.minByOrNull { abs(it.width * it.height - 960 * 540) } ?: Size(640, 480)
    }

    private fun showError(msg: String) {
        mainHandler.post {
            if (::statusText.isInitialized) {
                statusText.text = msg
                statusText.setTextColor(Color.rgb(255, 110, 110))
            }
        }
    }

    private fun buildContentView(context: Context): View {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }

        textureView = TextureView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(textureView)

        // Minimal viewfinder reticle overlay
        root.addView(ReticleOverlayView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        })

        statusText = TextView(context).apply {
            text = "Point camera at the SFR Windows Server QR Code"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        root.addView(statusText)

        val cancelBtn = Button(context).apply {
            text = "Cancel"
            setOnClickListener { dismiss() }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(18) }
        }
        root.addView(cancelBtn)

        return root
    }

    private class ReticleOverlayView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val rect = RectF()
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ApexTheme.current.accent
            strokeWidth = 3f * density
        }
        override fun onDraw(canvas: Canvas) {
            val box = min(width, height) * 0.56f
            val l = (width - box) * 0.5f
            val t = (height - box) * 0.5f
            rect.set(l, t, l + box, t + box)
            canvas.drawRoundRect(rect, 14f * density, 14f * density, stroke)
        }
    }

    companion object {
        /** Parses "192.168.1.42:27015", "apexpad://192.168.1.42:27015?k=<32hex>", or bare IPv4. */
        fun parseQrEndpoint(raw: String): Pair<String, Int>? {
            val triple = parseQrEndpointWithToken(raw) ?: return null
            return triple.first to triple.second
        }

        /**
         * Parses endpoint + optional v2.5/v2.8 QR Fast-Trust 128-bit pairing secret (`?k=<32-hex-chars>`).
         * Supports BOTH unified `sfr-room://host?ip=...&port=...&k=...` AND legacy `sfr-audio://ip:port?k=...`
         * as well as `sfr://`, `apexpad://`, and bare `ip:port`!
         * Returns Triple(host, port, qrTokenHexOrNull).
         */
        fun parseQrEndpointWithToken(raw: String): Triple<String, Int, String?>? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            // Unified v2.8 `sfr-room://` or legacy `sfr-audio://`
            RoomQrUri.parseRoomUri(trimmed)?.let { room ->
                return Triple(room.ip, room.port, room.tokenHex)
            }

            val cleaned = when {
                trimmed.startsWith("sfr-audio://", ignoreCase = true) -> trimmed.substring(12)
                trimmed.startsWith("sfr://", ignoreCase = true) -> trimmed.substring(6)
                trimmed.startsWith("apexpad://", ignoreCase = true) -> trimmed.substring(10)
                else -> trimmed
            }
            if (cleaned.isEmpty()) return null
            val qIdx = cleaned.indexOf('?')
            val hostPort = if (qIdx >= 0) cleaned.substring(0, qIdx) else cleaned
            val query = if (qIdx >= 0) cleaned.substring(qIdx + 1) else ""

            val parts = hostPort.split(':')
            val host = parts[0].trim()
            if (host.count { it == '.' } != 3) return null
            val octets = host.split('.')
            if (octets.any { (it.toIntOrNull() ?: -1) !in 0..255 }) return null
            val port = if (parts.size >= 2) {
                parts[1].trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: Protocol.DEFAULT_SERVER_PORT
            } else {
                Protocol.DEFAULT_SERVER_PORT
            }

            var tokenHex: String? = null
            if (query.isNotEmpty()) {
                for (kv in query.split('&')) {
                    if (kv.startsWith("k=", ignoreCase = true)) {
                        val candidate = kv.substring(2).trim()
                        if (candidate.length == 32 && candidate.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                            tokenHex = candidate.lowercase()
                        }
                    }
                }
            }
            return Triple(host, port, tokenHex)
        }

        fun isAudioRoomQr(raw: String): Boolean = RoomQrUri.isRoomOrAudioQr(raw)

        fun parseRoomQr(raw: String): RoomQrUri.ParsedRoomQr? = RoomQrUri.parseRoomUri(raw)
    }
}
