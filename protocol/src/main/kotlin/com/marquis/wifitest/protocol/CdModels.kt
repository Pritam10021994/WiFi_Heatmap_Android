package com.marquis.wifitest.protocol

import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

/**
 * Test Case 3 – Wi-Fi connect / disconnect with data ping.
 * Shared by the slave (main app) and the Master app.
 */
@Serializable
data class CdConfig(
    /** Step 2: how long Wi-Fi stays OFF in each iteration. */
    val offSeconds: Int = 10,
    /** Number of iterations; 0 = run until stopped. */
    val iterations: Int = 10,
    /** Pause after an iteration before the next Wi-Fi OFF. */
    val gapSeconds: Int = 5,
    /** Step 3: max wait for auto-reconnect to the previous SSID after Wi-Fi ON. */
    val connectTimeoutSec: Int = 60,
    /** Step 4: max wait for IPv4 / IPv6 after association. */
    val ipTimeoutSec: Int = 30,
    /** Step 5: echo requests per family. */
    val pingCount: Int = 5,
    val pingTimeoutMs: Int = 2000,
    val pingIntervalMs: Int = 500,
    val ipv4Target: String = "8.8.8.8",
    val ipv6Target: String = "2001:4860:4860::8888",
    /** When false a missing IPv6 is only a warning. */
    val requireIpv6: Boolean = true,
    /** Master only: delay before the first iteration (lets the master stagger devices). */
    val startDelaySec: Int = 0,
    /** Wait after IPv4 + IPv6 are assigned before the first ping. */
    val prePingDelaySec: Int = 5,
    /** Gap between the IPv4 ping and the IPv6 ping. */
    val pingGapSec: Int = 5,

    // ---------------- Ping settings (Step 5)
    /** AUTO = IPv4 then IPv6 (both, Test Case 3 default) · IPV4 = IPv4 only · IPV6 = IPv6 only. */
    val pingIpVersion: String = "AUTO",
    /** ICMP · TCP (connect) · HTTP · HTTPS. */
    val pingType: String = "ICMP",
    /** Overall limit for one ping session (per IP family), seconds; 0 = ∞. */
    val pingGeneralTimeoutSec: Int = 0,
    /** ICMP only: payload bytes; 0 = auto (56 → 64-byte ICMP message). */
    val pingPacketSize: Int = 0,
    /** ICMP only: IPv4 TTL / IPv6 hop limit; 0 = auto (system default). */
    val pingTtl: Int = 0,
    /** ICMP only: Don't-Fragment – DONT (never set DF) · DO (always set, no fragmentation) · WANT (path-MTU discovery). */
    val pingDf: String = "DONT",
    /** TCP / HTTP / HTTPS port; 0 = auto (TCP 80, HTTP 80, HTTPS 443). */
    val pingPort: Int = 0,
    /** TCP only: a refused connection (RST) still proves the host is reachable. */
    val pingRefusedAsReached: Boolean = true,
    /** Resolve host names over the Wi-Fi DNS; OFF = targets must be IP addresses (DNS never involved). */
    val pingResolveNames: Boolean = true,
    /** A ping series passes only when its loss is at most this (and at least one reply came). */
    val maxPingLossPct: Int = 20,
    /** Stop after this many failed iterations in a row, so the ONT stays in the failed state for debugging; 0 = never. */
    val stopAfterFails: Int = 0,
) {
    val pingV4: Boolean get() = pingIpVersion != "IPV6"
    val pingV6: Boolean get() = pingIpVersion != "IPV4"
    val isIcmp: Boolean get() = pingType == "ICMP"
    val effectivePort: Int get() = if (pingPort > 0) pingPort else if (pingType == "HTTPS") 443 else 80

    fun pingDescribe(): String = buildString {
        append(pingType)
        if (!isIcmp) append(" :$effectivePort")
        append(" · ${when (pingIpVersion) { "IPV4" -> "IPv4 only"; "IPV6" -> "IPv6 only"; else -> "IPv4+IPv6" }}")
        append(" · ×$pingCount every ${pingIntervalMs} ms · timeout ${pingTimeoutMs} ms")
        append(" · session ${if (pingGeneralTimeoutSec == 0) "∞" else "${pingGeneralTimeoutSec}s"}")
        if (isIcmp) {
            append(" · size ${if (pingPacketSize == 0) "auto" else "$pingPacketSize B"} · TTL ${if (pingTtl == 0) "auto" else pingTtl} · DF $pingDf")
        }
        if (pingType == "TCP" && pingRefusedAsReached) append(" · RST=reached")
        if (!pingResolveNames) append(" · no DNS")
    }

    fun sanitized(): CdConfig = copy(
        offSeconds = offSeconds.coerceIn(1, 3600),
        iterations = iterations.coerceIn(0, 100_000),
        gapSeconds = gapSeconds.coerceIn(0, 3600),
        connectTimeoutSec = connectTimeoutSec.coerceIn(5, 600),
        ipTimeoutSec = ipTimeoutSec.coerceIn(3, 600),
        pingCount = pingCount.coerceIn(1, 100),
        pingTimeoutMs = pingTimeoutMs.coerceIn(200, 10_000),
        pingIntervalMs = pingIntervalMs.coerceIn(100, 5_000),
        ipv4Target = ipv4Target.trim().ifBlank { "8.8.8.8" },
        ipv6Target = ipv6Target.trim().ifBlank { "2001:4860:4860::8888" },
        startDelaySec = startDelaySec.coerceIn(0, 86_400),
        prePingDelaySec = prePingDelaySec.coerceIn(0, 120),
        pingGapSec = pingGapSec.coerceIn(0, 120),
        pingIpVersion = pingIpVersion.takeIf { it in listOf("AUTO", "IPV4", "IPV6") } ?: "AUTO",
        pingType = pingType.takeIf { it in listOf("ICMP", "TCP", "HTTP", "HTTPS") } ?: "ICMP",
        pingGeneralTimeoutSec = pingGeneralTimeoutSec.coerceIn(0, 3600),
        pingPacketSize = pingPacketSize.coerceIn(0, 65_000),
        pingTtl = pingTtl.coerceIn(0, 255),
        pingDf = pingDf.takeIf { it in listOf("DONT", "DO", "WANT") } ?: "DONT",
        pingPort = pingPort.coerceIn(0, 65_535),
        maxPingLossPct = maxPingLossPct.coerceIn(0, 99),
        stopAfterFails = stopAfterFails.coerceIn(0, 1000),
    )

    fun describe(): String =
        "OFF ${offSeconds}s · ${if (iterations == 0) "∞" else iterations.toString()} iter · gap ${gapSeconds}s · " +
            "connect ≤${connectTimeoutSec}s · IP ≤${ipTimeoutSec}s · wait ${prePingDelaySec}s · " +
            "ping ${listOfNotNull(ipv4Target.takeIf { pingV4 }, ipv6Target.takeIf { pingV6 }).joinToString(" → gap ${pingGapSec}s → ")} · " +
            pingDescribe() + " · loss ≤$maxPingLossPct%" +
            (if (stopAfterFails > 0) " · stop after $stopAfterFails fails in a row" else "") +
            (if (requireIpv6) "" else " · IPv6 optional")
}

/** ONT (device under test) details entered by the tester / Master. */
@Serializable
data class OntInfo(
    val model: String = "",
    val firmware: String = "",
    val serial: String = "",
    val notes: String = "",
)

/** Snapshot of the Wi-Fi link (Step 1 + after every reconnect). */
@Serializable
data class WifiBrief(
    val wifiEnabled: Boolean = false,
    val connected: Boolean = false,
    val ssid: String = "",
    val bssid: String = "",
    val band: String = "",
    val frequencyMhz: Int = 0,
    val channel: Int = 0,
    val rssi: Int = 0,
    val linkMbps: Int = 0,
    val txMbps: Int = 0,
    val rxMbps: Int = 0,
    val standard: String = "",
    val clientMac: String = "",
    val ipv4: String = "",
    val ipv6: List<String> = emptyList(),
    val gateway: String = "",
    val dns: List<String> = emptyList(),
    val validated: Boolean = false,
    /** Connected, but Android hides SSID / BSSID from the app right now (no location access). */
    val hidden: Boolean = false,
)

@Serializable
data class PingStats(
    val target: String = "",
    val sent: Int = 0,
    val received: Int = 0,
    val lossPct: Double = 100.0,
    val minMs: Double? = null,
    val avgMs: Double? = null,
    val maxMs: Double? = null,
    /** Time from the first echo request to the first echo reply. */
    val firstReplyMs: Long? = null,
    /** Wall-clock time of the whole ping step. */
    val totalMs: Long = 0,
    val method: String = "",
    val error: String = "",
    val reason: String = "",
    val rtts: List<Double> = emptyList(),
) {
    val ok: Boolean get() = received > 0
    fun within(maxLossPct: Int): Boolean = received > 0 && lossPct <= maxLossPct

    companion object {
        fun from(target: String, method: String, rtts: List<Double?>, firstReplyMs: Long?, totalMs: Long, error: String = ""): PingStats {
            val got = rtts.filterNotNull()
            return PingStats(
                target = target,
                sent = rtts.size,
                received = got.size,
                lossPct = if (rtts.isEmpty()) 100.0 else round1((rtts.size - got.size) * 100.0 / rtts.size),
                minMs = got.minOrNull()?.let { round1(it) },
                avgMs = if (got.isEmpty()) null else round1(got.average()),
                maxMs = got.maxOrNull()?.let { round1(it) },
                firstReplyMs = firstReplyMs,
                totalMs = totalMs,
                method = method,
                error = error,
                rtts = got.map { round1(it) },
            )
        }
    }
}

@Serializable
enum class CdStage(val label: String) {
    NONE("—"),
    WIFI_OFF("Wi-Fi OFF"),
    WIFI_ON("Wi-Fi ON"),
    CONNECT("Auto-connect"),
    IPV4("IPv4"),
    IPV6("IPv6"),
    PING4("Ping IPv4"),
    PING6("Ping IPv6"),
    ABORTED("Aborted"),
}

@Serializable
data class TimelineEvent(val tMs: Long, val event: String)

@Serializable
data class CdIteration(
    val index: Int,
    val startedAt: Long,
    val passed: Boolean = false,
    val failStage: CdStage = CdStage.NONE,
    val reason: String = "",
    val warnings: List<String> = emptyList(),
    /** OFF command → radio reported DISABLED. */
    val offConfirmMs: Long? = null,
    val offHeldMs: Long = 0,
    /** ON command → radio reported ENABLED. */
    val radioOnMs: Long? = null,
    /** Step 3: ON command → associated (supplicant COMPLETED) with the previous SSID = client auto-connect time. */
    val connectMs: Long? = null,
    /** Step 4: ON command → IPv4 assigned; and measured from association. */
    val ipv4Ms: Long? = null,
    val ipv4AfterAssocMs: Long? = null,
    val ipv6Ms: Long? = null,
    val ipv6AfterAssocMs: Long? = null,
    /** ON command → Android marked the network VALIDATED (internet reachable). */
    val validatedMs: Long? = null,
    val link: WifiBrief = WifiBrief(),
    val dhcpServer: String = "",
    val leaseSec: Int = 0,
    val ping4: PingStats? = null,
    val ping6: PingStats? = null,
    val timeline: List<TimelineEvent> = emptyList(),
    val endedAt: Long = 0,
    /** Epoch ms of the Wi-Fi ON command (start of the reconnect window). */
    val wifiOnAt: Long = 0,
    /** Exact cause decoded from Android lower-layer logs (wpa_supplicant / Wi-Fi framework / DHCP / IpClient). */
    val logCause: String = "",
    /** The raw log lines that support [logCause]. */
    val logLines: List<String> = emptyList(),
    /** Classified root cause (RootCauseAnalyzer) – null for passed iterations. */
    val rootCause: RootCause? = null,
    /** BSSID the phone associated with after Wi-Fi ON. */
    val assocBssid: String = "",
    /** BSSIDs seen during the iteration in order, e.g. "B4:..:ED@3.3s". */
    val bssidTrail: List<String> = emptyList(),
    /** ms from Wi-Fi ON when the Network that got the addresses was torn down (null = never). */
    val netLostMs: Long? = null,
    /** Default routes present on the Wi-Fi network when the pings started (null = unknown/older app). */
    val v4DefaultRoute: Boolean? = null,
    val v6DefaultRoute: Boolean? = null,
)

@Serializable
data class CdRun(
    val runId: String,
    val deviceId: String,
    val deviceName: String,
    val deviceModel: String = "",
    val android: String = "",
    val firmware: String = "",
    val tester: String = "",
    /** "Standalone" or "Master: <name>". */
    val source: String = "Standalone",
    val config: CdConfig = CdConfig(),
    val baseline: WifiBrief = WifiBrief(),
    val iterations: List<CdIteration> = emptyList(),
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val stoppedReason: String = "",
    val synced: Boolean = false,
    val ont: OntInfo = OntInfo(),
    /** "ON" when Android lower-layer logs were captured for this run, else why not. */
    val logCapture: String = "",
)

@Serializable
data class CdSummary(
    val done: Int = 0,
    val passed: Int = 0,
    val failed: Int = 0,
    val successPct: Double = 0.0,
    val avgConnectMs: Long? = null,
    val minConnectMs: Long? = null,
    val maxConnectMs: Long? = null,
    val avgIpv4Ms: Long? = null,
    val avgIpv6Ms: Long? = null,
    val avgPing4Ms: Double? = null,
    val avgPing6Ms: Double? = null,
    val ping4LossPct: Double? = null,
    val ping6LossPct: Double? = null,
    val topReason: String = "",
    val failByStage: Map<String, Int> = emptyMap(),
)

fun List<CdIteration>.summary(): CdSummary {
    if (isEmpty()) return CdSummary()
    val pass = count { it.passed }
    val conn = mapNotNull { it.connectMs }
    val v4 = mapNotNull { it.ipv4Ms }
    val v6 = mapNotNull { it.ipv6Ms }
    val p4 = mapNotNull { it.ping4 }
    val p6 = mapNotNull { it.ping6 }
    fun lossOf(l: List<PingStats>): Double? {
        val sent = l.sumOf { it.sent }
        return if (sent == 0) null else round1((sent - l.sumOf { it.received }) * 100.0 / sent)
    }
    val reasons = filter { !it.passed && it.reason.isNotBlank() }.groupingBy { it.reason }.eachCount()
    return CdSummary(
        done = size,
        passed = pass,
        failed = size - pass,
        successPct = round1(pass * 100.0 / size),
        avgConnectMs = conn.takeIf { it.isNotEmpty() }?.average()?.roundToLong(),
        minConnectMs = conn.minOrNull(),
        maxConnectMs = conn.maxOrNull(),
        avgIpv4Ms = v4.takeIf { it.isNotEmpty() }?.average()?.roundToLong(),
        avgIpv6Ms = v6.takeIf { it.isNotEmpty() }?.average()?.roundToLong(),
        avgPing4Ms = p4.mapNotNull { it.avgMs }.takeIf { it.isNotEmpty() }?.average()?.let { round1(it) },
        avgPing6Ms = p6.mapNotNull { it.avgMs }.takeIf { it.isNotEmpty() }?.average()?.let { round1(it) },
        ping4LossPct = lossOf(p4),
        ping6LossPct = lossOf(p6),
        topReason = reasons.maxByOrNull { it.value }?.let { "${it.key} (×${it.value})" } ?: "",
        failByStage = filter { !it.passed }.groupingBy { it.failStage.label }.eachCount(),
    )
}

fun CdRun.summary(): CdSummary = iterations.summary()

/** Pass / fail of one event type across iterations; notReached = iteration failed before this step. */
@Serializable
data class EventRatio(val pass: Int = 0, val fail: Int = 0, val notReached: Int = 0) {
    val attempted: Int get() = pass + fail
    val passPct: Double? get() = if (attempted == 0) null else round1(pass * 100.0 / attempted)
    fun text(): String = "$pass / $fail" + (passPct?.let { " ($it% pass)" } ?: "") + if (notReached > 0) " · $notReached not reached" else ""
}

@Serializable
data class CdEvents(
    val iterations: Int = 0,
    val connect: EventRatio = EventRatio(),
    val ipv4: EventRatio = EventRatio(),
    val ping4: EventRatio = EventRatio(),
    val ipv6: EventRatio = EventRatio(),
    val ping6: EventRatio = EventRatio(),
    val overall: EventRatio = EventRatio(),
)

/**
 * Event ratios for the report. A ping event PASSES when its loss is within [maxLossPct]; an address event passes when the address was assigned in time.
 */
fun List<CdIteration>.events(maxLossPct: Int): CdEvents {
    fun ratio(f: (CdIteration) -> Boolean?): EventRatio {
        var p = 0; var x = 0; var n = 0
        forEach { when (f(it)) { true -> p++; false -> x++; null -> n++ } }
        return EventRatio(p, x, n)
    }
    return CdEvents(
        iterations = size,
        connect = ratio { if (it.failStage == CdStage.WIFI_OFF) null else it.connectMs != null },
        ipv4 = ratio { if (it.connectMs == null) null else it.ipv4Ms != null },
        ping4 = ratio { it.ping4?.within(maxLossPct) },
        ipv6 = ratio { if (it.connectMs == null) null else it.ipv6Ms != null },
        ping6 = ratio { it.ping6?.within(maxLossPct) },
        overall = ratio { it.passed },
    )
}

internal fun round1(v: Double): Double = kotlin.math.round(v * 10) / 10.0
