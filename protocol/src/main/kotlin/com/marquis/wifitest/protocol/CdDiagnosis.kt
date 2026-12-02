package com.marquis.wifitest.protocol

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Turns what the phone observed during an iteration into a human-readable root-cause.
 * Pure Kotlin so it is unit-tested on the JVM; the Android engine only collects evidence.
 */
object CdDiagnosis {

    // ---------------------------------------------------------------- Wi-Fi radio / auto-connect

    data class ConnectEvidence(
        val toggleAccepted: Boolean = true,
        val radioEnabled: Boolean = true,
        val radioState: String = "",
        /** Supplicant states observed after Wi-Fi ON, in order, de-duplicated consecutively. */
        val supplicantStates: List<String> = emptyList(),
        /** Detailed NetworkInfo states (OBTAINING_IPADDR, FAILED, BLOCKED…). */
        val detailedStates: List<String> = emptyList(),
        val authErrors: Int = 0,
        val targetSsid: String = "",
        /** SSID the phone associated with (may be another network). */
        val associatedSsid: String = "",
        /** null = no scan available. */
        val targetVisible: Boolean? = null,
        val targetScanRssi: Int? = null,
        val airplaneMode: Boolean = false,
    )

    private val handshakeStates = setOf("FOUR_WAY_HANDSHAKE", "GROUP_HANDSHAKE")

    fun handshakeDrops(states: List<String>): Int =
        states.zipWithNext().count { (a, b) -> a in handshakeStates && (b == "DISCONNECTED" || b == "SCANNING" || b == "INACTIVE") }

    fun assocAttempts(states: List<String>): Int = states.count { it == "ASSOCIATING" }

    fun connect(e: ConnectEvidence): String {
        val s = e.supplicantStates
        val reached = s.toSet()
        return when {
            e.airplaneMode -> "Airplane mode is ON – Wi-Fi radio blocked"
            !e.toggleAccepted -> "Android refused the Wi-Fi toggle (OEM permission / policy). Allow \"Change Wi-Fi state\" for the app, or use a rooted/device-owner phone"
            !e.radioEnabled -> "Wi-Fi radio did not turn ON (state ${e.radioState.ifBlank { "unknown" }}) – driver/firmware hang or Wi-Fi blocked by policy"
            e.associatedSsid.isNotBlank() && !e.associatedSsid.equals(e.targetSsid, ignoreCase = false) ->
                "Auto-joined a different network \"${e.associatedSsid}\" instead of \"${e.targetSsid}\" – another saved network had priority/better score"
            e.authErrors > 0 || handshakeDrops(s) >= 1 ->
                "4-way handshake failed${if (e.authErrors > 0) " (supplicant auth error ×${e.authErrors})" else " (×${handshakeDrops(s)})"} – wrong passphrase, " +
                    "WPA2/WPA3/PMF mode mismatch, or ONT dropped EAPOL"
            "AUTHENTICATING" in reached && "ASSOCIATING" !in reached && "ASSOCIATED" !in reached ->
                "802.11 authentication timeout – ONT did not answer AUTH frames (radio overloaded / interference / ACL)"
            "ASSOCIATING" in reached && "ASSOCIATED" !in reached && "COMPLETED" !in reached ->
                "Association rejected/timed out ×${assocAttempts(s)} – ONT client limit reached, MAC filter/ACL, band steering or weak signal" +
                    rssiHint(e.targetScanRssi)
            "COMPLETED" in reached ->
                "Associated but the link dropped again before Android accepted it – roaming/band-steering kick-out or unstable RF" + rssiHint(e.targetScanRssi)
            e.targetVisible == false ->
                "SSID \"${e.targetSsid}\" not found in scan – ONT Wi-Fi radio off, SSID hidden, out of range, or the band/channel (e.g. DFS) is unavailable"
            e.targetVisible == true && reached.none { it in setOf("AUTHENTICATING", "ASSOCIATING", "ASSOCIATED") } ->
                "SSID visible${e.targetScanRssi?.let { " at $it dBm" } ?: ""} but Android did not attempt to auto-join – network not saved/auto-join off, " +
                    "signal below auto-join threshold, or another network preferred"
            reached.isEmpty() || reached.all { it in setOf("DISCONNECTED", "SCANNING", "INACTIVE", "INTERFACE_DISABLED", "DORMANT", "UNINITIALIZED") } ->
                "No connection attempt observed (supplicant stayed ${s.lastOrNull() ?: "idle"}) – saved network not auto-joined or scan results unavailable (Location OFF?)"
            else -> "Auto-connect timed out (last state ${s.lastOrNull() ?: "unknown"})"
        }
    }

    private fun rssiHint(rssi: Int?): String = rssi?.let { " (scan RSSI $it dBm)" } ?: ""

    // ---------------------------------------------------------------- IPv4 (DHCP)

    data class Ipv4Evidence(
        val ipv4: String = "",
        val gateway: String = "",
        val hasDefaultRoute: Boolean = false,
        val detailedStates: List<String> = emptyList(),
        val linkDrops: Int = 0,
        val dhcpServer: String = "",
    )

    fun ipv4(e: Ipv4Evidence): String = when {
        e.ipv4.startsWith("169.254.") -> "Only a link-local 169.254.x.x (APIPA) address – DHCPv4 failed (no OFFER/ACK from ONT)"
        e.ipv4.isNotBlank() && !e.hasDefaultRoute && e.gateway.isBlank() ->
            "IPv4 ${e.ipv4} assigned but no default gateway – DHCP option 3 (router) missing on the ONT LAN profile"
        e.ipv4.isNotBlank() -> ""
        e.linkDrops > 0 -> "Wi-Fi link dropped ×${e.linkDrops} during IP provisioning – Android gave up on DHCP (poor RF or ONT kicked the client)"
        "BLOCKED" in e.detailedStates -> "Network BLOCKED by Android during IP setup (data saver / policy)"
        "OBTAINING_IPADDR" in e.detailedStates || e.detailedStates.isEmpty() ->
            "DHCPv4 timeout – associated but no DHCPOFFER/ACK from ONT (DHCP server disabled, address pool exhausted, LAN/VLAN or MAC-filter issue)"
        "FAILED" in e.detailedStates -> "Android marked the connection FAILED while obtaining an IP address (DHCP NAK / IP conflict)"
        else -> "No IPv4 address assigned within the timeout (last state ${e.detailedStates.lastOrNull() ?: "unknown"})"
    }

    // ---------------------------------------------------------------- IPv6 (SLAAC)

    enum class V6Kind { GLOBAL, ULA, LINK_LOCAL, OTHER }

    fun v6Kind(address: String): V6Kind {
        val a = runCatching { InetAddress.getByName(address.substringBefore('%').substringBefore('/')) }.getOrNull() as? Inet6Address
            ?: return V6Kind.OTHER
        val b0 = a.address[0].toInt() and 0xff
        return when {
            a.isLinkLocalAddress -> V6Kind.LINK_LOCAL
            (b0 and 0xfe) == 0xfc -> V6Kind.ULA
            (b0 and 0xe0) == 0x20 -> V6Kind.GLOBAL
            else -> V6Kind.OTHER
        }
    }

    fun isIpv4Literal(s: String) = runCatching { InetAddress.getByName(s) is Inet4Address }.getOrDefault(false) && s.any { it == '.' }

    fun globalIpv6(addresses: List<String>) = addresses.filter { v6Kind(it) == V6Kind.GLOBAL }

    data class Ipv6Evidence(
        val addresses: List<String> = emptyList(),
        val hasDefaultRoute: Boolean = false,
        val ipv4Ok: Boolean = true,
    )

    fun ipv6(e: Ipv6Evidence): String {
        val kinds = e.addresses.map { v6Kind(it) }.toSet()
        return when {
            V6Kind.GLOBAL in kinds && !e.hasDefaultRoute ->
                "Global IPv6 present but no IPv6 default route – ONT Router Advertisement has router-lifetime 0"
            V6Kind.GLOBAL in kinds -> ""
            V6Kind.ULA in kinds ->
                "Only ULA (fdxx::) IPv6 – ONT has no delegated global prefix from WAN (check WAN IPv6 / DHCPv6-PD)"
            V6Kind.LINK_LOCAL in kinds ->
                "Only link-local fe80:: – no SLAAC prefix in Router Advertisements. ONT LAN IPv6/RA disabled, WAN has no IPv6, " +
                    "or ONT uses DHCPv6-stateful only (Android does not support DHCPv6 address assignment – needs SLAAC, A-flag=1)"
            !e.ipv4Ok -> "No IPv6 address at all and no IPv4 – link not usable (see IPv4 reason)"
            else -> "No IPv6 address at all – IPv6 disabled on the link (kernel/ONT) or RA blocked"
        }
    }

    // ---------------------------------------------------------------- ping

    data class PingEvidence(
        val stats: PingStats,
        val validated: Boolean,
        val hasRoute: Boolean,
        val family: String, // "IPv4" | "IPv6"
        /** The Wi-Fi Network that got the IP addresses was torn down by Android before/while this ping ran. */
        val networkLost: Boolean = false,
    )

    /** Socket could not be bound because the Network no longer exists (Android tore it down). */
    fun isNetworkGone(err: String) = err.uppercase().let { "ENONET" in it || "BINDING SOCKET TO NETWORK" in it || "NETWORK LOST" in it }

    fun ping(e: PingEvidence): String {
        val s = e.stats
        val err = s.error.uppercase()
        val gone = e.networkLost || isNetworkGone(err)
        return when {
            s.received == s.sent && s.sent > 0 -> ""
            gone && s.received == 0 ->
                "Wi-Fi network lost after IP setup – Android tore down the connection before/while pinging ${e.family} (ENONET); " +
                    "link dropped (deauth, beacon loss, NUD/provisioning loss) – see lower-layer cause"
            gone -> "${e.family} packet loss ${s.lossPct}% (${s.received}/${s.sent}) – Wi-Fi network lost mid-ping (Android tore down the connection)"
            s.received == 0 && ("ENETUNREACH" in err || !e.hasRoute) -> "${e.family} network unreachable – no ${e.family} default route on Wi-Fi"
            "EHOSTUNREACH" in err -> "${e.family} host unreachable – ICMP unreachable from ONT/upstream"
            "EMSGSIZE" in err -> "${e.family} packet larger than the path MTU with Don't-Fragment set – reduce packet size or set DF to DONT"
            "DNS OFF" in err.uppercase() -> "${e.family} ping not sent: ${s.error}"
            "ECONNREFUSED" in err || "REFUSED" in err -> "${e.family} ${s.target} refused the TCP connection (port closed) – host is reachable, service is not"
            "EACCES" in err || "EPERM" in err -> "${e.family} ping not permitted on this phone (ICMP sockets blocked) – used fallback"
            s.error.isNotBlank() && s.received == 0 -> "${e.family} ping error: ${s.error}"
            "GENERAL TIMEOUT" in err && s.received > 0 -> "${e.family} session hit the general timeout after ${s.sent} requests (${s.received} answered)"
            s.received == 0 && !e.validated ->
                "No ${e.family} ping replies and Android reports NO INTERNET – ONT WAN/PPPoE down, NAT/firewall or upstream outage"
            s.received == 0 -> "No ${e.family} ping replies from ${s.target} although Android validated internet – ICMP filtered upstream or target unreachable over ${e.family}"
            else -> "${e.family} packet loss ${s.lossPct}% (${s.received}/${s.sent}) – unstable link or congestion"
        }
    }
}
