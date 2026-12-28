package com.marquis.wifitest.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** App minimized / screen off / phone call: Android hides SSID, BSSID and network ID, but Wi-Fi is still connected. */
class LinkStateTest {
    private val masked = "02:00:00:00:00:00"
    private val ont5 = "a4:c6:4f:12:ad:ed"; private val ont24 = "a4:c6:4f:12:ad:e9"
    private val t0 = 1_700_000_000_000L

    @Test fun maskedIdentityIsNotADisconnect() {
        assertEquals(LinkState.UP, LinkState.of(true, "COMPLETED", ont5, 5180, true))
        assertEquals(LinkState.UP_HIDDEN, LinkState.of(true, "COMPLETED", masked, 5180, true))
        assertEquals(LinkState.UP_HIDDEN, LinkState.of(true, "COMPLETED", null, -1, true))
        assertTrue(LinkState.UP_HIDDEN.connected)
    }

    @Test fun realDisconnectsStayDisconnects() {
        assertEquals(LinkState.DOWN, LinkState.of(true, "DISCONNECTED", masked, -1, false))
        assertEquals(LinkState.DOWN, LinkState.of(true, "SCANNING", null, -1, true))        // onLost can arrive a little later
        assertEquals(LinkState.DOWN, LinkState.of(true, "COMPLETED", masked, -1, false))
        assertEquals(LinkState.DOWN, LinkState.of(false, "COMPLETED", ont5, 5180, true))    // radio just switched off
        assertEquals(LinkState.DOWN, LinkState.of(true, null, null, 0, false))
        assertFalse(LinkState.DOWN.connected)
    }

    private fun up(sec: Int, b: String, f: Int = 5180) = UxSample(t0 + sec * 1000L, true, b, "lab", f, Ux.channelOf(f), -50, call = true)
    private fun hidden(sec: Int) = UxSample(t0 + sec * 1000L, true, "", "", 5180, 36, -50, call = true, hidden = true, screenOn = false)
    private fun down(sec: Int) = UxSample(t0 + sec * 1000L, false, call = true)
    private fun detect(s: List<UxSample>) = SteeringDetector(ApNamer(mapOf(ont5 to "ONT")), UxConfig()).let { d -> s.flatMap { d.onSample(it) } }
        .filter { it.type != UxEventType.CALL_START }

    @Test fun backgroundStretchGivesNoEvent() {
        assertTrue(detect((0..9).map { up(it, ont5) } + (10..70).map { hidden(it) } + (71..80).map { up(it, ont5) }).isEmpty())
    }

    @Test fun steerWhileHiddenIsReportedWithoutAFalseGap() {
        val ev = detect((0..9).map { up(it, ont5) } + (10..70).map { hidden(it) } + up(71, ont24, 2437))
        assertEquals(listOf(UxEventType.BAND_STEER), ev.map { it.type })
        assertTrue(ev[0].timeUnknown); assertFalse(ev[0].viaDisconnect); assertNull(ev[0].handoverMs)
        val probes = (0..400).map { UxProbe(t0 + it * 200L, if (it in 350..360) null else 3f) }
        val e = UxAnalyzer.enrich(ev[0], probes, emptyList(), UxConfig())
        assertEquals("INFO", e.grade); assertNull(e.interruptMs)
        assertEquals("INFO", MeshEvents.gradeSteer(MeshEvents.fromUx(ev[0])!!, probes, 200).grade)
    }

    @Test fun realDropWhileHiddenIsStillReported() {
        val ev = detect(listOf(up(0, ont5), hidden(1), hidden(2)) + (3..6).map { down(it) } + (7..9).map { hidden(it) } + up(10, ont5))
        assertEquals(listOf(UxEventType.DISCONNECT, UxEventType.RECONNECT), ev.map { it.type })
        assertEquals(t0 + 3000, ev[0].t)
        assertEquals(t0 + 7000, ev[1].t)                       // link came back at 7 s, not when the BSSID became visible
    }

    @Test fun twoDropsWhileHiddenAreTwoEvents() {
        val ev = detect(listOf(up(0, ont5)) + (1..3).map { down(it) } + listOf(hidden(4), hidden(5)) + (6..9).map { down(it) })
        assertEquals(listOf(t0 + 1000, t0 + 6000), ev.filter { it.type == UxEventType.DISCONNECT }.map { it.t })
    }

    @Test fun hiddenRunIsInconclusiveNotFail() {
        fun sum(s: List<UxSample>) = UxAnalyzer.summarize(UxRun("r", UxCases.byId("ONT_MESH_1"), UxConfig(caseId = "ONT_MESH_1"), samples = s, startedAt = t0, endedAt = t0 + 60_000))
        assertEquals("FAIL", sum((0..60).map { up(it, ont5) }).verdict)
        val h = sum((0..9).map { up(it, ont5) } + (10..60).map { hidden(it) })
        assertEquals("INCONCLUSIVE", h.verdict)
        assertTrue(h.observations.any { it.startsWith("Android hid the AP name") } && h.observations.any { it.startsWith("The screen was off") })
        assertEquals(0, h.drops)
    }

    @Test fun meshRunInBackgroundPasses() {
        val s = (0..60).map { if (it < 10) MeshSample(t0 + it * 1000L, true, ont5, 5180, 36, -50) else MeshSample(t0 + it * 1000L, true, "", 5180, 36, -85, hidden = true) }
        val run = MeshRun("M", MeshConfig(), samples = s, apNames = mapOf(ont5 to "ONT"))
        val sum = MeshAnalyzer.summarize(run, emptyList(), emptyList(), VideoKpi(), emptyList())
        assertEquals("PASS", sum.verdict)
        assertEquals(listOf("ONT 5G"), sum.nodeShare.map { it.first })
        assertTrue(sum.observations.none { it.startsWith("Sticky") })
        assertEquals("Yes", MeshExport.samplesCsv(run).trim().lines().last().split(",").let { it[it.size - 2] })
    }
}
