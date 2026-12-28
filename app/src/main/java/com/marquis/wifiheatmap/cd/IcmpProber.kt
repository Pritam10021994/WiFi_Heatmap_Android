package com.marquis.wifiheatmap.cd

import android.net.Network
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.marquis.wifitest.protocol.ProbeWindow
import com.marquis.wifitest.protocol.UxProbe
import java.io.FileDescriptor
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Random

/**
 * ICMP echo every [intervalMs], sent over Wi-Fi only: without a Wi-Fi network the probe counts as lost and never goes
 * over mobile data. [target] is asked before every probe, so a new gateway after a roam is followed. A reply may take
 * up to [timeoutMs], also when that is longer than the interval. [onProbe] gets the probes in send order.
 */
class IcmpProber(
    private val name: String, private val link: WifiLink, private val target: () -> String,
    private val intervalMs: Int, private val timeoutMs: Int, private val onProbe: (UxProbe) -> Unit,
) {
    @Volatile private var on = false
    private var thread: Thread? = null
    private var fd: FileDescriptor? = null
    private var boundTo: Network? = null
    private var addr: InetAddress? = null
    private var addrFor = ""

    fun stop() { on = false; thread?.join(1500) }

    fun start() {
        on = true
        thread = Thread({ loop() }, "prober-$name").apply { isDaemon = true; start() }
    }

    private fun close() { fd?.let { runCatching { Os.close(it) } }; fd = null }

    /** Opens / rebinds the socket when the target or the Wi-Fi network changed; false = nothing to send on. */
    private fun ready(): Boolean {
        val net = link.network
        if (net == null) { close(); boundTo = null; return false }
        val tg = target()
        if (tg != addrFor || net != boundTo) {
            close(); addr = null
            if (tg.isNotBlank()) addr = net.getByName(tg)
            addrFor = tg; boundTo = net
        }
        val a = addr ?: run { addrFor = ""; return false }        // look it up again next time
        if (fd == null) {
            val v6 = a is Inet6Address
            val s = Os.socket(if (v6) OsConstants.AF_INET6 else OsConstants.AF_INET, OsConstants.SOCK_DGRAM, if (v6) OsConstants.IPPROTO_ICMPV6 else OsConstants.IPPROTO_ICMP)
            fd = s
            net.bindSocket(s)
        }
        return true
    }

    private fun loop() {
        val every = intervalMs.coerceIn(50, 5000) * 1_000_000L
        val window = ProbeWindow(timeoutMs)
        val id = Random().nextInt(0xffff); var seq = 0
        val buf = ByteArray(1024)
        var next = System.nanoTime()
        while (on) {
            if (System.nanoTime() >= next) {
                seq = (seq + 1) and 0xffff
                val ok = runCatching { ready() }.getOrElse { close(); false }
                val t = System.currentTimeMillis(); val n = System.nanoTime()
                val sent = ok && runCatching { val p = packet(id, seq); Os.sendto(fd, p, 0, p.size, 0, addr, 0) }.onFailure { close() }.isSuccess
                window.sent(seq, t, n, sent)
                next += every
                if (next < n) next = n + every                    // the phone was asleep: do not send a burst to catch up
            }
            window.drain(System.nanoTime()).forEach(onProbe)
            val wait = ((next - System.nanoTime()) / 1_000_000L).toInt().coerceIn(1, 100)
            val s = fd
            try {
                if (s == null) { Thread.sleep(wait.toLong()); continue }
                val pfd = StructPollfd().apply { fd = s; events = OsConstants.POLLIN.toShort() }
                if (Os.poll(arrayOf(pfd), wait) <= 0) continue
                val r = Os.recvfrom(s, buf, 0, buf.size, 0, null)
                val type = buf[0].toInt() and 0xff
                if (r >= 8 && (type == 0 || type == 129)) window.reply(((buf[6].toInt() and 0xff) shl 8) or (buf[7].toInt() and 0xff), System.nanoTime())
            } catch (ignored: InterruptedException) { break } catch (ignored: Exception) { close() }
        }
        close()
    }

    private fun packet(id: Int, seq: Int): ByteArray {
        val v6 = addr is Inet6Address
        val p = ByteArray(8 + 32)
        p[0] = (if (v6) 128 else 8).toByte(); p[4] = (id shr 8).toByte(); p[5] = id.toByte(); p[6] = (seq shr 8).toByte(); p[7] = seq.toByte()
        if (!v6) { val c = checksum(p); p[2] = (c shr 8).toByte(); p[3] = c.toByte() }
        return p
    }

    private fun checksum(b: ByteArray): Int {
        var s = 0; var i = 0
        while (i < b.size - 1) { s += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff); i += 2 }
        while (s shr 16 != 0) s = (s and 0xffff) + (s shr 16)
        return s.inv() and 0xffff
    }
}
