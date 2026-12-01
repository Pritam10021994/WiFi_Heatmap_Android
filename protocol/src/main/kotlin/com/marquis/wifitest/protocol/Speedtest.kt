package com.marquis.wifitest.protocol

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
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
 * Uses the OoklaServer HTTP interface on port 8080 (the one speedtest-cli style clients use):
 *   latency : GET  /speedtest/latency.txt
 *   download: GET  /speedtest/random4000x4000.jpg   (fallback GET /download?size=…)
 *   upload  : POST /speedtest/upload.php            (fallback POST /upload)
 * with several parallel connections, like the Ookla apps do.
 *
 * Pure JDK (HttpURLConnection) so it is unit-tested on the JVM; on Android the connection factory is
 * `network.openConnection(url)` so every byte goes over the Wi-Fi network under test.
 */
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
)

class OoklaSpeedtest(
    private val cfg: SpeedtestConfig,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    /** Sockets for the latency probe (Android: network.socketFactory). */
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    /** DNS (Android: network.getAllByName). */
    private val resolve: (String) -> InetAddress = { InetAddress.getByName(it) },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val base = "http://" + cfg.host.removePrefix("http://").removePrefix("https://").trimEnd('/')
    private val conns = CopyOnWriteArrayList<HttpURLConnection>()
    @Volatile private var cancelled = false
    private val rnd = Random()

    fun cancel() {
        cancelled = true
        conns.forEach { runCatching { it.disconnect() } }
    }

    private fun conn(path: String, timeoutMs: Int = 8000): HttpURLConnection {
        val c = open(URL(base + path + (if ('?' in path) "&" else "?") + "x=" + rnd.nextInt(Int.MAX_VALUE)))
        c.connectTimeout = 6000
        c.readTimeout = timeoutMs
        c.useCaches = false
        c.setRequestProperty("User-Agent", "ONT-WiFi-Heatmap/1.2 (Android) speedtest")
        c.setRequestProperty("Cache-Control", "no-cache")
        conns += c
        return c
    }

    /**
     * Latency = TCP handshake RTT to the server port (SYN → SYN/ACK), min of [samples]; jitter = mean |Δ|
     * between consecutive samples. Unlike an HTTP GET it is not inflated by server processing.
     */
    fun latency(samples: Int = 10): Pair<Double?, Double?> {
        val hostPart = base.removePrefix("http://")
        val host = hostPart.substringBeforeLast(':')
        val port = hostPart.substringAfterLast(':', "80").toIntOrNull() ?: 80
        val addr = try { resolve(host) } catch (e: Exception) { return null to null }
        val rtts = ArrayList<Double>()
        repeat(samples) {
            if (cancelled) return@repeat
            val s = socketFactory.createSocket()
            try {
                val t0 = System.nanoTime()
                s.connect(InetSocketAddress(addr, port), 3000)
                rtts += (System.nanoTime() - t0) / 1e6
            } catch (_: IOException) {
            } finally {
                runCatching { s.close() }
            }
            try { sleep(100) } catch (_: InterruptedException) { cancel() }
        }
        if (rtts.isEmpty()) return null to null
        val jitter = if (rtts.size > 1) rtts.zipWithNext { a, b -> abs(b - a) }.average() else 0.0
        return round1(rtts.minOrNull()!!) to round1(jitter)
    }

    fun download(onProgress: (Long, Double) -> Unit = { _, _ -> }): ThroughputResult =
        transfer(TputDirection.DOWN, cfg.dlSeconds * 1000L, onProgress) { counter, deadline, useFallback ->
            val c = if (!useFallback.get()) conn("/speedtest/random4000x4000.jpg") else conn("/download?size=50000000")
            try {
                val code = c.responseCode
                if (code == 404 && !useFallback.get()) { useFallback.set(true); return@transfer false }
                if (code !in 200..299) throw IOException("HTTP $code")
                val buf = ByteArray(64 * 1024)
                c.inputStream.use { input ->
                    while (!cancelled && System.currentTimeMillis() < deadline) {
                        val n = input.read(buf)
                        if (n < 0) break
                        counter.addAndGet(n.toLong())
                    }
                }
                true
            } finally {
                c.disconnect(); conns -= c
            }
        }

    fun upload(onProgress: (Long, Double) -> Unit = { _, _ -> }): ThroughputResult {
        val chunk = ByteArray(1024 * 1024).also { b ->
            val abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toByteArray()
            for (i in b.indices) b[i] = abc[rnd.nextInt(abc.size)]
            "content1=".toByteArray().copyInto(b)
        }
        val legacyWorked = java.util.concurrent.atomic.AtomicBoolean(false)
        return transfer(TputDirection.UP, cfg.ulSeconds * 1000L, onProgress) { counter, deadline, useFallback ->
            val c = if (!useFallback.get()) conn("/speedtest/upload.php", 15_000) else conn("/upload", 15_000)
            c.requestMethod = "POST"
            c.doOutput = true
            val size = 8 * chunk.size
            c.setFixedLengthStreamingMode(size)
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            var sent = 0
            try {
                c.outputStream.use { out ->
                    while (sent < size && !cancelled) {
                        if (System.currentTimeMillis() >= deadline) { c.disconnect(); return@transfer true }
                        val n = minOf(64 * 1024, size - sent)
                        out.write(chunk, sent % chunk.size, minOf(n, chunk.size - sent % chunk.size))
                        val w = minOf(n, chunk.size - sent % chunk.size)
                        sent += w
                        counter.addAndGet(w.toLong())
                    }
                }
                val code = c.responseCode
                if (code == 404 && !useFallback.get()) { counter.addAndGet(-sent.toLong()); useFallback.set(true); return@transfer false }
                if (code !in 200..299) throw IOException("HTTP $code")
                runCatching { c.inputStream.use { it.readBytes() } }
                if (!useFallback.get()) legacyWorked.set(true)
                true
            } catch (e: IOException) {
                // Server dropped the POST without answering (e.g. no upload.php) → retry on the fallback endpoint.
                if (!useFallback.get() && !legacyWorked.get() && !cancelled) {
                    counter.addAndGet(-sent.toLong()); useFallback.set(true); false
                } else throw e
            } finally {
                c.disconnect(); conns -= c
            }
        }
    }

    /**
     * Runs [streams] workers until the deadline. Each worker repeatedly calls [once]; `false` means
     * "retry immediately" (used to switch to the fallback endpoint).
     */
    private fun transfer(
        dir: TputDirection,
        durationMs: Long,
        onProgress: (Long, Double) -> Unit,
        once: (AtomicLong, Long, java.util.concurrent.atomic.AtomicBoolean) -> Boolean,
    ): ThroughputResult {
        val counter = AtomicLong()
        val ok = AtomicInteger()
        val errors = CopyOnWriteArrayList<String>()
        val fallback = java.util.concurrent.atomic.AtomicBoolean(false)
        val start = System.currentTimeMillis()
        val deadline = start + durationMs
        val threads = (0 until cfg.streams.coerceIn(1, 16)).map { i ->
            Thread({
                var counted = false
                var failures = 0
                while (!cancelled && System.currentTimeMillis() < deadline) {
                    try {
                        val before = counter.get()
                        once(counter, deadline, fallback)
                        if (!counted && counter.get() > before) { ok.incrementAndGet(); counted = true }
                    } catch (e: Exception) {
                        if (cancelled || System.currentTimeMillis() >= deadline) break
                        errors += "${e.javaClass.simpleName}: ${e.message ?: ""}".trim()
                        if (++failures >= 3) break
                        try { Thread.sleep(300) } catch (_: InterruptedException) { break }
                    }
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
        val end = samples.firstOrNull { it.second == total }?.first ?: (System.currentTimeMillis() - start)
        val warm = if (durationMs >= 3L * cfg.warmupMs) cfg.warmupMs.toLong() else 0L
        val w = samples.firstOrNull { it.first >= warm } ?: (0L to 0L)
        val mbps = if (ok.get() == 0) 0.0 else (total - w.second) * 8.0 / ((end - w.first).coerceAtLeast(1) * 1000.0)
        val perSec = (1..(end / 1000).toInt()).map { k ->
            val b1 = samples.last { it.first <= k * 1000L }.second
            val b0 = samples.last { it.first <= (k - 1) * 1000L }.second
            round1((b1 - b0) * 8.0 / 1e6)
        }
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
                ok.get() == 0 -> "Ookla ${dir.name.lowercase()} failed on ${cfg.host} – ${errors.firstOrNull() ?: "no data"}"
                else -> ""
            },
        )
    }

    /** Full test: latency → download (30 s) → gap (5 s) → upload (30 s). */
    fun run(onPhase: (phase: String, mbps: Double) -> Unit = { _, _ -> }): SpeedtestResult {
        cancelled = false
        val server = "${cfg.name} (${cfg.host})"
        onPhase("Ping", 0.0)
        val (ping, jitter) = latency()
        if (ping == null && !cancelled) {
            // still try the transfers: some servers block latency.txt
        }
        var dl: ThroughputResult? = null
        var ul: ThroughputResult? = null
        if (cfg.doDownload && !cancelled) {
            onPhase("↓ Download", 0.0)
            dl = download { _, m -> onPhase("↓ Download", m) }
        }
        if (cfg.doDownload && cfg.doUpload && cfg.gapSeconds > 0 && !cancelled) {
            val gapEnd = System.currentTimeMillis() + cfg.gapSeconds * 1000L
            while (!cancelled && System.currentTimeMillis() < gapEnd) {
                onPhase("Gap ${((gapEnd - System.currentTimeMillis()) / 1000) + 1} s", 0.0)
                sleep(minOf(500L, (gapEnd - System.currentTimeMillis()).coerceAtLeast(1)))
            }
        }
        if (cfg.doUpload && !cancelled) {
            onPhase("↑ Upload", 0.0)
            ul = upload { _, m -> onPhase("↑ Upload", m) }
        }
        val err = listOfNotNull(dl?.error?.takeIf { it.isNotBlank() }, ul?.error?.takeIf { it.isNotBlank() }).joinToString("; ")
            .ifBlank { if (ping == null && dl?.ok != true && ul?.ok != true) "Ookla server ${cfg.host} not reachable over Wi-Fi" else "" }
        return SpeedtestResult(server, ping, jitter, dl, ul, err)
    }
}
