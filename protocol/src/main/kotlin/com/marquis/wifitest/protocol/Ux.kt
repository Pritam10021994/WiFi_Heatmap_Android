package com.marquis.wifitest.protocol

import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * Test Case 5 – User experience under steering (Test5_User_Exp): band steering and AP steering
 * (ONT ⇄ mesh nodes) measured while a WhatsApp / Zoom / Google Meet call runs on the phone.
 * Pure Kotlin: models, AP/node naming, steering detector, interruption measurement, verdicts, CSV.
 */

@Serializable
enum class Steering(val label: String) { BAND("Band steering"), AP("AP steering") }

@Serializable
data class UxCase(
    val id: String,
    val topology: String,          // "GPON+1MESH" or "OTT: Mesh1+Mesh2"
    val steering: Steering,
    val app: String,               // "WhatsApp" or "Zoom/Google Meet"
    val platform: String,          // Android / iOS / Windows (as written in the test plan)
) {
    val title: String get() = "$topology: ${steering.label}: $app conference calling ($platform)"
    /** iOS cases cannot run on an Android phone; the Zoom/Meet (Windows) cases run here as an Android variant. */
    val runnableOnAndroid: Boolean get() = platform != "iOS"
    val androidNote: String get() = when (platform) {
        "Android" -> ""
        "Windows" -> "Planned on Windows – this app runs it as the Android variant (Zoom / Meet on the phone)"
        else -> "iOS case – run on an iPhone; not possible on Android"
    }
}

object UxCases {
    val all: List<UxCase> = run {
        val topo = listOf("GPON+1MESH", "OTT: Mesh1+Mesh2")
        val list = ArrayList<UxCase>()
        var n = 1
        for (t in topo) for (s in listOf(Steering.BAND, Steering.AP)) {
            list += UxCase("ONT_MESH_${n++}", t, s, "WhatsApp", "Android")
            list += UxCase("ONT_MESH_${n++}", t, s, "WhatsApp", "iOS")
            list += UxCase("ONT_MESH_${n++}", t, s, "Zoom/Google Meet", "Windows")
        }
        list
    }
    fun byId(id: String): UxCase = all.firstOrNull { it.id == id } ?: all.first()
}

/** Call apps the test can launch (first installed package wins). */
object CallApps {
    data class App(val name: String, val packages: List<String>)
    val WHATSAPP = App("WhatsApp", listOf("com.whatsapp", "com.whatsapp.w4b"))
    val ZOOM = App("Zoom", listOf("us.zoom.videomeetings"))
    val MEET = App("Google Meet", listOf("com.google.android.apps.tachyon", "com.google.android.apps.meetings"))
    val all = listOf(WHATSAPP, ZOOM, MEET)
    fun forCase(c: UxCase): List<App> = if (c.app == "WhatsApp") listOf(WHATSAPP) else listOf(ZOOM, MEET)
}

@Serializable
data class UxConfig(
    val caseId: String = "ONT_MESH_1",
    val callApp: String = "WhatsApp",
    val callPackage: String = "com.whatsapp",
    val sampleMs: Int = 300,
    val probeTarget: String = "",          // "" = default gateway (ONT LAN IP)
    val probeIntervalMs: Int = 200,
    val probeTimeoutMs: Int = 1000,        // a reply slower than this counts as lost
    val internetTarget: String = "8.8.8.8",
    val goodInterruptMs: Int = 150,        // ≤ this: users notice nothing
    val maxInterruptMs: Int = 500,         // > this: FAIL (audible / visible freeze)
    val minExpectedSteers: Int = 1,
    val pingPongWindowSec: Int = 30,
    val logcat: Boolean = true,
    val pcap: Boolean = false,
    val pcapAllApps: Boolean = false,
    val overlayAlpha: Float = 0.55f,
)

@Serializable
data class UxSample(
    val t: Long,
    val connected: Boolean,
    val bssid: String = "",
    val ssid: String = "",
    val freq: Int = 0,
    val channel: Int = 0,
    val rssi: Int = 0,
    val txMbps: Int = 0,
    val rxMbps: Int = 0,
    val rxKbps: Int = 0,
    val txKbps: Int = 0,
    val call: Boolean = false,
    val fg: String = "",
    /** Connected, but Android hides the BSSID / SSID from the app right now (see [LinkState.UP_HIDDEN]). */
    val hidden: Boolean = false,
    val screenOn: Boolean = true,
)

/** One gateway probe: send time and RTT (null = lost). */
@Serializable
data class UxProbe(val t: Long, val rttMs: Float? = null)

@Serializable
enum class UxEventType(val label: String) {
    BAND_STEER("Band steer"), AP_STEER("AP steer"), BSSID_CHANGE("BSSID change"), CHANNEL_CHANGE("Channel change"),
    DISCONNECT("Wi-Fi lost"), RECONNECT("Reconnected (same AP)"), CALL_START("Call start"), CALL_END("Call end"), MARK("Mark"),
}

@Serializable
data class UxEvent(
    val t: Long,
    val type: UxEventType,
    val fromBssid: String = "",
    val toBssid: String = "",
    val fromNode: String = "",
    val toNode: String = "",
    val fromBand: String = "",
    val toBand: String = "",
    val fromCh: Int = 0,
    val toCh: Int = 0,
    val fromRssi: Int = 0,
    val toRssi: Int = 0,
    val handoverMs: Long? = null,        // Wi-Fi state: last sample on the old BSSID → first on the new one
    val interruptMs: Long? = null,       // data path: gap between the last and first answered gateway probe
    val lostProbes: Int = 0,
    val rttPeakMs: Float? = null,
    val mediaStallMs: Long? = null,      // call traffic below 20 % of its baseline around the event
    val duringCall: Boolean = false,
    val viaDisconnect: Boolean = false,
    val pingPong: Boolean = false,
    val mechanism: String = "",
    val grade: String = "",              // GOOD / OK / BAD / INFO
    val note: String = "",
    val evidence: List<String> = emptyList(),
    /** The move happened while Android hid the BSSID: [t] is when it became visible, so no gap can be measured. */
    val timeUnknown: Boolean = false,
) {
    val isSteer: Boolean get() = type == UxEventType.BAND_STEER || type == UxEventType.AP_STEER || type == UxEventType.BSSID_CHANGE
    val fromLabel: String get() = listOf(fromNode, Ux.shortBand(fromBand), if (fromCh > 0) "ch$fromCh" else "").filter { it.isNotBlank() }.joinToString(" ")
    val toLabel: String get() = listOf(toNode, Ux.shortBand(toBand), if (toCh > 0) "ch$toCh" else "").filter { it.isNotBlank() }.joinToString(" ")
}

@Serializable
data class UxSummary(
    val verdict: String = "",            // PASS / FAIL / INCONCLUSIVE
    val reasons: List<String> = emptyList(),
    val observations: List<String> = emptyList(),
    val bandSteers: Int = 0,
    val apSteers: Int = 0,
    val otherRoams: Int = 0,
    val drops: Int = 0,
    val pingPongs: Int = 0,
    val expectedSteers: Int = 0,
    val avgInterruptMs: Long? = null,
    val maxInterruptMs: Long? = null,
    val probeLossPct: Double = 0.0,
    val avgRttMs: Double? = null,
    val callSeconds: Long = 0,
    val possibleCallDrops: Int = 0,
    val avgRssi: Int? = null,
    val timeShare: List<Pair<String, Long>> = emptyList(),   // "ONT 5G" → ms
)

@Serializable
data class UxRun(
    val runId: String,
    val case: UxCase,
    val config: UxConfig,
    val deviceName: String = "",
    val deviceModel: String = "",
    val android: String = "",
    val appVersion: String = "",
    val tester: String = "",
    val ssid: String = "",
    val clientMac: String = "",
    val gateway: String = "",
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val stoppedReason: String = "",
    val apNames: Map<String, String> = emptyMap(),
    val samples: List<UxSample> = emptyList(),
    val probes: List<UxProbe> = emptyList(),
    val events: List<UxEvent> = emptyList(),
    val summary: UxSummary = UxSummary(),
    val logFile: String = "",
    val logLines: Int = 0,
    val pcapName: String = "",
    val dumpsysFiles: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
)

// =================================================================================== helpers
object Ux {
    fun shortBand(b: String) = when {
        b.startsWith("2.4") -> "2.4G"; b.startsWith("5") -> "5G"; b.startsWith("6") -> "6G"; else -> b
    }
    fun bandOf(freq: Int) = when (freq) {
        in 2400..2500 -> "2.4 GHz"; in 4900..5924 -> "5 GHz"; in 5925..7125 -> "6 GHz"; else -> ""
    }
    fun channelOf(freq: Int) = when (freq) {
        2484 -> 14; in 2412..2472 -> (freq - 2407) / 5; in 5000..5924 -> (freq - 5000) / 5; in 5955..7115 -> (freq - 5950) / 5; else -> 0
    }
    private val tf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    fun time(t: Long) = if (t > 0) synchronized(tf) { tf.format(Date(t)) } else ""
    fun date(t: Long) = if (t > 0) synchronized(df) { df.format(Date(t)) } else ""
    fun ms(v: Long?) = if (v == null) "-" else "$v ms"
    fun dur(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

    /** Wireshark display filters for over-the-air (monitor mode) captures of steering. */
    fun wiresharkFilters(mac: String): List<Pair<String, String>> {
        val m = mac.lowercase().takeIf { Regex("([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(it) } ?: "<phone MAC>"
        return listOf(
            "This phone only" to "wlan.addr == $m",
            "Join / leave (auth, (re)assoc, deauth, disassoc)" to "wlan.addr == $m && wlan.fc.type_subtype in {0 1 2 3 10 11 12}",
            "802.11v BSS Transition (BTM request / response)" to "wlan.fixed.category_code == 10 && wlan.fixed.action_code in {7 8}",
            "802.11k neighbor report" to "wlan.fixed.category_code == 5 && wlan.fixed.action_code in {4 5}",
            "802.11r fast transition (FT auth / action)" to "wlan.fixed.auth.alg == 2 || wlan.fixed.category_code == 6",
            "4-way handshake after a roam" to "eapol && wlan.addr == $m",
            "Everything steering-related" to "wlan.addr == $m && (wlan.fc.type_subtype in {0 1 2 3 10 11 12} || wlan.fixed.category_code in {5 6 10} || eapol)",
        )
    }
}

// =================================================================================== AP / node naming
/**
 * Names BSSIDs as mesh nodes ("ONT", "Mesh1"…). Tester labels win; unlabeled BSSIDs join the node whose radio MAC
 * is adjacent (same OUI/serial, last byte within 7 – dual-band radios of one unit), else get an auto name.
 */
class ApNamer(labels: Map<String, String>) {
    private val labels = labels.mapKeys { it.key.lowercase() }.filterValues { it.isNotBlank() }
    private val cache = HashMap<String, String>()
    private var auto = 0

    fun name(bssid: String): String {
        val b = bssid.lowercase()
        if (b.isBlank()) return ""
        labels[b]?.let { return it }
        cache[b]?.let { return it }
        val n = labels.entries.firstOrNull { sameNode(it.key, b) }?.value
            ?: cache.entries.firstOrNull { sameNode(it.key, b) }?.value
            ?: "AP-${('A' + auto++)}"
        cache[b] = n
        return n
    }
    fun all(): Map<String, String> = labels + cache

    companion object {
        private fun bytes(m: String): IntArray? = m.split(':').takeIf { it.size == 6 }?.map { it.toIntOrNull(16) ?: return null }?.toIntArray()
        fun sameNode(a: String, b: String): Boolean {
            if (a.equals(b, true)) return true
            val x = bytes(a.lowercase()) ?: return false
            val y = bytes(b.lowercase()) ?: return false
            // locally-administered variants (first byte differs) of the same base MAC
            if ((1..4).all { x[it] == y[it] } && abs(x[5] - y[5]) <= 7) return true
            if ((0..3).all { x[it] == y[it] } && abs((x[4] * 256 + x[5]) - (y[4] * 256 + y[5])) <= 7) return true
            return false
        }
        /** Groups scan results (bssid → band) into nodes for the AP-map screen. */
        fun group(bssids: List<String>): List<List<String>> {
            val groups = ArrayList<MutableList<String>>()
            for (b in bssids.distinct()) {
                val g = groups.firstOrNull { gr -> gr.any { sameNode(it, b) } }
                if (g != null) g += b else groups += mutableListOf(b)
            }
            return groups
        }
    }
}

// =================================================================================== live detector
/** Incremental steering detector: feed samples in time order; returns events as soon as they happen. */
class SteeringDetector(private val namer: ApNamer, private val cfg: UxConfig) {
    private var cur: UxSample? = null          // last connected sample
    private var lostAt: Long = 0               // first disconnected sample after cur
    private var lostReported = false
    private var backAt: Long = 0               // link is up again after lostAt, but the BSSID is still hidden
    private var hiddenSeen = false             // BSSID was hidden at some point after cur
    private var callOn = false
    private val steers = ArrayList<UxEvent>()

    fun onSample(s: UxSample): List<UxEvent> {
        val out = ArrayList<UxEvent>()
        if (s.call != callOn) { callOn = s.call; out += UxEvent(s.t, if (s.call) UxEventType.CALL_START else UxEventType.CALL_END, duringCall = true, grade = "INFO", note = s.fg) }
        val c = cur
        if (s.connected && s.bssid.isBlank()) {      // link is up, Android only hides which AP: neither a loss nor a steer
            hiddenSeen = true
            if (lostAt != 0L && backAt == 0L) backAt = s.t
            return out
        }
        if (!s.connected) {
            if (backAt != 0L) { lostAt = 0; lostReported = false; backAt = 0 }     // came back hidden and dropped again: a new loss
            if (c != null && lostAt == 0L) lostAt = s.t
            if (c != null && !lostReported && s.t - lostAt >= 1500) {           // ignore sub-second blips here; the steer/reconnect reports them
                lostReported = true
                out += UxEvent(lostAt, UxEventType.DISCONNECT, fromBssid = c.bssid, fromNode = namer.name(c.bssid), fromBand = Ux.bandOf(c.freq), fromCh = c.channel,
                    fromRssi = c.rssi, duringCall = callOn, grade = "BAD", note = "Wi-Fi disconnected")
            }
            return out
        }
        if (c == null) { cur = s; return out }
        val via = lostAt != 0L
        val upAt = if (backAt != 0L) backAt else s.t
        val unknown = hiddenSeen && !via
        if (!s.bssid.equals(c.bssid, true)) {
            val fromNode = namer.name(c.bssid); val toNode = namer.name(s.bssid)
            val fb = Ux.bandOf(c.freq); val tb = Ux.bandOf(s.freq)
            val type = when {
                fromNode != toNode -> UxEventType.AP_STEER
                fb != tb -> UxEventType.BAND_STEER
                else -> UxEventType.BSSID_CHANGE
            }
            val prev = steers.lastOrNull()
            val pp = prev != null && prev.fromBssid.equals(s.bssid, true) && s.t - prev.t <= cfg.pingPongWindowSec * 1000L
            val ev = UxEvent(
                t = if (via) lostAt else s.t, type = type, fromBssid = c.bssid, toBssid = s.bssid, fromNode = fromNode, toNode = toNode,
                fromBand = fb, toBand = tb, fromCh = c.channel, toCh = s.channel, fromRssi = c.rssi, toRssi = s.rssi,
                handoverMs = if (unknown) null else upAt - c.t, duringCall = callOn || c.call, viaDisconnect = via, pingPong = pp, timeUnknown = unknown,
                note = if (unknown) "Moved while Android hid the BSSID – exact time and gap unknown" else "",
            )
            steers += ev; out += ev
        } else if (via && lostReported) {
            out += UxEvent(upAt, UxEventType.RECONNECT, fromBssid = c.bssid, toBssid = s.bssid, fromNode = namer.name(c.bssid), toNode = namer.name(s.bssid),
                fromBand = Ux.bandOf(c.freq), toBand = Ux.bandOf(s.freq), fromCh = c.channel, toCh = s.channel, fromRssi = c.rssi, toRssi = s.rssi,
                handoverMs = upAt - c.t, duringCall = callOn, viaDisconnect = true, grade = "BAD", note = "Reconnected to the same AP after ${(upAt - c.t) / 1000.0} s")
        } else if (s.channel != c.channel && s.channel > 0 && c.channel > 0) {
            out += UxEvent(s.t, UxEventType.CHANNEL_CHANGE, fromBssid = c.bssid, toBssid = s.bssid, fromNode = namer.name(c.bssid), toNode = namer.name(s.bssid),
                fromBand = Ux.bandOf(c.freq), toBand = Ux.bandOf(s.freq), fromCh = c.channel, toCh = s.channel, fromRssi = c.rssi, toRssi = s.rssi,
                duringCall = callOn, grade = "INFO", note = "Same BSSID changed channel (DFS / ACS / CSA)")
        }
        cur = s; lostAt = 0; lostReported = false; backAt = 0; hiddenSeen = false
        return out
    }
}

// =================================================================================== analysis
object UxAnalyzer {

    /** Data-path interruption around an event, from the gateway probes. */
    fun interruption(t: Long, probes: List<UxProbe>, intervalMs: Int, before: Long = 4000, after: Long = 6000): Triple<Long?, Int, Float?> {
        if (probes.isEmpty()) return Triple(null, 0, null)
        val i0 = probes.indexOfFirst { it.t >= t - before }.takeIf { it >= 0 } ?: return Triple(null, 0, null)
        val i1 = probes.indexOfLast { it.t <= t + after }.takeIf { it >= i0 } ?: return Triple(null, 0, null)
        val peak = probes.subList(i0, i1 + 1).mapNotNull { it.rttMs }.maxOrNull()
        // longest run of lost probes that touches the window
        var bestS = -1; var bestE = -1; var k = i0
        while (k <= i1) {
            if (probes[k].rttMs == null) {
                var s = k; while (s > 0 && probes[s - 1].rttMs == null) s--
                var e = k; while (e + 1 < probes.size && probes[e + 1].rttMs == null) e++
                if (bestS < 0 || e - s > bestE - bestS) { bestS = s; bestE = e }
                k = e + 1
            } else k++
        }
        // packets held back during a roam and delivered late are not lost, but the user hears the same gap
        val arrivals = probes.subList(i0, i1 + 1).mapNotNull { p -> p.rttMs?.let { p.t + it.toLong() } }.sorted()
        val stall = (arrivals.zipWithNext { a, b -> b - a }.maxOrNull() ?: 0L).minus(intervalMs).takeIf { it >= intervalMs / 2 } ?: 0L       // less is normal jitter
        if (bestS < 0) return Triple(stall, 0, peak)
        val lost = bestE - bestS + 1
        val okBefore = if (bestS > 0) probes[bestS - 1] else null
        val okAfter = probes.getOrNull(bestE + 1) ?: return Triple(null, lost, peak)     // never recovered (yet)
        val startT = okBefore?.let { it.t + (it.rttMs ?: 0f).toLong() } ?: probes[bestS].t
        val endT = okAfter.t + (okAfter.rttMs ?: 0f).toLong()
        return Triple(maxOf(endT - startT - intervalMs, stall), lost, peak)
    }

    /** Call traffic stall: samples whose rx rate fell below 20 % of the pre-event median. */
    fun mediaStall(t: Long, samples: List<UxSample>): Long? {
        val base = samples.filter { it.t in (t - 10_000)..(t - 2_000) && it.call }.map { it.rxKbps }.sorted()
        if (base.size < 4) return null
        val med = base[base.size / 2]
        if (med < 30) return null
        val win = samples.filter { it.t in (t - 3_000)..(t + 8_000) }
        if (win.size < 2) return null
        var stall = 0L
        for (i in 1 until win.size) if (win[i].rxKbps < med * 0.2) stall += win[i].t - win[i - 1].t
        return stall
    }

    fun grade(e: UxEvent, cfg: UxConfig): String = when {
        !e.isSteer && e.type != UxEventType.RECONNECT -> e.grade.ifBlank { "INFO" }
        e.type == UxEventType.RECONNECT -> "BAD"
        e.interruptMs == null -> if (e.lostProbes > 0) "BAD" else "OK"
        e.interruptMs <= cfg.goodInterruptMs -> "GOOD"
        e.interruptMs <= cfg.maxInterruptMs -> "OK"
        else -> "BAD"
    }

    /** Fills interruption / stall / mechanism / grade of one event. */
    fun enrich(e: UxEvent, probes: List<UxProbe>, samples: List<UxSample>, cfg: UxConfig, evidence: List<String> = e.evidence): UxEvent {
        if (!e.isSteer && e.type != UxEventType.RECONNECT && e.type != UxEventType.DISCONNECT) return e
        if (e.timeUnknown) return e.copy(grade = "INFO", mechanism = "Unknown – Android hid the BSSID during the move", evidence = evidence)
        val (gap, lost, peak) = interruption(e.t, probes, cfg.probeIntervalMs)
        val stall = if (e.duringCall) mediaStall(e.t, samples) else null
        val mech = SteeringLog.mechanism(evidence, e.viaDisconnect, e.isSteer)
        val x = e.copy(interruptMs = gap, lostProbes = lost, rttPeakMs = peak, mediaStallMs = stall, mechanism = mech, evidence = evidence)
        return x.copy(grade = grade(x, cfg))
    }

    fun summarize(run: UxRun): UxSummary {
        val cfg = run.config; val case = run.case
        val ev = run.events
        val steers = ev.filter { it.isSteer }
        val expected = steers.filter { if (case.steering == Steering.BAND) it.type == UxEventType.BAND_STEER else it.type == UxEventType.AP_STEER }
        val gaps = steers.mapNotNull { it.interruptMs }
        val reasons = ArrayList<String>(); val obs = ArrayList<String>()
        val callMs = run.samples.zipWithNext().filter { it.first.call }.sumOf { it.second.t - it.first.t }
        // Wi-Fi drops that were not a steer: reconnects to the same AP, and losses that never came back
        val drops = ev.filter { it.type == UxEventType.RECONNECT } + ev.filter { d ->
            d.type == UxEventType.DISCONNECT && steers.none { it.t == d.t } && ev.none { it.type == UxEventType.RECONNECT && it.t > d.t }
        }

        // possible call drop: the call ended ≤ 15 s after a BAD steer / drop while the test went on ≥ 5 s
        val callEnds = ev.filter { it.type == UxEventType.CALL_END && run.endedAt - it.t > 5000 }
        val callDrops = callEnds.count { end -> ev.any { (it.isSteer || it.type == UxEventType.DISCONNECT) && it.grade == "BAD" && end.t - it.t in 0..15_000 } }

        val tooFew = expected.size < cfg.minExpectedSteers
        if (tooFew) {
            reasons += "No ${case.steering.label.lowercase()} happened" + (if (steers.isNotEmpty()) " (saw ${steers.groupBy { it.type.label }.map { "${it.value.size} ${it.key.lowercase()}" }.joinToString(", ")})" else "") +
                " – the ONT/mesh did not steer the phone. Move until the signal is weak (≤ -70 dBm) or check the steering settings"
        }
        expected.filter { it.grade == "BAD" }.forEach {
            reasons += "${it.type.label} at ${Ux.time(it.t)} ${it.fromLabel} → ${it.toLabel}: " +
                (if (it.interruptMs == null) "data path did not recover" else "${it.interruptMs} ms interruption > ${cfg.maxInterruptMs} ms") +
                if (it.duringCall) " during the call" else ""
        }
        drops.filter { it.duringCall }.forEach { reasons += "${it.type.label} during the call at ${Ux.time(it.t)} (${it.fromLabel})" }
        if (callDrops > 0) reasons += "$callDrops call(s) ended within 15 s of a bad steer / Wi-Fi drop – likely call drop (confirm with the tester)"

        val pp = steers.count { it.pingPong }
        if (pp >= 2) obs += "Ping-pong steering: $pp steer(s) returned to the previous AP/band within ${cfg.pingPongWindowSec} s"
        steers.filter { it.toRssi < it.fromRssi - 5 && it.fromRssi > -70 }.forEach {
            obs += "Steered from a good link to a weaker one at ${Ux.time(it.t)}: ${it.fromLabel} ${it.fromRssi} dBm → ${it.toLabel} ${it.toRssi} dBm"
        }
        steers.filter { it.viaDisconnect }.takeIf { it.isNotEmpty() }?.let { obs += "${it.size} steer(s) were hard handovers (Wi-Fi disconnected first) – usually deauth-based steering, not 802.11v/r" }
        sticky(run.samples)?.let { obs += it }
        if (run.pcapName.isNotBlank()) obs += "PCAPdroid was recording. It works as a VPN and makes ping times higher, so repeat the test without it before you judge the gaps"
        val hiddenMs = timeWhere(run.samples) { it.hidden }
        Visibility.hiddenNote(hiddenMs)?.let { obs += it }
        Visibility.screenOffNote(timeWhere(run.samples) { !it.screenOn })?.let { obs += it }
        if (callMs == 0L) obs += "No VoIP call was detected (audio mode never in-communication) – start the ${run.config.callApp} call before steering"
        val nonExp = steers.size - expected.size
        if (nonExp > 0) obs += "$nonExp other steer(s): " + steers.filter { it !in expected }.groupBy { it.type.label }.map { "${it.value.size} ${it.key.lowercase()}" }.joinToString(", ")

        val probes = run.probes
        val lossPct = if (probes.isEmpty()) 0.0 else probes.count { it.rttMs == null } * 100.0 / probes.size
        val rtts = probes.mapNotNull { it.rttMs?.toDouble() }
        val share = timeShare(run.samples, ApNamer(run.apNames))
        if (share.size > 1) obs += "Time on each AP/band: " + share.joinToString(", ") { "${it.first} ${pct(it.second, share.sumOf { s -> s.second })}" }

        val verdict = when {
            // "no steering seen" proves nothing when the app could not see the BSSID for part of the run
            tooFew && reasons.size == 1 && hiddenMs >= Visibility.MIN_MS -> "INCONCLUSIVE"
            reasons.isNotEmpty() -> "FAIL"
            callMs == 0L -> "INCONCLUSIVE"
            else -> "PASS"
        }
        return UxSummary(
            verdict = verdict, reasons = reasons, observations = obs,
            bandSteers = steers.count { it.type == UxEventType.BAND_STEER }, apSteers = steers.count { it.type == UxEventType.AP_STEER },
            otherRoams = steers.count { it.type == UxEventType.BSSID_CHANGE }, drops = drops.size, pingPongs = pp, expectedSteers = expected.size,
            avgInterruptMs = if (gaps.isEmpty()) null else gaps.average().roundToInt().toLong(), maxInterruptMs = gaps.maxOrNull(),
            probeLossPct = (lossPct * 10).roundToInt() / 10.0, avgRttMs = if (rtts.isEmpty()) null else (rtts.average() * 10).roundToInt() / 10.0,
            callSeconds = callMs / 1000, possibleCallDrops = callDrops,
            avgRssi = run.samples.filter { it.connected }.map { it.rssi }.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
            timeShare = share,
        )
    }

    /**
     * Re-analyses a finished run with a Wi-Fi log captured outside the app (e.g. `logcat -f` started over adb when the
     * READ_LOGS grant is blocked by the phone maker). Keeps only Wi-Fi / steering lines inside the run window
     * (±60 s), attaches the evidence to every event and recomputes the verdict. Returns the new run + kept lines.
     */
    fun withLog(run: UxRun, lines: Sequence<String>): Pair<UxRun, List<String>> {
        val from = run.startedAt - 60_000; val to = run.endedAt + 60_000
        val kept = ArrayList<Pair<Long, String>>()
        for (l in lines) {
            if (!LowerLayerLog.KEEP.containsMatchIn(l) && !SteeringLog.KEEP.containsMatchIn(l)) continue
            val t = LowerLayerLog.timestamp(l, run.endedAt + 3_600_000) ?: continue
            if (t in from..to) kept += t to l
        }
        val probes = run.probes; val samples = run.samples
        val ev = run.events.map { e ->
            if (e.isSteer || e.type == UxEventType.RECONNECT || e.type == UxEventType.DISCONNECT)
                enrich(e, probes, samples, run.config, SteeringLog.relevant(LowerLayerLog.window(kept, e.t - 6000, e.t + 3000)))
            else e
        }
        val r = run.copy(events = ev, logLines = kept.size, notes = run.notes.filterNot { it.startsWith("Device Wi-Fi log not captured") } +
            "Wi-Fi log imported after the test (${kept.size} Wi-Fi/steering lines)")
        return r.copy(summary = summarize(r)) to kept.map { it.second }
    }

    private fun pct(a: Long, b: Long) = if (b <= 0) "-" else "${(a * 100.0 / b).roundToInt()}%"

    fun timeShare(samples: List<UxSample>, namer: ApNamer): List<Pair<String, Long>> {
        val m = LinkedHashMap<String, Long>()
        samples.zipWithNext().forEach { (a, b) -> if (a.connected && a.bssid.isNotBlank()) { val k = "${namer.name(a.bssid)} ${Ux.shortBand(Ux.bandOf(a.freq))}"; m[k] = (m[k] ?: 0) + (b.t - a.t) } }
        return m.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    private fun timeWhere(samples: List<UxSample>, cond: (UxSample) -> Boolean): Long =
        samples.zipWithNext().sumOf { (a, b) -> if (cond(a)) b.t - a.t else 0L }

    /** Longest stretch at ≤ -75 dBm on one BSSID (sticky client: the AP did not steer it away). */
    fun sticky(samples: List<UxSample>): String? {
        var best = 0L; var bssid = ""; var start = 0L; var curB = ""
        for (s in samples) {
            if (s.connected && s.bssid.isNotBlank() && s.rssi <= -75 && s.rssi != 0) {
                if (s.bssid != curB) { curB = s.bssid; start = s.t }
                if (s.t - start > best) { best = s.t - start; bssid = s.bssid }
            } else { curB = ""; start = 0 }
        }
        return if (best >= 10_000) "Sticky client: ${best / 1000} s at ≤ -75 dBm on $bssid without being steered" else null
    }
}

// =================================================================================== log evidence
object SteeringLog {
    val BTM = Regex("BSS[ _-]?TM|BTM|WNM.*(Transition|BSS)|bss[ _]transition", RegexOption.IGNORE_CASE)
    val FT = Regex("\\bFT[: _]|Fast BSS Transition|FT_AUTH|11r", RegexOption.IGNORE_CASE)
    val RRM = Regex("NEIGHBOR[ _-]?REP|Neighbor Report|RRM|11k", RegexOption.IGNORE_CASE)
    val DISC = Regex("CTRL-EVENT-DISCONNECTED.*?bssid=([0-9a-fA-F:]{17}).*?reason=(\\d+)(.*locally_generated=1)?")
    val CONNECTED = Regex("CTRL-EVENT-CONNECTED.*?([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})")
    val ASSOC_TRY = Regex("Trying to associate with|SME: Trying to authenticate with|Associated with|CTRL-EVENT-ASSOC-REJECT", RegexOption.IGNORE_CASE)
    val ROAM = Regex("[Rr]oam(ing)?\\b|ROAM|reassoc", RegexOption.IGNORE_CASE)
    /** Extra keywords to keep from logcat during Test 5 (added to LowerLayerLog.KEEP). */
    val KEEP = Regex("WNM|BSS[ _-]?TM|BTM|[Rr]oam|ROAM|NEIGHBOR|RRM|Fast BSS|FT_AUTH|reassoc|CTRL-EVENT-(SCAN-RESULTS|STARTED-CHANNEL-SWITCH|BEACON-LOSS|SIGNAL-CHANGE)", RegexOption.IGNORE_CASE)

    fun relevant(lines: List<String>): List<String> =
        lines.filter { BTM.containsMatchIn(it) || FT.containsMatchIn(it) || RRM.containsMatchIn(it) || DISC.containsMatchIn(it) || CONNECTED.containsMatchIn(it) || ASSOC_TRY.containsMatchIn(it) || ROAM.containsMatchIn(it) }
            .map { it.trim() }.distinct().takeLast(12)

    fun mechanism(lines: List<String>, viaDisconnect: Boolean, steer: Boolean): String {
        val disc = lines.firstNotNullOfOrNull { DISC.find(it) }
        return when {
            lines.any { BTM.containsMatchIn(it) } -> "802.11v BTM – the AP/mesh requested the move" + if (lines.any { FT.containsMatchIn(it) }) " + 802.11r FT" else ""
            lines.any { FT.containsMatchIn(it) } -> "802.11r fast BSS transition"
            disc != null && disc.groupValues[3].isEmpty() -> {
                val r = disc.groupValues[2].toIntOrNull() ?: 0
                "Kicked by the AP – deauth/disassoc reason $r (${LowerLayerLog.REASON[r] ?: "reason $r"}), then reconnected"
            }
            disc != null -> "Phone left the AP itself (locally generated disconnect, reason ${disc.groupValues[2]})"
            lines.any { RRM.containsMatchIn(it) } -> "Client roam using the 802.11k neighbor report"
            lines.any { ROAM.containsMatchIn(it) } -> "Client-initiated roam (phone's own roaming decision)"
            !steer -> if (viaDisconnect) "Disconnect / reconnect (no log detail)" else ""
            viaDisconnect -> "Hard handover: Wi-Fi disconnected, then joined the new AP (no log detail)"
            lines.isEmpty() -> "Seamless roam (no log detail – grant READ_LOGS and enable Wi-Fi verbose logging for 11k/v/r detail)"
            else -> "Seamless roam (no 11k/v/r markers in the log)"
        }
    }
}

// =================================================================================== CSV
object UxExport {
    private fun q(s: Any?): String { val t = s?.toString() ?: ""; return if (t.any { it == ',' || it == '"' || it == '\n' }) "\"" + t.replace("\"", "\"\"") + "\"" else t }
    private fun line(v: List<Any?>) = v.joinToString(",") { q(it) } + "\r\n"

    val EVENT_HEADERS = listOf("Run ID", "Device", "Case", "Time", "Event", "From", "To", "From BSSID", "To BSSID", "From RSSI", "To RSSI",
        "Handover (ms)", "Interruption (ms)", "Lost probes", "RTT peak (ms)", "Media stall (ms)", "During call", "Hard handover", "Ping-pong", "Grade", "Mechanism", "Note", "Log evidence")

    fun eventsCsv(r: UxRun): String = buildString {
        append('﻿')
        append(line(listOf("Test", "Test5_User_Exp – ${r.case.id}: ${r.case.title}")))
        append(line(listOf("Verdict", r.summary.verdict, r.summary.reasons.joinToString(" | "))))
        append(line(listOf("Device", "${r.deviceName} · ${r.deviceModel} · Android ${r.android}", "App", "${r.config.callApp} (${r.config.callPackage})")))
        append(line(listOf("SSID", r.ssid, "Started", Ux.date(r.startedAt), "Ended", Ux.date(r.endedAt))))
        append("\r\n")
        append(line(EVENT_HEADERS))
        r.events.forEach { e ->
            append(line(listOf(r.runId, r.deviceName, r.case.id, Ux.time(e.t), e.type.label, e.fromLabel, e.toLabel, e.fromBssid, e.toBssid,
                e.fromRssi.takeIf { it != 0 }, e.toRssi.takeIf { it != 0 }, e.handoverMs, e.interruptMs, e.lostProbes, e.rttPeakMs, e.mediaStallMs,
                if (e.duringCall) "Yes" else "No", if (e.viaDisconnect) "Yes" else "No", if (e.pingPong) "Yes" else "No", e.grade, e.mechanism, e.note, e.evidence.joinToString(" || "))))
        }
    }

    fun samplesCsv(r: UxRun): String = buildString {
        val namer = ApNamer(r.apNames)
        append('﻿')
        append(line(listOf("Time", "Connected", "AP", "BSSID", "Band", "Channel", "RSSI (dBm)", "Tx link (Mbps)", "Rx link (Mbps)", "Rx (kbps)", "Tx (kbps)",
            "Probes", "Lost", "Avg RTT (ms)", "Max RTT (ms)", "Call active", "Foreground app", "AP hidden by Android", "Screen on")))
        var pi = 0; var prevT = 0L
        r.samples.forEach { s ->
            val ps = ArrayList<UxProbe>()
            while (pi < r.probes.size && r.probes[pi].t <= s.t) { if (r.probes[pi].t > prevT) ps += r.probes[pi]; pi++ }
            prevT = s.t
            val ok = ps.mapNotNull { it.rttMs }
            append(line(listOf(Ux.time(s.t), if (s.connected) "Yes" else "No", namer.name(s.bssid), s.bssid, Ux.bandOf(s.freq), s.channel.takeIf { it > 0 },
                s.rssi.takeIf { s.connected }, s.txMbps.takeIf { s.connected }, s.rxMbps.takeIf { s.connected }, s.rxKbps, s.txKbps,
                ps.size, ps.size - ok.size, ok.takeIf { it.isNotEmpty() }?.average()?.let { (it * 10).roundToInt() / 10.0 }, ok.maxOrNull(),
                if (s.call) "Yes" else "No", s.fg, if (s.hidden) "Yes" else "No", if (s.screenOn) "Yes" else "No")))
        }
    }
}
