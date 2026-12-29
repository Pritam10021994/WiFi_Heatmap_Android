package com.marquis.wifimaster

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import com.marquis.wifitest.protocol.Ack
import com.marquis.wifitest.protocol.Beacon
import com.marquis.wifitest.protocol.BeaconSender
import com.marquis.wifitest.protocol.CdConfig
import com.marquis.wifitest.protocol.CdExport
import com.marquis.wifitest.protocol.CdReport
import com.marquis.wifitest.protocol.CdImport
import com.marquis.wifitest.protocol.CmdGetLog
import com.marquis.wifitest.protocol.LogChunk
import com.marquis.wifitest.protocol.RootCauseAnalyzer
import com.marquis.wifitest.protocol.OntInfo
import com.marquis.wifitest.protocol.CdIteration
import com.marquis.wifitest.protocol.CdRun
import com.marquis.wifitest.protocol.CmdIdentify
import com.marquis.wifitest.protocol.CmdRename
import com.marquis.wifitest.protocol.CmdStart
import com.marquis.wifitest.protocol.CmdStop
import com.marquis.wifitest.protocol.CmdWifiOff
import com.marquis.wifitest.protocol.ControlServer
import com.marquis.wifitest.protocol.Heartbeat
import com.marquis.wifitest.protocol.Hello
import com.marquis.wifitest.protocol.Msg
import com.marquis.wifitest.protocol.Ports
import com.marquis.wifitest.protocol.Proto
import com.marquis.wifitest.protocol.ResultMsg
import com.marquis.wifitest.protocol.RunMsg
import com.marquis.wifitest.protocol.SlaveState
import com.marquis.wifitest.protocol.Status
import com.marquis.wifitest.protocol.ThroughputServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class Device(
    val deviceId: String,
    val name: String = "",
    val model: String = "",
    val android: String = "",
    val firmware: String = "",
    val host: String = "",
    val online: Boolean = false,
    val lastSeen: Long = 0,
    val status: Status? = null,
    val lastAck: String = "",
    val queued: String = "",
)

data class HubInfo(
    val running: Boolean = false,
    val ip: String = "",
    val error: String = "",
    val tputActive: Long = 0,
)

class MasterSettings(context: Context) {
    private val p = context.getSharedPreferences("master", Context.MODE_PRIVATE)
    var name: String
        get() = p.getString("name", null) ?: "Master ${Build.MODEL}"
        set(v) = p.edit().putString("name", v.trim()).apply()
    var scriptUrl: String
        get() = p.getString("scriptUrl", "") ?: ""
        set(v) = p.edit().putString("scriptUrl", v.trim()).apply()
    var apiKey: String
        get() = p.getString("apiKey", "MARQUIS-ONT-HEATMAP") ?: ""
        set(v) = p.edit().putString("apiKey", v.trim()).apply()
    var staggerSec: Int
        get() = p.getInt("stagger", 0)
        set(v) = p.edit().putInt("stagger", v.coerceIn(0, 600)).apply()
    var oneShotOffSec: Int
        get() = p.getInt("oneShotOff", 10)
        set(v) = p.edit().putInt("oneShotOff", v.coerceIn(1, 3600)).apply()
    var throughputServer: Boolean
        get() = p.getBoolean("tputServer", true)
        set(v) = p.edit().putBoolean("tputServer", v).apply()
    var ont: OntInfo
        get() = p.getString("ont", null)?.let { runCatching { Proto.json.decodeFromString(OntInfo.serializer(), it) }.getOrNull() } ?: OntInfo()
        set(v) = p.edit().putString("ont", Proto.json.encodeToString(OntInfo.serializer(), v)).apply()
    var config: CdConfig
        get() = p.getString("config", null)?.let { runCatching { Proto.json.decodeFromString(CdConfig.serializer(), it) }.getOrNull() } ?: CdConfig()
        set(v) = p.edit().putString("config", Proto.json.encodeToString(CdConfig.serializer(), v)).apply()
}

/**
 * The Master: LAN control server (TCP 47877) + discovery beacon (UDP 47878) + WTH1 throughput server (TCP 5299).
 * Slaves connect to it; it fans out timers / start / stop / Wi-Fi OFF commands and collects their results.
 */
class MasterHub private constructor(private val app: Context) {
    val settings = MasterSettings(app)

    private val _devices = MutableStateFlow<Map<String, Device>>(emptyMap())
    val devices: StateFlow<Map<String, Device>> = _devices.asStateFlow()
    private val _runs = MutableStateFlow<List<CdRun>>(emptyList())
    val runs: StateFlow<List<CdRun>> = _runs.asStateFlow()
    private val _info = MutableStateFlow(HubInfo())
    val info: StateFlow<HubInfo> = _info.asStateFlow()
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val peers = ConcurrentHashMap<String, ControlServer.Peer>()
    /** Commands waiting for a device that is currently offline (e.g. its Wi-Fi is cycling). */
    private val queued = ConcurrentHashMap<String, Msg>()
    private var server: ControlServer? = null
    private var beacon: BeaconSender? = null
    private var tput: ThroughputServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val runsDir = File(app.filesDir, "master_runs").apply { mkdirs() }
    private val runIndex = ConcurrentHashMap<String, CdRun>()
    private val ts = SimpleDateFormat("HH:mm:ss", Locale.US)
    /** All UI-triggered socket writes go through here: Android kills the app on network I/O from the main thread. */
    private val tx = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "master-tx").apply { isDaemon = true } }
    private fun io(block: () -> Unit) { tx.execute { runCatching(block).onFailure { log("send error: ${it.javaClass.simpleName} ${it.message.orEmpty()}") } } }

    init {
        (runsDir.listFiles() ?: emptyArray()).mapNotNull { Proto.decodeRun(it.readText()) }.forEach { runIndex[key(it.runId, it.deviceId)] = it }
        publishRuns()
    }

    private fun key(runId: String, deviceId: String) = "${deviceId}_$runId"

    private fun log(s: String) = _log.update { (it + "${ts.format(Date())}  $s").takeLast(200) }

    // ------------------------------------------------------------------ lifecycle

    @Synchronized
    fun start() {
        if (server?.isRunning == true) return
        try {
            server = ControlServer(Ports.CONTROL, listener).also { it.start() }
            if (settings.throughputServer) tput = runCatching { ThroughputServer(Ports.THROUGHPUT).also { it.start() } }.getOrNull()
            val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = runCatching { wm.createMulticastLock("ontwifi-master").apply { setReferenceCounted(false); acquire() } }.getOrNull()
            beacon = BeaconSender(
                beacon = { Beacon(name = settings.name, port = Ports.CONTROL, tputPort = Ports.THROUGHPUT) },
                targets = { broadcastAddresses() },
                binder = { sock -> lanNetwork()?.let { n -> runCatching { n.bindSocket(sock) } } },
            ).also { it.start() }
            _info.value = HubInfo(true, localIp())
            log("Master started on ${localIp()}:${Ports.CONTROL}" + if (tput != null) " · throughput server :${Ports.THROUGHPUT}" else "")
        } catch (e: Exception) {
            _info.value = HubInfo(false, localIp(), "Cannot start server: ${e.message}")
            log("ERROR ${e.message}")
        }
    }

    @Synchronized
    fun shutdown() {
        beacon?.close(); beacon = null
        server?.close(); server = null
        tput?.close(); tput = null
        runCatching { multicastLock?.release() }
        peers.clear()
        _devices.update { m -> m.mapValues { it.value.copy(online = false) } }
        _info.value = HubInfo(false, localIp())
        log("Master stopped")
    }

    fun refreshInfo() { _info.update { it.copy(ip = localIp(), tputActive = tput?.activeStreams?.get() ?: 0) } }

    /** The ONT LAN: Wi-Fi or Ethernet – never mobile data, even when the ONT has no internet. */
    @Suppress("DEPRECATION")
    private fun lanNetwork(): Network? {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true }
            ?: cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    fun localIp(): String {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val lp = lanNetwork()?.let { cm.getLinkProperties(it) } ?: return ""
        return lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress ?: ""
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val lp = lanNetwork()?.let { cm.getLinkProperties(it) } ?: return emptyList()
        return lp.linkAddresses.filter { it.address is Inet4Address }.mapNotNull { la ->
            val ip = la.address.address
            val prefix = la.prefixLength
            val v = ((ip[0].toInt() and 0xff) shl 24) or ((ip[1].toInt() and 0xff) shl 16) or ((ip[2].toInt() and 0xff) shl 8) or (ip[3].toInt() and 0xff)
            val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
            val b = v or mask.inv()
            runCatching { InetAddress.getByAddress(byteArrayOf((b shr 24).toByte(), (b shr 16).toByte(), (b shr 8).toByte(), b.toByte())) }.getOrNull()
        }
    }

    // ------------------------------------------------------------------ server callbacks

    private val listener = object : ControlServer.Listener {
        override fun onHello(peer: ControlServer.Peer, hello: Hello) {
            val old = peers.put(hello.deviceId, peer)
            if (old != null && old !== peer) old.close()   // its onDisconnected sees a newer peer and is ignored
            val firstTime = _devices.value[hello.deviceId] == null
            _devices.update { m ->
                val d = m[hello.deviceId] ?: Device(hello.deviceId)
                m + (hello.deviceId to d.copy(
                    name = hello.name, model = hello.model, android = hello.android, firmware = hello.firmware,
                    host = peer.remoteHost, online = true, lastSeen = System.currentTimeMillis(),
                ))
            }
            if (firstTime) log("New slave ${hello.name} (${peer.remoteHost})")
            queued.remove(hello.deviceId)?.let { cmd ->
                peer.send(cmd)
                log("→ ${hello.name}: delivered queued ${cmdName(cmd)}")
                _devices.update { m -> m[hello.deviceId]?.let { m + (hello.deviceId to it.copy(queued = "")) } ?: m }
            }
        }

        override fun onMessage(peer: ControlServer.Peer, msg: Msg) {
            val id = peer.deviceId ?: return
            when (msg) {
                is Status -> {
                    _devices.update { m ->
                        m[id]?.let { m + (id to it.copy(status = msg, online = true, lastSeen = System.currentTimeMillis())) } ?: m
                    }
                    peer.send(Heartbeat(System.currentTimeMillis()))   // keeps the slave's read timeout alive
                }
                is Ack -> {
                    _devices.update { m -> m[id]?.let { m + (id to it.copy(lastAck = "${msg.cmd}: ${if (msg.ok) "OK" else "FAILED"} ${msg.message}".trim())) } ?: m }
                    log("← ${name(id)} ${msg.cmd} ${if (msg.ok) "OK" else "FAILED: ${msg.message}"}")
                }
                is ResultMsg -> addIteration(msg.deviceId, msg.runId, msg.iteration)
                is RunMsg -> { putRun(msg.run); peer.send(CmdGetLog(msg.run.runId)) }   // collect the phone's log automatically
                is LogChunk -> onLogChunk(msg)
                else -> _devices.update { m -> m[id]?.let { m + (id to it.copy(lastSeen = System.currentTimeMillis())) } ?: m }
            }
        }

        override fun onDisconnected(peer: ControlServer.Peer) {
            val id = peer.deviceId ?: return
            if (peers[id] === peer) {
                peers.remove(id)
                _devices.update { m -> m[id]?.let { m + (id to it.copy(online = false)) } ?: m }
            }
        }
    }

    private fun name(id: String) = _devices.value[id]?.name ?: id

    private fun addIteration(deviceId: String, runId: String, itn: CdIteration) {
        val k = key(runId, deviceId)
        val d = _devices.value[deviceId]
        val base = runIndex[k] ?: CdRun(
            runId = runId, deviceId = deviceId, deviceName = d?.name ?: deviceId, deviceModel = d?.model ?: "",
            android = d?.android ?: "", firmware = d?.firmware ?: "", source = "Master: ${settings.name}",
            config = settings.config, baseline = d?.status?.wifi ?: itn.link, startedAt = itn.startedAt,
        )
        if (base.iterations.any { it.index == itn.index }) return
        val classified = itn.copy(rootCause = itn.rootCause ?: RootCauseAnalyzer.classify(base, itn))
        val r = base.copy(iterations = (base.iterations + classified).sortedBy { it.index })
        runIndex[k] = r
        save(r)
        log("← ${name(deviceId)} iteration ${itn.index}: ${if (itn.passed) "PASS" else "FAIL ${itn.failStage.label} – ${itn.reason}"}")
    }

    private fun putRun(run: CdRun) {
        val k = key(run.runId, run.deviceId)
        val prev = runIndex[k]
        val merged = RootCauseAnalyzer.annotate(run.copy(synced = prev?.synced ?: false))
        runIndex[k] = merged
        save(merged)
        log("← ${run.deviceName} run finished: ${run.stoppedReason}")
    }

    // ------------------------------------------------------------------ logs from the phones

    private val logParts = java.util.concurrent.ConcurrentHashMap<String, Array<String?>>()
    private val _logs = MutableStateFlow<Map<String, String>>(emptyMap())
    /** run key → log status ("logcat (READ_LOGS) · 412 KB", "app evidence log …", "requested"). */
    val logs: StateFlow<Map<String, String>> = _logs.asStateFlow()

    fun logFile(r: CdRun) = File(runsDir, "${key(r.runId, r.deviceId)}.log")

    private fun onLogChunk(m: LogChunk) {
        val k = key(m.runId, m.deviceId)
        if (m.total <= 0) { _logs.update { it + (k to "no log: ${m.note}") }; log("← ${name(m.deviceId)} no log (${m.note})"); return }
        val parts = logParts.getOrPut(k) { arrayOfNulls(m.total) }.let { if (it.size != m.total) arrayOfNulls<String>(m.total).also { a -> logParts[k] = a } else it }
        if (m.seq in parts.indices) parts[m.seq] = m.text
        val got = parts.count { it != null }
        if (got == m.total) {
            val text = parts.joinToString("") { it.orEmpty() }
            logParts.remove(k)
            runCatching { File(runsDir, "$k.log").writeText(text) }
            _logs.update { it + (k to "${m.note} · ${text.length / 1024} KB") }
            log("← ${name(m.deviceId)} log received (${m.note}, ${text.length / 1024} KB)")
        } else _logs.update { it + (k to "receiving $got/${m.total}") }
    }

    /** Asks every phone in [runs] (that is online) to send its log again. */
    fun requestLogs(runs: List<CdRun>): Int {
        val online = runs.filter { peers[it.deviceId] != null }
        io {
            online.forEach { r ->
                if (peers[r.deviceId]?.send(CmdGetLog(r.runId)) == true) _logs.update { it + (key(r.runId, r.deviceId) to "requested") }
            }
        }
        return online.size
    }

    /** Runs rebuilt from CSV files (tester or Master exports, also after Excel). Returns how many were added. */
    fun importCsv(texts: List<String>): Pair<Int, String> {
        var n = 0; var err = ""
        texts.forEach { t ->
            runCatching { CdImport.runs(t) }.onSuccess { list ->
                list.forEach { r ->
                    val run = RootCauseAnalyzer.annotate(r.copy(source = r.source.ifBlank { "Imported CSV" }, ont = if (r.ont.model.isBlank()) settings.ont else r.ont))
                    runIndex[key(run.runId, run.deviceId)] = run; save(run); n++
                }
            }.onFailure { err = it.message ?: "not a Test Case 3 CSV" }
        }
        if (n > 0) log("Imported $n run(s) from CSV")
        return n to err
    }

    /** ZIP with the comparative PDF, the CSV and every phone log of [runs]. */
    fun bundle(runs: List<CdRun>): File {
        val dir = File(app.cacheDir, "exports").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val f = File(dir, "WiFi_ConnDisc_${runs.size}phones_$stamp.zip")
        java.util.zip.ZipOutputStream(f.outputStream()).use { z ->
            fun put(name: String, bytes: ByteArray) { z.putNextEntry(java.util.zip.ZipEntry(name)); z.write(bytes); z.closeEntry() }
            put("WiFi_ConnDisc_Comparative_$stamp.pdf", report(runs))
            put("WiFi_ConnDisc_$stamp.csv", CdExport.runsCsv(runs.map { RootCauseAnalyzer.annotate(it) }).toByteArray())
            runs.forEach { r ->
                val lf = logFile(r)
                if (lf.exists()) put("logs/${r.deviceName.replace(Regex("[^A-Za-z0-9]+"), "-")}_${r.runId}.log", lf.readBytes())
            }
        }
        return f
    }

    fun report(runs: List<CdRun>): ByteArray = CdReport.pdf(runs.sortedBy { it.deviceName.lowercase() },
        if (runs.size > 1) "Wi-Fi Connect-Disconnect - ${runs.size}-Phone Comparative Report" else "Wi-Fi Connect-Disconnect Test Report",
        "ONT WiFi Master: ${settings.name}")

    /** Starts Test Case 3 on every online phone that is not already running. */
    fun startAll(config: CdConfig): Pair<String, Int> {
        val ids = _devices.value.values.filter { it.online && !isBusy(it) }.map { it.deviceId }
        if (ids.isEmpty()) return "" to 0
        return startTest(ids, config) to ids.size
    }

    private fun save(r: CdRun) {
        runCatching { File(runsDir, "${key(r.runId, r.deviceId)}.json").writeText(Proto.encodeRun(r)) }
        publishRuns()
    }

    private fun publishRuns() { _runs.value = runIndex.values.sortedByDescending { it.startedAt } }

    // ------------------------------------------------------------------ commands

    private fun cmdName(m: Msg) = when (m) {
        is CmdStart -> "Start"; is CmdStop -> "Stop"; is CmdWifiOff -> "Wi-Fi OFF ${m.seconds}s"; is CmdIdentify -> "Identify"; else -> "command"
    }

    /** Sends on the background tx thread, or queues for delivery when the slave reconnects (only the latest command is kept). */
    private fun send(deviceId: String, m: Msg, queueIfOffline: Boolean = true) = io {
        val p = peers[deviceId]
        if (p != null && p.send(m)) { log("→ ${name(deviceId)}: ${cmdName(m)}"); return@io }
        if (queueIfOffline) {
            queued[deviceId] = m
            _devices.update { mm -> mm[deviceId]?.let { mm + (deviceId to it.copy(queued = cmdName(m))) } ?: mm }
            log("… ${name(deviceId)} offline – ${cmdName(m)} queued")
        } else log("✗ ${name(deviceId)} offline – ${cmdName(m)} not sent")
    }

    fun startTest(ids: List<String>, config: CdConfig): String {
        val runId = "CD-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "-M"
        val stagger = settings.staggerSec
        ids.forEachIndexed { k, id ->
            val cfg = config.copy(startDelaySec = config.startDelaySec + k * stagger).sanitized()
            send(id, CmdStart(runId, cfg, "Master: ${settings.name}", settings.ont))
        }
        return runId
    }

    fun stop(ids: List<String>) = ids.forEach { send(it, CmdStop()) }
    fun wifiOff(ids: List<String>, seconds: Int) = ids.forEach { send(it, CmdWifiOff(seconds), queueIfOffline = false) }
    fun identify(ids: List<String>) = ids.forEach { send(it, CmdIdentify(3), queueIfOffline = false) }
    fun rename(id: String, name: String) { send(id, CmdRename(name), queueIfOffline = false) }

    fun forget(id: String) {
        peers.remove(id)?.close()
        queued.remove(id)
        _devices.update { it - id }
    }

    fun clearRuns() {
        runIndex.clear()
        runsDir.listFiles()?.forEach { it.delete() }
        publishRuns()
    }

    // ------------------------------------------------------------------ export / sync

    fun csv(runs: List<CdRun>): File {
        val dir = File(app.cacheDir, "exports").apply { mkdirs() }
        val f = File(dir, "WiFi_ConnDisc_Master_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())}.csv")
        f.writeText(CdExport.runsCsv(runs))
        return f
    }

    fun pdf(runs: List<CdRun>): File {
        val dir = File(app.cacheDir, "exports").apply { mkdirs() }
        val f = File(dir, "WiFi_ConnDisc_Master_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())}.pdf")
        f.writeBytes(report(runs))
        return f
    }

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).followRedirects(true).build()
    }

    /** Uploads runs to the Google Sheet (CD_Runs / CD_Iterations). Returns (ok, failed, lastError). */
    fun syncRuns(runs: List<CdRun>): Triple<Int, Int, String> {
        val url = settings.scriptUrl
        if (!url.startsWith("https://")) return Triple(0, runs.size, "Set the Apps Script URL in Settings")
        var ok = 0
        var bad = 0
        var err = ""
        for (r in runs) {
            try {
                val pdf = runCatching { report(listOf(r)) }.getOrNull()
                val logText = logFile(r).takeIf { it.exists() }?.let { lf -> runCatching { lf.readText() }.getOrNull() }
                val body = CdExport.sheetPayload(RootCauseAnalyzer.annotate(r), settings.apiKey, pdf, logText).toString()
                val req = Request.Builder().url(url).post(body.toRequestBody("text/plain; charset=utf-8".toMediaType())).build()
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || !text.contains("\"ok\":true")) error(text.take(200).ifBlank { "HTTP ${resp.code}" })
                }
                val synced = r.copy(synced = true)
                runIndex[key(r.runId, r.deviceId)] = synced
                save(synced)
                ok++
            } catch (e: Exception) {
                bad++
                err = e.message ?: e.javaClass.simpleName
            }
        }
        log("Sync: $ok uploaded, $bad failed${if (err.isNotBlank()) " ($err)" else ""}")
        return Triple(ok, bad, err)
    }

    fun isBusy(d: Device): Boolean = d.status?.state in setOf(SlaveState.RUNNING, SlaveState.STARTING, SlaveState.WIFI_OFF_TIMER)

    companion object {
        @Volatile private var inst: MasterHub? = null
        fun get(c: Context): MasterHub = inst ?: synchronized(this) { inst ?: MasterHub(c.applicationContext).also { inst = it } }
    }
}
