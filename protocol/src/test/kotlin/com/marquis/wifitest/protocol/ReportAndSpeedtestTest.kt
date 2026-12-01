package com.marquis.wifitest.protocol

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.Executors

class ReportAndSpeedtestTest {

    /** Minimal OoklaServer-like HTTP mock (legacy endpoints, or only the fallback ones). */
    private fun mockServer(legacy: Boolean): HttpServer {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.executor = Executors.newCachedThreadPool()
        val chunk = ByteArray(64 * 1024)
        fun stream(ex: com.sun.net.httpserver.HttpExchange, total: Long) {
            ex.sendResponseHeaders(200, total)
            ex.responseBody.use { o ->
                var left = total
                try {
                    while (left > 0) { val n = minOf(left, chunk.size.toLong()).toInt(); o.write(chunk, 0, n); left -= n }
                } catch (_: Exception) {
                }
            }
        }
        fun sink(ex: com.sun.net.httpserver.HttpExchange) {
            ex.requestBody.use { i -> val b = ByteArray(64 * 1024); while (i.read(b) >= 0) Unit }
            val r = "size=1".toByteArray()
            ex.sendResponseHeaders(200, r.size.toLong()); ex.responseBody.use { it.write(r) }
        }
        srv.createContext("/speedtest/latency.txt") { ex -> val r = "test=test\n".toByteArray(); ex.sendResponseHeaders(200, r.size.toLong()); ex.responseBody.use { it.write(r) } }
        if (legacy) {
            srv.createContext("/speedtest/random4000x4000.jpg") { ex -> stream(ex, 30_000_000) }
            srv.createContext("/speedtest/upload.php") { ex -> sink(ex) }
        } else {
            srv.createContext("/speedtest/random4000x4000.jpg") { ex -> ex.sendResponseHeaders(404, -1); ex.close() }
            srv.createContext("/speedtest/upload.php") { ex -> ex.requestBody.close(); ex.sendResponseHeaders(404, -1); ex.close() }
            srv.createContext("/download") { ex -> stream(ex, 30_000_000) }
            srv.createContext("/upload") { ex -> sink(ex) }
        }
        srv.start()
        return srv
    }

    private fun runSpeedtest(legacy: Boolean) {
        val srv = mockServer(legacy)
        try {
            val cfg = SpeedtestConfig(host = "127.0.0.1:${srv.address.port}", dlSeconds = 2, gapSeconds = 1, ulSeconds = 2, streams = 2, warmupMs = 300)
            val phases = ArrayList<String>()
            val r = OoklaSpeedtest(cfg).run { p, _ -> if (phases.lastOrNull() != p) phases += p }
            assertEquals("", r.error)
            assertNotNull(r.pingMs)
            assertTrue("dl ${r.dl}", (r.dl?.mbps ?: 0.0) > 1.0)
            assertTrue("ul ${r.ul}", (r.ul?.mbps ?: 0.0) > 1.0)
            assertTrue(phases.any { it.contains("Gap") })
        } finally {
            srv.stop(0)
        }
    }

    @Test fun ooklaLegacyEndpoints() = runSpeedtest(true)
    @Test fun ooklaFallbackEndpoints() = runSpeedtest(false)

    private fun sampleRun(): CdRun {
        val ok = PingStats.from("8.8.8.8", "icmp", listOf(10.0, 12.0), 10, 300)
        val lost = PingStats.from("2001:4860:4860::8888", "icmp", listOf(null, null), 0, 3000)
        val its = listOf(
            CdIteration(1, 1, passed = true, connectMs = 2000, ipv4Ms = 2500, ipv6Ms = 2600, ping4 = ok, ping6 = ok),
            CdIteration(2, 2, passed = false, failStage = CdStage.PING6, reason = "IPv6 ping lost", connectMs = 2100, ipv4Ms = 2600, ipv6Ms = 2700, ping4 = ok, ping6 = lost),
            CdIteration(3, 3, passed = false, failStage = CdStage.IPV4, reason = "DHCPv4 timeout", connectMs = 2200,
                logCause = "DHCP: DhcpClient timeout", logLines = listOf("12-01 07:25:31.123  1  2 I DhcpClient: timeout")),
            CdIteration(4, 4, passed = false, failStage = CdStage.CONNECT, reason = "no association",
                logCause = "802.11 association rejected by AP – status 17"),
        )
        return CdRun("CD-1", "d1", "Pixel", deviceModel = "Pixel 7", android = "14", iterations = its,
            ont = OntInfo("HG8145X6", "V5R021", "SN123"), startedAt = 1, endedAt = 5)
    }

    @Test fun eventRatios() {
        val e = sampleRun().iterations.events()
        assertEquals(4, e.iterations)
        assertEquals(3, e.connect.pass); assertEquals(1, e.connect.fail)
        assertEquals(2, e.ipv4.pass); assertEquals(1, e.ipv4.fail); assertEquals(1, e.ipv4.notReached)
        assertEquals(2, e.ping4.pass); assertEquals(0, e.ping4.fail)
        assertEquals(1, e.ping6.pass); assertEquals(1, e.ping6.fail)
    }

    @Test fun pdfReport() {
        val b = CdReport.pdf(listOf(sampleRun()), generatedBy = "test")
        val head = String(b, 0, 8, Charsets.ISO_8859_1)
        assertTrue(head.startsWith("%PDF-1.4"))
        val txt = String(b, Charsets.ISO_8859_1)
        assertTrue(txt.contains("/Type /Page "))
        assertTrue(txt.trimEnd().endsWith("%%EOF"))
        assertTrue(txt.contains("HG8145X6"))
    }

    @Test fun csvHasSummaryAndCauses() {
        val run = sampleRun()
        val csv = CdExport.runCsv(run)
        assertTrue(csv.contains("Iterations performed,4"))
        assertTrue(csv.contains("ONT model,HG8145X6"))
        assertTrue(csv.contains("association rejected"))
        val p = CdExport.sheetPayload(run, "k", pdf = byteArrayOf(1, 2, 3), logText = "x")
        assertTrue(p.containsKey("pdfBase64"))
        val row = (p["rows"] as kotlinx.serialization.json.JsonArray)[0] as kotlinx.serialization.json.JsonArray
        assertEquals(CdExport.ITERATION_HEADERS.size, row.size)
    }

    @Test fun lowerLayerDecode() {
        val lines = listOf(
            "12-01 07:25:30.000  1  2 I wpa_supplicant: wlan0: CTRL-EVENT-DISCONNECTED bssid=aa reason=3 locally_generated=1",
            "12-01 07:25:31.000  1  2 I wpa_supplicant: wlan0: CTRL-EVENT-ASSOC-REJECT bssid=aa status_code=17",
        )
        val d = LowerLayerLog.decode(lines)
        assertTrue(d.cause, d.cause.contains("status 17"))
        assertTrue(d.lines.none { it.contains("locally_generated=1") })
        val dhcp = LowerLayerLog.decode(listOf("12-01 07:25:31.000  1  2 E DhcpClient: wlan0 DHCP timed out"))
        assertTrue(dhcp.cause.startsWith("DHCP"))
        assertNull(LowerLayerLog.timestamp("garbage"))
        assertNotNull(LowerLayerLog.timestamp(lines[0]))
    }
}
