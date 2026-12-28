package com.marquis.wifitest.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootTest {
    private fun ps(sent: Int, got: Int, rtt: Double, t: String) = PingStats(target = t, sent = sent, received = got, lossPct = (sent - got) * 100.0 / sent,
        minMs = if (got > 0) rtt else null, avgMs = if (got > 0) rtt + 2 else null, maxMs = if (got > 0) rtt + 5 else null, rtts = List(got) { rtt + it % 3 }, method = "ICMP")

    private fun run(): BootRun {
        val cfg = BootConfig(iterations = 4)
        val its = (1..4).map { i ->
            val loss = 1_700_000_000_000L + i * 400_000L
            val up = loss + 72_000 + i * 1000
            val t0 = if (i == 4) 0L else up                       // T0 = the phone detects the ONT ON (Wi-Fi associated)
            val m = when (i) {
                3 -> BootMedium(adapter = "wlan0 (Android Wi-Fi)", mac = "AA:BB", upAt = up, v4At = up + 2500, v4 = "192.168.1.20", gw4 = "192.168.1.1", gwReplyAt = up + 2800,
                    inet4At = up + 9000, ncsi4At = up + 11000, ssid = "GNX", band = "5 GHz", channel = 40, rssi = -48, ping4 = ps(10, 10, 12.0, "8.8.8.8"))   // no IPv6
                4 -> BootMedium(adapter = "wlan0 (Android Wi-Fi)", mac = "AA:BB")                                    // Wi-Fi never came back
                else -> BootMedium(adapter = "wlan0 (Android Wi-Fi)", mac = "AA:BB", upAt = up, v4At = up + 2500, v4 = "192.168.1.20", gw4 = "192.168.1.1", dns4 = "192.168.1.1",
                    dhcp = "192.168.1.1", leaseSec = 86400, v6At = up + 6000, v6 = "2401:4900::20", v6Origin = "SLAAC", gwReplyAt = up + 2800, inet4At = up + 9000, inet6At = up + 15000,
                    ncsi4At = up + 11000, ncsi6At = up + 15500, ncsiText = "VALIDATED", ssid = "GNX", bssid = "a4:c6:4f:12:ad:ed", band = "5 GHz", channel = 40, rssi = -48,
                    speedMbps = 866, ping4 = ps(10, if (i == 2) 8 else 10, 12.0, "8.8.8.8"), ping6 = ps(10, 10, 15.0, "2001:4860:4860::8888"))
            }
            val p4 = m.ping4?.let { it.copy(reason = Boot.pingReason(it, "IPv4", "Wi-Fi")) }
            Boot.evaluate(BootIteration(i, loss, listOf(loss), t0, if (t0 > 0) "Wi-Fi associated (ONT detected ON)" else "ONT not detected ON", m.v4At, 0, loss + 200_000, "",
                listOf(m.copy(ping4 = p4)), listOf(BootEvent(loss, "ONT power loss – Wi-Fi lost"), BootEvent(up, "Wi-Fi connected"))), cfg, "192.168.1.1")
        }
        return BootRun("BOOT-TEST", "OnePlus CPH2609", "OnePlus CPH2609", "Android 15 (API 35)", "wlan0 (Android Wi-Fi) · AA:BB", "192.168.1.1", "gnx46", "fw1",
            "Pritam", its.first().lossAt, its.last().endedAt, "Completed", "last Wi-Fi loss seen by the phone + 2 s (estimate)", cfg, its)
    }

    @Test fun verdicts() {
        val r = run()
        val m = r.iterations.map { it.media.first() }
        assertTrue(m[0].passed)
        assertTrue(m[1].passed); assertTrue(m[1].warnings.joinToString(), m[1].warnings.any { it.contains("packet loss 20") })
        assertEquals("IPV6", m[2].failStage); assertEquals("NR", m[2].kpi["INET6"]); assertEquals("NR", m[2].kpi["PING6"])
        assertEquals("LINK", m[3].failStage); assertTrue(m[3].reason, m[3].reason.endsWith("the ONT was never detected ON (SSID not back / auto-connect)"))
        assertEquals("NR", m[3].kpi["IPV4"])
        val c = Boot.count(r, "WIFI", "IPV6"); assertEquals(2, c.pass); assertEquals(1, c.fail); assertEquals(1, c.nr)
        assertFalse(r.iterations[3].passed)
    }

    @Test fun tooMuchPingLossFails() {
        val it0 = run().iterations.first()
        fun with(got: Int, limit: Int = 20) = Boot.evaluate(it0.copy(media = listOf(it0.media.first().copy(ping4 = ps(10, got, 12.0, "8.8.8.8")))), BootConfig(maxPingLossPct = limit), "192.168.1.1").media.first()
        assertTrue(with(8).passed)
        assertFalse(with(7).passed); assertEquals("PING4", with(7).failStage)
        assertTrue(with(7, limit = 30).passed)
        assertFalse(with(0, limit = 99).passed)
    }

    @Test fun csvMatchesLaptopColumns() {
        val r = run()
        val ps = System.getProperty("ps.headers")?.let { java.io.File(it).readLines() }
        if (ps != null) assertEquals(ps, Boot.HEADERS)
        assertEquals(75, Boot.HEADERS.size)
        val rows = CdImport.rows(Boot.csv(r))
        val hi = rows.indexOfFirst { it.firstOrNull() == "Run ID" && it.size > 20 }
        assertEquals(Boot.HEADERS, rows[hi])
        val data = rows.drop(hi + 1).filter { it.size > 1 }
        assertEquals(4, data.size)
        data.forEach { assertEquals(75, it.size) }
        val d = Boot.HEADERS.zip(data[0]).toMap()
        assertEquals("PASS", d["Result"]); assertEquals("0.0", d["Link up (s)"]); assertEquals("2.5", d["IPv4 (s from ONT ON)"]); assertEquals("2.5", d["IPv4 (s after link up)"])
        assertEquals("9.0", d["Internet IPv4 (s)"]); assertEquals("Wi-Fi associated (ONT detected ON)", d["T0 source"]); assertEquals("10", d["Ping4 recv"]); assertEquals("Yes", d["IPv6 obtained"])
        assertTrue(d["Timeline"]!!.contains("Wi-Fi connected"))
        val pdf = BootReport.build(r)
        assertTrue(pdf.size > 3000)
        System.getProperty("boot.pdf")?.let { java.io.File(it).writeBytes(pdf) }
        System.getProperty("boot.csv")?.let { java.io.File(it).writeText(Boot.csv(r)) }
        assertEquals(4, Proto.json.decodeFromString(BootRun.serializer(), Proto.json.encodeToString(BootRun.serializer(), r)).iterations.size)
    }
}
