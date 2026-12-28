package com.marquis.wifitest.protocol

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Rebuilds [CdRun]s from Test Case 3 CSV files (the app's per-run CSV, the Master's multi-run CSV, or either after
 * being opened and re-saved in Excel — padded columns, re-formatted dates and numbers). Used by the Master app's
 * "Import CSV" so old results get the current root-cause analysis and the comparative report.
 */
object CdImport {

    /** RFC-4180 reader (quotes, doubled quotes, CR/LF inside quotes). */
    fun rows(text: String): List<List<String>> {
        val out = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var q = false
        var i = 0
        val s = text.removePrefix("﻿")
        while (i < s.length) {
            val ch = s[i]
            if (q) {
                if (ch == '"') {
                    if (i + 1 < s.length && s[i + 1] == '"') { cell.append('"'); i++ } else q = false
                } else cell.append(ch)
            } else when (ch) {
                '"' -> q = true
                ',' -> { row += cell.toString(); cell.clear() }
                '\r' -> {}
                '\n' -> { row += cell.toString(); cell.clear(); out += row; row = ArrayList() }
                else -> cell.append(ch)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row += cell.toString(); out += row }
        return out
    }

    private val DATE_FORMATS = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "dd-MM-yyyy HH:mm:ss", "dd-MM-yyyy HH:mm", "dd/MM/yyyy HH:mm:ss",
        "dd/MM/yyyy HH:mm", "MM/dd/yyyy HH:mm:ss", "MM/dd/yyyy HH:mm", "M/d/yyyy H:mm", "d/M/yyyy H:mm")

    fun date(s: String): Long {
        val t = s.trim()
        if (t.isEmpty()) return 0
        for (f in DATE_FORMATS) {
            val df = SimpleDateFormat(f, Locale.US).apply { isLenient = false }
            val d = runCatching { df.parse(t) }.getOrNull() ?: continue
            return d.time
        }
        return 0
    }

    private fun num(s: String?): Double? = s?.trim()?.replace(",", "")?.takeIf { it.isNotEmpty() && it != "-" }?.toDoubleOrNull()
    private fun long(s: String?): Long? = num(s)?.let { Math.round(it) }
    private fun int(s: String?): Int = num(s)?.toInt() ?: 0
    private fun words(s: String?) = s.orEmpty().split(' ').map { it.trim() }.filter { it.isNotEmpty() }

    private val TL = Regex("^\\+([0-9.]+)s (.*)$")
    fun timeline(s: String): List<TimelineEvent> = s.split(" | ").mapNotNull { part ->
        TL.find(part.trim())?.let { m -> TimelineEvent(Math.round((m.groupValues[1].toDoubleOrNull() ?: 0.0) * 1000), m.groupValues[2]) }
    }

    private fun stage(label: String): CdStage = CdStage.entries.firstOrNull { it.label.equals(label.trim(), true) || it.name.equals(label.trim(), true) }
        ?: if (label.isBlank()) CdStage.NONE else CdStage.NONE

    /** Parses one CSV text into one or more runs. */
    fun runs(text: String): List<CdRun> {
        val all = rows(text)
        val hi = all.indexOfFirst { it.size > 40 && it[0] == "Device" && it.getOrNull(1) == "Device ID" }
        require(hi >= 0) { "Not a Wi-Fi Connect-Disconnect CSV (iteration header row not found)" }
        val h = all[hi].map { it.trim() }
        fun idx(name: String) = h.indexOf(name)
        val kv = all.take(hi).filter { it.size > 1 && it[0].isNotBlank() }.associate { it[0].trim() to it[1].trim() }

        val iterRows = all.drop(hi + 1).filter { r -> r.size >= 20 && r[0].isNotBlank() && r.getOrNull(idx("Iteration"))?.trim()?.toIntOrNull() != null }
        val groups = iterRows.groupBy { r -> (r.getOrNull(idx("Device ID")) ?: "") + "|" + (r.getOrNull(idx("Run ID")) ?: "") }
        return groups.map { (_, rs) ->
            fun c(r: List<String>, name: String) = idx(name).let { i -> if (i >= 0) r.getOrNull(i)?.trim().orEmpty() else "" }
            val first = rs.first()
            val its = rs.map { r ->
                fun ping(prefix: String): PingStats? {
                    val tgt = c(r, "$prefix target")
                    if (tgt.isEmpty() && c(r, "$prefix sent").isEmpty()) return null
                    return PingStats(
                        target = tgt, sent = int(c(r, "$prefix sent")), received = int(c(r, "$prefix recv")),
                        lossPct = num(c(r, "$prefix loss %")) ?: 100.0, minMs = num(c(r, "$prefix min")), avgMs = num(c(r, "$prefix avg")),
                        maxMs = num(c(r, "$prefix max")), firstReplyMs = long(c(r, "$prefix first reply (ms)")), totalMs = long(c(r, "$prefix total (ms)")) ?: 0,
                        method = "ICMP", reason = c(r, "$prefix reason"),
                    )
                }
                val passed = c(r, "Result").equals("PASS", true)
                CdIteration(
                    index = int(c(r, "Iteration")), startedAt = date(c(r, "Started")), passed = passed,
                    failStage = if (passed) CdStage.NONE else stage(c(r, "Fail stage")),
                    reason = c(r, "Reason"), warnings = c(r, "Warnings").split("; ").filter { it.isNotBlank() },
                    offConfirmMs = long(c(r, "OFF confirm (ms)")), offHeldMs = ((num(c(r, "OFF held (s)")) ?: 0.0) * 1000).toLong(),
                    radioOnMs = long(c(r, "Radio ON (ms)")), connectMs = long(c(r, "Auto-connect (ms)")),
                    ipv4Ms = long(c(r, "IPv4 (ms from ON)")), ipv4AfterAssocMs = long(c(r, "IPv4 (ms after assoc)")),
                    ipv6Ms = long(c(r, "IPv6 (ms from ON)")), ipv6AfterAssocMs = long(c(r, "IPv6 (ms after assoc)")),
                    validatedMs = long(c(r, "Validated (ms)")),
                    link = WifiBrief(
                        ssid = c(r, "SSID"), bssid = c(r, "BSSID"), band = c(r, "Band"), channel = int(c(r, "Channel")), rssi = int(c(r, "RSSI")),
                        linkMbps = int(c(r, "Link (Mbps)")), clientMac = c(r, "Client MAC"), ipv4 = c(r, "IPv4"), ipv6 = words(c(r, "IPv6 (global)")),
                        gateway = c(r, "Gateway"), dns = words(c(r, "DNS")), connected = c(r, "BSSID").isNotBlank(),
                    ),
                    dhcpServer = c(r, "DHCP server"), leaseSec = int(c(r, "Lease (s)")),
                    ping4 = ping("Ping4"), ping6 = ping("Ping6"),
                    timeline = timeline(c(r, "Timeline")),
                    logCause = c(r, "Lower-layer cause"),
                    logLines = c(r, "Lower-layer log lines").split(" || ").filter { it.isNotBlank() },
                )
            }.sortedBy { it.index }
            val dev = c(first, "Device")
            val androidFw = kv["Android / firmware"].orEmpty()
            val sameRun = kv["Run ID"] == c(first, "Run ID")
            val cfg = CdConfig(
                iterations = its.size,
                ipv4Target = its.firstNotNullOfOrNull { it.ping4?.target?.takeIf { t -> t.isNotBlank() } } ?: CdConfig().ipv4Target,
                ipv6Target = its.firstNotNullOfOrNull { it.ping6?.target?.takeIf { t -> t.isNotBlank() } } ?: CdConfig().ipv6Target,
                pingCount = its.firstNotNullOfOrNull { it.ping4?.sent?.takeIf { s -> s > 0 } } ?: CdConfig().pingCount,
                // files of the laptop script and of app versions before 1.8.0 passed with a single reply: keep the rule they were made with
                maxPingLossPct = if (its.any { it.passed && listOfNotNull(it.ping4, it.ping6).any { p -> !p.within(CdConfig().maxPingLossPct) } }) 99 else CdConfig().maxPingLossPct,
            )
            val b0 = its.firstOrNull()?.link ?: WifiBrief()
            CdRun(
                runId = c(first, "Run ID"), deviceId = c(first, "Device ID"), deviceName = dev, deviceModel = c(first, "Model"),
                android = if (sameRun) androidFw.substringBefore(" /").trim() else "",
                firmware = if (sameRun) androidFw.substringAfter(" /", "").trim() else "",
                tester = if (sameRun) kv["Tester"].orEmpty() else "", source = c(first, "Source").ifBlank { kv["Source"].orEmpty() },
                config = cfg,
                baseline = if (sameRun) WifiBrief(
                    ssid = kv["SSID"].orEmpty().ifBlank { b0.ssid }, band = kv["Band"].orEmpty(), channel = int(kv["Channel"]), bssid = kv["BSSID"].orEmpty(),
                    clientMac = kv["Client MAC"].orEmpty(), rssi = int(kv["Baseline RSSI (dBm)"]), linkMbps = int(kv["Baseline link (Mbps)"]),
                    ipv4 = kv["Baseline IPv4"].orEmpty(), ipv6 = words(kv["Baseline IPv6"]),
                ) else b0,
                iterations = its,
                startedAt = date(kv["Started"].orEmpty()).takeIf { sameRun && it > 0 } ?: its.firstOrNull()?.startedAt ?: 0,
                endedAt = date(kv["Ended"].orEmpty()).takeIf { sameRun && it > 0 } ?: its.lastOrNull()?.startedAt ?: 0,
                stoppedReason = if (sameRun) kv["Stopped"].orEmpty() else "",
                ont = if (sameRun) OntInfo(kv["ONT model"].orEmpty(), kv["ONT firmware"].orEmpty(), kv["ONT serial"].orEmpty()) else OntInfo(),
                logCapture = if (sameRun) kv["Lower-layer logs"].orEmpty() else "",
            )
        }
    }
}
