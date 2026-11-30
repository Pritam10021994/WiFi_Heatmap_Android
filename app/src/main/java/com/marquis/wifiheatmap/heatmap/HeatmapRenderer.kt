package com.marquis.wifiheatmap.heatmap

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.marquis.wifiheatmap.data.HeatmapStats
import com.marquis.wifiheatmap.data.MeasurementPoint
import com.marquis.wifiheatmap.data.WifiTech
import com.marquis.wifiheatmap.data.NPoint
import com.marquis.wifiheatmap.data.TestSession
import com.marquis.wifiheatmap.floorplan.PlanGeometry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class HeatmapResult(val bitmap: Bitmap, val stats: HeatmapStats)

/** What the heat layer shows: Test Case 1 (RSSI) or Test Case 2 (throughput). */
enum class HeatMetric(val title: String, val unit: String, val fileSuffix: String, val goodAt: Double, val fairAt: Double) {
    RSSI("Signal strength (RSSI)", "dBm", "", -67.0, -75.0),
    DOWNLOAD("Download throughput", "Mbps", "_DL", 100.0, 25.0),
    UPLOAD("Upload throughput", "Mbps", "_UL", 100.0, 25.0);

    fun value(p: MeasurementPoint): Double? = when (this) {
        RSSI -> if (p.captured) p.avgRssi else null
        DOWNLOAD -> p.dlMbps
        UPLOAD -> p.ulMbps
    }
}

/**
 * Renders the survey as a NetSpot/Ekahau-style coverage map:
 * plan · heat layer (multiply, so walls stay visible) · grey outside coverage ·
 * walk path · measurement dots with dBm · ONT badge · legend · test details card (lower-right).
 */
object HeatmapRenderer {

    private val dateFmt = SimpleDateFormat("dd-MMM-yyyy HH:mm:ss", Locale.US)

    fun render(
        plan: Bitmap,
        session: TestSession,
        geom: PlanGeometry?,
        autoScale: Boolean,
        showWalkPath: Boolean,
        metric: HeatMetric = HeatMetric.RSSI,
    ): HeatmapResult {
        // ---- geometry of the output image
        val target = 1800f
        val k = when {
            max(plan.width, plan.height) > target -> target / max(plan.width, plan.height)
            plan.width < 1200 -> 1200f / plan.width
            else -> 1f
        }
        val pw = (plan.width * k).roundToInt()
        val ph = (plan.height * k).roundToInt()
        val u = pw / 100f                       // layout unit
        val pad = (3 * u).roundToInt()
        val footer = (28 * u).roundToInt()
        val outW = pw + 2 * pad
        val outH = pad + ph + pad + footer
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.rgb(0xE9, 0xEC, 0xF1))
        val planRect = RectF(pad.toFloat(), pad.toFloat(), (pad + pw).toFloat(), (pad + ph).toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        // ---- plan
        c.drawRect(planRect, Paint().apply { color = Color.WHITE })
        c.drawBitmap(plan, null, planRect, paint)

        // ---- field
        val captured = session.points.filter { metric.value(it) != null }
        val samples = captured.map { HeatSample(it.pos, metric.value(it)!!) }
        val field = HeatField(samples, session.ontPosition, geom, plan.width, plan.height, physicalModel = metric == HeatMetric.RSSI)
        val (lo, hi) = when {
            metric == HeatMetric.RSSI && autoScale -> HeatField.autoScale(samples.map { it.rssi })
            metric == HeatMetric.RSSI -> -90 to -30
            autoScale -> HeatField.autoScaleLinear(samples.map { it.rssi })
            session.ont.wifiTech == WifiTech.GHZ_2_4 -> 0 to 300
            else -> 0 to 1000
        }
        val gw = 220
        val gh = max(8, (gw * plan.height.toFloat() / plan.width).roundToInt())
        val (vals, alphaGrid) = field.grid(gw, gh)

        val heat = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
        val px = IntArray(gw * gh)
        for (i in px.indices) {
            val col = HeatField.colorFor(vals[i], lo, hi)
            val a = alphaGrid[i]
            val dim = 1.0 - (1.0 - a) * 0.32           // grey-out outside the surveyed area
            fun mix(ch: Int) = ((255 * (1 - a) + ch * a) * dim).roundToInt().coerceIn(0, 255)
            px[i] = Color.rgb(mix((col shr 16) and 0xff), mix((col shr 8) and 0xff), mix(col and 0xff))
        }
        heat.setPixels(px, 0, gw, 0, 0, gw, gh)
        val mult = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY) }
        c.drawBitmap(heat, Rect(0, 0, gw, gh), planRect, mult)
        c.drawRect(planRect, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.15f * u; color = Color.rgb(0x9C, 0xA3, 0xAF) })

        // ---- coverage statistics on the building interior
        val mask = BooleanArray(gw * gh) { i ->
            val x = i % gw; val y = i / gw
            if (geom != null) geom.isInterior(((x + 0.5f) / gw * (geom.w - 1)).roundToInt(), ((y + 0.5f) / gh * (geom.h - 1)).roundToInt())
            else alphaGrid[i] > 0.5
        }
        val stats = HeatmapStats(
            minScale = lo, maxScale = hi,
            coverageGoodPct = round1(HeatField.coveragePct(vals, mask, metric.goodAt)),
            coverageFairPct = round1(HeatField.coveragePct(vals, mask, metric.fairAt)),
            pathLossExponent = round1(field.pathLossExponent),
            wallLossDb = round1(field.wallDb),
        )

        fun map(p: NPoint) = Pair(planRect.left + p.x * pw, planRect.top + p.y * ph)

        // ---- walk path
        if (showWalkPath && captured.size > 1) {
            val lp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0x25, 0x63, 0xEB); strokeWidth = 0.28f * u; style = Paint.Style.STROKE; alpha = 210
            }
            val ordered = captured.sortedBy { it.index }
            for (i in 1 until ordered.size) {
                val (x0, y0) = map(ordered[i - 1].pos); val (x1, y1) = map(ordered[i].pos)
                c.drawLine(x0, y0, x1, y1, lp)
            }
        }

        // ---- measurement dots + dBm labels
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x25, 0x63, 0xEB) }
        val label = textPaint(1.55f * u, Color.rgb(0x11, 0x18, 0x27), bold = true)
        val halo = textPaint(1.55f * u, Color.WHITE, bold = true).apply { style = Paint.Style.STROKE; strokeWidth = 0.45f * u }
        for (p in captured) {
            val (x, y) = map(p.pos)
            c.drawCircle(x, y, 1.05f * u, ring)
            c.drawCircle(x, y, 0.72f * u, dot)
            val t = "${metric.value(p)!!.roundToInt()}"
            c.drawText(t, x + 1.35f * u, y - 0.9f * u, halo)
            c.drawText(t, x + 1.35f * u, y - 0.9f * u, label)
        }

        // ---- ONT badge
        session.ontPosition?.let { o ->
            val (x, y) = map(o)
            drawOntBadge(c, x, y, u, session.ont.wifiTech.short, session.ont.model.ifBlank { "ONT" })
        }

        // ---- footer: legend (left) + details card (lower-right)
        val fTop = planRect.bottom + pad
        drawLegend(c, RectF(pad.toFloat(), fTop, pad + pw * 0.42f, fTop + footer - pad * 0.4f), u, lo, hi, stats, metric, samples.map { it.rssi })
        drawDetails(c, RectF(pad + pw * 0.46f, fTop, (pad + pw).toFloat(), fTop + footer - pad * 0.4f), u, session, stats)

        return HeatmapResult(out, stats)
    }

    private fun round1(v: Double) = kotlin.math.round(v * 10) / 10.0

    private fun textPaint(size: Float, color: Int, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; this.color = color
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun drawOntBadge(c: Canvas, x: Float, y: Float, u: Float, band: String, name: String) {
        val s = 4.2f * u
        val r = RectF(x - s / 2, y - s / 2, x + s / 2, y + s / 2)
        c.drawRoundRect(RectF(r.left + 0.2f * u, r.top + 0.3f * u, r.right + 0.2f * u, r.bottom + 0.3f * u), u, u,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 0, 0, 0) })
        c.drawRoundRect(r, u, u, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        val green = Color.rgb(0x10, 0xB9, 0x81)
        val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = green; style = Paint.Style.STROKE; strokeWidth = 0.32f * u; strokeCap = Paint.Cap.ROUND }
        val cx = x; val cy = y - 0.1f * u
        for (i in 1..2) {
            val rad = 0.55f * u * i
            c.drawArc(RectF(cx - rad, cy - rad, cx + rad, cy + rad), 225f, 90f, false, arc)
        }
        c.drawCircle(cx, cy - 0.05f * u, 0.22f * u, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = green })
        val bt = textPaint(1.25f * u, green, bold = true).apply { textAlign = Paint.Align.CENTER }
        c.drawText(band, x, r.bottom - 0.45f * u, bt)
        val nt = textPaint(1.6f * u, Color.WHITE, bold = true).apply { textAlign = Paint.Align.CENTER; setShadowLayer(0.35f * u, 0f, 0.1f * u, Color.argb(200, 0, 0, 0)) }
        c.drawText(name.uppercase(Locale.US).take(18), x, r.bottom + 2.0f * u, nt)
    }

    private fun drawLegend(c: Canvas, r: RectF, u: Float, lo: Int, hi: Int, st: HeatmapStats, metric: HeatMetric, values: List<Double>) {
        val card = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        c.drawRoundRect(r, u, u, card)
        val title = textPaint(1.9f * u, Color.rgb(0x11, 0x18, 0x27), bold = true)
        c.drawText(if (metric == HeatMetric.RSSI) metric.title else "${metric.title} (Mbps)", r.left + 1.6f * u, r.top + 3.2f * u, title)
        val bar = RectF(r.left + 1.6f * u, r.top + 5f * u, r.right - 1.6f * u, r.top + 7.4f * u)
        val n = 12
        val colors = IntArray(n) { i -> Color.rgb(0, 0, 0) or HeatField.colorFor(lo + (hi - lo) * i / (n - 1.0), lo, hi) }
        val gp = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(bar.left, 0f, bar.right, 0f, colors, null, Shader.TileMode.CLAMP) }
        c.drawRoundRect(bar, 0.6f * u, 0.6f * u, gp)
        val lt = textPaint(1.6f * u, Color.rgb(0x37, 0x41, 0x51), bold = true)
        c.drawText("$lo ${metric.unit}", bar.left, bar.bottom + 2.2f * u, lt)
        val rt = textPaint(1.6f * u, Color.rgb(0x37, 0x41, 0x51), bold = true).apply { textAlign = Paint.Align.RIGHT }
        c.drawText("$hi ${metric.unit}", bar.right, bar.bottom + 2.2f * u, rt)
        val ct = textPaint(1.3f * u, Color.rgb(0x6B, 0x72, 0x80)).apply { textAlign = Paint.Align.CENTER }
        c.drawText(if (metric == HeatMetric.RSSI) "weak  ←      →  strong" else "slow  ←      →  fast", bar.centerX(), bar.bottom + 2.2f * u, ct)
        val body = textPaint(1.55f * u, Color.rgb(0x37, 0x41, 0x51))
        var y = bar.bottom + 5.2f * u
        if (metric == HeatMetric.RSSI) {
            c.drawText("Area ≥ −67 dBm (good):  ${st.coverageGoodPct}%", r.left + 1.6f * u, y, body); y += 2.3f * u
            c.drawText("Area ≥ −75 dBm (fair):  ${st.coverageFairPct}%", r.left + 1.6f * u, y, body); y += 2.3f * u
            c.drawText("Path-loss n = ${st.pathLossExponent} · wall loss ≈ ${st.wallLossDb} dB", r.left + 1.6f * u, y, body)
        } else {
            c.drawText("Area ≥ ${metric.goodAt.roundToInt()} Mbps:  ${st.coverageGoodPct}%", r.left + 1.6f * u, y, body); y += 2.3f * u
            c.drawText("Area ≥ ${metric.fairAt.roundToInt()} Mbps:  ${st.coverageFairPct}%", r.left + 1.6f * u, y, body); y += 2.3f * u
            if (values.isNotEmpty()) c.drawText(
                "Avg ${"%.0f".format(Locale.US, values.average())} · min ${values.min().roundToInt()} · max ${values.max().roundToInt()} Mbps",
                r.left + 1.6f * u, y, body,
            )
        }
        val foot = textPaint(1.2f * u, Color.rgb(0x9C, 0xA3, 0xAF))
        c.drawText("ONT WiFi Heatmap · Marquis Technologies", r.left + 1.6f * u, r.bottom - 1.1f * u, foot)
    }

    private fun drawDetails(c: Canvas, r: RectF, u: Float, s: TestSession, st: HeatmapStats) {
        c.drawRoundRect(r, u, u, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x0F, 0x17, 0x2A) })
        val head = textPaint(1.9f * u, Color.WHITE, bold = true)
        c.drawText("Test details", r.left + 1.6f * u, r.top + 3.2f * u, head)
        val key = textPaint(1.42f * u, Color.rgb(0x94, 0xA3, 0xB8))
        val v = textPaint(1.42f * u, Color.WHITE, bold = true)
        val cap = s.captured
        val avg = if (cap.isEmpty()) 0.0 else cap.map { it.avgRssi }.average()
        val rows = listOf(
            "ONT model" to s.ont.model,
            "Firmware" to s.ont.firmware,
            "Wi-Fi tech" to "${s.ont.wifiTech.label}  ·  Ch ${s.ont.channel}" +
                (if (s.ont.frequencyMhz > 0) " (${s.ont.frequencyMhz} MHz)" else "") +
                (if (s.ont.channelWidthMhz > 0) " · ${s.ont.channelWidthMhz} MHz BW" else ""),
            "SSID / BSSID" to listOf(s.ont.ssid, s.ont.bssid).filter { it.isNotBlank() }.joinToString("  ·  ").ifBlank { "—" },
            "Test start" to if (s.testStart > 0) dateFmt.format(Date(s.testStart)) else "—",
            "Test end" to if (s.testEnd > 0) dateFmt.format(Date(s.testEnd)) else "—",
            "Probe" to "${s.device.manufacturer} ${s.device.model} · Android ${s.device.androidVersion}",
            "Points / RSSI" to "${cap.size} pts · avg ${"%.1f".format(Locale.US, avg)} · " +
                "min ${cap.minOfOrNull { it.minRssi } ?: 0} · max ${cap.maxOfOrNull { it.maxRssi } ?: 0} dBm",
        ) + (if (s.hasThroughput) listOf(
            "Throughput" to "↓ ${s.avgDl?.let { "%.0f".format(Locale.US, it) } ?: "–"} · ↑ ${s.avgUl?.let { "%.0f".format(Locale.US, it) } ?: "–"} Mbps avg" +
                (s.points.firstOrNull { it.tputServer.isNotBlank() }?.tputServer?.let { " · $it" } ?: ""),
        ) else emptyList()) + listOf(
            "Tester" to s.createdBy,
        )
        var y = r.top + 5.6f * u
        val kx = r.left + 1.6f * u
        val vx = r.left + 13.5f * u
        val maxW = r.right - vx - 1.2f * u
        for ((k, value) in rows) {
            c.drawText(k, kx, y, key)
            c.drawText(ellipsize(value, v, maxW), vx, y, v)
            y += 2.05f * u
            if (y > r.bottom - 0.8f * u) break
        }
    }

    private fun ellipsize(t: String, p: Paint, maxW: Float): String {
        if (p.measureText(t) <= maxW) return t
        var s = t
        while (s.length > 1 && p.measureText("$s…") > maxW) s = s.dropLast(1)
        return "$s…"
    }

    /** Small helper used by the UI to tint live values. */
    fun colorInt(rssi: Double, lo: Int = -90, hi: Int = -30): Int = Color.rgb(0, 0, 0) or HeatField.colorFor(rssi, lo, hi)

    @Suppress("unused")
    private fun clamp(v: Float, a: Float, b: Float) = min(b, max(a, v))
}
