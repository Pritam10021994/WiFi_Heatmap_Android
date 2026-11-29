package com.marquis.wifiheatmap.floorplan

import com.marquis.wifiheatmap.data.DoorFeature
import com.marquis.wifiheatmap.data.FloorPlanAnalysis
import com.marquis.wifiheatmap.data.NPoint
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Binary model of the floor plan at analysis resolution.
 * wall[i] = structural wall pixel (thin furniture / text / dimension lines removed).
 * interior[i] = inside the building envelope (door gaps sealed before flood fill).
 */
class PlanGeometry(
    val w: Int,
    val h: Int,
    val wall: BooleanArray,
    val interior: BooleanArray,
    val thickness: Float,
) {
    fun isWall(x: Int, y: Int): Boolean = x in 0 until w && y in 0 until h && wall[y * w + x]
    fun isInterior(x: Int, y: Int): Boolean = x in 0 until w && y in 0 until h && interior[y * w + x]

    /** Number of wall crossings on the straight line between two normalised points. */
    fun wallsBetween(ax: Float, ay: Float, bx: Float, by: Float): Int {
        val x0 = ax * (w - 1); val y0 = ay * (h - 1)
        val x1 = bx * (w - 1); val y1 = by * (h - 1)
        val len = hypot(x1 - x0, y1 - y0)
        val steps = max(1, len.roundToInt())
        var inWall = false
        var count = 0
        for (s in 0..steps) {
            val t = s.toFloat() / steps
            val x = (x0 + (x1 - x0) * t).roundToInt()
            val y = (y0 + (y1 - y0) * t).roundToInt()
            val wv = isWall(x, y)
            if (wv && !inWall) count++
            inWall = wv
        }
        return count
    }
}

data class SnapResult(val point: NPoint, val kind: String) // "corner" | "wall" | "free"

object FloorPlanAnalyzer {

    const val ANALYSIS_MAX_DIM = 640

    /** Pure-Kotlin analysis on ARGB pixels already scaled to analysis resolution. */
    fun analyzePixels(px: IntArray, w: Int, h: Int, scale: Float): Pair<FloorPlanAnalysis, PlanGeometry> {
        // 1) grayscale (transparent → white)
        val gray = IntArray(w * h)
        val chroma = IntArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val a = (c ushr 24) and 0xff
            val r = (c shr 16) and 0xff
            val g = (c shr 8) and 0xff
            val b = c and 0xff
            val lum = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
            gray[i] = (lum * a + 255 * (255 - a)) / 255
            chroma[i] = (max(r, max(g, b)) - min(r, min(g, b))) * a / 255
        }

        // 2) Otsu threshold → dark = ink
        // walls are dark and (nearly) neutral grey; coloured fills / existing heat colours are ignored
        val thr = otsu(gray).coerceIn(40, 125)
        var dark = BooleanArray(w * h) { gray[it] < thr && chroma[it] < 70 }
        if (dark.count { it } > w * h / 2) dark = BooleanArray(w * h) { !dark[it] } // dark-background drawing

        // 3) estimate wall thickness from run lengths and open the mask to drop thin lines
        val t = estimateThickness(dark, w, h)
        val r = max(1, (t * 0.35f).toInt())
        var wall = dilate(erode(dark, w, h, r), w, h, r)
        val darkCount = dark.count { it }
        if (darkCount > 0 && wall.count { it } < darkCount * 0.15) wall = dark

        val maxDim = max(w, h)
        val dMin = max(3f, maxDim * 0.025f)
        val dMax = maxDim * 0.14f

        // 4) interior: seal openings, flood-fill outside from the border
        val rSeal = max(1, (dMax / 2).toInt())
        val exterior = exteriorMask(wall, w, h, rSeal)
        var interior = BooleanArray(w * h) { !exterior[it] && !wall[it] }
        if (interior.count { it } < w * h * 0.12) {
            // envelope not closed (photo, tinted walls, screenshot…): fall back to the walls' bounding box
            var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
            for (i in wall.indices) if (wall[i]) {
                val x = i % w; val y = i / w
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
            }
            if (x1 - x0 < w / 4 || y1 - y0 < h / 4) { x0 = 0; y0 = 0; x1 = w - 1; y1 = h - 1 }
            interior = BooleanArray(w * h) { i -> !wall[i] && i % w in x0..x1 && i / w in y0..y1 }
        }

        val geom = PlanGeometry(w, h, wall, interior, t)

        // 5) corners via Harris response on the wall mask
        val corners = harrisCorners(wall, w, h, nmsRadius = max(6, maxDim / 40), maxCorners = 80)
            .map { NPoint(it.first / (w - 1f), it.second / (h - 1f)) }

        // 6) doors & gates = short gaps inside straight wall runs
        val doors = detectDoors(geom, dMin, dMax)

        return FloorPlanAnalysis(
            corners = corners,
            doors = doors,
            wallThicknessPx = t / scale,
            analysedWidth = w,
            analysedHeight = h,
        ) to geom
    }

    // ---------------------------------------------------------------- helpers

    private fun otsu(gray: IntArray): Int {
        val hist = IntArray(256)
        gray.forEach { hist[it.coerceIn(0, 255)]++ }
        val total = gray.size.toDouble()
        var sum = 0.0
        for (i in 0..255) sum += i * hist[i]
        var sumB = 0.0; var wB = 0.0; var best = 0.0; var thr = 128
        for (i in 0..255) {
            wB += hist[i]
            if (wB == 0.0) continue
            val wF = total - wB
            if (wF == 0.0) break
            sumB += i * hist[i]
            val mB = sumB / wB
            val mF = (sum - sumB) / wF
            val between = wB * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; thr = i }
        }
        return thr
    }

    /** Dominant stroke width: smoothed mode of min(horizontal run, vertical run) over ink pixels (≥ 2 px). */
    private fun estimateThickness(m: BooleanArray, w: Int, h: Int): Float {
        val hr = IntArray(w * h)
        val vr = IntArray(w * h)
        for (y in 0 until h) {
            var x = 0
            while (x < w) {
                if (!m[y * w + x]) { x++; continue }
                var e = x
                while (e < w && m[y * w + e]) e++
                for (k in x until e) hr[y * w + k] = e - x
                x = e
            }
        }
        for (x in 0 until w) {
            var y = 0
            while (y < h) {
                if (!m[y * w + x]) { y++; continue }
                var e = y
                while (e < h && m[e * w + x]) e++
                for (k in y until e) vr[k * w + x] = e - y
                y = e
            }
        }
        val hist = IntArray(42)
        for (i in m.indices) if (m[i]) hist[min(41, min(hr[i], vr[i]))]++
        var best = 3; var bestV = -1
        for (k in 2..40) {
            val v = hist[k - 1] + 2 * hist[k] + hist[k + 1]
            if (v > bestV) { bestV = v; best = k }
        }
        return if (bestV <= 0) 3f else best.toFloat()
    }

    private fun integral(m: BooleanArray, w: Int, h: Int): IntArray {
        val s = IntArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0
            for (x in 0 until w) {
                if (m[y * w + x]) row++
                s[(y + 1) * (w + 1) + (x + 1)] = s[y * (w + 1) + (x + 1)] + row
            }
        }
        return s
    }

    private fun boxCount(s: IntArray, w: Int, h: Int, x: Int, y: Int, r: Int): Pair<Int, Int> {
        val x0 = max(0, x - r); val y0 = max(0, y - r)
        val x1 = min(w - 1, x + r); val y1 = min(h - 1, y + r)
        val W = w + 1
        val c = s[(y1 + 1) * W + (x1 + 1)] - s[y0 * W + (x1 + 1)] - s[(y1 + 1) * W + x0] + s[y0 * W + x0]
        return c to (x1 - x0 + 1) * (y1 - y0 + 1)
    }

    fun erode(m: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val s = integral(m, w, h)
        return BooleanArray(w * h) { i -> m[i] && boxCount(s, w, h, i % w, i / w, r).let { it.first == it.second } }
    }

    fun dilate(m: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val s = integral(m, w, h)
        return BooleanArray(w * h) { i -> m[i] || boxCount(s, w, h, i % w, i / w, r).first > 0 }
    }

    /**
     * Outside of the building: pad the image, seal door gaps by dilating walls by [rSeal],
     * flood-fill from the border, then grow the result back by rSeal without crossing walls.
     */
    private fun exteriorMask(wall: BooleanArray, w: Int, h: Int, rSeal: Int): BooleanArray {
        val p = rSeal + 2
        val pw = w + 2 * p; val ph = h + 2 * p
        val padded = BooleanArray(pw * ph)
        for (y in 0 until h) for (x in 0 until w) padded[(y + p) * pw + x + p] = wall[y * w + x]
        val sealed = dilate(padded, pw, ph, rSeal)
        val ext = floodFromBorder(sealed, pw, ph)
        // geodesic growth back towards the walls (rSeal steps, never through wall pixels)
        val dist = IntArray(pw * ph) { if (ext[it]) 0 else -1 }
        val queue = IntArray(pw * ph)
        var qh = 0; var qt = 0
        for (i in ext.indices) if (ext[i]) queue[qt++] = i
        while (qh < qt) {
            val i = queue[qh++]
            val d = dist[i]
            if (d >= rSeal) continue
            val x = i % pw; val y = i / pw
            val nbrs = intArrayOf(if (x > 0) i - 1 else -1, if (x < pw - 1) i + 1 else -1, if (y > 0) i - pw else -1, if (y < ph - 1) i + pw else -1)
            for (n in nbrs) if (n >= 0 && dist[n] < 0 && !padded[n]) { dist[n] = d + 1; queue[qt++] = n }
        }
        return BooleanArray(w * h) { i -> dist[(i / w + p) * pw + (i % w) + p] >= 0 }
    }

    private fun floodFromBorder(block: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var sp = 0
        fun push(i: Int) { if (!block[i] && !out[i]) { out[i] = true; stack[sp++] = i } }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w; val y = i / w
            if (x > 0) push(i - 1)
            if (x < w - 1) push(i + 1)
            if (y > 0) push(i - w)
            if (y < h - 1) push(i + w)
        }
        return out
    }

    private fun harrisCorners(m: BooleanArray, w: Int, h: Int, nmsRadius: Int, maxCorners: Int): List<Pair<Int, Int>> {
        // smooth binary mask a little
        val f = FloatArray(w * h) { if (m[it]) 1f else 0f }
        val sm = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            var acc = 0f
            for (dy in -1..1) for (dx in -1..1) acc += f[(y + dy) * w + x + dx]
            sm[y * w + x] = acc / 9f
        }
        val ixx = FloatArray(w * h); val iyy = FloatArray(w * h); val ixy = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = (sm[i - w + 1] + 2 * sm[i + 1] + sm[i + w + 1]) - (sm[i - w - 1] + 2 * sm[i - 1] + sm[i + w - 1])
            val gy = (sm[i + w - 1] + 2 * sm[i + w] + sm[i + w + 1]) - (sm[i - w - 1] + 2 * sm[i - w] + sm[i - w + 1])
            ixx[i] = gx * gx; iyy[i] = gy * gy; ixy[i] = gx * gy
        }
        val rad = 2
        val resp = FloatArray(w * h)
        var maxR = 0f
        for (y in rad until h - rad) for (x in rad until w - rad) {
            var a = 0f; var b = 0f; var c = 0f
            for (dy in -rad..rad) for (dx in -rad..rad) {
                val j = (y + dy) * w + x + dx
                a += ixx[j]; b += iyy[j]; c += ixy[j]
            }
            val rr = a * b - c * c - 0.05f * (a + b) * (a + b)
            resp[y * w + x] = rr
            if (rr > maxR) maxR = rr
        }
        if (maxR <= 0f) return emptyList()
        val cand = ArrayList<Triple<Int, Int, Float>>()
        val thr = maxR * 0.08f
        for (y in rad until h - rad) for (x in rad until w - rad) {
            val v = resp[y * w + x]
            if (v < thr) continue
            var isMax = true
            loop@ for (dy in -2..2) for (dx in -2..2) {
                if (resp[(y + dy) * w + x + dx] > v) { isMax = false; break@loop }
            }
            if (isMax) cand += Triple(x, y, v)
        }
        cand.sortByDescending { it.third }
        val out = ArrayList<Pair<Int, Int>>()
        for (c in cand) {
            if (out.size >= maxCorners) break
            if (out.none { abs(it.first - c.first) <= nmsRadius && abs(it.second - c.second) <= nmsRadius }) {
                out += c.first to c.second
            }
        }
        return out
    }

    private data class Seg(val line: Int, val a: Int, val b: Int)

    private fun detectDoors(g: PlanGeometry, dMin: Float, dMax: Float): List<DoorFeature> {
        val w = g.w; val h = g.h
        val t = g.thickness
        val minFlank = max(2f * t, max(g.w, g.h) * 0.02f)
        val doors = ArrayList<DoorFeature>()

        fun scan(horizontal: Boolean) {
            val lines = if (horizontal) h else w
            val len = if (horizontal) w else h
            val segs = ArrayList<Seg>()
            for (l in 0 until lines) {
                // wall runs along this line
                val runs = ArrayList<IntArray>()
                var i = 0
                while (i < len) {
                    val wv = if (horizontal) g.wall[l * w + i] else g.wall[i * w + l]
                    if (!wv) { i++; continue }
                    var e = i
                    while (e < len && (if (horizontal) g.wall[l * w + e] else g.wall[e * w + l])) e++
                    runs += intArrayOf(i, e - 1)
                    i = e
                }
                for (k in 0 until runs.size - 1) {
                    val A = runs[k]; val B = runs[k + 1]
                    val gap = B[0] - A[1] - 1
                    val la = A[1] - A[0] + 1
                    val lb = B[1] - B[0] + 1
                    if (gap >= dMin && gap <= dMax && la >= minFlank && lb >= minFlank) segs += Seg(l, A[1] + 1, B[0] - 1)
                }
            }
            // cluster consecutive lines with nearly identical gaps
            val used = BooleanArray(segs.size)
            for (s in segs.indices) {
                if (used[s]) continue
                used[s] = true
                val cluster = arrayListOf(segs[s])
                var last = segs[s]
                for (k in s + 1 until segs.size) {
                    if (used[k]) continue
                    val c = segs[k]
                    if (c.line > last.line + 2) break
                    if (c.line > last.line && abs(c.a - last.a) <= 3 && abs(c.b - last.b) <= 3) {
                        cluster += c; used[k] = true; last = c
                    }
                }
                val span = cluster.last().line - cluster.first().line + 1
                if (span < max(2f, t * 0.5f) || span > t * 2.5f + 4) continue
                val mid = (cluster.first().line + cluster.last().line) / 2f
                val a = cluster.map { it.a }.average().toFloat()
                val b = cluster.map { it.b }.average().toFloat()
                val center = (a + b) / 2f
                val gate = if (horizontal) {
                    rayEscapes(g, center.roundToInt(), (mid - t - 2).roundToInt(), 0, -1) ||
                        rayEscapes(g, center.roundToInt(), (mid + t + 2).roundToInt(), 0, 1)
                } else {
                    rayEscapes(g, (mid - t - 2).roundToInt(), center.roundToInt(), -1, 0) ||
                        rayEscapes(g, (mid + t + 2).roundToInt(), center.roundToInt(), 1, 0)
                }
                val p1 = if (horizontal) NPoint(a / (w - 1), mid / (h - 1)) else NPoint(mid / (w - 1), a / (h - 1))
                val p2 = if (horizontal) NPoint(b / (w - 1), mid / (h - 1)) else NPoint(mid / (w - 1), b / (h - 1))
                doors += DoorFeature(p1, p2, gate)
            }
        }
        scan(true)
        scan(false)

        // de-duplicate overlapping detections
        val out = ArrayList<DoorFeature>()
        val minSep = dMin / max(w, h)
        for (d in doors) {
            val cx = (d.a.x + d.b.x) / 2; val cy = (d.a.y + d.b.y) / 2
            if (out.none { o -> hypot((o.a.x + o.b.x) / 2 - cx, (o.a.y + o.b.y) / 2 - cy) < minSep * 1.5f }) out += d
        }
        return out.take(40)
    }

    /** True when a ray from (x,y) reaches the image border without hitting a wall → outside opening. */
    private fun rayEscapes(g: PlanGeometry, x0: Int, y0: Int, dx: Int, dy: Int): Boolean {
        var x = x0; var y = y0
        while (x in 0 until g.w && y in 0 until g.h) {
            if (g.wall[y * g.w + x]) return false
            x += dx; y += dy
        }
        return true
    }

    // ------------------------------------------------------------ interaction

    /** Snap a tap to the nearest corner (preferred) or wall pixel – ONT goes on a wall or corner. */
    fun snapToWall(p: NPoint, g: PlanGeometry, corners: List<NPoint>): SnapResult {
        val maxDim = max(g.w, g.h).toFloat()
        val cornerR = 0.05f
        val best = corners.minByOrNull { hypot((it.x - p.x) * g.w, (it.y - p.y) * g.h) }
        if (best != null && hypot((best.x - p.x) * g.w, (best.y - p.y) * g.h) <= cornerR * maxDim) {
            return SnapResult(best, "corner")
        }
        val cx = (p.x * (g.w - 1)).roundToInt(); val cy = (p.y * (g.h - 1)).roundToInt()
        val R = (0.08f * maxDim).roundToInt()
        var bx = -1; var by = -1; var bd = Float.MAX_VALUE
        for (y in max(0, cy - R)..min(g.h - 1, cy + R)) for (x in max(0, cx - R)..min(g.w - 1, cx + R)) {
            if (!g.wall[y * g.w + x]) continue
            val d = ((x - cx) * (x - cx) + (y - cy) * (y - cy)).toFloat()
            if (d < bd) { bd = d; bx = x; by = y }
        }
        return if (bx >= 0) SnapResult(NPoint(bx / (g.w - 1f), by / (g.h - 1f)), "wall")
        else SnapResult(p, "free")
    }

    /** Evenly spread [n] measurement points across the interior, ordered as a serpentine walk. */
    fun autoPlace(g: PlanGeometry, n: Int): List<NPoint> {
        val target = n.coerceIn(1, 50)
        val area = g.interior.count { it }.coerceAtLeast(1)
        var spacing = sqrt(area.toFloat() / target)
        var pts: List<NPoint> = emptyList()
        repeat(12) {
            val rows = ArrayList<List<NPoint>>()
            var y = spacing / 2
            var rowIdx = 0
            while (y < g.h) {
                val row = ArrayList<NPoint>()
                var x = spacing / 2
                while (x < g.w) {
                    val xi = x.roundToInt(); val yi = y.roundToInt()
                    if (g.isInterior(xi, yi) && clearOfWalls(g, xi, yi, (g.thickness * 1.5f).roundToInt())) {
                        row += NPoint(xi / (g.w - 1f), yi / (g.h - 1f))
                    }
                    x += spacing
                }
                rows += if (rowIdx % 2 == 0) row else row.reversed()
                rowIdx++
                y += spacing
            }
            pts = rows.flatten()
            if (pts.size in (target * 0.85).toInt()..target) return pts
            spacing *= if (pts.size > target) 1.08f else 0.92f
        }
        return pts.take(target)
    }

    private fun clearOfWalls(g: PlanGeometry, x: Int, y: Int, r: Int): Boolean {
        for (dy in -r..r step max(1, r / 2)) for (dx in -r..r step max(1, r / 2)) if (g.isWall(x + dx, y + dy)) return false
        return true
    }
}
