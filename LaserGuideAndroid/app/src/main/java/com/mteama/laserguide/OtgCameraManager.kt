package com.mteama.laserguide

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.view.Surface
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.UVCCamera
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer

/**
 * Manages USB OTG (UVC) cameras ("Auto G") automatically using
 * com.herohan:UVCAndroid:1.0.13 (CameraHelper API).
 *
 * Fixes:
 * - Attaches an offscreen SurfaceTexture before startPreview() so libuvc
 *   always pumps frames to setFrameCallback.
 * - Reports human-readable status strings back to the UI for troubleshooting.
 * - Handles NV21 / YUV420SP and dynamically guards buffer sizes.
 */
class OtgCameraManager(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
    private val onDevicesChanged: (List<UsbDevice>) -> Unit,
    private val onFrameBgr: (Mat) -> Unit,
    private val onDisconnected: () -> Unit,
    private val onStatus: (String) -> Unit
) {
    private var cameraHelper: CameraHelper? = null
    private var dummyTexture: SurfaceTexture? = null
    private var dummySurface: Surface? = null
    private var isOpen = false
    private var currentDevice: UsbDevice? = null
    private var currentWidth = 640
    private var currentHeight = 480

    val connectedDevices: List<UsbDevice>
        get() = cameraHelper?.deviceList?.filter { isUvcDevice(it) } ?: emptyList()

    private fun isUvcDevice(device: UsbDevice): Boolean {
        if (device.deviceClass == 239 && device.deviceSubclass == 2) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == 14) return true
        }
        return false
    }

    private val stateCallback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            if (!isUvcDevice(device)) return
            onStatus("OTG attached: ${device.deviceName}")
            onDevicesChanged(connectedDevices)
            cameraHelper?.selectDevice(device)
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            if (!isUvcDevice(device)) return
            currentDevice = device
            onStatus("Opening OTG camera...")
            cameraHelper?.openCamera()
        }

        override fun onCameraOpen(device: UsbDevice) {
            val helper = cameraHelper ?: return
            try {
                val list = helper.supportedSizeList ?: emptyList()
                val target = list.firstOrNull {
                    it.width == LaserSettings.W && it.height == LaserSettings.H
                } ?: list.firstOrNull {
                    it.width == 640 && it.height == 480 && it.type == UVCCamera.FRAME_FORMAT_MJPEG
                } ?: list.firstOrNull {
                    it.type == UVCCamera.FRAME_FORMAT_MJPEG
                } ?: list.firstOrNull {
                    it.width == 640 && it.height == 480
                } ?: list.firstOrNull()

                if (target != null) {
                    helper.previewSize = target
                    currentWidth = target.width
                    currentHeight = target.height
                } else {
                    val ps = helper.previewSize
                    if (ps != null) {
                        currentWidth = ps.width
                        currentHeight = ps.height
                    }
                }

                // Ensure a Surface is attached — required by libuvc to pump frames
                ensureDummySurface(currentWidth, currentHeight)
                dummySurface?.let { helper.addSurface(it, false) }

                helper.setFrameCallback({ buffer: ByteBuffer ->
                    val pw = currentWidth
                    val ph = currentHeight
                    val remaining = buffer.remaining()
                    val yuvExpected = pw * ph * 3 / 2
                    val rgbaExpected = pw * ph * 4

                    when {
                        remaining >= yuvExpected && remaining < rgbaExpected -> {
                            val bytes = ByteArray(yuvExpected)
                            buffer.get(bytes, 0, yuvExpected)
                            val nv21 = Mat(ph + ph / 2, pw, CvType.CV_8UC1)
                            nv21.put(0, 0, bytes)
                            val bgr = Mat()
                            try {
                                Imgproc.cvtColor(nv21, bgr, Imgproc.COLOR_YUV2BGR_NV21)
                                onFrameBgr(bgr)
                            } finally {
                                nv21.release()
                                bgr.release()
                            }
                        }
                        remaining >= rgbaExpected -> {
                            val bytes = ByteArray(rgbaExpected)
                            buffer.get(bytes, 0, rgbaExpected)
                            val rgba = Mat(ph, pw, CvType.CV_8UC4)
                            rgba.put(0, 0, bytes)
                            val bgr = Mat()
                            try {
                                Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
                                onFrameBgr(bgr)
                            } finally {
                                rgba.release()
                                bgr.release()
                            }
                        }
                    }
                }, UVCCamera.PIXEL_FORMAT_NV21)

                helper.startPreview()
                isOpen = true
                onStatus("Streaming ${currentWidth}x${currentHeight}")
            } catch (e: Exception) {
                isOpen = false
                onStatus("Open error: ${e.message ?: "unknown"}")
                onDisconnected()
            }
        }

        override fun onCameraClose(device: UsbDevice) {
            isOpen = false
            removeDummySurface()
        }

        override fun onDeviceClose(device: UsbDevice) {
            isOpen = false
            currentDevice = null
            removeDummySurface()
            onStatus("OTG camera closed")
            onDisconnected()
        }

        override fun onDetach(device: UsbDevice) {
            isOpen = false
            currentDevice = null
            removeDummySurface()
            onStatus("OTG camera detached")
            onDevicesChanged(connectedDevices)
            onDisconnected()
        }

        override fun onCancel(device: UsbDevice) {
            isOpen = false
            onStatus("USB permission denied")
            onDisconnected()
        }
    }

    private fun ensureDummySurface(w: Int, h: Int) {
        removeDummySurface()
        dummyTexture = SurfaceTexture(0).apply {
            setDefaultBufferSize(w, h)
        }
        dummySurface = Surface(dummyTexture)
    }

    private fun removeDummySurface() {
        try {
            dummySurface?.let { cameraHelper?.removeSurface(it) }
        } catch (_: Exception) {
        }
        try {
            dummySurface?.release()
            dummyTexture?.release()
        } catch (_: Exception) {
        }
        dummySurface = null
        dummyTexture = null
    }

    fun start() {
        if (cameraHelper != null) return
        cameraHelper = CameraHelper().apply {
            setStateCallback(stateCallback)
        }
        refresh()
    }

    fun refresh() {
        val list = connectedDevices
        onDevicesChanged(list)
        if (list.isEmpty()) {
            onStatus("No OTG (UVC) camera found")
            return
        }
        if (!isOpen) {
            onStatus("Requesting USB permission...")
            cameraHelper?.selectDevice(list.first())
        }
    }

    fun selectDevice(index: Int) {
        val list = connectedDevices
        if (index !in list.indices) return
        val target = list[index]
        if (isOpen && currentDevice?.deviceId == target.deviceId) return
        closeCamera()
        cameraHelper?.selectDevice(target)
    }

    fun closeCamera() {
        try {
            cameraHelper?.stopPreview()
            removeDummySurface()
            cameraHelper?.closeCamera()
        } catch (_: Exception) {
        }
        isOpen = false
        currentDevice = null
    }

    fun release() {
        closeCamera()
        try {
            cameraHelper?.release()
        } catch (_: Exception) {
        }
        cameraHelper = null
    }
}
