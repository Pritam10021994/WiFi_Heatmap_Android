package com.marquis.wifiheatmap.ux

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import com.marquis.wifiheatmap.BuildConfig
import com.marquis.wifiheatmap.cd.IcmpProber
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifiheatmap.cd.PhoneState
import com.marquis.wifiheatmap.cd.WifiLink
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifitest.protocol.ApNamer
import com.marquis.wifitest.protocol.LinkState
import com.marquis.wifitest.protocol.Preflight
import com.marquis.wifitest.protocol.Proto
import com.marquis.wifitest.protocol.RunJournal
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
    private var prober: IcmpProber? = null
    private var journal: RunJournal? = null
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

    init { _runs.value = loadIndex(); scope.launch { recover() } }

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
        Preflight.check(Preflight.STEERING, PhoneState.read(app, link)).forEach { notes += "At start: ${it.text}" }
        dumpsys("start")

        _live.value = UxLive(running = true, runId = runId, caseId = cfg.caseId, app = cfg.callApp, startedAt = startedAt, gateway = cfg.probeTarget.ifBlank { gateway },
            logOn = capture != null, pcapOn = pcap.isNotBlank())
        jobs = arrayListOf(scope.launch { sampler() }, scope.launch { finisher() }, scope.launch { journaler() })
        prober = IcmpProber("ux", link, { cfg.probeTarget.ifBlank { link.gateway() } }, cfg.probeIntervalMs.coerceIn(50, 2000), cfg.probeTimeoutMs) { p -> synchronized(probes) { probes += p } }.also { it.start() }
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
        jobs.forEach { it.cancel() }
        prober?.stop()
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
        return writeOutputs(run, runDir).also { journal?.delete(); journal = null }
    }

    /** Saves new samples, probes and events every 30 s, so a killed app does not lose the run. */
    private suspend fun journaler() {
        val ser = Proto.json
        val j = RunJournal(File(runDir, RunJournal.NAME)).also { journal = it }
        j.append(listOf('R' to ser.encodeToString(UxRun.serializer(), UxRun(runId, UxCases.byId(cfg.caseId), cfg, deviceName(), "${Build.MANUFACTURER} ${Build.MODEL}",
            "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", BuildConfig.VERSION_NAME, tester, ssid, clientMac, gateway, startedAt,
            apNames = labels, logFile = if (capture != null) "$runId.log" else "", notes = notes.toList()))))
        var ns = 0; var np = 0; var ne = 0
        while (scope.isActive && _live.value.running) {
            delay(30_000)
            val out = ArrayList<Pair<Char, String>>()
            synchronized(samples) { samples.drop(ns).also { ns = samples.size } }.forEach { out += 'S' to ser.encodeToString(UxSample.serializer(), it) }
            synchronized(probes) { probes.drop(np).also { np = probes.size } }.forEach { out += 'P' to ser.encodeToString(UxProbe.serializer(), it) }
            synchronized(events) { events.drop(ne).also { ne = events.size } }.forEach { out += 'E' to ser.encodeToString(UxEvent.serializer(), it) }
            runCatching { j.append(out) }
        }
    }

    /** Builds the report of runs that were cut off because the phone killed the app. */
    private fun recover() {
        root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            val f = File(dir, RunJournal.NAME)
            if (!f.exists() || dir.name == runId) return@forEach
            if (!File(dir, "run.json").exists()) runCatching {
                val base = RunJournal.read(f, 'R') { Proto.json.decodeFromString(UxRun.serializer(), it) }.firstOrNull() ?: return@runCatching
                val ss = RunJournal.read(f, 'S') { Proto.json.decodeFromString(UxSample.serializer(), it) }
                val ps = RunJournal.read(f, 'P') { Proto.json.decodeFromString(UxProbe.serializer(), it) }
                val es = RunJournal.read(f, 'E') { Proto.json.decodeFromString(UxEvent.serializer(), it) }.map { UxAnalyzer.enrich(it, ps, ss, base.config) }
                if (ss.isEmpty()) return@runCatching
                val run = base.copy(samples = ss, probes = ps, events = es.sortedBy { it.t }, endedAt = ss.last().t, stoppedReason = "The phone closed the app during the test – report recovered",
                    notes = base.notes + "The phone closed the app during the test. This report covers the part until ${Ux.time(ss.last().t)}")
                writeOutputs(run.copy(summary = UxAnalyzer.summarize(run)), dir)
            }
            f.delete()
        }
    }

    /** Writes run.json, PDF, CSVs (and copies to Downloads/ONT_Heatmaps); updates the results list. */
    private fun writeOutputs(run: UxRun, dir: File): UxRunInfo {
        val base = "UX_${run.case.id}_${run.deviceName.replace(Regex("[^A-Za-z0-9]+"), "-")}_${run.runId.removePrefix("UX-")}"
        val pdf = UxReport.build(run)
        val ev = UxExport.eventsCsv(run); val sm = UxExport.samplesCsv(run)
        File(dir, "run.json").bufferedWriter().use { it.write(Proto.json.encodeToString(UxRun.serializer(), run)) }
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
        var (lastRx, lastTx) = link.wifiBytes(); var lastT = System.currentTimeMillis()
        var fg = ""; var lastFg = 0L
        val audio = app.getSystemService(AudioManager::class.java)
        val usage = usagePermitted()
        var mobileCall = false
        while (scope.isActive && _live.value.running) {
            val now = System.currentTimeMillis()
            val (rx, tx) = link.wifiBytes()
            val dt = (now - lastT).coerceAtLeast(1)
            val rxK = ((rx - lastRx) * 8 / dt).toInt().coerceAtLeast(0); val txK = ((tx - lastTx) * 8 / dt).toInt().coerceAtLeast(0)
            lastRx = rx; lastTx = tx; lastT = now
            if (usage && now - lastFg > 2000) { lastFg = now; foreground()?.let { fg = it } }
            val mode = audio.mode
            val call = mode == AudioManager.MODE_IN_COMMUNICATION          // WhatsApp / Zoom / Meet; a mobile phone call is IN_CALL and does not use this Wi-Fi path
            if ((mode == AudioManager.MODE_IN_CALL) != mobileCall) { mobileCall = !mobileCall; mark(if (mobileCall) "Mobile phone call started" else "Mobile phone call ended") }
            if (cfg.probeTarget.isBlank()) link.gateway().takeIf { it.isNotBlank() && it != gateway }?.let {
                if (gateway.isNotBlank()) mark("Gateway changed $gateway -> $it")
                gateway = it; _live.value = _live.value.copy(gateway = it)
            }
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
            val todo = synchronized(events) { events.indices.filter { it !in finalized && now - events[it].t > 8000 } }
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
