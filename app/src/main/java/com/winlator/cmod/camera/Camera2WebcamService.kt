package com.winlator.cmod.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.winlator.cmod.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.newsclub.net.unix.AFUNIXServerSocket
import org.newsclub.net.unix.AFUNIXSocketAddress
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Exposes the Samsung Galaxy S25+ Spectra ISP Camera2 lenses (Front / Rear) to Windows programs
 * inside Wine via two simultaneous zero-root bridges:
 *  1) Unix domain socket frame publisher consumed by libwin11_v4l2_shim.so (/dev/video0 LD_PRELOAD).
 *  2) Localhost HTTP MJPEG stream at http://127.0.0.1:20012/video.mjpg for browsers & DirectShow tools.
 */
class Camera2WebcamService : Service() {

    enum class CameraSelection(val id: String, val label: String) {
        OFF("off", "Off"),
        FRONT("front", "Front Camera"),
        REAR("rear", "Rear Wide Camera");

        companion object {
            fun fromId(id: String?): CameraSelection =
                entries.firstOrNull { it.id == id } ?: OFF
        }
    }

    data class WebcamState(
        val selection: CameraSelection = CameraSelection.OFF,
        val active: Boolean = false,
        val width: Int = CAPTURE_WIDTH,
        val height: Int = CAPTURE_HEIGHT,
        val fps: Int = 30,
        val mjpegUrl: String = "http://127.0.0.1:$MJPEG_PORT/video.mjpg",
        val statusText: String = "Webcam Off"
    )

    companion object {
        private const val TAG = "Camera2WebcamService"
        private const val CHANNEL_ID = "win11_webcam_channel"
        private const val NOTIFICATION_ID = 4112
        const val CAPTURE_WIDTH = 640
        const val CAPTURE_HEIGHT = 480
        const val MJPEG_PORT = 20012

        const val EXTRA_CAMERA_SELECTION = "camera_selection"
        const val EXTRA_UNIX_SOCKET_PATH = "unix_socket_path"

        private val _state = MutableStateFlow(WebcamState())
        val state: StateFlow<WebcamState> = _state.asStateFlow()

        @JvmStatic
        fun startWebcam(context: Context, selection: CameraSelection, unixSocketPath: String) {
            if (selection == CameraSelection.OFF) {
                stopWebcam(context)
                return
            }
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                _state.value = _state.value.copy(
                    selection = CameraSelection.OFF,
                    active = false,
                    statusText = "Camera permission required"
                )
                return
            }
            val intent = Intent(context, Camera2WebcamService::class.java).apply {
                putExtra(EXTRA_CAMERA_SELECTION, selection.id)
                putExtra(EXTRA_UNIX_SOCKET_PATH, unixSocketPath)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        @JvmStatic
        fun stopWebcam(context: Context) {
            context.stopService(Intent(context, Camera2WebcamService::class.java))
            _state.value = WebcamState()
        }
    }

    private val running = AtomicBoolean(false)
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private val networkPool: ExecutorService = Executors.newCachedThreadPool()
    private var mjpegServer: ServerSocket? = null
    private var unixServer: AFUNIXServerSocket? = null
    private val mjpegClients = CopyOnWriteArrayList<Socket>()
    private val latestYuyv = AtomicReference<ByteArray?>(null)
    private val latestJpeg = AtomicReference<ByteArray?>(null)

    // Pre-allocated conversion scratch buffers (avoid per-frame allocations)
    private val nv21Scratch = ByteArray(CAPTURE_WIDTH * CAPTURE_HEIGHT * 3 / 2)
    private val yuyvScratch = ByteArray(CAPTURE_WIDTH * CAPTURE_HEIGHT * 2)
    private val jpegStream = ByteArrayOutputStream(64 * 1024)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val selection = CameraSelection.fromId(intent?.getStringExtra(EXTRA_CAMERA_SELECTION))
        val socketPath = intent?.getStringExtra(EXTRA_UNIX_SOCKET_PATH)
        if (selection == CameraSelection.OFF) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val notification = buildNotification(selection)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)

        if (running.compareAndSet(false, true)) {
            startServers(socketPath)
        }
        openCamera(selection)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        running.set(false)
        closeCamera()
        stopServers()
        _state.value = WebcamState()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Winlator 11 Webcam Bridge",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(selection: CameraSelection): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.winlator_mark)
            .setContentTitle("Winlator 11 Webcam Active")
            .setContentText("${selection.label} streaming to Windows (${CAPTURE_WIDTH}x${CAPTURE_HEIGHT})")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(selection: CameraSelection) {
        closeCamera()
        val thread = HandlerThread("Win11Camera2").also { it.start() }
        cameraThread = thread
        cameraHandler = Handler(thread.looper)

        val cm = getSystemService(CameraManager::class.java) ?: return
        val desiredFacing = if (selection == CameraSelection.FRONT) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }

        val cameraId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == desiredFacing
        } ?: cm.cameraIdList.firstOrNull() ?: return

        val reader = ImageReader.newInstance(CAPTURE_WIDTH, CAPTURE_HEIGHT, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                processYuvImage(img)
            } catch (t: Throwable) {
                Log.w(TAG, "Frame processing error: ${t.message}")
            } finally {
                img.close()
            }
        }, cameraHandler)
        imageReader = reader

        cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                try {
                    val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    }
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(
                        listOf(reader.surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                captureSession = session
                                runCatching {
                                    session.setRepeatingRequest(requestBuilder.build(), null, cameraHandler)
                                    _state.value = _state.value.copy(
                                        selection = selection,
                                        active = true,
                                        statusText = "${selection.label} live (${CAPTURE_WIDTH}x${CAPTURE_HEIGHT})"
                                    )
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                _state.value = _state.value.copy(active = false, statusText = "Camera session failed")
                            }
                        },
                        cameraHandler
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "Capture session setup failed: ${t.message}")
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                cameraDevice = null
                _state.value = _state.value.copy(active = false, statusText = "Camera disconnected")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                cameraDevice = null
                _state.value = _state.value.copy(active = false, statusText = "Camera error $error")
            }
        }, cameraHandler)
    }

    private fun closeCamera() {
        runCatching { captureSession?.close() }
        runCatching { cameraDevice?.close() }
        runCatching { imageReader?.close() }
        captureSession = null
        cameraDevice = null
        imageReader = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    private fun processYuvImage(image: Image) {
        val w = image.width.coerceAtMost(CAPTURE_WIDTH)
        val h = image.height.coerceAtMost(CAPTURE_HEIGHT)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride

        // Pack NV21 (for MJPEG) and YUYV 4:2:2 (for V4L2 /dev/video0 shim) in a single pass
        var yOut = 0
        var yuyvOut = 0
        val nv21UvOffset = w * h

        for (row in 0 until h) {
            val yRowBase = row * yRowStride
            val uvRowBase = (row ushr 1) * uvRowStride
            var col = 0
            while (col < w) {
                val y0 = yBuf.get(yRowBase + col)
                val y1 = yBuf.get(yRowBase + col + 1)
                val uvIdx = uvRowBase + (col ushr 1) * uvPixelStride
                val u = uBuf.get(uvIdx)
                val v = vBuf.get(uvIdx)

                nv21Scratch[yOut++] = y0
                nv21Scratch[yOut++] = y1

                if ((row and 1) == 0) {
                    val outUv = nv21UvOffset + (row ushr 1) * w + col
                    nv21Scratch[outUv] = v
                    nv21Scratch[outUv + 1] = u
                }

                yuyvScratch[yuyvOut++] = y0
                yuyvScratch[yuyvOut++] = u
                yuyvScratch[yuyvOut++] = y1
                yuyvScratch[yuyvOut++] = v
                col += 2
            }
        }

        // Publish YUYV snapshot for V4L2 shim
        latestYuyv.set(yuyvScratch.copyOf(yuyvOut))

        // Encode MJPEG only if at least one HTTP client is connected
        if (mjpegClients.isNotEmpty()) {
            jpegStream.reset()
            val yuvImage = YuvImage(nv21Scratch, ImageFormat.NV21, w, h, null)
            yuvImage.compressToJpeg(Rect(0, 0, w, h), 80, jpegStream)
            val jpegBytes = jpegStream.toByteArray()
            latestJpeg.set(jpegBytes)
            broadcastMjpegFrame(jpegBytes)
        }
    }

    private fun startServers(unixSocketPath: String?) {
        networkPool.execute { acceptMjpegLoop() }
        if (!unixSocketPath.isNullOrBlank()) {
            networkPool.execute { acceptUnixV4l2Loop(unixSocketPath) }
        }
    }

    private fun stopServers() {
        runCatching { mjpegServer?.close() }
        runCatching { unixServer?.close() }
        for (client in mjpegClients) runCatching { client.close() }
        mjpegClients.clear()
        networkPool.shutdownNow()
    }

    private fun acceptMjpegLoop() {
        try {
            val server = ServerSocket(MJPEG_PORT, 4, InetAddress.getByName("127.0.0.1"))
            mjpegServer = server
            while (running.get()) {
                val client = server.accept()
                client.tcpNoDelay = true
                val out = client.getOutputStream()
                val header = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Connection: close\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Content-Type: multipart/x-mixed-replace; boundary=win11frame\r\n\r\n"
                    ).toByteArray(StandardCharsets.US_ASCII)
                out.write(header)
                out.flush()
                mjpegClients.add(client)
            }
        } catch (t: Throwable) {
            if (running.get()) Log.w(TAG, "MJPEG server stopped: ${t.message}")
        }
    }

    private fun broadcastMjpegFrame(jpeg: ByteArray) {
        val partHeader = (
            "--win11frame\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${jpeg.size}\r\n\r\n"
            ).toByteArray(StandardCharsets.US_ASCII)
        val tail = "\r\n".toByteArray(StandardCharsets.US_ASCII)

        for (client in mjpegClients) {
            try {
                val out: OutputStream = client.getOutputStream()
                out.write(partHeader)
                out.write(jpeg)
                out.write(tail)
                out.flush()
            } catch (_: Throwable) {
                mjpegClients.remove(client)
                runCatching { client.close() }
            }
        }
    }

    /**
     * Serves raw YUYV frames to libwin11_v4l2_shim.so over Unix socket:
     * Frame packet: [4B magic "CAM0"][4B width][4B height][4B byteSize][YUYV payload]
     */
    private fun acceptUnixV4l2Loop(socketPath: String) {
        try {
            val file = File(socketPath)
            file.parentFile?.mkdirs()
            if (file.exists()) file.delete()
            val server = AFUNIXServerSocket.bindOn(AFUNIXSocketAddress.of(file))
            unixServer = server
            while (running.get()) {
                val client = server.accept()
                networkPool.execute {
                    client.use { s ->
                        val dos = DataOutputStream(s.getOutputStream())
                        while (running.get() && !s.isClosed) {
                            val frame = latestYuyv.get()
                            if (frame != null) {
                                try {
                                    dos.writeInt(0x43414D30) // "CAM0"
                                    dos.writeInt(CAPTURE_WIDTH)
                                    dos.writeInt(CAPTURE_HEIGHT)
                                    dos.writeInt(frame.size)
                                    dos.write(frame)
                                    dos.flush()
                                } catch (_: Throwable) {
                                    break
                                }
                            }
                            Thread.sleep(33L)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) Log.w(TAG, "V4L2 Unix socket server stopped: ${t.message}")
        }
    }
}
