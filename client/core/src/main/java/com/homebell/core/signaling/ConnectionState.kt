package com.homebell.core.signaling

/**
 * WebSocket connection state — used by SignalingClient and UI.
 *
 * State transitions:
 *   DISCONNECTED → CONNECTING → CONNECTED → DISCONNECTED (on failure)
 *   DISCONNECTED → CONNECTING → FAILED → DISCONNECTED (on terminal failure)
 *   DISCONNECTED → RECONNECTING → CONNECTED (auto-reconnect path)
 */
enum class ConnectionState {
    DISCONNECTED,    // No connection
    CONNECTING,      // Opening WebSocket
    CONNECTED,       // WebSocket open, REGISTER sent, heartbeats flowing
    RECONNECTING,    // Auto-reconnecting with backoff
    FAILED,          // Terminal failure (won't auto-reconnect)
    NETWORK_LOSS     // Lost network (Android N+ callback)
}
