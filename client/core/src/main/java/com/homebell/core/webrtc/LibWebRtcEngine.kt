package com.homebell.core.webrtc

import android.util.Log

/**
 * =======================================================
 * StubWebRtcEngine — PLACEHOLDER until real WebRTC is bound.
 *
 * This class satisfies [WebRtcEngine] interface so that:
 *   1. Core module compiles with zero org.webrtc dependency
 *   2. TV/mobile modules can start wiring signaling + state machine
 *   3. When WebRTC artifact is confirmed, we replace this with real impl
 *
 * Real implementation: [LibWebRtcEngine] — lives in the module that adds
 *   implementation("io.getstream.webrtc:google-webrtc:<version>")
 *
 * What StubWebRtcEngine does:
 *   - ALL methods are no-ops (or pass data straight to observer)
 *   - ICE/SDP/MediaStream types are our [RtcTypes.kt] placeholders
 *   - CustomVideoCapturer is [CustomVideoCapturer] below (also placeholder)
 *
 * When to swap in real WebRTC:
 *   1. Verify Maven artifact available: curl on Maven Central / Stream / Google
 *   2. Add dependency to core/build.gradle.kts
 *   3. Create LibWebRtcEngine (mirrors the previous version that had org.webrtc imports)
 *   4. Change WebRtcEngine.Factory.create() → return LibWebRtcEngine()
 *   5. UvcCameraSource.bindRealWebRtc() — maps RtcVideoFrame → org.webrtc.VideoFrame
 * =======================================================
 */
class StubWebRtcEngine : WebRtcEngine {

    private val tag = "StubWebRtcEngine"
    private var observer: WebRtcEngine.EngineObserver? = null
    private var customCapturer: RtcVideoCapturer? = null

    override fun initialize(observer: WebRtcEngine.EngineObserver) {
        this.observer = observer
        Log.i(tag, "Stub engine initialized — real WebRTC not yet bound")
    }

    override fun close() { hangup() }

    override fun createPeerConnection(): RtcPeerConnectionHandle? {
        Log.i(tag, "createPeerConnection() — stub")
        return RtcPeerConnectionHandle()
    }

    override fun addLocalStream(stream: RtcMediaStream) {
        Log.i(tag, "addLocalStream(${stream.id}) — stub")
    }

    override fun removeLocalStream() { Log.i(tag, "removeLocalStream() — stub") }

    override fun closePeerConnection() { Log.i(tag, "closePeerConnection() — stub") }

    override fun createOffer(constraints: RtcMediaConstraints) {
        Log.i(tag, "createOffer() — stub")
        // For smoke testing: generate a fake SDP so signaling path can be exercised
        val fakeSdp = RtcSessionDescription(
            type = RtcSessionDescription.Type.OFFER,
            description = "v=0\r\no=- 0 0 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\n"
        )
        observer?.onLocalDescription(fakeSdp)
    }

    override fun createAnswer(constraints: RtcMediaConstraints) {
        Log.i(tag, "createAnswer() — stub")
        val fakeSdp = RtcSessionDescription(
            type = RtcSessionDescription.Type.ANSWER,
            description = "v=0\r\no=- 0 0 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\n"
        )
        observer?.onLocalDescription(fakeSdp)
    }

    override fun setLocalDescription(sdp: RtcSessionDescription) {
        Log.i(tag, "setLocalDescription(${sdp.type}) — stub")
        observer?.onLocalDescription(sdp)
    }

    override fun setRemoteDescription(sdp: RtcSessionDescription) {
        Log.i(tag, "setRemoteDescription(${sdp.type}) — stub")
        if (sdp.type == RtcSessionDescription.Type.OFFER) {
            observer?.onRemoteDescriptionRequired()
        }
    }

    override fun addRemoteIceCandidate(candidate: RtcIceCandidate) {
        Log.d(tag, "addRemoteIceCandidate(${candidate.candidate}) — stub")
    }

    override fun attachCustomVideoSource(
        capturer: RtcVideoCapturer, width: Int, height: Int, fps: Int
    ) {
        Log.i(tag, "attachCustomVideoSource ${width}x${height} @${fps}fps — stub")
        this.customCapturer = capturer
        capturer.startCapture(width, height, fps)
    }

    override fun injectVideoFrame(frame: RtcVideoFrame) {
        // Stub engine doesn't deliver frames to PeerConnection (it doesn't exist)
        // But we DO log to confirm UVC → capturer path is wired
        Log.v(tag, "injectVideoFrame ${frame.width}x${frame.height} fmt=${frame.pixelFormat} — stub")
    }

    override fun detachCustomVideoSource() {
        Log.i(tag, "detachCustomVideoSource() — stub")
        customCapturer?.stopCapture()
        customCapturer = null
    }

    override fun hangup() {
        Log.i(tag, "hangup() — stub teardown")
        detachCustomVideoSource()
        closePeerConnection()
    }
}

// ============================================================
// CustomVideoCapturer — TV UVC path, PLACEHOLDER impl.
//
// Real impl uses ConcurrentLinkedQueue + deliverFrame() to feed
// org.webrtc.VideoCapturer.observer.onFrameCaptured().
// Current stub: just stores frames in a queue for debugging.
// ============================================================

class CustomVideoCapturer : RtcVideoCapturer {

    private val tag = "CustomVideoCapturer"
    private var running = false
    private val pendingFrames = java.util.concurrent.ConcurrentLinkedQueue<RtcVideoFrame>()
    private var observer: RtcVideoCapturer.CapturerObserver? = null

    /** Called by UvcCameraSource on its callback thread. Thread-safe. */
    fun queueVideoFrame(frame: RtcVideoFrame) {
        if (!running) return
        // Cap queue — drop oldest if we fall behind (non-blocking camera thread)
        if (pendingFrames.size > 60) {
            pendingFrames.poll()  // drop oldest — 60 frames ≈ 2 seconds at 30fps
        }
        pendingFrames.offer(frame)
    }

    /** Called by engine on its signaling thread. */
    fun deliverFrame(frame: RtcVideoFrame) {
        observer?.onFrameCaptured(frame)
    }

    override fun initialize(observer: RtcVideoCapturer.CapturerObserver) {
        this.observer = observer
        Log.i(tag, "initialize()")
    }

    override fun startCapture(width: Int, height: Int, fps: Int) {
        running = true
        Log.i(tag, "startCapture() ${width}x${height} @${fps}fps")
        observer?.onCapturerStarted(true)

        // Frame-delivery loop — single daemon thread
        Thread {
            while (running) {
                val frame = pendingFrames.poll()
                if (frame != null) {
                    try {
                        deliverFrame(frame)
                    } catch (e: Exception) {
                        Log.w(tag, "deliverFrame error: ${e.message}")
                    }
                } else {
                    try { Thread.sleep(5) } catch (_: InterruptedException) {}
                }
            }
        }.apply { name = "CustomVideoCapturer-Loop"; isDaemon = true }.start()
    }

    override fun stopCapture() {
        running = false
        pendingFrames.clear()
        observer?.onCapturerStopped()
        Log.i(tag, "stopCapture()")
    }

    override fun dispose() {
        running = false
        pendingFrames.clear()
        observer = null
        Log.i(tag, "dispose()")
    }

    override val isScreencast: Boolean get() = false
}
