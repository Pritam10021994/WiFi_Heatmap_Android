package com.marquis.wifiheatmap.cd

import android.net.Network
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.marquis.wifitest.protocol.CdConfig
import com.marquis.wifitest.protocol.PingStats
import java.io.FileDescriptor
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Random
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.HttpsURLConnection

/**
 * Step 5 ping, driven by the "Ping settings" in [CdConfig]:
 *  * ICMP  – unprivileged ICMP datagram socket; packet size, TTL / hop limit and Don't-Fragment are applied with setsockopt.
 *  * TCP   – TCP handshake time to host:port (optionally a refused connection counts as reached).
 *  * HTTP / HTTPS – time to the first HTTP response (HEAD) on a fresh connection.
 * Everything is bound to the Wi-Fi [Network] so the probe can never leak over mobile data.
 */
object Pinger {

    // Linux values (not all exposed by OsConstants)
    private const val IP_MTU_DISCOVER = 10
    private const val IPV6_MTU_DISCOVER = 23
    private fun pmtu(df: String) = when (df) { "DO" -> 2; "WANT" -> 1; else -> 0 }   // IP_PMTUDISC_DO / WANT / DONT

    private val IPV4_LITERAL = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private fun isLiteral(t: String) = IPV4_LITERAL.matches(t) || (t.contains(':') && t.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' })

    fun ping(target: String, ipv6: Boolean, network: Network?, cfg: CdConfig, wifiIsDefault: Boolean = false, cancelled: () -> Boolean = { false }): PingStats {
        val start = System.currentTimeMillis()
        if (network == null) return PingStats(target = target, method = cfg.pingType, error = "Wi-Fi network not available (ping not sent, so that it cannot go over mobile data)")
        val fam = if (ipv6) "IPv6" else "IPv4"
        if (!cfg.pingResolveNames && !isLiteral(target)) {
            return PingStats(target = target, totalMs = 0, method = cfg.pingType,
                error = "Resolve host names is OFF (DNS off) – \"$target\" is not an IP address")
        }
        val addr: InetAddress = try {
            resolve(target, ipv6, network)
        } catch (e: Exception) {
            return PingStats(target = target, sent = 0, received = 0, totalMs = System.currentTimeMillis() - start,
                method = "dns", error = "Cannot resolve $target over $fam: ${e.message ?: e.javaClass.simpleName}")
        }
        val deadline = if (cfg.pingGeneralTimeoutSec > 0) start + cfg.pingGeneralTimeoutSec * 1000L else Long.MAX_VALUE
        val stop = { cancelled() || System.currentTimeMillis() >= deadline }
        return try {
            when (cfg.pingType) {
                "TCP" -> tcp(target, addr, network, cfg, start, stop, deadline)
                "HTTP", "HTTPS" -> http(target, addr, network, cfg, start, stop, deadline)
                else -> try {
                    icmp(target, addr, network, cfg, start, stop, deadline)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM || e.errno == OsConstants.EPROTONOSUPPORT || e.errno == OsConstants.EAFNOSUPPORT) {
                        // the ping program always uses the default network
                        if (wifiIsDefault) exec(target, addr, cfg, start, "ICMP socket ${OsConstants.errnoName(e.errno)}")
                        else PingStats(target = target, totalMs = System.currentTimeMillis() - start, method = "ICMP",
                            error = "ICMP socket not permitted (${OsConstants.errnoName(e.errno)}) and Wi-Fi is not the default network – use TCP ping or switch mobile data off")
                    } else {
                        PingStats(target = target, totalMs = System.currentTimeMillis() - start, method = "ICMP",
                            error = e.message ?: (OsConstants.errnoName(e.errno) ?: "errno ${e.errno}"))
                    }
                }
            }
        } catch (e: Exception) {
            PingStats(target = target, totalMs = System.currentTimeMillis() - start, method = cfg.pingType,
                error = "${e.javaClass.simpleName}: ${e.message ?: ""}")
        }
    }

    private fun resolve(target: String, ipv6: Boolean, network: Network?): InetAddress {
        val all = network?.getAllByName(target)?.toList() ?: InetAddress.getAllByName(target).toList()
        return all.firstOrNull { if (ipv6) it is Inet6Address else it is Inet4Address }
            ?: throw IllegalArgumentException("no ${if (ipv6) "AAAA" else "A"} record")
    }

    private fun checksum(b: ByteArray): Int {
        var sum = 0L
        var i = 0
        while (i < b.size - 1) { sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff); i += 2 }
        if (b.size % 2 == 1) sum += (b.last().toInt() and 0xff) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xffff) + (sum shr 16)
        return (sum.inv() and 0xffff).toInt()
    }

    private fun generalNote(deadline: Long, sent: Int, count: Int) =
        if (sent < count && System.currentTimeMillis() >= deadline) "general timeout reached after $sent of $count requests" else ""

    private fun pace(seq: Int, count: Int, t0Nanos: Long, intervalMs: Int, stop: () -> Boolean) {
        val wait = intervalMs - ((System.nanoTime() - t0Nanos) / 1_000_000L)
        if (seq < count && wait > 0 && !stop()) Thread.sleep(wait)
    }

    // ================================================================= ICMP
    private fun icmp(
        target: String, addr: InetAddress, network: Network?, cfg: CdConfig, start: Long, stop: () -> Boolean, deadline: Long,
    ): PingStats {
        val v6 = addr is Inet6Address
        val fd: FileDescriptor = Os.socket(
            if (v6) OsConstants.AF_INET6 else OsConstants.AF_INET,
            OsConstants.SOCK_DGRAM,
            if (v6) OsConstants.IPPROTO_ICMPV6 else OsConstants.IPPROTO_ICMP,
        )
        val rtts = ArrayList<Double?>()
        var firstReply: Long? = null
        val notes = ArrayList<String>()
        val payload = if (cfg.pingPacketSize > 0) cfg.pingPacketSize else 56
        try {
            network?.bindSocket(fd)
            if (cfg.pingTtl > 0) runCatching {
                if (v6) Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_UNICAST_HOPS, cfg.pingTtl)
                else Os.setsockoptInt(fd, OsConstants.IPPROTO_IP, OsConstants.IP_TTL, cfg.pingTtl)
            }.onFailure { notes += "TTL not applied (${it.message})" }
            runCatching {
                if (v6) Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, IPV6_MTU_DISCOVER, pmtu(cfg.pingDf))
                else Os.setsockoptInt(fd, OsConstants.IPPROTO_IP, IP_MTU_DISCOVER, pmtu(cfg.pingDf))
            }.onFailure { notes += "DF not applied (${it.message})" }
            val id = Random().nextInt(0xffff)
            val buf = ByteArray(maxOf(2048, payload + 128))
            for (seq in 1..cfg.pingCount) {
                if (stop()) break
                val pkt = ByteArray(8 + payload)
                pkt[0] = (if (v6) 128 else 8).toByte()
                pkt[4] = (id shr 8).toByte(); pkt[5] = id.toByte()
                pkt[6] = (seq shr 8).toByte(); pkt[7] = seq.toByte()
                for (k in 8 until pkt.size) pkt[k] = (k and 0xff).toByte()
                if (!v6) { val c = checksum(pkt); pkt[2] = (c shr 8).toByte(); pkt[3] = c.toByte() }
                val t0 = System.nanoTime()
                try {
                    Os.sendto(fd, pkt, 0, pkt.size, 0, addr, 0)
                } catch (e: ErrnoException) {
                    val n = OsConstants.errnoName(e.errno) ?: "errno ${e.errno}"
                    notes += "sendto failed: $n" + if (e.errno == OsConstants.EMSGSIZE) " (EMSGSIZE – ${8 + payload}-byte ICMP with DF ${cfg.pingDf})" else ""
                    rtts += null
                    if (e.errno == OsConstants.ENETUNREACH || e.errno == OsConstants.EHOSTUNREACH || e.errno == OsConstants.EMSGSIZE) {
                        repeat(cfg.pingCount - seq) { rtts += null }   // the rest would fail the same way
                        break
                    }
                    continue
                }
                var rtt: Double? = null
                val budgetMs = minOf(cfg.pingTimeoutMs.toLong(), (deadline - System.currentTimeMillis()).coerceAtLeast(0))
                val replyBy = t0 + budgetMs * 1_000_000L
                while (true) {
                    val left = ((replyBy - System.nanoTime()) / 1_000_000L).toInt()
                    if (left <= 0) break
                    val pfd = StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
                    val n = try { Os.poll(arrayOf(pfd), left) } catch (e: ErrnoException) { if (e.errno == OsConstants.EINTR) continue else throw e }
                    if (n <= 0) break
                    val r = try { Os.recvfrom(fd, buf, 0, buf.size, 0, null) } catch (e: ErrnoException) {
                        notes += "recv: ${OsConstants.errnoName(e.errno)}"; break
                    }
                    if (r < 8) continue
                    val type = buf[0].toInt() and 0xff
                    val rseq = ((buf[6].toInt() and 0xff) shl 8) or (buf[7].toInt() and 0xff)
                    if ((type == 0 || type == 129) && rseq == seq) {
                        rtt = (System.nanoTime() - t0) / 1_000_000.0
                        break
                    }
                }
                rtts += rtt
                if (rtt != null && firstReply == null) firstReply = System.currentTimeMillis() - start
                pace(seq, cfg.pingCount, t0, cfg.pingIntervalMs, stop)
            }
        } finally {
            runCatching { Os.close(fd) }
        }
        generalNote(deadline, rtts.size, cfg.pingCount).takeIf { it.isNotBlank() }?.let { notes += it }
        if (cfg.pingTtl in 1..8 && rtts.none { it != null }) notes += "TTL ${cfg.pingTtl} may expire before the target (Time-Exceeded is not visible to apps)"
        val method = "ICMP ${8 + payload} B, TTL ${if (cfg.pingTtl > 0) cfg.pingTtl else "auto"}, DF ${cfg.pingDf}" + if (network != null) " (Wi-Fi)" else ""
        return PingStats.from(target, method, rtts, firstReply, System.currentTimeMillis() - start, notes.distinct().joinToString("; "))
    }

    // ================================================================= TCP connect
    private fun tcp(
        target: String, addr: InetAddress, network: Network?, cfg: CdConfig, start: Long, stop: () -> Boolean, deadline: Long,
    ): PingStats {
        val port = cfg.effectivePort
        val sf: SocketFactory = network?.socketFactory ?: SocketFactory.getDefault()
        val rtts = ArrayList<Double?>()
        var firstReply: Long? = null
        val notes = LinkedHashSet<String>()
        for (seq in 1..cfg.pingCount) {
            if (stop()) break
            val t0 = System.nanoTime()
            var rtt: Double? = null
            val s: Socket = sf.createSocket()
            try {
                val to = minOf(cfg.pingTimeoutMs.toLong(), (deadline - System.currentTimeMillis()).coerceAtLeast(1)).toInt()
                s.connect(InetSocketAddress(addr, port), to)
                rtt = (System.nanoTime() - t0) / 1e6
            } catch (e: ConnectException) {
                if (cfg.pingRefusedAsReached && (e.message ?: "").contains("refused", true)) rtt = (System.nanoTime() - t0) / 1e6
                notes += "ECONNREFUSED on port $port" + if (cfg.pingRefusedAsReached) " (counted as reached)" else ""
            } catch (e: SocketTimeoutException) {
                notes += "TCP connect timeout"
            } catch (e: IOException) {
                notes += "${e.javaClass.simpleName}: ${e.message ?: ""}".trim()
            } finally {
                runCatching { s.close() }
            }
            rtts += rtt
            if (rtt != null && firstReply == null) firstReply = System.currentTimeMillis() - start
            pace(seq, cfg.pingCount, t0, cfg.pingIntervalMs, stop)
        }
        generalNote(deadline, rtts.size, cfg.pingCount).takeIf { it.isNotBlank() }?.let { notes += it }
        return PingStats.from(target, "TCP connect :$port" + if (network != null) " (Wi-Fi)" else "", rtts, firstReply,
            System.currentTimeMillis() - start, notes.joinToString("; "))
    }

    // ================================================================= HTTP / HTTPS
    private fun http(
        target: String, addr: InetAddress, network: Network?, cfg: CdConfig, start: Long, stop: () -> Boolean, deadline: Long,
    ): PingStats {
        val https = cfg.pingType == "HTTPS"
        val port = cfg.effectivePort
        val ip = addr.hostAddress!!.substringBefore('%')
        val hostPart = if (addr is Inet6Address) "[$ip]" else ip
        val url = URL("${if (https) "https" else "http"}://$hostPart:$port/")
        val rtts = ArrayList<Double?>()
        var firstReply: Long? = null
        val notes = LinkedHashSet<String>()
        for (seq in 1..cfg.pingCount) {
            if (stop()) break
            val t0 = System.nanoTime()
            var rtt: Double? = null
            val c = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            try {
                val to = minOf(cfg.pingTimeoutMs.toLong(), (deadline - System.currentTimeMillis()).coerceAtLeast(1)).toInt()
                c.connectTimeout = to; c.readTimeout = to
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.requestMethod = "HEAD"
                c.setRequestProperty("Connection", "close")
                if (!isLiteral(target)) c.setRequestProperty("Host", target)
                // Connecting by IP (so the IP version is exactly the one asked for) → accept the server's name in the certificate.
                if (c is HttpsURLConnection) c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
                val code = c.responseCode
                rtt = (System.nanoTime() - t0) / 1e6
                if (seq == 1) notes += "HTTP $code"
            } catch (e: SocketTimeoutException) {
                notes += "${if (https) "HTTPS" else "HTTP"} timeout"
            } catch (e: IOException) {
                notes += "${e.javaClass.simpleName}: ${e.message ?: ""}".trim()
            } finally {
                c.disconnect()
            }
            rtts += rtt
            if (rtt != null && firstReply == null) firstReply = System.currentTimeMillis() - start
            pace(seq, cfg.pingCount, t0, cfg.pingIntervalMs, stop)
        }
        generalNote(deadline, rtts.size, cfg.pingCount).takeIf { it.isNotBlank() }?.let { notes += it }
        // a successful probe's status line is informative only – not an error
        val err = notes.filterNot { it.startsWith("HTTP ") && rtts.any { r -> r != null } }.joinToString("; ")
        return PingStats.from(target, "${if (https) "HTTPS" else "HTTP"} HEAD :$port" + if (network != null) " (Wi-Fi)" else "",
            rtts, firstReply, System.currentTimeMillis() - start, err)
    }

    // ================================================================= fallback: system ping binary (default network)
    private fun exec(target: String, addr: InetAddress, cfg: CdConfig, start: Long, why: String): PingStats {
        val v6 = addr is Inet6Address
        val bin = if (v6) "ping6" else "ping"
        val ip = addr.hostAddress?.substringBefore('%') ?: target
        val interval = "%.1f".format(java.util.Locale.US, (cfg.pingIntervalMs / 1000.0).coerceAtLeast(0.2))
        val cmd = arrayListOf(bin, "-n", "-c", "${cfg.pingCount}", "-i", interval, "-W", "${(cfg.pingTimeoutMs / 1000).coerceAtLeast(1)}")
        if (cfg.pingPacketSize > 0) cmd += listOf("-s", "${cfg.pingPacketSize}")
        if (cfg.pingTtl > 0) cmd += listOf("-t", "${cfg.pingTtl}")
        cmd += listOf("-M", when (cfg.pingDf) { "DO" -> "do"; "WANT" -> "want"; else -> "dont" })
        if (cfg.pingGeneralTimeoutSec > 0) cmd += listOf("-w", "${cfg.pingGeneralTimeoutSec}")
        cmd += ip
        return try {
            val p = Runtime.getRuntime().exec(cmd.toTypedArray())
            val rttRe = Regex("icmp_seq=(\\d+).*time=([0-9.]+)")
            val got = HashMap<Int, Double>()
            var first: Long? = null
            p.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    rttRe.find(line)?.let { m ->
                        got[m.groupValues[1].toInt()] = m.groupValues[2].toDouble()
                        if (first == null) first = System.currentTimeMillis() - start
                    }
                }
            }
            p.waitFor((cfg.pingCount * (cfg.pingIntervalMs + cfg.pingTimeoutMs) + 5000).toLong(), TimeUnit.MILLISECONDS)
            val rtts = (1..cfg.pingCount).map { got[it] }
            PingStats.from(target, "$bin binary (default network; $why)", rtts, first, System.currentTimeMillis() - start)
        } catch (e: Exception) {
            PingStats(target = target, totalMs = System.currentTimeMillis() - start, method = bin, error = "$why; $bin failed: ${e.message}")
        }
    }
}
