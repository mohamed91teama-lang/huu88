package com.mteama.laserguide

import android.content.Context
import android.hardware.usb.UsbDevice
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer

/**
 * Manages USB OTG (UVC) cameras ("Auto G") automatically.
 * Detects connected UVC devices, requests USB permission, opens the selected
 * camera at 960x720 (or closest supported resolution), and delivers BGR OpenCV
 * Mat frames to the callback.
 */
class OtgCameraManager(
    private val context: Context,
    private val onDevicesChanged: (List<UsbDevice>) -> Unit,
    private val onFrameBgr: (Mat) -> Unit,
    private val onDisconnected: () -> Unit
) {
    private var usbMonitor: USBMonitor? = null
    private var uvcCamera: UVCCamera? = null
    private var isOpen = false
    private val lock = Any()

    val connectedDevices: List<UsbDevice>
        get() = usbMonitor?.deviceList?.filter { isUvcDevice(it) } ?: emptyList()

    private fun isUvcDevice(device: UsbDevice): Boolean {
        if (device.deviceClass == 239 && device.deviceSubclass == 2) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == 14) return true
        }
        return false
    }

    private val deviceListener = object : USBMonitor.OnDeviceConnectListener {
        override fun onAttach(device: UsbDevice) {
            if (!isUvcDevice(device)) return
            val list = connectedDevices
            onDevicesChanged(list)
            // Automatically request permission for the newly attached OTG camera
            usbMonitor?.requestPermission(device)
        }

        override fun onConnect(
            device: UsbDevice,
            ctrlBlock: USBMonitor.UsbControlBlock,
            createNew: Boolean
        ) {
            if (!isUvcDevice(device)) return
            openCamera(ctrlBlock)
        }

        override fun onDisconnect(device: UsbDevice, ctrlBlock: USBMonitor.UsbControlBlock) {
            closeCamera()
            onDevicesChanged(connectedDevices)
            onDisconnected()
        }

        override fun onDettach(device: UsbDevice) {
            closeCamera()
            onDevicesChanged(connectedDevices)
            onDisconnected()
        }

        override fun onCancel(device: UsbDevice) {
            onDisconnected()
        }
    }

    fun start() {
        usbMonitor = USBMonitor(context, deviceListener)
        usbMonitor?.register()
        refresh()
    }

    fun refresh() {
        val list = connectedDevices
        onDevicesChanged(list)
        if (list.isNotEmpty() && !isOpen) {
            usbMonitor?.requestPermission(list.first())
        }
    }

    fun selectDevice(index: Int) {
        val list = connectedDevices
        if (index in list.indices) {
            closeCamera()
            usbMonitor?.requestPermission(list[index])
        }
    }

    private fun openCamera(ctrlBlock: USBMonitor.UsbControlBlock) {
        synchronized(lock) {
            closeCameraLocked()
            try {
                val cam = UVCCamera()
                cam.open(ctrlBlock)
                try {
                    cam.setPreviewSize(
                        LaserSettings.W, LaserSettings.H,
                        UVCCamera.FRAME_FORMAT_MJPEG
                    )
                } catch (_: IllegalArgumentException) {
                    cam.setPreviewSize(
                        UVCCamera.DEFAULT_PREVIEW_WIDTH,
                        UVCCamera.DEFAULT_PREVIEW_HEIGHT,
                        UVCCamera.DEFAULT_PREVIEW_MODE
                    )
                }

                val frameSize = cam.previewSize
                val pw = frameSize?.width ?: 640
                val ph = frameSize?.height ?: 480

                cam.setFrameCallback({ buffer: ByteBuffer ->
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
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

                cam.startPreview()
                uvcCamera = cam
                isOpen = true
            } catch (_: Exception) {
                isOpen = false
                onDisconnected()
            }
        }
    }

    fun closeCamera() {
        synchronized(lock) {
            closeCameraLocked()
        }
    }

    private fun closeCameraLocked() {
        try {
            uvcCamera?.stopPreview()
            uvcCamera?.destroy()
        } catch (_: Exception) {
        }
        uvcCamera = null
        isOpen = false
    }

    fun release() {
        closeCamera()
        try {
            usbMonitor?.unregister()
            usbMonitor?.destroy()
        } catch (_: Exception) {
        }
        usbMonitor = null
    }
}
