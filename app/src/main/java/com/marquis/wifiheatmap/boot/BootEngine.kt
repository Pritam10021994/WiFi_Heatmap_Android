package com.marquis.wifiheatmap.boot

import android.content.Context
import android.os.Build
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifiheatmap.cd.Pinger
import com.marquis.wifiheatmap.cd.WifiLink
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifitest.protocol.ApNamer
import com.marquis.wifitest.protocol.Boot
import com.marquis.wifitest.protocol.BootConfig
import com.marquis.wifitest.protocol.BootEvent
import com.marquis.wifitest.protocol.BootIteration
import com.marquis.wifitest.protocol.BootMedium
import com.marquis.wifitest.protocol.BootReport
import com.marquis.wifitest.protocol.BootRun
import com.marquis.wifitest.protocol.CdConfig
import com.marquis.wifitest.protocol.LinkState
import com.marquis.wifitest.protocol.LowerLayerLog
import com.marquis.wifitest.protocol.PingStats
import com.marquis.wifitest.protocol.PowerLoss
import com.marquis.wifitest.protocol.Proto
import com.marquis.wifitest.protocol.Ux
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext

@Serializable
data class BootRunInfo(val runId: String, val startedAt: Long, val endedAt: Long, val iterations: Int, val passed: Int, val stopped: String, val dir: String)

data class BootUi(
    val running: Boolean = false,
    val runId: String = "",
    val iteration: Int = 0,
    val total: Int = 0,
    val phase: String = "",
    val since: Long = 0,
    val lines: List<String> = emptyList(),     // live timeline of the current iteration
    val done: List<String> = emptyList(),      // one line per finished iteration
    val passed: Int = 0,
    val failed: Int = 0,
)

/**
 * Test Case 4 on the phone (Wi-Fi client of the ONT). The ONT is power-cycled by the external PDU script; the app
 * waits for the Wi-Fi loss, then measures association, IPv4 / IPv6 allocation, ONT LAN reachability, Internet v4 / v6
 * and Android validation from ONT power-ON, then 10 + 10 pings. Same columns as the laptop script. No ONT login.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BootEngine(private val app: Context, private val link: WifiLink) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _ui = MutableStateFlow(BootUi())
    val ui: StateFlow<BootUi> = _ui.asStateFlow()
    private val _runs = MutableStateFlow<List<BootRunInfo>>(emptyList())
    val runs: StateFlow<List<BootRunInfo>> = _runs.asStateFlow()
    private val prefs = app.getSharedPreferences("boot", Context.MODE_PRIVATE)
    val root = File(app.filesDir, "boot").apply { mkdirs() }
    private var job: Job? = null
    @Volatile private var stopReason = ""

    init { _runs.value = loadIndex() }

    fun config(): BootConfig = runCatching { Proto.json.decodeFromString(BootConfig.serializer(), prefs.getString("cfg", "") ?: "") }.getOrNull() ?: BootConfig()
    fun saveConfig(c: BootConfig) = prefs.edit().putString("cfg", Proto.json.encodeToString(BootConfig.serializer(), c)).apply()
    fun ontModel(): String = prefs.getString("ontModel", "") ?: ""
    fun ontFirmware(): String = prefs.getString("ontFw", "") ?: ""
    fun saveOnt(model: String, fw: String) = prefs.edit().putString("ontModel", model).putString("ontFw", fw).apply()

    fun start(cfg: BootConfig, tester: String): Boolean {
        if (_ui.value.running) return false
        saveConfig(cfg)
        stopReason = ""
        val runId = "BOOT-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        _ui.value = BootUi(running = true, runId = runId, total = cfg.iterations, phase = "Starting…", since = System.currentTimeMillis())
        job = scope.launch { run(runId, cfg, tester) }
        return true
    }

    fun stop(reason: String = "Stopped by user") { if (_ui.value.running) { stopReason = reason; job?.cancel() } }

    fun files(i: BootRunInfo): List<File> = File(root, i.dir).listFiles()?.filter { it.name != "run.json" }?.sortedBy { it.name } ?: emptyList()
    fun delete(i: BootRunInfo) { File(root, i.dir).deleteRecursively(); saveIndex(loadIndex().filter { it.runId != i.runId }); _runs.value = loadIndex() }

    // ================================================================= state helpers
    private var baseSsid = ""; private var baseBssid = ""      // the ONT the run started on
    @Volatile private var otherSsid = ""
    private fun connected(): Boolean {
        val i = link.info()
        if (!link.linkState(i).connected) return false
        val s = link.cleanSsid(i?.ssid); val b = i?.bssid?.takeIf { LinkState.isRealBssid(it) } ?: ""
        val same = PowerLoss.isSameOnt(baseSsid, baseBssid, s, b)
        otherSsid = if (same) "" else s
        return same
    }
    /** The ONT's own radio was heard shortly after the loss: it still has power. */
    private fun stillOnAir(lossAt: Long): Boolean = baseBssid.isNotBlank() &&
        link.heard().any { (b, t) -> PowerLoss.provesPowered(lossAt, t) && ApNamer.sameNode(baseBssid, b) }
    private fun globalV6(): List<String> = link.ipv6().filter { a ->
        runCatching { val x = InetAddress.getByName(a); x is Inet6Address && !x.isLinkLocalAddress && !x.isSiteLocalAddress && ((x.address[0].toInt() and 0xe0) == 0x20) }.getOrDefault(false)
    }
    private fun phase(p: String) { _ui.value = _ui.value.copy(phase = p, since = System.currentTimeMillis()) }

    private class Live(val index: Int) {
        var lossAt = 0L; val cuts = ArrayList<Long>(); var lastCut = 0L; var t0 = 0L; var ontReady = 0L; var endedAt = 0L; var aborted = ""
        var seenLoss = false; var falseLoss = false; var dropAt = 0L; var onAir = false; var other = ""
        val tl = ArrayList<BootEvent>()
        var m = BootMedium(medium = "WIFI")
    }
    private fun tl(l: Live, s: String) {
        l.tl += BootEvent(System.currentTimeMillis(), s)
        val ref = if (l.t0 > 0) l.t0 else l.lossAt
        _ui.value = _ui.value.copy(lines = l.tl.takeLast(8).map { String.format(Locale.US, "%+.1fs %s", (it.t - ref) / 1000.0, it.text) })
    }

    // ================================================================= the run
    private suspend fun run(runId: String, cfg: BootConfig, tester: String) {
        val dir = File(root, runId).apply { mkdirs() }
        val startedAt = System.currentTimeMillis()
        val adapter = "wlan0 (Android Wi-Fi)"
        val mac = link.clientMac()
        val ontIp = link.gateway().ifBlank { "192.168.1.1" }
        link.brief().let { baseSsid = it.ssid; baseBssid = it.bssid.lowercase() }
        val its = ArrayList<BootIteration>()
        var capture: LogCapture? = null
        if (LogCapture.permitted(app)) capture = LogCapture(File(dir, "$runId.log")).takeIf { it.start() }
        val t0Method = "the moment the phone detects the ONT is ON again = first Wi-Fi association after the power loss"
        fun runObj(stopped: String) = BootRun(runId, "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}", "${Build.MANUFACTURER} ${Build.MODEL}",
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", "$adapter · $mac", ontIp, ontModel(), ontFirmware(), tester, startedAt, System.currentTimeMillis(),
            stopped, t0Method, cfg, its.toList())
        var pending = if (!connected()) System.currentTimeMillis() else 0L
        var stopped = "Completed"
        try {
            for (i in 1..cfg.iterations) {
                var l = Live(i)
                var next = 0L
                while (true) {          // until a loss turns out to be a real power loss
                    l = Live(i)
                    l.m = BootMedium(medium = "WIFI", adapter = adapter, mac = mac)
                    _ui.value = _ui.value.copy(iteration = i, lines = emptyList())
                    // ---- 1. ONT power loss
                    if (pending > 0) { l.lossAt = pending; l.cuts += pending; l.lastCut = pending; tl(l, "ONT down / Wi-Fi lost (already down when the iteration started)") }
                    else {
                        phase("Waiting for ONT power loss (run your PDU script)…")
                        val limit = if (cfg.waitDownTimeoutSec > 0) System.currentTimeMillis() + cfg.waitDownTimeoutSec * 1000L else Long.MAX_VALUE
                        while (connected()) { if (System.currentTimeMillis() > limit) { stopped = "No ONT power loss within ${cfg.waitDownTimeoutSec} s"; return }; delay(200) }
                        val now = System.currentTimeMillis()
                        l.lossAt = now; l.cuts += now; l.lastCut = now; l.seenLoss = true; tl(l, "Wi-Fi lost – ONT power loss?")
                    }
                    pending = 0
                    // ---- 2. boot-up
                    phase("ONT booting – waiting for Wi-Fi, IPv4, IPv6, Internet…")
                    next = watchBoot(l, cfg, ontIp)
                    if (!l.falseLoss) break
                    _ui.value = _ui.value.copy(done = _ui.value.done + "Wi-Fi drop at ${Ux.time(l.lossAt).dropLast(4)} ignored: the ONT kept its power")
                }
                if (next > 0) { l.aborted = "ONT lost again before the test finished"; pending = next }
                else {
                    delay(cfg.settleSec * 1000L)
                    phase("Pinging ${cfg.pingCount} × ${cfg.ipv4Target} + ${cfg.ipv6Target}…")
                    pings(l, cfg)
                }
                l.endedAt = System.currentTimeMillis()
                l.t0 = l.m.upAt
                var it = Boot.evaluate(BootIteration(i, l.lossAt, l.cuts.toList(), l.t0, if (l.t0 > 0) "Wi-Fi associated (ONT detected ON)" else "ONT not detected ON", l.ontReady, 0,
                    l.endedAt, l.aborted, listOf(l.m), l.tl.toList()), cfg, ontIp)
                val m = it.media.first()
                if (!m.passed && capture != null) {
                    delay(800)
                    val stage = when (m.failStage) { "LINK" -> "CONNECT"; "IPV4" -> "IPV4"; "IPV6" -> "IPV6"; "PING6", "INET6" -> "PING6"; else -> "PING4" }
                    val d = LowerLayerLog.decode(capture.between(l.lossAt, System.currentTimeMillis()), 12, stage)
                    it = it.copy(media = listOf(m.copy(logCause = d.cause, logLines = d.lines)))
                }
                its += it
                val r = it.media.first()
                _ui.value = _ui.value.copy(passed = its.count { x -> x.passed }, failed = its.count { x -> !x.passed },
                    done = _ui.value.done + ("#$i ${if (r.passed) "PASS" else "FAIL " + (Boot.STAGE[r.failStage] ?: "")} · link ${Boot.sec(Boot.rel(r.upAt, it.t0))} · " +
                        "v4 ${Boot.sec(Boot.rel(r.v4At, it.t0))} · v6 ${Boot.sec(Boot.rel(r.v6At, it.t0))} · inet4 ${Boot.sec(Boot.rel(r.inet4At, it.t0))} · " +
                        "inet6 ${Boot.sec(Boot.rel(r.inet6At, it.t0))} s · ping ${r.ping4?.received ?: 0}/${r.ping6?.received ?: 0}"))
                runCatching { File(dir, "progress.csv").writeText(Boot.csv(runObj("in progress"))) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            stopped = stopReason.ifBlank { "Stopped" }
        } catch (e: Exception) {
            stopped = "Error: ${e.message}"
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                capture?.stop()
                val run = runObj(stopped)
                runCatching { save(run, dir) }
                File(dir, "progress.csv").delete()
                _runs.value = loadIndex()
                _ui.value = BootUi(done = _ui.value.done, passed = _ui.value.passed, failed = _ui.value.failed, phase = "Finished: $stopped · report in Downloads/ONT_Heatmaps")
            }
        }
    }

    /** Returns the time of a new power loss if the ONT went down again after it had handed out an address, else 0. */
    private suspend fun watchBoot(l: Live, cfg: BootConfig, ontIp: String): Long {
        val probes = HashMap<String, Deferred<Long?>>()
        var doneSince = 0L; var lastScan = 0L
        val one = CdConfig(pingCount = 1, pingTimeoutMs = 900, pingIntervalMs = 100)
        while (coroutineContext.isActive) {
            val now = System.currentTimeMillis()
            var m = l.m
            l.t0 = m.upAt                       // T0 = the phone detects the ONT is ON (Wi-Fi associated)
            val up = connected()
            if (!up && otherSsid.isNotBlank() && otherSsid != l.other) { l.other = otherSsid; tl(l, "joined another network \"$otherSsid\" – still waiting for \"$baseSsid\"") }
            val lostAt = if (l.dropAt > 0) l.dropAt else l.lossAt
            if (!up && !l.onAir && (l.dropAt > 0 || (l.seenLoss && m.upAt == 0L && l.cuts.size == 1)) && stillOnAir(lostAt)) { l.onAir = true; tl(l, "the ONT is still sending Wi-Fi → it did not lose power") }
            if (!up) {
                if (m.upAt > 0 && l.dropAt == 0L) { l.dropAt = now; l.onAir = false; tl(l, "Wi-Fi lost again – short drop or power cut?") }
                if (m.upAt > 0 && !l.onAir && !PowerLoss.isShortDrop(now - l.dropAt)) {
                    val at = l.dropAt; l.dropAt = 0L
                    if (l.ontReady > 0) { tl(l, "Wi-Fi stayed away → next power cycle"); probes.values.forEach { it.cancel() }; return at }
                    l.cuts += at; l.lastCut = at; tl(l, "power cut #${l.cuts.size} (Wi-Fi lost again)")
                    m = m.copy(upAt = 0, v4At = 0, v6At = 0, gwReplyAt = 0, inet4At = 0, inet6At = 0, ncsi4At = 0, ncsi6At = 0, v4 = "", v6 = "")
                    probes.values.forEach { it.cancel() }; probes.clear()
                }
                if (now - lastScan > 30_000) { lastScan = now; link.requestScan() }      // helps the phone notice the SSID is back
                l.m = m
            } else {
                if (l.dropAt > 0) { m = m.copy(flaps = m.flaps + 1); tl(l, "Wi-Fi back after ${Boot.sec(now - l.dropAt)} s → short drop, not a power cut"); l.dropAt = 0L; l.onAir = false }
                if (m.upAt == 0L && l.seenLoss && l.cuts.size == 1 && (l.onAir || PowerLoss.isShortDrop(now - l.lossAt))) {
                    l.falseLoss = true; tl(l, "Wi-Fi back after ${Boot.sec(now - l.lossAt)} s → not a power loss, waiting for the real one"); return 0
                }
                if (m.upAt == 0L) {
                    val i = link.info()
                    m = m.copy(upAt = now, ssid = link.cleanSsid(i?.ssid), bssid = i?.bssid?.lowercase()?.takeIf { LinkState.isRealBssid(it) } ?: "", band = Ux.bandOf(i?.frequency ?: 0),
                        channel = Ux.channelOf(i?.frequency ?: 0), rssi = i?.rssi ?: 0, speedMbps = i?.linkSpeed ?: 0)
                    if (baseSsid.isBlank()) { baseSsid = m.ssid; baseBssid = m.bssid }      // the run started with the ONT already off
                    l.m = m; l.t0 = now; tl(l, "ONT detected ON – Wi-Fi connected ${m.ssid} ${m.band} ch${m.channel} ${m.rssi} dBm (${(now - l.lossAt) / 1000} s after the power loss)")
                }
                if (m.ssid.isBlank()) link.info()?.takeIf { LinkState.isRealBssid(it.bssid) }?.let { m = m.copy(ssid = link.cleanSsid(it.ssid), bssid = it.bssid.lowercase()) }
                val v4 = link.ipv4()
                if (v4.isNotBlank()) {
                    if (v4.startsWith("169.254.")) { if (m.apipaAt == 0L) { m = m.copy(apipaAt = now); tl(l, "APIPA $v4") } }
                    else if (m.v4At == 0L) { m = m.copy(v4At = now, v4 = v4); tl(l, "IPv4 $v4") }
                }
                if (m.v4At > 0) {
                    val (srv, lease) = link.dhcp(); val dns = link.dns()
                    m = m.copy(gw4 = link.gateway(), dhcp = srv, leaseSec = lease, dns4 = dns.filter { !it.contains(':') }.joinToString(" "), dns6 = dns.filter { it.contains(':') }.joinToString(" "))
                }
                val g6 = globalV6()
                if (g6.isNotEmpty() && m.v6At == 0L) { m = m.copy(v6At = now); tl(l, "IPv6 ${g6.first()}") }
                if (m.v6At > 0) m = m.copy(v6 = g6.joinToString(" "), v6Origin = "SLAAC" + if (g6.size > 1) " (+temporary)" else "",
                    gw6 = if (link.hasDefaultRoute(true)) "fe80:: (router)" else "")
                // Android validation = Windows NCSI equivalent
                val valid = link.validated()
                m = m.copy(ncsiText = if (valid) "VALIDATED" else "not validated")
                if (valid && m.ncsi4At == 0L) { m = m.copy(ncsi4At = now); tl(l, "Android validated the network (Internet)") }
                if (valid && m.ncsi6At == 0L && m.v6At > 0 && link.hasDefaultRoute(true)) m = m.copy(ncsi6At = now)
                l.m = m
                // probes (single ICMP each, bound to Wi-Fi), restarted until the first reply
                val net = link.network          // null: Pinger does not send, so mobile data can never answer
                fun probe(key: String, target: String, v6: Boolean) {
                    val d = probes[key]
                    if (d != null && !d.isCompleted) return
                    val hit = d?.let { runCatching { it.getCompleted() }.getOrNull() }
                    if (hit != null) {
                        when (key) {
                            "gw" -> if (l.m.gwReplyAt == 0L) { l.m = l.m.copy(gwReplyAt = hit); tl(l, "ONT LAN $target replies"); if (l.ontReady == 0L) { l.ontReady = l.m.v4At; tl(l, "ONT ready – LAN IP handed out and the ONT answers") } }
                            "i4" -> if (l.m.inet4At == 0L) { l.m = l.m.copy(inet4At = hit); tl(l, "Internet IPv4 up ($target replies)") }
                            "i6" -> if (l.m.inet6At == 0L) { l.m = l.m.copy(inet6At = hit); tl(l, "Internet IPv6 up ($target replies)") }
                        }
                        return
                    }
                    probes[key] = scope.async {
                        val t = System.currentTimeMillis()
                        val s = runCatching { Pinger.ping(target, v6, net, one, link.isDefaultNetwork()) }.getOrNull()
                        if (s != null && s.received > 0) t + (s.minMs ?: 0.0).toLong() else null
                    }
                }
                if (l.m.v4At > 0 && l.m.gwReplyAt == 0L) probe("gw", ontIp.ifBlank { l.m.gw4 }, false)
                if (l.m.v4At > 0 && l.m.inet4At == 0L) probe("i4", cfg.ipv4Target, false)
                if (l.m.v6At > 0 && l.m.inet6At == 0L) probe("i6", cfg.ipv6Target, true)
            }
            // done?
            val r = l.m
            val v6ok = (r.v6At > 0 && r.inet6At > 0) || (cfg.ipv6Optional && r.v4At > 0 && now - r.v4At > 60_000)
            if (l.dropAt == 0L && r.v4At > 0 && r.inet4At > 0 && r.gwReplyAt > 0 && v6ok) {
                if (doneSince == 0L) doneSince = now
                if (r.ncsi4At > 0 || now - doneSince > 20_000) break
            }
            if (now - l.lastCut > cfg.bootTimeoutSec * 1000L) { tl(l, "boot timeout (${cfg.bootTimeoutSec} s after the power loss)"); break }
            phase(when {
                r.upAt == 0L -> "ONT off / booting – waiting for the ONT Wi-Fi (${(now - l.lastCut) / 1000} s)…"
                r.v4At == 0L -> "Connected – waiting for IPv4…"
                r.inet4At == 0L || r.gwReplyAt == 0L -> "IPv4 ${r.v4} – waiting for the ONT / Internet IPv4…"
                r.v6At == 0L -> "Waiting for IPv6…"
                r.inet6At == 0L -> "Waiting for Internet IPv6…"
                else -> "Waiting for Android validation…"
            })
            delay(250)
        }
        // collect the last finished probes
        probes.forEach { (k, d) -> if (d.isCompleted) runCatching { d.getCompleted() }.getOrNull()?.let { hit ->
            when (k) { "gw" -> if (l.m.gwReplyAt == 0L) l.m = l.m.copy(gwReplyAt = hit); "i4" -> if (l.m.inet4At == 0L) l.m = l.m.copy(inet4At = hit); "i6" -> if (l.m.inet6At == 0L) l.m = l.m.copy(inet6At = hit) }
        } else d.cancel() }
        if (l.ontReady == 0L && l.m.gwReplyAt > 0) l.ontReady = l.m.v4At
        return 0
    }

    private suspend fun pings(l: Live, cfg: BootConfig) {
        val m = l.m; val net = link.network
        val pc = CdConfig(pingCount = cfg.pingCount, pingIntervalMs = cfg.pingIntervalMs, pingTimeoutMs = cfg.pingTimeoutMs)
        val jobs = ArrayList<Deferred<Pair<Int, PingStats?>>>()
        if (m.v4At > 0 && m.upAt > 0) jobs += scope.async { 4 to runCatching { Pinger.ping(cfg.ipv4Target, false, net, pc, link.isDefaultNetwork()) }.getOrNull() }
        if (m.v6At > 0 && m.upAt > 0) jobs += scope.async { 6 to runCatching { Pinger.ping(cfg.ipv6Target, true, net, pc, link.isDefaultNetwork()) }.getOrNull() }
        if (jobs.isNotEmpty()) tl(l, "ping: ${jobs.size} series × ${cfg.pingCount}, gap ${cfg.pingIntervalMs} ms")
        jobs.awaitAll().forEach { (fam, s) ->
            val st = s?.let { it.copy(reason = Boot.pingReason(it, "IPv$fam", "Wi-Fi")) }
            l.m = if (fam == 4) l.m.copy(ping4 = st) else l.m.copy(ping6 = st)
        }
    }

    // ================================================================= outputs
    private fun save(run: BootRun, dir: File) {
        val base = "ONT_Bootup_${run.deviceName.replace(Regex("[^A-Za-z0-9]+"), "-")}_${run.runId}"
        val csv = Boot.csv(run); val pdf = BootReport.build(run)
        File(dir, "run.json").writeText(Proto.json.encodeToString(BootRun.serializer(), run))
        File(dir, "$base.csv").writeText(csv)
        File(dir, "$base.pdf").writeBytes(pdf)
        runCatching { Exporters.saveToDownloads(app, "$base.csv", "text/csv") { it.write(csv.toByteArray()) } }
        runCatching { Exporters.saveToDownloads(app, "$base.pdf", "application/pdf") { it.write(pdf) } }
        val info = BootRunInfo(run.runId, run.startedAt, run.endedAt, run.iterations.size, run.iterations.count { it.passed }, run.stoppedReason, dir.name)
        saveIndex(listOf(info) + loadIndex().filter { it.runId != info.runId })
    }

    private val idxSer = ListSerializer(BootRunInfo.serializer())
    private fun loadIndex(): List<BootRunInfo> = runCatching { Proto.json.decodeFromString(idxSer, File(root, "index.json").readText()) }.getOrNull() ?: emptyList()
    private fun saveIndex(l: List<BootRunInfo>) = File(root, "index.json").writeText(Proto.json.encodeToString(idxSer, l))
}
