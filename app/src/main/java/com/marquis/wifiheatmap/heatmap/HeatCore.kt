package com.marquis.wifiheatmap.heatmap

import com.marquis.wifiheatmap.data.NPoint
import com.marquis.wifiheatmap.floorplan.PlanGeometry
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One measured value at a normalised position. */
data class HeatSample(val pos: NPoint, val rssi: Double)

/**
 * Coverage field = physical path-loss model anchored at the ONT
 *   RSSI(d) = A − 10·n·log10(d) − W·(walls crossed)
 * fitted to the survey by ridge-regularised least squares, plus an
 * inverse-distance-weighted correction of the residuals so the map honours
 * every measured point exactly. Pure Kotlin – no Android dependencies.
 */
class HeatField(
    private val samples: List<HeatSample>,
    private val ont: NPoint?,
    private val geom: PlanGeometry?,
    planWidth: Int,
    planHeight: Int,
    /** false → pure IDW (used for throughput, which does not follow a log-distance law). */
    physicalModel: Boolean = true,
) {
    // aspect-correct unit space: longest side = 1
    private val sx: Double = planWidth.toDouble() / max(planWidth, planHeight)
    private val sy: Double = planHeight.toDouble() / max(planWidth, planHeight)

    private val meanRssi: Double = samples.map { it.rssi }.average().let { if (it.isNaN()) -70.0 else it }

    var a = -40.0; private set
    var b = 30.0; private set          // = 10·n
    var wallDb = 4.0; private set
    var useModel = false; private set
    private val residuals: DoubleArray
    val radius: Double                 // coverage blob radius in unit space

    val pathLossExponent: Double get() = b / 10.0

    init {
        useModel = physicalModel && ont != null && samples.size >= 3
        if (useModel) fit()
        residuals = DoubleArray(samples.size) { samples[it].rssi - model(samples[it].pos) }
        radius = blobRadius()
    }

    private fun dist(p: NPoint, q: NPoint): Double = hypot((p.x - q.x) * sx, (p.y - q.y) * sy)

    private fun walls(p: NPoint): Int = if (geom != null && ont != null) geom.wallsBetween(ont.x, ont.y, p.x, p.y) else 0

    private fun logD(p: NPoint): Double = log10(max(dist(p, ont!!), 0.015))

    fun model(p: NPoint, wallCount: Int? = null): Double {
        if (!useModel) return meanRssi
        return a - b * logD(p) - wallDb * (wallCount ?: walls(p))
    }

    private fun fit() {
        // unknowns β = [A, b, W]; row = [1, −L, −walls]; ridge priors on b (30) and W (4)
        val m = Array(3) { DoubleArray(3) }
        val v = DoubleArray(3)
        for (s in samples) {
            val row = doubleArrayOf(1.0, -logD(s.pos), -walls(s.pos).toDouble())
            for (i in 0..2) {
                v[i] += row[i] * s.rssi
                for (j in 0..2) m[i][j] += row[i] * row[j]
            }
        }
        val lamB = 0.6; val lamW = 1.5
        m[0][0] += 1e-6
        m[1][1] += lamB; v[1] += lamB * 30.0
        m[2][2] += lamW; v[2] += lamW * 4.0
        val sol = solve3(m, v) ?: return
        b = sol[1].coerceIn(15.0, 50.0)
        wallDb = sol[2].coerceIn(0.0, 12.0)
        // re-estimate intercept with clamped slope terms
        a = samples.map { it.rssi + b * logD(it.pos) + wallDb * walls(it.pos) }.average()
    }

    private fun solve3(m: Array<DoubleArray>, v: DoubleArray): DoubleArray? {
        val a = Array(3) { i -> doubleArrayOf(m[i][0], m[i][1], m[i][2], v[i]) }
        for (c in 0..2) {
            var p = c
            for (r in c + 1..2) if (kotlin.math.abs(a[r][c]) > kotlin.math.abs(a[p][c])) p = r
            if (kotlin.math.abs(a[p][c]) < 1e-12) return null
            val t = a[c]; a[c] = a[p]; a[p] = t
            for (r in 0..2) if (r != c) {
                val f = a[r][c] / a[c][c]
                for (k in c..3) a[r][k] -= f * a[c][k]
            }
        }
        return DoubleArray(3) { a[it][3] / a[it][it] }
    }

    private fun blobRadius(): Double {
        if (samples.size < 2) return 0.25
        val nn = samples.map { s -> samples.filter { it !== s }.minOf { dist(it.pos, s.pos) } }.sorted()
        val median = nn[nn.size / 2]
        return (median * 1.9).coerceIn(0.07, 0.30)
    }

    /** Predicted RSSI at p. */
    fun valueAt(p: NPoint, wallCount: Int? = null): Double {
        val base = model(p, wallCount)
        if (samples.isEmpty()) return base
        var num = 0.0; var den = 0.0
        for (i in samples.indices) {
            val d = dist(samples[i].pos, p)
            if (d < 1e-4) return samples[i].rssi
            val w = 1.0 / (d * d)
            num += w * residuals[i]; den += w
        }
        val w0 = 1.0 / (radius * radius * 4)   // fade correction towards the model far from samples
        return base + num / (den + w0)
    }

    /** 0..1 – how much of the heat colour to show at p (rounded blobs around samples & ONT). */
    fun coverageAlpha(p: NPoint): Double {
        var d = Double.MAX_VALUE
        for (s in samples) d = min(d, dist(s.pos, p))
        if (ont != null) d = min(d, dist(ont, p) * 1.15)
        val inner = radius * 0.72
        return when {
            d <= inner -> 1.0
            d >= radius -> 0.0
            else -> { val t = (d - inner) / (radius - inner); 1 - t * t * (3 - 2 * t) }
        }
    }

    /** Field sampled on a grid; walls counted once per cell. */
    fun grid(gw: Int, gh: Int): Pair<DoubleArray, DoubleArray> {
        val v = DoubleArray(gw * gh)
        val al = DoubleArray(gw * gh)
        for (y in 0 until gh) for (x in 0 until gw) {
            val p = NPoint((x + 0.5f) / gw, (y + 0.5f) / gh)
            v[y * gw + x] = valueAt(p)
            al[y * gw + x] = coverageAlpha(p)
        }
        // two light 3×3 box passes hide the stair-steps of the discrete wall count
        repeat(2) {
            val c = v.copyOf()
            for (y in 0 until gh) for (x in 0 until gw) {
                var s = 0.0; var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx; val yy = y + dy
                    if (xx in 0 until gw && yy in 0 until gh) { s += c[yy * gw + xx]; n++ }
                }
                v[y * gw + x] = s / n
            }
        }
        return v to al
    }

    companion object {
        /** Linear "nice" scale for throughput (Mbps): multiples of 10, at least 20 wide, never below 0. */
        fun autoScaleLinear(values: List<Double>): Pair<Int, Int> {
            if (values.isEmpty()) return 0 to 100
            var lo = (floor(values.min() / 10.0).toInt() * 10).coerceAtLeast(0)
            var hi = ceil(values.max() / 10.0).toInt() * 10
            if (hi - lo < 20) { hi = lo + 20 }
            return lo to hi
        }

        /** Data-driven scale like the reference heatmap (e.g. −60…−36 dBm), at least 12 dB wide. */
        fun autoScale(values: List<Double>): Pair<Int, Int> {
            if (values.isEmpty()) return -90 to -30
            var lo = floor(values.min() / 2.0).toInt() * 2 - 2
            var hi = ceil(values.max() / 2.0).toInt() * 2
            if (hi - lo < 12) { val mid = (hi + lo) / 2; lo = mid - 6; hi = mid + 6 }
            return lo.coerceAtLeast(-100) to hi.coerceAtMost(-20)
        }

        /** Strong = red, weak = blue (same convention as the reference image). */
        private val stops = doubleArrayOf(0.0, 0.22, 0.45, 0.65, 0.82, 1.0)
        private val colors = intArrayOf(0x3B4BDB, 0x34A4F0, 0x3DD68C, 0xE9E23C, 0xF59A3A, 0xEF4B4B)

        fun colorFor(rssi: Double, lo: Int, hi: Int): Int {
            val t = ((rssi - lo) / (hi - lo).toDouble()).coerceIn(0.0, 1.0)
            var i = 0
            while (i < stops.size - 2 && t > stops[i + 1]) i++
            val f = ((t - stops[i]) / (stops[i + 1] - stops[i])).coerceIn(0.0, 1.0)
            val c0 = colors[i]; val c1 = colors[i + 1]
            fun ch(c: Int, s: Int) = (c shr s) and 0xff
            val r = (ch(c0, 16) + (ch(c1, 16) - ch(c0, 16)) * f).toInt()
            val g = (ch(c0, 8) + (ch(c1, 8) - ch(c0, 8)) * f).toInt()
            val b = (ch(c0, 0) + (ch(c1, 0) - ch(c0, 0)) * f).toInt()
            return (r shl 16) or (g shl 8) or b
        }

        fun coveragePct(values: DoubleArray, mask: BooleanArray, threshold: Double): Double {
            var n = 0; var ok = 0
            for (i in values.indices) if (mask[i]) { n++; if (values[i] >= threshold) ok++ }
            return if (n == 0) 0.0 else ok * 100.0 / n
        }

        fun std(v: List<Double>): Double {
            if (v.isEmpty()) return 0.0
            val m = v.average(); return sqrt(v.sumOf { (it - m) * (it - m) } / v.size)
        }
    }
}
