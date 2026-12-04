package com.homebell.core.webrtc

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * TextureView 版视频渲染器。
 *
 * 为什么不用 org.webrtc.SurfaceViewRenderer：
 *   SurfaceView 依赖独立 Surface 图层，在部分 Android TV / 定制 ROM 上会被窗口层
 *   完全遮挡（解码、出帧都正常，但屏幕全黑）。TextureView 在窗口内部绘制，
 *   不依赖 Surface 合成/z-order，兼容性最好。
 */
class TextureViewRenderer @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextureView(context, attrs), VideoSink, TextureView.SurfaceTextureListener {

    private val eglRenderer = EglRenderer("HomeBell-TextureRenderer")
    private val drawer = GlRectDrawer()
    private var eglBase: EglBase? = null
    private var pendingSurface: SurfaceTexture? = null
    private var videoAspect = 0f
    private var scalingType = RendererCommon.ScalingType.SCALE_ASPECT_FIT
    private var initialized = false

    init {
        surfaceTextureListener = this
    }

    /**
     * 应在 addSink 之前调用一次。
     * @param sharedContext 采集/解码所用的 EGL 上下文，必须共享，否则纹理帧采样为黑。
     */
    fun init(sharedContext: EglBase.Context? = null) {
        if (initialized) return
        initialized = true
        val root = if (sharedContext != null) {
            EglBase.create(sharedContext, EglBase.CONFIG_PLAIN)
        } else {
            EglBase.create()
        }
        eglBase = root
        eglRenderer.init(root.eglBaseContext, EglBase.CONFIG_PLAIN, drawer)
        pendingSurface?.let { st ->
            pendingSurface = null
            eglRenderer.createEglSurface(st)
        }
    }

    fun setScalingType(type: RendererCommon.ScalingType) {
        scalingType = type
        updateTransform()
    }

    fun setMirror(mirror: Boolean) {
        eglRenderer.setMirror(mirror)
    }

    override fun onFrame(frame: VideoFrame) {
        val w = frame.buffer.width
        val h = frame.buffer.height
        if (w > 0 && h > 0) {
            // 摄像头/解码帧可能带 90/270 度旋转，宽高比需要按显示方向计算
            val rotation = frame.rotation
            val aspect = if (rotation == 90 || rotation == 270) {
                h.toFloat() / w.toFloat()
            } else {
                w.toFloat() / h.toFloat()
            }
            if (aspect != videoAspect) {
                videoAspect = aspect
                post { updateTransform() }
            }
        }
        eglRenderer.onFrame(frame)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateTransform()
    }

    /**
     * TextureView 默认会把画面拉伸铺满整个 View。
     * 这里按视频真实宽高比做变换：
     *   FIT  → 完整显示，留黑边
     *   FILL → 居中裁切，铺满且不变形
     */
    private fun updateTransform() {
        val w = width
        val h = height
        if (videoAspect <= 0f || w <= 0 || h <= 0) return
        val viewAspect = w.toFloat() / h.toFloat()
        val matrix = Matrix()
        if (scalingType == RendererCommon.ScalingType.SCALE_ASPECT_FIT) {
            if (videoAspect > viewAspect) {
                matrix.setScale(1f, viewAspect / videoAspect, w / 2f, h / 2f)
            } else {
                matrix.setScale(videoAspect / viewAspect, 1f, w / 2f, h / 2f)
            }
        } else {
            if (videoAspect > viewAspect) {
                matrix.setScale(videoAspect / viewAspect, 1f, w / 2f, h / 2f)
            } else {
                matrix.setScale(1f, viewAspect / videoAspect, w / 2f, h / 2f)
            }
        }
        setTransform(matrix)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        // 关键：SurfaceTexture 默认缓冲是 1x1，不显式设置会导致渲染结果不可见
        if (width > 0 && height > 0) surface.setDefaultBufferSize(width, height)
        if (initialized) {
            eglRenderer.createEglSurface(surface)
        } else {
            pendingSurface = surface
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !initialized) return
        surface.setDefaultBufferSize(width, height)
        eglRenderer.releaseEglSurface { eglRenderer.createEglSurface(surface) }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (initialized) {
            eglRenderer.releaseEglSurface { surface.release() }
        } else {
            surface.release()
        }
        return false
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    /** Activity onDestroy 时调用（需先 removeSink）。 */
    fun release() {
        try { eglRenderer.release() } catch (_: Throwable) {}
        try { drawer.release() } catch (_: Throwable) {}
        try { eglBase?.release() } catch (_: Throwable) {}
        eglBase = null
        initialized = false
    }
}
