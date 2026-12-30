package com.hotspotbridge.core

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * Discovers the Android hotspot IPv4 address reliably across vendors (AOSP, Samsung, MediaTek, etc.)
 * without requiring internet access or root privileges.
 */
object NetworkUtils {
    private val HOTSPOT_PRIORITY_PREFIXES = listOf(
        "ap",       // ap0, ap_br_wlan0, ap1 (standard Android tethering / Qualcomm / MediaTek)
        "swlan",    // swlan0 (Samsung SoftAP)
        "softap",   // softap0
        "wlan1",    // secondary Wi-Fi interface used for AP on dual-STA/AP chipsets
        "wlan2",
        "rndis",    // USB tethering fallback
        "bt-pan",   // Bluetooth tethering fallback
        "wlan0"     // Fallback when hotspot shares wlan0
    )

    private val IGNORED_PREFIXES = listOf(
        "lo", "rmnet", "ccmni", "pdp", "dummy", "tun", "tap", "sit", "ip6tnl", "v4-rmnet"
    )

    fun listCandidateAddresses(): List<NetworkInterfaceAddress> {
        val result = mutableListOf<NetworkInterfaceAddress>()
        val interfaces = runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
        }.getOrDefault(emptyList())

        for (nif in interfaces) {
            val name = nif.name.orEmpty().lowercase()
            if (name.isBlank() || IGNORED_PREFIXES.any { name.startsWith(it) }) continue
            val isUp = runCatching { nif.isUp && !nif.isLoopback }.getOrDefault(false)
            if (!isUp) continue

            val addrs = runCatching { Collections.list(nif.inetAddresses) }.getOrDefault(emptyList())
            for (addr in addrs) {
                if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) {
                    continue
                }
                val ip = addr.hostAddress ?: continue
                if (ip == "0.0.0.0") continue

                val isHotspot = HOTSPOT_PRIORITY_PREFIXES.any { name.startsWith(it) } ||
                    isTypicalHotspotSubnet(ip)

                result.add(
                    NetworkInterfaceAddress(
                        interfaceName = nif.name,
                        ipv4Address = ip,
                        isHotspotCandidate = isHotspot
                    )
                )
            }
        }

        return result.sortedWith(
            compareBy<NetworkInterfaceAddress> { priorityIndex(it.interfaceName, it.ipv4Address) }
                .thenBy { it.interfaceName }
        )
    }

    fun detectHotspotAddress(): NetworkInterfaceAddress? {
        val candidates = listCandidateAddresses()
        return candidates.firstOrNull { it.isHotspotCandidate } ?: candidates.firstOrNull()
    }

    private fun priorityIndex(interfaceName: String, ip: String): Int {
        val lower = interfaceName.lowercase()
        val prefixIdx = HOTSPOT_PRIORITY_PREFIXES.indexOfFirst { lower.startsWith(it) }
        if (prefixIdx >= 0) {
            // Boost classic Android hotspot subnets (192.168.43.x, 192.168.x.1, 10.x.x.1)
            val subnetBonus = if (isTypicalHotspotSubnet(ip)) 0 else 10
            return prefixIdx + subnetBonus
        }
        return if (isTypicalHotspotSubnet(ip)) 50 else 100
    }

    private fun isTypicalHotspotSubnet(ip: String): Boolean {
        return ip.startsWith("192.168.43.") ||
            ip.startsWith("192.168.42.") ||
            ip.endsWith(".1") && (ip.startsWith("192.168.") || ip.startsWith("10."))
    }
}

