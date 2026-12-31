package com.cth2216.voiscribe.sync

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.InetAddress
import javax.net.SocketFactory
import okhttp3.Dns

/** Use the same network for MagicDNS and sockets. Never fall back to a different VPN or the LAN. */
class TailscaleNetwork(val sockets: SocketFactory, val dns: Dns) {
    companion object {
        @Volatile
        internal var connectivity: ConnectivityManager? = null

        internal fun active(): TailscaleNetwork? {
            val manager = connectivity ?: return null
            val network = manager.activeNetwork ?: return null
            if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return null
            val addresses = manager.getLinkProperties(network)?.linkAddresses.orEmpty()
            if (addresses.none { isTunnelAddress(it.address) }) return null
            return TailscaleNetwork(network.socketFactory, object : Dns {
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            })
        }

        internal fun isTunnelAddress(address: InetAddress): Boolean =
            !address.isLoopbackAddress && PairingUriParser.isAllowedIpAddress(address)
    }
}
