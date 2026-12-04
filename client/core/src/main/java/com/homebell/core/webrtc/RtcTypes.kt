package com.homebell.core.webrtc

/**
 * =======================================================
 * RtcTypes — PLUGGABLE placeholder types for WebRTC.
 *
 * Why not just import org.webrtc.*?
 *   → org.webrtc:google-webrtc was published on JCenter (shut down 2021).
 *   → Maven Central mirrors are unreliable (Stream mirror missing versions).
 *   → Core module must compile WITHOUT a hard dep on any specific WebRTC SDK.
 *
 * How real WebRTC binds in:
 *   1. TV/mobile modules add their own WebRTC dependency when ready:
 *        implementation("io.getstream.webrtc:google-webrtc:<version>")
 *   2. Module-level wrapper (e.g., TvWebRtcEngine) maps:
 *        RtcIceCandidate ← org.webrtc.IceCandidate
 *        RtcVideoFrame   ← org.webrtc.VideoFrame
 *        ...etc
 *   3. When org.webrtc artifact is confirmed stable, we re-bind here directly.
 *
 * Current status: SKELETON — types are simple data holders.
 * Real conversion logic lives in module-level adapters (step 9+).
 * =======================================================
 */

// --- ICE ---
data class RtcIceCandidate(
    val sdpMid: String?,
    val sdpMLineIndex: Int,
    val candidate: String
) {
    // Mirror org.webrtc.IceCandidate.foundation for logging
    val foundation: String get() = candidate.substringBefore(' ')
}

// --- SDP ---
data class RtcSessionDescription(
    val type: Type,
    val description: String
) {
    enum class Type { OFFER, ANSWER }
}

// --- MediaConstraints (used by createOffer/createAnswer) ---
data class RtcMediaConstraints(
    val mandatory: List<KeyValuePair> = emptyList(),
    val optional: List<KeyValuePair> = emptyList()
) {
    data class KeyValuePair(val key: String, val value: String)
}

// --- Video Frame (raw pixel data from UVC Camera or CameraX) ---
data class RtcVideoFrame(
    val width: Int,
    val height: Int,
    val pixelFormat: PixelFormat,  // NV21, I420, MJPEG, etc
    val data: ByteArray,           // raw pixel bytes
    val rotationDegrees: Int = 0,  // TV UVC default: 90° (landscape vs portrait)
    val timestampNs: Long = System.nanoTime()
) {
    enum class PixelFormat { NV21, I420, YUY2, MJPEG }
    // Buffer for org.webrtc.VideoFrame.Buffer — will be VideoFrame.Buffer.wrap() bound later
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RtcVideoFrame) return false
        return width == other.width && height == other.height &&
                pixelFormat == other.pixelFormat && data.contentEquals(other.data)
    }
    override fun hashCode(): Int = (width * 31 + height).times(31) + data.contentHashCode()
}

// --- Custom Video Capturer (for TV UVC path) ---
interface RtcVideoCapturer {
    val isScreencast: Boolean get() = false

    fun initialize(observer: CapturerObserver)
    fun startCapture(width: Int, height: Int, fps: Int)
    fun stopCapture()
    fun changeCaptureFormat(width: Int, height: Int, fps: Int) {}
    fun dispose()

    interface CapturerObserver {
        fun onCapturerStarted(success: Boolean)
        fun onCapturerStopped()
        fun onFrameCaptured(frame: RtcVideoFrame?)
    }
}

// --- PeerConnection state ---
enum class RtcIceConnectionState { NEW, CHECKING, CONNECTED, COMPLETED, FAILED, DISCONNECTED, CLOSED }

// --- Generic "peer connection handle" (opaque — module binds concrete impl) ---
// When real org.webrtc is present, this becomes an actual PeerConnection.
class RtcPeerConnectionHandle

// --- Generic MediaStream handle ---
class RtcMediaStream(val id: String)
