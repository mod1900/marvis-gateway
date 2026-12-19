package app.marvis.gateway.proxy

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/** Best-effort LAN IPv4 for showing a connectable URL; no extra permissions needed. */
object ProxyNetwork {
    fun lanIpv4(): String? = runCatching {
        val candidates = mutableListOf<Pair<String, String>>()
        Collections.list(NetworkInterface.getNetworkInterfaces()).forEach { network ->
            if (!network.isUp || network.isLoopback || network.isVirtual) return@forEach
            Collections.list(network.inetAddresses).forEach { address ->
                if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                    address.hostAddress?.let { candidates.add(network.name.orEmpty() to it) }
                }
            }
        }
        candidates.sortedWith(
            compareBy<Pair<String, String>> { interfaceScore(it.first) }
                .thenBy { addressScore(it.second) },
        ).firstOrNull()?.second
    }.getOrNull()

    fun lanUrl(port: Int): String? =
        lanIpv4()?.let { "http://$it:$port/v1" }

    private fun interfaceScore(name: String): Int = when {
        name.startsWith("wlan") || name.startsWith("wifi") -> 0
        name.startsWith("ap") || name.contains("softap") -> 1
        name.startsWith("eth") -> 2
        name.startsWith("tun") || name.startsWith("ppp") -> 4
        else -> 3
    }

    private fun addressScore(address: String): Int = when {
        address.startsWith("192.168.") -> 0
        address.startsWith("10.") -> 1
        172 in 16..31 && address.startsWith("172.") -> 2
        else -> 3
    }
}
