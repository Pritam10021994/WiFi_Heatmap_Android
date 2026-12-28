package com.marquis.wifitest.protocol

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Test 6 – Mesh live experience (Test6_Mesh_Live): a long-running monitor for ONT + mesh AP topologies (star, daisy,
 * hybrid). The phone samples its Wi-Fi link, pings the gateway and the internet, plays an emulated video stream and
 * estimates VoIP quality, detects band / AP steering, and captures logs for every failure. It also reports its live
 * state to the lab PC hub (tools/mesh_monitor), which draws the topology and collects node-side logs.
 * Pure Kotlin: models, RSSI zones, KPI maths (jitter, MOS), failure detectors, video buffer model, CSV and hub payloads.
 */

@Serializable
data class MeshConfig(
    val topology: String = "Star",                // Star / Daisy / Hybrid – as built in the lab (the hub detects the real one)
    val hubUrl: String = "",                      // lab PC hub, e.g. http://192.168.1.50:8080 ("" = phone-only run)
    val phoneName: String = "",                   // name shown on the hub map ("" = phone model)
    val sampleMs: Int = 500,
    val gatewayTarget: String = "",               // "" = default gateway (ONT LAN IP)
    val gatewayProbeMs: Int = 500,
    val internetTarget: String = "8.8.8.8",
    val internetProbeMs: Int = 1000,
    val probeTimeoutMs: Int = 1000,               // gateway reply slower than this = lost (internet: twice this)
    val pingFailSec: Int = 20,                    // consecutive failure longer than this = failure event
    val video: Boolean = true,
    val videoUrl: String = "",                    // "" = Ookla server download endpoint (internet path)
    val videoKbps: Int = 5000,                    // emulated 1080p stream
    val videoSegmentSec: Int = 2,
    val videoBufferSec: Int = 10,                 // player keeps up to this much video buffered
    val videoStartSec: Int = 2,                   // buffer needed to (re)start playback
    val stallFailMs: Int = 2000,                  // buffering longer than this = failure event
    val burstEveryMin: Int = 10,                  // throughput burst test interval (0 = off)
    val burstSec: Int = 6,
    val good: Int = -60,                          // RSSI ≥ good → blue zone
    val moderate: Int = -70,                      // ≥ moderate → green
    val poor: Int = -80,                          // ≥ poor → yellow, below → red
    val logcat: Boolean = true,
    val logBeforeSec: Int = 60,
    val logAfterSec: Int = 15,
    val reportEverySec: Int = 2,
)

/** RSSI zone around the serving ONT / AP – the colour ring the web GUI draws the client in. */
@Serializable
enum class RssiZone(val label: String, val color: String) {
    GOOD("Good", "blue"), MODERATE("Moderate", "green"), POOR("Poor", "yellow"), BAD("Bad", "red"), NONE("No Wi-Fi", "grey");

    companion object {
        fun of(rssi: Int?, c: MeshConfig = MeshConfig()): RssiZone = when {
            rssi == null || rssi == 0 || rssi < -127 -> NONE
            rssi >= c.good -> GOOD
            rssi >= c.moderate -> MODERATE
            rssi >= c.poor -> POOR
            else -> BAD
        }
    }
}

@Serializable
enum class MeshEventType(val label: String, val failure: Boolean) {
    BAND_STEER("Band steer", true), AP_STEER("AP steer", true), ROAM("Roam (same unit)", false),
    WIFI_DISCONNECT("Wi-Fi disconnected", true), WIFI_RECONNECT("Wi-Fi reconnected", false),
    GATEWAY_PING_FAIL("Gateway ping failure", true), INTERNET_PING_FAIL("Internet ping failure", true),
    VIDEO_STALL("Video buffering", true), CHANNEL_CHANGE("Channel change", false),
    THROUGHPUT("Throughput test", false), MARK("Mark", false),
}

@Serializable
data class MeshSample(
    val t: Long,
    val connected: Boolean,
    val bssid: String = "",
    val freq: Int = 0,
    val channel: Int = 0,
    val rssi: Int = 0,
    val txMbps: Int = 0,
    val rxMbps: Int = 0,
    val rxKbps: Int = 0,
    val txKbps: Int = 0,
    val gwRtt: Float? = null,          // last gateway probe in this sample period (null = lost / none)
    val inetRtt: Float? = null,
    val videoBufferMs: Long = 0,
    val videoStalled: Boolean = false,
    /** Connected, but Android hides the BSSID from the app right now (see [LinkState.UP_HIDDEN]). */
    val hidden: Boolean = false,
    val screenOn: Boolean = true,
)

@Serializable
data class MeshEvent(
    val t: Long,
    val type: MeshEventType,
    val endT: Long? = null,
    val durationMs: Long? = null,
    val fromNode: String = "",
    val toNode: String = "",
    val fromBand: String = "",
    val toBand: String = "",
    val fromBssid: String = "",
    val toBssid: String = "",
    val fromRssi: Int = 0,
    val toRssi: Int = 0,
    val interruptMs: Long? = null,
    val grade: String = "",            // GOOD / OK / BAD / INFO
    val note: String = "",
    val logFolder: String = "",        // per-event log folder (phone + hub)
    val evidence: List<String> = emptyList(),
    /** Steer that happened while Android hid the BSSID: its time and gap are not known. */
    val timeUnknown: Boolean = false,
) {
    val label: String get() = when (type) {
        MeshEventType.BAND_STEER, MeshEventType.AP_STEER, MeshEventType.ROAM ->
            "${type.label} ${listOf(fromNode, Ux.shortBand(fromBand)).filter { it.isNotBlank() }.joinToString(" ")} → ${listOf(toNode, Ux.shortBand(toBand)).filter { it.isNotBlank() }.joinToString(" ")}"
        else -> type.label + (durationMs?.let { " ${"%.1f".format(it / 1000.0)} s" } ?: "")
    }
}

/** Rolling KPIs of one probe target. */
@Serializable
data class PingKpi(
    val sent: Int = 0,
    val lost: Int = 0,
    val avgMs: Double? = null,
    val minMs: Double? = null,
    val maxMs: Double? = null,
    val jitterMs: Double? = null,      // mean |Δ| between consecutive answered probes
    val lossPct: Double = 0.0,
    val mos: Double? = null,           // ITU-T G.107 E-model estimate (G.711, one-way = RTT/2)
)

@Serializable
data class VideoKpi(
    val segments: Int = 0,
    val failedFetches: Int = 0,
    val startupMs: Long? = null,
    val stalls: Int = 0,
    val longStalls: Int = 0,           // > stallFailMs
    val stallMs: Long = 0,
    val maxStallMs: Long = 0,
    val avgFetchMbps: Double? = null,
    val bufferMs: Long = 0,
    val playing: Boolean = false,
)

@Serializable
data class MeshSummary(
    val verdict: String = "",
    val reasons: List<String> = emptyList(),
    val observations: List<String> = emptyList(),
    val bandSteers: Int = 0,
    val apSteers: Int = 0,
    val disconnects: Int = 0,
    val pingFailures: Int = 0,
    val videoStalls: Int = 0,
    val gateway: PingKpi = PingKpi(),
    val internet: PingKpi = PingKpi(),
    val video: VideoKpi = VideoKpi(),
    val burstMbps: List<Double> = emptyList(),
    val avgRssi: Int? = null,
    val zoneShare: List<Pair<String, Long>> = emptyList(),   // "Good" → ms
    val nodeShare: List<Pair<String, Long>> = emptyList(),   // "ONT 5G" → ms
)

@Serializable
data class MeshRun(
    val runId: String,
    val config: MeshConfig,
    val deviceName: String = "",
    val deviceModel: String = "",
    val android: String = "",
    val appVersion: String = "",
    val tester: String = "",
    val ssid: String = "",
    val ip: String = "",
    val gateway: String = "",
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val stoppedReason: String = "",
    val apNames: Map<String, String> = emptyMap(),
    val samples: List<MeshSample> = emptyList(),
    val events: List<MeshEvent> = emptyList(),
    val summary: MeshSummary = MeshSummary(),
    val logFile: String = "",
    val notes: List<String> = emptyList(),
)

/** What the phone sends to the lab PC hub every few seconds (POST /phone). */
@Serializable
data class PhoneStatus(
    val device: String,
    val model: String = "",
    val runId: String = "",
    val ip: String = "",
    val mac: String = "",
    val ssid: String = "",
    val connected: Boolean = false,
    val bssid: String = "",
    val node: String = "",
    val band: String = "",
    val channel: Int = 0,
    val rssi: Int? = null,
    val zone: String = "",
    val txMbps: Int = 0,
    val rxMbps: Int = 0,
    val downKbps: Int = 0,
    val upKbps: Int = 0,
    val gateway: PingKpi = PingKpi(),
    val internet: PingKpi = PingKpi(),
    val video: VideoKpi = VideoKpi(),
    val lastBurstMbps: Double? = null,
    val counts: Map<String, Int> = emptyMap(),
    val recent: List<MeshEvent> = emptyList(),
    val t: Long = 0,
)

// =================================================================================== KPI maths
object MeshKpi {
    /** Rolling ping KPIs over the probes in [from, to]. */
    fun ping(probes: List<UxProbe>, from: Long = Long.MIN_VALUE, to: Long = Long.MAX_VALUE): PingKpi {
        val w = probes.filter { it.t in from..to }
        if (w.isEmpty()) return PingKpi()
        val ok = w.mapNotNull { it.rttMs?.toDouble() }
        val lost = w.size - ok.size
        val jit = if (ok.size >= 2) ok.zipWithNext { a, b -> abs(b - a) }.average() else null
        val avg = ok.takeIf { it.isNotEmpty() }?.average()
        val loss = lost * 100.0 / w.size
        return PingKpi(w.size, lost, avg?.r1(), ok.minOrNull()?.r1(), ok.maxOrNull()?.r1(), jit?.r1(), loss.r1(), mos(avg, jit, loss)?.let { (it * 100).roundToInt() / 100.0 })
    }

    /**
     * ITU-T G.107 E-model, simplified (G.711 with PLC): one-way delay = RTT / 2 + 2 × jitter + 10 ms codec.
     * R = 93.2 − Id − 2.5 × loss%;  MOS = 1 + 0.035 R + 7·10⁻⁶ R (R − 60)(100 − R).  ≥ 4.0 good, 3.6–4.0 fair, < 3.6 poor.
     */
    fun mos(avgRttMs: Double?, jitterMs: Double?, lossPct: Double): Double? {
        if (avgRttMs == null) return if (lossPct >= 100.0) 1.0 else null
        val eff = avgRttMs / 2 + 2 * (jitterMs ?: 0.0) + 10.0
        var r = if (eff < 160) 93.2 - eff / 40 else 93.2 - (eff - 120) / 10
        r -= 2.5 * lossPct
        r = r.coerceIn(0.0, 100.0)
        return (1 + 0.035 * r + 7e-6 * r * (r - 60) * (100 - r)).coerceIn(1.0, 4.5)
    }

    fun mosLabel(m: Double?) = when { m == null -> "-"; m >= 4.0 -> "Good"; m >= 3.6 -> "Fair"; m >= 3.1 -> "Poor"; else -> "Bad" }
    private fun Double.r1() = (this * 10).roundToInt() / 10.0
}

// =================================================================================== consecutive ping failure
/**
 * Reports a failure once the target has not answered for [failMs] in a row, and closes it (with its full duration)
 * at the first answer. [onProbe] returns the opened or the closed event.
 */
class PingFailDetector(private val type: MeshEventType, private val target: String, private val failMs: Long) {
    private var firstLost = 0L
    private var open: MeshEvent? = null
    val active: Boolean get() = open != null

    fun onProbe(p: UxProbe): MeshEvent? {
        if (p.rttMs == null) {
            if (firstLost == 0L) firstLost = p.t
            if (open == null && p.t - firstLost >= failMs) {
                open = MeshEvent(firstLost, type, grade = "BAD", note = "No reply from $target for ≥ ${failMs / 1000} s")
                return open
            }
            return null
        }
        val o = open
        val start = firstLost
        firstLost = 0; open = null
        return o?.copy(endT = p.t, durationMs = p.t - start, note = "No reply from $target for ${"%.1f".format((p.t - start) / 1000.0)} s")
    }
}

// =================================================================================== video stream model
/**
 * Emulated adaptive-free video player: segments of [segMs] video are downloaded in order; playback consumes the
 * buffer in real time once [startMs] is buffered. A stall starts when the buffer runs dry while playing, and ends
 * when [startMs] is buffered again. Times are wall-clock ms; call [tick] often (and on every segment).
 */
class VideoBuffer(private val segMs: Long, private val startMs: Long, private val stallFailMs: Long) {
    var bufferMs = 0L; private set
    var playing = false; private set
    var started = false; private set
    private var lastT = 0L
    private var stallFrom = 0L
    private var runStart = 0L
    var startupMs: Long? = null; private set
    var stalls = 0; private set
    var longStalls = 0; private set
    var stallTotalMs = 0L; private set
    var maxStallMs = 0L; private set
    private var paused = false
    private var longReported = false

    fun begin(t: Long) { runStart = t; lastT = t }
    /** Throughput bursts pause the player (no playback, no stall counting). */
    fun pause(t: Long) { tick(t); paused = true }
    fun resume(t: Long) { lastT = t; if (stallFrom > 0) stallFrom = t; paused = false }

    /** Returns a stall event when one ends, or when an ongoing stall crosses [stallFailMs] (reported once). */
    fun tick(t: Long): MeshEvent? {
        if (paused) { lastT = t; return null }
        if (playing) {
            val dt = t - lastT
            if (dt >= bufferMs) {               // ran dry
                stallFrom = lastT + bufferMs; bufferMs = 0; playing = false; stalls++; longReported = false
            } else bufferMs -= dt
        }
        lastT = t
        if (!playing && started && stallFrom > 0 && !longReported && t - stallFrom > stallFailMs) {
            longReported = true
            return MeshEvent(stallFrom, MeshEventType.VIDEO_STALL, grade = "BAD", note = "Video buffering for > ${stallFailMs / 1000.0} s (still buffering)")
        }
        return null
    }

    fun onSegment(t: Long): MeshEvent? {
        val ev = tick(t)
        bufferMs += segMs
        if (!playing && bufferMs >= startMs) {
            playing = true
            if (!started) { started = true; startupMs = t - runStart }
            else if (stallFrom > 0) {
                val d = t - stallFrom
                stallTotalMs += d; maxStallMs = max(maxStallMs, d)
                val long = d > stallFailMs
                if (long) longStalls++
                val e = MeshEvent(stallFrom, MeshEventType.VIDEO_STALL, endT = t, durationMs = d, grade = if (long) "BAD" else "OK",
                    note = "Video buffered for ${"%.1f".format(d / 1000.0)} s")
                stallFrom = 0
                return e
            }
            stallFrom = 0
        }
        return ev
    }

    /** True when the player wants another segment. */
    fun wants(maxBufferMs: Long) = bufferMs + segMs <= maxBufferMs
}

// =================================================================================== steering → mesh events
object MeshEvents {
    /** Maps a Test 5 steering-detector event onto a Test 6 event. */
    fun fromUx(e: UxEvent): MeshEvent? {
        val type = when (e.type) {
            UxEventType.BAND_STEER -> MeshEventType.BAND_STEER
            UxEventType.AP_STEER -> MeshEventType.AP_STEER
            UxEventType.BSSID_CHANGE -> MeshEventType.ROAM
            UxEventType.DISCONNECT -> MeshEventType.WIFI_DISCONNECT
            UxEventType.RECONNECT -> MeshEventType.WIFI_RECONNECT
            UxEventType.CHANNEL_CHANGE -> MeshEventType.CHANNEL_CHANGE
            else -> return null
        }
        return MeshEvent(e.t, type, fromNode = e.fromNode, toNode = e.toNode, fromBand = e.fromBand, toBand = e.toBand, fromBssid = e.fromBssid,
            toBssid = e.toBssid, fromRssi = e.fromRssi, toRssi = e.toRssi, durationMs = if (e.type == UxEventType.RECONNECT) e.handoverMs else null,
            grade = when (type) { MeshEventType.WIFI_DISCONNECT, MeshEventType.WIFI_RECONNECT -> "BAD"; MeshEventType.CHANNEL_CHANGE -> "INFO"; else -> "" },
            timeUnknown = e.timeUnknown,
            note = e.note + if (e.viaDisconnect && e.isSteer) " (hard handover: Wi-Fi dropped first)" else "")
    }

    /** Grades a steer from the gateway-probe gap around it (same rule as Test 5). */
    fun gradeSteer(e: MeshEvent, probes: List<UxProbe>, intervalMs: Int, goodMs: Long = 150, badMs: Long = 500): MeshEvent {
        if (e.type !in setOf(MeshEventType.BAND_STEER, MeshEventType.AP_STEER, MeshEventType.ROAM)) return e
        if (e.timeUnknown) return e.copy(grade = "INFO")
        val (gap, lost, _) = UxAnalyzer.interruption(e.t, probes, intervalMs)
        val g = when { gap == null -> if (lost > 0) "BAD" else "OK"; gap <= goodMs -> "GOOD"; gap <= badMs -> "OK"; else -> "BAD" }
        return e.copy(interruptMs = gap, grade = g)
    }

    fun folderName(e: MeshEvent, index: Int): String =
        "%03d_%s_%s".format(index, e.type.name, Ux.time(e.t).replace(":", "").replace(".", "_"))
}

// =================================================================================== summary
object MeshAnalyzer {
    fun summarize(run: MeshRun, gwProbes: List<UxProbe>, inetProbes: List<UxProbe>, video: VideoKpi, bursts: List<Double>): MeshSummary {
        val c = run.config
        val ev = run.events
        val reasons = ArrayList<String>(); val obs = ArrayList<String>()
        val disc = ev.filter { it.type == MeshEventType.WIFI_DISCONNECT }
        val pf = ev.filter { it.type == MeshEventType.GATEWAY_PING_FAIL || it.type == MeshEventType.INTERNET_PING_FAIL }
        val stalls = ev.filter { it.type == MeshEventType.VIDEO_STALL && it.grade == "BAD" }
        val steers = ev.filter { it.type == MeshEventType.BAND_STEER || it.type == MeshEventType.AP_STEER }
        if (disc.isNotEmpty()) reasons += "${disc.size} Wi-Fi disconnection(s): " + disc.take(3).joinToString("; ") { "${Ux.time(it.t)} from ${it.fromNode.ifBlank { "?" }} ${Ux.shortBand(it.fromBand)} at ${it.fromRssi} dBm" }
        pf.forEach { reasons += "${it.type.label} at ${Ux.time(it.t)} for ${it.durationMs?.let { d -> "%.1f s".format(d / 1000.0) } ?: "≥ ${c.pingFailSec} s (no recovery)"}" }
        if (stalls.isNotEmpty()) reasons += "${stalls.size} video buffering event(s) longer than ${c.stallFailMs / 1000.0} s (max ${"%.1f".format(stalls.maxOf { it.durationMs ?: 0 } / 1000.0)} s)"
        steers.filter { it.grade == "BAD" }.forEach { reasons += "${it.label} at ${Ux.time(it.t)}: data path ${it.interruptMs?.let { g -> "interrupted $g ms" } ?: "did not recover"}" }

        // the speed burst fills the link on purpose, so its pings say nothing about normal use
        val load = ev.filter { it.type == MeshEventType.THROUGHPUT }.map { it.t..(it.endT ?: it.t) }
        fun idle(p: List<UxProbe>) = if (load.isEmpty()) p else p.filter { x -> load.none { x.t in it } }
        val gw = MeshKpi.ping(idle(gwProbes)); val inet = MeshKpi.ping(idle(inetProbes))
        if ((inet.mos ?: 5.0) < 3.6) obs += "VoIP quality estimate MOS ${inet.mos} (${MeshKpi.mosLabel(inet.mos)}) – RTT ${inet.avgMs} ms, jitter ${inet.jitterMs} ms, loss ${inet.lossPct}%"
        if ((gw.jitterMs ?: 0.0) > 30) obs += "High jitter to the gateway: ${gw.jitterMs} ms (Wi-Fi contention or power save)"
        steers.filter { it.toRssi < it.fromRssi - 5 && it.fromRssi > -70 }.forEach { obs += "Steered from a good link to a weaker one at ${Ux.time(it.t)}: ${it.fromRssi} → ${it.toRssi} dBm" }
        val namer = ApNamer(run.apNames)
        val zone = share(run.samples) { s -> if (s.connected) RssiZone.of(s.rssi, c).label else RssiZone.NONE.label }
        val node = share(run.samples.filter { it.connected && it.bssid.isNotBlank() }) { s -> "${namer.name(s.bssid)} ${Ux.shortBand(Ux.bandOf(s.freq))}" }
        val badShare = zone.filter { it.first == RssiZone.BAD.label }.sumOf { it.second }
        val tot = zone.sumOf { it.second }.coerceAtLeast(1)
        if (badShare * 100 / tot >= 10) obs += "${badShare * 100 / tot}% of the time in the red zone (< ${c.poor} dBm) – check AP placement or steering thresholds"
        sticky(run.samples, c)?.let { obs += it }
        fun time(cond: (MeshSample) -> Boolean) = run.samples.zipWithNext().sumOf { (a, b) -> if (cond(a)) b.t - a.t else 0L }
        Visibility.hiddenNote(time { it.hidden })?.let { obs += it }
        Visibility.screenOffNote(time { !it.screenOn })?.let { obs += it }
        if (bursts.isNotEmpty()) obs += "Throughput bursts: min ${"%.0f".format(bursts.min())} / avg ${"%.0f".format(bursts.average())} / max ${"%.0f".format(bursts.max())} Mb/s"
        val verdict = when { reasons.isNotEmpty() -> "FAIL"; run.samples.none { it.connected } -> "INCONCLUSIVE"; else -> "PASS" }
        return MeshSummary(verdict, reasons, obs,
            bandSteers = ev.count { it.type == MeshEventType.BAND_STEER }, apSteers = ev.count { it.type == MeshEventType.AP_STEER },
            disconnects = disc.size, pingFailures = pf.size, videoStalls = ev.count { it.type == MeshEventType.VIDEO_STALL },
            gateway = gw, internet = inet, video = video, burstMbps = bursts,
            avgRssi = run.samples.filter { it.connected && it.rssi != 0 }.map { it.rssi }.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
            zoneShare = zone, nodeShare = node)
    }

    fun share(samples: List<MeshSample>, key: (MeshSample) -> String): List<Pair<String, Long>> {
        val m = LinkedHashMap<String, Long>()
        samples.zipWithNext().forEach { (a, b) -> val k = key(a); m[k] = (m[k] ?: 0) + min(b.t - a.t, 5_000) }
        return m.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    private fun sticky(samples: List<MeshSample>, c: MeshConfig): String? {
        var best = 0L; var start = 0L; var cur = ""
        for (s in samples) {
            if (s.connected && s.bssid.isNotBlank() && s.rssi != 0 && s.rssi < c.poor) {
                if (s.bssid != cur) { cur = s.bssid; start = s.t }
                best = max(best, s.t - start)
            } else { cur = ""; start = 0 }
        }
        return if (best >= 15_000) "Sticky client: ${best / 1000} s in the red zone on one AP without being steered" else null
    }
}

// =================================================================================== CSV
object MeshExport {
    private fun q(s: Any?): String { val t = s?.toString() ?: ""; return if (t.any { it == ',' || it == '"' || it == '\n' }) "\"" + t.replace("\"", "\"\"") + "\"" else t }
    private fun line(v: List<Any?>) = v.joinToString(",") { q(it) } + "\r\n"

    val SAMPLE_HEADERS = listOf("Time", "Connected", "Node", "BSSID", "Band", "Channel", "RSSI (dBm)", "Zone", "Tx link (Mbps)", "Rx link (Mbps)",
        "Down (kbps)", "Up (kbps)", "Gateway RTT (ms)", "Internet RTT (ms)", "Video buffer (s)", "Video stalled", "AP hidden by Android", "Screen on")
    val EVENT_HEADERS = listOf("Time", "End", "Event", "Failure", "Duration (ms)", "From", "To", "From BSSID", "To BSSID", "From RSSI", "To RSSI",
        "Interruption (ms)", "Grade", "Note", "Log folder")

    fun samplesCsv(r: MeshRun, from: Long = Long.MIN_VALUE, to: Long = Long.MAX_VALUE): String = buildString {
        val namer = ApNamer(r.apNames)
        append('﻿'); append(line(SAMPLE_HEADERS))
        r.samples.filter { it.t in from..to }.forEach { s ->
            append(line(listOf(Ux.time(s.t), if (s.connected) "Yes" else "No", if (s.connected && s.bssid.isNotBlank()) namer.name(s.bssid) else "", s.bssid, Ux.bandOf(s.freq), s.channel.takeIf { it > 0 },
                s.rssi.takeIf { s.connected }, if (s.connected) RssiZone.of(s.rssi, r.config).label else RssiZone.NONE.label, s.txMbps.takeIf { s.connected }, s.rxMbps.takeIf { s.connected },
                s.rxKbps, s.txKbps, s.gwRtt, s.inetRtt, "%.1f".format(s.videoBufferMs / 1000.0), if (s.videoStalled) "Yes" else "No",
                if (s.hidden) "Yes" else "No", if (s.screenOn) "Yes" else "No")))
        }
    }

    fun eventsCsv(r: MeshRun): String = buildString {
        append('﻿')
        append(line(listOf("Test", "Test6_Mesh_Live – ${r.config.topology} topology")))
        append(line(listOf("Verdict", r.summary.verdict, r.summary.reasons.joinToString(" | "))))
        append(line(listOf("Device", "${r.deviceName} · Android ${r.android}", "SSID", r.ssid, "Started", Ux.date(r.startedAt), "Ended", Ux.date(r.endedAt))))
        append("\r\n"); append(line(EVENT_HEADERS))
        r.events.forEach { e ->
            append(line(listOf(Ux.time(e.t), e.endT?.let { Ux.time(it) }, e.type.label, if (e.type.failure) "Yes" else "No", e.durationMs,
                listOf(e.fromNode, Ux.shortBand(e.fromBand)).filter { it.isNotBlank() }.joinToString(" "), listOf(e.toNode, Ux.shortBand(e.toBand)).filter { it.isNotBlank() }.joinToString(" "),
                e.fromBssid, e.toBssid, e.fromRssi.takeIf { it != 0 }, e.toRssi.takeIf { it != 0 }, e.interruptMs, e.grade, e.note, e.logFolder)))
        }
    }

    fun probesCsv(gw: List<UxProbe>, inet: List<UxProbe>, from: Long, to: Long): String = buildString {
        append(line(listOf("Time", "Target", "RTT (ms)")))
        (gw.filter { it.t in from..to }.map { it to "gateway" } + inet.filter { it.t in from..to }.map { it to "internet" }).sortedBy { it.first.t }
            .forEach { (p, k) -> append(line(listOf(Ux.time(p.t), k, p.rttMs ?: "lost"))) }
    }
}
