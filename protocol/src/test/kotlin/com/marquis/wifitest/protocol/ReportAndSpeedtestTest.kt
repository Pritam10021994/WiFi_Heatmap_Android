package com.marquis.wifitest.protocol

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ReportAndSpeedtestTest {

    // ------------------------------------------------------------------ HTTP mock (Airtel-like: everything redirects with 307)

    /** OoklaServer-like HTTP mock. [redirects] = every endpoint answers 307 → /real/… (like speedtestggn1.airtel.in). */
    private fun httpServer(redirects: Boolean, legacyOnly: Boolean = false): HttpServer {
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
        fun drain(ex: com.sun.net.httpserver.HttpExchange) = ex.requestBody.use { i -> val b = ByteArray(64 * 1024); while (i.read(b) >= 0) Unit }
        fun sink(ex: com.sun.net.httpserver.HttpExchange) {
            drain(ex)
            val r = "size=1".toByteArray()
            ex.sendResponseHeaders(200, r.size.toLong()); ex.responseBody.use { it.write(r) }
        }
        fun redirect(ex: com.sun.net.httpserver.HttpExchange, to: String) {
            drain(ex)
            ex.responseHeaders.add("Location", to)
            ex.sendResponseHeaders(307, -1); ex.close()
        }
        fun notFound(ex: com.sun.net.httpserver.HttpExchange) { drain(ex); ex.sendResponseHeaders(404, -1); ex.close() }
        srv.createContext("/real/download") { ex -> stream(ex, 30_000_000) }
        srv.createContext("/real/upload") { ex -> sink(ex) }
        val dl = listOf("/download", "/speedtest/random4000x4000.jpg")
        val ul = listOf("/upload", "/speedtest/upload.php")
        dl.forEach { p ->
            srv.createContext(p) { ex ->
                when {
                    legacyOnly && p == "/download" -> notFound(ex)
                    redirects -> redirect(ex, "/real/download")
                    else -> stream(ex, 30_000_000)
                }
            }
        }
        ul.forEach { p ->
            srv.createContext(p) { ex ->
                when {
                    legacyOnly && p == "/upload" -> notFound(ex)
                    redirects -> redirect(ex, "/real/upload")
                    else -> sink(ex)
                }
            }
        }
        srv.start()
        return srv
    }

    // ------------------------------------------------------------------ Ookla TCP protocol mock

    private class TcpOokla(val dropAfterUpload: Boolean = false) : AutoCloseable {
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        @Volatile var rejectUploads = false
        val uploads = AtomicInteger()
        val port get() = ss.localPort
        init {
            Thread {
                while (!ss.isClosed) {
                    val c = try { ss.accept() } catch (_: Exception) { break }
                    Thread { serve(c) }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }
        private fun line(i: InputStream): String? {
            val sb = StringBuilder()
            while (true) { val b = i.read(); if (b < 0) return null; if (b == '\n'.code) return sb.toString(); sb.append(b.toChar()) }
        }
        private fun serve(c: Socket) = c.use {
            try {
                val i = BufferedInputStream(c.getInputStream()); val o = c.getOutputStream()
                val pat = "JABCDEFGHI".repeat(6554).toByteArray()
                while (true) {
                    val l = line(i) ?: break
                    val p = l.trim().split(' ')
                    when (p[0]) {
                        "HI" -> o.write("HELLO 2.11 (2.11.3) 2026-01-01.0000.mock\n".toByteArray())
                        "PING" -> o.write("PONG ${System.currentTimeMillis()}\n".toByteArray())
                        "DOWNLOAD" -> {
                            var left = p[1].toLong() - 1
                            o.write("DOWNLOAD ".toByteArray()); left -= 9
                            while (left > 0) { val n = minOf(left, pat.size.toLong()).toInt(); o.write(pat, 0, n); left -= n }
                            o.write('\n'.code)
                        }
                        "UPLOAD" -> {
                            if (rejectUploads) return@use
                            var left = p[1].toLong() - (l.length + 1)
                            val b = ByteArray(64 * 1024)
                            while (left > 0) { val n = i.read(b, 0, minOf(left, b.size.toLong()).toInt()); if (n < 0) return@use; left -= n }
                            o.write("OK ${p[1]} ${System.currentTimeMillis()}\n".toByteArray())
                            uploads.incrementAndGet()
                            if (dropAfterUpload) { o.flush(); return@use }
                        }
                        "QUIT" -> return@use
                        else -> o.write("ERROR\n".toByteArray())
                    }
                    o.flush()
                }
            } catch (_: Exception) {
            }
        }
        override fun close() = ss.close()
    }

    private fun cfg(port: Int, mode: SpeedtestMode = SpeedtestMode.TIMED) = SpeedtestConfig(
        host = "127.0.0.1:$port", dlSeconds = 2, gapSeconds = 1, ulSeconds = 3, streams = 2, warmupMs = 300, mode = mode, standardSeconds = 2,
    )

    private fun assertGood(r: SpeedtestResult, cfg: SpeedtestConfig) {
        assertEquals("", r.error)
        assertNotNull(r.pingMs)
        assertTrue("dl ${r.dl}", (r.dl?.mbps ?: 0.0) > 1.0)
        assertTrue("ul ${r.ul}", (r.ul?.mbps ?: 0.0) > 1.0)
        val ulS = if (cfg.mode == SpeedtestMode.STANDARD) cfg.standardSeconds else cfg.ulSeconds
        // the upload phase must run (almost) its full time – the field bug was UL ending after ~5 s of 30
        assertTrue("ul ran ${r.ul?.durationMs} ms of ${ulS * 1000}", (r.ul?.durationMs ?: 0) >= ulS * 1000 * 0.85)
    }

    @Test fun ooklaTcpProtocolTimed() = TcpOokla().use { srv ->
        val c = cfg(srv.port)
        val phases = ArrayList<String>()
        val r = OoklaSpeedtest(c).run { p, _ -> if (phases.lastOrNull() != p) phases += p }
        assertGood(r, c)
        assertTrue(r.method, r.method.contains("TCP"))
        assertTrue(phases.any { it.startsWith("Gap") })
    }

    @Test fun ooklaTcpReconnectsKeepUploadRunning() = TcpOokla(dropAfterUpload = true).use { srv ->
        val c = cfg(srv.port)
        val r = OoklaSpeedtest(c).run()
        assertGood(r, c)
        assertTrue("uploads ${srv.uploads.get()}", srv.uploads.get() >= 3)
    }

    @Test fun ooklaFailedTimedUploadFallsBackToOneShot() = TcpOokla().use { srv ->
        srv.rejectUploads = true
        val c = cfg(srv.port)
        val r = OoklaSpeedtest(c).run { p, _ -> if (p.startsWith("Retrying")) srv.rejectUploads = false }
        assertGood(r, c.copy(mode = SpeedtestMode.STANDARD))
        assertTrue(r.note, r.note.contains("one-shot") && r.note.contains("UL"))
    }

    @Test fun ooklaOneShotMode() = TcpOokla().use { srv ->
        val c = cfg(srv.port, SpeedtestMode.STANDARD)
        val phases = ArrayList<String>()
        val r = OoklaSpeedtest(c).run { p, _ -> if (phases.lastOrNull() != p) phases += p }
        assertGood(r, c)
        assertTrue(phases.none { it.startsWith("Gap") })
    }

    @Test fun ooklaHttpFollows307Redirects() {
        val srv = httpServer(redirects = true)
        try {
            val c = cfg(srv.address.port)
            val r = OoklaSpeedtest(c).run()
            assertGood(r, c)
            assertTrue(r.method, r.method.contains("HTTP"))
        } finally { srv.stop(0) }
    }

    @Test fun ooklaHttpLegacyEndpoints() {
        val srv = httpServer(redirects = false, legacyOnly = true)
        try {
            val c = cfg(srv.address.port)
            assertGood(OoklaSpeedtest(c).run(), c)
        } finally { srv.stop(0) }
    }

    @Test fun ooklaUnreachableServerFailsCleanly() {
        val dead = ServerSocket(0).use { it.localPort }
        val r = OoklaSpeedtest(cfg(dead).copy(autoFallback = false)).run()
        assertTrue(r.error, r.error.isNotBlank())
        assertTrue(r.dl?.ok != true && r.ul?.ok != true)
    }

    @Test fun pingConfigDefaultsAndSanitize() {
        val d = CdConfig()
        assertTrue(d.pingV4 && d.pingV6 && d.isIcmp)
        assertEquals(80, d.effectivePort)
        val c = d.copy(pingType = "HTTPS", pingIpVersion = "IPV6", pingTtl = 999, pingDf = "X", pingPort = 0).sanitized()
        assertEquals(443, c.effectivePort)
        assertEquals(255, c.pingTtl)
        assertEquals("DONT", c.pingDf)
        assertTrue(!c.pingV4 && c.pingV6)
        assertTrue(c.describe(), c.describe().contains("HTTPS :443") && !c.describe().contains("8.8.8.8"))
        // older saved JSON without the new fields still loads with defaults
        val old = Proto.json.decodeFromString(CdConfig.serializer(), "{\"offSeconds\":7}")
        assertEquals("ICMP", old.pingType); assertEquals(7, old.offSeconds)
    }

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
        val e = sampleRun().iterations.events(20)
        assertEquals(4, e.iterations)
        assertEquals(3, e.connect.pass); assertEquals(1, e.connect.fail)
        assertEquals(2, e.ipv4.pass); assertEquals(1, e.ipv4.fail); assertEquals(1, e.ipv4.notReached)
        assertEquals(2, e.ping4.pass); assertEquals(0, e.ping4.fail)
        assertEquals(1, e.ping6.pass); assertEquals(1, e.ping6.fail)
    }

    @Test fun pingLossLimit() {
        val oneOfFive = PingStats.from("8.8.8.8", "icmp", listOf(10.0, null, null, null, null), 10, 300)
        val fourOfFive = PingStats.from("8.8.8.8", "icmp", listOf(10.0, 11.0, 12.0, 13.0, null), 10, 300)
        assertFalse(oneOfFive.within(20)); assertTrue(fourOfFive.within(20)); assertFalse(fourOfFive.within(10))
        val e = listOf(CdIteration(1, 1, passed = false, ping4 = oneOfFive), CdIteration(2, 2, passed = true, ping4 = fourOfFive)).events(20)
        assertEquals(1, e.ping4.pass); assertEquals(1, e.ping4.fail)
        val bad = CdIteration(1, 1, passed = false, failStage = CdStage.PING4, reason = "loss", connectMs = 2000, ipv4Ms = 2500, ping4 = oneOfFive)
        assertEquals("RC-PING-LOSS", RootCauseAnalyzer.classify(sampleRun().copy(iterations = listOf(bad)), bad)?.code)
        assertEquals(99, CdConfig(maxPingLossPct = 500).sanitized().maxPingLossPct)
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
        // stage-aware: a DHCP retry timeout does not explain a ping failure, a NAK always does
        val retry = listOf("12-01 07:25:31.000  1  2 I DhcpClient: wlan0 DHCP renew timed out")
        assertEquals("", LowerLayerLog.decode(retry, stage = "PING4").cause)
        assertTrue(LowerLayerLog.decode(retry, stage = "IPV4").cause.startsWith("DHCP"))
        assertTrue(LowerLayerLog.decode(listOf("12-01 07:25:31.000  1  2 I DhcpClient: received DHCPNAK"), stage = "PING6").cause.startsWith("DHCP"))
        assertEquals("", LowerLayerLog.decode(listOf("12-01 07:25:31.000  1  2 I NetworkMonitor/155: PROBE_HTTP http://x ret=599"), stage = "CONNECT").cause)
        assertNull(LowerLayerLog.timestamp("garbage"))
        assertNotNull(LowerLayerLog.timestamp(lines[0]))
    }

    @Test fun pingDiagnosisNetworkLostAndPartialLoss() {
        // exact error seen on OnePlus LE2101 (Android 11), 1 Dec run: network torn down before the ping
        val gone = PingStats.from("2001:4860:4860::8888", "ICMP", emptyList(), null, 3,
            "SocketException: Binding socket to network 155 failed: ENONET (Machine is not on the network)")
        val r1 = CdDiagnosis.ping(CdDiagnosis.PingEvidence(gone, validated = true, hasRoute = false, family = "IPv6"))
        assertTrue(r1, r1.startsWith("Wi-Fi network lost after IP setup"))
        // the engine saw the Network disappear before the IPv4 ping (0 sent, no error text)
        val none = PingStats.from("8.8.8.8", "ICMP", emptyList(), null, 3)
        val r2 = CdDiagnosis.ping(CdDiagnosis.PingEvidence(none, validated = false, hasRoute = false, family = "IPv4", networkLost = true))
        assertTrue(r2, r2.startsWith("Wi-Fi network lost after IP setup"))
        // 4/5 replies must never be called "network unreachable" (old bug)
        val four = PingStats.from("8.8.8.8", "ICMP", listOf(10.0, 11.0, null, 12.0, 10.0), 900, 4100)
        val r3 = CdDiagnosis.ping(CdDiagnosis.PingEvidence(four, validated = true, hasRoute = false, family = "IPv4"))
        assertTrue(r3, r3.startsWith("IPv4 packet loss 20.0% (4/5)"))
        val r3b = CdDiagnosis.ping(CdDiagnosis.PingEvidence(four, validated = true, hasRoute = false, family = "IPv4", networkLost = true))
        assertTrue(r3b, r3b.contains("Wi-Fi network lost mid-ping"))
        // genuine no-route case still detected
        val lost = PingStats.from("8.8.8.8", "ICMP", listOf(null, null, null), null, 6000)
        val r4 = CdDiagnosis.ping(CdDiagnosis.PingEvidence(lost, validated = true, hasRoute = false, family = "IPv4"))
        assertTrue(r4, r4.startsWith("IPv4 network unreachable"))
        val r5 = CdDiagnosis.ping(CdDiagnosis.PingEvidence(lost, validated = true, hasRoute = true, family = "IPv4"))
        assertTrue(r5, r5.startsWith("No IPv4 ping replies from 8.8.8.8 although Android validated"))
    }

    // ------------------------------------------------------------------ root-cause engine (patterns from the 1 Dec 8-phone run)

    private fun tl(vararg e: String) = e.mapIndexed { i, t -> TimelineEvent(i * 100L, t) }

    private fun phoneRun(name: String, android: String, its: List<CdIteration>) = CdRun(
        "CD-$name", "id-$name", name, deviceModel = name, android = android, iterations = its, startedAt = 1_764_583_000_000, endedAt = 1_764_585_000_000,
        baseline = WifiBrief(ssid = "GNX", bssid = "B4:86:18:F0:AD:ED", band = "5 GHz", channel = 40), ont = OntInfo("Airtel gnx46"),
    )

    private fun v6NoRoute(i: Int) = CdIteration(i, 1_764_583_000_000 + i * 45_000L, passed = false, failStage = CdStage.PING6,
        reason = "IPv6 network unreachable – no IPv6 default route on Wi-Fi", connectMs = 3800, ipv4Ms = 4000, ipv6Ms = 4900, validatedMs = 4300,
        link = WifiBrief(bssid = "B4:86:18:F0:AD:ED", ipv4 = "192.168.1.27", ipv6 = listOf("2401:4900:1f2e:71b4:30df:81ff:fefb:e830"), dns = listOf("192.168.1.1"), gateway = "192.168.1.1"),
        ping4 = PingStats.from("8.8.8.8", "ICMP", listOf(40.0, 41.0, 40.0, 39.0, 42.0), 900, 4020),
        ping6 = PingStats("2001:4860:4860::8888", 5, 0, 100.0, totalMs = 4, reason = "IPv6 network unreachable – no IPv6 default route on Wi-Fi"),
        timeline = tl("Wi-Fi OFF command", "Associated to \"GNX\" B4:86:18:F0:AD:ED -62 dBm", "IPv4 192.168.1.27", "IPv6 2401:4900:1f2e:71b4:30df:81ff:fefb:e830"))

    private fun netLost(i: Int, endBssid: String) = CdIteration(i, 1_764_583_000_000 + i * 45_000L, passed = false, failStage = CdStage.PING4,
        reason = "IPv4 network unreachable – no IPv4 default route on Wi-Fi", connectMs = 3300, ipv4Ms = 3400, ipv6Ms = 5500, validatedMs = 3600,
        link = WifiBrief(bssid = endBssid, ipv6 = listOf("2401:4900:1f2e:71b4:a0c6:aff:febc:1256")),
        ping4 = PingStats("8.8.8.8", 0, 0, 100.0, totalMs = 3, reason = "IPv4 network unreachable – no IPv4 default route on Wi-Fi"),
        ping6 = PingStats("2001:4860:4860::8888", 0, 0, 100.0, totalMs = 2,
            reason = "IPv6 ping error: SocketException: Binding socket to network 155 failed: ENONET (Machine is not on the network)"),
        timeline = tl("Associated to \"GNX\" B4:86:18:F0:AD:ED -60 dBm", "IPv4 192.168.1.9", "Android VALIDATED internet"))

    private fun pass(i: Int, assoc: String = "B4:86:18:F0:AD:ED") = CdIteration(i, 1_764_583_000_000 + i * 45_000L, passed = true, connectMs = 3300, ipv4Ms = 3400,
        ipv6Ms = 4500, validatedMs = 3600, link = WifiBrief(bssid = assoc, dns = listOf("192.168.1.1", "2401:4900::1")),
        ping4 = PingStats.from("8.8.8.8", "ICMP", listOf(20.0, 21.0, 20.0, 22.0, 20.0), 900, 4020),
        ping6 = PingStats.from("2001:4860:4860::8888", "ICMP", listOf(30.0, 31.0, 30.0, 32.0, 30.0), 900, 4020),
        timeline = tl("Associated to \"GNX\" $assoc -60 dBm"))

    @Test fun rootCauseIpv6RouteOnNewAndroid() {
        val run = phoneRun("OPPO CPH2695", "15 (API 35)", (1..10).map { v6NoRoute(it) })
        val rc = RootCauseAnalyzer.classify(run, run.iterations[0])!!
        assertEquals("RC-L3-V6-RA-ROUTE", rc.code)
        assertEquals("High", rc.confidence)
        assertTrue(rc.detail, rc.detail.contains("Android 14+"))
        assertTrue(rc.evidence.any { it.contains("no IPv6 DNS") })
        val f = RootCauseAnalyzer.findings(run)
        assertEquals("Systematic", f.first { it.code == "RC-L3-V6-RA-ROUTE" }.pattern)
        assertTrue(f.any { it.code == "OBS-V6-NODNS" })
    }

    @Test fun rootCauseNetworkLostAndSteering() {
        val run = phoneRun("LE2101", "11 (API 30)", listOf(netLost(1, ""), netLost(2, "B4:86:18:F0:AD:E9"), pass(3), pass(4, "B4:86:18:F0:AD:E9")))
        val a = RootCauseAnalyzer.annotate(run)
        assertEquals("RC-L2-LINKLOST", a.iterations[0].rootCause!!.code)
        assertEquals("RC-L2-STEER", a.iterations[1].rootCause!!.code)
        assertEquals("High", a.iterations[1].rootCause!!.confidence)
        assertNull(a.iterations[2].rootCause)
        assertTrue(RootCauseAnalyzer.findings(a).any { it.code == "OBS-STEER" })
    }

    @Test fun rootCauseUsesLowerLayerLog() {
        val it = CdIteration(1, 1, passed = false, failStage = CdStage.CONNECT, reason = "Association rejected/timed out ×3",
            logCause = "802.11 association rejected by AP – status 17: AP unable to handle additional associated stations (client limit)")
        assertEquals("RC-L2-CLIENTLIMIT", RootCauseAnalyzer.classify(phoneRun("x", "13 (API 33)", listOf(it)), it)!!.code)
    }

    // Test 3 negative plan, case 1 (2026-12-24): wrong Wi-Fi password was reported as RC-L2-ASSOC-REJECT
    @Test fun rootCauseWrongPasswordBeatsAssociationReject() {
        val lines = listOf(
            "12-24 13:10:01.000  1  2 I wpa_supplicant: wlan0: CTRL-EVENT-ASSOC-REJECT bssid=aa:bb:cc:dd:ee:ff status_code=1",
            "12-24 13:10:01.200  1  2 I wpa_supplicant: wlan0: CTRL-EVENT-SSID-TEMP-DISABLED id=0 ssid=\"ONT\" auth_failures=1 duration=10 reason=WRONG_KEY",
        )
        val d = LowerLayerLog.decode(lines, stage = "CONNECT")
        assertTrue(d.cause, d.cause.contains("WRONG_KEY"))
        val run = phoneRun("x", "14 (API 34)", emptyList())
        fun itn(cause: String, log: List<String>) = CdIteration(1, 1, passed = false, failStage = CdStage.CONNECT,
            reason = "Association rejected/timed out ×3 – ONT client limit reached, MAC filter/ACL, band steering or weak signal", logCause = cause, logLines = log)
        assertEquals("RC-L2-HANDSHAKE", RootCauseAnalyzer.classify(run, itn(d.cause, d.lines))!!.code)
        // runs saved by older versions: decoded cause says "association rejected", the kept log still has the key error
        val old = itn("802.11 association rejected by AP – status 1: unspecified failure", lines)
        assertEquals("RC-L2-HANDSHAKE", RootCauseAnalyzer.classify(run, old)!!.code)
        assertEquals("High", RootCauseAnalyzer.classify(run, old)!!.confidence)
        // Android's own wrong-password disable counts too
        assertEquals("RC-L2-HANDSHAKE", RootCauseAnalyzer.classify(run, itn("Android disabled the network: DISABLED_BY_WRONG_PASSWORD (wrong password)", emptyList()))!!.code)
        // a real reject (MAC filter) with no key error stays an association reject
        assertEquals("RC-L2-ASSOC-REJECT", RootCauseAnalyzer.classify(run, itn("802.11 association rejected by AP – status 1: unspecified failure", lines.take(1)))!!.code)
    }

    // Test 3 negative plan, case 21 (2026-12-24): WAN down was reported as RC-L3-V6-NO-RA
    @Test fun rootCauseWanDownBeatsMissingIpv6() {
        val dnsLine = "12-24 13:20:05.000  1  2 D resolv  : send_dg: server rejected query: Code: rcode = 5(Server Rejection)"
        assertTrue(LowerLayerLog.decode(listOf(dnsLine), stage = "IPV6").cause.contains("WAN down"))
        val run = phoneRun("x", "14 (API 34)", emptyList())
        fun itn(validated: Long?, log: List<String>, p4reason: String) = CdIteration(1, 1, passed = false, failStage = CdStage.IPV6,
            reason = "Only link-local IPv6 (fe80::) – ONT sent no usable Router Advertisement", connectMs = 3000, ipv4Ms = 3500, validatedMs = validated,
            link = WifiBrief(ipv4 = "192.168.1.20", ipv6 = listOf("fe80::1"), gateway = "192.168.1.1"),
            ping4 = PingStats("8.8.8.8", 5, 0, 100.0, totalMs = 5000, reason = p4reason), logLines = log)
        val noNet = "No IPv4 ping replies and Android reports NO INTERNET – ONT WAN/PPPoE down, NAT/firewall or upstream outage"
        val a = RootCauseAnalyzer.classify(run, itn(null, listOf(dnsLine), noNet))!!
        assertEquals("RC-WAN-DOWN", a.code)
        assertEquals("High", a.confidence)
        assertTrue(a.detail, a.detail.contains("IPv6 failed first"))
        assertEquals("Medium", RootCauseAnalyzer.classify(run, itn(null, emptyList(), noNet))!!.confidence)
        // internet validated: the IPv6 problem is real
        assertEquals("RC-L3-V6-NO-RA", RootCauseAnalyzer.classify(run, itn(4000, emptyList(), ""))!!.code)
    }

    @Test fun csvRoundTripKeepsRootCauses() {
        val run = phoneRun("Moto g57", "17 (API 37)", listOf(v6NoRoute(1), netLost(2, ""), pass(3)))
        val back = CdImport.runs(CdExport.runCsv(run)).single()
        assertEquals(3, back.iterations.size)
        assertEquals("17 (API 37)", back.android)
        assertEquals(listOf("RC-L3-V6-RA-ROUTE", "RC-L2-LINKLOST", null), RootCauseAnalyzer.annotate(back).iterations.map { it.rootCause?.code })
        // Excel-style re-saved dates
        assertTrue(CdImport.date("01-12-2026 15:33") > 0)
        assertEquals(CdImport.date("2026-12-01 15:33:00"), CdImport.date("01-12-2026 15:33"))
        // multi-run CSV (Master export)
        val two = CdImport.runs(CdExport.runsCsv(listOf(run, phoneRun("CPH2695", "15 (API 35)", listOf(v6NoRoute(1))))))
        assertEquals(2, two.size)
    }

    @Test fun comparativePdf() {
        val runs = listOf(phoneRun("A", "15 (API 35)", (1..5).map { v6NoRoute(it) }), phoneRun("B", "11 (API 30)", listOf(netLost(1, "B4:86:18:F0:AD:E9"), pass(2))),
            phoneRun("C", "13 (API 33)", (1..4).map { pass(it) }))
        val b = CdReport.pdf(runs, "Comparative")
        val txt = String(b, Charsets.ISO_8859_1)
        assertTrue(txt.startsWith("%PDF-1.4"))
        assertTrue(txt.contains("Event pass-rate matrix"))
        assertTrue(txt.contains("Root-cause findings across devices"))
        assertTrue(txt.contains("L3-V6-RA-ROUTE"))
    }
}
