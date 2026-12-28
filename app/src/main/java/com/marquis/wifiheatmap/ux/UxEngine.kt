package com.marquis.wifiheatmap.ux

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.TrafficStats
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.marquis.wifiheatmap.BuildConfig
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifiheatmap.cd.WifiLink
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifitest.protocol.ApNamer
import com.marquis.wifitest.protocol.LinkState
import com.marquis.wifitest.protocol.Proto
import com.marquis.wifitest.protocol.SteeringDetector
import com.marquis.wifitest.protocol.SteeringLog
import com.marquis.wifitest.protocol.Ux
import com.marquis.wifitest.protocol.UxAnalyzer
import com.marquis.wifitest.protocol.UxCases
import com.marquis.wifitest.protocol.UxConfig
import com.marquis.wifitest.protocol.UxEvent
import com.marquis.wifitest.protocol.UxEventType
import com.marquis.wifitest.protocol.UxExport
import com.marquis.wifitest.protocol.UxProbe
import com.marquis.wifitest.protocol.UxReport
import com.marquis.wifitest.protocol.UxRun
import com.marquis.wifitest.protocol.UxSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.io.FileDescriptor
import java.net.Inet6Address
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.TimeUnit

/** One finished run in the list (small; the full run lives in its run.json). */
@Serializable
data class UxRunInfo(
    val runId: String, val caseId: String, val app: String, val startedAt: Long, val endedAt: Long, val verdict: String,
    val bandSteers: Int, val apSteers: Int, val maxInterruptMs: Long?, val dir: String, val pcapName: String = "", val reasons: List<String> = emptyList(),
)

/** What the overlay and the screen show while a run is active. */
data class UxLive(
    val running: Boolean = false,
    val runId: String = "",
    val caseId: String = "",
    val app: String = "",
    val startedAt: Long = 0,
    val sample: UxSample? = null,
    val node: String = "",
    val gateway: String = "",
    val rttMs: Float? = null,
    val loss10s: Int = 0,
    val events: List<UxEvent> = emptyList(),
    val bandSteers: Int = 0,
    val apSteers: Int = 0,
    val drops: Int = 0,
    val lastSteerAt: Long = 0,
    val logOn: Boolean = false,
    val pcapOn: Boolean = false,
    val stopping: Boolean = false,
    val note: String = "",
)

/**
 * Test 5 (Test5_User_Exp) session: samples the Wi-Fi link every [UxConfig.sampleMs], probes the gateway every
 * [UxConfig.probeIntervalMs] (ICMP, bound to Wi-Fi) to measure the real data-path interruption of each steer,
 * watches the VoIP call state (audio mode), keeps a logcat capture for steering evidence and writes the report.
 */
class UxEngine(private val app: Context, private val link: WifiLink) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _live = MutableStateFlow(UxLive())
    val live: StateFlow<UxLive> = _live.asStateFlow()
    private val _runs = MutableStateFlow<List<UxRunInfo>>(emptyList())
    val runs: StateFlow<List<UxRunInfo>> = _runs.asStateFlow()
    /** Emits the finished run (the overlay service posts a notification, the screen refreshes). */
    val finished = MutableSharedFlow<UxRunInfo>(extraBufferCapacity = 4)

    private val prefs = app.getSharedPreferences("ux", Context.MODE_PRIVATE)
    val root = File(app.filesDir, "ux").apply { mkdirs() }

    // ---- per-run state
    private var cfg = UxConfig()
    private var labels: Map<String, String> = emptyMap()
    private var namer = ApNamer(emptyMap())
    private var detector: SteeringDetector? = null
    private val samples = ArrayList<UxSample>()
    private val probes = ArrayList<UxProbe>()
    private val events = ArrayList<UxEvent>()
    private val finalized = HashSet<Int>()
    private var jobs = ArrayList<Job>()
    private var proberThread: Thread? = null
    @Volatile private var probing = false
    private var capture: LogCapture? = null
    private var runId = ""
    private var runDir: File = root
    private var startedAt = 0L
    private var tester = ""
    private var pcapName = ""
    private var gateway = ""
    private var ssid = ""
    private var clientMac = ""
    private val notes = ArrayList<String>()
    private val dumps = ArrayList<String>()

    init { _runs.value = loadIndex() }

    // ================================================================= settings
    fun config(): UxConfig = runCatching { Proto.json.decodeFromString(UxConfig.serializer(), prefs.getString("cfg", "") ?: "") }.getOrNull() ?: UxConfig()
    fun saveConfig(c: UxConfig) = prefs.edit().putString("cfg", Proto.json.encodeToString(UxConfig.serializer(), c)).apply()
    private val mapSer = MapSerializer(String.serializer(), String.serializer())
    fun labels(): Map<String, String> = runCatching { Proto.json.decodeFromString(mapSer, prefs.getString("labels", "{}") ?: "{}") }.getOrNull() ?: emptyMap()
    fun saveLabels(m: Map<String, String>) = prefs.edit().putString("labels", Proto.json.encodeToString(mapSer, m.filterValues { it.isNotBlank() })).apply()

    fun overlayPermitted() = Settings.canDrawOverlays(app)
    fun logcatPermitted() = LogCapture.permitted(app)
    fun dumpPermitted() = app.checkSelfPermission("android.permission.DUMP") == PackageManager.PERMISSION_GRANTED
    fun usagePermitted(): Boolean = runCatching {
        val ops = app.getSystemService(AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun installedPackage(candidates: List<String>): String? = candidates.firstOrNull { p ->
        runCatching { app.packageManager.getPackageInfo(p, 0); true }.getOrDefault(false)
    }

    // ================================================================= start / stop
    fun start(c: UxConfig, testerName: String, pcap: String): Boolean {
        if (_live.value.running) return false
        cfg = c; labels = labels(); namer = ApNamer(labels); detector = SteeringDetector(namer, cfg)
        synchronized(samples) { samples.clear() }; synchronized(probes) { probes.clear() }; synchronized(events) { events.clear(); finalized.clear() }
        notes.clear(); dumps.clear()
        startedAt = System.currentTimeMillis(); tester = testerName; pcapName = pcap
        runId = "UX-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(startedAt))
        runDir = File(root, runId).apply { mkdirs() }
        val b = link.brief()
        gateway = b.gateway; ssid = b.ssid; clientMac = b.clientMac
        if (!b.connected) notes += "Wi-Fi was not connected when the test started"

        // device Wi-Fi log (logcat) – steering keywords on top of the usual Wi-Fi / DHCP tags
        capture = null
        if (cfg.logcat && logcatPermitted()) {
            val lc = LogCapture(File(runDir, "$runId.log"), SteeringLog.KEEP)
            if (lc.start()) { capture = lc; lc.mark("Test5_User_Exp ${cfg.caseId} started – ${cfg.callApp}") } else notes += "logcat could not be started"
        } else if (cfg.logcat) notes += "Device Wi-Fi log not captured – grant once: ${LogCapture.GRANT_CMD}"
        dumpsys("start")

        _live.value = UxLive(running = true, runId = runId, caseId = cfg.caseId, app = cfg.callApp, startedAt = startedAt, gateway = cfg.probeTarget.ifBlank { gateway },
            logOn = capture != null, pcapOn = pcap.isNotBlank())
        jobs = arrayListOf(scope.launch { sampler() }, scope.launch { finisher() })
        startProber()
        UxOverlayService.start(app)
        return true
    }

    fun mark(note: String = "") {
        if (!_live.value.running) return
        val n = note.ifBlank { "Mark ${synchronized(events) { events.count { it.type == UxEventType.MARK } } + 1}" }
        addEvents(listOf(UxEvent(System.currentTimeMillis(), UxEventType.MARK, grade = "INFO", note = n)))
        capture?.mark(n)
    }

    /** Stops the run, writes all files and returns its summary (null if nothing was running). */
    fun stop(reason: String, onDone: (UxRunInfo?) -> Unit = {}) {
        if (!_live.value.running || _live.value.stopping) { onDone(null); return }
        _live.value = _live.value.copy(stopping = true, note = "Saving report…")
        scope.launch {
            val info = runCatching { finish(reason) }.onFailure { notes += "save error: ${it.message}" }.getOrNull()
            info?.let { _runs.value = loadIndex(); UxOverlayService.notifyDone(app, it); finished.tryEmit(it) }
            _live.value = UxLive()
            onDone(info)
        }
    }

    private suspend fun finish(reason: String): UxRunInfo {
        probing = false
        jobs.forEach { it.cancel() }
        proberThread?.join(1500)
        if (pcapName.isNotBlank()) runCatching { app.startActivity(PcapDroid.stopIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { notes += "PCAPdroid stop failed: ${it.message} – stop it from its notification" }
        dumpsys("end")
        delay(300)
        val endedAt = System.currentTimeMillis()
        capture?.mark("Test5_User_Exp stopped – $reason")
        // final enrichment of every event with the logcat evidence around it
        val ps = synchronized(probes) { ArrayList(probes) }
        val ss = synchronized(samples) { ArrayList(samples) }
        val evs = synchronized(events) { events.map { e -> enrich(e, ps, ss) } }.sortedBy { it.t }
        val logLines = capture?.lines ?: 0
        capture?.stop()
        val logFile = if (capture != null) "$runId.log" else ""
        val c = UxCases.byId(cfg.caseId)
        var run = UxRun(
            runId = runId, case = c, config = cfg, deviceName = deviceName(), deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", appVersion = BuildConfig.VERSION_NAME, tester = tester,
            ssid = ssid, clientMac = clientMac, gateway = gateway, startedAt = startedAt, endedAt = endedAt, stoppedReason = reason,
            apNames = namer.all(), samples = ss, probes = ps, events = evs, logFile = logFile, logLines = logLines,
            pcapName = if (pcapName.isNotBlank()) "Download/PCAPdroid/$pcapName" else "", dumpsysFiles = dumps.toList(), notes = notes.toList(),
        )
        run = run.copy(summary = UxAnalyzer.summarize(run))
        return writeOutputs(run, runDir)
    }

    /** Writes run.json, PDF, CSVs (and copies to Downloads/ONT_Heatmaps); updates the results list. */
    private fun writeOutputs(run: UxRun, dir: File): UxRunInfo {
        val base = "UX_${run.case.id}_${run.deviceName.replace(Regex("[^A-Za-z0-9]+"), "-")}_${run.runId.removePrefix("UX-")}"
        val pdf = UxReport.build(run)
        val ev = UxExport.eventsCsv(run); val sm = UxExport.samplesCsv(run)
        File(dir, "run.json").writeText(Proto.json.encodeToString(UxRun.serializer(), run))
        File(dir, "$base.pdf").writeBytes(pdf)
        File(dir, "${base}_events.csv").writeText(ev)
        File(dir, "${base}_samples.csv").writeText(sm)
        // copies in Downloads/ONT_Heatmaps so the tester finds them without the app
        runCatching { Exporters.saveToDownloads(app, "$base.pdf", "application/pdf") { it.write(pdf) } }
        runCatching { Exporters.saveToDownloads(app, "${base}_events.csv", "text/csv") { it.write(ev.toByteArray()) } }
        runCatching { Exporters.saveToDownloads(app, "${base}_samples.csv", "text/csv") { it.write(sm.toByteArray()) } }
        if (run.logFile.isNotBlank()) runCatching { val f = File(dir, run.logFile); Exporters.saveToDownloads(app, "${base}_wifi.log", "text/plain") { o -> f.inputStream().use { it.copyTo(o) } } }
        val info = UxRunInfo(run.runId, run.case.id, run.config.callApp, run.startedAt, run.endedAt, run.summary.verdict, run.summary.bandSteers, run.summary.apSteers,
            run.summary.maxInterruptMs, dir.name, run.pcapName, run.summary.reasons)
        saveIndex(listOf(info) + loadIndex().filter { it.runId != info.runId })
        _runs.value = loadIndex()
        return info
    }

    /**
     * Imports a Wi-Fi log captured outside the app (adb `logcat -f` on the phone, or `adb logcat` on a PC) into a finished
     * run: evidence + steering mechanism per event, new verdict, regenerated PDF / CSVs. Works without the READ_LOGS grant.
     */
    fun importLog(info: UxRunInfo, uri: android.net.Uri, onDone: (String) -> Unit) {
        scope.launch {
            val msg = runCatching {
                val run = loadRun(info) ?: error("run data not found")
                val (nr, kept) = app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { r -> UxAnalyzer.withLog(run, r.lineSequence()) }
                    ?: error("cannot open the file")
                if (kept.isEmpty()) error("no Wi-Fi lines from ${Ux.date(run.startedAt)} – ${Ux.date(run.endedAt)} in that file (wrong log or phone clock?)")
                val dir = File(root, info.dir)
                val logName = "${run.runId}_imported.log"
                File(dir, logName).writeText(kept.joinToString("\n", postfix = "\n"))
                val out = writeOutputs(nr.copy(logFile = logName), dir)
                "Log added: ${kept.size} Wi-Fi lines · verdict ${out.verdict}"
            }.getOrElse { "Import failed: ${it.message}" }
            kotlinx.coroutines.withContext(Dispatchers.Main) { onDone(msg) }
        }
    }

    fun files(info: UxRunInfo): List<File> = File(root, info.dir).listFiles()?.filter { it.name != "run.json" }?.sortedBy { it.name } ?: emptyList()
    fun loadRun(info: UxRunInfo): UxRun? = runCatching { Proto.json.decodeFromString(UxRun.serializer(), File(File(root, info.dir), "run.json").readText()) }.getOrNull()
    fun delete(info: UxRunInfo) { File(root, info.dir).deleteRecursively(); saveIndex(loadIndex().filter { it.runId != info.runId }); _runs.value = loadIndex() }

    // ================================================================= loops
    private suspend fun sampler() {
        var lastRx = TrafficStats.getTotalRxBytes(); var lastTx = TrafficStats.getTotalTxBytes(); var lastT = System.currentTimeMillis()
        var fg = ""; var lastFg = 0L
        val audio = app.getSystemService(AudioManager::class.java)
        val usage = usagePermitted()
        while (scope.isActive && _live.value.running) {
            val now = System.currentTimeMillis()
            val rx = TrafficStats.getTotalRxBytes(); val tx = TrafficStats.getTotalTxBytes()
            val dt = (now - lastT).coerceAtLeast(1)
            val rxK = ((rx - lastRx) * 8 / dt).toInt().coerceAtLeast(0); val txK = ((tx - lastTx) * 8 / dt).toInt().coerceAtLeast(0)
            lastRx = rx; lastTx = tx; lastT = now
            if (usage && now - lastFg > 2000) { lastFg = now; foreground()?.let { fg = it } }
            val call = audio.mode == AudioManager.MODE_IN_COMMUNICATION || audio.mode == AudioManager.MODE_IN_CALL
            val i = link.info()
            val state = link.linkState(i)
            val connected = i != null && state.connected
            val hidden = connected && state == LinkState.UP_HIDDEN
            val bssid = if (state == LinkState.UP) i?.bssid?.lowercase().orEmpty() else ""
            val f = if (connected) i!!.frequency else 0
            val s = UxSample(now, connected, bssid, if (connected) link.cleanSsid(i!!.ssid) else "", f, Ux.channelOf(f),
                if (connected) i!!.rssi else 0, if (connected) i!!.txLinkSpeedMbps else 0, if (connected) i!!.rxLinkSpeedMbps else 0, rxK, txK, call, fg, hidden, link.screenOn())
            synchronized(samples) { samples += s }
            if (ssid.isBlank() && s.ssid.isNotBlank()) ssid = s.ssid
            val ev = detector?.onSample(s).orEmpty()
            if (ev.isNotEmpty()) addEvents(ev)
            publish(s)
            delay(cfg.sampleMs.toLong().coerceIn(150, 2000))
        }
    }

    /** Enriches each event ~7 s after it happened (enough probes + log lines on both sides). */
    private suspend fun finisher() {
        while (scope.isActive && _live.value.running) {
            delay(1000)
            val now = System.currentTimeMillis()
            val todo = synchronized(events) { events.indices.filter { it !in finalized && now - events[it].t > 7000 } }
            if (todo.isEmpty()) continue
            val ps = synchronized(probes) { ArrayList(probes) }; val ss = synchronized(samples) { ArrayList(samples) }
            synchronized(events) { todo.forEach { idx -> events[idx] = enrich(events[idx], ps, ss); finalized += idx } }
            _live.value = _live.value.copy(events = recent())
        }
    }

    private fun enrich(e: UxEvent, ps: List<UxProbe>, ss: List<UxSample>): UxEvent {
        val ev = if (e.isSteer || e.type == UxEventType.RECONNECT || e.type == UxEventType.DISCONNECT)
            capture?.between(e.t - 6000, e.t + 3000)?.let { SteeringLog.relevant(it) } ?: e.evidence else e.evidence
        return UxAnalyzer.enrich(e, ps, ss, cfg, ev)
    }

    private fun addEvents(ev: List<UxEvent>) {
        synchronized(events) { events += ev }
        val steer = ev.lastOrNull { it.isSteer }
        ev.forEach { e -> capture?.mark("${e.type.label} ${e.fromLabel} -> ${e.toLabel}".trim()) }
        _live.value = _live.value.copy(events = recent(), lastSteerAt = steer?.t ?: _live.value.lastSteerAt,
            bandSteers = synchronized(events) { events.count { it.type == UxEventType.BAND_STEER } },
            apSteers = synchronized(events) { events.count { it.type == UxEventType.AP_STEER } },
            drops = synchronized(events) { events.count { it.type == UxEventType.DISCONNECT || it.type == UxEventType.RECONNECT } })
    }

    private fun recent(): List<UxEvent> = synchronized(events) { events.takeLast(6).reversed() }

    private fun publish(s: UxSample) {
        val tenS = s.t - 10_000
        val (rtt, loss) = synchronized(probes) {
            val last = probes.lastOrNull()?.rttMs
            var n = 0; var lost = 0
            for (k in probes.indices.reversed()) { val p = probes[k]; if (p.t < tenS) break; n++; if (p.rttMs == null) lost++ }
            last to if (n == 0) 0 else lost * 100 / n
        }
        _live.value = _live.value.copy(sample = s, node = if (s.connected) namer.name(s.bssid) else "", rttMs = rtt, loss10s = loss)
    }

    // ================================================================= gateway prober (ICMP every probeIntervalMs, bound to Wi-Fi)
    private fun startProber() {
        probing = true
        proberThread = Thread({
            val interval = cfg.probeIntervalMs.coerceIn(50, 2000)
            var fd: FileDescriptor? = null; var boundTo: Any? = null; var target: InetAddress? = null
            val id = Random().nextInt(0xffff); var seq = 0
            val buf = ByteArray(1024)
            while (probing) {
                val t0 = System.currentTimeMillis(); val n0 = System.nanoTime()
                var rtt: Float? = null
                try {
                    if (target == null) target = (cfg.probeTarget.ifBlank { link.gateway() }).takeIf { it.isNotBlank() }?.let { InetAddress.getByName(it) }
                    val net = link.network
                    if (fd == null || boundTo != net) {
                        fd?.let { runCatching { Os.close(it) } }
                        val t = target
                        fd = if (t == null) null else Os.socket(if (t is Inet6Address) OsConstants.AF_INET6 else OsConstants.AF_INET, OsConstants.SOCK_DGRAM,
                            if (t is Inet6Address) OsConstants.IPPROTO_ICMPV6 else OsConstants.IPPROTO_ICMP).also { s -> net?.bindSocket(s) }
                        boundTo = net
                    }
                    val s = fd; val t = target
                    if (s != null && t != null) {
                        seq = (seq + 1) and 0xffff
                        val v6 = t is Inet6Address
                        val pkt = ByteArray(8 + 32)
                        pkt[0] = (if (v6) 128 else 8).toByte(); pkt[4] = (id shr 8).toByte(); pkt[5] = id.toByte(); pkt[6] = (seq shr 8).toByte(); pkt[7] = seq.toByte()
                        if (!v6) { val c = checksum(pkt); pkt[2] = (c shr 8).toByte(); pkt[3] = c.toByte() }
                        Os.sendto(s, pkt, 0, pkt.size, 0, t, 0)
                        val by = n0 + interval * 1_000_000L
                        while (true) {
                            val left = ((by - System.nanoTime()) / 1_000_000L).toInt(); if (left <= 0) break
                            val pfd = StructPollfd().apply { this.fd = s; events = OsConstants.POLLIN.toShort() }
                            if (Os.poll(arrayOf(pfd), left) <= 0) break
                            val r = Os.recvfrom(s, buf, 0, buf.size, 0, null)
                            if (r >= 8 && (buf[0].toInt() and 0xff).let { it == 0 || it == 129 } && (((buf[6].toInt() and 0xff) shl 8) or (buf[7].toInt() and 0xff)) == seq) {
                                rtt = (System.nanoTime() - n0) / 1_000_000f; break
                            }
                        }
                    }
                } catch (e: ErrnoException) {
                    fd?.let { runCatching { Os.close(it) } }; fd = null          // ENETUNREACH while roaming: just count as lost, rebind
                } catch (_: Exception) {
                    fd?.let { runCatching { Os.close(it) } }; fd = null
                }
                synchronized(probes) { probes += UxProbe(t0, rtt) }
                val rest = interval - (System.nanoTime() - n0) / 1_000_000L
                if (rest > 0) try { Thread.sleep(rest) } catch (_: InterruptedException) { break }
            }
            fd?.let { runCatching { Os.close(it) } }
        }, "ux-prober").apply { isDaemon = true; start() }
    }

    private fun checksum(b: ByteArray): Int {
        var s = 0; var i = 0
        while (i < b.size - 1) { s += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff); i += 2 }
        if (i < b.size) s += (b[i].toInt() and 0xff) shl 8
        while (s shr 16 != 0) s = (s and 0xffff) + (s shr 16)
        return s.inv() and 0xffff
    }

    // ================================================================= helpers
    private fun foreground(): String? = runCatching {
        val usm = app.getSystemService(UsageStatsManager::class.java)
        val now = System.currentTimeMillis()
        val ev = usm.queryEvents(now - 15_000, now); val e = UsageEvents.Event(); var last: String? = null
        while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) last = e.packageName }
        last
    }.getOrNull()

    /** `dumpsys wifi` snapshot (needs: adb shell pm grant com.marquis.wifiheatmap android.permission.DUMP). */
    private fun dumpsys(tag: String) {
        if (!dumpPermitted()) return
        runCatching {
            val f = File(runDir, "dumpsys_wifi_$tag.txt")
            val p = ProcessBuilder("dumpsys", "wifi").redirectErrorStream(true).redirectOutput(f).start()
            if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroy()
            if (f.length() > 200 && !f.readText().take(400).contains("Permission Denial")) dumps += f.name else { f.delete(); notes += "dumpsys wifi refused on this phone" }
        }
    }

    private fun deviceName() = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"

    private val idxSer = ListSerializer(UxRunInfo.serializer())
    private fun loadIndex(): List<UxRunInfo> = runCatching { Proto.json.decodeFromString(idxSer, File(root, "index.json").readText()) }.getOrNull() ?: emptyList()
    private fun saveIndex(l: List<UxRunInfo>) = File(root, "index.json").writeText(Proto.json.encodeToString(idxSer, l))
}

/** PCAPdroid (no-root VPN packet capture) control API → Wireshark-compatible .pcap of the call app's traffic. */
object PcapDroid {
    const val PKG = "com.emanuelef.remote_capture"
    private const val CTRL = "com.emanuelef.remote_capture.activities.CaptureCtrl"
    fun installed(ctx: Context) = runCatching { ctx.packageManager.getPackageInfo(PKG, 0); true }.getOrDefault(false)
    fun startIntent(pcapName: String, appFilter: String?): Intent = Intent(Intent.ACTION_VIEW).setClassName(PKG, CTRL)
        .putExtra("action", "start").putExtra("pcap_dump_mode", "pcap_file").putExtra("pcap_name", pcapName)
        .apply { if (!appFilter.isNullOrBlank()) putExtra("app_filter", appFilter) }
    fun stopIntent(): Intent = Intent(Intent.ACTION_VIEW).setClassName(PKG, CTRL).putExtra("action", "stop")
    fun storeIntent(): Intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=$PKG"))
}
