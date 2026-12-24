package com.marquis.wifitest.protocol

import java.util.Calendar

/**
 * Decodes Android logcat lines (wpa_supplicant, Wi-Fi framework, NetworkStack DHCP/IpClient, NetworkMonitor)
 * into the exact lower-layer cause of a failed connect / IP / validation event, with the raw evidence lines.
 *
 * Needs the tester app to hold READ_LOGS (granted once via adb). Pure Kotlin → unit-tested on the JVM.
 */
object LowerLayerLog {

    /** Tags / keywords worth keeping from the full logcat stream (keeps the run log small). */
    val KEEP = Regex(
        "wpa_supplicant|WifiClientModeImpl|ClientModeImpl|WifiStateMachine|WifiConfigManager|WifiNative|WifiHAL|" +
            "WifiConnectivityManager|WifiNetworkSelector|SupplicantStaIface|WifiService|WifiScoreReport|WifiLastResortWatchdog|" +
            "DhcpClient|IpClient|IpReachabilityMonitor|NetworkMonitor|ConnectivityService|NetworkStack|NetworkAgent|" +
            "CTRL-EVENT|WPA:|EAPOL|ASSOCIATION_REJECTION|AUTHENTICATION_FAILURE|DISABLED_|wlan0|cnss|IP_CONFIGURATION|" +
            "PROVISIONING|LOST_PROVISIONING|DHCP|dhcp|server rejected query",
    )

    /** logcat -v threadtime: "12-01 07:25:31.123  1234  5678 I tag: msg" → epoch ms. */
    private val TS = Regex("^(\\d{2})-(\\d{2})\\s+(\\d{2}):(\\d{2}):(\\d{2})\\.(\\d{3})")

    fun timestamp(line: String, now: Long = System.currentTimeMillis()): Long? {
        val m = TS.find(line) ?: return null
        val (mo, d, h, mi, s, ms) = m.destructured
        val c = Calendar.getInstance().apply { timeInMillis = now }
        val year = c.get(Calendar.YEAR)
        c.clear()
        c.set(year, mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt(), s.toInt())
        var t = c.timeInMillis + ms.toInt()
        if (t > now + 86_400_000L) { c.add(Calendar.YEAR, -1); t = c.timeInMillis + ms.toInt() }   // Dec→Jan wrap
        return t
    }

    // ------------------------------------------------------------------ IEEE 802.11 code tables

    val REASON = mapOf(
        1 to "Unspecified reason", 2 to "Previous authentication no longer valid", 3 to "Deauthenticated – station is leaving",
        4 to "Disassociated due to inactivity", 5 to "AP unable to handle all currently associated stations",
        6 to "Class 2 frame received from non-authenticated station", 7 to "Class 3 frame received from non-associated station",
        8 to "Disassociated – station is leaving the BSS", 9 to "Station requesting (re)association is not authenticated",
        10 to "Power capability unacceptable", 11 to "Supported channels unacceptable", 12 to "BSS transition management disassociation",
        13 to "Invalid element", 14 to "Message integrity code (MIC) failure", 15 to "4-way handshake timeout (wrong passphrase or EAPOL lost)",
        16 to "Group key handshake timeout", 17 to "Element in 4-way handshake differs from (Re)Assoc/Beacon",
        18 to "Invalid group cipher", 19 to "Invalid pairwise cipher", 20 to "Invalid AKMP", 21 to "Unsupported RSNE version",
        22 to "Invalid RSNE capabilities", 23 to "IEEE 802.1X authentication failed", 24 to "Cipher suite rejected by security policy",
        34 to "Disassociated – too many unacknowledged frames (poor channel conditions)", 45 to "Peer key mismatch",
    )

    val STATUS = mapOf(
        1 to "Unspecified failure", 10 to "Cannot support all requested capabilities", 11 to "Reassociation denied",
        12 to "Association denied (reason outside the standard)", 13 to "Authentication algorithm not supported",
        14 to "Authentication transaction sequence out of order", 15 to "Authentication rejected – challenge failure",
        16 to "Authentication rejected – timeout", 17 to "AP unable to handle additional associated stations (client limit)",
        18 to "Basic rates not supported by the station", 30 to "Association rejected temporarily – try later (PMF SA Query)",
        31 to "Robust management frame policy violation (PMF)", 37 to "Request declined", 40 to "Invalid element",
        41 to "Invalid group cipher", 42 to "Invalid pairwise cipher", 43 to "Invalid AKMP", 45 to "Cipher suite rejected",
        53 to "Invalid PMKID", 72 to "Invalid RSNE", 77 to "SAE: finite cyclic group not supported", 82 to "Rejected with suggested BSS transition",
        126 to "SAE: unknown password identifier",
    )

    private val ASSOC_REJECT = Regex("CTRL-EVENT-ASSOC-REJECT.*?status_code=(\\d+)")
    private val AUTH_REJECT = Regex("CTRL-EVENT-AUTH-REJECT.*?status_code=(\\d+)")
    private val DISCONNECTED = Regex("CTRL-EVENT-DISCONNECTED.*?reason=(\\d+)")
    private val TEMP_DISABLED = Regex("CTRL-EVENT-SSID-TEMP-DISABLED.*?reason=([A-Z_]+)")
    private val DISABLED_REASON = Regex("\\b(DISABLED_[A-Z_]+|NETWORK_SELECTION_DISABLED_[A-Z_]+)\\b")
    private val WRONG_KEY = Regex("WRONG_KEY|WRONG_PASSWORD|pre-shared key may be incorrect|4-Way Handshake failed|PSK may be wrong", RegexOption.IGNORE_CASE)
    /** DNS proxy on the ONT answering REFUSED (rcode 5): it has no upstream, i.e. the WAN is down while Wi-Fi is up. */
    private val DNS_REFUSED = Regex("server rejected query|rcode\\s*=\\s*5\\b", RegexOption.IGNORE_CASE)

    /** A log line saying the passphrase was rejected (4-way handshake / SAE / Android's wrong-password disable). */
    fun wrongKey(line: String): Boolean = WRONG_KEY.containsMatchIn(line)

    /** A log line saying the ONT's DNS refused queries (rcode 5): the WAN-down signature. */
    fun dnsRefused(line: String): Boolean = DNS_REFUSED.containsMatchIn(line)
    private val DHCP_BAD = Regex("DhcpClient.*?(NAK|DECLINE|[Tt]imeout|timed out|conflict|abort|Error)|DHCP.*?(NAK|timeout|failure|failed)", RegexOption.IGNORE_CASE)
    private val PROV_FAIL = Regex("onProvisioningFailure|LOST_PROVISIONING|ProvisioningFailure|provisioning fail|IP_CONFIGURATION_LOST|CMD_IP_CONFIGURATION_LOST", RegexOption.IGNORE_CASE)
    private val PROBE = Regex("NetworkMonitor.*?(PROBE_(?:DNS|HTTP|HTTPS|FALLBACK)\\S*).*?(?:ret=|code=)(\\d+)")
    private val VALIDATION_FAIL = Regex("NetworkMonitor.*?(Validation failed|isCaptivePortal|PARTIAL_CONNECTIVITY|probe.*fail)", RegexOption.IGNORE_CASE)

    private val DISABLED_TEXT = mapOf(
        "DISABLED_BY_WRONG_PASSWORD" to "wrong password",
        "DISABLED_AUTHENTICATION_FAILURE" to "authentication failure",
        "DISABLED_ASSOCIATION_REJECTION" to "association rejected",
        "DISABLED_DHCP_FAILURE" to "DHCP failure",
        "DISABLED_NO_INTERNET_TEMPORARY" to "no internet (temporary)",
        "DISABLED_NO_INTERNET_PERMANENT" to "no internet",
        "DISABLED_AUTHENTICATION_NO_CREDENTIALS" to "no credentials",
        "DISABLED_AUTHENTICATION_NO_SUBSCRIPTION" to "no subscription",
        "DISABLED_TRANSITION_DISABLE_INDICATION" to "WPA3 transition disable indication",
        "DISABLED_CONSECUTIVE_FAILURES" to "consecutive connection failures",
    )

    data class Decoded(val cause: String, val lines: List<String>)

    /**
     * [lines] = logcat lines inside the failing window (after Wi-Fi ON). Locally generated disconnects
     * (our own Wi-Fi OFF) are ignored.
     */
    private val DHCP_HARD = Regex("NAK|DECLINE|conflict", RegexOption.IGNORE_CASE)

    /**
     * [stage] = the iteration's fail stage name (CdStage.name). Stage-aware like the Windows script:
     * DHCP timeout/retry lines only explain an IPV4 failure (NAK/DECLINE/conflict always count);
     * NetworkMonitor validation lines are ignored for WIFI_OFF / CONNECT failures.
     */
    fun decode(lines: List<String>, maxLines: Int = 14, stage: String = ""): Decoded {
        val early = stage == "WIFI_OFF" || stage == "WIFI_ON" || stage == "CONNECT"
        val causes = ArrayList<Pair<Int, String>>()   // priority, text
        val evidence = LinkedHashSet<String>()
        for (l in lines) {
            ASSOC_REJECT.find(l)?.let { m ->
                val c = m.groupValues[1].toInt()
                causes += 1 to "802.11 association rejected by AP – status $c: ${STATUS[c] ?: "status code $c"}"
                evidence += l
            }
            AUTH_REJECT.find(l)?.let { m ->
                val c = m.groupValues[1].toInt()
                causes += 1 to "802.11 authentication rejected by AP – status $c: ${STATUS[c] ?: "status code $c"}"
                evidence += l
            }
            TEMP_DISABLED.find(l)?.let { m ->
                causes += (if (m.groupValues[1] == "WRONG_KEY") 0 else 2) to "wpa_supplicant temporarily disabled the SSID – ${m.groupValues[1]}" +
                    (if (m.groupValues[1] == "WRONG_KEY") " (passphrase rejected in the 4-way handshake)" else "")
                evidence += l
            }
            // a rejected passphrase outranks the association / authentication reject it causes (WPA3-SAE, mixed mode)
            if (WRONG_KEY.containsMatchIn(l) && TEMP_DISABLED.find(l) == null) { causes += 0 to "4-way handshake failed – pre-shared key rejected (wrong password)"; evidence += l }
            DISCONNECTED.find(l)?.let { m ->
                if (!l.contains("locally_generated=1")) {
                    val c = m.groupValues[1].toInt()
                    causes += 3 to "Disconnected by AP – 802.11 reason $c: ${REASON[c] ?: "reason code $c"}"
                    evidence += l
                }
            }
            DISABLED_REASON.find(l)?.let { m ->
                val k = m.groupValues[1].removePrefix("NETWORK_SELECTION_")
                causes += 4 to "Android disabled the network: $k${DISABLED_TEXT[k]?.let { " ($it)" } ?: ""}"
                evidence += l
            }
            if (DHCP_BAD.containsMatchIn(l) && (stage.isEmpty() || stage == "IPV4" || DHCP_HARD.containsMatchIn(l))) {
                causes += 5 to "DHCP: ${l.substringAfter(": ", l).take(160)}"; evidence += l
            }
            if (PROV_FAIL.containsMatchIn(l)) { causes += 6 to "IP provisioning failed (IpClient): ${l.substringAfter(": ", l).take(160)}"; evidence += l }
            if (!early) PROBE.find(l)?.let { m ->
                val code = m.groupValues[2].toInt()
                if (code != 204 && code != 200) { causes += 7 to "Internet validation probe ${m.groupValues[1]} returned $code"; evidence += l }
            }
            if (!early && DNS_REFUSED.containsMatchIn(l)) { causes += 7 to "DNS server refused queries (rcode 5 REFUSED) – ONT has no upstream: WAN down"; evidence += l }
            if (!early && VALIDATION_FAIL.containsMatchIn(l)) { causes += 8 to "Android internet validation failed: ${l.substringAfter(": ", l).take(160)}"; evidence += l }
        }
        val best = causes.minByOrNull { it.first }?.second ?: ""
        return Decoded(best, evidence.toList().takeLast(maxLines))
    }

    /** Lines between two epoch-ms instants (inclusive), from a list of (timestamp, line). */
    fun window(all: List<Pair<Long, String>>, from: Long, to: Long): List<String> =
        all.filter { it.first in from..to }.map { it.second }
}
