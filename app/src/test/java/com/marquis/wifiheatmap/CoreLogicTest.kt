package com.marquis.wifiheatmap

import com.marquis.wifiheatmap.data.MeasurementPoint
import com.marquis.wifiheatmap.data.NPoint
import com.marquis.wifiheatmap.data.RssiSample
import com.marquis.wifiheatmap.floorplan.FloorPlanAnalyzer
import com.marquis.wifiheatmap.heatmap.HeatField
import com.marquis.wifiheatmap.heatmap.HeatSample
import com.marquis.wifiheatmap.radio.CaptureEngine
import com.marquis.wifiheatmap.radio.WifiMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max

class CoreLogicTest {

    /** 600×400 plan: outer walls, one interior wall with a door, a gap in the outer wall (main gate). */
    private fun syntheticPlan(): Triple<IntArray, Int, Int> {
        val w = 600; val h = 400
        val px = IntArray(w * h) { -1 } // white
        val black = 0xFF202020.toInt()
        fun rect(x0: Int, y0: Int, x1: Int, y1: Int) { for (y in y0..y1) for (x in x0..x1) px[y * w + x] = black }
        rect(40, 40, 560, 46); rect(40, 354, 560, 360); rect(40, 40, 46, 360); rect(554, 40, 560, 360)
        rect(300, 40, 306, 170); rect(300, 210, 306, 360)            // interior wall with a 40 px door
        for (y in 354..360) for (x in 400..440) px[y * w + x] = -1   // main gate in the bottom wall
        for (x in 80..200) px[120 * w + x] = black                   // thin furniture line – must be ignored
        return Triple(px, w, h)
    }

    @Test fun channelMapping() {
        assertEquals(1, WifiMath.channelOf(2412))
        assertEquals(6, WifiMath.channelOf(2437))
        assertEquals(14, WifiMath.channelOf(2484))
        assertEquals(36, WifiMath.channelOf(5180))
        assertEquals(149, WifiMath.channelOf(5745))
    }

    @Test fun powerMeanIsBelowArithmeticMeanForSpread() {
        val pm = CaptureEngine.powerMeanDbm(listOf(-50, -70))
        assertEquals(-53.0, pm, 0.1)
        assertEquals(-60.0, CaptureEngine.powerMeanDbm(listOf(-60, -60, -60)), 1e-9)
    }

    @Test fun summarizeFlagsRoaming() {
        val samples = (0 until 12).map { RssiSample(it * 1000L, -60 - it % 3, 300, 300, 300, 5180, "AA:BB") }
        val p = CaptureEngine.summarize(MeasurementPoint(1, NPoint(0.5f, 0.5f)), samples, null, ontBssid = "CC:DD")
        assertTrue(p.captured)
        assertEquals(12, p.sampleCount)
        assertEquals(-62, p.minRssi)
        assertEquals(-60, p.maxRssi)
        assertEquals(36, p.channel)
        assertTrue(p.roamed)
    }

    @Test fun hiddenBssidSamplesDoNotHideRoaming() {
        // 7 samples while Android hid the BSSID (app in the background), 5 with the real one
        val samples = (0 until 12).map { RssiSample(it * 1000L, -60, 300, 300, 300, 5180, if (it < 7) "" else "AA:BB") }
        val p = CaptureEngine.summarize(MeasurementPoint(1, NPoint(0.5f, 0.5f)), samples, null, ontBssid = "CC:DD")
        assertEquals("AA:BB", p.bssid)
        assertTrue(p.roamed)
    }

    @Test fun analyzerFindsWallsDoorsGateAndInterior() {
        val (px, w, h) = syntheticPlan()
        val (a, g) = FloorPlanAnalyzer.analyzePixels(px, w, h, 1f)
        assertTrue("corners: ${a.corners.size}", a.corners.size >= 4)
        assertTrue("doors: ${a.doors}", a.doors.any { !it.isGate })
        assertTrue("gates: ${a.doors}", a.doors.any { it.isGate })
        assertTrue(g.isInterior(150, 200))
        assertTrue(!g.isInterior(10, 10))
        assertTrue("thin furniture line removed", !g.isWall(140, 120))
        assertEquals(1, g.wallsBetween(150 / 599f, 100 / 399f, 450 / 599f, 100 / 399f))
    }

    @Test fun ontSnapsToNearestWall() {
        val (px, w, h) = syntheticPlan()
        val (a, g) = FloorPlanAnalyzer.analyzePixels(px, w, h, 1f)
        val snap = FloorPlanAnalyzer.snapToWall(NPoint(60 / 599f, 200 / 399f), g, a.corners)
        assertEquals("wall", snap.kind)
        assertTrue(abs(snap.point.x * 599 - 46) < 6)
    }

    @Test fun autoPlaceStaysInside() {
        val (px, w, h) = syntheticPlan()
        val (_, g) = FloorPlanAnalyzer.analyzePixels(px, w, h, 1f)
        val pts = FloorPlanAnalyzer.autoPlace(g, 20)
        assertTrue("got ${pts.size}", pts.size in 14..20)
        assertTrue(pts.all { g.isInterior((it.x * (w - 1)).toInt(), (it.y * (h - 1)).toInt()) })
    }

    @Test fun heatFieldRecoversPathLossAndHonoursSamples() {
        val ont = NPoint(0.05f, 0.5f)
        val samples = (1..20).map { i ->
            val p = NPoint(0.1f + (i % 5) * 0.18f, 0.1f + (i / 5) * 0.2f)
            val d = hypot((p.x - ont.x).toDouble(), (p.y - ont.y).toDouble())
            HeatSample(p, -40 - 30 * log10(max(d, 0.015)))
        }
        val f = HeatField(samples, ont, null, 1000, 1000)
        assertEquals(3.0, f.pathLossExponent, 0.3)
        samples.forEach { assertEquals(it.rssi, f.valueAt(it.pos), 0.01) }
        assertTrue(f.valueAt(NPoint(0.1f, 0.5f)) > f.valueAt(NPoint(0.95f, 0.5f)))
    }

    @Test fun colourScaleEnds() {
        assertEquals(0x3B4BDB, HeatField.colorFor(-90.0, -90, -30))
        assertEquals(0xEF4B4B, HeatField.colorFor(-30.0, -90, -30))
        val (lo, hi) = HeatField.autoScale(listOf(-58.0, -40.0))
        assertTrue(lo <= -58 && hi >= -40 && hi - lo >= 12)
    }
}
