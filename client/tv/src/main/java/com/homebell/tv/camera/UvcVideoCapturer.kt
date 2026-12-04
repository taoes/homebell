package com.homebell.tv.camera

import android.content.Context
import android.util.Log
import org.webrtc.CapturerObserver
import org.webrtc.JavaI420Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把 UVC 摄像头输出的 NV21 帧转换成 WebRTC 需要的 I420 VideoFrame。
 *
 * UVCAndroid 的 IFrameCallback 在 native 线程回调，这里先拷贝一帧到堆内存，
 * 再交给单线程池做颜色空间转换，避免阻塞取流线程；队列满时丢弃最旧的帧。
 */
class UvcVideoCapturer : VideoCapturer {

    private val tag = "UvcVideoCapturer"

    private val frameExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(2),
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    @Volatile
    private var observer: CapturerObserver? = null

    @Volatile
    private var frameWidth = 1280

    @Volatile
    private var frameHeight = 720

    private val running = AtomicBoolean(false)
    private val disposed = AtomicBoolean(false)
    private var deliveredFrames = 0L

    /** 电视端 CPU 较弱，限制送入编码器的帧率，避免 NV21/I420 拷贝 + VP8 软编打满 CPU。 */
    @Volatile
    private var lastAcceptedNs = 0L
    private val minFrameIntervalNs = 50_000_000L // ≈20fps

    /** UVC 回调线程调用：收到一帧 NV21。 */
    fun onNv21Frame(buffer: ByteBuffer, width: Int, height: Int) {
        if (!running.get() || disposed.get()) return
        val capturerObserver = observer ?: return

        val now = System.nanoTime()
        if (now - lastAcceptedNs < minFrameIntervalNs) return
        lastAcceptedNs = now

        val expected = width * height * 3 / 2
        val src = buffer.duplicate()
        src.rewind()
        if (src.remaining() < expected) {
            Log.w(tag, "帧数据不足: ${src.remaining()} < $expected")
            return
        }
        val copy = ByteArray(expected)
        src.get(copy, 0, expected)

        try {
            frameExecutor.execute {
                deliverNv21(copy, width, height, capturerObserver)
            }
        } catch (e: Throwable) {
            if (!disposed.get()) Log.w(tag, "帧任务提交失败: ${e.message}")
        }
    }

    private fun deliverNv21(nv21: ByteArray, width: Int, height: Int, capturerObserver: CapturerObserver) {
        if (!running.get() || disposed.get()) return
        try {
            val i420 = JavaI420Buffer.allocate(width, height)
            copyNv21ToI420(nv21, width, height, i420)

            val frame = VideoFrame(i420, 0, System.nanoTime())
            try {
                capturerObserver.onFrameCaptured(frame)
            } finally {
                frame.release()
            }

            deliveredFrames++
            if (deliveredFrames % 150L == 0L) {
                Log.d(tag, "已推送 ${deliveredFrames} 帧 ${width}x$height")
            }
        } catch (e: Throwable) {
            Log.w(tag, "NV21→I420 转换失败: ${e.message}")
        }
    }

    /**
     * NV21(VU 交错) → I420(UV 平面)。
     * 先按行把 U/V 解交错到临时数组（数组访问远快于逐字节写 DirectByteBuffer），再整平面拷贝。
     */
    private fun copyNv21ToI420(nv21: ByteArray, width: Int, height: Int, out: JavaI420Buffer) {
        copyPlane(nv21, 0, out.dataY, out.strideY, width, height)

        val uvWidth = width / 2
        val uvHeight = height / 2
        val ySize = width * height
        val u = ByteArray(uvWidth * uvHeight)
        val v = ByteArray(uvWidth * uvHeight)
        for (row in 0 until uvHeight) {
            val srcRow = ySize + row * width
            val dstRow = row * uvWidth
            for (col in 0 until uvWidth) {
                v[dstRow + col] = nv21[srcRow + col * 2]
                u[dstRow + col] = nv21[srcRow + col * 2 + 1]
            }
        }
        copyPlane(u, 0, out.dataU, out.strideU, uvWidth, uvHeight)
        copyPlane(v, 0, out.dataV, out.strideV, uvWidth, uvHeight)
    }

    private fun copyPlane(src: ByteArray, offset: Int, dst: ByteBuffer, dstStride: Int, width: Int, height: Int) {
        if (dstStride == width) {
            dst.put(src, offset, width * height)
        } else {
            for (row in 0 until height) {
                dst.put(row * dstStride, src, offset + row * width, width)
            }
        }
    }

    /** 摄像头实际输出尺寸变化后同步给帧转换。 */
    fun updateFrameSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            frameWidth = width
            frameHeight = height
        }
    }

    val currentWidth: Int get() = frameWidth
    val currentHeight: Int get() = frameHeight

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        context: Context?,
        capturerObserver: CapturerObserver?
    ) {
        observer = capturerObserver
        Log.i(tag, "initialize ${frameWidth}x$frameHeight")
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        lastAcceptedNs = 0L
        running.set(true)
        Log.i(tag, "startCapture 请求 ${width}x$height@$framerate（实际以 UVC 输出为准）")
    }

    override fun stopCapture() {
        if (!running.getAndSet(false)) return
        // 等已入队的帧处理完，避免 VideoSource 释放后仍有 onFrameCaptured 回调（native 崩溃）
        awaitFrameQueueDrained()
        Log.i(tag, "stopCapture")
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        updateFrameSize(width, height)
    }

    override fun isScreencast(): Boolean = false

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        running.set(false)
        awaitFrameQueueDrained()
        observer = null
        frameExecutor.shutdown()
        Log.i(tag, "dispose")
    }

    private fun awaitFrameQueueDrained() {
        try {
            val latch = CountDownLatch(1)
            frameExecutor.execute { latch.countDown() }
            latch.await(500, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }
}
