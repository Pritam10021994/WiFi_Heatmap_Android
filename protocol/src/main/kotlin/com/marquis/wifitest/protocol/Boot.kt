package com.marquis.wifitest.protocol

import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Test Case 4 – ONT boot-up cycle, Android (Wi-Fi client) side. Same KPIs and the same CSV columns as the Windows
 * laptop script (tools/windows/ONT_Bootup_Test.ps1), so laptop (Ethernet) and phone (Wi-Fi) results line up.
 * The ONT power is driven by the external PDU script; there is no ONT CLI / GUI access in this test.
 */

@Serializable
data class BootConfig(
    val iterations: Int = 10,
    val bootTimeoutSec: Int = 300,       // from the power loss: ONT back + IPv4 + IPv6 + Internet
    val offGapSec: Int = 2,              // unused (kept for saved settings); T0 = the client detects the ONT ON
    val settleSec: Int = 5,              // after everything is up, before the pings
    val ipv6Optional: Boolean = false,
    val ipv4Target: String = "8.8.8.8",
    val ipv6Target: String = "2001:4860:4860::8888",
    val pingCount: Int = 10,
    val pingIntervalMs: Int = 1000,
    val pingTimeoutMs: Int = 1000,
    val maxPingLossPct: Int = 20,        // more loss than this = FAIL
    val waitDownTimeoutSec: Int = 0,     // 0 = wait for the power script forever
) {
    fun text() = "$iterations boot-ups · boot timeout $bootTimeoutSec s · settle $settleSec s · ping $pingCount × v4 $ipv4Target + v6 $ipv6Target, " +
        "gap $pingIntervalMs ms, timeout $pingTimeoutMs ms, loss ≤ $maxPingLossPct %" + if (ipv6Optional) " · IPv6 optional" else ""
}

@Serializable
data class BootEvent(val t: Long, val text: String)

@Serializable
data class BootMedium(
    val medium: String = "WIFI",              // ETH / WIFI
    val adapter: String = "",
    val mac: String = "",
    val upAt: Long = 0, val v4At: Long = 0, val apipaAt: Long = 0, val v6At: Long = 0,
    val gwReplyAt: Long = 0, val inet4At: Long = 0, val inet6At: Long = 0, val ncsi4At: Long = 0, val ncsi6At: Long = 0,
    val ncsiText: String = "",
    val speedMbps: Int = 0, val ssid: String = "", val bssid: String = "", val band: String = "", val channel: Int = 0, val rssi: Int = 0,
    val v4: String = "", val gw4: String = "", val dns4: String = "", val dhcp: String = "", val leaseSec: Int = 0, val leaseObtained: Long = 0,
    val leaseFresh: Boolean? = null,
    val v6: String = "", val v6Origin: String = "", val gw6: String = "", val dns6: String = "",
    val ping4: PingStats? = null, val ping6: PingStats? = null,
    val flaps: Int = 0,
    val kpi: Map<String, String> = emptyMap(),
    val passed: Boolean = false, val failStage: String = "NONE", val reason: String = "", val warnings: List<String> = emptyList(),
    val ontSees: String = "", val logCause: String = "", val logLines: List<String> = emptyList(),
)

@Serializable
data class BootIteration(
    val index: Int,
    val lossAt: Long = 0,
    val cuts: List<Long> = emptyList(),
    val t0: Long = 0,
    val t0Source: String = "",
    val ontReadyAt: Long = 0,
    val ontBootAt: Long = 0,
    val endedAt: Long = 0,
    val aborted: String = "",
    val media: List<BootMedium> = emptyList(),
    val timeline: List<BootEvent> = emptyList(),
    val passed: Boolean = false,
)

@Serializable
data class BootRun(
    val runId: String,
    val deviceName: String = "",
    val deviceModel: String = "",
    val os: String = "",
    val adapter: String = "",
    val ontIp: String = "",
    val ontModel: String = "",
    val ontFirmware: String = "",
    val tester: String = "",
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val stoppedReason: String = "",
    val t0Method: String = "",
    val config: BootConfig = BootConfig(),
    val iterations: List<BootIteration> = emptyList(),
)

object Boot {
    val STAGE = linkedMapOf("NONE" to "—", "LINK" to "Link / Wi-Fi reconnect", "IPV4" to "IPv4 (DHCP)", "IPV6" to "IPv6", "INET4" to "Internet IPv4",
        "INET6" to "Internet IPv6", "PING4" to "Ping IPv4", "PING6" to "Ping IPv6", "ABORTED" to "Aborted")
    val KPIS = linkedMapOf("LINK" to "Link / Wi-Fi reconnect", "IPV4" to "IPv4 address from ONT", "IPV6" to "Global IPv6 address",
        "INET4" to "Internet IPv4 up", "INET6" to "Internet IPv6 up", "PING4" to "Ping IPv4", "PING6" to "Ping IPv6")
    val MEDIUM = mapOf("ETH" to "Ethernet", "WIFI" to "Wi-Fi")

    fun rel(at: Long, ref: Long): Long? = if (at > 0 && ref > 0) at - ref else null
    fun sec(ms: Long?): String = if (ms == null) "" else String.format(Locale.US, "%.1f", ms / 1000.0)
    fun secD(ms: Long?): Double? = ms?.let { (it / 100.0).roundToInt() / 10.0 }

    fun pingReason(s: PingStats?, fam: String, medium: String): String {
        if (s == null || (s.received == s.sent && s.sent > 0)) return ""
        val err = s.error.uppercase()
        return when {
            err.contains("ENETUNREACH") || err.contains("NO ROUTE") -> "$fam network unreachable on $medium – no $fam default route / source address not usable"
            err.contains("EHOSTUNREACH") -> "$fam host unreachable on $medium – ICMP unreachable from the ONT / upstream"
            s.received == 0 -> "No $fam ping replies from ${s.target} on $medium – ONT WAN / NAT / firewall or upstream"
            else -> "$fam packet loss ${s.lossPct}% (${s.received}/${s.sent}) on $medium"
        }
    }

    /** Verdict per medium (same rules as the Windows script; every KPI judged on its own: PASS / FAIL / NR / WARN). */
    fun evaluate(it: BootIteration, cfg: BootConfig, ontIp: String): BootIteration {
        val t0 = it.t0
        val media = it.media.map { r ->
            val m = MEDIUM[r.medium] ?: r.medium
            val k = LinkedHashMap<String, String>()
            k["LINK"] = if (r.upAt > 0) "PASS" else "FAIL"
            k["IPV4"] = if (r.upAt == 0L) "NR" else if (r.v4At > 0) "PASS" else "FAIL"
            k["IPV6"] = if (r.upAt == 0L) "NR" else if (r.v6At > 0) "PASS" else if (cfg.ipv6Optional) "WARN" else "FAIL"
            k["INET4"] = if (r.v4At == 0L) "NR" else if (r.inet4At > 0) "PASS" else "FAIL"
            k["INET6"] = if (r.v6At == 0L) "NR" else if (r.inet6At > 0) "PASS" else if (cfg.ipv6Optional) "WARN" else "FAIL"
            k["PING4"] = if (r.ping4 == null) "NR" else if (r.ping4.within(cfg.maxPingLossPct)) "PASS" else "FAIL"
            k["PING6"] = if (r.ping6 == null) "NR" else if (r.ping6.within(cfg.maxPingLossPct)) "PASS" else if (cfg.ipv6Optional) "WARN" else "FAIL"
            val fail = listOf("LINK", "IPV4", "IPV6", "INET4", "INET6", "PING4", "PING6").firstOrNull { k[it] == "FAIL" }
            val lim = when {
                it.aborted.isNotBlank() && t0 > 0 -> "before the ONT went down again (${sec(rel(it.endedAt, t0))} s after ONT ON – next power cycle)"
                it.aborted.isNotBlank() -> "before the ONT went down again (next power cycle)"
                t0 > 0 -> "within ${cfg.bootTimeoutSec} s of the power loss"
                else -> "within ${cfg.bootTimeoutSec} s of the power loss – the ONT was never detected ON"
            }
            val why = when (fail) {
                "LINK" -> if (r.medium == "WIFI") "Wi-Fi did not reconnect to the ONT $lim (SSID not back / auto-connect)" else "Ethernet link did not come up $lim"
                "IPV4" -> if (r.apipaAt > 0) "Only APIPA – the ONT DHCP server did not answer $lim" else "No IPv4 address from the ONT $lim"
                "IPV6" -> "No global IPv6 – no Router Advertisement with a prefix (SLAAC) / DHCPv6 not answered"
                "INET4" -> "LAN IPv4 ok but ${cfg.ipv4Target} never replied – ONT WAN / NAT / upstream not up"
                "INET6" -> "Global IPv6 ok but ${cfg.ipv6Target} never replied – ONT IPv6 WAN / prefix delegation / upstream"
                "PING4" -> r.ping4?.reason ?: ""
                "PING6" -> r.ping6?.reason ?: ""
                else -> ""
            }
            val w = ArrayList<String>()
            if (k["IPV6"] == "WARN") w += "no global IPv6 (optional)"
            r.ping4?.let { p -> if (p.received in 1 until p.sent) w += p.reason }
            r.ping6?.let { p -> if (p.received in 1 until p.sent) w += p.reason }
            if (r.apipaAt > 0 && r.v4At > 0) w += "APIPA first, DHCP address after ${sec(r.v4At - r.apipaAt)} s"
            if (r.leaseFresh == false) w += "kept the previous DHCP lease (no new DHCPACK after the boot)"
            if (ontIp.isNotBlank() && r.gw4.isNotBlank() && r.gw4 != ontIp) w += "IPv4 gateway ${r.gw4} is not the ONT $ontIp"
            if (r.inet4At > 0 && r.ncsi4At == 0L) w += if (r.medium == "WIFI" && r.adapter.contains("Android")) "Android never validated the network although pings worked" else "Windows NCSI never showed IPv4 Internet although pings worked"
            if (r.flaps > 0) w += "Wi-Fi dropped ${r.flaps}x for less than ${PowerLoss.MIN_OFF_MS / 1000} s after the boot (not a power cut)"
            r.copy(kpi = k, failStage = fail ?: "NONE", passed = fail == null, reason = why, warnings = w)
        }
        return it.copy(media = media, passed = media.all { it.passed })
    }

    // ============================================================================ CSV (identical columns to the Windows script)
    val HEADERS = listOf("Run ID", "Device", "Iteration", "Medium", "Adapter", "Client MAC", "Result", "Fail stage", "Reason", "Warnings",
        "Power loss at", "Power cuts seen", "ONT ON (T0)", "T0 source", "ONT kernel start (s after T0)", "ONT ready – first LAN IP (s)",
        "Link up (s)", "Link speed (Mbps)", "SSID", "BSSID", "Band", "Channel", "RSSI (dBm)",
        "IPv4 obtained", "IPv4", "IPv4 (s from ONT ON)", "IPv4 (s after link up)", "IPv4 gateway", "IPv4 DNS", "DHCP server", "Lease (s)", "DHCP lease obtained (Windows)", "New lease after boot",
        "IPv6 obtained", "IPv6 (global)", "IPv6 origin", "IPv6 (s from ONT ON)", "IPv6 (s after link up)", "IPv6 gateway", "IPv6 DNS",
        "ONT LAN reachable (s)", "Internet IPv4 (s)", "Internet IPv6 (s)", "NCSI IPv4 Internet (s)", "NCSI IPv6 Internet (s)", "NCSI state",
        "Ping4 target", "Ping4 sent", "Ping4 recv", "Ping4 loss %", "Ping4 min", "Ping4 avg", "Ping4 max", "Ping4 RTTs", "Ping4 reason",
        "Ping6 target", "Ping6 sent", "Ping6 recv", "Ping6 loss %", "Ping6 min", "Ping6 avg", "Ping6 max", "Ping6 RTTs", "Ping6 reason",
        "KPI link", "KPI IPv4", "KPI IPv6", "KPI Internet v4", "KPI Internet v6", "KPI Ping v4", "KPI Ping v6",
        "ONT sees this client", "Lower-layer cause", "Lower-layer log lines", "Timeline")

    private fun q(v: Any?): String { val t = when (v) { null -> ""; is Double -> fmt(v); else -> v.toString() }; return if (t.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + t.replace("\"", "\"\"") + "\"" else t }
    private fun fmt(d: Double) = if (d == Math.floor(d) && kotlin.math.abs(d) < 1e12) d.toLong().toString() else String.format(Locale.US, "%.3f", d).trimEnd('0').trimEnd('.')
    private fun line(v: List<Any?>) = v.joinToString(",") { q(it) } + "\r\n"
    private fun yn(b: Boolean?) = when (b) { null -> ""; true -> "Yes"; false -> "No" }
    private fun rtts(p: PingStats): String {
        // received RTTs in order; lost requests as "x"
        val got = p.rtts.map { fmt((it * 10).roundToInt() / 10.0) }
        return (got + List(max(0, p.sent - got.size)) { "x" }).joinToString(" ")
    }

    fun timeline(it: BootIteration): String {
        val ref = if (it.t0 > 0) it.t0 else it.lossAt
        return it.timeline.joinToString(" | ") { e -> String.format(Locale.US, "%+.1fs %s", (e.t - ref) / 1000.0, e.text) }
    }

    fun row(run: BootRun, it: BootIteration, r: BootMedium): List<Any?> {
        val t0 = it.t0; val p4 = r.ping4; val p6 = r.ping6
        return listOf(run.runId, run.deviceName, it.index, MEDIUM[r.medium] ?: r.medium, r.adapter, r.mac, if (r.passed) "PASS" else "FAIL", STAGE[r.failStage] ?: r.failStage, r.reason, r.warnings.joinToString("; "),
            Ux.date(it.lossAt), it.cuts.size, Ux.time(t0).dropLast(2), it.t0Source, sec(rel(it.ontBootAt, t0)), sec(rel(it.ontReadyAt, t0)),
            sec(rel(r.upAt, t0)), r.speedMbps.takeIf { it > 0 }, r.ssid, r.bssid, r.band, r.channel.takeIf { it > 0 }, r.rssi.takeIf { it != 0 },
            yn(r.v4At > 0), r.v4, sec(rel(r.v4At, t0)), sec(rel(r.v4At, r.upAt)), r.gw4, r.dns4, r.dhcp, r.leaseSec.takeIf { it > 0 }, Ux.time(r.leaseObtained).dropLast(2), yn(r.leaseFresh),
            yn(r.v6At > 0), r.v6, r.v6Origin, sec(rel(r.v6At, t0)), sec(rel(r.v6At, r.upAt)), r.gw6, r.dns6,
            sec(rel(r.gwReplyAt, t0)), sec(rel(r.inet4At, t0)), sec(rel(r.inet6At, t0)), sec(rel(r.ncsi4At, t0)), sec(rel(r.ncsi6At, t0)), r.ncsiText,
            p4?.target, p4?.sent, p4?.received, p4?.lossPct, p4?.minMs, p4?.avgMs, p4?.maxMs, p4?.let { rtts(it) }, p4?.reason,
            p6?.target, p6?.sent, p6?.received, p6?.lossPct, p6?.minMs, p6?.avgMs, p6?.maxMs, p6?.let { rtts(it) }, p6?.reason,
            r.kpi["LINK"], r.kpi["IPV4"], r.kpi["IPV6"], r.kpi["INET4"], r.kpi["INET6"], r.kpi["PING4"], r.kpi["PING6"],
            r.ontSees, r.logCause, r.logLines.joinToString(" || "), timeline(it))
    }

    fun csv(run: BootRun): String = buildString {
        append('﻿')
        listOf("Test" to "Test Case 4 – ONT boot-up cycle (LAN IP allocation, Internet, ping)", "Run ID" to run.runId, "Device" to run.deviceName, "Model" to run.deviceModel,
            "OS" to run.os, "Wi-Fi adapter" to run.adapter, "ONT IP" to run.ontIp, "ONT model" to run.ontModel, "ONT firmware" to run.ontFirmware, "ONT access" to "off (no ONT login in this test)",
            "Tester" to run.tester, "Started" to Ux.date(run.startedAt), "Ended" to Ux.date(run.endedAt), "Stopped" to run.stoppedReason, "Config" to run.config.text())
            .forEach { append(line(listOf(it.first, it.second))) }
        append("\r\n"); append(line(HEADERS))
        run.iterations.forEach { it -> it.media.forEach { r -> append(line(row(run, it, r))) } }
    }

    // ============================================================================ aggregation for the report / screen
    data class Count(val pass: Int, val fail: Int, val nr: Int, val warn: Int) { val pct: Double? get() = if (pass + fail == 0) null else (pass * 1000.0 / (pass + fail)).roundToInt() / 10.0 }
    fun count(run: BootRun, medium: String, k: String): Count {
        var p = 0; var f = 0; var n = 0; var w = 0
        run.iterations.forEach { it -> it.media.filter { it.medium == medium }.forEach { r -> when (r.kpi[k]) { "PASS" -> p++; "FAIL" -> f++; "WARN" -> w++; else -> n++ } } }
        return Count(p, f, n, w)
    }
    fun secs(run: BootRun, medium: String, pick: (BootIteration, BootMedium) -> Long?): List<Double?> =
        run.iterations.map { it -> it.media.firstOrNull { m -> m.medium == medium }?.let { r -> secD(pick(it, r)) } }
    fun stat(v: List<Double?>): List<String> {
        val a = v.filterNotNull(); if (a.isEmpty()) return listOf("-", "-", "-", "0")
        fun f(d: Double) = String.format(Locale.US, "%.1f", d)
        return listOf(f(a.min()), f(a.average()), f(a.max()), "${a.size}")
    }
}

/** PDF of an Android Test 4 run (the laptop script writes its own HTML/PDF with the same KPIs). */
object BootReport {
    private const val M = 36.0
    private const val NAVY = 0x0F172A; private const val MUTED = 0x6B7280; private const val LINE = 0xE5E7EB
    private const val GREEN = 0x047857; private const val RED = 0xB91C1C; private const val AMBER = 0xB45309
    private val SERIES = listOf("IPv4" to 0x00B894, "IPv6" to 0xF2A600, "Internet v4" to 0x257DE0, "Internet v6" to 0xF47230)
    private class Cur(var y: Double)

    private fun header(p: SimplePdf, sub: String) {
        p.rect(0.0, 0.0, p.pageWidth, 64.0, fill = NAVY)
        p.text(M, 30.0, "ONT Boot-up Cycle Test Report", 16.0, bold = true, color = 0xFFFFFF)
        p.text(M, 48.0, "Test Case 4 - Android Wi-Fi client  |  $sub", 8.5, color = 0xCBD5E1)
    }
    private fun ensure(p: SimplePdf, c: Cur, need: Double, sub: String) { if (c.y + need > p.pageHeight - 40) { p.newPage(); header(p, sub); c.y = 90.0 } }
    private fun section(p: SimplePdf, c: Cur, t: String) { c.y += 8; p.text(M, c.y, t, 11.5, bold = true, color = NAVY); p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, 0x94A3B8, 0.8); c.y += 18 }
    private fun th(p: SimplePdf, c: Cur, cols: List<Pair<String, Double>>) {
        p.rect(M, c.y - 10, p.pageWidth - 2 * M, 15.0, fill = 0xF1F5F9)
        var x = M + 3; cols.forEach { (t, w) -> p.text(x, c.y, p.fit(t, w - 3, 7.4, true), 7.4, bold = true, color = NAVY); x += w }; c.y += 14
    }
    private fun tr(p: SimplePdf, c: Cur, cols: List<Pair<String, Double>>, v: List<String>, colors: Map<Int, Int> = emptyMap()) {
        var x = M + 3
        cols.forEachIndexed { i, (_, w) -> p.text(x, c.y, p.fit(v.getOrElse(i) { "" }, w - 4, 7.3), 7.3, bold = colors.containsKey(i), color = colors[i] ?: 0x1F2937); x += w }
        p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, LINE, 0.4); c.y += 12.5
    }

    fun build(run: BootRun): ByteArray {
        val p = SimplePdf()
        val sub = "${run.runId} · ${run.deviceName} · ${Ux.date(run.startedAt)}"
        p.newPage(); header(p, sub)
        val c = Cur(86.0)
        val its = run.iterations
        val ok = its.count { it.passed }
        val bad = its.size - ok
        p.rect(M, c.y, p.pageWidth - 2 * M, 34.0, fill = if (bad == 0 && its.isNotEmpty()) 0xDCFCE7 else 0xFEE2E2)
        p.text(M + 12, c.y + 21, "${its.size} ONT boot-ups captured - $ok PASS - $bad with a failure" + if (run.stoppedReason.isNotBlank()) " - ${run.stoppedReason}" else "",
            11.5, bold = true, color = if (bad == 0 && its.isNotEmpty()) GREEN else RED)
        c.y += 48

        section(p, c, "KPI pass / fail (Wi-Fi)")
        val kc = listOf("KPI" to 200.0, "Pass" to 60.0, "Fail" to 60.0, "Not reached" to 80.0, "Pass %" to 123.0)
        th(p, c, kc)
        Boot.KPIS.forEach { (k, label) ->
            val n = Boot.count(run, "WIFI", k)
            tr(p, c, kc, listOf(label + if (k == "PING4") " (${run.config.ipv4Target})" else if (k == "PING6") " (${run.config.ipv6Target})" else "", "${n.pass}",
                "${n.fail}" + if (n.warn > 0) " +${n.warn}w" else "", "${n.nr}", n.pct?.let { "$it %" } ?: "-"), if (n.fail > 0) mapOf(2 to RED) else emptyMap())
        }

        section(p, c, "Timing after ONT power-ON (seconds)")
        val sc = listOf("KPI" to 220.0, "Min" to 70.0, "Avg" to 70.0, "Max" to 70.0, "n" to 93.0)
        th(p, c, sc)
        val rows = listOf<Pair<String, (BootIteration, BootMedium) -> Long?>>(
            "Power loss → ONT detected ON (Wi-Fi back)" to { i, _ -> Boot.rel(i.t0, i.lossAt) },
            "IPv4 address" to { i, r -> Boot.rel(r.v4At, i.t0) },
            "IPv4 after association" to { _, r -> Boot.rel(r.v4At, r.upAt) },
            "Global IPv6 address" to { i, r -> Boot.rel(r.v6At, i.t0) },
            "IPv6 after association" to { _, r -> Boot.rel(r.v6At, r.upAt) },
            "ONT LAN IP replies to ping" to { i, r -> Boot.rel(r.gwReplyAt, i.t0) },
            "Internet IPv4 (${run.config.ipv4Target} first reply)" to { i, r -> Boot.rel(r.inet4At, i.t0) },
            "Internet IPv6 (${run.config.ipv6Target} first reply)" to { i, r -> Boot.rel(r.inet6At, i.t0) },
            "Android validated (IPv4)" to { i, r -> Boot.rel(r.ncsi4At, i.t0) },
            "Android validated (IPv6 route)" to { i, r -> Boot.rel(r.ncsi6At, i.t0) },
        )
        rows.forEach { (l, f) -> val s = Boot.stat(Boot.secs(run, "WIFI", f)); tr(p, c, sc, listOf(l) + s) }
        listOf("Ping IPv4 avg RTT (ms)" to { r: BootMedium -> r.ping4?.avgMs }, "Ping IPv6 avg RTT (ms)" to { r: BootMedium -> r.ping6?.avgMs }).forEach { (l, f) ->
            tr(p, c, sc, listOf(l) + Boot.stat(its.map { it.media.firstOrNull()?.let(f) }))
        }
        p.text(M, c.y + 2, p.fit("T0 = ONT ON: ${run.t0Method}", p.pageWidth - 2 * M, 7.6), 7.6, color = MUTED); c.y += 14

        ensure(p, c, 230.0, sub)
        section(p, c, "Address allocation and Internet-up time per boot (s after ONT ON)")
        chart(p, c, run)

        val fails = its.flatMap { i -> i.media.filter { !it.passed }.map { i to it } }
        ensure(p, c, 50.0, sub)
        section(p, c, "Failure causes")
        if (fails.isEmpty()) { p.text(M, c.y, "No failures.", 8.5, color = MUTED); c.y += 14 } else {
            val fc = listOf("Stage" to 90.0, "Reason" to 250.0, "Count" to 40.0, "Iterations" to 143.0)
            th(p, c, fc)
            fails.groupBy { it.second.failStage + "|" + it.second.reason }.entries.sortedByDescending { it.value.size }.forEach { (_, g) ->
                ensure(p, c, 14.0, sub)
                val r = g.first().second
                tr(p, c, fc, listOf(Boot.STAGE[r.failStage] ?: r.failStage, r.reason, "${g.size}", g.joinToString(", ") { "${it.first.index}" }), mapOf(0 to RED))
                g.mapNotNull { it.second.logCause.takeIf { s -> s.isNotBlank() } }.distinct().take(2).forEach { cause ->
                    ensure(p, c, 11.0, sub); p.text(M + 8, c.y, p.fit("lower layer: $cause", p.pageWidth - 2 * M - 8, 7.0), 7.0, color = MUTED); c.y += 10
                }
            }
        }

        ensure(p, c, 60.0, sub)
        section(p, c, "Iterations")
        val ic = listOf("#" to 18.0, "Result" to 62.0, "Cuts" to 24.0, "OFF→ON" to 32.0, "IPv4" to 32.0, "IPv6" to 32.0, "LAN gw" to 34.0, "Inet v4" to 36.0,
            "Inet v6" to 36.0, "Valid." to 32.0, "Ping4" to 47.0, "Ping6" to 47.0, "Address / AP" to 91.0)
        th(p, c, ic)
        its.forEach { it ->
            val r = it.media.firstOrNull() ?: return@forEach
            ensure(p, c, 14.0, sub); if (c.y < 100) th(p, c, ic)
            val t0 = it.t0
            tr(p, c, ic, listOf("${it.index}", if (r.passed) "PASS" else "FAIL " + (Boot.STAGE[r.failStage] ?: ""), "${it.cuts.size}", Boot.sec(Boot.rel(t0, it.lossAt)),
                Boot.sec(Boot.rel(r.v4At, t0)), Boot.sec(Boot.rel(r.v6At, t0)), Boot.sec(Boot.rel(r.gwReplyAt, t0)), Boot.sec(Boot.rel(r.inet4At, t0)),
                Boot.sec(Boot.rel(r.inet6At, t0)), Boot.sec(Boot.rel(r.ncsi4At, t0)),
                r.ping4?.let { "${it.received}/${it.sent} ${it.avgMs?.let { a -> String.format(Locale.US, "%.0f", a) } ?: "-"}ms" } ?: "-",
                r.ping6?.let { "${it.received}/${it.sent} ${it.avgMs?.let { a -> String.format(Locale.US, "%.0f", a) } ?: "-"}ms" } ?: "-",
                if (r.upAt > 0) listOf(r.v4, "${Ux.shortBand(r.band)} ch${r.channel} ${r.rssi}dBm").filter { s -> s.isNotBlank() }.joinToString(" ") else "-"),
                mapOf(1 to if (r.passed) GREEN else RED))
            if (r.reason.isNotBlank()) { ensure(p, c, 12.0, sub); p.text(M + 20, c.y - 1, p.fit(r.reason, p.pageWidth - 2 * M - 20, 7.0), 7.0, color = RED); c.y += 11 }
            if (r.warnings.isNotEmpty()) { ensure(p, c, 12.0, sub); p.text(M + 20, c.y - 1, p.fit("! " + r.warnings.joinToString("; "), p.pageWidth - 2 * M - 20, 7.0), 7.0, color = AMBER); c.y += 11 }
        }
        p.text(M, c.y + 2, "OFF→ON = power loss → ONT detected ON (s). Other times in seconds after T0. Valid. = Android validation (Windows NCSI equivalent).", 7.4, color = MUTED); c.y += 16

        ensure(p, c, 140.0, sub)
        section(p, c, "Setup and agenda")
        listOf("Phone" to "${run.deviceName} · ${run.deviceModel} · ${run.os}", "Wi-Fi" to run.adapter, "ONT" to "${run.ontModel} ${run.ontFirmware} · LAN IP ${run.ontIp}",
            "ONT power" to "External PDU / APC power script (flow chart). Not controlled by the app. No ONT SSH / GUI login.",
            "T0" to run.t0Method, "Configuration" to run.config.text(), "Tester" to run.tester,
            "Agenda" to "Wait for ONT power loss (Wi-Fi lost) → ONT detected ON when the Wi-Fi associates (T0) → from T0: IPv4 (DHCP), global IPv6 (SLAAC), ONT LAN reply, Internet IPv4 / IPv6 first reply, " +
                "Android validation → ${run.config.pingCount} pings to ${run.config.ipv4Target} and ${run.config.ipv6Target} at ${run.config.pingIntervalMs} ms → next power cycle.")
            .forEach { (k, v) -> ensure(p, c, 12.0, sub); p.text(M, c.y, k, 8.0, color = MUTED); c.y = p.paragraph(M + 90, c.y, v, p.pageWidth - 2 * M - 90, 8.0) + 3 }

        val n = p.pageCount
        for (i in 0 until n) {
            p.goto(i)
            p.line(M, p.pageHeight - 30, p.pageWidth - M, p.pageHeight - 30, LINE, 0.5)
            p.text(M, p.pageHeight - 18, "ONT WiFi Heatmap - Test Case 4 ONT boot-up cycle (Android)", 7.5, color = MUTED)
            p.textRight(p.pageWidth - M, p.pageHeight - 18, "Page ${i + 1} of $n", 7.5, color = MUTED)
        }
        return p.bytes()
    }

    private fun chart(p: SimplePdf, c: Cur, run: BootRun) {
        val its = run.iterations
        if (its.isEmpty()) { p.text(M, c.y, "No data.", 8.5, color = MUTED); c.y += 14; return }
        val series = listOf<(BootIteration, BootMedium) -> Long?>(
            { i, r -> Boot.rel(r.v4At, i.t0) }, { i, r -> Boot.rel(r.v6At, i.t0) }, { i, r -> Boot.rel(r.inet4At, i.t0) }, { i, r -> Boot.rel(r.inet6At, i.t0) })
            .map { f -> Boot.secs(run, "WIFI", f) }
        val all = series.flatten().filterNotNull()
        val x0 = M + 30; val x1 = p.pageWidth - M; val top = c.y + 20; val h = 150.0; val bottom = top + h
        var lx = x0
        SERIES.forEachIndexed { i, (n, col) ->
            p.line(lx, c.y + 4, lx + 16, c.y + 4, col, 2.0)
            if (i % 2 == 0) p.rect(lx + 5, c.y + 1, 6.0, 6.0, fill = col) else p.rect(lx + 5, c.y + 1, 6.0, 6.0, stroke = col, lineWidth = 1.5)
            p.text(lx + 20, c.y + 7, n, 7.5, color = 0x374151); lx += 30 + p.width(n, 7.5) + 12
        }
        val mx = (all.maxOrNull() ?: 10.0).let { v -> listOf(10.0, 20.0, 30.0, 50.0, 100.0, 150.0, 200.0, 250.0, 300.0, 500.0, 600.0, 1000.0).firstOrNull { it >= v } ?: v }
        val n = its.size
        fun X(i: Int) = if (n == 1) (x0 + x1) / 2 else x0 + (x1 - x0) * i / (n - 1)
        fun Y(v: Double) = bottom - h * min(v, mx) / mx
        for (g in 0..5) { val v = mx * g / 5; p.line(x0, Y(v), x1, Y(v), 0xEEF2F7, 0.5); p.textRight(x0 - 4, Y(v) + 2.5, String.format(Locale.US, "%.0f", v), 6.8, color = MUTED) }
        series.forEachIndexed { si, vals ->
            val col = SERIES[si].second
            for (i in 0 until n - 1) { val a = vals[i]; val b = vals[i + 1]; if (a != null && b != null) p.line(X(i), Y(a), X(i + 1), Y(b), col, 1.6) }
            if (n <= 60) vals.forEachIndexed { i, v ->
                if (v == null) p.text(X(i) - 2, bottom - 2, "x", 7.0, bold = true, color = col)
                else if (si % 2 == 0) p.rect(X(i) - 2.5, Y(v) - 2.5, 5.0, 5.0, fill = col) else p.rect(X(i) - 2.5, Y(v) - 2.5, 5.0, 5.0, stroke = col, lineWidth = 1.4)
            }
        }
        p.line(x0, bottom, x1, bottom, 0x9CA3AF, 0.6)
        val step = max(1, (n + 19) / 20)
        for (i in 0 until n step step) p.text(X(i) - 3, bottom + 11, "${its[i].index}", 6.8, color = MUTED)
        p.text((x0 + x1) / 2 - 40, bottom + 22, "iteration (ONT boot)", 7.0, color = MUTED)
        p.text(x0 - 30, top - 6, "s", 6.8, color = MUTED)
        c.y = bottom + 34
    }
}
