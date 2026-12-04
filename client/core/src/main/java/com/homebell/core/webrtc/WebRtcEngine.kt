package com.homebell.core.webrtc

/**
 * =======================================================
 * WebRtcEngine — abstraction over WebRTC implementation.
 *
 * PLUGGABLE DESIGN: Core module has ZERO hard dependency on
 * org.webrtc:google-webrtc (JCenter artifact — shut down 2021).
 * All types used here are defined in [RtcTypes.kt] as placeholders.
 *
 * Real WebRTC binding happens in the TV/mobile module when they add:
 *   implementation("io.getstream.webrtc:google-webrtc:<version>")
 *
 * See [RtcTypes.kt] for the full pluggability explanation.
 * =======================================================
 *
 * Lifecycle:
 *   create() → addLocalStream() → createOffer() / setRemoteDescription()
 *            → onIceCandidate callback → exchange candidates via signaling
 *            → hangup() → close()
 *
 * Thread-safety (when real WebRTC is bound):
 *   All PeerConnection operations MUST run on the signaling thread.
 */
interface WebRtcEngine {

    // ==================== Setup ====================

    /** Initialize the engine. Call ONCE before anything else. */
    fun initialize(observer: EngineObserver)

    /** Clean shutdown — releases resources. */
    fun close()

    // ==================== PeerConnection Lifecycle ====================

    /** Create PeerConnection — STUN/TURN from FeatureFlags. */
    fun createPeerConnection(): RtcPeerConnectionHandle?

    /** Add local MediaStream (camera + mic) to the PeerConnection. */
    fun addLocalStream(stream: RtcMediaStream)

    /** Remove local stream on hangup. */
    fun removeLocalStream()

    /** Close PeerConnection. */
    fun closePeerConnection()

    // ==================== SDP Exchange ====================

    /** Create SDP offer (phone side calls this). */
    fun createOffer(constraints: RtcMediaConstraints = defaultConstraints())

    /** Create SDP answer (tv side calls this after receiving offer). */
    fun createAnswer(constraints: RtcMediaConstraints = defaultConstraints())

    /** Set local SDP (after createOffer/createAnswer). */
    fun setLocalDescription(sdp: RtcSessionDescription)

    /** Set remote SDP (after receiving from server). */
    fun setRemoteDescription(sdp: RtcSessionDescription)

    // ==================== ICE Candidates ====================

    /** Add remote ICE candidate (received from signaling server). */
    fun addRemoteIceCandidate(candidate: RtcIceCandidate)

    // ==================== ⚠️ Custom Video Source (Xiaomi TV UVC path) ====================
    // Xiaomi TV S65 does NOT expose USB UVC cameras through Camera2 API.
    // We capture via UsbManager + libuvccamera (user space),
    // then INJECT into WebRTC through this custom capturer interface.
    //
    // Phone side: normal CameraX (default path)
    // TV side:    UvcCameraSource → injectVideoFrame() (this path)

    /**
     * Attach a [RtcVideoCapturer] to PeerConnection's local video track.
     * Call this BEFORE addLocalStream — capturer feeds into the track.
     *
     * @param capturer our placeholder capturer (wraps TV UVC frames)
     * @param width    target resolution (default 1280 for 720p landscape)
     * @param height   target resolution height (default 720)
     * @param fps      target frame rate (default 30)
     */
    fun attachCustomVideoSource(
        capturer: RtcVideoCapturer,
        width: Int = 1280, height: Int = 720, fps: Int = 30
    )

    /**
     * Inject one video frame into the custom capturer.
     * Called from UvcCameraSource's onFrame callback.
     *
     * ⚠️ Thread must MATCH the engine's signaling thread — do NOT call
     *    from camera callback directly. Queue via a dispatcher.
     */
    fun injectVideoFrame(frame: RtcVideoFrame)

    /** Release custom capturer on hangup. */
    fun detachCustomVideoSource()

    // ==================== Call Teardown ====================

    /** Full teardown — PeerConnection + streams + factory. */
    fun hangup()

    // ==================== Defaults ====================

    fun defaultConstraints(): RtcMediaConstraints = RtcMediaConstraints(
        mandatory = listOf(
            RtcMediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"),
            RtcMediaConstraints.KeyValuePair("OfferToReceiveVideo", "true")
        )
    )

    // ==================== Observer (engine → app callbacks) ====================

    interface EngineObserver {
        fun onLocalDescription(sdp: RtcSessionDescription)
        fun onRemoteDescriptionRequired()
        fun onIceCandidate(candidate: RtcIceCandidate)
        fun onAddRemoteStream(stream: RtcMediaStream)
        fun onRemoveRemoteStream(stream: RtcMediaStream)
        fun onPeerConnectionStateChanged(state: RtcIceConnectionState)
        fun onError(message: String)
    }

    companion object Factory {
        /**
         * Create engine instance.
         * Currently: returns [StubWebRtcEngine] (compiles without WebRTC artifact).
         * Future: when io.getstream.webrtc:google-webrtc is bound in TV/mobile module,
         *   switch to returning the real impl via FeatureFlags.RTC_SDK.
         */
        fun create(): WebRtcEngine = StubWebRtcEngine()
    }
}
