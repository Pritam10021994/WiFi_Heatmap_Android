package com.marquis.wifiheatmap.radio

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import com.marquis.wifiheatmap.data.AppSettings
import com.marquis.wifitest.protocol.Beacon
import com.marquis.wifitest.protocol.BeaconListener
import com.marquis.wifitest.protocol.OoklaSpeedtest
import com.marquis.wifitest.protocol.SpeedtestMode
import com.marquis.wifitest.protocol.SpeedtestConfig
import java.net.HttpURLConnection
import com.marquis.wifitest.protocol.ThroughputClient
import com.marquis.wifitest.protocol.ThroughputResult
import com.marquis.wifitest.protocol.TputDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory

/** Wi-Fi network helpers shared by throughput, slave agent and connect-disconnect engine. */
object WifiNet {
    @Suppress("DEPRECATION")
    fun wifiNetwork(context: Context): Network? {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    fun socketFactory(context: Context): SocketFactory = wifiNetwork(context)?.socketFactory ?: SocketFactory.getDefault()
}

/** Remembers the last Master app found on the LAN (its beacon), so each point does not wait for discovery. */
object MasterDiscovery {
    @Volatile var host: String = ""
        private set
    @Volatile var beacon: Beacon? = null
        private set
    @Volatile private var at = 0L

    fun remember(h: String, b: Beacon) { host = h; beacon = b; at = System.currentTimeMillis() }

    fun forget() { host = ""; beacon = null; at = 0 }

    fun cached(maxAgeMs: Long = 10 * 60_000L): Pair<String, Beacon>? {
        val b = beacon ?: return null
        return if (System.currentTimeMillis() - at <= maxAgeMs && host.isNotBlank()) host to b else null
    }

    /** Listens for a Master beacon on the Wi-Fi network (needs a multicast lock on many phones). */
    fun discover(context: Context, timeoutMs: Int = 3500): Pair<String, Beacon>? {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = runCatching { wm.createMulticastLock("ontwifi-discovery").apply { setReferenceCounted(false); acquire() } }.getOrNull()
        try {
            val net = WifiNet.wifiNetwork(context)
            val found = BeaconListener.listen(timeoutMs) { sock -> net?.let { runCatching { it.bindSocket(sock) } } }
            found?.let { remember(it.first, it.second) }
            return found
        } finally {
            runCatching { lock?.release() }
        }
    }
}

data class TputOutcome(
    val dl: ThroughputResult?,
    val ul: ThroughputResult?,
    val server: String,
    val error: String,
    val pingMs: Double? = null,
    val jitterMs: Double? = null,
    /** e.g. "timed run failed → one-shot DL+UL used". */
    val note: String = "",
)

/** Test Case 2 – measures throughput at the current point, always over the Wi-Fi network. */
class ThroughputRunner(context: Context) {
    private val app = context.applicationContext

    suspend fun run(settings: AppSettings, onProgress: (phase: String, mbps: Double) -> Unit): TputOutcome = withContext(Dispatchers.IO) {
        val net = WifiNet.wifiNetwork(app)
            ?: return@withContext TputOutcome(null, null, "", "Wi-Fi not connected – throughput skipped")
        val secs = settings.tputSeconds
        val streams = settings.tputStreams
        val dirs = when (settings.tputDirection) {
            "DOWN" -> listOf(TputDirection.DOWN)
            "UP" -> listOf(TputDirection.UP)
            else -> listOf(TputDirection.DOWN, TputDirection.UP)
        }

        if (settings.tputMode == "OOKLA") {
            val cfg = SpeedtestConfig(
                host = settings.ooklaHost, name = settings.ooklaName,
                dlSeconds = settings.ooklaDlSeconds, gapSeconds = settings.ooklaGapSeconds, ulSeconds = settings.ooklaUlSeconds,
                streams = streams,
                doDownload = settings.tputDirection != "UP", doUpload = settings.tputDirection != "DOWN",
                mode = if (settings.ooklaMode == "STANDARD") SpeedtestMode.STANDARD else SpeedtestMode.TIMED,
                autoFallback = settings.ooklaAutoFallback,
            )
            val test = OoklaSpeedtest(
                cfg,
                open = { url -> net.openConnection(url) as HttpURLConnection },
                socketFactory = net.socketFactory,
                resolve = { h -> net.getAllByName(h).first() },
            )
            val r = coroutineScope {
                val guard = launch { try { awaitCancellation() } finally { test.cancel() } }
                try { runInterruptible { test.run { phase, mbps -> onProgress(phase, mbps) } } } finally { guard.cancel() }
            }
            return@withContext TputOutcome(r.dl, r.ul, "Ookla · ${r.server} · ${r.method}", r.error, r.pingMs, r.jitterMs, r.note)
        }

        if (settings.tputMode == "INTERNET") {
            val res = dirs.associateWith { d ->
                internet(d, secs * 1000, streams, net) { mbps -> onProgress(label(d), mbps) }
            }
            val err = res.values.firstOrNull { !it.ok }?.error.orEmpty()
            return@withContext TputOutcome(res[TputDirection.DOWN], res[TputDirection.UP], "Internet · speed.cloudflare.com", err)
        }

        // LAN (WTH1): configured server, else the Master app found by its beacon
        var host = settings.tputHost
        var port = settings.tputPort
        if (host.isBlank()) {
            onProgress("Finding Master app…", 0.0)
            val m = MasterDiscovery.cached() ?: MasterDiscovery.discover(app)
            if (m == null) return@withContext TputOutcome(null, null, "",
                "No throughput server – start the Master app on the ONT LAN or set a LAN server IP in Settings")
            host = m.first
            port = m.second.tputPort
        }
        // a server on this same phone would loop back inside the phone (Gbps numbers, never touches Wi-Fi)
        val ownIps = runCatching {
            app.getSystemService(ConnectivityManager::class.java).getLinkProperties(net)?.linkAddresses?.mapNotNull { it.address.hostAddress }
        }.getOrNull().orEmpty() + listOf("127.0.0.1", "localhost")
        if (host in ownIps) return@withContext TputOutcome(null, null, "LAN $host:$port",
            "Throughput server $host is THIS phone (Master app running here) – traffic would loop back inside the phone. " +
                "Run the Master on another device or use Ookla mode")
        val res = LinkedHashMap<TputDirection, ThroughputResult>()
        for (d in dirs) {
            val client = ThroughputClient(host, port, net.socketFactory)
            res[d] = coroutineScope {
                val guard = launch { try { awaitCancellation() } finally { client.cancel() } }
                try {
                    runInterruptible { client.run(d, secs * 1000, streams) { _, mbps -> onProgress(label(d), mbps) } }
                } finally {
                    guard.cancel()
                }
            }
            if (!res[d]!!.ok) break
        }
        val err = res.values.firstOrNull { !it.ok }?.error.orEmpty()
        TputOutcome(res[TputDirection.DOWN], res[TputDirection.UP], "LAN $host:$port", err)
    }

    private fun label(d: TputDirection) = if (d == TputDirection.DOWN) "↓ Download" else "↑ Upload"

    /** HTTP throughput to speed.cloudflare.com, bound to the Wi-Fi network (end-to-end through the ONT WAN). */
    private fun internet(dir: TputDirection, durMs: Int, streams: Int, net: Network, onProgress: (Double) -> Unit): ThroughputResult {
        val client = OkHttpClient.Builder()
            .socketFactory(net.socketFactory)
            .dns(object : Dns { override fun lookup(hostname: String) = net.getAllByName(hostname).toList() })
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
        val counter = AtomicLong()
        val ok = AtomicInteger()
        val errors = CopyOnWriteArrayList<String>()
        val calls = CopyOnWriteArrayList<Call>()
        val payload = ByteArray(64 * 1024).also { Random().nextBytes(it) }
        val start = System.currentTimeMillis()
        val deadline = start + durMs

        val threads = (0 until streams.coerceIn(1, 16)).map { i ->
            Thread({
                try {
                    if (dir == TputDirection.DOWN) {
                        var first = true
                        while (System.currentTimeMillis() < deadline) {
                            val call = client.newCall(Request.Builder().url("https://speed.cloudflare.com/__down?bytes=200000000").build())
                            calls += call
                            call.execute().use { resp ->
                                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                                if (first) { ok.incrementAndGet(); first = false }
                                val src = resp.body!!.source()
                                val buf = ByteArray(64 * 1024)
                                while (System.currentTimeMillis() < deadline) {
                                    val n = src.read(buf)
                                    if (n < 0) break
                                    counter.addAndGet(n.toLong())
                                }
                            }
                        }
                    } else {
                        val body = object : RequestBody() {
                            override fun contentType() = "application/octet-stream".toMediaType()
                            override fun writeTo(sink: BufferedSink) {
                                ok.incrementAndGet()
                                while (System.currentTimeMillis() < deadline) {
                                    sink.write(payload)
                                    counter.addAndGet(payload.size.toLong())
                                }
                            }
                        }
                        val call = client.newCall(Request.Builder().url("https://speed.cloudflare.com/__up").post(body).build())
                        calls += call
                        call.execute().use { }
                    }
                } catch (e: Exception) {
                    if (System.currentTimeMillis() < deadline) errors += "${e.javaClass.simpleName}: ${e.message ?: ""}"
                }
            }, "inet-$i").apply { isDaemon = true; start() }
        }

        val samples = arrayListOf(0L to 0L)
        while (threads.any { it.isAlive }) {
            try { Thread.sleep(250) } catch (e: InterruptedException) { calls.forEach { it.cancel() }; throw e }
            val el = System.currentTimeMillis() - start
            val b = counter.get()
            val prev = samples.last()
            samples += el to b
            if (el > prev.first) onProgress((b - prev.second) * 8.0 / ((el - prev.first) * 1000.0))
            if (el > durMs + 8000) { calls.forEach { it.cancel() }; break }
        }
        val total = counter.get()
        val warm = if (durMs >= 3000) 1000L else 0L
        val w = samples.firstOrNull { it.first >= warm } ?: (0L to 0L)
        val end = samples.firstOrNull { it.second == total }?.first ?: (System.currentTimeMillis() - start)
        val mbps = if (ok.get() == 0) 0.0 else (total - w.second) * 8.0 / ((end - w.first).coerceAtLeast(1) * 1000.0)
        val perSec = (1..(end / 1000).toInt()).map { k ->
            val b1 = samples.last { it.first <= k * 1000L }.second
            val b0 = samples.last { it.first <= (k - 1) * 1000L }.second
            kotlin.math.round((b1 - b0) * 8.0 / 1e5) / 10.0
        }
        return ThroughputResult(
            direction = dir,
            mbps = kotlin.math.round(mbps * 10) / 10.0,
            bytes = total,
            durationMs = end,
            streams = streams,
            okStreams = ok.get(),
            peakMbps = perSec.maxOrNull() ?: 0.0,
            perSecondMbps = perSec,
            error = if (ok.get() == 0) "Internet speed test failed – ${errors.firstOrNull() ?: "no response"}" else "",
        )
    }
}
