package com.homebell.core.util

import android.util.Log
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * =======================================================
 * NetworkAddressScanner — enumerate all IPv4/IPv6 addresses on this device.
 *
 * USED FOR:
 *   1. REGISTER message payload (localIp) — tells server our LAN IP
 *   2. ICE candidate context — helps IceCandidateSorter identify which
 *      candidates are LAN vs public
 *
 * Returns ONLY non-loopback, non-APIPA addresses.
 * IPv6 link-local (fe80::) is excluded — needs zoneId which breaks things.
 * =======================================================
 *
 * PITFALLS:
 *   - Android needs ACCESS_NETWORK_STATE + ACCESS_WIFI_STATE permissions
 *   - On some Android 12+ devices, NetworkInterface.getNetworkInterfaces()
 *     may return an empty list without android.permission.POST_NOTIFICATIONS —
 *     rare but documented. Add defensive null-checks.
 *   - VPN interfaces (tun0, wg0) may be included — filter them out if undesired.
 *   - On Android TV with Ethernet, eth0 IP is what we want.
 * =======================================================
 */
object NetworkAddressScanner {

    private val tag = "NetworkScanner"

    /** Get all usable addresses (IPv4 first, IPv6 second). */
    fun scan(): Addresses {
        val addresses = mutableListOf<String>()
        val ipv6 = mutableListOf<String>()

        try {
            val interfaces: List<NetworkInterface> = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (iface in interfaces) {
                // Skip virtual/loopback interfaces
                if (iface.isLoopback || !iface.isUp || iface.isPointToPoint) continue
                val ifaceName = iface.name.lowercase()
                // Skip VPN/tunnel/virtual adapters
                if (ifaceName.startsWith("tun") || ifaceName.startsWith("wg") ||
                    ifaceName.startsWith("ppp") || ifaceName.startsWith("veth")) continue

                val inetAddrs: List<InetAddress> = Collections.list(iface.inetAddresses)
                for (addr in inetAddrs) {
                    val hostAddr = addr.hostAddress ?: continue
                    if (addr.isLoopbackAddress) continue
                    // Skip IPv6 link-local (fe80::) — needs zoneId, breaks WebRTC
                    if (hostAddr.startsWith("fe80")) continue
                    if (addr.isSiteLocalAddress || addr.isLinkLocalAddress) {
                        // Link-local IPv4 (169.254.x.x) → skip
                        if (hostAddr.startsWith("169.254")) continue
                    }

                    if (addr is java.net.Inet6Address) {
                        ipv6.add(hostAddr)
                    } else {
                        addresses.add(hostAddr)  // IPv4 takes priority
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "scan() failed: ${e.message}")
        }

        val all = addresses + ipv6
        Log.d(tag, "scan() found ${all.size} addresses: $all")

        return Addresses(
            ipv4 = addresses,
            ipv6 = ipv6,
            primary = addresses.firstOrNull() ?: ipv6.firstOrNull() ?: "0.0.0.0"
        )
    }

    data class Addresses(
        val ipv4: List<String>,
        val ipv6: List<String>,
        val primary: String    // Best single IP (IPv4 if available)
    )

    /** Returns primary LAN address for REGISTER message. */
    fun primaryLanIp(): String = scan().primary
}
