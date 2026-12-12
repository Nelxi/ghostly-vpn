package app.ghostly.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import app.ghostly.core.vpn.NetType
import app.ghostly.core.vpn.ProbeNetwork

/** Prefer the app's active physical path, not a Wi-Fi adapter that happens to be up. */
@Suppress("DEPRECATION")
internal fun Context.physicalNetwork(): ProbeNetwork {
    val unknown = ProbeNetwork(NetType.UNKNOWN)
    val cm = getSystemService(ConnectivityManager::class.java) ?: return unknown
    fun physical(network: Network): ProbeNetwork? {
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetType.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetType.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetType.CELLULAR
            else -> NetType.UNKNOWN
        }
        return ProbeNetwork(type, network.networkHandle)
    }
    return try {
        val active = cm.activeNetwork ?: return unknown
        physical(active)?.let { return it }
        // A VPN can be the app's default. Do not invent a physical path if several remain.
        cm.allNetworks.mapNotNull(::physical).singleOrNull() ?: unknown
    } catch (_: SecurityException) {
        unknown
    }
}
