package com.homebell.tv

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.homebell.tv.service.SignalingService

/**
 * =======================================================
 * NetworkMonitor — reacts to network connectivity changes.
 *
 * WHAT IT DOES:
 *   1. Registers NetworkCallback via ConnectivityManager.registerDefaultNetworkCallback
 *   2. On network change → calls SignalingService.onNetworkChanged()
 *   3. This resets SignalingClient's backoff counter and forces immediate reconnect
 *
 * WHY SEPARATE FROM SignalingClient?
 *   SignalingClient lives in core module (Android-agnostic).
 *   Android-specific network sensing belongs in TV layer.
 *   We don't want core module depending on android.net.
 *
 * PITFALLS:
 *   - On Android 12+ (API 31+), registerDefaultNetworkCallback() works
 *     without special permissions. Older APIs use unregisterNetworkCallback.
 *   - MUST call unregister() when Activity/Service is destroyed — memory leak!
 *   - Some TV ROMs have aggressive network permission gating —
 *     AndroidManifest needs ACCESS_NETWORK_STATE + ACCESS_WIFI_STATE
 * =======================================================
 */
class NetworkMonitor(private val context: Context) {

    private val tag = "NetworkMonitor"
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.i(tag, "Network available — triggering reconnect")
            SignalingService.start(context)
        }

        override fun onLost(network: Network) {
            Log.w(tag, "Network lost")
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val connected = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            Log.d(tag, "Network caps changed — hasInternet=$connected")
            if (connected) {
                // Reset backoff + reconnect
                SignalingService.start(context)
            }
        }

        override fun onUnavailable() {
            Log.w(tag, "Network unavailable (all networks lost)")
        }
    }

    /** Start monitoring — call once in SignalingService.onCreate or Activity.onCreate. */
    fun start() {
        if (registered) return
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
            registered = true
            Log.i(tag, "NetworkMonitor started")
        } catch (e: Exception) {
            Log.w(tag, "start() failed: ${e.message}")
        }
    }

    /** Cleanup — call in onDestroy. Prevents memory leak. */
    fun stop() {
        if (!registered) return
        try {
            cm.unregisterNetworkCallback(callback)
            registered = false
            Log.i(tag, "NetworkMonitor stopped")
        } catch (e: Exception) {
            Log.w(tag, "stop() failed: ${e.message}")
        }
    }

    /** Quick check: do we have internet? */
    fun isConnected(): Boolean {
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            false
        }
    }
}
