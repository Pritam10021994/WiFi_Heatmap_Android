package com.marquis.wifitest.protocol

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import kotlin.math.abs

/**
 * Test Case 2 – Ookla speedtest against one fixed Ookla server (default: Bharti Airtel, Gurgaon).
 *
 * Transport, tried in this order:
 *  1. **Ookla TCP protocol** on the server port (what the Ookla apps / CLI use):
 *     `HI` → `HELLO …`, `PING t` → `PONG t`, `DOWNLOAD n` → n bytes, `UPLOAD n 0` + payload → `OK n t`.
 *     Plain TCP, so no HTTP redirects can get in the way.
 *  2. **OoklaServer HTTP** on the same port: GET `/download?size=` (or legacy `/speedtest/random4000x4000.jpg`),
 *     POST `/upload` (or legacy `/speedtest/upload.php`). Redirects (301/302/303/307/308, incl. http→https,
 *     which Android's HttpURLConnection does not follow by itself) are followed manually.
 *
 * Modes:
 *  * TIMED    – ping → Download [dlSeconds] → gap [gapSeconds] → Upload [ulSeconds] (default 30 / 5 / 30).
 *  * STANDARD – one-shot test like the Ookla app: ping → Download [standardSeconds] → Upload [standardSeconds],
 *               no gap. Used automatically when a timed run fails ([autoFallback]).
 *
 * Every stream keeps reconnecting until its deadline, so a single server hiccup never ends a phase early.
 * Pure JDK → unit-tested on the JVM; on Android the socket / connection factories are bound to the Wi-Fi network.
 */
enum class SpeedtestMode { TIMED, STANDARD }

data class SpeedtestConfig(
    val host: String = DEFAULT_HOST,
    val name: String = DEFAULT_NAME,
    val dlSeconds: Int = 30,
    val gapSeconds: Int = 5,
    val ulSeconds: Int = 30,
    val streams: Int = 4,
    /** Excluded from the average (TCP slow start), like Ookla's own ramp-up handling. */
    val warmupMs: Int = 2000,
    val doDownload: Boolean = true,
    val doUpload: Boolean = true,
    val mode: SpeedtestMode = SpeedtestMode.TIMED,
    /** TIMED run failed → automatically run one STANDARD (DL + UL at once) test. */
    val autoFallback: Boolean = true,
    val standardSeconds: Int = 12,
) {
    companion object {
        const val DEFAULT_HOST = "speedtestggn1.airtel.in:8080"
        const val DEFAULT_NAME = "Bharti Airtel – Gurgaon"
    }
}

data class SpeedtestResult(
    val server: String,
    val pingMs: Double?,
    val jitterMs: Double?,
    val dl: ThroughputResult?,
    val ul: ThroughputResult?,
    val error: String = "",
    /** "Ookla TCP" / "Ookla HTTP" + mode. */
    val method: String = "",
    /** Human note, e.g. why the standard fallback was used. */
    val note: String = "",
)

class OoklaSpeedtest(
    private val cfg: SpeedtestConfig,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    /** Sockets (Android: network.socketFactory). */
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    /** DNS (Android: network.getAllByName). */
    private val resolve: (String) -> InetAddress = { InetAddress.getByName(it) },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val hostPort = cfg.host.trim().removePrefix("http://").removePrefix("https://").substringBefore('/').trimEnd('/')
    private val host = if (hostPort.startsWith("[")) hostPort.substringAfter('[').substringBefore(']')
        else if (hostPort.count { it == ':' } == 1) hostPort.substringBefore(':') else hostPort
    private val port = if (hostPort.startsWith("[")) hostPort.substringAfter("]:", "8080").toIntOrNull() ?: 8080
        else if (hostPort.count { it == ':' } == 1) hostPort.substringAfter(':').toIntOrNull() ?: 8080 else 8080
    private val base = "http://$hostPort"
    private val open_ = CopyOnWriteArrayList<Closeable>()
    @Volatile private var cancelled = false
    private val rnd = Random()

    private var addr: InetAddress? = null
    private var useTcp: Boolean? = null
    private var dlUrl: String? = null
    private var ulUrl: String? = null
    /** Why each transport / endpoint was rejected (shown when everything fails). */
    private val probeLog = CopyOnWriteArrayList<String>()

    fun cancel() {
        cancelled = true
        open_.forEach { runCatching { it.close() } }
    }

    // ============================================================================ TCP (Ookla socket protocol)

    private fun address(): InetAddress = addr ?: resolve(host).also { addr = it }

    private fun tcp(soTimeoutMs: Int = 8000): Socket {
        val s = socketFactory.createSocket()
        open_ += Closeable { s.close() }
        try {
            s.tcpNoDelay = true
            s.soTimeout = soTimeoutMs
            s.connect(InetSocketAddress(address(), port), 6000)
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
        return s
    }

    private fun readLine(i: InputStream, max: Int = 512): String {
        val sb = StringBuilder()
        while (sb.length < max) {
            val b = i.read()
            if (b < 0) throw IOException("connection closed by server")
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun hello(s: Socket): Pair<InputStream, OutputStream> {
        val i = BufferedInputStream(s.getInputStream(), 64 * 1024)
        val o = s.getOutputStream()
        o.write("HI\n".toByteArray()); o.flush()
        val l = readLine(i)
        if (!l.startsWith("HELLO")) throw IOException("not an Ookla TCP server (got \"${l.take(40)}\")")
        return i to o
    }

    /** True when the server speaks the Ookla TCP protocol. */
    private fun tcpSupported(): Boolean = useTcp ?: run {
        val ok = try {
            val s = tcp(3000)
            try { hello(s); runCatching { s.getOutputStream().write("QUIT\n".toByteArray()) }; true } finally { runCatching { s.close() } }
        } catch (e: Exception) {
            probeLog += "TCP protocol: ${e.javaClass.simpleName} ${e.message ?: ""}".trim()
            false
        }
        useTcp = ok
        ok
    }

    private fun tcpDownload(counter: AtomicLong, deadline: Long) {
        val s = tcp()
        try {
            val (i, o) = hello(s)
            val buf = ByteArray(64 * 1024)
            var size = 1_000_000L
            while (!cancelled && System.currentTimeMillis() < deadline) {
                val t0 = System.currentTimeMillis()
                o.write("DOWNLOAD $size\n".toByteArray()); o.flush()
                var left = size
                while (left > 0) {
                    if (cancelled || System.currentTimeMillis() >= deadline) return
                    val n = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw IOException("server closed during DOWNLOAD")
                    left -= n
                    counter.addAndGet(n.toLong())
                }
                // grow the request so one command lasts ~0.5–1 s (fewer round-trip pauses)
                if (System.currentTimeMillis() - t0 < 500) size = minOf(size * 2, 100_000_000L)
            }
        } finally {
            runCatching { s.close() }
        }
    }

    private val payload: ByteArray by lazy {
        val abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toByteArray()
        ByteArray(256 * 1024) { abc[rnd.nextInt(abc.size)] }
    }

    private fun tcpUpload(counter: AtomicLong, deadline: Long) {
        val s = tcp(15_000)
        try {
            val (i, o) = hello(s)
            var size = 1_000_000L
            while (!cancelled && System.currentTimeMillis() < deadline) {
                val t0 = System.currentTimeMillis()
                val header = "UPLOAD $size 0\n".toByteArray()
                var pending = 0L                         // bytes of this command not yet acknowledged
                try {
                    o.write(header)
                    var left = size - header.size          // payload incl. its final '\n'
                    while (left > 0) {
                        if (cancelled || System.currentTimeMillis() >= deadline) return
                        val n = minOf(payload.size.toLong(), left).toInt()
                        if (left == n.toLong()) { o.write(payload, 0, n - 1); o.write('\n'.code) } else o.write(payload, 0, n)
                        left -= n
                        pending += n
                        counter.addAndGet(n.toLong())
                    }
                    o.flush()
                    val ack = readLine(i)
                    if (!ack.startsWith("OK")) throw IOException("UPLOAD not acknowledged (\"${ack.take(40)}\")")
                } catch (e: IOException) {
                    counter.addAndGet(-pending)            // server never confirmed these bytes
                    throw e
                }
                if (System.currentTimeMillis() - t0 < 500) size = minOf(size * 2, 64_000_000L)
            }
        } finally {
            runCatching { s.close() }
        }
    }

    // ============================================================================ HTTP (OoklaServer web endpoints)

    private fun nocache(u: String) = u + (if ('?' in u) "&" else "?") + "nocache=" + rnd.nextInt(Int.MAX_VALUE)

    private fun conn(u: String, readTimeoutMs: Int): HttpURLConnection {
        val c = open(URL(u))
        c.connectTimeout = 6000
        c.readTimeout = readTimeoutMs
        c.useCaches = false
        c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", "ONT-WiFi-Heatmap/1.3 (Android) speedtest")
        c.setRequestProperty("Cache-Control", "no-cache")
        open_ += Closeable { c.disconnect() }
        return c
    }

    private fun redirect(c: HttpURLConnection, from: String): String? {
        val code = c.responseCode
        if (code !in listOf(301, 302, 303, 307, 308)) return null
        val loc = c.getHeaderField("Location") ?: throw IOException("HTTP $code without Location")
        return URL(URL(from), loc).toString()
    }

    /** GET following redirects (incl. http→https); returns the open 2xx connection and its final URL. */
    private fun httpGet(u0: String, readTimeoutMs: Int = 8000): Pair<HttpURLConnection, String> {
        var u = u0
        repeat(6) {
            val c = conn(nocache(u), readTimeoutMs)
            val next = redirect(c, u)
            if (next == null) {
                val code = c.responseCode
                if (code !in 200..299) { c.disconnect(); throw IOException("HTTP $code at ${u.substringBefore('?')}") }
                return c to u
            }
            c.disconnect()
            u = next.replace(Regex("[?&]nocache=\\d+"), "")
        }
        throw IOException("too many redirects from $u0")
    }

    /** Small POST following 307/308 (method kept) and 301/302/303; returns the final URL that accepted it. */
    private fun httpPostProbe(u0: String): String {
        var u = u0
        val body = ByteArray(64 * 1024) { 'a'.code.toByte() }.also { "content1=".toByteArray().copyInto(it) }
        repeat(6) {
            val c = conn(nocache(u), 15_000)
            c.requestMethod = "POST"; c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use { it.write(body) }
            val next = redirect(c, u)
            if (next == null) {
                val code = c.responseCode
                runCatching { (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } }
                c.disconnect()
                if (code !in 200..299) throw IOException("HTTP $code at ${u.substringBefore('?')}")
                return u
            }
            c.disconnect()
            u = next.replace(Regex("[?&]nocache=\\d+"), "")
        }
        throw IOException("too many redirects from $u0")
    }

    private fun findDownloadUrl(): String = dlUrl ?: run {
        for (p in listOf("/download?size=25000000", "/speedtest/random4000x4000.jpg", "/random4000x4000.jpg")) {
            try {
                val (c, finalUrl) = httpGet(base + p)
                c.inputStream.use { it.read(ByteArray(16 * 1024)) }
                c.disconnect()
                dlUrl = finalUrl
                return finalUrl
            } catch (e: Exception) {
                probeLog += "GET $p: ${e.javaClass.simpleName} ${e.message ?: ""}".trim()
            }
        }
        throw IOException("no working download endpoint")
    }

    private fun findUploadUrl(): String = ulUrl ?: run {
        for (p in listOf("/upload", "/speedtest/upload.php", "/upload.php")) {
            try {
                val u = httpPostProbe(base + p)
                ulUrl = u
                return u
            } catch (e: Exception) {
                probeLog += "POST $p: ${e.javaClass.simpleName} ${e.message ?: ""}".trim()
            }
        }
        throw IOException("no working upload endpoint")
    }

    private fun httpDownload(counter: AtomicLong, deadline: Long) {
        val (c, _) = httpGet(findDownloadUrl())
        try {
            val buf = ByteArray(64 * 1024)
            c.inputStream.use { input ->
                while (!cancelled && System.currentTimeMillis() < deadline) {
                    val n = input.read(buf)
                    if (n < 0) break
                    counter.addAndGet(n.toLong())
                }
            }
        } finally {
            c.disconnect()
        }
    }

    private fun httpUpload(counter: AtomicLong, deadline: Long) {
        val c = conn(nocache(findUploadUrl()), 15_000)
        c.requestMethod = "POST"; c.doOutput = true
        val size = 4 * 1024 * 1024
        c.setFixedLengthStreamingMode(size)
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        var sentSoFar = 9
        try {
            var sent = 0
            c.outputStream.use { out ->
                out.write("content1=".toByteArray()); sent += 9
                while (sent < size) {
                    if (cancelled || System.currentTimeMillis() >= deadline) { c.disconnect(); return }
                    val n = minOf(payload.size, size - sent)
                    out.write(payload, 0, n)
                    sent += n
                    sentSoFar = sent
                    counter.addAndGet(n.toLong())
                }
            }
            val code = c.responseCode
            runCatching { (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } }
            if (code !in 200..299) { counter.addAndGet(-(sent - 9).toLong()); throw IOException("HTTP $code at ${ulUrl?.substringBefore('?')}") }
        } catch (e: IOException) {
            // a POST cut at the deadline is normal (bytes were on the wire); only a real failure is discounted
            if (!cancelled && System.currentTimeMillis() < deadline && !e.message.orEmpty().startsWith("HTTP ")) counter.addAndGet(-(sentSoFar - 9).coerceAtLeast(0).toLong())
            throw e
        } finally {
            c.disconnect()
        }
    }

    // ============================================================================ latency

    /**
     * Ookla TCP: `PING`/`PONG` round-trips on one connection (min = ping, mean |Δ| = jitter).
     * Otherwise TCP-handshake RTT to the server port. Neither is inflated by HTTP processing.
     */
    fun latency(samples: Int = 10): Pair<Double?, Double?> {
        val rtts = ArrayList<Double>()
        if (tcpSupported()) {
            try {
                val s = tcp(3000)
                try {
                    val (i, o) = hello(s)
                    repeat(samples) {
                        if (cancelled) return@repeat
                        val t0 = System.nanoTime()
                        o.write("PING ${System.currentTimeMillis()}\n".toByteArray()); o.flush()
                        if (readLine(i).startsWith("PONG")) rtts += (System.nanoTime() - t0) / 1e6
                        try { sleep(100) } catch (_: InterruptedException) { cancel() }
                    }
                } finally { runCatching { s.close() } }
            } catch (_: Exception) {
            }
        }
        if (rtts.isEmpty()) {
            val a = try { address() } catch (_: Exception) { return null to null }
            repeat(samples) {
                if (cancelled) return@repeat
                val s = socketFactory.createSocket()
                try {
                    val t0 = System.nanoTime()
                    s.connect(InetSocketAddress(a, port), 3000)
                    rtts += (System.nanoTime() - t0) / 1e6
                } catch (_: IOException) {
                } finally {
                    runCatching { s.close() }
                }
                try { sleep(100) } catch (_: InterruptedException) { cancel() }
            }
        }
        if (rtts.isEmpty()) return null to null
        val jitter = if (rtts.size > 1) rtts.zipWithNext { a, b -> abs(b - a) }.average() else 0.0
        return round1(rtts.minOrNull()!!) to round1(jitter)
    }

    // ============================================================================ transfers

    val method: String get() = when (useTcp) { true -> "Ookla TCP protocol"; false -> "Ookla HTTP"; null -> "Ookla" }

    fun download(seconds: Int = cfg.dlSeconds, onProgress: (Long, Double) -> Unit = { _, _ -> }): ThroughputResult {
        val tcpOk = tcpSupported()
        if (!tcpOk) runCatching { findDownloadUrl() }
        return transfer(TputDirection.DOWN, seconds * 1000L, onProgress) { counter, deadline ->
            if (tcpOk) tcpDownload(counter, deadline) else httpDownload(counter, deadline)
        }
    }

    fun upload(seconds: Int = cfg.ulSeconds, onProgress: (Long, Double) -> Unit = { _, _ -> }): ThroughputResult {
        val tcpOk = tcpSupported()
        if (!tcpOk) runCatching { findUploadUrl() }
        return transfer(TputDirection.UP, seconds * 1000L, onProgress) { counter, deadline ->
            if (tcpOk) tcpUpload(counter, deadline) else httpUpload(counter, deadline)
        }
    }

    /**
     * Runs [streams] workers until the deadline. A worker that loses its connection reconnects and continues
     * (so the phase always lasts the full time); it only gives up early when no data has flowed at all.
     */
    private fun transfer(
        dir: TputDirection,
        durationMs: Long,
        onProgress: (Long, Double) -> Unit,
        once: (AtomicLong, Long) -> Unit,
    ): ThroughputResult {
        val counter = AtomicLong()
        val ok = AtomicInteger()
        val errors = CopyOnWriteArrayList<String>()
        val start = System.currentTimeMillis()
        val deadline = start + durationMs
        val threads = (0 until cfg.streams.coerceIn(1, 16)).map { i ->
            Thread({
                var counted = false
                var failures = 0
                while (!cancelled && System.currentTimeMillis() < deadline) {
                    val before = counter.get()
                    try {
                        once(counter, deadline)
                    } catch (e: Exception) {
                        if (cancelled || System.currentTimeMillis() >= deadline) break
                        errors += "${e.javaClass.simpleName}: ${e.message ?: ""}".trim()
                        failures++
                        if (counter.get() == 0L && failures >= 4) break      // nothing works – stop hammering
                        try { Thread.sleep(300) } catch (_: InterruptedException) { break }
                    }
                    if (!counted && counter.get() > before) { ok.incrementAndGet(); counted = true }
                }
            }, "ookla-${dir.name.lowercase()}-$i").apply { isDaemon = true; start() }
        }
        val samples = arrayListOf(0L to 0L)
        while (threads.any { it.isAlive }) {
            try { Thread.sleep(250) } catch (e: InterruptedException) { cancel(); throw e }
            val el = System.currentTimeMillis() - start
            val b = counter.get()
            val prev = samples.last()
            samples += el to b
            if (el > prev.first) onProgress(el, (b - prev.second) * 8.0 / ((el - prev.first) * 1000.0))
            if (el > durationMs + 15_000) { cancel(); break }
        }
        val total = counter.get()
        val end = (samples.firstOrNull { it.second == total }?.first ?: (System.currentTimeMillis() - start)).coerceAtLeast(1)
        val warm = if (durationMs >= 3L * cfg.warmupMs) cfg.warmupMs.toLong() else 0L
        val w = samples.firstOrNull { it.first >= warm } ?: (0L to 0L)
        val mbps = when {
            ok.get() == 0 -> 0.0
            end > w.first -> (total - w.second) * 8.0 / ((end - w.first) * 1000.0)
            else -> total * 8.0 / (end * 1000.0)
        }
        val perSec = (1..(end / 1000).toInt()).map { k ->
            val b1 = samples.last { it.first <= k * 1000L }.second
            val b0 = samples.last { it.first <= (k - 1) * 1000L }.second
            round1((b1 - b0) * 8.0 / 1e6)
        }
        val short = !cancelled && ok.get() > 0 && end < durationMs * 0.6 && errors.isNotEmpty()
        return ThroughputResult(
            direction = dir,
            mbps = round1(mbps),
            bytes = total,
            durationMs = end,
            streams = cfg.streams,
            okStreams = ok.get(),
            peakMbps = perSec.maxOrNull() ?: 0.0,
            perSecondMbps = perSec,
            error = when {
                cancelled -> "cancelled"
                ok.get() == 0 -> "Ookla ${if (dir == TputDirection.DOWN) "download" else "upload"} failed on ${cfg.host} – " +
                    (errors.firstOrNull() ?: probeLog.lastOrNull() ?: "no data") +
                    (if (probeLog.isNotEmpty()) " [tried: ${probeLog.joinToString("; ")}]" else "")
                short -> "Ookla ${dir.name.lowercase()} stopped after ${end / 1000} s of ${durationMs / 1000} s – ${errors.first()}"
                else -> ""
            },
        )
    }

    private fun gap(seconds: Int, onPhase: (String, Double) -> Unit) {
        val gapEnd = System.currentTimeMillis() + seconds * 1000L
        while (!cancelled && System.currentTimeMillis() < gapEnd) {
            onPhase("Gap ${((gapEnd - System.currentTimeMillis()) / 1000) + 1} s", 0.0)
            try { sleep(minOf(500L, (gapEnd - System.currentTimeMillis()).coerceAtLeast(1))) } catch (_: InterruptedException) { cancel() }
        }
    }

    private fun once(mode: SpeedtestMode, onPhase: (String, Double) -> Unit): SpeedtestResult {
        val server = "${cfg.name} (${cfg.host})"
        val std = mode == SpeedtestMode.STANDARD
        val dlS = if (std) cfg.standardSeconds else cfg.dlSeconds
        val ulS = if (std) cfg.standardSeconds else cfg.ulSeconds
        val tag = if (std) " (one-shot)" else ""
        onPhase("Ping", 0.0)
        val (ping, jitter) = latency()
        var dl: ThroughputResult? = null
        var ul: ThroughputResult? = null
        if (cfg.doDownload && !cancelled) {
            onPhase("↓ Download$tag", 0.0)
            dl = download(dlS) { _, m -> onPhase("↓ Download$tag", m) }
        }
        if (!std && cfg.doDownload && cfg.doUpload && cfg.gapSeconds > 0 && !cancelled) gap(cfg.gapSeconds, onPhase)
        if (cfg.doUpload && !cancelled) {
            onPhase("↑ Upload$tag", 0.0)
            ul = upload(ulS) { _, m -> onPhase("↑ Upload$tag", m) }
        }
        val err = listOfNotNull(dl?.error?.takeIf { it.isNotBlank() }, ul?.error?.takeIf { it.isNotBlank() }).joinToString("; ")
            .ifBlank { if (ping == null && dl?.ok != true && ul?.ok != true) "Ookla server ${cfg.host} not reachable over Wi-Fi" else "" }
        return SpeedtestResult(server, ping, jitter, dl, ul, err, "$method · ${if (std) "one-shot ${cfg.standardSeconds}+${cfg.standardSeconds} s" else "timed ${cfg.dlSeconds}/${cfg.gapSeconds}/${cfg.ulSeconds} s"}")
    }

    /** Full test in the configured mode; a failed TIMED run is retried once as STANDARD when [SpeedtestConfig.autoFallback]. */
    fun run(onPhase: (phase: String, mbps: Double) -> Unit = { _, _ -> }): SpeedtestResult {
        cancelled = false
        val first = once(cfg.mode, onPhase)
        if (cancelled || cfg.mode == SpeedtestMode.STANDARD || !cfg.autoFallback || first.error.isBlank()) return first
        val dlBad = cfg.doDownload && first.dl?.ok != true
        val ulBad = cfg.doUpload && first.ul?.ok != true
        if (!dlBad && !ulBad) return first
        onPhase("Retrying as one-shot test", 0.0)
        val second = once(SpeedtestMode.STANDARD, onPhase)
        // keep the better result per direction
        val dl = if (dlBad || (second.dl?.ok == true && first.dl?.ok != true)) second.dl else first.dl
        val ul = if (ulBad || (second.ul?.ok == true && first.ul?.ok != true)) second.ul else first.ul
        val err = listOfNotNull(dl?.error?.takeIf { it.isNotBlank() }, ul?.error?.takeIf { it.isNotBlank() }).joinToString("; ")
        return SpeedtestResult(
            first.server, first.pingMs ?: second.pingMs, first.jitterMs ?: second.jitterMs, dl, ul, err,
            second.method,
            "Timed ${cfg.dlSeconds}/${cfg.gapSeconds}/${cfg.ulSeconds} s run failed (${first.error.take(160)}) → one-shot DL+UL test used for " +
                listOfNotNull("DL".takeIf { dlBad }, "UL".takeIf { ulBad }).joinToString(" + "),
        )
    }
}
