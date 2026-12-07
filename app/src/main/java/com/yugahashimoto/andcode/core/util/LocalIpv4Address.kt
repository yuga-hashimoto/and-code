package com.yugahashimoto.andcode.core.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address

/**
 * The device's own IPv4 address on a LAN interface, or null when there is none.
 *
 * Wireless debugging's pairing service does not answer on the loopback interface, so pairing from
 * inside the device has to go to the LAN address - the one shown next to "IP address & port" on the
 * system's Wireless debugging screen. Only Wi-Fi and Ethernet qualify: cellular addresses cannot
 * reach the pairing service, and a VPN (including VPN-over-Wi-Fi) exposes a tunnel address that is
 * not listening either. Returns null when no such address exists; the caller decides what to do
 * without one.
 */
fun localIpv4Address(context: Context): String? {
    val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
    return connectivity.allNetworks.asSequence()
        .filter { network -> connectivity.isLanCandidate(network) }
        .mapNotNull { connectivity.getLinkProperties(it) }
        .flatMap { properties -> properties.linkAddresses.asSequence() }
        .map { it.address }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }
        ?.hostAddress
}

private fun ConnectivityManager.isLanCandidate(network: Network): Boolean {
    val capabilities = getNetworkCapabilities(network) ?: return false
    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
    return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
}
