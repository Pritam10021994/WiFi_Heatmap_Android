package com.marquis.wifitest.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshTest {
    private val t0 = 1_700_000_000_000L

    @Test fun rssiZones() {
        val c = MeshConfig()
        assertEquals(RssiZone.GOOD, RssiZone.of(-45, c))
        assertEquals(RssiZone.GOOD, RssiZone.of(-60, c))
        assertEquals(RssiZone.MODERATE, RssiZone.of(-61, c))
        assertEquals(RssiZone.POOR, RssiZone.of(-75, c))
        assertEquals(RssiZone.BAD, RssiZone.of(-81, c))
        assertEquals(RssiZone.NONE, RssiZone.of(0, c))
        assertEquals("blue", RssiZone.GOOD.color)
        assertEquals("red", RssiZone.BAD.color)
    }

    @Test fun pingKpiAndMos() {
        val probes = listOf(10f, 12f, 30f, null, 11f, 13f).mapIndexed { i, r -> UxProbe(t0 + i * 1000L, r) }
        val k = MeshKpi.ping(probes)
        assertEquals(6, k.sent); assertEquals(1, k.lost)
        assertEquals(16.7, k.lossPct, 0.05)
        assertEquals(15.2, k.avgMs!!, 0.05)
        // |12-10| + |30-12| + |11-30| + |13-11| = 41 → / 4
        assertEquals(10.3, k.jitterMs!!, 0.05)
        // clean link ≈ 4.4, 100 % loss = 1
        assertTrue(MeshKpi.mos(20.0, 2.0, 0.0)!! > 4.3)
        assertEquals(1.0, MeshKpi.mos(null, null, 100.0)!!, 0.001)
        assertTrue(MeshKpi.mos(300.0, 40.0, 5.0)!! < 3.6)
    }

    @Test fun pingFailOpensAfter20sAndClosesWithDuration() {
        val d = PingFailDetector(MeshEventType.INTERNET_PING_FAIL, "8.8.8.8", 20_000)
        assertNull(d.onProbe(UxProbe(t0, 12f)))
        var opened: MeshEvent? = null
        var t = t0 + 1000
        while (t <= t0 + 25_000) { d.onProbe(UxProbe(t, null))?.let { opened = it }; t += 1000 }
        assertNotNull(opened); assertEquals(t0 + 1000, opened!!.t); assertTrue(d.active)
        val closed = d.onProbe(UxProbe(t0 + 26_000, 15f))!!
        assertEquals(25_000L, closed.durationMs); assertEquals(opened!!.t, closed.t)
        // a 10 s outage is not a failure
        var any: MeshEvent? = null
        t = t0 + 30_000
        while (t <= t0 + 40_000) { any = d.onProbe(UxProbe(t, null)) ?: any; t += 1000 }
        assertNull(any); assertNull(d.onProbe(UxProbe(t0 + 41_000, 9f)))
    }

    @Test fun videoBufferDetectsLongStall() {
        val v = VideoBuffer(segMs = 2000, startMs = 2000, stallFailMs = 2000)
        v.begin(t0)
        // segments every 1 s for 10 s → playing with a growing buffer
        var t = t0
        for (i in 1..10) { t += 1000; assertNull(v.onSegment(t)) }
        assertTrue(v.playing); assertEquals(1000L, v.startupMs)
        // network dies for 20 s: buffer (≈ 10 s) runs dry, stall > 2 s reported while ongoing
        var ongoing: MeshEvent? = null
        for (i in 1..20) { t += 1000; v.tick(t)?.let { ongoing = it } }
        assertNotNull(ongoing); assertEquals(MeshEventType.VIDEO_STALL, ongoing!!.type); assertNull(ongoing!!.durationMs)
        val end = v.onSegment(t + 500)!!
        assertEquals(ongoing!!.t, end.t)
        assertEquals("BAD", end.grade)
        assertEquals(1, v.longStalls)
        assertTrue(end.durationMs!! in 9000L..11_000L)
    }

    @Test fun shortStallIsOk() {
        val v = VideoBuffer(2000, 2000, 2000); v.begin(t0)
        var t = t0 + 100
        v.onSegment(t)                                   // playing with 2 s
        t += 3000; v.tick(t)                             // dry for 1 s
        val e = v.onSegment(t + 200)!!
        assertEquals("OK", e.grade); assertEquals(0, v.longStalls); assertEquals(1, v.stalls)
    }

    @Test fun steeringMapsAndSummaryFails() {
        val namer = ApNamer(mapOf("aa:00:00:00:00:10" to "ONT", "bb:00:00:00:00:20" to "M1"))
        val det = SteeringDetector(namer, UxConfig())
        val raw = ArrayList<UxEvent>()
        val samples = ArrayList<MeshSample>()
        var t = t0
        while (t < t0 + 60_000) {
            val s = (t - t0) / 1000
            val (b, f, r) = when { s < 20 -> Triple("aa:00:00:00:00:10", 5180, -55); s < 22 -> Triple("", 0, 0); else -> Triple("bb:00:00:00:00:20", 5500, -66) }
            raw += det.onSample(UxSample(t, b.isNotEmpty(), b, "lab", f, Ux.channelOf(f), r))
            samples += MeshSample(t, b.isNotEmpty(), b, f, Ux.channelOf(f), r)
            t += 500
        }
        val ev = raw.mapNotNull { MeshEvents.fromUx(it) }
        val steer = ev.first { it.type == MeshEventType.AP_STEER }
        assertEquals("ONT", steer.fromNode); assertEquals("M1", steer.toNode)
        val gw = (0 until 120).map { UxProbe(t0 + it * 500L, if (it in 39..44) null else 3f) }
        val graded = MeshEvents.gradeSteer(steer, gw, 500)
        assertNotNull(graded.interruptMs)
        val run = MeshRun("MESH-T", MeshConfig(), deviceName = "Pixel", startedAt = t0, endedAt = t0 + 60_000, apNames = namer.all(), samples = samples,
            events = ev.map { if (it === steer) graded else it } + MeshEvent(t0 + 30_000, MeshEventType.INTERNET_PING_FAIL, durationMs = 24_000, grade = "BAD"))
        val sum = MeshAnalyzer.summarize(run, gw, gw, VideoKpi(), listOf(320.0))
        assertEquals("FAIL", sum.verdict)
        assertEquals(1, sum.apSteers); assertEquals(1, sum.pingFailures)
        assertTrue(sum.zoneShare.any { it.first == "Good" } && sum.zoneShare.any { it.first == "Moderate" })
        assertTrue(MeshExport.eventsCsv(run.copy(summary = sum)).contains("Internet ping failure"))
        assertTrue(MeshExport.samplesCsv(run).lines().size > 100)
        assertTrue(MeshEvents.folderName(graded, 3).startsWith("003_AP_STEER_"))
        assertTrue(MeshReport.build(run.copy(summary = sum)).size > 1500)
    }
}
