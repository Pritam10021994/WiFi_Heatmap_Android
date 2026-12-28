package com.marquis.wifiheatmap.mesh

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.marquis.wifiheatmap.BuildConfig
import com.marquis.wifiheatmap.cd.IcmpProber
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifiheatmap.cd.PhoneState
import com.marquis.wifiheatmap.cd.WifiLink
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifitest.protocol.ApNamer
import com.marquis.wifitest.protocol.LinkState
import com.marquis.wifitest.protocol.MeshAnalyzer
import com.marquis.wifitest.protocol.MeshConfig
import com.marquis.wifitest.protocol.MeshEvent
import com.marquis.wifitest.protocol.MeshEventType
import com.marquis.wifitest.protocol.MeshEvents
import com.marquis.wifitest.protocol.MeshExport
import com.marquis.wifitest.protocol.MeshKpi
import com.marquis.wifitest.protocol.MeshReport
import com.marquis.wifitest.protocol.MeshRun
import com.marquis.wifitest.protocol.MeshSample
import com.marquis.wifitest.protocol.PhoneStatus
import com.marquis.wifitest.protocol.PingFailDetector
import com.marquis.wifitest.protocol.PingKpi
import com.marquis.wifitest.protocol.Preflight
import com.marquis.wifitest.protocol.Proto
import com.marquis.wifitest.protocol.RssiZone
import com.marquis.wifitest.protocol.RunJournal
import com.marquis.wifitest.protocol.SteeringDetector
import com.marquis.wifitest.protocol.SteeringLog
import com.marquis.wifitest.protocol.Ux
import com.marquis.wifitest.protocol.UxConfig
import com.marquis.wifitest.protocol.UxProbe
import com.marquis.wifitest.protocol.UxSample
import com.marquis.wifitest.protocol.VideoBuffer
import com.marquis.wifitest.protocol.VideoKpi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class MeshRunInfo(
    val runId: String, val topology: String, val startedAt: Long, val endedAt: Long, val verdict: String,
    val bandSteers: Int, val apSteers: Int, val failures: Int, val dir: String, val reasons: List<String> = emptyList(),
)

data class MeshLive(
    val running: Boolean = false,
    val runId: String = "",
    val startedAt: Long = 0,
    val sample: MeshSample? = null,
    val node: String = "",
    val zone: RssiZone = RssiZone.NONE,
    val gateway: PingKpi = PingKpi(),
    val internet: PingKpi = PingKpi(),
    val video: VideoKpi = VideoKpi(),
    val lastBurstMbps: Double? = null,
    val bursting: Boolean = false,
    val counts: Map<String, Int> = emptyMap(),
    val events: List<MeshEvent> = emptyList(),
    val logOn: Boolean = false,
    val hubOk: Boolean? = null,        // null = no hub configured
    val stopping: Boolean = false,
    val note: String = "",
)

/**
 * Test 6 (Test6_Mesh_Live): long-running client-experience monitor for ONT + mesh topologies.
 * Samples the Wi-Fi link, pings the gateway and the internet, plays an emulated video stream, runs periodic
 * throughput bursts, detects band / AP steering and failures, writes a log folder per failure and reports
 * everything to the lab PC hub (tools/mesh_monitor/mesh_hub.py), which shows the topology and adds node logs.
 */
class MeshEngine(private val app: Context, private val link: WifiLink, private val labels: () -> Map<String, String>) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _live = MutableStateFlow(MeshLive())
    val live: StateFlow<MeshLive> = _live.asStateFlow()
    private val _runs = MutableStateFlow<List<MeshRunInfo>>(emptyList())
    val runs: StateFlow<List<MeshRunInfo>> = _runs.asStateFlow()
    private val prefs = app.getSharedPreferences("mesh", Context.MODE_PRIVATE)
    val root = File(app.filesDir, "mesh").apply { mkdirs() }

    private var cfg = MeshConfig()
    private var namer = ApNamer(emptyMap())
    private var steering: SteeringDetector? = null
    private val samples = ArrayList<MeshSample>()
    private val gw = ArrayList<UxProbe>()
    private val inet = ArrayList<UxProbe>()
    private val events = ArrayList<MeshEvent>()
    private val captured = HashSet<String>()
    private val bursts = ArrayList<Double>()
    private val jobs = ArrayList<Job>()
    private val probers = ArrayList<IcmpProber>()
    private var capture: LogCapture? = null
    private var video: VideoBuffer? = null
    private val videoFetchBits = AtomicLong(0); private val videoFetchMs = AtomicLong(0)
    @Volatile private var videoSegments = 0
    @Volatile private var videoFails = 0
    @Volatile private var bursting = false
    private var gwFail: PingFailDetector? = null
    private var inetFail: PingFailDetector? = null
    private var runId = ""
    private var runDir: File = root
    private var startedAt = 0L
    private var tester = ""
    private var gateway = ""
    private var ssid = ""
    private var ip = ""
    private val notes = ArrayList<String>()

    private var journal: RunJournal? = null

    init { _runs.value = loadIndex(); scope.launch { recover() } }

    fun config(): MeshConfig = runCatching { Proto.json.decodeFromString(MeshConfig.serializer(), prefs.getString("cfg", "") ?: "") }.getOrNull() ?: MeshConfig()
    fun saveConfig(c: MeshConfig) = prefs.edit().putString("cfg", Proto.json.encodeToString(MeshConfig.serializer(), c)).apply()
    fun logcatPermitted() = LogCapture.permitted(app)
    fun dumpPermitted() = app.checkSelfPermission("android.permission.DUMP") == PackageManager.PERMISSION_GRANTED

    // ================================================================= start / stop
    fun start(c: MeshConfig, testerName: String): Boolean {
        if (_live.value.running) return false
        cfg = c; namer = ApNamer(labels()); steering = SteeringDetector(namer, UxConfig(sampleMs = c.sampleMs))
        synchronized(samples) { samples.clear() }; synchronized(gw) { gw.clear() }; synchronized(inet) { inet.clear() }
        synchronized(events) { events.clear(); captured.clear() }; synchronized(bursts) { bursts.clear() }
        notes.clear(); videoSegments = 0; videoFails = 0; videoFetchBits.set(0); videoFetchMs.set(0)
        startedAt = System.currentTimeMillis(); tester = testerName
        runId = "MESH-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(startedAt))
        runDir = File(root, runId).apply { mkdirs() }
        val b = link.brief()
        gateway = b.gateway; ssid = b.ssid; ip = link.ipv4()
        if (!b.connected) notes += "Wi-Fi was not connected when the test started"
        val failMs = c.pingFailSec * 1000L
        gwFail = PingFailDetector(MeshEventType.GATEWAY_PING_FAIL, c.gatewayTarget.ifBlank { gateway.ifBlank { "gateway" } }, failMs)
        inetFail = PingFailDetector(MeshEventType.INTERNET_PING_FAIL, c.internetTarget, failMs)

        Preflight.check(Preflight.MESH, PhoneState.read(app, link)).forEach { notes += "At start: ${it.text}" }

        capture = null
        if (c.logcat && logcatPermitted()) {
            val lc = LogCapture(File(runDir, "$runId.log"), SteeringLog.KEEP)
            if (lc.start()) { capture = lc; lc.mark("Test6_Mesh_Live started – ${c.topology}") } else notes += "logcat could not be started"
        } else if (c.logcat) notes += "Device Wi-Fi log not captured – grant once: ${LogCapture.GRANT_CMD}"

        _live.value = MeshLive(running = true, runId = runId, startedAt = startedAt, logOn = capture != null, hubOk = if (c.hubUrl.isBlank()) null else false)
        probers.clear()
        probers += IcmpProber("gw", link, { cfg.gatewayTarget.ifBlank { link.gateway() } }, c.gatewayProbeMs, c.probeTimeoutMs) { p -> synchronized(gw) { gw += p }; gwFail?.onProbe(p)?.let { onEvent(it) } }
        probers += IcmpProber("inet", link, { cfg.internetTarget }, c.internetProbeMs, c.probeTimeoutMs * 2) { p -> synchronized(inet) { inet += p }; inetFail?.onProbe(p)?.let { onEvent(it) } }
        probers.forEach { it.start() }
        jobs.clear(); jobs += scope.launch { sampler() }; jobs += scope.launch { grader() }; jobs += scope.launch { journaler() }
        if (c.video) jobs += scope.launch { videoLoop() }
        if (c.burstEveryMin > 0) jobs += scope.launch { burstLoop() }
        if (c.hubUrl.isNotBlank()) jobs += scope.launch { reporter() }
        MeshService.start(app)
        return true
    }

    fun mark(note: String = "") {
        if (!_live.value.running) return
        val n = note.ifBlank { "Mark ${synchronized(events) { events.count { it.type == MeshEventType.MARK } } + 1}" }
        onEvent(MeshEvent(System.currentTimeMillis(), MeshEventType.MARK, grade = "INFO", note = n))
    }

    fun stop(reason: String, onDone: (MeshRunInfo?) -> Unit = {}) {
        if (!_live.value.running || _live.value.stopping) { onDone(null); return }
        _live.value = _live.value.copy(stopping = true, note = "Saving report…")
        scope.launch {
            val info = runCatching { finish(reason) }.onFailure { notes += "save error: ${it.message}" }.getOrNull()
            _runs.value = loadIndex()
            _live.value = MeshLive()
            onDone(info)
        }
    }

    private suspend fun finish(reason: String): MeshRunInfo {
        probers.forEach { it.stop() }
        jobs.forEach { it.cancel() }
        delay(300)
        val endedAt = System.currentTimeMillis()
        capture?.mark("Test6_Mesh_Live stopped – $reason")
        // capture logs of failures that are still inside their after-window
        val pending = synchronized(events) { events.filter { it.type.failure && key(it) !in captured } }
        pending.forEach { runCatching { captureEvent(it) } }
        capture?.stop()
        val gws = synchronized(gw) { ArrayList(gw) }; val ins = synchronized(inet) { ArrayList(inet) }
        val evs = synchronized(events) { events.map { MeshEvents.gradeSteer(it, gws, cfg.gatewayProbeMs) }.sortedBy { it.t } }
        var run = MeshRun(runId, cfg, deviceName = deviceName(), deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", appVersion = BuildConfig.VERSION_NAME, tester = tester, ssid = ssid,
            ip = ip, gateway = gateway, startedAt = startedAt, endedAt = endedAt, stoppedReason = reason, apNames = namer.all(),
            samples = synchronized(samples) { ArrayList(samples) }, events = evs, logFile = if (capture != null) "$runId.log" else "", notes = notes.toList())
        run = run.copy(summary = MeshAnalyzer.summarize(run, gws, ins, videoKpi(), synchronized(bursts) { bursts.toList() }))
        postHub("/phone", status(final = true))
        return writeOutputs(run, runDir).also { journal?.delete(); journal = null }
    }

    /** Saves new samples, probes and events every 30 s, so a killed app does not lose the run. */
    private suspend fun journaler() {
        val ser = Proto.json
        val j = RunJournal(File(runDir, RunJournal.NAME)).also { journal = it }
        j.append(listOf('R' to ser.encodeToString(MeshRun.serializer(), MeshRun(runId, cfg, deviceName = deviceName(), deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", appVersion = BuildConfig.VERSION_NAME, tester = tester, ssid = ssid, ip = ip, gateway = gateway,
            startedAt = startedAt, apNames = labels(), logFile = if (capture != null) "$runId.log" else "", notes = notes.toList()))))
        var ns = 0; var ng = 0; var ni = 0; var saved: List<MeshEvent> = emptyList()
        while (scope.isActive && _live.value.running) {
            delay(30_000)
            val out = ArrayList<Pair<Char, String>>()
            synchronized(samples) { samples.drop(ns).also { ns = samples.size } }.forEach { out += 'S' to ser.encodeToString(MeshSample.serializer(), it) }
            synchronized(gw) { gw.drop(ng).also { ng = gw.size } }.forEach { out += 'G' to ser.encodeToString(UxProbe.serializer(), it) }
            synchronized(inet) { inet.drop(ni).also { ni = inet.size } }.forEach { out += 'I' to ser.encodeToString(UxProbe.serializer(), it) }
            val ev = synchronized(events) { events.toList() }          // an event can still change (end time, grade): the last copy wins
            ev.filterIndexed { i, e -> saved.getOrNull(i) != e }.forEach { out += 'E' to ser.encodeToString(MeshEvent.serializer(), it) }
            saved = ev
            runCatching { j.append(out) }
        }
    }

    /** Builds the report of runs that were cut off because the phone killed the app. */
    private fun recover() {
        root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            val f = File(dir, RunJournal.NAME)
            if (!f.exists() || dir.name == runId) return@forEach
            if (!File(dir, "run.json").exists()) runCatching {
                val base = RunJournal.read(f, 'R') { Proto.json.decodeFromString(MeshRun.serializer(), it) }.firstOrNull() ?: return@runCatching
                val ss = RunJournal.read(f, 'S') { Proto.json.decodeFromString(MeshSample.serializer(), it) }
                val gws = RunJournal.read(f, 'G') { Proto.json.decodeFromString(UxProbe.serializer(), it) }
                val ins = RunJournal.read(f, 'I') { Proto.json.decodeFromString(UxProbe.serializer(), it) }
                val es = RunJournal.read(f, 'E') { Proto.json.decodeFromString(MeshEvent.serializer(), it) }.associateBy { key(it) }.values.map { MeshEvents.gradeSteer(it, gws, base.config.gatewayProbeMs) }
                if (ss.isEmpty()) return@runCatching
                val run = base.copy(samples = ss, events = es.sortedBy { it.t }, endedAt = ss.last().t, stoppedReason = "The phone closed the app during the test – report recovered",
                    notes = base.notes + "The phone closed the app during the test. This report covers the part until ${Ux.time(ss.last().t)}; video totals and burst speeds are not included")
                writeOutputs(run.copy(summary = MeshAnalyzer.summarize(run, gws, ins, VideoKpi(), emptyList())), dir)
            }
            f.delete()
        }
    }

    private fun writeOutputs(run: MeshRun, runDir: File): MeshRunInfo {
        val base = "MESH_${run.config.topology}_${run.deviceName.replace(Regex("[^A-Za-z0-9]+"), "-")}_${run.runId.removePrefix("MESH-")}"
        val pdf = MeshReport.build(run)
        val ev = MeshExport.eventsCsv(run); val sm = MeshExport.samplesCsv(run)
        File(runDir, "run.json").writeText(Proto.json.encodeToString(MeshRun.serializer(), run))
        File(runDir, "$base.pdf").writeBytes(pdf)
        File(runDir, "${base}_events.csv").writeText(ev)
        File(runDir, "${base}_samples.csv").writeText(sm)
        runCatching { Exporters.saveToDownloads(app, "$base.pdf", "application/pdf") { it.write(pdf) } }
        runCatching { Exporters.saveToDownloads(app, "${base}_events.csv", "text/csv") { it.write(ev.toByteArray()) } }
        runCatching { Exporters.saveToDownloads(app, "${base}_samples.csv", "text/csv") { it.write(sm.toByteArray()) } }
        val s = run.summary
        val info = MeshRunInfo(run.runId, run.config.topology, run.startedAt, run.endedAt, s.verdict, s.bandSteers, s.apSteers,
            run.events.count { it.type.failure && it.type != MeshEventType.BAND_STEER && it.type != MeshEventType.AP_STEER }, runDir.name, s.reasons)
        saveIndex(listOf(info) + loadIndex().filter { it.runId != info.runId })
        return info
    }

    /** All files of a run, event folders included (for Share). */
    fun files(info: MeshRunInfo): List<File> = File(root, info.dir).walkTopDown().filter { it.isFile && it.name != "run.json" }.sortedBy { it.path }.toList()
    fun delete(info: MeshRunInfo) { File(root, info.dir).deleteRecursively(); saveIndex(loadIndex().filter { it.runId != info.runId }); _runs.value = loadIndex() }

    // ================================================================= events
    private fun key(e: MeshEvent) = "${e.type}@${e.t}"

    /** Adds or updates (same type + start time, e.g. a ping outage that just ended) an event; failures get a log folder. */
    private fun onEvent(e: MeshEvent) {
        val isNew = synchronized(events) {
            val i = events.indexOfFirst { key(it) == key(e) }
            if (i < 0) events += e else events[i] = e.copy(logFolder = events[i].logFolder, evidence = events[i].evidence)
            i < 0
        }
        capture?.mark("${e.label}${if (e.note.isNotBlank()) " – ${e.note}" else ""}")
        if (isNew && e.type.failure) scope.launch {
            delay(cfg.logAfterSec.coerceAtLeast(8) * 1000L)
            runCatching { captureEvent(e) }.onFailure { notes += "event log for ${e.label} failed: ${it.message}" }
        }
        publishCounts()
    }

    /** Writes events/<n>_<TYPE>_<time>/ with logcat, samples, probes, dumpsys and sends it to the hub. */
    private fun captureEvent(e0: MeshEvent) {
        val k = key(e0)
        val idx = synchronized(events) { if (!captured.add(k)) return; captured.size }
        val gws = synchronized(gw) { ArrayList(gw) }
        val e = synchronized(events) { events.firstOrNull { key(it) == k } } ?: e0
        val graded = MeshEvents.gradeSteer(e, gws, cfg.gatewayProbeMs)
        val name = MeshEvents.folderName(graded, idx)
        val dir = File(runDir, "events/$name").apply { mkdirs() }
        val from = e.t - cfg.logBeforeSec * 1000L; val to = (e.endT ?: e.t) + cfg.logAfterSec * 1000L
        val files = LinkedHashMap<String, String>()
        val log = capture?.between(from, to).orEmpty()
        files["logcat.txt"] = if (log.isNotEmpty()) log.joinToString("\n", postfix = "\n") else "logcat not available – grant READ_LOGS: ${LogCapture.GRANT_CMD}\n"
        val evidence = SteeringLog.relevant(capture?.between(e.t - 6000, e.t + 3000).orEmpty())
        val run = MeshRun(runId, cfg, apNames = namer.all(), samples = synchronized(samples) { samples.filter { it.t in from..to } })
        files["samples.csv"] = MeshExport.samplesCsv(run)
        files["probes.csv"] = MeshExport.probesCsv(gws, synchronized(inet) { ArrayList(inet) }, from, to)
        if (dumpPermitted()) runCatching {
            val p = ProcessBuilder("dumpsys", "wifi").redirectErrorStream(true).start()
            val txt = p.inputStream.bufferedReader().readText().take(400_000)
            if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroy()
            if (!txt.take(400).contains("Permission Denial")) files["dumpsys_wifi.txt"] = txt
        }
        val final = graded.copy(logFolder = name, evidence = evidence)
        files["event.json"] = Proto.json.encodeToString(MeshEvent.serializer(), final)
        files.forEach { (n, txt) -> File(dir, n).writeText(txt) }
        synchronized(events) { val i = events.indexOfFirst { key(it) == k }; if (i >= 0) events[i] = final.copy(endT = events[i].endT, durationMs = events[i].durationMs) }
        // hub: phone logs land next to the ONT / AP logs it captures for the same moment
        if (cfg.hubUrl.isNotBlank()) {
            val body = JsonObject(mapOf(
                "device" to JsonPrimitive(phoneName()), "ip" to JsonPrimitive(link.ipv4()), "event" to JsonPrimitive(final.type.name),
                "label" to JsonPrimitive(final.label), "t" to JsonPrimitive(final.t), "folder" to JsonPrimitive(name),
                "files" to JsonObject(files.mapValues { JsonPrimitive(it.value.takeLast(3_000_000)) }),
            ))
            postHub("/phone/log", body.toString())
        }
        publishCounts()
    }

    private fun publishCounts() {
        val ev = synchronized(events) { events.toList() }
        _live.value = _live.value.copy(events = ev.takeLast(8).reversed(), counts = MeshEventType.entries.associate { t -> t.label to ev.count { it.type == t } }.filterValues { it > 0 })
    }

    // ================================================================= loops
    private suspend fun sampler() {
        var (lastRx, lastTx) = link.wifiBytes(); var lastT = System.currentTimeMillis()
        var lastGw = 0L; var lastIn = 0L
        while (scope.isActive && _live.value.running) {
            val now = System.currentTimeMillis()
            val (rx, tx) = link.wifiBytes()
            val dt = (now - lastT).coerceAtLeast(1)
            val rxK = ((rx - lastRx) * 8 / dt).toInt().coerceAtLeast(0); val txK = ((tx - lastTx) * 8 / dt).toInt().coerceAtLeast(0)
            lastRx = rx; lastTx = tx; lastT = now
            val i = link.info()
            val state = link.linkState(i)
            val connected = i != null && state.connected
            val hidden = connected && state == LinkState.UP_HIDDEN
            val bssid = if (state == LinkState.UP) i?.bssid?.lowercase().orEmpty() else ""
            val f = if (connected) i!!.frequency else 0
            val g = synchronized(gw) { gw.lastOrNull { it.t > lastGw } }?.also { lastGw = it.t }
            val n = synchronized(inet) { inet.lastOrNull { it.t > lastIn } }?.also { lastIn = it.t }
            val v = video
            val s = MeshSample(now, connected, bssid, f, Ux.channelOf(f), if (connected) i!!.rssi else 0,
                if (connected) i!!.txLinkSpeedMbps else 0, if (connected) i!!.rxLinkSpeedMbps else 0, rxK, txK, g?.rttMs, n?.rttMs,
                v?.bufferMs ?: 0, v != null && v.started && !v.playing && !bursting, hidden, link.screenOn())
            synchronized(samples) { samples += s }
            if (ssid.isBlank() && connected) ssid = link.cleanSsid(i!!.ssid)
            if (connected && ip.isBlank()) ip = link.ipv4()
            steering?.onSample(UxSample(now, s.connected, bssid, ssid, f, s.channel, s.rssi, s.txMbps, s.rxMbps, hidden = hidden))?.mapNotNull { MeshEvents.fromUx(it) }?.forEach { onEvent(it) }
            val win = now - 30_000
            _live.value = _live.value.copy(sample = s, node = if (s.connected) namer.name(bssid) else "", zone = if (s.connected) RssiZone.of(s.rssi, cfg) else RssiZone.NONE,
                gateway = synchronized(gw) { MeshKpi.ping(gw.takeLast(200), win) }, internet = synchronized(inet) { MeshKpi.ping(inet.takeLast(100), win) },
                video = videoKpi(), bursting = bursting)
            delay(cfg.sampleMs.toLong().coerceIn(200, 2000))
        }
    }

    /** Grades steers from the gateway-probe gap once enough probes exist after them. */
    private suspend fun grader() {
        while (scope.isActive && _live.value.running) {
            delay(2000)
            val now = System.currentTimeMillis()
            val gws = synchronized(gw) { gw.takeLast(600) }          // only recent steers are graded here
            synchronized(events) {
                for (i in events.indices) {
                    val e = events[i]
                    if (e.interruptMs == null && e.grade.isBlank() && now - e.t > 8000) events[i] = MeshEvents.gradeSteer(e, gws, cfg.gatewayProbeMs).let { if (it.grade.isBlank()) it.copy(grade = "INFO") else it }
                }
            }
            publishCounts()
        }
    }

    private fun videoKpi(): VideoKpi {
        val v = video ?: return VideoKpi()
        val ms = videoFetchMs.get()
        return VideoKpi(videoSegments, videoFails, v.startupMs, v.stalls, v.longStalls, v.stallTotalMs, v.maxStallMs,
            if (ms > 0) (videoFetchBits.get() / 1000.0 / ms * 10).toInt() / 10.0 else null, v.bufferMs, v.playing)
    }

    private fun sourceUrl(bytes: Long): String {
        val u = cfg.videoUrl.trim()
        val r = (Random().nextInt(Int.MAX_VALUE))
        return when {
            u.isBlank() -> "http://${com.marquis.wifitest.protocol.SpeedtestConfig.DEFAULT_HOST}/download?size=$bytes&nocache=$r"
            "{bytes}" in u -> u.replace("{bytes}", bytes.toString()) + (if ('?' in u) "&" else "?") + "nocache=$r"
            else -> u
        }
    }

    /** Downloads [bytes] over Wi-Fi; returns the ms it took, or null on failure. */
    private fun fetch(bytes: Long, deadlineMs: Long = 8000): Long? {
        val net = link.network ?: return null
        val t0 = System.nanoTime()
        val c = (net.openConnection(URL(sourceUrl(bytes))) as HttpURLConnection).apply {
            connectTimeout = 3000; readTimeout = 4000; useCaches = false
            setRequestProperty("Range", "bytes=0-${bytes - 1}")
        }
        return try {
            if (c.responseCode !in 200..299) return null
            val buf = ByteArray(32 * 1024); var got = 0L
            c.inputStream.use { ins ->
                while (got < bytes) {
                    val n = ins.read(buf); if (n < 0) break; got += n
                    if ((System.nanoTime() - t0) / 1_000_000 > deadlineMs) break
                }
            }
            if (got < bytes * 0.9) null else (System.nanoTime() - t0) / 1_000_000
        } catch (ignored: Exception) { null } finally { c.disconnect() }
    }

    private suspend fun videoLoop() {
        val segMs = cfg.videoSegmentSec * 1000L
        val v = VideoBuffer(segMs, cfg.videoStartSec * 1000L, cfg.stallFailMs.toLong()).also { it.begin(System.currentTimeMillis()); video = it }
        val bytes = cfg.videoKbps * 1000L / 8 * cfg.videoSegmentSec
        var wasBursting = false
        while (scope.isActive && _live.value.running) {
            val now = System.currentTimeMillis()
            if (bursting) { if (!wasBursting) { v.pause(now); wasBursting = true }; delay(200); continue }
            if (wasBursting) { v.resume(now); wasBursting = false }
            v.tick(now)?.let { onEvent(it) }
            if (v.wants(cfg.videoBufferSec * 1000L)) {
                val ms = fetch(bytes, deadlineMs = 10_000)
                if (ms != null) {
                    videoSegments++; videoFetchBits.addAndGet(bytes * 8); videoFetchMs.addAndGet(ms)
                    v.onSegment(System.currentTimeMillis())?.let { onEvent(it) }
                } else { videoFails++; delay(500) }
            } else delay(100)
        }
    }

    private suspend fun burstLoop() {
        while (scope.isActive && _live.value.running) {
            delay(cfg.burstEveryMin * 60_000L)
            if (!_live.value.running) break
            bursting = true; _live.value = _live.value.copy(bursting = true)
            val t0 = System.currentTimeMillis()
            val total = AtomicLong(0)
            val end = t0 + cfg.burstSec * 1000L
            val threads = (1..4).map {
                Thread {
                    while (System.currentTimeMillis() < end) {
                        val net = link.network ?: break
                        val c = runCatching { (net.openConnection(URL(sourceUrl(25_000_000))) as HttpURLConnection).apply { connectTimeout = 3000; readTimeout = 3000 } }.getOrNull() ?: break
                        try {
                            val buf = ByteArray(64 * 1024)
                            c.inputStream.use { ins -> while (System.currentTimeMillis() < end) { val n = ins.read(buf); if (n < 0) break; total.addAndGet(n.toLong()) } }
                        } catch (ignored: Exception) { Thread.sleep(200) } finally { c.disconnect() }
                    }
                }.apply { isDaemon = true; start() }
            }
            threads.forEach { it.join(cfg.burstSec * 1000L + 5000) }
            val mbps = (total.get() * 8 / 1000.0 / (System.currentTimeMillis() - t0).coerceAtLeast(1) * 10).toInt() / 10.0
            synchronized(bursts) { bursts += mbps }
            bursting = false
            _live.value = _live.value.copy(bursting = false, lastBurstMbps = mbps)
            onEvent(MeshEvent(t0, MeshEventType.THROUGHPUT, endT = System.currentTimeMillis(), grade = "INFO", note = "$mbps Mb/s down (4 streams, ${cfg.burstSec} s)"))
        }
    }

    private suspend fun reporter() {
        while (scope.isActive && _live.value.running) {
            val ok = postHub("/phone", status(final = false))
            _live.value = _live.value.copy(hubOk = ok)
            delay(cfg.reportEverySec.coerceIn(1, 30) * 1000L)
        }
    }

    private fun status(final: Boolean): String {
        val l = _live.value; val s = l.sample
        val st = PhoneStatus(device = phoneName(), model = "${Build.MANUFACTURER} ${Build.MODEL}", runId = if (final) "" else runId, ip = link.ipv4(),
            mac = link.clientMac(), ssid = ssid, connected = s?.connected == true, bssid = s?.bssid ?: "", node = l.node, band = Ux.shortBand(Ux.bandOf(s?.freq ?: 0)),
            channel = s?.channel ?: 0, rssi = if (s != null && s.connected) s.rssi else null, zone = l.zone.name, txMbps = s?.txMbps ?: 0, rxMbps = s?.rxMbps ?: 0,
            downKbps = s?.rxKbps ?: 0, upKbps = s?.txKbps ?: 0, gateway = l.gateway, internet = l.internet, video = l.video, lastBurstMbps = l.lastBurstMbps,
            counts = l.counts, recent = l.events.take(5).map { it.copy(evidence = emptyList()) }, t = System.currentTimeMillis())
        return Proto.json.encodeToString(PhoneStatus.serializer(), st)
    }

    /** POST JSON to the hub over Wi-Fi; true when it answered 2xx. */
    private fun postHub(path: String, json: String): Boolean {
        val base = cfg.hubUrl.trim().trimEnd('/').ifBlank { return false }
        return runCatching {
            val u = URL(if (base.startsWith("http")) base + path else "http://$base$path")
            val c = ((link.network?.openConnection(u)) ?: u.openConnection()) as HttpURLConnection
            c.connectTimeout = 2000; c.readTimeout = 4000; c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(json.toByteArray()) }
            val code = c.responseCode; c.disconnect(); code in 200..299
        }.getOrDefault(false)
    }

    private fun phoneName() = cfg.phoneName.ifBlank { deviceName() }
    private fun deviceName() = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
    private val idxSer = ListSerializer(MeshRunInfo.serializer())
    private fun loadIndex(): List<MeshRunInfo> = runCatching { Proto.json.decodeFromString(idxSer, File(root, "index.json").readText()) }.getOrNull() ?: emptyList()
    private fun saveIndex(l: List<MeshRunInfo>) { File(root, "index.json").writeText(Proto.json.encodeToString(idxSer, l)); _runs.value = l }
}
