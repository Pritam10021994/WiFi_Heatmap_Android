package com.marquis.wifitest.protocol

import kotlinx.serialization.Serializable
import java.util.Locale

/** One classified root cause for a failed iteration (or a run-level finding). */
@Serializable
data class RootCause(
    /** Stable code, matches the root-cause catalogue (e.g. "RC-L2-STEER"). */
    val code: String,
    val category: String,
    val title: String,
    /** Explanation with the measured values of this iteration. */
    val detail: String = "",
    /** Who has to act: ONT, Client device, ONT + client, Upstream / ISP, Test setup, Unknown. */
    val owner: String = "Unknown",
    /** OSI-ish layer: Radio, L2 Wi-Fi, L3 IPv4, L3 IPv6, Internet, Test. */
    val layer: String = "",
    /** High = direct evidence (log line / errno / BSSID change); Medium = strong pattern; Low = inferred. */
    val confidence: String = "Medium",
    val evidence: List<String> = emptyList(),
    val fix: String = "",
)

/** A pattern across a whole run (systematic vs intermittent). */
@Serializable
data class RunFinding(
    val code: String,
    val title: String,
    val category: String,
    val owner: String,
    val confidence: String,
    /** Iterations affected / iterations performed. */
    val count: Int,
    val of: Int,
    val pattern: String,       // "Systematic" | "Frequent" | "Intermittent" | "Observation"
    val detail: String,
    val fix: String,
)

/**
 * Root-cause engine shared by the tester app, the Master app and the CSV importer.
 *
 * It combines every piece of evidence an iteration carries — fail stage, the app's rule-based reason, ping errno
 * and timing, the timeline (supplicant / network states, "Associated to <BSSID>", network LOST events), the BSSID
 * at the end of the iteration, IPv6 DNS presence, Android version and the decoded logcat cause — into one coded
 * root cause with owner, confidence, evidence and a recommended fix. Works on runs from older app versions and on
 * imported CSVs because it only needs fields that every version records.
 */
object RootCauseAnalyzer {

    const val VERSION = "RCA-2"

    private val ASSOC = Regex("Associated to \"[^\"]*\" ([0-9A-Fa-f:]{17})")
    private val API = Regex("API (\\d+)")
    private val NET_LOST = Regex("network \\S* ?LOST|Wi-Fi network .*LOST")

    // ------------------------------------------------------------------ evidence

    data class Evidence(
        val itn: CdIteration,
        val api: Int,
        val baselineBssid: String,
        val assocBssid: String,
        val endBssid: String,
        val roamed: Boolean,
        val netLost: Boolean,
        val v6Dns: Boolean,
        val v6Global: Boolean,
        val ipOk: Boolean,
    )

    fun androidApi(android: String): Int = API.find(android)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun evidence(run: CdRun, it: CdIteration): Evidence {
        val tl = it.timeline.joinToString(" | ") { e -> e.event }
        val assoc = it.assocBssid.ifBlank { ASSOC.find(tl)?.groupValues?.get(1).orEmpty() }.uppercase(Locale.US)
        val end = if (it.link.hidden) assoc else it.link.bssid.uppercase(Locale.US)      // hidden by Android ≠ disconnected
        val pingTexts = listOfNotNull(it.ping4, it.ping6).joinToString(" ") { p -> p.error + " " + p.reason }.uppercase(Locale.US)
        val ipOk = it.ipv4Ms != null || it.ipv6Ms != null
        // a ping that could not send a single probe after IP was obtained = the Network was gone (bind failed)
        val zeroSent = listOfNotNull(it.ping4, it.ping6).let { ps -> ps.isNotEmpty() && ps.any { p -> p.sent == 0 && !p.reason.contains("DNS OFF") && p.method != "dns" } }
        val lost = it.netLostMs != null || NET_LOST.containsMatchIn(tl) ||
            "ENONET" in pingTexts || "BINDING SOCKET TO NETWORK" in pingTexts || (ipOk && zeroSent)
        return Evidence(
            itn = it, api = androidApi(run.android), baselineBssid = run.baseline.bssid.uppercase(Locale.US),
            assocBssid = assoc, endBssid = end,
            roamed = assoc.isNotBlank() && end.isNotBlank() && assoc != end,
            netLost = lost,
            v6Dns = it.link.dns.any { d -> ':' in d },
            v6Global = CdDiagnosis.globalIpv6(it.link.ipv6).isNotEmpty() || it.ipv6Ms != null,
            ipOk = ipOk,
        )
    }

    private fun band(bssid: String, run: CdRun): String {
        if (bssid.isBlank()) return "no BSSID"
        if (bssid == run.baseline.bssid.uppercase(Locale.US) && run.baseline.band.isNotBlank()) return "$bssid (${run.baseline.band})"
        return bssid
    }

    private fun s1(ms: Long?) = ms?.let { String.format(Locale.US, "%.1f s", it / 1000.0) } ?: "-"

    // ------------------------------------------------------------------ per iteration

    /** Root cause of one failed iteration; null for a passed one. */
    fun classify(run: CdRun, it: CdIteration): RootCause? {
        if (it.passed) return null
        val e = evidence(run, it)
        val ll = it.logCause.takeIf { c -> c.isNotBlank() && !c.startsWith("No Wi-Fi/DHCP error") }
        val llEv = listOfNotNull(ll?.let { c -> "logcat: $c" }) + it.logLines.takeLast(3)
        val reason = it.reason
        val r = reason.lowercase(Locale.US)

        when (it.failStage) {
            CdStage.ABORTED -> return RootCause("RC-RUN-ABORT", "Run control", "Run stopped", reason, "Test setup", "Test", "High")
            CdStage.WIFI_OFF -> return if ("refused" in r)
                RootCause("RC-DEV-TOGGLE", "Device policy", "Phone blocks app Wi-Fi control", reason, "Client device", "Radio", "High",
                    fix = "Allow \"Change Wi-Fi state\" for the app, or use a device-owner / supported phone.")
            else RootCause("RC-DEV-RADIO", "Radio control", "Wi-Fi radio did not switch off", reason, "Client device", "Radio", "High",
                fix = "Phone driver issue: reboot the phone; exclude it if it repeats.")
            CdStage.WIFI_ON, CdStage.CONNECT -> return connect(run, it, e, ll, llEv)
            CdStage.IPV4 -> return ipv4(it, e, ll, llEv)
            CdStage.IPV6 -> return wanDown(it, ll) ?: ipv6(run, it, e, ll, llEv)
            CdStage.PING4, CdStage.PING6 -> return (if (!e.netLost) wanDown(it, ll) else null) ?: ping(run, it, e, ll, llEv)
            else -> {}
        }
        return RootCause("RC-UNKNOWN", "Unclassified", reason.ifBlank { "Failed" }, reason, "Unknown", "", "Low", llEv)
    }

    private fun connect(run: CdRun, it: CdIteration, e: Evidence, ll: String?, llEv: List<String>): RootCause {
        val r = it.reason.lowercase(Locale.US)
        val lr = ll?.lowercase(Locale.US).orEmpty()
        return when {
            "airplane" in r -> RootCause("RC-SETUP-AIRPLANE", "Test setup", "Airplane mode on", it.reason, "Test setup", "Radio", "High", fix = "Turn airplane mode off.")
            "refused the wi-fi toggle" in r -> RootCause("RC-DEV-TOGGLE", "Device policy", "Phone blocks app Wi-Fi control", it.reason, "Client device", "Radio", "High",
                fix = "Allow \"Change Wi-Fi state\" for the app, or use another phone.")
            "radio did not turn on" in r -> RootCause("RC-DEV-RADIO", "Radio control", "Wi-Fi radio did not turn on", it.reason, "Client device", "Radio", "High",
                fix = "Phone driver/firmware hang: reboot the phone.")
            "status 17" in lr || "client limit" in lr -> RootCause("RC-L2-CLIENTLIMIT", "Association / authentication", "ONT refused association: client limit reached",
                "${it.reason}. Lower layer: $ll", "ONT", "L2 Wi-Fi", "High", llEv, "Raise the ONT's max-associated-stations or reduce clients on this radio.")
            // a rejected passphrase is checked before "association rejected": with WPA3-SAE or WPA2/WPA3 mixed mode a wrong
            // password also shows up as an association / authentication reject, which is the consequence, not the cause
            wrongKey(it, lr, r) -> RootCause("RC-L2-HANDSHAKE", "Association / authentication", "WPA 4-way handshake failed",
                listOfNotNull(it.reason, ll).joinToString(". Lower layer: "), "ONT + client", "L2 Wi-Fi", if (ll != null || keyLine(it) != null) "High" else "Medium",
                (llEv + listOfNotNull(keyLine(it))).distinct(),
                "Check passphrase and WPA2/WPA3/PMF mode; repeated EAPOL loss points at RF or ONT load.")
            "association rejected" in lr || "association rejected" in r -> RootCause("RC-L2-ASSOC-REJECT", "Association / authentication", "ONT rejected / ignored association",
                listOfNotNull(it.reason, ll).joinToString(". Lower layer: "), "ONT", "L2 Wi-Fi", if (ll != null) "High" else "Medium", llEv,
                "Check ONT MAC filter / ACL, client limit and band steering; compare scan RSSI.")
            "authentication timeout" in r -> RootCause("RC-L2-AUTH-TIMEOUT", "Association / authentication", "ONT did not answer 802.11 authentication",
                it.reason, "ONT", "L2 Wi-Fi", "Medium", llEv, "Check ONT radio load / interference on channel ${run.baseline.channel}.")
            "disconnected by ap" in lr -> RootCause("RC-L2-DEAUTH", "Link stability", "ONT disconnected the phone during connect", "${it.reason}. Lower layer: $ll",
                "ONT", "L2 Wi-Fi", "High", llEv, "Check ONT steering / airtime-fairness / client-kick settings.")
            "different network" in r -> RootCause("RC-SETUP-OTHER-SSID", "Test setup", "Phone joined another saved network", it.reason, "Test setup", "L2 Wi-Fi", "High",
                fix = "Forget other saved networks on the test phone.")
            "not found in scan" in r -> RootCause("RC-RF-NOT-VISIBLE", "Coverage / visibility", "ONT SSID not visible", it.reason, "ONT", "Radio", "Medium", llEv,
                "Check the ONT radio stayed up (DFS / restart) and the phone's position.")
            "did not attempt" in r || "no connection attempt" in r -> RootCause("RC-DEV-AUTOJOIN", "Device policy", "Phone did not try to auto-join", it.reason,
                "Client device", "L2 Wi-Fi", "Medium", llEv, "Check the network is saved with auto-join on; keep Location ON for scans.")
            "link dropped again" in r -> RootCause("RC-L2-STEER", "Link stability", "Link dropped right after association (steering / roam)",
                it.reason, "ONT", "L2 Wi-Fi", "Medium", llEv, "Check ONT band steering / BSS transition settings.")
            else -> RootCause("RC-L2-CONNECT-TIMEOUT", "Association / authentication", "Auto-connect timed out", listOfNotNull(it.reason, ll).joinToString(". Lower layer: "),
                "Unknown", "L2 Wi-Fi", if (ll != null) "Medium" else "Low", llEv, "Grant READ_LOGS to get the exact 802.11 status/reason code.")
        }
    }

    private fun keyLine(it: CdIteration): String? = it.logLines.lastOrNull { l -> LowerLayerLog.wrongKey(l) }

    private fun wrongKey(it: CdIteration, lr: String, r: String): Boolean =
        "wrong_key" in lr || "wrong_password" in lr || "wrong password" in lr || "pre-shared key" in lr || "4-way" in lr ||
            "handshake" in r || keyLine(it) != null

    /**
     * WAN down while Wi-Fi and the LAN are fine: IPv4 came from the ONT but Android never validated internet, and either
     * the ONT's DNS refused queries (rcode 5) or the internet ping failed with "no internet". IPv6 then fails first
     * (the ONT has no WAN prefix to advertise: link-local or ULA only), but the WAN is the cause.
     */
    private fun wanDown(it: CdIteration, ll: String?): RootCause? {
        if (it.ipv4Ms == null || it.validatedMs != null) return null
        val dns = it.logLines.lastOrNull { l -> LowerLayerLog.dnsRefused(l) } ?: ll?.takeIf { c -> "rcode 5" in c }
        val p4 = it.ping4?.takeIf { p -> p.sent > 0 && p.received == 0 && "no internet" in p.reason.lowercase(Locale.US) }
        if (dns == null && p4 == null) return null
        val ev = listOfNotNull(
            "IPv4 ${it.link.ipv4.ifBlank { "address" }} from the ONT after ${s1(it.ipv4Ms)}, Android never validated internet",
            p4?.let { p -> "IPv4 ping ${p.target} ${p.received}/${p.sent}: ${p.reason}" },
            dns?.let { d -> "DNS: ${d.trim().takeLast(160)}" },
        )
        return RootCause("RC-WAN-DOWN", "Internet / upstream", "No internet path through the ONT (WAN down)",
            "Wi-Fi and the ONT's LAN worked (association, IPv4 from DHCP), but nothing reached the internet" +
                (if (dns != null) "; the ONT's DNS refused queries (rcode 5 REFUSED), which it does when it has no upstream" else "") +
                (if (it.failStage == CdStage.IPV6) ". IPv6 failed first only because the ONT has no WAN prefix to advertise." else "."),
            "Upstream / ISP", "Internet", if (dns != null) "High" else "Medium", ev + it.logLines.takeLast(2),
            "Check the ONT WAN / PPPoE / PON status at that time (fiber, OLT, ISP); the IPv6 or ping failure is a consequence.")
    }

    private fun ipv4(it: CdIteration, e: Evidence, ll: String?, llEv: List<String>): RootCause {
        val r = it.reason.lowercase(Locale.US)
        return when {
            "link dropped" in r -> RootCause("RC-L2-LINKDROP-DHCP", "Link stability", "Wi-Fi dropped while waiting for DHCPv4", it.reason, "ONT", "L2 Wi-Fi", "Medium", llEv,
                "Check RF at this spot and ONT steering; the radio link was lost before DHCP finished.")
            "blocked" in r -> RootCause("RC-DEV-BLOCKED", "Device policy", "Android blocked the network (data saver / policy)", it.reason, "Client device", "L3 IPv4", "High",
                fix = "Disable data saver / restrictions for Wi-Fi on the phone.")
            "nak" in r || "conflict" in r || "failed while obtaining" in r -> RootCause("RC-L3-DHCP4-NAK", "IPv4 addressing (DHCPv4)", "DHCPv4 NAK or address conflict",
                listOfNotNull(it.reason, ll).joinToString(". Lower layer: "), "ONT", "L3 IPv4", if (ll != null) "High" else "Medium", llEv, "Check the ONT DHCP pool, static leases and duplicate IPs.")
            "apipa" in r || "169.254" in r || "dhcpv4 timeout" in r || "no dhcpoffer" in r -> RootCause("RC-L3-DHCP4-TIMEOUT", "IPv4 addressing (DHCPv4)",
                "ONT DHCPv4 server did not answer", listOfNotNull(it.reason, ll).joinToString(". Lower layer: "), "ONT", "L3 IPv4", if (ll != null) "High" else "Medium", llEv,
                "Check the ONT DHCP service and pool size; capture DHCP DISCOVER/OFFER on the laptop (-Capture) to see whether OFFERs are sent.")
            "no default gateway" in r -> RootCause("RC-L3-DHCP4-NOGW", "IPv4 addressing (DHCPv4)", "DHCP offer has no router option", it.reason, "ONT", "L3 IPv4", "High",
                fix = "Add DHCP option 3 (router) to the ONT LAN profile.")
            else -> RootCause("RC-L3-DHCP4-OTHER", "IPv4 addressing (DHCPv4)", "No IPv4 address in time", listOfNotNull(it.reason, ll).joinToString(". Lower layer: "),
                "Unknown", "L3 IPv4", "Low", llEv, "Grant READ_LOGS for DhcpClient lines.")
        }
    }

    private fun ipv6(run: CdRun, it: CdIteration, e: Evidence, ll: String?, llEv: List<String>): RootCause {
        val r = it.reason.lowercase(Locale.US)
        return when {
            "ula" in r -> RootCause("RC-L3-V6-ULA", "IPv6 addressing", "ONT advertises no global IPv6 prefix (ULA only)", it.reason, "ONT / WAN", "L3 IPv6", "High",
                fix = "Check WAN IPv6 and DHCPv6-PD on the ONT.")
            "link-local" in r -> RootCause("RC-L3-V6-NO-RA", "IPv6 addressing", "No usable Router Advertisement (link-local only)", it.reason, "ONT", "L3 IPv6", "Medium", llEv,
                "Check ONT LAN RA (SLAAC, A-flag=1); Android does not use DHCPv6 for addresses. Capture RAs: icmpv6.type == 134.")
            "router-lifetime 0" in r || "no ipv6 default route" in r -> RootCause("RC-L3-V6-RA-ROUTE", "IPv6 provisioning", "IPv6 address but no default route",
                it.reason, "ONT + client", "L3 IPv6", "Medium", llEv, raFix(e.api))
            "no ipv6 address at all" in r && e.netLost -> RootCause("RC-L2-LINKLOST", "Link stability", "Wi-Fi network lost before IPv6 completed", it.reason, "ONT", "L2 Wi-Fi", "Medium", llEv,
                "See band steering findings.")
            else -> RootCause("RC-L3-V6-NONE", "IPv6 addressing", "No IPv6 address in time", listOfNotNull(it.reason, ll).joinToString(". Lower layer: "), "Unknown", "L3 IPv6", "Low", llEv,
                "Check IPv6 is enabled on the ONT LAN; capture RAs on the laptop.")
        }
    }

    private fun raFix(api: Int) =
        "Set the ONT Router Advertisement 'Router Lifetime' to >= 1800 s and RDNSS lifetime >= 3x the RA interval (>= 180 s)." +
            (if (api >= 34) " Android 14+ ignores RA components with lifetimes below 180 s, so short ONT lifetimes break IPv6 only on newer phones." else "") +
            " Verify in Wireshark: icmpv6.type == 134 -> Router lifetime / RDNSS lifetime."

    private fun ping(run: CdRun, it: CdIteration, e: Evidence, ll: String?, llEv: List<String>): RootCause {
        val v6 = it.failStage == CdStage.PING6
        val fam = if (v6) "IPv6" else "IPv4"
        val p = (if (v6) it.ping6 else it.ping4) ?: PingStats(target = "")
        val pr = (p.reason + " " + p.error).lowercase(Locale.US)
        val ev = ArrayList<String>()
        if (e.assocBssid.isNotBlank()) ev += "associated to ${band(e.assocBssid, run)} at ${s1(it.connectMs)}"
        if (e.endBssid != e.assocBssid) ev += "BSSID at end: ${band(e.endBssid, run)}"
        ev += "$fam ping ${p.received}/${p.sent} in ${p.totalMs} ms"
        when {
            e.netLost -> {
                val deauth = ll?.takeIf { c -> "disconnected by ap" in c.lowercase(Locale.US) || "reason" in c.lowercase(Locale.US) }
                return RootCause(
                    if (e.roamed) "RC-L2-STEER" else "RC-L2-LINKLOST", "Link stability",
                    when {
                        e.roamed -> "Wi-Fi dropped after IP setup – phone moved to another ONT BSSID (band steering / roam)"
                        e.endBssid.isBlank() -> "Wi-Fi dropped after IP setup – phone left disconnected"
                        else -> "Wi-Fi dropped after IP setup – phone reconnected to the same BSSID"
                    },
                    "Connected to ${band(e.assocBssid, run)}, got IP${if (it.validatedMs != null) " and internet validation" else ""}, then Android lost the network " +
                        (it.netLostMs?.let { t -> "at ${s1(t)} " } ?: "") + "before/while pinging $fam (ENONET / 0 probes sent)." +
                        (if (e.roamed) " The iteration ended on ${band(e.endBssid, run)}." else if (e.endBssid.isBlank()) " No BSSID at the end: the phone was disconnected." else "") +
                        (deauth?.let { d -> " Lower layer: $d" } ?: ""),
                    "ONT", "L2 Wi-Fi", if (deauth != null || e.roamed) "High" else "Medium", ev + llEv,
                    "Check ONT band steering / BSS transition (802.11v) and client-kick thresholds; repeat with steering off or separate 2.4/5 GHz SSIDs. " +
                        "Grant READ_LOGS to record the 802.11 disconnect reason.",
                )
            }
            "no $fam default route".lowercase(Locale.US) in pr && v6 && e.v6Global && p.sent > 0 && p.received == 0 -> {
                if (!e.v6Dns) ev += "no IPv6 DNS server (RDNSS) installed"
                ev += "probes rejected locally in ${p.totalMs} ms (ENETUNREACH)"
                if (e.api > 0) ev += "Android API ${e.api}"
                return RootCause("RC-L3-V6-RA-ROUTE", "IPv6 provisioning", "IPv6 default route not installed by the phone",
                    "The phone took a global IPv6 address from the ONT's Router Advertisement (SLAAC) but installed no IPv6 default route" +
                        (if (!e.v6Dns) " and no IPv6 DNS" else "") + ", so every IPv6 ping failed locally with ENETUNREACH. " +
                        "This happens when the RA's router lifetime is 0 or shorter than the phone accepts" +
                        (if (e.api >= 34) " (Android 14+ ignores RA lifetimes below 180 s)" else "") + ".",
                    "ONT + client", "L3 IPv6", "High", ev, raFix(e.api))
            }
            "no $fam default route".lowercase(Locale.US) in pr -> return RootCause(if (v6) "RC-L3-V6-RA-ROUTE" else "RC-L3-V4-NOROUTE", if (v6) "IPv6 provisioning" else "IPv4 addressing (DHCPv4)",
                "No $fam default route on Wi-Fi", p.reason, if (v6) "ONT + client" else "ONT", "L3 $fam", "Medium", ev + llEv,
                if (v6) raFix(e.api) else "Check DHCP option 3 (router) on the ONT.")
            "host unreachable" in pr -> return RootCause("RC-L3-HOST-UNREACH", "Data path", "ONT/upstream returned host unreachable", p.reason, "ONT / WAN", "L3 $fam", "High", ev,
                "Check ONT routing / WAN for $fam.")
            "mtu" in pr || "emsgsize" in pr -> return RootCause("RC-L3-MTU", "Data path", "Packet larger than path MTU with DF", p.reason, "Test setup", "L3 $fam", "High", ev,
                "Reduce packet size or set DF to DONT (this is an MTU test result).")
            "refused the tcp" in pr -> return RootCause("RC-L4-REFUSED", "Data path", "Target port closed", p.reason, "Test setup", "Internet", "High", ev, "Use an open port or ICMP.")
            "not permitted" in pr -> return RootCause("RC-DEV-ICMP", "Device policy", "Phone blocks ICMP sockets", p.reason, "Client device", "L3 $fam", "High", ev,
                "Use TCP or HTTPS ping type on this phone.")
            "dns off" in pr -> return RootCause("RC-SETUP-DNS-OFF", "Test setup", "Host name target with DNS off", p.reason, "Test setup", "Test", "High", ev, "Use an IP target or enable Resolve host names.")
            "no internet" in pr -> return RootCause("RC-WAN-DOWN", "Internet / upstream", "No internet path through the ONT", p.reason, "Upstream / ISP", "Internet", "Medium", ev + llEv,
                "Check the ONT WAN / PPPoE status and upstream connectivity at that time.")
            p.received == 0 && it.validatedMs != null -> return RootCause("RC-UP-ICMP-LOSS", "Internet / upstream", "$fam pings lost although internet was validated", p.reason,
                "Upstream / ISP", "Internet", "Medium", ev, "Repeat with TCP/HTTPS ping type to rule out ICMP filtering; compare other phones at the same time.")
            p.received > 0 -> return RootCause("RC-PING-LOSS", "Data path", "Too many $fam pings lost (${p.lossPct}%, limit ${run.config.maxPingLossPct}%)", p.reason,
                "ONT / RF", "L3 $fam", "Medium", ev + llEv, "Compare RSSI and BSSID with good iterations; check channel load, interference and the WAN at that time.")
            else -> return RootCause("RC-PING-OTHER", "Data path", "$fam ping failed", p.reason.ifBlank { it.reason }, "Unknown", "L3 $fam", "Low", ev + llEv)
        }
    }

    // ------------------------------------------------------------------ run level

    /** Returns the run with [CdIteration.rootCause] filled for every failed iteration. */
    fun annotate(run: CdRun): CdRun = run.copy(iterations = run.iterations.map { it.copy(rootCause = classify(run, it)) })

    fun findings(run0: CdRun): List<RunFinding> {
        val run = if (run0.iterations.any { !it.passed && it.rootCause == null }) annotate(run0) else run0
        val n = run.iterations.size
        if (n == 0) return emptyList()
        val out = ArrayList<RunFinding>()
        run.iterations.mapNotNull { it.rootCause }.groupBy { it.code }.forEach { (code, list) ->
            val rc = list.first()
            val conf = if (list.any { it.confidence == "High" }) "High" else if (list.any { it.confidence == "Medium" }) "Medium" else "Low"
            out += RunFinding(code, rc.title, rc.category, rc.owner, conf, list.size, n, pattern(list.size, n), rc.detail, rc.fix)
        }
        // observations on passed iterations too
        val evs = run.iterations.map { evidence(run, it) }
        val roams = evs.count { it.roamed }
        val assocBssids = evs.map { it.assocBssid }.filter { it.isNotBlank() }.groupingBy { it }.eachCount()
        if (roams > 0 || assocBssids.size > 1) {
            val main = assocBssids.maxByOrNull { it.value }?.key.orEmpty()
            val moved = evs.count { it.roamed || (it.assocBssid.isNotBlank() && it.assocBssid != main) }
            out += RunFinding("OBS-STEER", "Phone used more than one ONT BSSID (band steering)", "Link stability", "ONT", "High", moved, n, "Observation",
                "Associated per BSSID: " + assocBssids.entries.joinToString(", ") { "${band(it.key, run)} ×${it.value}" } +
                    "; changed BSSID after associating in $roams iteration(s).",
                "Expected with band steering; check it never drops the link after IP setup (RC-L2-STEER / RC-L2-LINKLOST).")
        }
        val noV6Dns = run.iterations.count { it.ipv6Ms != null && it.link.dns.isNotEmpty() && it.link.dns.none { d -> ':' in d } }
        if (noV6Dns > 0) out += RunFinding("OBS-V6-NODNS", "IPv6 DNS (RDNSS) not installed", "IPv6 provisioning", "ONT + client", "Medium", noV6Dns, n,
            pattern(noV6Dns, n).let { if (it == "Intermittent") "Observation" else it },
            "Global IPv6 present but only IPv4 DNS servers configured — RDNSS from the ONT's RA was not accepted.", raFix(androidApi(run.android)))
        val lossy = run.iterations.count { listOfNotNull(it.ping4, it.ping6).any { p -> p.received in 1 until p.sent } && it.passed }
        if (lossy > 0) out += RunFinding("OBS-PING-LOSS", "Partial ping loss (iteration still passed)", "Data path", "ONT / RF", "Medium", lossy, n, "Observation",
            "Some echo replies lost in $lossy iteration(s).", "Compare RSSI and BSSID of lossy iterations; check airtime / interference.")
        return out.sortedWith(compareBy<RunFinding> { if (it.pattern == "Observation") 1 else 0 }.thenByDescending { it.count })
    }

    fun pattern(k: Int, n: Int): String = when {
        n == 0 -> "Observation"
        k * 100 >= 80 * n -> "Systematic"
        k * 100 >= 20 * n -> "Frequent"
        else -> "Intermittent"
    }
}
