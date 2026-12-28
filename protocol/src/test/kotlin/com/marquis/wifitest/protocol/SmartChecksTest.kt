package com.marquis.wifitest.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SmartChecksTest {
    private fun ms(v: Long) = v * 1_000_000L

    @Test fun slowReplyIsNotLost() {
        val w = ProbeWindow(1000)
        w.sent(1, 0, ms(0)); w.sent(2, 200, ms(200)); w.sent(3, 400, ms(400))
        w.reply(2, ms(210))
        assertTrue("probe 1 is still open, so nothing may be reported yet", w.drain(ms(500)).isEmpty())
        w.reply(1, ms(700))
        val a = w.drain(ms(700))
        assertEquals(listOf(0L, 200L), a.map { it.t }); assertEquals(700f, a[0].rttMs!!, 0.01f); assertEquals(10f, a[1].rttMs!!, 0.01f)
        val b = w.drain(ms(1400))
        assertEquals(1, b.size); assertEquals(null, b[0].rttMs)
        w.reply(3, ms(1500)); assertTrue(w.drain(ms(1500)).isEmpty())
    }

    @Test fun unsentProbeIsLostAtOnce() {
        val w = ProbeWindow(1000)
        w.sent(1, 0, 0, ok = false); w.reply(1, ms(5))
        assertEquals(listOf<Float?>(null), w.drain(ms(5)).map { it.rttMs })
    }

    @Test fun lateRepliesStillShowAsGap() {
        // replies to the pings of 2.0 - 2.8 s all arrive at 2.9 s: nothing lost, but 0.9 s of silence
        val p = (0 until 40).map { val t = it * 200L; UxProbe(t, if (t in 2000..2800) (2900 - t).toFloat() else 5f) }
        val (gap, lost, _) = UxAnalyzer.interruption(2500, p, 200)
        assertEquals(0, lost); assertTrue("gap $gap", gap!! in 800..900)
        val jitter = (0 until 40).map { UxProbe(it * 200L, if (it % 2 == 0) 5f else 45f) }
        assertEquals(0L, UxAnalyzer.interruption(2500, jitter, 200).first)
    }

    @Test fun powerLossOrShortDrop() {
        assertTrue(PowerLoss.isShortDrop(4_000)); assertFalse(PowerLoss.isShortDrop(45_000))
        assertFalse("old beacon", PowerLoss.provesPowered(10_000, 11_000))
        assertTrue(PowerLoss.provesPowered(10_000, 18_000))
        assertFalse("may be the ONT after its reboot", PowerLoss.provesPowered(10_000, 60_000))
        val ont5 = "a4:c6:4f:12:ad:ed"; val ont24 = "a4:c6:4f:12:ad:e9"
        assertTrue(PowerLoss.isSameOnt("GNX", ont5, "GNX", ont24))
        assertTrue("other band with its own name", PowerLoss.isSameOnt("GNX", ont5, "GNX_2G", ont24))
        assertFalse(PowerLoss.isSameOnt("GNX", ont5, "Office", "36:8b:21:77:10:04"))
        assertTrue("hidden name", PowerLoss.isSameOnt("GNX", ont5, "", ""))
    }

    @Test fun preflight() {
        assertTrue(Preflight.check(Preflight.STEERING, PhoneCheck(rssi = -50)).isEmpty())
        val bad = PhoneCheck(wifiConnected = false, locationOn = false, mobileData = true, vpn = true, batteryPct = 10)
        assertEquals(listOf(CheckFix.WIFI, CheckFix.LOCATION), Preflight.check(Preflight.STEERING, bad).filter { it.blocking }.map { it.fix })
        assertEquals(5, Preflight.check(Preflight.STEERING, bad).size)
        assertEquals(1, Preflight.check(Preflight.CONNECT, PhoneCheck(rssi = -80)).size)
        assertTrue(Preflight.check(Preflight.CONNECT, PhoneCheck(mobileData = true)).isEmpty())
    }

    @Test fun journalSurvivesACutLine() {
        val f = File.createTempFile("journal", ".txt")
        try {
            val j = RunJournal(f)
            j.append(listOf('P' to Proto.json.encodeToString(UxProbe.serializer(), UxProbe(1, 2f)), 'X' to "{}"))
            j.append(listOf('P' to Proto.json.encodeToString(UxProbe.serializer(), UxProbe(3, null))))
            f.appendText("P{\"t\":5,\"rt")
            assertEquals(listOf(1L, 3L), RunJournal.read(f, 'P') { Proto.json.decodeFromString(UxProbe.serializer(), it) }.map { it.t })
            j.delete(); assertFalse(f.exists())
        } finally { f.delete() }
    }

    @Test fun speedBurstPingsAreLeftOut() {
        val probes = (0 until 100).map { UxProbe(it * 1000L, if (it in 40..59) null else 5f) }
        val s0 = MeshRun("M", MeshConfig(), startedAt = 0, endedAt = 100_000)
        fun loss(ev: List<MeshEvent>) = MeshAnalyzer.summarize(s0.copy(events = ev), probes, probes, VideoKpi(), emptyList()).gateway.lossPct
        assertEquals(20.0, loss(emptyList()), 0.01)
        assertEquals(0.0, loss(listOf(MeshEvent(40_000, MeshEventType.THROUGHPUT, endT = 59_000))), 0.01)
    }
}
