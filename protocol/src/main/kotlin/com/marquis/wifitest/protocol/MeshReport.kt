package com.marquis.wifitest.protocol

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** PDF report of one Test 6 (mesh live experience) run. */
object MeshReport {
    private const val M = 36.0
    private const val NAVY = 0x0F172A
    private const val MUTED = 0x6B7280
    private const val LINE = 0xE5E7EB
    private const val GREEN = 0x047857
    private const val RED = 0xB91C1C
    private const val AMBER = 0xB45309
    private val NODE_COLORS = intArrayOf(0x111827, 0x2563EB, 0x7C3AED, 0x0D9488, 0xB45309, 0xDB2777)
    /** Zone bands behind the RSSI chart: blue / green / yellow / red. */
    private val ZONE_FILL = mapOf(RssiZone.GOOD to 0xDBEAFE, RssiZone.MODERATE to 0xDCFCE7, RssiZone.POOR to 0xFEF9C3, RssiZone.BAD to 0xFEE2E2)
    private const val TITLE = "Test6_Mesh_Live - mesh topology live experience"

    private class Cur(var y: Double)

    private fun header(p: SimplePdf, sub: String) {
        p.rect(0.0, 0.0, p.pageWidth, 64.0, fill = NAVY)
        p.text(M, 30.0, "Mesh Live Experience Report", 16.0, bold = true, color = 0xFFFFFF)
        p.text(M, 48.0, "$TITLE  |  $sub", 8.5, color = 0xCBD5E1)
    }
    private fun ensure(p: SimplePdf, c: Cur, need: Double, sub: String) { if (c.y + need > p.pageHeight - 40) { p.newPage(); header(p, sub); c.y = 90.0 } }
    private fun section(p: SimplePdf, c: Cur, t: String) {
        c.y += 8; p.text(M, c.y, t, 11.5, bold = true, color = NAVY); p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, 0x94A3B8, 0.8); c.y += 18
    }
    private fun kv(p: SimplePdf, c: Cur, rows: List<Pair<String, String>>) {
        val w = (p.pageWidth - 2 * M) / 2
        rows.chunked(2).forEach { pair ->
            pair.forEachIndexed { i, (k, v) -> val x = M + i * w; p.text(x, c.y, k, 8.0, color = MUTED); p.text(x + 104, c.y, p.fit(v.ifBlank { "-" }, w - 108, 8.5, true), 8.5, bold = true) }
            c.y += 13
        }
    }
    private fun th(p: SimplePdf, c: Cur, cols: List<Pair<String, Double>>) {
        p.rect(M, c.y - 10, p.pageWidth - 2 * M, 15.0, fill = 0xF1F5F9)
        var x = M + 3; cols.forEach { (t, w) -> p.text(x, c.y, p.fit(t, w - 3, 7.6, true), 7.6, bold = true, color = NAVY); x += w }
        c.y += 14
    }
    private fun tr(p: SimplePdf, c: Cur, cols: List<Pair<String, Double>>, v: List<String>, colors: Map<Int, Int> = emptyMap()) {
        var x = M + 3
        cols.forEachIndexed { i, (_, w) -> p.text(x, c.y, p.fit(v.getOrElse(i) { "" }, w - 4, 7.4), 7.4, bold = colors.containsKey(i), color = colors[i] ?: 0x1F2937); x += w }
        p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, LINE, 0.4); c.y += 12.5
    }
    private fun gradeColor(g: String) = when (g) { "GOOD" -> GREEN; "OK" -> AMBER; "BAD" -> RED; else -> MUTED }
    private fun f1(v: Double?) = if (v == null) "-" else String.format(Locale.US, "%.1f", v)
    private fun ping(k: PingKpi) = "${f1(k.avgMs)} ms avg · jitter ${f1(k.jitterMs)} ms · loss ${f1(k.lossPct)}%"

    fun build(r: MeshRun): ByteArray {
        val p = SimplePdf()
        val s = r.summary
        val sub = "${r.config.topology} · ${r.deviceName} · ${Ux.date(r.startedAt)}"
        p.newPage(); header(p, sub)
        val c = Cur(86.0)

        val vc = when (s.verdict) { "PASS" -> GREEN; "FAIL" -> RED; else -> AMBER }
        val bg = when (s.verdict) { "PASS" -> 0xDCFCE7; "FAIL" -> 0xFEE2E2; else -> 0xFEF3C7 }
        val lines = s.reasons.take(5).flatMap { p.wrap("- $it", p.pageWidth - 2 * M - 120, 8.2) }
        val bh = max(40.0, 22.0 + lines.size * 11.0)
        p.rect(M, c.y, p.pageWidth - 2 * M, bh, fill = bg)
        p.text(M + 12, c.y + 26, s.verdict.ifBlank { "-" }, 18.0, bold = true, color = vc)
        var ly = c.y + 15
        if (lines.isEmpty()) p.text(M + 120, c.y + 24, if (s.verdict == "PASS") "No Wi-Fi drop, ping outage, long buffering or bad steer during the run" else "Phone was never connected", 8.5, color = NAVY)
        lines.forEach { p.text(M + 120, ly, it, 8.2, color = NAVY); ly += 11 }
        c.y += bh + 14

        section(p, c, "Setup")
        val cf = r.config
        kv(p, c, listOf(
            "Topology (as built)" to cf.topology, "Duration" to Ux.dur(r.endedAt - r.startedAt),
            "Phone" to "${r.deviceName} · ${r.deviceModel}", "Android" to r.android,
            "SSID" to r.ssid, "Phone IP" to r.ip,
            "Gateway ping" to "${cf.gatewayTarget.ifBlank { r.gateway }} every ${cf.gatewayProbeMs} ms", "Internet ping" to "${cf.internetTarget} every ${cf.internetProbeMs} ms",
            "Video stream" to if (cf.video) "${cf.videoKbps / 1000.0} Mb/s, ${cf.videoSegmentSec} s segments, ${cf.videoBufferSec} s buffer" else "off",
            "Failure rules" to "ping > ${cf.pingFailSec} s · buffering > ${cf.stallFailMs / 1000.0} s",
            "RSSI zones" to "blue ≥ ${cf.good} · green ≥ ${cf.moderate} · yellow ≥ ${cf.poor} · red below", "Lab PC hub" to cf.hubUrl.ifBlank { "not used" },
            "Started" to Ux.date(r.startedAt), "Stopped" to r.stoppedReason,
        ))

        section(p, c, "Broadband KPIs")
        val v = s.video
        kv(p, c, listOf(
            "Gateway ping" to ping(s.gateway), "Internet ping" to ping(s.internet),
            "VoIP MOS (E-model)" to "${f1(s.internet.mos)} (${MeshKpi.mosLabel(s.internet.mos)})", "Avg RSSI" to (s.avgRssi?.let { "$it dBm" } ?: "-"),
            "Video start-up" to (v.startupMs?.let { "$it ms" } ?: "-"), "Video buffering" to "${v.stalls} stalls · ${v.longStalls} > ${cf.stallFailMs / 1000.0} s · max ${f1(v.maxStallMs / 1000.0)} s",
            "Video fetch rate" to "${f1(v.avgFetchMbps)} Mb/s", "Throughput bursts" to if (s.burstMbps.isEmpty()) "-" else s.burstMbps.joinToString(" / ") { "%.0f".format(it) } + " Mb/s",
            "Band steers" to "${s.bandSteers}", "AP steers" to "${s.apSteers}",
            "Wi-Fi disconnects" to "${s.disconnects}", "Ping failures (> ${cf.pingFailSec} s)" to "${s.pingFailures}",
        ))
        val tot = s.zoneShare.sumOf { it.second }.coerceAtLeast(1)
        if (s.zoneShare.isNotEmpty()) kv(p, c, listOf("Time per RSSI zone" to s.zoneShare.joinToString(" · ") { "${it.first} ${it.second * 100 / tot}%" },
            "Time per AP / band" to s.nodeShare.joinToString(" · ") { "${it.first} ${it.second * 100 / tot}%" }))

        ensure(p, c, 230.0, sub)
        section(p, c, "Timeline - RSSI over the zone bands, node, failures")
        chart(p, c, r)

        if (s.observations.isNotEmpty()) {
            ensure(p, c, 30.0 + s.observations.size * 12, sub)
            section(p, c, "Observations")
            s.observations.forEach { o -> ensure(p, c, 12.0, sub); c.y = p.paragraph(M, c.y, "- $o", p.pageWidth - 2 * M, 8.3) + 3 }
        }

        ensure(p, c, 60.0, sub)
        section(p, c, "Events")
        val cols = listOf("Time" to 50.0, "Event" to 92.0, "From → To" to 118.0, "RSSI" to 50.0, "Duration" to 48.0, "Interrupt." to 46.0, "Grade" to 34.0, "Log folder" to 85.0)
        val shown = r.events.filter { it.type != MeshEventType.MARK || it.note.isNotBlank() }
        if (shown.isEmpty()) { p.text(M, c.y, "No events recorded.", 8.5, color = MUTED); c.y += 14 } else {
            th(p, c, cols)
            shown.forEach { e ->
                ensure(p, c, 14.0, sub); if (c.y < 100) th(p, c, cols)
                val ft = listOf(e.fromNode, Ux.shortBand(e.fromBand)).filter { it.isNotBlank() }.joinToString(" ") +
                    (if (e.toNode.isNotBlank()) " → " + listOf(e.toNode, Ux.shortBand(e.toBand)).filter { it.isNotBlank() }.joinToString(" ") else "")
                tr(p, c, cols, listOf(Ux.time(e.t).dropLast(4), e.type.label, ft.ifBlank { e.note },
                    when { e.fromRssi != 0 && e.toRssi != 0 -> "${e.fromRssi}→${e.toRssi}"; e.fromRssi != 0 -> "${e.fromRssi}"; else -> "" },
                    e.durationMs?.let { "%.1f s".format(it / 1000.0) } ?: "", e.interruptMs?.let { "$it ms" } ?: "", e.grade, e.logFolder),
                    mapOf(6 to gradeColor(e.grade)))
            }
        }
        ensure(p, c, 60.0, sub)
        section(p, c, "Captured files")
        listOf(
            "Samples CSV (RSSI, zone, node, link rate, traffic, gateway / internet RTT, video buffer every ${cf.sampleMs} ms), events CSV, run JSON",
            "Per failure event (Wi-Fi drop, ping failure, buffering, band / AP steer): a folder with logcat ${cf.logBeforeSec} s before to ${cf.logAfterSec} s after, " +
                "the samples and probes of that window, and dumpsys wifi when granted. Also sent to the lab PC hub, which adds the ONT / AP logs.",
            if (r.logFile.isNotBlank()) "Full device Wi-Fi log: ${r.logFile}" else "Device Wi-Fi log not captured (grant READ_LOGS once via adb)",
        ).plus(r.notes).forEach { ensure(p, c, 12.0, sub); c.y = p.paragraph(M, c.y, "- $it", p.pageWidth - 2 * M, 8.0) + 2 }

        val n = p.pageCount
        for (i in 0 until n) {
            p.goto(i)
            p.line(M, p.pageHeight - 30, p.pageWidth - M, p.pageHeight - 30, LINE, 0.5)
            p.text(M, p.pageHeight - 18, "ONT WiFi Heatmap - Test6_Mesh_Live (topology, steering, browsing / video / VoIP KPIs)", 7.5, color = MUTED)
            p.textRight(p.pageWidth - M, p.pageHeight - 18, "Page ${i + 1} of $n", 7.5, color = MUTED)
        }
        return p.bytes()
    }

    private fun chart(p: SimplePdf, c: Cur, r: MeshRun) {
        val x0 = M + 30; val x1 = p.pageWidth - M; val top = c.y + 20; val h = 130.0; val bottom = top + h
        val t0 = r.startedAt.takeIf { it > 0 } ?: r.samples.firstOrNull()?.t ?: return
        val t1 = max(r.endedAt, r.samples.lastOrNull()?.t ?: t0).let { if (it <= t0) t0 + 1000 else it }
        val lo = -95.0; val hi = -25.0
        fun X(t: Long) = x0 + (x1 - x0) * (t - t0).toDouble() / (t1 - t0)
        fun Y(v: Int) = bottom - h * (min(hi, max(lo, v.toDouble())) - lo) / (hi - lo)
        val cf = r.config
        // zone bands
        listOf(RssiZone.GOOD to (cf.good to -25), RssiZone.MODERATE to (cf.moderate to cf.good), RssiZone.POOR to (cf.poor to cf.moderate), RssiZone.BAD to (-95 to cf.poor))
            .forEach { (z, b) -> p.rect(x0, Y(b.second), x1 - x0, Y(b.first) - Y(b.second), fill = ZONE_FILL[z]) }
        for (v in listOf(-90, -80, -70, -60, -50, -40, -30)) p.textRight(x0 - 4, Y(v) + 2.5, "$v", 6.8, color = MUTED)
        val namer = ApNamer(r.apNames)
        val nodes = r.samples.filter { it.connected && it.bssid.isNotBlank() }.map { namer.name(it.bssid) }.distinct()
        val color = nodes.mapIndexed { i, n -> n to NODE_COLORS[i % NODE_COLORS.size] }.toMap()
        var lx = x0
        nodes.forEach { n -> p.rect(lx, c.y + 2, 14.0, 3.0, fill = color[n]); p.text(lx + 18, c.y + 6, n, 7.5, color = 0x374151); lx += 24 + p.width(n, 7.5) + 10 }
        p.text(lx, c.y + 6, "bands: blue good, green moderate, yellow poor, red bad | B band steer, A AP steer, X failure", 7.0, color = MUTED)
        r.samples.zipWithNext().forEach { (a, b) -> if (!a.connected) p.rect(X(a.t), top, max(0.5, X(b.t) - X(a.t)), h, fill = 0xE5E7EB) }
        r.samples.zipWithNext().forEach { (a, b) ->
            if (a.connected && b.connected && a.bssid == b.bssid && a.bssid.isNotBlank())
                p.line(X(a.t), Y(a.rssi), X(b.t), Y(b.rssi), color[namer.name(a.bssid)] ?: 0x64748B, if (Ux.bandOf(a.freq).startsWith("2.4")) 0.8 else 1.5)
        }
        // stall + inet-loss strips under the chart
        val sy = bottom + 5
        r.samples.zipWithNext().forEach { (a, b) ->
            if (a.videoStalled) p.rect(X(a.t), sy, max(0.5, X(b.t) - X(a.t)), 4.0, fill = 0xF59E0B)
            if (a.inetRtt == null && a.connected) p.rect(X(a.t), sy + 6, max(0.5, X(b.t) - X(a.t)), 4.0, fill = 0xEF4444)
        }
        r.events.forEach { e ->
            val x = X(e.t)
            val mark = when (e.type) { MeshEventType.BAND_STEER -> "B"; MeshEventType.AP_STEER -> "A"; else -> if (e.type.failure) "X" else null } ?: return@forEach
            val col = if (mark == "X") RED else gradeColor(e.grade).takeIf { e.grade.isNotBlank() } ?: NAVY
            p.line(x, top, x, bottom, col, 0.6)
            p.rect(x - 4.5, top - 10.5, 9.0, 9.0, fill = col)
            p.text(x - 2.6, top - 3.2, mark, 6.6, bold = true, color = 0xFFFFFF)
        }
        p.rect(x0, top, x1 - x0, h, stroke = 0xCBD5E1, lineWidth = 0.5)
        val span = t1 - t0
        val step = listOf(10_000L, 30_000L, 60_000L, 300_000L, 600_000L, 1_800_000L, 3_600_000L).firstOrNull { span / it <= 8 } ?: 7_200_000L
        var t = 0L
        while (t <= span) { val x = X(t0 + t); p.text(x - 8, sy + 22, Ux.dur(t), 6.8, color = MUTED); t += step }
        p.text(x0 - 30, top - 4, "dBm", 6.8, color = MUTED)
        p.text(x0 - 32, sy + 4, "buffer", 6.0, color = MUTED); p.text(x0 - 32, sy + 10, "no inet", 6.0, color = MUTED)
        c.y = sy + 34
    }
}
