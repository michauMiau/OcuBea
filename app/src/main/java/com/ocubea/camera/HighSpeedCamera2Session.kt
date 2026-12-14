package com.ocubea.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import androidx.camera.core.ImageProxy

/**
 * Constrained high-speed capture, which CameraX 1.3.0 cannot open.
 *
 * The GL reader turns the camera's PRIVATE SurfaceTexture into YUV_420_888
 * ImageProxy frames and feeds the same analyzer as the normal CameraX path, so
 * HLS, RTSP, MJPEG and motion do not need a second implementation.
 */
@SuppressLint("MissingPermission")
class HighSpeedCamera2Session(
    private val context: Context,
    private val front: Boolean,
    private val choice: HighSpeedChoice,
    private val onFrame: (ImageProxy) -> Unit,
    private val onOpened: () -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var camera: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var reader: HighSpeedFrameReader? = null
    private val thread = HandlerThread("ocubea-highspeed-camera").apply { start() }
    private val handler = Handler(thread.looper)

    fun start(): Boolean {
        val cfg = choice.config
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = manager.cameraIdList.firstOrNull { id ->
            val facing = manager.getCameraCharacteristics(id)[CameraCharacteristics.LENS_FACING]
            facing == if (front) CameraCharacteristics.LENS_FACING_FRONT
            else CameraCharacteristics.LENS_FACING_BACK
        } ?: run {
            onError("No ${if (front) "front" else "back"} camera for high speed")
            return false
        }
        val highSpeedCapable = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) == true
        if (!highSpeedCapable) {
            onError("Camera does not support constrained high speed")
            return false
        }
        val frameReader = HighSpeedFrameReader(cfg.width, cfg.height, onFrame)
        reader = frameReader
        frameReader.start()
        val surface = try {
            frameReader.outputSurface
        } catch (e: Exception) {
            onError("high-speed GL surface failed: ${e.message}")
            return false
        }
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    device.createConstrainedHighSpeedCaptureSession(
                        listOf(surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                val high = s as CameraConstrainedHighSpeedCaptureSession
                                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                    .apply {
                                        addTarget(surface)
                                        set(
                                            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                            Range(cfg.minFps, cfg.maxFps)
                                        )
                                    }
                                try {
                                    high.setRepeatingBurst(
                                        high.createHighSpeedRequestList(request.build()),
                                        null, handler,
                                    )
                                    android.util.Log.i("OcuBeaHighSpeed", "session configured ${cfg.width}x${cfg.height} range=${cfg.minFps}-${cfg.maxFps}")
                                    onOpened()
                                } catch (e: Exception) {
                                    onError("high-speed request failed: ${e.message}")
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                onError("high-speed session configuration failed")
                            }
                        },
                        handler,
                    )
                }

                override fun onDisconnected(device: CameraDevice) {
                    onError("high-speed camera disconnected")
                }

                override fun onError(device: CameraDevice, error: Int) {
                    onError("high-speed camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            onError("high-speed open failed: ${e.message}")
            return false
        }
        return true
    }

    fun stop() {
        runCatching { session?.close() }
        runCatching { camera?.close() }
        reader?.stopReader()
        session = null
        camera = null
        reader = null
        thread.quitSafely()
    }
}
