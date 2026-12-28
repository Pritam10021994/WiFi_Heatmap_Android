package com.marquis.wifiheatmap.cd

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.marquis.wifiheatmap.data.AppSettings
import com.marquis.wifitest.protocol.CdConfig
import com.marquis.wifitest.protocol.CdDiagnosis
import com.marquis.wifitest.protocol.CdIteration
import com.marquis.wifitest.protocol.CdRun
import com.marquis.wifitest.protocol.CdStage
import com.marquis.wifitest.protocol.LinkState
import com.marquis.wifitest.protocol.LowerLayerLog
import com.marquis.wifitest.protocol.OntInfo
import com.marquis.wifitest.protocol.PingStats
import com.marquis.wifitest.protocol.RootCauseAnalyzer
import com.marquis.wifitest.protocol.Proto
import com.marquis.wifitest.protocol.SlaveState
import com.marquis.wifitest.protocol.TimelineEvent
import com.marquis.wifitest.protocol.WifiBrief
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Local persistence of Test Case 3 runs: filesDir/cd_runs/<runId>.json */
class CdRunStore(context: Context) {
    private val dir = File(context.filesDir, "cd_runs").apply { mkdirs() }
    @Synchronized fun save(r: CdRun) {
        val f = File(dir, "${r.runId}.json")
        val tmp = File(dir, "${r.runId}.tmp")
        tmp.writeText(Proto.encodeRun(r))
        if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
    }
    fun all(): List<CdRun> = (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
        .mapNotNull { Proto.decodeRun(it.readText()) }.sortedByDescending { it.startedAt }
    fun delete(id: String) { File(dir, "$id.json").delete(); logFile(id).delete() }
    fun logFile(id: String) = File(dir, "$id.log")
}

data class CdUi(
    val state: SlaveState = SlaveState.IDLE,
    val runId: String = "",
    val iteration: Int = 0,
    val total: Int = 0,
    val phase: String = "Idle",
    val phaseStartedAt: Long = 0,
    /** For countdown phases (Wi-Fi OFF hold, gap) – when the phase ends. */
    val phaseEndsAt: Long = 0,
    val live: List<TimelineEvent> = emptyList(),
    val run: CdRun? = null,
    val message: String = "",
) {
    val running: Boolean get() = state == SlaveState.RUNNING || state == SlaveState.STARTING || state == SlaveState.STOPPING
}

/**
 * Test Case 3 engine – Wi-Fi connect / disconnect with data ping.
 *
 *  per iteration: Wi-Fi OFF (hold N s) → Wi-Fi ON → wait auto-reconnect to the previous SSID →
 *  wait IPv4 + IPv6 → ping IPv4 target → ping IPv6 target → record times + failure reasons.
 */
class CdEngine(
    private val context: Context,
    private val link: WifiLink,
    private val store: CdRunStore,
    private val settings: AppSettings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _ui = MutableStateFlow(CdUi())
    val ui: StateFlow<CdUi> = _ui.asStateFlow()
    private var job: Job? = null
    @Volatile private var stopReason = ""

    var onIteration: ((CdRun, CdIteration) -> Unit)? = null
    var onRunFinished: ((CdRun) -> Unit)? = null

    val deviceName: String get() = settings.deviceName.ifBlank { "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}" }

    fun loadConfig(): CdConfig = settings.cdConfigJson.takeIf { it.isNotBlank() }
        ?.let { runCatching { Proto.json.decodeFromString(CdConfig.serializer(), it) }.getOrNull() } ?: CdConfig()

    fun saveConfig(c: CdConfig) { settings.cdConfigJson = Proto.json.encodeToString(CdConfig.serializer(), c) }

    private val ontPrefs = context.getSharedPreferences("cd_ont", Context.MODE_PRIVATE)
    fun loadOnt(): OntInfo = ontPrefs.getString("ont", null)
        ?.let { runCatching { Proto.json.decodeFromString(OntInfo.serializer(), it) }.getOrNull() } ?: OntInfo()
    fun saveOnt(o: OntInfo) { ontPrefs.edit().putString("ont", Proto.json.encodeToString(OntInfo.serializer(), o)).apply() }

    @Volatile private var logs: LogCapture? = null

    private fun setPhase(p: String, endsAt: Long = 0) =
        _ui.update { it.copy(phase = p, phaseStartedAt = System.currentTimeMillis(), phaseEndsAt = endsAt) }

    /** Returns an error message, or null when the run started. */
    fun start(
        config: CdConfig,
        source: String = "Standalone",
        runId: String = newRunId(),
        tester: String = "",
        ont: OntInfo = loadOnt(),
    ): String? {
        if (job?.isActive == true) return "A test is already running"
        val cfg = config.sanitized()
        val base = link.brief()
        if (!base.wifiEnabled) return "Wi-Fi is OFF – turn it on and connect to the ONT SSID first"
        if (!base.connected) return "Not connected – connect to the ONT Wi-Fi first (Step 1)"
        if (base.ssid.isBlank()) return "SSID hidden by Android – turn Location ON, set Location permission to 'Allow all the time' and open this app once on the phone"
        stopReason = ""
        val run = CdRun(
            runId = runId,
            deviceId = settings.deviceId,
            deviceName = deviceName,
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            firmware = Build.DISPLAY,
            tester = tester,
            source = source,
            config = cfg,
            baseline = base,
            startedAt = System.currentTimeMillis(),
            ont = ont,
            logCapture = if (LogCapture.permitted(context)) "ON (READ_LOGS granted)" else "OFF – grant READ_LOGS via adb to capture",
        )
        store.save(run)
        _ui.value = CdUi(SlaveState.STARTING, runId, 0, cfg.iterations, "Starting", System.currentTimeMillis(), run = run)
        job = scope.launch { execute(run, cfg) }
        return null
    }

    fun stop(reason: String = "Stopped by user") {
        if (job?.isActive != true) return
        stopReason = reason
        _ui.update { it.copy(state = SlaveState.STOPPING, phase = "Stopping…") }
        job?.cancel()
    }

    /** One-shot: Wi-Fi OFF for [seconds], then back ON (Master "Wi-Fi OFF" button). */
    fun wifiOffFor(seconds: Int): String? {
        if (job?.isActive == true) return "Busy – a test is running"
        val secs = seconds.coerceIn(1, 3600)
        job = scope.launch {
            _ui.update { it.copy(state = SlaveState.WIFI_OFF_TIMER, message = "") }
            try {
                setPhase("Wi-Fi OFF for $secs s", System.currentTimeMillis() + secs * 1000L)
                if (!link.setEnabled(false)) {
                    _ui.update { it.copy(message = "Android refused the Wi-Fi toggle") }
                    return@launch
                }
                delay(secs * 1000L)
            } finally {
                withContext(NonCancellable) {
                    link.setEnabled(true)
                    _ui.update { it.copy(state = SlaveState.IDLE, phase = "Idle", phaseEndsAt = 0) }
                }
            }
        }
        return null
    }

    private suspend fun execute(run0: CdRun, cfg: CdConfig) {
        var run = run0
        var wifiTouched = false
        if (LogCapture.permitted(context)) {
            val lc = LogCapture(store.logFile(run0.runId))
            if (lc.start()) logs = lc else run = run.copy(logCapture = "OFF – logcat could not be started")
        }
        try {
            _ui.update { it.copy(state = SlaveState.RUNNING) }
            if (cfg.startDelaySec > 0) {
                setPhase("Start delay", System.currentTimeMillis() + cfg.startDelaySec * 1000L)
                delay(cfg.startDelaySec * 1000L)
            }
            var i = 1
            while (currentCoroutineContext().isActive && (cfg.iterations == 0 || i <= cfg.iterations)) {
                _ui.update { it.copy(iteration = i, live = emptyList()) }
                wifiTouched = true
                logs?.mark("ITERATION $i START")
                val raw = iterate(i, cfg, run0.baseline.ssid)
                wifiTouched = false
                logs?.mark("ITERATION $i END ${if (raw.passed) "PASS" else "FAIL ${raw.failStage.label}"}")
                val logged = attachLogs(raw)
                val itn = logged.copy(rootCause = RootCauseAnalyzer.classify(run, logged))
                run = run.copy(iterations = run.iterations + itn)
                store.save(run)
                _ui.update { it.copy(run = run) }
                onIteration?.invoke(run, itn)
                if (itn.failStage == CdStage.WIFI_OFF && itn.reason.contains("refused")) {
                    stopReason = "Stopped: Android refused the Wi-Fi toggle"
                    break
                }
                if (cfg.stopAfterFails > 0 && run.iterations.takeLastWhile { !it.passed }.size >= cfg.stopAfterFails) {
                    stopReason = "Stopped after ${cfg.stopAfterFails} failures in a row – check the ONT now, it is still in the failed state"
                    break
                }
                i++
                if (cfg.iterations == 0 || i <= cfg.iterations) {
                    setPhase("Gap before next iteration", System.currentTimeMillis() + cfg.gapSeconds * 1000L)
                    delay(cfg.gapSeconds * 1000L)
                }
            }
            if (stopReason.isBlank()) stopReason = "Completed"
        } catch (e: CancellationException) {
            if (stopReason.isBlank()) stopReason = "Cancelled"
        } catch (e: Exception) {
            stopReason = "Error: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            withContext(NonCancellable) {
                if (wifiTouched || !link.isEnabled()) link.setEnabled(true)
                logs?.mark("RUN END – $stopReason")
                logs?.stop()
                logs = null
                run = run.copy(endedAt = System.currentTimeMillis(), stoppedReason = stopReason)
                store.save(run)
                _ui.update { it.copy(state = SlaveState.IDLE, phase = stopReason, phaseEndsAt = 0, run = run) }
                onRunFinished?.invoke(run)
            }
        }
    }

    /** Adds the exact lower-layer cause (from logcat) to a failed iteration. */
    private suspend fun attachLogs(itn: CdIteration): CdIteration {
        val lc = logs ?: return itn
        if (itn.passed) return itn
        delay(1500) // let logd deliver the last lines
        val from = (if (itn.wifiOnAt > 0) itn.wifiOnAt else itn.startedAt) - 300
        val d = LowerLayerLog.decode(lc.between(from, System.currentTimeMillis()), stage = itn.failStage.name)
        return itn.copy(
            logCause = d.cause.ifBlank { "No Wi-Fi/DHCP error lines logged by Android in this window (enable Developer options → Wi-Fi verbose logging for more detail)" },
            logLines = d.lines,
        )
    }

    // ================================================================================ one iteration

    private class Timeline(private val t0: Long, private val sink: (TimelineEvent) -> Unit) {
        val events = ArrayList<TimelineEvent>()
        fun add(e: String) { val ev = TimelineEvent(System.currentTimeMillis() - t0, e); events += ev; sink(ev) }
    }

    private suspend fun iterate(index: Int, cfg: CdConfig, target: String): CdIteration {
        tick = null
        val startedAt = System.currentTimeMillis()
        val tl = Timeline(startedAt) { ev -> _ui.update { it.copy(live = (it.live + ev).takeLast(40)) } }
        val warnings = ArrayList<String>()
        fun fail(stage: CdStage, reason: String, extra: CdIteration.() -> CdIteration = { this }) =
            CdIteration(index, startedAt, false, stage, reason, warnings.toList(), timeline = tl.events.toList(),
                endedAt = System.currentTimeMillis()).extra()

        // ---------------- Step 2: Wi-Fi OFF
        setPhase("Wi-Fi OFF")
        val offCmd = System.currentTimeMillis()
        tl.add("Wi-Fi OFF command")
        val offAccepted = link.setEnabled(false)
        if (!offAccepted) tl.add("setWifiEnabled(false) refused by Android")
        var lastWs = -1
        val offOk = waitUntil(10_000) {
            val ws = link.wifiState()
            if (ws != lastWs) { tl.add("Radio ${link.wifiStateName(ws)}"); lastWs = ws }
            ws == WifiManager.WIFI_STATE_DISABLED
        }
        if (!offOk) {
            val reason = if (!offAccepted) CdDiagnosis.connect(CdDiagnosis.ConnectEvidence(toggleAccepted = false))
            else "Wi-Fi did not turn OFF within 10 s (radio ${link.wifiStateName()})"
            return fail(CdStage.WIFI_OFF, reason)
        }
        val offConfirm = System.currentTimeMillis()
        setPhase("Wi-Fi OFF – holding ${cfg.offSeconds} s", offConfirm + cfg.offSeconds * 1000L)
        delay(cfg.offSeconds * 1000L)
        val offHeld = System.currentTimeMillis() - offConfirm

        // ---------------- Step 3: Wi-Fi ON + auto-connect to the previous SSID
        setPhase("Wi-Fi ON – waiting for auto-connect")
        link.resetAuthErrors()
        link.detailedEvents.clear()
        val onCmd = System.currentTimeMillis()
        tl.add("Wi-Fi ON command")
        val trail = ArrayList<String>()
        var lastB = ""
        var assocBssid = ""
        fun trackBssid() {
            val b = link.info()?.bssid?.uppercase(java.util.Locale.US)
                ?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" } ?: return
            if (b != lastB) {
                if (lastB.isNotEmpty()) tl.add("BSSID changed $lastB -> $b")
                lastB = b
                trail += b + "@" + String.format(java.util.Locale.US, "%.1fs", (System.currentTimeMillis() - onCmd) / 1000.0)
            }
        }
        tick = { trackBssid() }
        val onAccepted = link.setEnabled(true)
        if (!onAccepted) tl.add("setWifiEnabled(true) refused by Android")
        var radioOnMs: Long? = null
        var assocAt: Long? = null
        var otherSsid = ""
        val sup = ArrayList<String>()
        val det = ArrayList<String>()
        var lastScanAt = 0L
        var hiddenAt = 0L          // associated, but Android hides the SSID (app in the background without location access)
        lastWs = -1
        fun sampleDetailed() {
            while (true) {
                val (t, d) = link.detailedEvents.poll() ?: break
                if (det.lastOrNull() != d) { det += d; tl.add("Net $d (+${t - onCmd} ms)") }
            }
            val d = link.detailedState()
            if (d.isNotBlank() && det.lastOrNull() != d) { det += d; tl.add("Net $d") }
        }
        val connected = waitUntil(cfg.connectTimeoutSec * 1000L) {
            val now = System.currentTimeMillis()
            val ws = link.wifiState()
            if (ws != lastWs) { tl.add("Radio ${link.wifiStateName(ws)}"); lastWs = ws }
            if (radioOnMs == null && ws == WifiManager.WIFI_STATE_ENABLED) radioOnMs = now - onCmd
            val ss = link.supplicantState()
            if (sup.lastOrNull() != ss) { sup += ss; tl.add("Supplicant $ss") }
            sampleDetailed()
            if (radioOnMs != null && now - lastScanAt > 8000) { link.requestScan(); lastScanAt = now }
            if (ss == "COMPLETED") {
                val b = link.info()
                val cur = link.cleanSsid(b?.ssid)
                if (cur.isBlank() && link.linkState(b) == LinkState.UP_HIDDEN) { if (hiddenAt == 0L) hiddenAt = now } else hiddenAt = 0L
                if (cur == target) {
                    assocAt = now
                    assocBssid = b?.bssid?.uppercase(java.util.Locale.US).orEmpty()
                    tl.add("Associated to \"$cur\" ${b?.bssid?.uppercase() ?: ""} ${b?.rssi ?: ""} dBm")
                    true
                } else if (hiddenAt != 0L && now - hiddenAt >= 1500) {      // stays hidden: Wi-Fi is connected, only its name is not readable
                    assocAt = hiddenAt
                    tl.add("Associated – SSID hidden by Android ${b?.rssi ?: ""} dBm")
                    warnings += "Android hid the SSID while connecting (app in the background without location access) – could not confirm that it is \"$target\""
                    true
                } else {
                    if (cur.isNotBlank() && cur != otherSsid) { otherSsid = cur; tl.add("Associated to OTHER network \"$cur\"") }
                    false
                }
            } else { hiddenAt = 0L; false }
        }
        if (!connected) {
            val (vis, scanRssi) = link.scanFor(target)
            val reason = CdDiagnosis.connect(CdDiagnosis.ConnectEvidence(
                toggleAccepted = onAccepted || radioOnMs != null,
                radioEnabled = radioOnMs != null,
                radioState = link.wifiStateName(),
                supplicantStates = sup,
                detailedStates = det,
                authErrors = link.authErrors,
                targetSsid = target,
                associatedSsid = otherSsid,
                targetVisible = vis,
                targetScanRssi = scanRssi,
                airplaneMode = link.airplaneMode(),
            ))
            tl.add("FAIL auto-connect: $reason")
            val nowBrief = link.brief()
            val radioMs = radioOnMs
            return fail(CdStage.CONNECT, reason) {
                copy(offConfirmMs = offConfirm - offCmd, offHeldMs = offHeld, radioOnMs = radioMs, link = nowBrief, wifiOnAt = onCmd,
                    bssidTrail = trail.toList())
            }
        }
        val assoc = assocAt!!
        val connectMs = assoc - onCmd

        // ---------------- Step 4: IPv4 + IPv6
        setPhase("Waiting for IPv4 / IPv6")
        var v4At: Long? = null
        var v6At: Long? = null
        var validatedAt: Long? = null
        var linkDrops = 0
        var lastSs = "COMPLETED"
        val ipDeadlineMs = cfg.ipTimeoutSec * 1000L
        waitUntil(ipDeadlineMs) {
            val now = System.currentTimeMillis()
            val v4 = link.ipv4()
            if (v4At == null && v4.isNotBlank() && !v4.startsWith("169.254.")) { v4At = now; tl.add("IPv4 $v4") }
            val g6 = CdDiagnosis.globalIpv6(link.ipv6())
            if (v6At == null && g6.isNotEmpty()) { v6At = now; tl.add("IPv6 ${g6.first()}") }
            if (validatedAt == null && link.validated()) { validatedAt = now; tl.add("Android VALIDATED internet") }
            val ss = link.supplicantState()
            if (ss != lastSs) {
                tl.add("Supplicant $ss")
                if (lastSs == "COMPLETED" && ss != "COMPLETED") linkDrops++
                lastSs = ss
            }
            sampleDetailed()
            val v4done = v4At != null
            val v6done = v6At != null || (!cfg.requireIpv6 && v4done && now - (v4At ?: now) > 10_000)
            v4done && v6done
        }
        val brief = link.brief()
        val (dhcpServer, lease) = link.dhcp()

        var stage = CdStage.NONE
        var reason = ""
        if (v4At == null) {
            stage = CdStage.IPV4
            reason = CdDiagnosis.ipv4(CdDiagnosis.Ipv4Evidence(
                ipv4 = link.ipv4(), gateway = brief.gateway, hasDefaultRoute = link.hasDefaultRoute(false),
                detailedStates = det, linkDrops = linkDrops, dhcpServer = dhcpServer,
            )).ifBlank { "No IPv4 address within ${cfg.ipTimeoutSec} s" }
            tl.add("FAIL IPv4: $reason")
        } else {
            CdDiagnosis.ipv4(CdDiagnosis.Ipv4Evidence(ipv4 = brief.ipv4, gateway = brief.gateway, hasDefaultRoute = link.hasDefaultRoute(false)))
                .takeIf { it.isNotBlank() }?.let { warnings += it }
        }
        if (v6At == null) {
            val r6 = CdDiagnosis.ipv6(CdDiagnosis.Ipv6Evidence(link.ipv6(), link.hasDefaultRoute(true), v4At != null))
                .ifBlank { "No global IPv6 address within ${cfg.ipTimeoutSec} s" }
            tl.add((if (cfg.requireIpv6) "FAIL IPv6: " else "WARN IPv6: ") + r6)
            if (cfg.requireIpv6 && stage == CdStage.NONE) { stage = CdStage.IPV6; reason = r6 } else warnings += "IPv6: $r6"
        }

        // ---------------- Step 5: ping IPv4 then IPv6, bound to the Wi-Fi network
        if (link.network == null && (v4At != null || v6At != null)) {
            setPhase("Waiting for Android to bring up the Wi-Fi network")
            if (!waitUntil(8000) { link.network != null }) warnings += "Wi-Fi Network object not available – ping not sent, to keep it off mobile data"
        }
        val ipNet = link.network
        var netLost = false
        var netLostMs: Long? = null
        var netChanged = false
        var v4Route: Boolean? = null
        var v6Route: Boolean? = null
        /** Notes when the Wi-Fi Network that got the addresses disappears or is replaced (link dropped after IP setup). */
        fun watchNet() {
            val cur = link.network
            if (ipNet != null && cur != ipNet && !netLost) {
                netLost = true
                netLostMs = System.currentTimeMillis() - onCmd
                tl.add(if (cur == null) "Wi-Fi network $ipNet LOST after IP setup" else "Wi-Fi network $ipNet LOST – Android re-created it as $cur")
            }
            if (netLost && cur != null && cur != ipNet && !netChanged) { netChanged = true }
        }
        var ping4: PingStats? = null
        var ping6: PingStats? = null
        /** Waits [secs] while still watching for Android's internet validation and for link loss. */
        suspend fun hold(secs: Int, label: String) {
            if (secs <= 0) return
            val end = System.currentTimeMillis() + secs * 1000L
            setPhase(label, end)
            while (System.currentTimeMillis() < end) {
                if (validatedAt == null && link.validated()) { validatedAt = System.currentTimeMillis(); tl.add("Android VALIDATED internet") }
                watchNet()
                trackBssid()
                delay(200)
            }
        }
        if (v4At != null || v6At != null) {
            tl.add("Wait ${cfg.prePingDelaySec} s before ping")
            hold(cfg.prePingDelaySec, "IP ready – waiting ${cfg.prePingDelaySec} s before ping")
        }
        if (v4At != null && cfg.pingV4) {
            setPhase("Ping IPv4 ${cfg.ipv4Target} (${cfg.pingType})")
            tl.add("Ping ${cfg.ipv4Target} ×${cfg.pingCount} – ${cfg.pingDescribe()}")
            watchNet(); trackBssid()
            v4Route = link.hasDefaultRoute(false)
            val lostBefore = netLost
            val p = runInterruptible(Dispatchers.IO) {
                Pinger.ping(cfg.ipv4Target, false, ipNet, cfg, link.isDefaultNetwork())
            }
            watchNet()
            val r = CdDiagnosis.ping(CdDiagnosis.PingEvidence(p, link.validated(), link.hasDefaultRoute(false), "IPv4", networkLost = netLost && (lostBefore || p.received < p.sent)))
            ping4 = p.copy(reason = r)
            tl.add("Ping IPv4 ${p.received}/${p.sent} avg ${p.avgMs ?: "-"} ms" + if (r.isNotBlank()) " – $r" else "")
            if (!p.within(cfg.maxPingLossPct) && stage == CdStage.NONE) { stage = CdStage.PING4; reason = if (p.received > 0) "$r – limit is ${cfg.maxPingLossPct}%" else r }
            else if (r.isNotBlank() && p.received > 0) warnings += r
        }
        if (v6At != null && cfg.pingV6) {
            if (v4At != null && cfg.pingV4 && cfg.pingGapSec > 0) {
                tl.add("Gap ${cfg.pingGapSec} s between IPv4 and IPv6 ping")
                hold(cfg.pingGapSec, "Gap ${cfg.pingGapSec} s before IPv6 ping")
            }
            setPhase("Ping IPv6 ${cfg.ipv6Target} (${cfg.pingType})")
            tl.add("Ping ${cfg.ipv6Target} ×${cfg.pingCount} – ${cfg.pingType}")
            watchNet(); trackBssid()
            v6Route = link.hasDefaultRoute(true)
            val lostBefore = netLost
            val p = runInterruptible(Dispatchers.IO) {
                Pinger.ping(cfg.ipv6Target, true, ipNet, cfg, link.isDefaultNetwork())
            }
            watchNet()
            val r = CdDiagnosis.ping(CdDiagnosis.PingEvidence(p, link.validated(), link.hasDefaultRoute(true), "IPv6", networkLost = netLost && (lostBefore || p.received < p.sent)))
            ping6 = p.copy(reason = r)
            tl.add("Ping IPv6 ${p.received}/${p.sent} avg ${p.avgMs ?: "-"} ms" + if (r.isNotBlank()) " – $r" else "")
            if (!p.within(cfg.maxPingLossPct) && stage == CdStage.NONE) { stage = CdStage.PING6; reason = if (p.received > 0) "$r – limit is ${cfg.maxPingLossPct}%" else r }
            else if (r.isNotBlank() && p.received > 0) warnings += r
        }
        watchNet()
        if (netLost && stage == CdStage.NONE) {
            warnings += if (netChanged) "Wi-Fi link dropped after IP setup and Android reconnected (new network)" else "Wi-Fi network lost after IP setup"
        }
        if (validatedAt == null && link.validated()) { validatedAt = System.currentTimeMillis(); tl.add("Android VALIDATED internet") }
        if (validatedAt == null) warnings += "Android did not mark the Wi-Fi network VALIDATED (no internet per Android's connectivity check)"
        tl.add(if (stage == CdStage.NONE) "PASS" else "FAIL at ${stage.label}")

        return CdIteration(
            index = index,
            startedAt = startedAt,
            passed = stage == CdStage.NONE,
            failStage = stage,
            reason = reason,
            warnings = warnings.toList(),
            offConfirmMs = offConfirm - offCmd,
            offHeldMs = offHeld,
            radioOnMs = radioOnMs,
            connectMs = connectMs,
            ipv4Ms = v4At?.minus(onCmd),
            ipv4AfterAssocMs = v4At?.minus(assoc),
            ipv6Ms = v6At?.minus(onCmd),
            ipv6AfterAssocMs = v6At?.minus(assoc),
            validatedMs = validatedAt?.minus(onCmd),
            link = link.brief(),
            dhcpServer = dhcpServer,
            leaseSec = lease,
            ping4 = ping4,
            ping6 = ping6,
            timeline = tl.events.toList(),
            endedAt = System.currentTimeMillis(),
            wifiOnAt = onCmd,
            assocBssid = assocBssid,
            bssidTrail = trail.toList(),
            netLostMs = netLostMs,
            v4DefaultRoute = v4Route,
            v6DefaultRoute = v6Route,
        ).also { tick = null }
    }

    /** Evidence sampler run on every poll of the current iteration (BSSID trail). */
    @Volatile private var tick: (() -> Unit)? = null

    /** Polls [cond] every 100 ms until true or [timeoutMs] elapses. */
    private suspend fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            tick?.invoke()
            if (cond()) return true
            delay(100)
        }
        return cond()
    }

    fun currentBrief(): WifiBrief = link.brief()

    /**
     * Log text for the Master: the logcat capture of the run when READ_LOGS was granted, otherwise an evidence log
     * built from the iteration timelines (so the Master always gets something to analyse).
     */
    fun logText(runId: String): Pair<String, String> {
        val f = store.logFile(runId)
        if (f.exists() && f.length() > 0) return runCatching { f.readText() }.getOrDefault("") to "logcat (READ_LOGS)"
        val run = store.all().firstOrNull { it.runId == runId } ?: return "" to "run not found on the phone"
        val sb = StringBuilder("# ${run.deviceName} ${run.runId} – app evidence log (READ_LOGS not granted: no logcat)\n")
        run.iterations.forEach { itn ->
            sb.append("===== ITERATION ${itn.index} ${if (itn.passed) "PASS" else "FAIL ${itn.failStage.label}: ${itn.reason}"}\n")
            itn.timeline.forEach { e -> sb.append(String.format(java.util.Locale.US, "+%.2fs %s\n", e.tMs / 1000.0, e.event)) }
            itn.rootCause?.let { sb.append("ROOT CAUSE ${it.code}: ${it.title} | ${it.detail}\n") }
        }
        return sb.toString() to "app evidence log (timelines)"
    }

    companion object {
        fun newRunId(): String = "CD-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) +
            "-" + UUID.randomUUID().toString().take(4)
    }
}
