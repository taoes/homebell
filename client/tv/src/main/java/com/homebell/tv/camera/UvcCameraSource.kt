package com.homebell.tv.camera

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.utils.UVCUtils

/**
 * 电视端 UVC 摄像头入口（单例）。
 *
 * 职责：
 *  - USB 设备发现与授权（UVCAndroid / libuvccamera 内部处理 USB 权限弹窗）
 *  - 本地预览：把 Surface / SurfaceTexture 交给摄像头渲染
 *  - 上行：NV21 帧交给 [UvcVideoCapturer]，再注入 WebRTC
 *
 * 预览与推流共用同一个 UVCCamera，因此通话期间本地小窗和远端画面同时可用。
 */
class UvcCameraSource private constructor(context: Context) {

    private val tag = "UvcCameraSource"
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    private val openTimeout = Runnable {
        if (!opened) {
            opening = false
            Log.w(tag, "打开摄像头超时（USB 授权未确认？）")
        }
    }

    private val stateCallback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            Log.i(tag, "UVC 接入: ${device.productName} (${device.vendorId}:${device.productId})")
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            // 优先 720p，降低电视端编码压力；不支持时 onError 会回落默认尺寸
            val size = preferredSize() ?: Size(
                UVCCamera.DEFAULT_PREVIEW_FRAME_FORMAT,
                1280,
                720,
                30,
                null
            )
            Log.i(tag, "USB 设备已打开，请求预览尺寸 ${size.width}x${size.height}")
            helper.openCamera(size)
        }

        override fun onCameraOpen(device: UsbDevice) {
            handler.removeCallbacks(openTimeout)
            opened = true
            opening = false

            val size = runCatching { helper.previewSize }.getOrNull()
            if (size != null && size.width > 0 && size.height > 0) {
                frameWidth = size.width
                frameHeight = size.height
            }
            activeCapturer?.updateFrameSize(frameWidth, frameHeight)

            // ⚠️ 必须在摄像头真正打开后再设置帧回调，否则库内部 mUVCCamera 为空会忽略
            helper.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_NV21)

            runCatching { helper.startPreview() }
                .onFailure { Log.w(tag, "startPreview 失败: ${it.message}") }
            surfaces.forEach { surface ->
                runCatching { helper.addSurface(surface, false) }
                    .onFailure { Log.w(tag, "添加预览 surface 失败: ${it.message}") }
            }

            Log.i(tag, "UVC 已打开: ${device.productName} ${frameWidth}x$frameHeight，预览 surface=${surfaces.size}")
        }

        override fun onCameraClose(device: UsbDevice) {
            opened = false
            Log.i(tag, "UVC 已关闭: ${device.productName}")
        }

        override fun onDeviceClose(device: UsbDevice) {
            Log.i(tag, "USB 设备已关闭: ${device.productName}")
        }

        override fun onDetach(device: UsbDevice) {
            opened = false
            opening = false
            cameraDevice = null
            handler.removeCallbacks(openTimeout)
            Log.w(tag, "UVC 已拔出: ${device.productName}")
        }

        override fun onCancel(device: UsbDevice) {
            opened = false
            opening = false
            handler.removeCallbacks(openTimeout)
            Log.w(tag, "UVC 授权被拒绝: ${device.productName}")
        }

        override fun onError(device: UsbDevice, error: CameraException) {
            opened = false
            opening = false
            handler.removeCallbacks(openTimeout)
            Log.e(tag, "UVC 错误: ${error.message}")
            // 指定的 720p 可能不被支持：回退默认尺寸重试一次
            if (!sizeFallbackTried) {
                sizeFallbackTried = true
                Log.w(tag, "按指定尺寸打开失败，回退默认尺寸重试")
                handler.postDelayed({ runCatching { helper.openCamera() } }, 300)
            }
        }
    }

    private val frameCallback = IFrameCallback { frame ->
        val capturer = activeCapturer ?: return@IFrameCallback
        val width = frameWidth
        val height = frameHeight
        if (width <= 0 || height <= 0) return@IFrameCallback
        capturer.onNv21Frame(frame, width, height)
    }

    private val helper: CameraHelper

    @Volatile
    private var opened = false

    @Volatile
    private var opening = false

    @Volatile
    private var sizeFallbackTried = false

    @Volatile
    private var frameWidth = 1280

    @Volatile
    private var frameHeight = 720

    private var cameraDevice: UsbDevice? = null

    /** 预览目标：SurfaceView 的 Surface 或 TextureView 的 SurfaceTexture（库内部都支持） */
    private val surfaces = LinkedHashSet<Any>()

    @Volatile
    private var activeCapturer: UvcVideoCapturer? = null

    init {
        UVCUtils.init(appContext)
        helper = CameraHelper()
        helper.setStateCallback(stateCallback)
    }

    companion object {
        private const val OPEN_TIMEOUT_MS = 15_000L

        @Volatile
        private var instance: UvcCameraSource? = null

        fun get(context: Context): UvcCameraSource =
            instance ?: synchronized(this) {
                instance ?: UvcCameraSource(context).also { instance = it }
            }

        fun peek(): UvcCameraSource? = instance

        fun isVideoDevice(device: UsbDevice): Boolean {
            if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) return true
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) return true
            }
            return false
        }
    }

    // ==================== 设备与生命周期 ====================

    fun hasDevice(): Boolean = findDevice() != null

    private fun findDevice(): UsbDevice? {
        return try {
            val usb = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
            usb.deviceList.values.firstOrNull { isVideoDevice(it) }
        } catch (e: Throwable) {
            Log.w(tag, "枚举 USB 设备失败: ${e.message}")
            null
        }
    }

    /** 优先 720p，避免 1080p NV21 转换 + VP8 软编拖垮电视。 */
    private fun preferredSize(): Size? {
        val sizes = runCatching { helper.supportedSizeList }.getOrNull() ?: return null
        if (sizes.isEmpty()) return null
        sizes.firstOrNull { it.width == 1280 && it.height == 720 }?.let { return it }
        return sizes.filter { it.width * it.height <= 1280 * 720 }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }
    }

    /** 打开摄像头（可能弹出 USB 授权框），可重复调用。 */
    fun open() {
        if (opened || opening) return
        val device = findDevice() ?: run {
            Log.w(tag, "未发现 UVC 摄像头")
            return
        }
        opening = true
        sizeFallbackTried = false
        cameraDevice = device
        handler.removeCallbacks(openTimeout)
        handler.postDelayed(openTimeout, OPEN_TIMEOUT_MS)
        Log.i(tag, "选中 UVC 设备: ${device.productName} (${device.vendorId}:${device.productId})")
        helper.selectDevice(device)
    }

    /** 创建本次通话使用的采集器；同一时刻只保留一个。 */
    fun createVideoCapturer(): UvcVideoCapturer {
        val capturer = UvcVideoCapturer()
        capturer.updateFrameSize(frameWidth, frameHeight)
        activeCapturer = capturer
        return capturer
    }

    /** 本地预览：Surface/SurfaceTexture 创建后调用。 */
    fun startPreview(target: Any) {
        surfaces.add(target)
        Log.i(tag, "startPreview target=${target.javaClass.simpleName} opened=$opened surfaces=${surfaces.size}")
        if (opened) {
            runCatching { helper.addSurface(target, false) }
                .onFailure { Log.w(tag, "添加预览 surface 失败: ${it.message}") }
        } else {
            open()
        }
    }

    /** 本地预览：Surface/SurfaceTexture 销毁后调用。 */
    fun stopPreview(target: Any) {
        surfaces.remove(target)
        Log.i(tag, "stopPreview target=${target.javaClass.simpleName} surfaces=${surfaces.size}")
        runCatching { helper.removeSurface(target) }
            .onFailure { Log.w(tag, "移除预览 surface 失败: ${it.message}") }
    }

    /** 关闭摄像头（退出通话/应用时）。 */
    fun close() {
        handler.removeCallbacks(openTimeout)
        opening = false
        opened = false
        activeCapturer = null
        surfaces.clear()
        cameraDevice = null
        runCatching { helper.stopPreview() }
        runCatching { helper.closeCamera() }
        Log.i(tag, "UVC 已释放")
    }
}
