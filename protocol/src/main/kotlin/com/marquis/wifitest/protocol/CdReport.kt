package com.marquis.wifitest.protocol

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * Test Case 3 PDF report, shared by the tester and the Master app.
 *  * Several runs → a comparative section first: KPI table, 7 comparison charts and the root-cause findings across
 *    devices, then one detail section per device.
 *  * Every failed iteration carries the RootCauseAnalyzer verdict (code, owner, confidence, fix).
 */
object CdReport {
    private const val M = 36.0
    private const val NAVY = 0x0F172A
    private const val MUTED = 0x6B7280
    private const val LINE = 0xE5E7EB
    private const val GRID = 0xEEF2F7
    private const val GREEN = 0x047857
    private const val RED = 0xB91C1C
    private const val AMBER = 0xB45309
    private const val C_V4 = 0x2563EB
    private const val C_V6 = 0x7C3AED
    private const val C_VAL = 0x0D9488
    private val PALETTE = intArrayOf(0x2563EB, 0xF59E0B, 0x10B981, 0xEF4444, 0x8B5CF6, 0x06B6D4, 0xEC4899, 0x84CC16)

    private fun fmt(t: Long): String = if (t > 0) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date(t)) else ""
    private fun ms(v: Long?) = if (v == null) "-" else String.format(Locale.US, "%.2f s", v / 1000.0)
    private fun s1(v: Double?) = if (v == null) "-" else String.format(Locale.US, "%.1f", v)
    private fun d1(v: Double?) = if (v == null) "-" else String.format(Locale.US, "%.1f", v)
    private fun pctColor(p: Double?) = when { p == null -> MUTED; p >= 95 -> GREEN; p >= 80 -> AMBER; else -> RED }

    fun pdf(runs0: List<CdRun>, title: String = "Wi-Fi Connect-Disconnect Test Report", generatedBy: String = ""): ByteArray {
        val runs = runs0.map { RootCauseAnalyzer.annotate(it) }
        val p = SimplePdf()
        if (runs.isEmpty()) {
            p.newPage(); header(p, title, generatedBy)
            p.text(M, 120.0, "No results.", 12.0)
            return p.bytes()
        }
        if (runs.size > 1) comparative(p, runs, title, generatedBy)
        runs.forEach { runPages(p, it, title) }
        footers(p)
        return p.bytes()
    }

    // ============================================================================ page furniture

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
            p.text(M, p.pageHeight - 18, "ONT WiFi Heatmap - Marquis Technologies - root cause ${RootCauseAnalyzer.VERSION}", 7.5, color = MUTED)
            p.textRight(p.pageWidth - M, p.pageHeight - 18, "Page ${i + 1} of $n", 7.5, color = MUTED)
        }
    }

    private class Cursor(var y: Double)

    private fun ensure(p: SimplePdf, c: Cursor, need: Double, title: String, sub: String) {
        if (c.y + need > p.pageHeight - 40) { p.newPage(); header(p, title, sub); c.y = 90.0 }
    }

    private fun section(p: SimplePdf, c: Cursor, t: String) {
        c.y += 8
        p.text(M, c.y, t, 11.5, bold = true, color = NAVY)
        p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, 0x94A3B8, 0.8)
        c.y += 18
    }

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

    private fun tableHeader(p: SimplePdf, c: Cursor, cols: List<Pair<String, Double>>) {
        p.rect(M, c.y - 10, p.pageWidth - 2 * M, 15.0, fill = 0xF1F5F9)
        var x = M + 3
        cols.forEach { (t, w) -> p.text(x, c.y, p.fit(t, w - 3, 7.8, true), 7.8, bold = true, color = NAVY); x += w }
        c.y += 14
    }

    private fun row(p: SimplePdf, c: Cursor, cols: List<Pair<String, Double>>, vals: List<String>, color: Int? = null, colorCol: Int = -1,
                    colors: Map<Int, Int> = emptyMap()) {
        var x = M + 3
        cols.forEachIndexed { i, (_, w) ->
            val col = colors[i] ?: if (i == colorCol && color != null) color else 0x1F2937
            p.text(x, c.y, p.fit(vals.getOrElse(i) { "" }, w - 4, 7.6), 7.6, bold = i == colorCol || colors.containsKey(i), color = col)
            x += w
        }
        p.line(M, c.y + 4, p.pageWidth - M, c.y + 4, LINE, 0.4)
        c.y += 13
    }

    private fun label(r: CdRun) = r.deviceName.ifBlank { r.deviceModel }.ifBlank { r.deviceId }

    // ============================================================================ charts

    private fun niceMax(v: Double): Double {
        if (v <= 0) return 1.0
        val e = 10.0.pow(floor(log10(v)))
        val f = v / e
        return (if (f <= 1) 1.0 else if (f <= 2) 2.0 else if (f <= 5) 5.0 else 10.0) * e
    }

    private fun chartTitle(p: SimplePdf, c: Cursor, t: String, note: String = "") {
        p.text(M, c.y, t, 9.5, bold = true, color = NAVY)
        if (note.isNotBlank()) p.textRight(p.pageWidth - M, c.y, note, 7.2, color = MUTED)
        c.y += 12
    }

    private fun legend(p: SimplePdf, c: Cursor, items: List<Pair<String, Int>>, x0: Double = M + 130) {
        var x = x0
        items.forEach { (n, col) ->
            p.rect(x, c.y - 7, 8.0, 8.0, fill = col)
            p.text(x + 11, c.y, n, 7.5, color = 0x374151)
            x += 22 + p.width(n, 7.5)
        }
        c.y += 10
    }

    private fun axis(p: SimplePdf, x0: Double, w: Double, yTop: Double, yBot: Double, max: Double, unit: String) {
        for (k in 0..4) {
            val x = x0 + w * k / 4
            p.line(x, yTop, x, yBot, GRID, 0.5)
            val v = max * k / 4
            val t = if (max >= 10) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.1f", v)
            p.text(x - p.width(t, 6.8) / 2, yBot + 9, t, 6.8, color = MUTED)
        }
        p.textRight(x0 + w, yBot + 18, unit, 6.8, color = MUTED)
    }

    /** One horizontal bar per device. */
    private fun hbars(p: SimplePdf, c: Cursor, labels: List<String>, values: List<Double?>, max: Double, unit: String,
                      color: (Double) -> Int, valueText: (Double) -> String) {
        val lw = 130.0; val x0 = M + lw; val w = p.pageWidth - M - x0 - 44; val rh = 15.0
        val top = c.y
        labels.forEachIndexed { i, l ->
            val y = top + i * rh
            p.text(M, y + 10, p.fit(l, lw - 6, 7.8), 7.8, color = 0x1F2937)
            val v = values[i]
            if (v == null) { p.text(x0 + 2, y + 10, "no data", 7.2, color = MUTED); return@forEachIndexed }
            p.rect(x0, y + 2.5, (w * (v / max)).coerceIn(0.6, w), 10.0, fill = color(v))
            p.text(x0 + (w * (v / max)).coerceIn(0.0, w) + 4, y + 10, valueText(v), 7.4, bold = true, color = 0x1F2937)
        }
        val bot = top + labels.size * rh + 2
        axis(p, x0, w, top, bot, max, unit)
        c.y = bot + 26
    }

    /** Several bars per device (one per series). */
    private fun groupedBars(p: SimplePdf, c: Cursor, labels: List<String>, series: List<Triple<String, Int, List<Double?>>>, max: Double, unit: String,
                            valueText: (Double) -> String) {
        legend(p, c, series.map { it.first to it.second })
        val lw = 130.0; val x0 = M + lw; val w = p.pageWidth - M - x0 - 44; val bh = 7.0
        val rh = series.size * (bh + 1.5) + 6
        val top = c.y
        labels.forEachIndexed { i, l ->
            val y = top + i * rh
            p.text(M, y + rh / 2 + 2, p.fit(l, lw - 6, 7.8), 7.8, color = 0x1F2937)
            series.forEachIndexed { k, (_, col, vals) ->
                val by = y + 2 + k * (bh + 1.5)
                val v = vals[i]
                if (v == null) { p.text(x0 + 2, by + 6, "-", 6.5, color = MUTED); return@forEachIndexed }
                val bw = (w * (v / max)).coerceIn(0.6, w)
                p.rect(x0, by, bw, bh, fill = col)
                p.text(x0 + bw + 3, by + 6, valueText(v), 6.6, color = 0x374151)
            }
            if (i < labels.size - 1) p.line(M, y + rh - 1, p.pageWidth - M, y + rh - 1, GRID, 0.4)
        }
        val bot = top + labels.size * rh
        axis(p, x0, w, top, bot, max, unit)
        c.y = bot + 26
    }

    /** min–max line with the average marked, per device. */
    private fun ranges(p: SimplePdf, c: Cursor, labels: List<String>, mins: List<Double?>, avgs: List<Double?>, maxs: List<Double?>, max: Double, unit: String) {
        val lw = 130.0; val x0 = M + lw; val w = p.pageWidth - M - x0 - 60; val rh = 15.0
        val top = c.y
        fun X(v: Double) = x0 + w * (v / max).coerceIn(0.0, 1.0)
        labels.forEachIndexed { i, l ->
            val y = top + i * rh + 7
            p.text(M, y + 3, p.fit(l, lw - 6, 7.8), 7.8, color = 0x1F2937)
            val lo = mins[i]; val av = avgs[i]; val hi = maxs[i]
            if (lo == null || av == null || hi == null) { p.text(x0 + 2, y + 3, "no data", 7.2, color = MUTED); return@forEachIndexed }
            p.line(X(lo), y, X(hi), y, 0x94A3B8, 1.6)
            p.line(X(lo), y - 3, X(lo), y + 3, 0x94A3B8, 1.0)
            p.line(X(hi), y - 3, X(hi), y + 3, 0x94A3B8, 1.0)
            p.rect(X(av) - 3, y - 3, 6.0, 6.0, fill = C_V4)
            p.text(X(hi) + 5, y + 3, "${s1(av)} avg (${s1(lo)}-${s1(hi)})", 6.8, color = 0x374151)
        }
        val bot = top + labels.size * rh + 2
        axis(p, x0, w, top, bot, max, unit)
        c.y = bot + 26
    }

    /** Colour-coded matrix of pass rates. */
    private fun passMatrix(p: SimplePdf, c: Cursor, labels: List<String>, cols: List<String>, cells: List<List<EventRatio>>) {
        val lw = 130.0; val cw = (p.pageWidth - 2 * M - lw) / cols.size; val rh = 15.0
        cols.forEachIndexed { j, t -> p.text(M + lw + j * cw + cw / 2 - p.width(t, 7.2, true) / 2, c.y, t, 7.2, bold = true, color = NAVY) }
        c.y += 5
        labels.forEachIndexed { i, l ->
            val y = c.y + i * rh
            p.text(M, y + 10.5, p.fit(l, lw - 6, 7.8), 7.8, color = 0x1F2937)
            cols.indices.forEach { j ->
                val r = cells[i][j]
                val pct = r.passPct
                val fill = when { pct == null -> 0xF3F4F6; pct >= 95 -> 0xD1FAE5; pct >= 80 -> 0xFEF3C7; else -> 0xFEE2E2 }
                p.rect(M + lw + j * cw + 1, y + 1, cw - 2, rh - 2, fill = fill)
                val t = if (pct == null) "n/a" else "${s1(pct)}%"
                p.text(M + lw + j * cw + cw / 2 - p.width(t, 7.6, true) / 2, y + 9.5, t, 7.6, bold = true, color = pctColor(pct))
                if (r.fail > 0) { val f = "${r.fail}F"; p.text(M + lw + (j + 1) * cw - p.width(f, 5.8) - 3, y + 12.5, f, 5.8, color = RED) }
            }
        }
        c.y += labels.size * rh + 6
        p.text(M + lw, c.y, "Green >= 95% - amber >= 80% - red < 80%  |  nF = failed events  |  n/a = never attempted", 6.8, color = MUTED)
        c.y += 12
    }

    /** 100% stacked bar per device. */
    private fun stacked(p: SimplePdf, c: Cursor, labels: List<String>, parts: List<Map<String, Int>>, colorOf: (String) -> Int, nameOf: (String) -> String) {
        val keys = parts.flatMap { it.keys }.distinct()
        legend(p, c, keys.map { nameOf(it) to colorOf(it) })
        val lw = 130.0; val x0 = M + lw; val w = p.pageWidth - M - x0 - 10; val rh = 15.0
        labels.forEachIndexed { i, l ->
            val y = c.y + i * rh
            p.text(M, y + 10, p.fit(l, lw - 6, 7.8), 7.8, color = 0x1F2937)
            val tot = parts[i].values.sum().toDouble()
            if (tot == 0.0) { p.text(x0 + 2, y + 10, "no data", 7.2, color = MUTED); return@forEachIndexed }
            var x = x0
            keys.forEach { k ->
                val n = parts[i][k] ?: 0
                if (n == 0) return@forEach
                val bw = w * n / tot
                p.rect(x, y + 2.5, bw, 10.0, fill = colorOf(k))
                val t = "$n"
                if (bw > p.width(t, 6.8) + 4) p.text(x + bw / 2 - p.width(t, 6.8) / 2, y + 10, t, 6.8, bold = true, color = 0xFFFFFF)
                x += bw
            }
        }
        c.y += labels.size * rh + 8
    }

    /** Count matrix root cause × device. */
    private fun countMatrix(p: SimplePdf, c: Cursor, title: String, sub: String, rows: List<String>, cols: List<String>, counts: List<List<Int>>) {
        val lw = 190.0; val cw = ((p.pageWidth - 2 * M - lw) / cols.size).coerceAtMost(60.0); val rh = 14.0
        ensure(p, c, 40.0 + rows.size * rh, title, sub)
        cols.forEachIndexed { j, t ->
            val lines = p.wrap(t, cw - 2, 6.4, true).take(2)
            lines.forEachIndexed { k, ln -> p.text(M + lw + j * cw + cw / 2 - p.width(ln, 6.4, true) / 2, c.y + k * 7.5, ln, 6.4, bold = true, color = NAVY) }
        }
        c.y += 14
        rows.forEachIndexed { i, r ->
            val y = c.y + i * rh
            p.text(M, y + 9.5, p.fit(r, lw - 6, 7.4), 7.4, color = 0x1F2937)
            cols.indices.forEach { j ->
                val n = counts[i][j]
                if (n > 0) {
                    val a = (0.25 + 0.75 * (n / (counts.flatten().maxOrNull() ?: 1).toDouble())).coerceAtMost(1.0)
                    val fill = mix(0xFFFFFF, 0xDC2626, a)
                    p.rect(M + lw + j * cw + 1, y + 1, cw - 2, rh - 2, fill = fill)
                    val t = "$n"
                    p.text(M + lw + j * cw + cw / 2 - p.width(t, 7.4, true) / 2, y + 9.5, t, 7.4, bold = true, color = if (a > 0.55) 0xFFFFFF else 0x7F1D1D)
                } else {
                    p.text(M + lw + j * cw + cw / 2 - 1.5, y + 9.5, "-", 7.0, color = 0xCBD5E1)
                }
            }
            p.line(M, y + rh, p.pageWidth - M, y + rh, GRID, 0.4)
        }
        c.y += rows.size * rh + 10
    }

    private fun mix(a: Int, b: Int, t: Double): Int {
        fun ch(x: Int, s: Int) = (x shr s) and 0xff
        fun m(s: Int) = (ch(a, s) + (ch(b, s) - ch(a, s)) * t).toInt().coerceIn(0, 255)
        return (m(16) shl 16) or (m(8) shl 8) or m(0)
    }

    // ============================================================================ comparative section

    private fun comparative(p: SimplePdf, runs: List<CdRun>, title: String, sub0: String) {
        val sub = "Comparative - ${runs.size} devices"
        p.newPage(); header(p, title, sub)
        val c = Cursor(90.0)
        val labels = runs.map { label(it) }
        val ev = runs.map { it.iterations.events(it.config.maxPingLossPct) }
        val sm = runs.map { it.summary() }
        val totalIt = ev.sumOf { it.iterations }
        val totalPass = sm.sumOf { it.passed }
        val ont = runs.map { it.ont }.firstOrNull { it.model.isNotBlank() } ?: OntInfo()
        val base = runs.first().baseline

        // ---- banner
        val pct = if (totalIt > 0) totalPass * 100.0 / totalIt else 0.0
        p.rect(M, c.y - 14, p.pageWidth - 2 * M, 46.0, fill = if (pct >= 95) 0xECFDF5 else if (pct >= 80) 0xFFFBEB else 0xFEF2F2)
        p.text(M + 12, c.y + 4, "${runs.size} devices - $totalIt iterations performed", 14.0, bold = true, color = NAVY)
        p.text(M + 12, c.y + 22, "Overall PASS $totalPass / FAIL ${totalIt - totalPass} (${s1(pct)}% success)  -  ONT ${ont.model.ifBlank { "-" }} ${ont.firmware}  -  SSID ${base.ssid}",
            9.0, color = if (pct >= 95) GREEN else RED)
        val t0 = runs.mapNotNull { it.startedAt.takeIf { t -> t > 0 } }.minOrNull() ?: 0
        val t1 = runs.mapNotNull { it.endedAt.takeIf { t -> t > 0 } }.maxOrNull() ?: 0
        p.textRight(p.pageWidth - M - 12, c.y + 4, fmt(t0), 8.5, color = MUTED)
        p.textRight(p.pageWidth - M - 12, c.y + 22, "to ${fmt(t1).ifBlank { "-" }}", 8.5, color = MUTED)
        c.y += 46

        // ---- KPI table
        section(p, c, "Key results by device")
        val cols = listOf("Device" to 104.0, "Android" to 44.0, "Iter" to 26.0, "Pass %" to 38.0, "Connect" to 44.0, "IPv4" to 40.0,
            "IPv6" to 40.0, "Ping4 loss" to 44.0, "Ping6 loss" to 44.0, "Main root cause" to 99.0)
        tableHeader(p, c, cols)
        runs.forEachIndexed { i, r ->
            val s = sm[i]
            val main = RootCauseAnalyzer.findings(r).firstOrNull { it.code.startsWith("RC-") }
            val api = RootCauseAnalyzer.androidApi(r.android)
            row(p, c, cols, listOf(
                labels[i], r.android.substringBefore(" (").ifBlank { "-" } + if (api > 0) " ($api)" else "", "${ev[i].iterations}", "${s.successPct}",
                ms(s.avgConnectMs), ms(s.avgIpv4Ms), ms(s.avgIpv6Ms),
                s.ping4LossPct?.let { "${s1(it)}%" } ?: "-", s.ping6LossPct?.let { "${s1(it)}%" } ?: "-",
                main?.let { "${it.code.removePrefix("RC-")} x${it.count}" } ?: "none",
            ), colors = mapOf(3 to pctColor(s.successPct), 9 to (if (main == null) GREEN else RED)))
        }
        p.text(M, c.y + 2, "Times = average from the Wi-Fi ON command. Main root cause = most frequent failure code (details in the findings below).", 6.8, color = MUTED)
        c.y += 14

        // ---- chart 1
        ensure(p, c, 30.0 + labels.size * 15 + 30, title, sub)
        chartTitle(p, c, "1. Overall iteration pass rate by device", "% of iterations that passed every step")
        hbars(p, c, labels, sm.map { it.successPct }, 100.0, "%", { pctColor(it) }) { "${s1(it)}%" }

        // ---- chart 2
        ensure(p, c, 40.0 + labels.size * 15 + 20, title, sub)
        chartTitle(p, c, "2. Event pass-rate matrix", "pass / (pass + fail) per event")
        passMatrix(p, c, labels, listOf("Auto-connect", "IPv4 addr", "IPv4 ping", "IPv6 addr", "IPv6 ping", "Overall"),
            ev.map { listOf(it.connect, it.ipv4, it.ping4, it.ipv6, it.ping6, it.overall) })

        // ---- chart 3
        val conn = runs.map { r -> r.iterations.mapNotNull { it.connectMs?.let { v -> v / 1000.0 } } }
        ensure(p, c, 30.0 + labels.size * 15 + 30, title, sub)
        chartTitle(p, c, "3. Auto-connect time by device (min - avg - max)", "seconds from Wi-Fi ON to associated")
        ranges(p, c, labels, conn.map { it.minOrNull() }, conn.map { l -> l.takeIf { it.isNotEmpty() }?.average() }, conn.map { it.maxOrNull() },
            niceMax(conn.flatten().maxOrNull() ?: 1.0), "s")

        // ---- chart 4
        val v4 = runs.map { r -> r.iterations.mapNotNull { it.ipv4Ms }.takeIf { it.isNotEmpty() }?.average()?.div(1000) }
        val v6 = runs.map { r -> r.iterations.mapNotNull { it.ipv6Ms }.takeIf { it.isNotEmpty() }?.average()?.div(1000) }
        val va = runs.map { r -> r.iterations.mapNotNull { it.validatedMs }.takeIf { it.isNotEmpty() }?.average()?.div(1000) }
        ensure(p, c, 40.0 + labels.size * 30 + 30, title, sub)
        chartTitle(p, c, "4. Address and internet-validation time by device (average)", "seconds from Wi-Fi ON")
        groupedBars(p, c, labels, listOf(Triple("IPv4 address", C_V4, v4), Triple("IPv6 global address", C_V6, v6), Triple("Internet validated", C_VAL, va)),
            niceMax((v4 + v6 + va).filterNotNull().maxOrNull() ?: 1.0), "s") { s1(it) }

        // ---- chart 5
        ensure(p, c, 40.0 + labels.size * 22 + 30, title, sub)
        chartTitle(p, c, "5. Ping packet loss by device", "% of echo requests without reply")
        val l4 = sm.map { it.ping4LossPct }; val l6 = sm.map { it.ping6LossPct }
        groupedBars(p, c, labels, listOf(Triple("IPv4 (${runs.first().config.ipv4Target})", C_V4, l4), Triple("IPv6 (${runs.first().config.ipv6Target})", C_V6, l6)),
            niceMax(((l4 + l6).filterNotNull().maxOrNull() ?: 1.0).coerceAtLeast(5.0)), "%") { "${s1(it)}%" }

        // ---- chart 6: BSSID share
        val bssidCounts = runs.map { r -> r.iterations.map { RootCauseAnalyzer.evidence(r, it).assocBssid.ifBlank { "unknown" } }.groupingBy { it }.eachCount() }
        val keys = bssidCounts.flatMap { it.keys }.distinct()
        val bandOf = HashMap<String, String>()
        runs.forEach { r ->
            if (r.baseline.bssid.isNotBlank()) bandOf[r.baseline.bssid.uppercase(Locale.US)] = "${r.baseline.band} ch ${r.baseline.channel}"
            r.iterations.forEach { it2 -> if (it2.link.bssid.isNotBlank() && it2.link.band.isNotBlank()) bandOf.putIfAbsent(it2.link.bssid.uppercase(Locale.US), "${it2.link.band} ch ${it2.link.channel}") }
        }
        ensure(p, c, 50.0 + labels.size * 15, title, sub)
        chartTitle(p, c, "6. ONT BSSID / band the phone associated with after Wi-Fi ON", "iterations per BSSID (band steering view)")
        stacked(p, c, labels, bssidCounts, { k -> if (k == "unknown") 0xCBD5E1 else PALETTE[keys.indexOf(k) % PALETTE.size] },
            { k -> if (k == "unknown") "unknown" else "...${k.takeLast(5)} ${bandOf[k] ?: ""}".trim() })

        // ---- chart 7: root cause x device
        val rcs = runs.flatMap { r -> r.iterations.mapNotNull { it.rootCause } }.groupBy { it.code }
        if (rcs.isNotEmpty()) {
            val codes = rcs.keys.sortedByDescending { k -> rcs[k]!!.size }
            ensure(p, c, 60.0 + codes.size * 14, title, sub)
            chartTitle(p, c, "7. Failed iterations by root cause and device", "count of iterations")
            countMatrix(p, c, title, sub, codes.map { k -> "${k.removePrefix("RC-")}  ${rcs[k]!!.first().title}" }, labels,
                codes.map { k -> runs.map { r -> r.iterations.count { it.rootCause?.code == k } } })
        }

        // ---- findings across devices
        findingsAcross(p, c, runs, title, sub)
    }

    private fun findingsAcross(p: SimplePdf, c: Cursor, runs: List<CdRun>, title: String, sub: String) {
        val per = runs.associateWith { RootCauseAnalyzer.findings(it) }
        val codes = per.values.flatten().groupBy { it.code }
        if (codes.isEmpty()) return
        ensure(p, c, 80.0, title, sub)
        section(p, c, "Root-cause findings across devices")
        val cols = listOf("Code" to 88.0, "Finding" to 140.0, "Owner" to 58.0, "Conf." to 38.0, "Devices" to 106.0, "Iter." to 28.0, "Pattern" to 65.0)
        tableHeader(p, c, cols)
        val ordered = codes.entries.sortedWith(compareBy<Map.Entry<String, List<RunFinding>>> { if (it.key.startsWith("OBS")) 1 else 0 }.thenByDescending { e -> e.value.sumOf { it.count } })
        ordered.forEach { (code, fs) ->
            ensure(p, c, 16.0, title, sub)
            val f = fs.first()
            val devs = runs.filter { r -> per[r]!!.any { it.code == code } }
            val iters = fs.sumOf { it.count }
            val worst = fs.maxByOrNull { it.count * 1.0 / it.of.coerceAtLeast(1) }!!
            row(p, c, cols, listOf(code.removePrefix("RC-"), f.title, f.owner, fs.maxByOrNull { conf(it.confidence) }!!.confidence,
                "${devs.size}/${runs.size}: " + devs.joinToString(", ") { label(it).substringAfter(' ').ifBlank { label(it) } }, "$iters", worst.pattern),
                colors = mapOf(0 to if (code.startsWith("OBS")) MUTED else RED))
        }
        c.y += 4
        ordered.filter { !it.key.startsWith("OBS") }.forEach { (code, fs) ->
            val f = fs.maxByOrNull { conf(it.confidence) * 1000 + it.count }!!
            ensure(p, c, 60.0, title, sub)
            p.text(M, c.y + 2, "${code.removePrefix("RC-")} - ${f.title}", 9.0, bold = true, color = RED); c.y += 13
            c.y = p.paragraph(M + 8, c.y, "Evidence (worst device): ${f.detail}", p.pageWidth - 2 * M - 8, 7.8, color = 0x374151) + 1
            c.y = p.paragraph(M + 8, c.y, "Recommended action: ${f.fix}", p.pageWidth - 2 * M - 8, 7.8, bold = true, color = 0x1E3A8A) + 5
        }
    }

    private fun conf(s: String) = when (s) { "High" -> 3; "Medium" -> 2; else -> 1 }

    // ============================================================================ per device

    private fun runPages(p: SimplePdf, r: CdRun, title: String) {
        val sub = "${label(r)} - ${r.runId}"
        p.newPage(); header(p, title, sub)
        val c = Cursor(90.0)
        val e = r.iterations.events(r.config.maxPingLossPct)
        val s = r.summary()
        val b = r.baseline

        val ok = s.successPct >= 95
        p.rect(M, c.y - 14, p.pageWidth - 2 * M, 46.0, fill = if (ok) 0xECFDF5 else if (s.successPct >= 80) 0xFFFBEB else 0xFEF2F2)
        p.text(M + 12, c.y + 4, "${label(r)} - ${e.iterations} iterations performed", 14.0, bold = true, color = NAVY)
        p.text(M + 12, c.y + 22, "Overall PASS ${s.passed} / FAIL ${s.failed}  (${s.successPct}% success)  -  ${r.stoppedReason.ifBlank { "in progress" }}",
            9.5, color = if (ok) GREEN else RED)
        p.textRight(p.pageWidth - M - 12, c.y + 4, fmt(r.startedAt), 9.0, color = MUTED)
        p.textRight(p.pageWidth - M - 12, c.y + 22, "to ${fmt(r.endedAt).ifBlank { "-" }}", 9.0, color = MUTED)
        c.y += 46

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
                color = pctColor(pct), colorCol = 5)
        }
        p.text(M, c.y + 2, "Ping event PASS = loss at most ${r.config.maxPingLossPct}%. Not reached = iteration failed at an earlier step.", 7.0, color = MUTED)
        c.y += 12

        section(p, c, "Test device")
        kv(p, c, listOf(
            "Device name" to r.deviceName, "Model" to r.deviceModel,
            "OS" to r.android, "Firmware / build" to r.firmware,
            "Device ID" to r.deviceId, "Tester / source" to listOf(r.tester, r.source).filter { it.isNotBlank() }.distinct().joinToString(" - "),
            "Client MAC (seen by ONT)" to b.clientMac, "Lower-layer logs" to r.logCapture.ifBlank { "not captured" },
        ))
        section(p, c, "ONT (device under test) and Wi-Fi link")
        kv(p, c, listOf(
            "ONT model" to r.ont.model, "ONT firmware" to r.ont.firmware,
            "ONT serial" to r.ont.serial, "Notes" to r.ont.notes,
            "SSID" to b.ssid, "BSSID" to b.bssid,
            "WLAN technology" to "${b.band}  ch ${b.channel}" + (if (b.frequencyMhz > 0) "  (${b.frequencyMhz} MHz)" else ""), "Standard" to b.standard,
            "Baseline RSSI" to "${b.rssi} dBm", "Link speed" to "${b.linkMbps} Mbps",
            "Baseline IPv4 / GW" to "${b.ipv4} / ${b.gateway}", "Baseline IPv6" to (CdDiagnosis.globalIpv6(b.ipv6).firstOrNull() ?: "none"),
        ))
        section(p, c, "Test configuration")
        c.y = p.paragraph(M, c.y, r.config.describe(), p.pageWidth - 2 * M, 8.5) + 2

        section(p, c, "Timing statistics")
        val its = r.iterations
        fun stat(name: String, v: List<Long>) = listOf(name, ms(v.minOrNull()), ms(v.takeIf { it.isNotEmpty() }?.average()?.toLong()), ms(v.maxOrNull()), "${v.size}")
        val tcols = listOf("Metric" to 190.0, "Min" to 80.0, "Avg" to 80.0, "Max" to 80.0, "Samples" to 93.0)
        tableHeader(p, c, tcols)
        row(p, c, tcols, stat("Auto-connect (Wi-Fi ON -> associated)", its.mapNotNull { it.connectMs }))
        row(p, c, tcols, stat("IPv4 assigned (from Wi-Fi ON)", its.mapNotNull { it.ipv4Ms }))
        row(p, c, tcols, stat("IPv6 assigned (from Wi-Fi ON)", its.mapNotNull { it.ipv6Ms }))
        row(p, c, tcols, stat("Internet validated (from Wi-Fi ON)", its.mapNotNull { it.validatedMs }))
        fun rtt(list: List<PingStats>): List<Double> = list.flatMap { ps -> ps.rtts.ifEmpty { listOfNotNull(ps.avgMs) } }
        val p4 = rtt(its.mapNotNull { it.ping4 }); val p6 = rtt(its.mapNotNull { it.ping6 })
        row(p, c, tcols, listOf("IPv4 ping RTT (ms)", d1(p4.minOrNull()), d1(p4.takeIf { it.isNotEmpty() }?.average()), d1(p4.maxOrNull()), "loss ${s.ping4LossPct ?: "-"}%"))
        row(p, c, tcols, listOf("IPv6 ping RTT (ms)", d1(p6.minOrNull()), d1(p6.takeIf { it.isNotEmpty() }?.average()), d1(p6.maxOrNull()), "loss ${s.ping6LossPct ?: "-"}%"))

        // ---- root-cause findings
        val fs = RootCauseAnalyzer.findings(r)
        if (fs.isNotEmpty()) {
            ensure(p, c, 70.0, title, sub)
            section(p, c, "Root-cause findings")
            val fcols = listOf("Code" to 96.0, "Finding" to 196.0, "Owner" to 70.0, "Conf." to 40.0, "Iter." to 50.0, "Pattern" to 71.0)
            tableHeader(p, c, fcols)
            fs.forEach { f ->
                ensure(p, c, 16.0, title, sub)
                row(p, c, fcols, listOf(f.code.removePrefix("RC-"), f.title, f.owner, f.confidence, "${f.count}/${f.of}", f.pattern),
                    colors = mapOf(0 to if (f.code.startsWith("OBS")) MUTED else RED))
            }
            fs.filter { !it.code.startsWith("OBS") }.forEach { f ->
                ensure(p, c, 50.0, title, sub)
                c.y += 3
                c.y = p.paragraph(M, c.y, "${f.code.removePrefix("RC-")}: ${f.detail}", p.pageWidth - 2 * M, 7.8, color = 0x374151) + 1
                c.y = p.paragraph(M + 8, c.y, "Recommended action: ${f.fix}", p.pageWidth - 2 * M - 8, 7.8, bold = true, color = 0x1E3A8A) + 2
            }
        }

        // ---- iteration table
        ensure(p, c, 80.0, title, sub)
        section(p, c, "Iterations")
        val icols = listOf("#" to 22.0, "Result" to 66.0, "Connect" to 46.0, "IPv4" to 46.0, "IPv6" to 46.0, "Ping4 avg/loss" to 66.0,
            "Ping6 avg/loss" to 66.0, "RSSI" to 30.0, "Assoc BSSID" to 66.0, "End BSSID" to 69.0)
        tableHeader(p, c, icols)
        its.forEach { itn ->
            ensure(p, c, 30.0, title, sub)
            if (c.y < 100) tableHeader(p, c, icols)
            fun pg(x: PingStats?) = x?.let { "${it.avgMs?.let { a -> d1(a) } ?: "-"} / ${it.lossPct}%" } ?: "-"
            val ev = RootCauseAnalyzer.evidence(r, itn)
            row(p, c, icols, listOf(
                "${itn.index}", if (itn.passed) "PASS" else "FAIL ${itn.failStage.label}", ms(itn.connectMs), ms(itn.ipv4Ms), ms(itn.ipv6Ms),
                pg(itn.ping4), pg(itn.ping6), if (itn.link.rssi != 0) "${itn.link.rssi}" else "-",
                ev.assocBssid.takeLast(8).ifBlank { "-" }, itn.link.bssid.takeLast(8).ifBlank { "-" },
            ), color = if (itn.passed) GREEN else RED, colorCol = 1,
                colors = if (ev.roamed) mapOf(9 to AMBER) else emptyMap())
            val rc = itn.rootCause
            if (rc != null) {
                c.y -= 3
                c.y = p.paragraph(M + 25, c.y, "Root cause ${rc.code.removePrefix("RC-")} (${rc.owner}, ${rc.confidence}): ${rc.title}", p.pageWidth - 2 * M - 25, 7.3,
                    bold = true, color = RED, leading = 1.25)
                c.y = p.paragraph(M + 25, c.y, "App reason: ${itn.reason}", p.pageWidth - 2 * M - 25, 7.0, color = 0x6B7280, leading = 1.25)
                if (itn.logCause.isNotBlank()) c.y = p.paragraph(M + 25, c.y, "Lower layer: ${itn.logCause}", p.pageWidth - 2 * M - 25, 7.0, color = 0x7C2D12, leading = 1.25)
                c.y += 3
            }
        }
    }
}
