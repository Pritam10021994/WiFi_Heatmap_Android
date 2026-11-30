package com.marquis.wifitest.protocol

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import kotlin.math.max

/**
 * WTH1 – a tiny TCP throughput protocol (Test Case 2).
 *
 *   client → "WTH1 DOWN <ms>\n"  server → "OK\n" then streams data for <ms>, then closes
 *   client → "WTH1 UP <ms>\n"    server → "OK\n", client streams for <ms> and half-closes,
 *                                server → "RESULT <bytes> <ms>\n"
 *
 * Served by the Master app (port 5299) or tools/wifi_test_server.py on a LAN PC.
 */
enum class TputDirection { DOWN, UP }

data class ThroughputResult(
    val direction: TputDirection,
    val mbps: Double,
    val bytes: Long,
    val durationMs: Long,
    val streams: Int,
    val okStreams: Int,
    val peakMbps: Double,
    val perSecondMbps: List<Double>,
    val error: String = "",
) {
    val ok: Boolean get() = error.isBlank() && okStreams > 0
}

private const val MAX_MS = 60_000
private const val CHUNK = 64 * 1024

class ThroughputServer(private val port: Int = Ports.THROUGHPUT) : Closeable {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "wth1").apply { isDaemon = true } }
    private val payload = ByteArray(CHUNK).also { Random(42).nextBytes(it) }
    val boundPort: Int get() = server?.localPort ?: -1
    val activeStreams = AtomicLong()
    val totalBytes = AtomicLong()

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        server = ss
        pool.execute {
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (e: IOException) { break }
                pool.execute { handle(s) }
            }
        }
    }

    private fun handle(s: Socket) {
        activeStreams.incrementAndGet()
        try {
            s.use {
                it.tcpNoDelay = true
                it.soTimeout = 10_000
                val input = it.getInputStream()
                val out = it.getOutputStream()
                val parts = readLine(input)?.trim()?.split(" ") ?: return
                if (parts.size < 3 || parts[0] != "WTH1") { out.write("ERR bad request\n".toByteArray()); return }
                val ms = parts[2].toIntOrNull()?.coerceIn(100, MAX_MS) ?: run { out.write("ERR bad duration\n".toByteArray()); return }
                when (parts[1].uppercase()) {
                    "DOWN" -> {
                        out.write("OK\n".toByteArray()); out.flush()
                        val end = System.currentTimeMillis() + ms
                        while (System.currentTimeMillis() < end) {
                            out.write(payload)
                            totalBytes.addAndGet(payload.size.toLong())
                        }
                        out.flush()
                    }
                    "UP" -> {
                        out.write("OK\n".toByteArray()); out.flush()
                        it.soTimeout = ms + 10_000
                        val buf = ByteArray(CHUNK)
                        var bytes = 0L
                        var first = 0L
                        while (true) {
                            val n = try { input.read(buf) } catch (e: IOException) { -1 }
                            if (n < 0) break
                            if (first == 0L) first = System.nanoTime()
                            bytes += n
                        }
                        totalBytes.addAndGet(bytes)
                        val dur = if (first == 0L) 0 else (System.nanoTime() - first) / 1_000_000
                        out.write("RESULT $bytes $dur\n".toByteArray()); out.flush()
                    }
                    else -> out.write("ERR bad direction\n".toByteArray())
                }
            }
        } catch (_: IOException) {
        } finally {
            activeStreams.decrementAndGet()
        }
    }

    override fun close() {
        runCatching { server?.close() }
        pool.shutdownNow()
    }

    companion object {
        /** Reads one ASCII line without buffering past '\n' (so the data stream stays intact). */
        fun readLine(input: InputStream, max: Int = 256): String? {
            val sb = StringBuilder()
            while (sb.length < max) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) return sb.toString()
                sb.append(c.toChar())
            }
            return sb.toString()
        }
    }
}

class ThroughputClient(
    private val host: String,
    private val port: Int = Ports.THROUGHPUT,
    private val factory: SocketFactory = SocketFactory.getDefault(),
) {
    @Volatile private var cancelled = false
    private val sockets = CopyOnWriteArrayList<Socket>()

    fun cancel() {
        cancelled = true
        sockets.forEach { runCatching { it.close() } }
    }

    /**
     * Runs [streams] parallel TCP streams for [durationMs]. The first [warmupMs] are excluded from the
     * average (TCP slow start), like `iperf3 -O`. [onProgress] gets (elapsedMs, current Mbps) every 250 ms.
     */
    fun run(
        direction: TputDirection,
        durationMs: Int,
        streams: Int = 4,
        warmupMs: Int = 1000,
        onProgress: (Long, Double) -> Unit = { _, _ -> },
    ): ThroughputResult {
        cancelled = false
        val n = streams.coerceIn(1, 32)
        val dur = durationMs.coerceIn(1000, MAX_MS)
        val warm = if (dur >= 3 * warmupMs) warmupMs else 0
        val counter = AtomicLong()
        val serverBytes = AtomicLong()
        val serverMs = AtomicLong()
        val okStreams = AtomicLong()
        val errors = CopyOnWriteArrayList<String>()
        val payload = ByteArray(CHUNK).also { Random().nextBytes(it) }

        val threads = (0 until n).map { idx ->
            Thread({
                var s: Socket? = null
                try {
                    s = factory.createSocket()
                    sockets += s
                    s.connect(InetSocketAddress(host, port), 4000)
                    s.tcpNoDelay = true
                    s.soTimeout = 5000
                    val out = s.getOutputStream()
                    val input = s.getInputStream()
                    out.write("WTH1 ${direction.name} $dur\n".toByteArray()); out.flush()
                    val hello = ThroughputServer.readLine(input)
                    if (hello?.trim() != "OK") throw IOException("server replied '${hello ?: "nothing"}'")
                    okStreams.incrementAndGet()
                    if (direction == TputDirection.DOWN) {
                        val buf = ByteArray(CHUNK)
                        while (!cancelled) {
                            val r = input.read(buf)
                            if (r < 0) break
                            counter.addAndGet(r.toLong())
                        }
                    } else {
                        val end = System.currentTimeMillis() + dur
                        while (!cancelled && System.currentTimeMillis() < end) {
                            out.write(payload)
                            counter.addAndGet(payload.size.toLong())
                        }
                        out.flush()
                        s.shutdownOutput()
                        s.soTimeout = 15_000
                        val res = ThroughputServer.readLine(input)?.trim()?.split(" ")
                        if (res != null && res.size == 3 && res[0] == "RESULT") {
                            serverBytes.addAndGet(res[1].toLong())
                            serverMs.accumulateAndGet(res[2].toLong()) { a, b -> max(a, b) }
                        }
                    }
                } catch (e: Exception) {
                    if (!cancelled) errors += "stream ${idx + 1}: ${e.javaClass.simpleName}: ${e.message ?: ""}".trim()
                } finally {
                    runCatching { s?.close() }
                }
            }, "wth1-c$idx").apply { isDaemon = true }
        }

        val t0 = System.nanoTime()
        threads.forEach { it.start() }
        val samples = ArrayList<Pair<Long, Long>>() // (elapsedMs, bytes)
        samples += 0L to 0L
        val hardEnd = dur + 20_000L
        while (threads.any { it.isAlive } && !cancelled) {
            Thread.sleep(250)
            val el = (System.nanoTime() - t0) / 1_000_000
            val b = counter.get()
            val prev = samples.last()
            samples += el to b
            val inst = if (el > prev.first) (b - prev.second) * 8.0 / ((el - prev.first) * 1000.0) else 0.0
            onProgress(el, inst)
            if (el > hardEnd) { cancel(); break }
        }
        threads.forEach { it.join(2000) }
        val totalMs = (System.nanoTime() - t0) / 1_000_000
        val totalBytes = counter.get()

        val activeEnd = samples.firstOrNull { it.second == totalBytes }?.first ?: totalMs

        // per-second series (bytes at each whole-second boundary)
        val perSecond = ArrayList<Double>()
        var k = 1
        var prevB = 0L
        while (k * 1000L <= activeEnd) {
            val b = samples.last { it.first <= k * 1000L }.second
            perSecond += round1((b - prevB) * 8.0 / 1_000_000.0)
            prevB = b
            k++
        }

        val mbps = when {
            okStreams.get() == 0L -> 0.0
            direction == TputDirection.UP && serverMs.get() > 0 -> serverBytes.get() * 8.0 / (serverMs.get() * 1000.0)
            else -> {
                val warmSample = samples.firstOrNull { it.first >= warm } ?: (0L to 0L)
                val span = (activeEnd - warmSample.first).coerceAtLeast(1)
                (totalBytes - warmSample.second) * 8.0 / (span * 1000.0)
            }
        }
        val err = when {
            cancelled -> "cancelled"
            okStreams.get() == 0L -> "Cannot reach WTH1 server $host:$port – " + (errors.firstOrNull() ?: "no response")
            else -> ""
        }
        return ThroughputResult(
            direction = direction,
            mbps = round1(mbps),
            bytes = if (direction == TputDirection.UP && serverBytes.get() > 0) serverBytes.get() else totalBytes,
            durationMs = totalMs,
            streams = n,
            okStreams = okStreams.get().toInt(),
            peakMbps = perSecond.maxOrNull() ?: round1(mbps),
            perSecondMbps = perSecond,
            error = err,
        )
    }
}
