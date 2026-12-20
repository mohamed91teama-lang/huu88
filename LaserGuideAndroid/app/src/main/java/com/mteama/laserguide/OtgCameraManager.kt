package com.mteama.laserguide

import android.content.Context
import android.hardware.usb.UsbDevice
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
 */
class OtgCameraManager(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
    private val onDevicesChanged: (List<UsbDevice>) -> Unit,
    private val onFrameBgr: (Mat) -> Unit,
    private val onDisconnected: () -> Unit
) {
    private var cameraHelper: CameraHelper? = null
    private var isOpen = false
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
            onDevicesChanged(connectedDevices)
            cameraHelper?.selectDevice(device)
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            if (!isUvcDevice(device)) return
            cameraHelper?.openCamera()
        }

        override fun onCameraOpen(device: UsbDevice) {
            val helper = cameraHelper ?: return
            try {
                val list = helper.supportedSizeList ?: emptyList()
                val target = list.firstOrNull {
                    it.width == LaserSettings.W && it.height == LaserSettings.H
                } ?: list.firstOrNull {
                    it.type == UVCCamera.FRAME_FORMAT_MJPEG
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

                helper.setFrameCallback({ buffer: ByteBuffer ->
                    val pw = currentWidth
                    val ph = currentHeight
                    val expected = pw * ph * 3 / 2
                    val remaining = buffer.remaining()
                    if (remaining < expected) return@setFrameCallback
                    val bytes = ByteArray(expected)
                    buffer.get(bytes, 0, expected)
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
                }, UVCCamera.PIXEL_FORMAT_NV21)

                helper.startPreview()
                isOpen = true
            } catch (_: Exception) {
                isOpen = false
                onDisconnected()
            }
        }

        override fun onCameraClose(device: UsbDevice) {
            isOpen = false
        }

        override fun onDeviceClose(device: UsbDevice) {
            isOpen = false
            onDisconnected()
        }

        override fun onDetach(device: UsbDevice) {
            isOpen = false
            onDevicesChanged(connectedDevices)
            onDisconnected()
        }

        override fun onCancel(device: UsbDevice) {
            isOpen = false
            onDisconnected()
        }
    }

    fun start() {
        cameraHelper = CameraHelper().apply {
            setStateCallback(stateCallback)
        }
        refresh()
    }

    fun refresh() {
        val list = connectedDevices
        onDevicesChanged(list)
        if (list.isNotEmpty() && !isOpen) {
            cameraHelper?.selectDevice(list.first())
        }
    }

    fun selectDevice(index: Int) {
        val list = connectedDevices
        if (index in list.indices) {
            closeCamera()
            cameraHelper?.selectDevice(list[index])
        }
    }

    fun closeCamera() {
        try {
            cameraHelper?.stopPreview()
            cameraHelper?.closeCamera()
        } catch (_: Exception) {
        }
        isOpen = false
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
