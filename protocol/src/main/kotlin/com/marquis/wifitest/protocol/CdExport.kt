package com.marquis.wifitest.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** CSV + Google-Sheet payloads for Test Case 3 (used by both apps). */
object CdExport {

    private val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    fun fmt(t: Long): String = if (t > 0) synchronized(ts) { ts.format(Date(t)) } else ""

    private fun cell(v: Any?): String {
        val t = v?.toString() ?: ""
        return if (t.any { it == ',' || it == '"' || it == '\n' }) "\"" + t.replace("\"", "\"\"") + "\"" else t
    }

    val ITERATION_HEADERS = listOf(
        "Device", "Device ID", "Model", "Run ID", "Source", "Iteration", "Started", "Result", "Fail stage", "Reason", "Warnings",
        "OFF confirm (ms)", "OFF held (s)", "Radio ON (ms)", "Auto-connect (ms)", "IPv4 (ms from ON)", "IPv4 (ms after assoc)",
        "IPv6 (ms from ON)", "IPv6 (ms after assoc)", "Validated (ms)", "SSID", "BSSID", "Band", "Channel", "RSSI", "Link (Mbps)",
        "Client MAC", "IPv4", "IPv6 (global)", "Gateway", "DNS", "DHCP server", "Lease (s)",
        "Ping4 target", "Ping4 sent", "Ping4 recv", "Ping4 loss %", "Ping4 min", "Ping4 avg", "Ping4 max", "Ping4 first reply (ms)", "Ping4 total (ms)", "Ping4 reason",
        "Ping6 target", "Ping6 sent", "Ping6 recv", "Ping6 loss %", "Ping6 min", "Ping6 avg", "Ping6 max", "Ping6 first reply (ms)", "Ping6 total (ms)", "Ping6 reason",
        "Timeline", "Lower-layer cause", "Lower-layer log lines",
        "Root cause code", "Root cause", "Root-cause category", "Root-cause owner", "Root-cause confidence", "Root-cause evidence", "Recommended fix",
        "Assoc BSSID",
    )

    fun timeline(it: CdIteration): String = it.timeline.joinToString(" | ") { e -> "+${"%.2f".format(Locale.US, e.tMs / 1000.0)}s ${e.event}" }

    private fun iterationRow(run: CdRun, it: CdIteration): List<Any?> {
        val l = it.link
        fun p(s: PingStats?) = listOf(s?.target, s?.sent, s?.received, s?.lossPct, s?.minMs, s?.avgMs, s?.maxMs, s?.firstReplyMs, s?.totalMs, s?.reason)
        return listOf(
            run.deviceName, run.deviceId, run.deviceModel, run.runId, run.source, it.index, fmt(it.startedAt),
            if (it.passed) "PASS" else "FAIL", if (it.passed) "" else it.failStage.label, it.reason, it.warnings.joinToString("; "),
            it.offConfirmMs, "%.1f".format(Locale.US, it.offHeldMs / 1000.0), it.radioOnMs, it.connectMs, it.ipv4Ms, it.ipv4AfterAssocMs,
            it.ipv6Ms, it.ipv6AfterAssocMs, it.validatedMs, l.ssid, l.bssid, l.band, l.channel.takeIf { c -> c > 0 }, l.rssi.takeIf { r -> r != 0 },
            l.linkMbps.takeIf { s -> s > 0 }, l.clientMac, l.ipv4, CdDiagnosis.globalIpv6(l.ipv6).joinToString(" "), l.gateway,
            l.dns.joinToString(" "), it.dhcpServer, it.leaseSec.takeIf { s -> s > 0 },
        ) + p(it.ping4) + p(it.ping6) + listOf(timeline(it), it.logCause, it.logLines.joinToString(" || ")) + rc(run, it)
    }

    private fun rc(run: CdRun, it: CdIteration): List<Any?> {
        val r = it.rootCause ?: RootCauseAnalyzer.classify(run, it)
        val ev = RootCauseAnalyzer.evidence(run, it)
        return listOf(r?.code, r?.title, r?.category, r?.owner, r?.confidence, r?.evidence?.joinToString(" || "), r?.fix, ev.assocBssid)
    }

    /** One CSV for one run: summary block + one row per iteration. */
    fun runCsv(run: CdRun): String {
        val s = run.summary()
        val b = run.baseline
        val sb = StringBuilder()
        fun kv(k: String, v: Any?) { sb.append(cell(k)).append(',').append(cell(v)).append('\n') }
        sb.append("Wi-Fi Connect-Disconnect Test (Test Case 3)\n")
        kv("Run ID", run.runId); kv("Device", "${run.deviceName} (${run.deviceModel})"); kv("Android / firmware", "${run.android} / ${run.firmware}")
        kv("Tester", run.tester); kv("Source", run.source); kv("Config", run.config.describe())
        kv("Android device", "${run.deviceModel} · Android ${run.android} · ${run.firmware}")
        kv("ONT model", run.ont.model); kv("ONT firmware", run.ont.firmware); kv("ONT serial", run.ont.serial)
        val e = run.iterations.events(run.config.maxPingLossPct)
        kv("Iterations performed", e.iterations)
        kv("Wi-Fi auto-connect pass/fail", e.connect.text())
        kv("IPv4 address pass/fail", e.ipv4.text())
        kv("IPv4 ping pass/fail", e.ping4.text())
        kv("IPv6 address pass/fail", e.ipv6.text())
        kv("IPv6 ping pass/fail", e.ping6.text())
        kv("Lower-layer logs", run.logCapture)
        kv("SSID", b.ssid); kv("Band", b.band); kv("Channel", b.channel); kv("BSSID", b.bssid); kv("Client MAC", b.clientMac)
        kv("Baseline RSSI (dBm)", b.rssi); kv("Baseline link (Mbps)", b.linkMbps); kv("Baseline IPv4", b.ipv4); kv("Baseline IPv6", b.ipv6.joinToString(" "))
        kv("Started", fmt(run.startedAt)); kv("Ended", fmt(run.endedAt)); kv("Stopped", run.stoppedReason)
        kv("Iterations", "${s.done} done · ${s.passed} pass · ${s.failed} fail · ${s.successPct}%")
        kv("Auto-connect avg/min/max (ms)", "${s.avgConnectMs ?: "-"} / ${s.minConnectMs ?: "-"} / ${s.maxConnectMs ?: "-"}")
        kv("IPv4 avg (ms)", s.avgIpv4Ms); kv("IPv6 avg (ms)", s.avgIpv6Ms)
        kv("Ping4 avg RTT (ms) / loss %", "${s.avgPing4Ms ?: "-"} / ${s.ping4LossPct ?: "-"}")
        kv("Ping6 avg RTT (ms) / loss %", "${s.avgPing6Ms ?: "-"} / ${s.ping6LossPct ?: "-"}")
        kv("Most common failure", s.topReason)
        RootCauseAnalyzer.findings(run).forEach { f ->
            kv("Root cause ${f.code}", "${f.title} – ${f.count}/${f.of} (${f.pattern}, ${f.owner}, ${f.confidence} confidence) – ${f.fix}")
        }
        sb.append('\n')
        sb.append(ITERATION_HEADERS.joinToString(",") { cell(it) }).append('\n')
        run.iterations.forEach { sb.append(iterationRow(run, it).joinToString(",") { v -> cell(v) }).append('\n') }
        return sb.toString()
    }

    /** Flat CSV of many runs (Master app export). */
    fun runsCsv(runs: List<CdRun>): String {
        val sb = StringBuilder()
        sb.append(ITERATION_HEADERS.joinToString(",") { cell(it) }).append('\n')
        runs.forEach { r -> r.iterations.forEach { sb.append(iterationRow(r, it).joinToString(",") { v -> cell(v) }).append('\n') } }
        return sb.toString()
    }

    /** Payload for apps-script/Code.gs action "sync_cd". */
    fun sheetPayload(run: CdRun, apiKey: String, pdf: ByteArray? = null, logText: String? = null): JsonObject {
        val s = run.summary()
        val e = run.iterations.events(run.config.maxPingLossPct)
        val b = run.baseline
        return buildJsonObject {
            put("action", "sync_cd")
            put("apiKey", apiKey)
            put("run", buildJsonObject {
                put("runId", run.runId); put("deviceId", run.deviceId); put("deviceName", run.deviceName)
                put("deviceModel", run.deviceModel); put("android", run.android); put("firmware", run.firmware)
                put("tester", run.tester); put("source", run.source)
                put("ssid", b.ssid); put("band", b.band); put("channel", b.channel); put("bssid", b.bssid); put("clientMac", b.clientMac)
                put("baselineRssi", b.rssi); put("start", fmt(run.startedAt)); put("end", fmt(run.endedAt))
                put("planned", run.config.iterations); put("done", s.done); put("passed", s.passed); put("failed", s.failed)
                put("successPct", s.successPct)
                put("avgConnectMs", s.avgConnectMs); put("minConnectMs", s.minConnectMs); put("maxConnectMs", s.maxConnectMs)
                put("avgIpv4Ms", s.avgIpv4Ms); put("avgIpv6Ms", s.avgIpv6Ms)
                put("avgPing4Ms", s.avgPing4Ms); put("avgPing6Ms", s.avgPing6Ms)
                put("ping4LossPct", s.ping4LossPct); put("ping6LossPct", s.ping6LossPct)
                put("topReason", s.topReason); put("config", run.config.describe()); put("stoppedReason", run.stoppedReason)
                put("ontModel", run.ont.model); put("ontFirmware", run.ont.firmware); put("ontSerial", run.ont.serial)
                put("connectRatio", e.connect.text()); put("ipv4Ratio", e.ipv4.text()); put("ping4Ratio", e.ping4.text())
                put("ipv6Ratio", e.ipv6.text()); put("ping6Ratio", e.ping6.text()); put("logCapture", run.logCapture)
                put("rootCauses", RootCauseAnalyzer.findings(run).filter { !it.code.startsWith("OBS") }
                    .joinToString("; ") { "${it.code} ${it.title} ×${it.count} (${it.pattern})" })
            })
            pdf?.let { put("pdfBase64", java.util.Base64.getEncoder().encodeToString(it)) }
            logText?.takeIf { it.isNotBlank() }?.let { put("logText", it.takeLast(3_000_000)) }
            put("headers", buildJsonArray { ITERATION_HEADERS.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("rows", buildJsonArray {
                run.iterations.forEach { itn ->
                    add(buildJsonArray {
                        iterationRow(run, itn).forEach { v ->
                            add(
                                when (v) {
                                    null -> kotlinx.serialization.json.JsonNull
                                    is Number -> kotlinx.serialization.json.JsonPrimitive(v)
                                    else -> kotlinx.serialization.json.JsonPrimitive(v.toString())
                                }
                            )
                        }
                    })
                }
            })
            put("rawJson", Proto.encodeRun(run))
        }
    }
}
