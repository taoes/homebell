package com.homebell.core.state

/**
 * =======================================================
 * CallState — single-source-of-truth for the call lifecycle.
 *
 * State Diagram:
 *
 *   IDLE ────────────────────────────────────────────────────┐
 *    │                                                        │
 *    ├─ call() ─────────────► CALLING                          │
 *    │                         │                               │
 *    │                         ├─ (server sends ACCEPT)        │
 *    │                         │    ► CONNECTED                │
 *    │                         │                               │
 *    ├─ (server sends RING)    │                               │
 *    │    ► RINGING ◄──────────┘                               │
 *    │      │                                                  │
 *    │      ├─ accept() ──────────► CONNECTED                  │
 *    │      ├─ reject() ──────────► IDLE                       │
 *    │      └─ timeout/ignore ────► IDLE                       │
 *    │                                                          │
 *    │                                                          │
 *    ▼                                                          ▼
 *   CONNECTED ── hangup() ──► HANGING_UP ──► IDLE
 *       │
 *       └─ (any state) → ERROR → auto-recover → IDLE
 *
 * DESIGN NOTE: This is a minimal state machine — intentionally no Composable
 * event types. State transitions are simple "new state based on event type".
 * CallStateMachine handles the reduce() logic.
 * =======================================================
 */
enum class CallState {
    /** Initial — no call in progress. */
    IDLE,
    /** Phone initiated call, waiting for TV to RING/ACCEPT. */
    CALLING,
    /** TV is ringing — phone sent RING, user can ACCEPT or REJECT. */
    RINGING,
    /** SDP exchanged, ICE connected, P2P mesh stream active. */
    CONNECTED,
    /** Party hung up, tearing down WebRTC. */
    HANGING_UP,
    /** Something broke — auto-recover to IDLE after logging. */
    ERROR
}

// Events that drive the state machine
sealed interface CallEvent {
    // Local actions
    data object Call : CallEvent          // User (phone) initiates call
    data object Accept : CallEvent        // User (tv) accepts incoming ring
    data object Reject : CallEvent        // User (tv) rejects incoming ring
    data object Hangup : CallEvent        // User hangs up

    // Remote signals (from server)
    data object IncomingRing : CallEvent   // TV side: server delivered RING
    data object IncomingAccept : CallEvent // Phone side: server delivered ACCEPT
    data object IncomingReject : CallEvent // Phone side: server delivered REJECT
    data object IncomingHangup : CallEvent // Either side: remote party hung up

    // WebRTC lifecycle
    data object Connected : CallEvent      // ICE connected, media flowing
    data object Disconnected : CallEvent   // PeerConnection dropped

    // System
    data class Error(val message: String) : CallEvent
    data object Recover : CallEvent        // Auto-recover to IDLE from ERROR
}
