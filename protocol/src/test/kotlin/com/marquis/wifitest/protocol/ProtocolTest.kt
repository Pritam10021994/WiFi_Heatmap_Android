package com.marquis.wifitest.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ProtocolTest {

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Test fun messagesRoundTrip() {
        val msgs = listOf(
            Hello("dev-1", "Pixel 7", "Pixel 7", "14"),
            Status("dev-1", SlaveState.RUNNING, "run-9", 3, 10, "WIFI_OFF", 4, 2, 1, WifiBrief(ssid = "ONT_5G", rssi = -51)),
            CmdStart("run-9", CdConfig(offSeconds = 15, iterations = 20)),
            CmdStop(), CmdWifiOff(30), CmdIdentify(), Heartbeat(5), Ack("cmd_start", true, "ok"),
            ResultMsg("dev-1", "run-9", CdIteration(1, 1000, passed = true, connectMs = 2300)),
            RunMsg(CdRun("run-9", "dev-1", "Pixel 7")),
        )
        for (m in msgs) {
            val line = Proto.encode(m)
            assertTrue(line, !line.contains('\n'))
            assertEquals(m, Proto.decode(line))
        }
        assertEquals(null, Proto.decode("{\"type\":\"nope\"}"))
        // forward compatible: unknown fields ignored
        assertEquals(CmdWifiOff(7), Proto.decode("{\"type\":\"cmd_wifi_off\",\"seconds\":7,\"future\":1}"))
    }

    @Test fun configSanitized() {
        val c = CdConfig(offSeconds = 0, iterations = -3, pingCount = 1000, ipv4Target = "  ").sanitized()
        assertEquals(1, c.offSeconds)
        assertEquals(0, c.iterations)
        assertEquals(100, c.pingCount)
        assertEquals("8.8.8.8", c.ipv4Target)
    }

    @Test fun summaryMath() {
        val its = listOf(
            CdIteration(1, 0, passed = true, connectMs = 2000, ipv4Ms = 2500, ipv6Ms = 3000,
                ping4 = PingStats.from("8.8.8.8", "icmp", listOf(10.0, 20.0, null, 30.0), 12, 1500)),
            CdIteration(2, 0, passed = false, failStage = CdStage.IPV4, reason = "DHCPv4 timeout", connectMs = 4000),
            CdIteration(3, 0, passed = false, failStage = CdStage.IPV4, reason = "DHCPv4 timeout", connectMs = 3000),
        )
        val s = its.summary()
        assertEquals(3, s.done)
        assertEquals(1, s.passed)
        assertEquals(33.3, s.successPct, 0.01)
        assertEquals(3000L, s.avgConnectMs)
        assertEquals(2000L, s.minConnectMs)
        assertEquals(25.0, s.ping4LossPct!!, 0.01)
        assertEquals(20.0, s.avgPing4Ms!!, 0.01)
        assertTrue(s.topReason.startsWith("DHCPv4 timeout"))
        assertEquals(2, s.failByStage["IPv4"])
    }

    @Test fun diagnosisConnect() {
        val wrongPw = CdDiagnosis.connect(CdDiagnosis.ConnectEvidence(
            supplicantStates = listOf("SCANNING", "ASSOCIATING", "ASSOCIATED", "FOUR_WAY_HANDSHAKE", "DISCONNECTED", "SCANNING"),
            targetSsid = "ONT", targetVisible = true))
        assertTrue(wrongPw, wrongPw.contains("4-way handshake"))

        val notFound = CdDiagnosis.connect(CdDiagnosis.ConnectEvidence(
            supplicantStates = listOf("DISCONNECTED", "SCANNING"), targetSsid = "ONT", targetVisible = false))
        assertTrue(notFound, notFound.contains("not found in scan"))

        val other = CdDiagnosis.connect(CdDiagnosis.ConnectEvidence(
            supplicantStates = listOf("SCANNING", "COMPLETED"), targetSsid = "ONT", associatedSsid = "Neighbour"))
        assertTrue(other, other.contains("different network"))

        val assoc = CdDiagnosis.connect(CdDiagnosis.ConnectEvidence(
            supplicantStates = listOf("SCANNING", "ASSOCIATING", "DISCONNECTED", "ASSOCIATING", "DISCONNECTED"), targetSsid = "ONT", targetScanRssi = -84))
        assertTrue(assoc, assoc.contains("Association rejected") && assoc.contains("-84"))

        val blocked = CdDiagnosis.connect(CdDiagnosis.ConnectEvidence(toggleAccepted = false))
        assertTrue(blocked, blocked.contains("refused"))
    }

    @Test fun diagnosisIp() {
        assertTrue(CdDiagnosis.ipv4(CdDiagnosis.Ipv4Evidence(detailedStates = listOf("CONNECTING", "OBTAINING_IPADDR"))).contains("DHCPv4 timeout"))
        assertTrue(CdDiagnosis.ipv4(CdDiagnosis.Ipv4Evidence(ipv4 = "169.254.3.4")).contains("APIPA"))
        assertEquals("", CdDiagnosis.ipv4(CdDiagnosis.Ipv4Evidence(ipv4 = "192.168.1.5", gateway = "192.168.1.1", hasDefaultRoute = true)))

        assertEquals(CdDiagnosis.V6Kind.GLOBAL, CdDiagnosis.v6Kind("2401:4900:1c3a::5"))
        assertEquals(CdDiagnosis.V6Kind.ULA, CdDiagnosis.v6Kind("fd12:3456::1"))
        assertEquals(CdDiagnosis.V6Kind.LINK_LOCAL, CdDiagnosis.v6Kind("fe80::1%wlan0"))
        assertTrue(CdDiagnosis.ipv6(CdDiagnosis.Ipv6Evidence(listOf("fe80::1"))).contains("SLAAC"))
        assertTrue(CdDiagnosis.ipv6(CdDiagnosis.Ipv6Evidence(listOf("fe80::1", "fd00::2"))).contains("ULA"))
        assertTrue(CdDiagnosis.ipv6(CdDiagnosis.Ipv6Evidence(listOf("2001:db8::1"), hasDefaultRoute = false)).contains("router-lifetime"))
        assertEquals("", CdDiagnosis.ipv6(CdDiagnosis.Ipv6Evidence(listOf("fe80::1", "2401:4900::9"), hasDefaultRoute = true)))
    }

    @Test fun diagnosisPing() {
        val none = PingStats.from("8.8.8.8", "icmp", listOf(null, null), null, 4000)
        assertTrue(CdDiagnosis.ping(CdDiagnosis.PingEvidence(none, validated = false, hasRoute = true, family = "IPv4")).contains("NO INTERNET"))
        val unreach = none.copy(error = "sendto failed: ENETUNREACH")
        assertTrue(CdDiagnosis.ping(CdDiagnosis.PingEvidence(unreach, true, true, "IPv6")).contains("unreachable"))
        val ok = PingStats.from("8.8.8.8", "icmp", listOf(5.0, 6.0), 5, 600)
        assertEquals("", CdDiagnosis.ping(CdDiagnosis.PingEvidence(ok, true, true, "IPv4")))
    }

    @Test fun exportsWork() {
        val run = CdRun("r1", "d1", "Phone, \"A\"", iterations = listOf(CdIteration(1, 1, passed = true, connectMs = 1500,
            timeline = listOf(TimelineEvent(0, "OFF"), TimelineEvent(1520, "COMPLETED")))))
        val csv = CdExport.runCsv(run)
        assertTrue(csv.contains("\"Phone, \"\"A\"\"\""))
        assertTrue(csv.contains("+1.52s COMPLETED"))
        val p = CdExport.sheetPayload(run, "k")
        assertEquals(CdExport.ITERATION_HEADERS.size, (p["rows"] as kotlinx.serialization.json.JsonArray)[0].let { it as kotlinx.serialization.json.JsonArray }.size)
    }

    @Test fun controlServerLoopback() {
        val port = freePort()
        val hellos = LinkedBlockingQueue<Hello>()
        val msgs = LinkedBlockingQueue<Msg>()
        val gone = CountDownLatch(1)
        val server = ControlServer(port, object : ControlServer.Listener {
            override fun onHello(peer: ControlServer.Peer, hello: Hello) {
                hellos += hello
                peer.send(CmdStart("run-1", CdConfig(offSeconds = 12)))
            }
            override fun onMessage(peer: ControlServer.Peer, msg: Msg) { msgs += msg }
            override fun onDisconnected(peer: ControlServer.Peer) { gone.countDown() }
        })
        server.start()
        try {
            val c = LineConnection.connect("127.0.0.1", port)
            assertTrue(c.send(Hello("dev-7", "Slave 7")))
            val cmd = c.read()
            assertEquals(CmdStart("run-1", CdConfig(offSeconds = 12)), cmd)
            c.send(Ack("cmd_start", true))
            c.send(ResultMsg("dev-7", "run-1", CdIteration(1, 0, passed = true)))
            assertEquals("dev-7", hellos.poll(3, TimeUnit.SECONDS)?.deviceId)
            assertEquals(Ack("cmd_start", true), msgs.poll(3, TimeUnit.SECONDS))
            assertTrue(msgs.poll(3, TimeUnit.SECONDS) is ResultMsg)
            c.close()
            assertTrue(gone.await(3, TimeUnit.SECONDS))
        } finally {
            server.close()
        }
    }

    @Test fun heartbeatKeepsSlaveLinkAlive() {
        val port = freePort()
        val server = ControlServer(port, object : ControlServer.Listener {
            override fun onHello(peer: ControlServer.Peer, hello: Hello) {}
            override fun onMessage(peer: ControlServer.Peer, msg: Msg) { if (msg is Status) peer.send(Heartbeat(1)) }
            override fun onDisconnected(peer: ControlServer.Peer) {}
        }, readTimeoutMs = 1000)
        server.start()
        try {
            val c = LineConnection.connect("127.0.0.1", port, readTimeoutMs = 1000)
            c.send(Hello("d", "n"))
            val t = Thread { repeat(10) { c.send(Status("d")); Thread.sleep(300) } }.apply { start() }
            // 1 s read timeout, but heartbeats every 300 ms must keep the link open for ~2.5 s
            var beats = 0
            val end = System.currentTimeMillis() + 2500
            var dropped = false
            while (System.currentTimeMillis() < end) { if (c.read() is Heartbeat) beats++ else { dropped = true; break } }
            assertTrue("link dropped early after $beats beats", !dropped)
            assertTrue("beats=$beats", beats >= 6)
            t.join()
            c.close()
        } finally {
            server.close()
        }
    }

    @Test fun beaconDiscoveryLoopback() {
        val sender = BeaconSender({ Beacon(name = "Lab master", tputPort = 5299) }, { listOf(java.net.InetAddress.getByName("127.0.0.1")) }, 200)
        sender.start()
        try {
            val found = BeaconListener.listen(3000)
            assertNotNull(found)
            assertEquals("Lab master", found!!.second.name)
            assertEquals(Ports.CONTROL, found.second.port)
        } finally {
            sender.close()
        }
    }

    @Test fun throughputLoopback() {
        val port = freePort()
        val srv = ThroughputServer(port).also { it.start() }
        try {
            val down = ThroughputClient("127.0.0.1", port).run(TputDirection.DOWN, 2000, 2, 500)
            assertTrue(down.error, down.ok)
            assertTrue(down.mbps > 1.0)
            val up = ThroughputClient("127.0.0.1", port).run(TputDirection.UP, 2000, 2, 500)
            assertTrue(up.error, up.ok)
            assertTrue(up.mbps > 1.0)
            val bad = ThroughputClient("127.0.0.1", freePort()).run(TputDirection.DOWN, 1000, 1)
            assertTrue(!bad.ok && bad.error.contains("Cannot reach"))
        } finally {
            srv.close()
        }
        assertNotNull(srv)
    }
}
