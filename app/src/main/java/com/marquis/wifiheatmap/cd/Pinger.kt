package com.marquis.wifiheatmap.cd

import android.net.Network
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.marquis.wifitest.protocol.PingStats
import java.io.FileDescriptor
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Random
import java.util.concurrent.TimeUnit

/**
 * ICMP echo (Step 5) using unprivileged ICMP datagram sockets, bound to the Wi-Fi [Network] so the
 * ping can never leak over mobile data. Falls back to the system `ping`/`ping6` binary if the
 * phone blocks ICMP sockets.
 */
object Pinger {

    fun ping(
        target: String,
        ipv6: Boolean,
        network: Network?,
        count: Int,
        timeoutMs: Int,
        intervalMs: Int,
        cancelled: () -> Boolean = { false },
    ): PingStats {
        val start = System.currentTimeMillis()
        val addr: InetAddress = try {
            resolve(target, ipv6, network)
        } catch (e: Exception) {
            return PingStats(target = target, sent = 0, received = 0, totalMs = System.currentTimeMillis() - start,
                method = "dns", error = "Cannot resolve $target over ${if (ipv6) "IPv6" else "IPv4"}: ${e.message ?: e.javaClass.simpleName}")
        }
        return try {
            icmp(target, addr, network, count, timeoutMs, intervalMs, start, cancelled)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM || e.errno == OsConstants.EPROTONOSUPPORT || e.errno == OsConstants.EAFNOSUPPORT) {
                exec(target, addr, count, timeoutMs, intervalMs, start, "ICMP socket ${OsConstants.errnoName(e.errno)}")
            } else {
                PingStats(target = target, totalMs = System.currentTimeMillis() - start, method = "icmp",
                    error = "${e.functionName}: ${OsConstants.errnoName(e.errno) ?: e.errno}")
            }
        } catch (e: Exception) {
            PingStats(target = target, totalMs = System.currentTimeMillis() - start, method = "icmp",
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

    private fun icmp(
        target: String, addr: InetAddress, network: Network?, count: Int, timeoutMs: Int, intervalMs: Int,
        start: Long, cancelled: () -> Boolean,
    ): PingStats {
        val v6 = addr is Inet6Address
        val fd: FileDescriptor = Os.socket(
            if (v6) OsConstants.AF_INET6 else OsConstants.AF_INET,
            OsConstants.SOCK_DGRAM,
            if (v6) OsConstants.IPPROTO_ICMPV6 else OsConstants.IPPROTO_ICMP,
        )
        val rtts = ArrayList<Double?>()
        var firstReply: Long? = null
        var error = ""
        try {
            network?.bindSocket(fd)
            val id = Random().nextInt(0xffff)
            val buf = ByteArray(1500)
            for (seq in 1..count) {
                if (cancelled()) break
                val pkt = ByteArray(64)
                pkt[0] = (if (v6) 128 else 8).toByte()
                pkt[4] = (id shr 8).toByte(); pkt[5] = id.toByte()
                pkt[6] = (seq shr 8).toByte(); pkt[7] = seq.toByte()
                for (k in 8 until pkt.size) pkt[k] = (k and 0xff).toByte()
                if (!v6) { val c = checksum(pkt); pkt[2] = (c shr 8).toByte(); pkt[3] = c.toByte() }
                val t0 = System.nanoTime()
                try {
                    Os.sendto(fd, pkt, 0, pkt.size, 0, addr, 0)
                } catch (e: ErrnoException) {
                    error = "sendto failed: ${OsConstants.errnoName(e.errno) ?: e.errno}"
                    rtts += null
                    if (e.errno == OsConstants.ENETUNREACH || e.errno == OsConstants.EHOSTUNREACH) {
                        // the rest would fail the same way – count them as lost
                        repeat(count - seq) { rtts += null }
                        break
                    }
                    continue
                }
                var rtt: Double? = null
                val deadline = t0 + timeoutMs * 1_000_000L
                while (true) {
                    val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                    if (left <= 0) break
                    val pfd = StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
                    val n = try { Os.poll(arrayOf(pfd), left) } catch (e: ErrnoException) { if (e.errno == OsConstants.EINTR) continue else throw e }
                    if (n <= 0) break
                    val r = Os.recvfrom(fd, buf, 0, buf.size, 0, null)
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
                val wait = intervalMs - ((System.nanoTime() - t0) / 1_000_000L)
                if (seq < count && wait > 0) Thread.sleep(wait)
            }
        } finally {
            runCatching { Os.close(fd) }
        }
        return PingStats.from(target, if (network != null) "ICMP (bound to Wi-Fi)" else "ICMP", rtts, firstReply,
            System.currentTimeMillis() - start, error)
    }

    /** Fallback: system ping binary (uses the default network). */
    private fun exec(target: String, addr: InetAddress, count: Int, timeoutMs: Int, intervalMs: Int, start: Long, why: String): PingStats {
        val v6 = addr is Inet6Address
        val bin = if (v6) "ping6" else "ping"
        val ip = addr.hostAddress?.substringBefore('%') ?: target
        val interval = "%.1f".format(java.util.Locale.US, (intervalMs / 1000.0).coerceAtLeast(0.2))
        val cmd = arrayOf(bin, "-n", "-c", "$count", "-i", interval, "-W", "${(timeoutMs / 1000).coerceAtLeast(1)}", ip)
        return try {
            val p = Runtime.getRuntime().exec(cmd)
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
            p.waitFor((count * (intervalMs + timeoutMs) + 5000).toLong(), TimeUnit.MILLISECONDS)
            val rtts = (1..count).map { got[it] }
            PingStats.from(target, "$bin binary (default network; $why)", rtts, first, System.currentTimeMillis() - start)
        } catch (e: Exception) {
            PingStats(target = target, totalMs = System.currentTimeMillis() - start, method = bin, error = "$why; $bin failed: ${e.message}")
        }
    }
}
