package com.qtide.core.util

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * Local network helpers for LAN sharing (release 1.4.5):
 *  - [interfaceHosts] lists the device's own interface literals in URL/Host-header form
 *    (IPv4 dotted quad, IPv6 in brackets) so the server can accept LAN `Host` headers while
 *    still rejecting arbitrary / DNS-rebound hostnames;
 *  - [lanIpv4] picks the most likely Wi-Fi/Ethernet IPv4 address for the copyable LAN address.
 */
object LocalHosts {
    /** Every non-loopback, non-link-local address of an up interface, formatted for a Host header. */
    fun interfaceHosts(): Set<String> {
        val out = LinkedHashSet<String>()
        for (nif in interfaces()) {
            if (!nif.isUp || nif.isLoopback) continue
            for (address in nif.inetAddresses) {
                if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isAnyLocalAddress) continue
                val host = address.hostAddress?.substringBefore('%')?.takeIf { it.isNotEmpty() } ?: continue
                when (address) {
                    is Inet6Address -> out += "[${host.lowercase()}]"
                    is Inet4Address -> out += host
                }
            }
        }
        return out
    }

    /** All site-local IPv4 addresses (Wi-Fi/Ethernet ranked first). */
    fun lanIpv4All(): List<String> {
        val candidates = ArrayList<Pair<Int, String>>()
        for (nif in interfaces()) {
            if (!nif.isUp || nif.isLoopback) continue
            val rank = interfaceRank(nif.name)
            for (address in nif.inetAddresses) {
                if (address !is Inet4Address) continue
                if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isAnyLocalAddress) continue
                if (!address.isSiteLocalAddress) continue
                val host = address.hostAddress?.takeIf { it.isNotEmpty() } ?: continue
                candidates += rank to host
            }
        }
        return candidates.sortedWith(compareBy({ it.first }, { it.second })).map { it.second }.distinct()
    }

    /** First site-local IPv4 (Wi-Fi/Ethernet first), or null when offline / not on a LAN. */
    fun lanIpv4(): String? = lanIpv4All().firstOrNull()

    /** Serialises a host literal for inclusion in a URL / `Host` header (brackets IPv6). */
    fun hostLiteral(raw: String): String {
        val host = raw.trim().lowercase().removePrefix("[").removeSuffix("]")
        return if (host.contains(':')) "[$host]" else host
    }

    private fun interfaceRank(rawName: String): Int {
        val name = rawName.lowercase()
        return when {
            name.startsWith("wlan") || name.startsWith("wifi") || name.contains("wi-fi") ||
                name.contains("wireless") -> 0
            name.startsWith("eth") || name.startsWith("en") || name.contains("ethernet") -> 1
            name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("rndis") ||
                name.startsWith("usb") -> 2
            else -> 3
        }
    }

    private fun interfaces(): List<NetworkInterface> =
        try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
}
