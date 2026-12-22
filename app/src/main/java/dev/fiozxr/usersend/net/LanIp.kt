package dev.fiozxr.usersend.net

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Finds the IPv4 addresses this device can be reached at on the current
 * Wi-Fi / hotspot network (e.g. 192.168.1.23 or 192.168.43.1).
 *
 * Note: this is *not* 127.0.0.1 — that loopback address only works on the
 * device itself. Receivers need the LAN address.
 */
object LanIp {

    /** Best (primary) LAN IPv4 address, or null when offline. */
    fun find(): String? = findAll().firstOrNull()

    /**
     * All usable LAN IPv4 addresses, ranked so the address most likely to be
     * reachable from another device on the network comes first.
     */
    fun findAll(): List<String> {
        return runCatching {
            val candidates = ArrayList<Pair<String, String>>() // interface name -> IPv4
            for (intf in NetworkInterface.getNetworkInterfaces() ?: return@runCatching emptyList()) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name ?: ""
                for (addr in intf.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val host = addr.hostAddress ?: continue
                    candidates += name to host
                }
            }
            // Stable sort: among equally preferred interfaces keep enumeration order.
            candidates.sortedBy { priority(it.first) }.map { it.second }.distinct()
        }.getOrDefault(emptyList())
    }

    /**
     * Ranks interfaces so the address handed to receivers is the one they can
     * actually reach: Wi-Fi / hotspot first, then USB / Ethernet tethering,
     * then anything unknown, and cellular / VPN last (usually NATed and
     * unreachable from the LAN).
     */
    private fun priority(iface: String): Int {
        val n = iface.lowercase()
        return when {
            n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") ||
                n.startsWith("softap") || n.startsWith("p2p") -> 0
            n.startsWith("eth") || n.startsWith("en") || n.startsWith("rndis") ||
                n.startsWith("usb") || n.startsWith("bridge") -> 1
            n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") ||
                n.startsWith("ppp") || n.startsWith("tun") || n.startsWith("dummy") ||
                n.startsWith("v4-") -> 3
            else -> 2
        }
    }
}
