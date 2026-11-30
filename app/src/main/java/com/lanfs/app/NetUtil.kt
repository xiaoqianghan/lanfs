package com.lanfs.app

import java.net.Inet4Address
import java.net.NetworkInterface

object NetUtil {
    /** Interfaces that are never "the LAN": cellular, VPN tunnels, CLAT, etc. */
    private val excluded = listOf("rmnet", "ccmni", "pdp", "v4-", "tun", "ppp", "dummy", "ipsec", "clat", "lo")

    /**
     * Private IPv4 addresses on LAN-ish interfaces (Wi-Fi, hotspot, USB/Ethernet tethering),
     * Wi-Fi first.
     */
    fun lanIPv4(): List<String> {
        val result = ArrayList<Pair<String, String>>()
        val ifaces = try { NetworkInterface.getNetworkInterfaces()?.toList() } catch (e: Exception) { null } ?: return emptyList()
        for (ni in ifaces) {
            try {
                if (!ni.isUp || ni.isLoopback) continue
            } catch (e: Exception) { continue }
            val name = ni.name.lowercase()
            if (excluded.any { name.startsWith(it) }) continue
            for (addr in ni.inetAddresses) {
                if (addr is Inet4Address && addr.isSiteLocalAddress) {
                    result.add(name to (addr.hostAddress ?: continue))
                }
            }
        }
        return result.sortedBy { (name, _) -> if (name.startsWith("wlan")) 0 else 1 }.map { it.second }.distinct()
    }
}
