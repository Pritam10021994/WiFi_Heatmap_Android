package com.marquis.wifitest.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UxTest {
    private val ont5 = "a4:c6:4f:12:ad:ed"; private val ont24 = "a4:c6:4f:12:ad:e9"; private val mesh5 = "36:8b:21:77:10:04"

    /** 120 s call: band steer ONT 5G→2.4G at 40 s (seamless, ~180 ms gap), AP steer to Mesh1 5G at 80 s via a 2 s disconnect. */
    private fun simulate(cfg: UxConfig = UxConfig(caseId = "ONT_MESH_1")): UxRun {
        val t0 = 1_700_000_000_000L
        val labels = mapOf(ont5 to "ONT", mesh5 to "Mesh1")
        val namer = ApNamer(labels)
        val det = SteeringDetector(namer, cfg)
        val samples = ArrayList<UxSample>(); val probes = ArrayList<UxProbe>(); val events = ArrayList<UxEvent>()
        var t = t0
        while (t < t0 + 120_000) {
            val s = (t - t0) / 1000.0
            val call = s in 10.0..110.0
            val (b, f, r) = when {
                s < 40 -> Triple(ont5, 5180, (-55 - s / 2).toInt())
                s < 80 -> Triple(ont24, 2437, -62)
                s < 82 -> Triple("", 0, 0)
                else -> Triple(mesh5, 5500, -48)
            }
            val smp = UxSample(t, b.isNotEmpty(), b, "GNX", f, Ux.channelOf(f), r, 400, 300, if (call && b.isNotEmpty()) 90 else 3, 60, call, "com.whatsapp")
            samples += smp
            events += det.onSample(smp)
            t += cfg.sampleMs
        }
        var pt = t0
        while (pt < t0 + 120_000) {
            val s = (pt - t0) / 1000.0
            val lost = (s in 39.95..40.15) || (s in 79.9..82.2)
            probes += UxProbe(pt, if (lost) null else 3.5f)
            pt += cfg.probeIntervalMs
        }
        val ev = listOf(UxEvent(t0 + 60_000, UxEventType.MARK, note = "walk to bedroom")) + events
        val enriched = ev.sortedBy { it.t }.map { e ->
            UxAnalyzer.enrich(e, probes, samples, cfg, if (e.type == UxEventType.AP_STEER) listOf(
                "12-07 10:01:20.100  1000  2000 I wpa_supplicant: wlan0: CTRL-EVENT-DISCONNECTED bssid=a4:c6:4f:12:ad:e9 reason=12",
                "12-07 10:01:21.900  1000  2000 I wpa_supplicant: wlan0: CTRL-EVENT-CONNECTED - Connection to 36:8b:21:77:10:04 completed",
            ) else emptyList())
        }
        val run = UxRun(runId = "UX-TEST", case = UxCases.byId(cfg.caseId), config = cfg, deviceName = "OPPO CPH2695", deviceModel = "CPH2695", android = "15",
            ssid = "GNXSD6600046_stability", clientMac = "aa:bb:cc:00:11:22", gateway = "192.168.1.1", startedAt = t0, endedAt = t0 + 120_000,
            stoppedReason = "Stopped from overlay", apNames = namer.all(), samples = samples, probes = probes, events = enriched, logFile = "UX-TEST.log", logLines = 812)
        return run.copy(summary = UxAnalyzer.summarize(run))
    }

    @Test fun casesAndNaming() {
        assertEquals(12, UxCases.all.size)
        assertEquals("ONT_MESH_7", UxCases.all[6].id)
        assertEquals("OTT: Mesh1+Mesh2", UxCases.byId("ONT_MESH_7").topology)
        assertEquals(Steering.AP, UxCases.byId("ONT_MESH_4").steering)
        assertFalse(UxCases.byId("ONT_MESH_2").runnableOnAndroid)
        assertTrue(UxCases.byId("ONT_MESH_9").runnableOnAndroid)
        assertTrue(ApNamer.sameNode(ont5, ont24))
        assertFalse(ApNamer.sameNode(ont5, mesh5))
        assertTrue(ApNamer.sameNode("02:11:22:33:44:50", "00:11:22:33:44:54"))   // locally administered twin
        val n = ApNamer(mapOf(ont5 to "ONT"))
        assertEquals("ONT", n.name(ont24))
        assertEquals("AP-A", n.name(mesh5))
        assertEquals(2, ApNamer.group(listOf(ont5, ont24, mesh5)).size)
    }

    @Test fun detectsSteersAndGrades() {
        val r = simulate()
        val steers = r.events.filter { it.isSteer }
        assertEquals(2, steers.size)
        val band = steers[0]; val ap = steers[1]
        assertEquals(UxEventType.BAND_STEER, band.type)
        assertEquals("ONT", band.fromNode); assertEquals("ONT", band.toNode)
        assertFalse(band.viaDisconnect)
        assertNotNull(band.interruptMs)
        assertTrue("band gap ${band.interruptMs}", band.interruptMs!! in 100..400)
        assertTrue(band.duringCall)
        assertEquals(UxEventType.AP_STEER, ap.type)
        assertEquals("Mesh1", ap.toNode)
        assertTrue(ap.viaDisconnect)
        assertTrue("ap gap ${ap.interruptMs}", ap.interruptMs!! > 2000)
        assertEquals("BAD", ap.grade)
        assertTrue(ap.mechanism, ap.mechanism.startsWith("Kicked by the AP"))
        assertTrue(r.events.any { it.type == UxEventType.DISCONNECT })
        assertTrue(r.events.any { it.type == UxEventType.CALL_START })
        // case 1 = band steering → expected steer GOOD → PASS even though the AP steer was bad (it is reported, not judged)
        assertEquals(r.summary.reasons.toString(), "PASS", r.summary.verdict)
        assertEquals(1, r.summary.bandSteers); assertEquals(1, r.summary.apSteers)
        assertEquals(0, r.summary.drops)
    }

    @Test fun apCaseFailsOnHardHandover() {
        val r = simulate(UxConfig(caseId = "ONT_MESH_4"))
        assertEquals("FAIL", r.summary.verdict)
        assertTrue(r.summary.reasons.joinToString(), r.summary.reasons.any { it.contains("interruption") })
        val csv = UxExport.eventsCsv(r)
        assertTrue(csv.contains("AP steer")); assertTrue(csv.contains("Mesh1"))
        val samples = UxExport.samplesCsv(r)
        assertEquals(r.samples.size + 1, samples.trim().lines().size)
        val pdf = UxReport.build(r)
        assertTrue(pdf.size > 3000)
        System.getProperty("ux.pdf")?.let { java.io.File(it).writeBytes(pdf) }
        val json = Proto.json.encodeToString(UxRun.serializer(), r)
        assertEquals(r.events.size, Proto.json.decodeFromString(UxRun.serializer(), json).events.size)
    }

    @Test fun importedLogAddsEvidence() {
        val base = simulate(UxConfig(caseId = "ONT_MESH_1"))
        val bare = base.copy(events = base.events.map { it.copy(evidence = emptyList(), mechanism = "") })
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
        val band = bare.events.first { it.type == UxEventType.BAND_STEER }
        val ap = bare.events.first { it.type == UxEventType.AP_STEER }
        val log = sequenceOf(
            "--------- beginning of main",
            "${fmt.format(java.util.Date(band.t - 800))}  1000  2000 D wpa_supplicant: wlan0: WNM: BSS Transition Management Request: dialog_token=3 req_mode=0x1",
            "${fmt.format(java.util.Date(band.t - 300))}  1000  2000 I wpa_supplicant: wlan0: CTRL-EVENT-CONNECTED - Connection to a4:c6:4f:12:ad:e9 completed",
            "${fmt.format(java.util.Date(ap.t + 100))}  1000  2000 I wpa_supplicant: wlan0: CTRL-EVENT-DISCONNECTED bssid=a4:c6:4f:12:ad:e9 reason=12",
            "${fmt.format(java.util.Date(band.t))}  1000  2000 I SomeApp: unrelated line",
            "01-01 00:00:00.000  1000  2000 I wpa_supplicant: wlan0: CTRL-EVENT-CONNECTED outside the run window",
        )
        val (r, kept) = UxAnalyzer.withLog(bare, log)
        assertEquals(3, kept.size)
        val b2 = r.events.first { it.type == UxEventType.BAND_STEER }
        assertTrue(b2.mechanism, b2.mechanism.startsWith("802.11v BTM"))
        assertEquals(2, b2.evidence.size)
        val a2 = r.events.first { it.type == UxEventType.AP_STEER }
        assertTrue(a2.mechanism, a2.mechanism.startsWith("Kicked by the AP"))
        assertEquals("PASS", r.summary.verdict)
        assertTrue(r.notes.last().startsWith("Wi-Fi log imported"))
    }

    @Test fun noSteerIsFail() {
        val cfg = UxConfig(caseId = "ONT_MESH_10")
        val det = SteeringDetector(ApNamer(emptyMap()), cfg)
        val s = (0 until 50).map { UxSample(1000L * it, true, ont5, "x", 5180, 36, -50, call = true) }
        val ev = s.flatMap { det.onSample(it) }
        val run = UxRun("r", UxCases.byId(cfg.caseId), cfg, samples = s, events = ev, startedAt = 0, endedAt = 50_000)
        val sum = UxAnalyzer.summarize(run)
        assertEquals("FAIL", sum.verdict)
        assertTrue(sum.reasons[0].startsWith("No ap steering happened"))
    }

    @Test fun interruptionMath() {
        val p = (0 until 50).map { UxProbe(it * 200L, if (it in 20..24) null else 2f) }
        val (gap, lost, _) = UxAnalyzer.interruption(4500, p, 200)
        assertEquals(5, lost)
        assertEquals(1000L, gap)   // last ok sent at 3800 (+2 ms), first ok at 5000 (+2 ms) → 1200 − 200
        val (g2, l2, _) = UxAnalyzer.interruption(9000, (0 until 50).map { UxProbe(it * 200L, 2f) }, 200)
        assertEquals(0L, g2); assertEquals(0, l2)
    }
}
