package com.marquis.wifitest.protocol

import java.util.Locale

/**
 * Test Case 3 PDF report: per device run → summary page (device, ONT, configuration, event pass/fail ratios,
 * timing statistics, failure causes) followed by the iteration table. Used by the tester and the Master app.
 */
object CdReport {
    private const val M = 36.0
    private const val NAVY = 0x0F172A
    private const val MUTED = 0x6B7280
    private const val LINE = 0xE5E7EB
    private const val GREEN = 0x047857
    private const val RED = 0xB91C1C
    private const val AMBER = 0xB45309

    private fun fmt(t: Long): String = if (t > 0) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date(t)) else ""
    private fun ms(v: Long?) = if (v == null) "-" else String.format(Locale.US, "%.2f s", v / 1000.0)
    private fun d1(v: Double?) = if (v == null) "-" else String.format(Locale.US, "%.1f", v)

    fun pdf(runs: List<CdRun>, title: String = "Wi-Fi Connect-Disconnect Test Report", generatedBy: String = ""): ByteArray {
        val p = SimplePdf()
        if (runs.isEmpty()) {
            p.newPage(); header(p, title, generatedBy)
            p.text(M, 120.0, "No results.", 12.0)
            return p.bytes()
        }
        if (runs.size > 1) overview(p, runs, title, generatedBy)
        runs.forEach { runPages(p, it, title, generatedBy) }
        footers(p)
        return p.bytes()
    }

    private fun header(p: SimplePdf, title: String, sub: String) {
        p.rect(0.0, 0.0, p.pageWidth, 64.0, fill = NAVY)
        p.text(M, 30.0, title, 16.0, bold = true, color = 0xFFFFFF)
        p.text(M, 48.0, "Test Case 3 - Wi-Fi OFF/ON, auto-connect, IPv4/IPv6 assignment, IPv4/IPv6 ping" +
            if (sub.isNotBlank()) "  |  $sub" else "", 8.5, color = 0xCBD5E1)
    }

    private fun footers(p: SimplePdf) {
        val n = p.pageCount
        for (i in 0 until n) {
            p.goto(i)
            p.line(M, p.pageHeight - 30, p.pageWidth - M, p.pageHeight - 30, LINE, 0.5)
            p.text(M, p.pageHeight - 18, "ONT WiFi Heatmap - Marquis Technologies", 7.5, color = MUTED)
            p.textRight(p.pageWidth - M, p.pageHeight - 18, "Page ${i + 1} of $n", 7.5, color = MUTED)
        }
    }

    private class Cursor(var y: Double)

    private fun ensure(p: SimplePdf, c: Cursor, need: Double, title: String, sub: String) {
        if (c.y + need > p.pageHeight - 40) {
            p.newPage(); header(p, title, sub); c.y = 90.0
        }
    }

    private fun section(p: SimplePdf, c: Cursor, t: String) {
        c.y += 8
        p.text(M, c.y, t, 11.5, bold = true, color = NAVY)
        p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, 0x94A3B8, 0.8)
        c.y += 18
    }

    /** Two-column key/value grid. */
    private fun kv(p: SimplePdf, c: Cursor, rows: List<Pair<String, String>>) {
        val colW = (p.pageWidth - 2 * M) / 2
        rows.chunked(2).forEach { pair ->
            pair.forEachIndexed { i, (k, v) ->
                val x = M + i * colW
                p.text(x, c.y, k, 8.0, color = MUTED)
                p.text(x + 104, c.y, p.fit(v.ifBlank { "-" }, colW - 110, 8.5, true), 8.5, bold = true)
            }
            c.y += 13
        }
    }

    private fun overview(p: SimplePdf, runs: List<CdRun>, title: String, sub: String) {
        p.newPage(); header(p, title, sub)
        val c = Cursor(90.0)
        section(p, c, "Overview - ${runs.size} device run(s)")
        val cols = listOf("Device" to 150.0, "Run" to 120.0, "Iter" to 34.0, "Pass %" to 44.0, "IPv4" to 50.0, "IPv6" to 50.0, "Ping4" to 39.0, "Ping6" to 36.0)
        tableHeader(p, c, cols)
        runs.forEach { r ->
            ensure(p, c, 14.0, title, sub)
            val e = r.iterations.events()
            val s = r.summary()
            val vals = listOf(r.deviceName, r.runId, "${e.iterations}", "${s.successPct}", ratio(e.ipv4), ratio(e.ipv6), ratio(e.ping4), ratio(e.ping6))
            row(p, c, cols, vals, color = if (s.successPct >= 95) GREEN else if (s.successPct >= 80) AMBER else RED, colorCol = 3)
        }
    }

    private fun ratio(r: EventRatio) = "${r.pass}/${r.fail}"

    private fun tableHeader(p: SimplePdf, c: Cursor, cols: List<Pair<String, Double>>) {
        p.rect(M, c.y - 10, p.pageWidth - 2 * M, 15.0, fill = 0xF1F5F9)
        var x = M + 3
        cols.forEach { (t, w) -> p.text(x, c.y, t, 8.0, bold = true, color = NAVY); x += w }
        c.y += 14
    }

    private fun row(p: SimplePdf, c: Cursor, cols: List<Pair<String, Double>>, vals: List<String>, color: Int? = null, colorCol: Int = -1) {
        var x = M + 3
        cols.forEachIndexed { i, (_, w) ->
            p.text(x, c.y, p.fit(vals.getOrElse(i) { "" }, w - 4, 7.8), 7.8, bold = i == colorCol, color = if (i == colorCol && color != null) color else 0x1F2937)
            x += w
        }
        p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, LINE, 0.4)
        c.y += 13
    }

    private fun runPages(p: SimplePdf, r: CdRun, title: String, sub0: String) {
        val sub = "${r.deviceName} - ${r.runId}"
        p.newPage(); header(p, title, sub)
        val c = Cursor(90.0)
        val e = r.iterations.events()
        val s = r.summary()
        val b = r.baseline

        // ---- summary banner
        val ok = s.successPct >= 95
        p.rect(M, c.y - 14, p.pageWidth - 2 * M, 46.0, fill = if (ok) 0xECFDF5 else if (s.successPct >= 80) 0xFFFBEB else 0xFEF2F2)
        p.text(M + 12, c.y + 4, "${e.iterations} iterations performed", 14.0, bold = true, color = NAVY)
        p.text(M + 12, c.y + 22, "Overall PASS ${s.passed} / FAIL ${s.failed}  (${s.successPct}% success)  -  ${r.stoppedReason.ifBlank { "in progress" }}",
            9.5, color = if (ok) GREEN else RED)
        p.textRight(p.pageWidth - M - 12, c.y + 4, "${fmt(r.startedAt)}", 9.0, color = MUTED)
        p.textRight(p.pageWidth - M - 12, c.y + 22, "to ${fmt(r.endedAt).ifBlank { "-" }}", 9.0, color = MUTED)
        c.y += 46

        // ---- event ratios
        section(p, c, "Event pass / fail ratios")
        val cols = listOf("Event" to 170.0, "Pass" to 60.0, "Fail" to 60.0, "Not reached" to 80.0, "Pass ratio" to 70.0, "Pass %" to 83.0)
        tableHeader(p, c, cols)
        listOf(
            "Wi-Fi auto-connect (same SSID)" to e.connect,
            "IPv4 address assignment" to e.ipv4,
            "IPv4 ping (${r.config.ipv4Target})" to e.ping4,
            "IPv6 address assignment (global)" to e.ipv6,
            "IPv6 ping (${r.config.ipv6Target})" to e.ping6,
            "Overall iteration result" to e.overall,
        ).forEach { (name, ev) ->
            val pct = ev.passPct
            row(p, c, cols, listOf(name, "${ev.pass}", "${ev.fail}", "${ev.notReached}", "${ev.pass} : ${ev.fail}", pct?.let { "$it %" } ?: "-"),
                color = when { pct == null -> MUTED; pct >= 95 -> GREEN; pct >= 80 -> AMBER; else -> RED }, colorCol = 5)
        }
        p.text(M, c.y + 2, "Ping event PASS = at least one echo reply received (loss % below). Not reached = iteration failed at an earlier step.", 7.0, color = MUTED)
        c.y += 12

        // ---- device + ONT
        section(p, c, "Android device")
        kv(p, c, listOf(
            "Device name" to r.deviceName, "Model" to r.deviceModel,
            "Android" to r.android, "Firmware / build" to r.firmware,
            "Device ID" to r.deviceId, "Tester / source" to listOf(r.tester, r.source).filter { it.isNotBlank() }.distinct().joinToString(" - "),
            "Client MAC (seen by ONT)" to b.clientMac, "Lower-layer logs" to r.logCapture.ifBlank { "not captured" },
        ))
        section(p, c, "ONT (device under test) and Wi-Fi link")
        kv(p, c, listOf(
            "ONT model" to r.ont.model, "ONT firmware" to r.ont.firmware,
            "ONT serial" to r.ont.serial, "Notes" to r.ont.notes,
            "SSID" to b.ssid, "BSSID" to b.bssid,
            "WLAN technology" to "${b.band}  ch ${b.channel}  (${b.frequencyMhz} MHz)", "Standard" to b.standard,
            "Baseline RSSI" to "${b.rssi} dBm", "Link speed" to "${b.linkMbps} Mbps (Tx ${b.txMbps} / Rx ${b.rxMbps})",
            "Baseline IPv4 / GW" to "${b.ipv4} / ${b.gateway}", "Baseline IPv6" to (CdDiagnosis.globalIpv6(b.ipv6).firstOrNull() ?: "none"),
        ))
        section(p, c, "Test configuration")
        c.y = p.paragraph(M, c.y, r.config.describe(), p.pageWidth - 2 * M, 8.5) + 2

        // ---- timing statistics
        section(p, c, "Timing statistics")
        val its = r.iterations
        fun stat(name: String, v: List<Long>) = listOf(name, ms(v.minOrNull()), ms(v.takeIf { it.isNotEmpty() }?.average()?.toLong()), ms(v.maxOrNull()), "${v.size}")
        val tcols = listOf("Metric" to 190.0, "Min" to 80.0, "Avg" to 80.0, "Max" to 80.0, "Samples" to 93.0)
        tableHeader(p, c, tcols)
        row(p, c, tcols, stat("Auto-connect (Wi-Fi ON -> associated)", its.mapNotNull { it.connectMs }))
        row(p, c, tcols, stat("IPv4 assigned (from Wi-Fi ON)", its.mapNotNull { it.ipv4Ms }))
        row(p, c, tcols, stat("IPv6 assigned (from Wi-Fi ON)", its.mapNotNull { it.ipv6Ms }))
        row(p, c, tcols, stat("Internet validated (from Wi-Fi ON)", its.mapNotNull { it.validatedMs }))
        val p4 = its.mapNotNull { it.ping4 }.flatMap { it.rtts }
        val p6 = its.mapNotNull { it.ping6 }.flatMap { it.rtts }
        row(p, c, tcols, listOf("IPv4 ping RTT (ms)", d1(p4.minOrNull()), d1(p4.takeIf { it.isNotEmpty() }?.average()), d1(p4.maxOrNull()), "${p4.size} replies, loss ${s.ping4LossPct ?: "-"}%"))
        row(p, c, tcols, listOf("IPv6 ping RTT (ms)", d1(p6.minOrNull()), d1(p6.takeIf { it.isNotEmpty() }?.average()), d1(p6.maxOrNull()), "${p6.size} replies, loss ${s.ping6LossPct ?: "-"}%"))

        // ---- failure causes
        val fails = its.filter { !it.passed }
        if (fails.isNotEmpty()) {
            ensure(p, c, 60.0, title, sub)
            section(p, c, "Failure causes")
            fails.groupingBy { "${it.failStage.label}: ${it.reason}" }.eachCount().entries.sortedByDescending { it.value }.forEach { (k, n) ->
                ensure(p, c, 24.0, title, sub)
                c.y = p.paragraph(M, c.y, "x$n  $k", p.pageWidth - 2 * M, 8.5, color = RED) + 2
            }
            val ll = fails.filter { it.logCause.isNotBlank() }.groupingBy { it.logCause }.eachCount()
            if (ll.isNotEmpty()) {
                ensure(p, c, 30.0, title, sub)
                p.text(M, c.y + 2, "Exact lower-layer causes (Android logs):", 9.0, bold = true, color = NAVY); c.y += 14
                ll.entries.sortedByDescending { it.value }.forEach { (k, n) ->
                    ensure(p, c, 24.0, title, sub)
                    c.y = p.paragraph(M + 8, c.y, "x$n  $k", p.pageWidth - 2 * M - 8, 8.5, color = 0x7C2D12) + 2
                }
            }
        }

        // ---- iteration table
        ensure(p, c, 80.0, title, sub)
        section(p, c, "Iterations")
        val icols = listOf("#" to 24.0, "Result" to 70.0, "Connect" to 50.0, "IPv4" to 50.0, "IPv6" to 50.0, "Ping4 avg/loss" to 70.0,
            "Ping6 avg/loss" to 70.0, "RSSI" to 34.0, "BSSID" to 105.0)
        tableHeader(p, c, icols)
        its.forEach { itn ->
            ensure(p, c, 30.0, title, sub)
            if (c.y < 100) tableHeader(p, c, icols)
            fun pg(x: PingStats?) = x?.let { "${it.avgMs?.let { a -> d1(a) } ?: "-"} / ${it.lossPct}%" } ?: "-"
            row(p, c, icols, listOf(
                "${itn.index}", if (itn.passed) "PASS" else "FAIL ${itn.failStage.label}", ms(itn.connectMs), ms(itn.ipv4Ms), ms(itn.ipv6Ms),
                pg(itn.ping4), pg(itn.ping6), if (itn.link.rssi != 0) "${itn.link.rssi}" else "-", itn.link.bssid,
            ), color = if (itn.passed) GREEN else RED, colorCol = 1)
            if (!itn.passed) {
                c.y -= 3
                c.y = p.paragraph(M + 27, c.y, "Reason: ${itn.reason}", p.pageWidth - 2 * M - 27, 7.3, color = RED, leading = 1.25)
                if (itn.logCause.isNotBlank()) c.y = p.paragraph(M + 27, c.y, "Lower layer: ${itn.logCause}", p.pageWidth - 2 * M - 27, 7.3, color = 0x7C2D12, leading = 1.25)
                c.y += 3
            }
        }
    }
}
