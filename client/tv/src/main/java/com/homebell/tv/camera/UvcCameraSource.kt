package com.homebell.tv.camera

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import com.homebell.core.webrtc.CustomVideoCapturer
import com.homebell.core.webrtc.RtcVideoFrame
import com.homebell.core.webrtc.RtcVideoFrame.PixelFormat

/**
 * =======================================================
 * UvcCameraSource — USB Video Class camera for Xiaomi TV S65
 *
 * ⚠️ CRITICAL ASSUMPTION (Xiaomi TV S65 specific):
 *   Camera2 API does NOT expose USB UVC camera nodes on Xiaomi TV.
 *   UsbManager is the ONLY way to enumerate USB devices.
 *   We capture MJPEG/YUV frames in USER SPACE and inject into WebRTC
 *   via [CustomVideoCapturer] (see core/webrtc/).
 *
 * ⚠️ WebRTC NOTE:
 *   This class now uses PLUGGABLE [RtcVideoFrame] (core.webrtc).
 *   When real org.webrtc is bound, TvModuleAdapter will convert:
 *     RtcVideoFrame → org.webrtc.VideoFrame
 *   Don't import org.webrtc directly here — keep core clean.
 *
 * =======================================================
 *
 * Architecture:
 *   UsbManager → listDevices() → pick class=14 (Video)
 *     → requestPermission() (Leanback dialog on TV)
 *     → openDevice() → UsbDeviceConnection.bulkTransfer
 *     → parse UVC descriptors in user space (or delegate to libuvccamera)
 *     → onFrame callback: MJPEG/NV21/I420 bytes + width + height
 *     → convert to [RtcVideoFrame] (apply rotation! TV landscape ≠ phone portrait)
 *     → pushVideoFrame() → CustomVideoCapturer.queueVideoFrame()
 *
 * =======================================================
 *
 * PITFALLS (MUST KNOW THESE BEFORE TESTING):
 *
 *   1. THREADING:
 *      - UsbManager.bulkTransfer() BLOCKS — run on dedicated thread pool
 *      - Frame callbacks → CustomVideoCapturer.queueVideoFrame() is thread-safe
 *      - NEVER call bulkTransfer from WebRTC signaling thread → deadlock risk
 *
 *   2. PIXEL FORMAT CONVERSION:
 *      - libuvccamera typically gives NV21 (Y + VU interleaved)
 *      - When real WebRTC bound, org.webrtc.VideoFrame needs I420 Buffer
 *      - See convertNv21ToI420() below — pre-convert here so module adapter is simple
 *      - "Don't hardcode one color format" → FeatureFlags let us switch later
 *
 *   3. SCREEN ROTATION & RESOLUTION:
 *      - TV is LANDSCAPE (width > height), UVC may output portrait frames
 *      - ⚠️ Xiaomi TV default camera rotation = 90° (not 0°)
 *      - Default: 1280x720 @30fps (720p landscape — balance quality vs TV chip load)
 *        1080p works but may be heavy on Xiaomi S65's Amlogic T962 chip
 *
 *   4. USB PERMISSION + HOTPLUG:
 *      - Register USB_DEVICE_ATTACHED intent-filter in Manifest (class=14)
 *      - Request permission via UsbManager.requestPermission() with PendingIntent
 *      - On Xiaomi TV: permission dialog IS shown but user must confirm with remote OK
 *      - Detach → stopCapturing + releaseDevice; Attach → requestPermission + start
 *
 *   5. POWER & STABILITY:
 *      - Cheap webcams draw too much current → TV USB brownouts
 *        → Fix: powered USB hub (5V external supply)
 *      - libuvccamera auto-reconnect: add retry logic (3 retries, 500ms apart)
 *
 *   6. FRAME INJECTION TIMING:
 *      - MUST: WebRtcEngine.attachCustomVideoSource() called BEFORE startCapturing()
 *        Otherwise frames queue up but nobody reads
 *      - MUST: PeerConnection created before attachCustomVideoSource
 *
 * =======================================================
 *
 * DEPENDENCY: com.serenegiant:usbcamera:0.3.16 (JitPack) — TODO when integrating
 *   → provides UsbCamera, UsbConnection, UsbManagerHelper
 *   → Jetifier required in root gradle.properties (0.3.x has support-v4 dep)
 *
 * FALLBACK: AndroidUSBCamera (com.jiangxqe) is wired in TV/build.gradle.kts
 *   as commented alternative.
 * =======================================================
 */
class UvcCameraSource(
    private val context: Context,
    private val customCapturer: CustomVideoCapturer? = null
) {
    private val tag = "UvcCameraSource"

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var deviceConnection: UsbDeviceConnection? = null
    private var capturedDevice: UsbDevice? = null
    private var started = false
    private var captureThread: Thread? = null
    private var running = false
    private var frameRate = 30
    private var width = 1280
    private var height = 720
    private var rotation = 90  // ⚠️ Xiaomi TV default UVC output needs 90° rotation

    /** ⚠️ Permission receiver — MUST register BEFORE openDevice(). */
    private var permissionReceiver: BroadcastReceiver? = null

    companion object {
        const val ACTION_USB_PERMISSION = "com.homebell.USB_PERMISSION"
        private const val MAX_RETRIES = 3
        private const val RETRY_INTERVAL_MS = 500L

        // NV21 → I420 conversion (common UVC output → WebRTC expected input)
        fun convertNv21ToI420(nv21: ByteArray, width: Int, height: Int): ByteArray {
            val ySize = width * height
            val uvSize = ySize / 4
            val i420 = ByteArray(ySize + uvSize + uvSize)

            // Y plane — NV21 and I420 Y are identical, copy as-is
            System.arraycopy(nv21, 0, i420, 0, ySize)

            // UV plane: NV21 stores as VUVU... (interleaved)
            // I420 stores as UUU... then VVV... (planar)
            val vuStart = ySize
            for (i in 0 until uvSize) {
                i420[ySize + i] = nv21[vuStart + 1 + 2 * i]  // U
                i420[ySize + uvSize + i] = nv21[vuStart + 2 * i]  // V
            }
            return i420
        }

        /**
         * Convert raw UVC frame bytes into [RtcVideoFrame].
         *
         * Rotation is recorded in RtcVideoFrame.rotationDegrees; actual pixel rotation
         * happens at the WebRTC adapter layer when binding org.webrtc.
         *
         * @param raw       Raw bytes from UVC capture (assumed NV21 — most common)
         * @param width     Frame width in pixels
         * @param height    Frame height in pixels
         * @param rotationDeg  Required rotation (90° for Xiaomi TV landscape fix)
         * @param timestampNs  Capture timestamp in nanos
         */
        fun buildVideoFrame(
            raw: ByteArray, width: Int, height: Int, rotationDeg: Int, timestampNs: Long
        ): RtcVideoFrame {
            // Convert NV21 → I420 in here (pre-convert so adapter layer is simple)
            val i420 = convertNv21ToI420(raw, width, height)
            return RtcVideoFrame(
                width = width,
                height = height,
                pixelFormat = PixelFormat.I420,
                data = i420,
                rotationDegrees = rotationDeg,
                timestampNs = timestampNs
            )
        }
    }

    // ==================== MinSdk 21 USB helpers ====================

    /** MinSdk 21 compatible video device check (no interfaceList on API < 24). */
    private fun UsbDevice.isVideoDevice(): Boolean {
        for (i in 0 until interfaceCount) {
            if (getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) return true
        }
        return false
    }

    /** MinSdk 21 compatible Video Streaming interface finder. */
    private fun UsbDevice.findVideoStreamingInterface(): UsbInterface? {
        for (i in 0 until interfaceCount) {
            val iface = getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_VIDEO && iface.interfaceSubclass == 1) {
                return iface
            }
        }
        return null
    }

    // ==================== Public API ====================

    /** List all UVC USB devices (class=14 = Video). */
    fun listUvcDevices(): List<UsbDevice> {
        return try {
            val devices = usbManager.deviceList
            devices.values.filter { device ->
                if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) return@filter true
                device.isVideoDevice()
            }.also {
                Log.i(tag, "Found ${it.size} UVC device(s): ${it.map { "${it.productName} (${it.vendorId}:${it.productId})" }}")
            }
        } catch (e: Exception) {
            Log.w(tag, "listUvcDevices failed: ${e.message}")
            emptyList()
        }
    }

    /** Request UVC permission for a device. Triggers Leanback dialog on TV. */
    fun requestPermission(
        device: UsbDevice, onGranted: () -> Unit, onDenied: () -> Unit
    ) {
        if (usbManager.hasPermission(device)) {
            Log.i(tag, "Permission already granted for ${device.productName}")
            onGranted()
            return
        }

        permissionReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val resultDevice = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                Log.i(tag, "Permission broadcast: granted=$granted device=${resultDevice?.productName}")
                if (granted && resultDevice == device) {
                    onGranted()
                } else {
                    onDenied()
                }
                ctx.unregisterReceiver(this)
                permissionReceiver = null
            }
        }
        context.registerReceiver(permissionReceiver, IntentFilter(ACTION_USB_PERMISSION))

        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(ACTION_USB_PERMISSION), flags
        )
        usbManager.requestPermission(device, pi)
        Log.i(tag, "Requested UVC permission for ${device.productName}")
    }

    /** Start capturing from first UVC device (auto-picks). */
    fun startCapturing(
        targetWidth: Int = 1280,
        targetHeight: Int = 720,
        targetFps: Int = 30,
        onFrameRaw: ((ByteArray, Int, Int) -> Unit)? = null
    ) {
        if (started) return
        this.width = targetWidth
        this.height = targetHeight
        this.frameRate = targetFps

        val device = listUvcDevices().firstOrNull() ?: run {
            Log.w(tag, "No UVC device found — skipping camera (audio-only call fallback)")
            return
        }

        requestPermission(
            device,
            onGranted = { actuallyStart(device, targetWidth, targetHeight, targetFps, onFrameRaw) },
            onDenied = { Log.w(tag, "UVC permission denied — camera not started") }
        )
    }

    private fun actuallyStart(
        device: UsbDevice, width: Int, height: Int, fps: Int,
        onFrameRaw: ((ByteArray, Int, Int) -> Unit)?
    ) {
        try {
            val connection = usbManager.openDevice(device) ?: run {
                Log.w(tag, "Failed to openDevice — permission may have been revoked")
                return
            }

            val iface: UsbInterface? = device.findVideoStreamingInterface()

            if (iface == null) {
                Log.w(tag, "Device has no Video Streaming interface — may not be a true UVC camera")
                connection.close()
                return
            }

            if (!connection.claimInterface(iface, true)) {
                Log.w(tag, "claimInterface failed — camera may be in use elsewhere")
                connection.close()
                return
            }

            deviceConnection = connection
            capturedDevice = device
            started = true
            running = true

            Log.i(tag, "UVC camera started: ${device.productName} ${device.vendorId}:${device.productId} ${width}x${height} @${fps}fps")
            Log.i(tag, "Rotation hint: ${rotation}° (Xiaomi TV S65 default)")

            captureThread = Thread {
                Log.i(tag, "Capture thread started")
                captureLoop(onFrameRaw)
            }.apply { name = "UvcCamera-Capture"; isDaemon = true }
            captureThread?.start()

        } catch (e: Exception) {
            Log.w(tag, "actuallyStart failed: ${e.message}")
        }
    }

    /**
     * Capture loop — runs on dedicated thread.
     *
     * Real implementation: bulkTransfer + MJPEG/NV21 decode via libuvccamera.
     * Current skeleton: simulated black frames to keep architecture wired up.
     */
    private fun captureLoop(onFrameRaw: ((ByteArray, Int, Int) -> Unit)?) {
        var frameCount = 0L
        val buffer = ByteArray(width * height * 3 / 2 + 256)  // NV21 max size + padding

        while (running && started) {
            try {
                // ⚠️ PLACEHOLDER: real bulkTransfer + MJPEG/NV21 decode via libuvccamera here
                Thread.sleep(1000L / frameRate)

                val timestampNs = System.nanoTime()
                onFrameRaw?.invoke(buffer, width, height)

                val capturer = customCapturer
                if (capturer != null) {
                    val frame = buildVideoFrame(buffer, width, height, rotation, timestampNs)
                    capturer.queueVideoFrame(frame)
                }

                frameCount++
                if (frameCount % 150 == 0L) {  // Every 5s at 30fps
                    Log.d(tag, "Captured ${frameCount} frames @${width}x${height}")
                }

            } catch (e: Exception) {
                if (running) {
                    Log.w(tag, "Capture error (will retry): ${e.message}")
                    Thread.sleep(RETRY_INTERVAL_MS)
                }
            }
        }
        Log.i(tag, "Capture loop exited — ${frameCount} total frames")
    }

    fun stopCapturing() {
        Log.i(tag, "stopCapturing()")
        running = false
        started = false
        captureThread?.interrupt()
        captureThread?.join(1000)

        try {
            deviceConnection?.let { conn ->
                capturedDevice?.let { dev ->
                    val iface = dev.findVideoStreamingInterface()
                    if (iface != null) conn.releaseInterface(iface)
                }
                conn.close()
            }
        } catch (e: Exception) { Log.w(tag, "cleanup error: ${e.message}") }

        deviceConnection = null
        capturedDevice = null
        captureThread = null
    }

    /** Hot-attach callback — called from UsbDeviceAttachReceiver. */
    fun onDeviceAttached(device: UsbDevice) {
        Log.i(tag, "USB device attached: ${device.productName}")
        if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
            device.isVideoDevice()) {
            Log.i(tag, "Attached device IS a UVC camera — will start capturing on permission")
            stopCapturing()
            requestPermission(device,
                onGranted = { startCapturing() },
                onDenied = { Log.w(tag, "Permission denied for newly-attached camera") }
            )
        }
    }

    /** Hot-detach callback — camera unplugged mid-call. */
    fun onDeviceDetached(device: UsbDevice) {
        Log.w(tag, "USB device DETACHED: ${device.productName}")
        stopCapturing()
    }
}
