package com.marquis.wifitest.protocol

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** PDF report of one Test 5 (user experience under steering) run. */
object UxReport {
    private const val M = 36.0
    private const val NAVY = 0x0F172A
    private const val MUTED = 0x6B7280
    private const val LINE = 0xE5E7EB
    private const val GRID = 0xEEF2F7
    private const val GREEN = 0x047857
    private const val RED = 0xB91C1C
    private const val AMBER = 0xB45309
    /** Fixed node order → color (first node seen gets slot 1 …). */
    private val NODE_COLORS = intArrayOf(0x2563EB, 0xF59E0B, 0x10B981, 0x8B5CF6, 0xEC4899, 0x06B6D4)
    private const val TITLE = "Test5_User_Exp - steering under a live call"

    private class Cur(var y: Double)

    private fun header(p: SimplePdf, sub: String) {
        p.rect(0.0, 0.0, p.pageWidth, 64.0, fill = NAVY)
        p.text(M, 30.0, "Wi-Fi Steering - User Experience Report", 16.0, bold = true, color = 0xFFFFFF)
        p.text(M, 48.0, "$TITLE  |  $sub", 8.5, color = 0xCBD5E1)
    }
    private fun ensure(p: SimplePdf, c: Cur, need: Double, sub: String) { if (c.y + need > p.pageHeight - 40) { p.newPage(); header(p, sub); c.y = 90.0 } }
    private fun section(p: SimplePdf, c: Cur, t: String) {
        c.y += 8; p.text(M, c.y, t, 11.5, bold = true, color = NAVY); p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, 0x94A3B8, 0.8); c.y += 18
    }
    private fun kv(p: SimplePdf, c: Cur, rows: List<Pair<String, String>>) {
        val w = (p.pageWidth - 2 * M) / 2
        rows.chunked(2).forEach { pair ->
            pair.forEachIndexed { i, (k, v) -> val x = M + i * w; p.text(x, c.y, k, 8.0, color = MUTED); p.text(x + 96, c.y, p.fit(v.ifBlank { "-" }, w - 100, 8.5, true), 8.5, bold = true) }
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

    fun build(r: UxRun): ByteArray {
        val p = SimplePdf()
        val s = r.summary
        val sub = "${r.case.id} · ${r.deviceName} · ${Ux.date(r.startedAt)}"
        p.newPage(); header(p, sub)
        val c = Cur(86.0)

        // verdict banner
        val vc = when (s.verdict) { "PASS" -> GREEN; "FAIL" -> RED; else -> AMBER }
        val bg = when (s.verdict) { "PASS" -> 0xDCFCE7; "FAIL" -> 0xFEE2E2; else -> 0xFEF3C7 }
        val lines = s.reasons.take(4).flatMap { p.wrap("- $it", p.pageWidth - 2 * M - 120, 8.2) }
        val bh = max(40.0, 22.0 + lines.size * 11.0)
        p.rect(M, c.y, p.pageWidth - 2 * M, bh, fill = bg)
        p.text(M + 12, c.y + 26, s.verdict.ifBlank { "-" }, 18.0, bold = true, color = vc)
        var ly = c.y + 15
        if (lines.isEmpty()) p.text(M + 120, c.y + 24, when (s.verdict) {
            "PASS" -> "Expected ${r.case.steering.label.lowercase()} happened during the call with no noticeable interruption"
            else -> "No call detected – result cannot be judged"
        }, 8.5, color = NAVY)
        lines.forEach { p.text(M + 120, ly, it, 8.2, color = NAVY); ly += 11 }
        c.y += bh + 14

        section(p, c, "Test case and setup")
        kv(p, c, listOf(
            "Case" to "${r.case.id} – ${r.case.steering.label}", "Topology" to r.case.topology,
            "Call app" to r.config.callApp, "Planned platform" to r.case.platform + if (r.case.platform != "Android") " (run as Android variant)" else "",
            "Phone" to "${r.deviceName} · ${r.deviceModel}", "Android" to r.android,
            "SSID" to r.ssid, "Phone MAC" to r.clientMac,
            "Gateway probe" to "${r.config.probeTarget.ifBlank { r.gateway }} every ${r.config.probeIntervalMs} ms", "Duration" to Ux.dur(r.endedAt - r.startedAt),
            "Started" to Ux.date(r.startedAt), "Stopped" to r.stoppedReason,
            "Thresholds" to "good ≤ ${r.config.goodInterruptMs} ms · fail > ${r.config.maxInterruptMs} ms", "Tester" to r.tester,
        ))

        section(p, c, "KPIs")
        kv(p, c, listOf(
            "Band steers" to "${s.bandSteers}", "AP steers" to "${s.apSteers}",
            "Expected steers" to "${s.expectedSteers} (${r.case.steering.label})", "Other BSSID changes" to "${s.otherRoams}",
            "Avg interruption" to Ux.ms(s.avgInterruptMs), "Max interruption" to Ux.ms(s.maxInterruptMs),
            "Wi-Fi drops (no steer)" to "${s.drops}", "Ping-pong steers" to "${s.pingPongs}",
            "Call time detected" to Ux.dur(s.callSeconds * 1000), "Possible call drops" to "${s.possibleCallDrops}",
            "Probe loss" to "${f1(s.probeLossPct)} %", "Avg gateway RTT" to "${f1(s.avgRttMs)} ms",
            "Avg RSSI" to (s.avgRssi?.let { "$it dBm" } ?: "-"), "Log lines captured" to "${r.logLines}",
        ))

        // ---------------------------------------------------------------- timeline chart
        ensure(p, c, 250.0, sub)
        section(p, c, "Timeline – RSSI per AP / band, steering events, call, data interruptions")
        chart(p, c, r)

        if (s.observations.isNotEmpty()) {
            ensure(p, c, 30.0 + s.observations.size * 12, sub)
            section(p, c, "Observations")
            s.observations.forEach { o -> ensure(p, c, 12.0, sub); c.y = p.paragraph(M, c.y, "- $o", p.pageWidth - 2 * M, 8.3) + 3 }
        }

        // ---------------------------------------------------------------- events
        ensure(p, c, 60.0, sub)
        section(p, c, "Steering and connection events")
        val cols = listOf("Time" to 52.0, "Event" to 60.0, "From → To" to 128.0, "RSSI" to 50.0, "Handover" to 44.0, "Interrupt." to 46.0,
            "Lost" to 24.0, "Call" to 24.0, "Grade" to 34.0, "Mechanism" to 61.0)
        val shown = r.events.filter { it.type != UxEventType.MARK || it.note.isNotBlank() }
        if (shown.isEmpty()) { p.text(M, c.y, "No events recorded.", 8.5, color = MUTED); c.y += 14 } else {
            th(p, c, cols)
            shown.forEach { e ->
                ensure(p, c, 14.0, sub); if (c.y < 100) th(p, c, cols)
                val ft = if (e.isSteer || e.type == UxEventType.RECONNECT || e.type == UxEventType.CHANNEL_CHANGE) "${e.fromLabel} → ${e.toLabel}" else (e.fromLabel.ifBlank { e.note })
                tr(p, c, cols, listOf(Ux.time(e.t).dropLast(4), e.type.label + if (e.pingPong) " (pp)" else "", ft,
                    when { e.fromRssi != 0 && e.toRssi != 0 -> "${e.fromRssi}→${e.toRssi}"; e.fromRssi != 0 -> "${e.fromRssi}"; else -> "" }, e.handoverMs?.let { "$it ms" } ?: "",
                    if (e.isSteer || e.type == UxEventType.RECONNECT || e.type == UxEventType.DISCONNECT) (e.interruptMs?.let { "$it ms" } ?: if (e.lostProbes > 0) "no recov." else "-") else "",
                    if (e.lostProbes > 0) "${e.lostProbes}" else "", if (e.duringCall) "yes" else "", e.grade, e.mechanism.substringBefore(" –").substringBefore(" (")),
                    mapOf(8 to gradeColor(e.grade)))
            }
            // mechanisms in full (they get cut in the table)
            val mech = shown.filter { it.isSteer && it.mechanism.isNotBlank() }
            if (mech.isNotEmpty()) {
                ensure(p, c, 30.0, sub); c.y += 4
                p.text(M, c.y, "Steering mechanism per event", 9.0, bold = true, color = NAVY); c.y += 12
                mech.forEach { e -> ensure(p, c, 12.0, sub); c.y = p.paragraph(M, c.y, "${Ux.time(e.t).dropLast(4)}  ${e.type.label}: ${e.mechanism}" +
                    (if (e.viaDisconnect) " · hard handover" else "") + (e.mediaStallMs?.let { " · call media stall $it ms" } ?: ""), p.pageWidth - 2 * M, 7.8) + 2 }
            }
        }

        // ---------------------------------------------------------------- AP map + evidence + files
        val namer = ApNamer(r.apNames)
        val seen = r.samples.filter { it.connected && it.bssid.isNotBlank() }.groupBy { it.bssid.lowercase() }
        if (seen.isNotEmpty()) {
            ensure(p, c, 40.0 + seen.size * 12, sub)
            section(p, c, "APs / BSSIDs used")
            val ac = listOf("AP" to 70.0, "BSSID" to 110.0, "Band" to 50.0, "Channel" to 50.0, "Time" to 60.0, "RSSI min / avg / max" to 183.0)
            th(p, c, ac)
            seen.entries.sortedBy { namer.name(it.key) }.forEach { (b, ss) ->
                val t = ss.size.toLong() * r.config.sampleMs
                tr(p, c, ac, listOf(namer.name(b), b, Ux.bandOf(ss.first().freq), "${ss.first().channel}", Ux.dur(t),
                    "${ss.minOf { it.rssi }} / ${ss.map { it.rssi }.average().toInt()} / ${ss.maxOf { it.rssi }} dBm"))
            }
        }
        val ev = r.events.filter { it.evidence.isNotEmpty() }
        if (ev.isNotEmpty()) {
            ensure(p, c, 50.0, sub)
            section(p, c, "Lower-layer evidence (logcat around each steer)")
            ev.take(8).forEach { e ->
                ensure(p, c, 24.0, sub)
                p.text(M, c.y, "${Ux.time(e.t)} ${e.type.label} ${e.fromLabel} → ${e.toLabel}", 8.0, bold = true, color = NAVY); c.y += 11
                e.evidence.take(6).forEach { l -> ensure(p, c, 10.0, sub); p.text(M + 8, c.y, p.fit(l, p.pageWidth - 2 * M - 8, 6.6), 6.6, color = 0x374151); c.y += 9 }
                c.y += 3
            }
        }
        ensure(p, c, 70.0, sub)
        section(p, c, "Captured files")
        val files = listOfNotNull(
            "Events CSV, samples CSV (RSSI / band / probe RTT / traffic every ${r.config.sampleMs} ms), JSON",
            if (r.logFile.isNotBlank()) "Device Wi-Fi log (logcat: wpa_supplicant, Wi-Fi framework, roam/BTM): ${r.logFile} (${r.logLines} lines)" else "Device Wi-Fi log: not captured (grant READ_LOGS once via adb)",
            if (r.dumpsysFiles.isNotEmpty()) "dumpsys wifi snapshots: ${r.dumpsysFiles.joinToString(", ")}" else null,
            if (r.pcapName.isNotBlank()) "Packet capture (Wireshark .pcap via PCAPdroid): ${r.pcapName}" else null,
        ) + r.notes
        files.forEach { ensure(p, c, 12.0, sub); c.y = p.paragraph(M, c.y, "- $it", p.pageWidth - 2 * M, 8.0) + 2 }

        footers(p)
        return p.bytes()
    }

    private fun chart(p: SimplePdf, c: Cur, r: UxRun) {
        val x0 = M + 30; val x1 = p.pageWidth - M; val top = c.y + 24; val h = 140.0; val bottom = top + h
        val t0 = r.startedAt.takeIf { it > 0 } ?: r.samples.firstOrNull()?.t ?: return
        val t1 = max(r.endedAt, r.samples.lastOrNull()?.t ?: t0) .let { if (it <= t0) t0 + 1000 else it }
        val lo = -95.0; val hi = -25.0
        fun X(t: Long) = x0 + (x1 - x0) * (t - t0).toDouble() / (t1 - t0)
        fun Y(rssi: Int) = bottom - h * (min(hi, max(lo, rssi.toDouble())) - lo) / (hi - lo)
        val namer = ApNamer(r.apNames)
        val nodes = r.samples.filter { it.connected && it.bssid.isNotBlank() }.map { namer.name(it.bssid) }.distinct()
        val color = nodes.mapIndexed { i, n -> n to NODE_COLORS[i % NODE_COLORS.size] }.toMap()
        // legend
        var lx = x0
        nodes.forEach { n -> p.rect(lx, c.y + 2, 14.0, 3.0, fill = color[n]); p.text(lx + 18, c.y + 6, n, 7.5, color = 0x374151); lx += 24 + p.width(n, 7.5) + 10 }
        p.text(lx, c.y + 6, "solid 5/6 GHz, dotted 2.4 GHz | B band steer, A AP steer, R other roam | red ticks = lost probes | green = call", 7.0, color = MUTED)
        // grid
        for (v in listOf(-90, -80, -70, -60, -50, -40, -30)) {
            p.line(x0, Y(v), x1, Y(v), GRID, 0.5); p.textRight(x0 - 4, Y(v) + 2.5, "$v", 6.8, color = MUTED)
        }
        p.line(x0, Y(-70), x1, Y(-70), 0xFCA5A5, 0.4)
        // call bar
        val cy = bottom + 6
        r.samples.zipWithNext().forEach { (a, b) -> if (a.call) p.rect(X(a.t), cy, max(0.5, X(b.t) - X(a.t)), 4.0, fill = 0x86EFAC) }
        // lost probe ticks
        r.probes.filter { it.rttMs == null }.forEach { pr -> val x = X(pr.t); p.line(x, cy + 6, x, cy + 12, 0xEF4444, 0.6) }
        // RSSI segments
        r.samples.zipWithNext().forEach { (a, b) ->
            if (!a.connected || !b.connected || a.bssid != b.bssid || a.bssid.isBlank()) return@forEach
            val col = color[namer.name(a.bssid)] ?: 0x64748B
            if (Ux.bandOf(a.freq).startsWith("2.4")) {
                // dotted: short dashes
                val xa = X(a.t); val xb = X(b.t); val ya = Y(a.rssi); val yb = Y(b.rssi)
                val n = max(1, ((xb - xa) / 3).toInt())
                for (i in 0 until n step 2) { val f0 = i.toDouble() / n; val f1 = min(1.0, (i + 1.0) / n); p.line(xa + (xb - xa) * f0, ya + (yb - ya) * f0, xa + (xb - xa) * f1, ya + (yb - ya) * f1, col, 1.4) }
            } else p.line(X(a.t), Y(a.rssi), X(b.t), Y(b.rssi), col, 1.4)
        }
        // disconnected stretches
        r.samples.zipWithNext().forEach { (a, b) -> if (!a.connected) p.rect(X(a.t), top, max(0.5, X(b.t) - X(a.t)), h, fill = 0xFEE2E2) }
        // events
        r.events.forEach { e ->
            val x = X(e.t)
            when (e.type) {
                UxEventType.BAND_STEER, UxEventType.AP_STEER, UxEventType.BSSID_CHANGE -> {
                    val col = gradeColor(e.grade).takeIf { e.grade != "" } ?: NAVY
                    p.line(x, top, x, bottom, col, 0.6)
                    p.rect(x - 4.5, top - 10.5, 9.0, 9.0, fill = col)
                    p.text(x - 2.6, top - 3.2, when (e.type) { UxEventType.BAND_STEER -> "B"; UxEventType.AP_STEER -> "A"; else -> "R" }, 6.6, bold = true, color = 0xFFFFFF)
                    e.interruptMs?.let { p.text(x + 2, top + 8, "${it}ms", 6.2, color = col) }
                }
                UxEventType.DISCONNECT, UxEventType.RECONNECT -> p.line(x, top, x, bottom, RED, 0.8)
                UxEventType.MARK -> { p.line(x, bottom - 10, x, bottom, 0x334155, 0.8); p.text(x + 2, bottom - 3, p.fit(e.note.ifBlank { "mark" }, 60.0, 6.0), 6.0, color = 0x334155) }
                else -> {}
            }
        }
        p.rect(x0, top, x1 - x0, h, stroke = 0xCBD5E1, lineWidth = 0.5)
        // time axis
        val span = t1 - t0
        val step = listOf(5_000L, 10_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L, 1_800_000L).firstOrNull { span / it <= 8 } ?: 3_600_000L
        var t = 0L
        while (t <= span) { val x = X(t0 + t); p.line(x, bottom, x, bottom + 3, MUTED, 0.5); p.text(x - 8, bottom + 24, Ux.dur(t), 6.8, color = MUTED); t += step }
        p.text(x0 - 30, top - 4, "dBm", 6.8, color = MUTED)
        p.text(x0 - 30, cy + 4, "call", 6.4, color = MUTED); p.text(x0 - 30, cy + 12, "loss", 6.4, color = MUTED)
        c.y = bottom + 36
    }

    private fun footers(p: SimplePdf) {
        val n = p.pageCount
        for (i in 0 until n) {
            p.goto(i)
            p.line(M, p.pageHeight - 30, p.pageWidth - M, p.pageHeight - 30, LINE, 0.5)
            p.text(M, p.pageHeight - 18, "ONT WiFi Heatmap - Test5_User_Exp (band / AP steering under live calls)", 7.5, color = MUTED)
            p.textRight(p.pageWidth - M, p.pageHeight - 18, "Page ${i + 1} of $n", 7.5, color = MUTED)
        }
    }
}
