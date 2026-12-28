package com.marquis.wifiheatmap.cd

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.marquis.wifiheatmap.radio.WifiMath
import com.marquis.wifitest.protocol.LinkState
import com.marquis.wifitest.protocol.WifiBrief
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * Everything Test Case 3 needs from the Wi-Fi stack: toggling the radio, supplicant / NetworkInfo states,
 * the Wi-Fi [Network] (for binding pings), its LinkProperties (IPv4/IPv6/routes/DNS) and diagnostics.
 *
 * NOTE: WifiManager.setWifiEnabled() only works for apps targeting API ≤ 28 on Android 10+ – that is why
 * this app's targetSdk is 28. Rooted phones fall back to `svc wifi`.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class WifiLink(context: Context) {
    private val app = context.applicationContext
    private val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    private val pm = app.getSystemService(PowerManager::class.java)

    @Volatile var network: Network? = null
        private set
    @Volatile private var linkProps: LinkProperties? = null
    @Volatile private var caps: NetworkCapabilities? = null
    /** Supplicant authentication errors reported by the (legacy) broadcast, where the OEM still sends it. */
    @Volatile var authErrors = 0
        private set
    /** Raw NetworkInfo detailed states pushed by NETWORK_STATE_CHANGED (more granular than polling). */
    val detailedEvents = java.util.concurrent.ConcurrentLinkedQueue<Pair<Long, String>>()

    private var started = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { network = n; refresh(n) }
        override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) { network = n; linkProps = lp }
        override fun onCapabilitiesChanged(n: Network, nc: NetworkCapabilities) { network = n; caps = nc }
        override fun onLost(n: Network) {
            if (network == n) { network = null; linkProps = null; caps = null }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                WifiManager.SUPPLICANT_STATE_CHANGED_ACTION -> {
                    if (i.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, 0) == WifiManager.ERROR_AUTHENTICATING) authErrors++
                }
                WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                    val ni = i.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)
                    ni?.detailedState?.name?.let { detailedEvents += System.currentTimeMillis() to it }
                    while (detailedEvents.size > 200) detailedEvents.poll()
                }
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        runCatching {
            cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, IntentFilter().apply {
                addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION)
                addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            }, ContextCompat.RECEIVER_EXPORTED)
        }
        // pick up an already-connected network
        cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }?.let {
            network = it; refresh(it)
        }
    }

    private fun refresh(n: Network) {
        linkProps = cm.getLinkProperties(n)
        caps = cm.getNetworkCapabilities(n)
    }

    fun resetAuthErrors() { authErrors = 0 }

    // ------------------------------------------------------------------ radio

    fun wifiState(): Int = wm.wifiState
    fun isEnabled(): Boolean = wm.isWifiEnabled

    fun wifiStateName(s: Int = wm.wifiState): String = when (s) {
        WifiManager.WIFI_STATE_DISABLING -> "DISABLING"
        WifiManager.WIFI_STATE_DISABLED -> "DISABLED"
        WifiManager.WIFI_STATE_ENABLING -> "ENABLING"
        WifiManager.WIFI_STATE_ENABLED -> "ENABLED"
        else -> "UNKNOWN"
    }

    private val prefs = app.getSharedPreferences("wifi_link", Context.MODE_PRIVATE)

    /** True when this app switched Wi-Fi OFF and has not switched it back ON yet (crash safety net). */
    val forcedOff: Boolean get() = prefs.getBoolean("forcedOff", false)

    /** Returns true when Android (or root) accepted the request. */
    fun setEnabled(on: Boolean): Boolean {
        val ok = runCatching { wm.setWifiEnabled(on) }.getOrDefault(false) ||
            Root.exec("svc wifi ${if (on) "enable" else "disable"}")
        if (ok) prefs.edit().putBoolean("forcedOff", !on).apply()
        return ok
    }

    fun airplaneMode(): Boolean = Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1

    // ------------------------------------------------------------------ association

    fun info(): WifiInfo? = runCatching { wm.connectionInfo }.getOrNull()

    /**
     * The one place that decides "is Wi-Fi connected". Never use networkId / SSID / BSSID for that: Android hides them
     * while the app has no location access (minimized, screen off, phone call), see [LinkState].
     */
    fun linkState(i: WifiInfo? = info()): LinkState =
        LinkState.of(isEnabled(), i?.supplicantState?.name, i?.bssid, i?.frequency ?: 0, network != null)

    fun isDefaultNetwork(): Boolean = network != null && cm.activeNetwork == network

    @Volatile private var wifiIf = "wlan0"
    /** (received, sent) bytes over Wi-Fi only; before Android 12 everything except mobile data. */
    fun wifiBytes(): Pair<Long, Long> {
        linkProps?.interfaceName?.let { wifiIf = it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val rx = TrafficStats.getRxBytes(wifiIf); val tx = TrafficStats.getTxBytes(wifiIf)
            if (rx >= 0 && tx >= 0) return rx to tx
        }
        return (TrafficStats.getTotalRxBytes() - TrafficStats.getMobileRxBytes()) to (TrafficStats.getTotalTxBytes() - TrafficStats.getMobileTxBytes())
    }

    /** When (wall clock) Android last received a beacon of each AP. */
    fun heard(): List<Pair<String, Long>> = runCatching {
        val boot = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        wm.scanResults.map { it.BSSID.orEmpty() to boot + it.timestamp / 1000 }
    }.getOrDefault(emptyList())

    fun screenOn(): Boolean = pm.isInteractive

    fun supplicantState(): String = info()?.supplicantState?.name ?: "UNKNOWN"

    fun detailedState(): String = runCatching { cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI)?.detailedState?.name }.getOrNull() ?: ""

    fun currentSsid(): String = cleanSsid(info()?.ssid)

    fun cleanSsid(s: String?): String {
        val t = s?.removePrefix("\"")?.removeSuffix("\"") ?: return ""
        return if (t == "<unknown ssid>" || t == "0x" || t.isBlank()) "" else t
    }

    private fun cleanBssid(b: String?): String =
        if (b == null || b == "02:00:00:00:00:00" || b == "00:00:00:00:00:00") "" else b.uppercase()

    /** (visible?, scan RSSI) for an SSID from the last scan results; null when scans are unavailable. */
    fun scanFor(ssid: String): Pair<Boolean?, Int?> = runCatching {
        val res = wm.scanResults
        if (res.isNullOrEmpty()) return null to null
        val hit = res.filter { it.SSID == ssid }.maxByOrNull { it.level }
        (hit != null) to hit?.level
    }.getOrDefault(null to null)

    fun requestScan() { runCatching { wm.startScan() } }

    // ------------------------------------------------------------------ IP layer

    private fun lp(): LinkProperties? = network?.let { linkProps ?: cm.getLinkProperties(it) }

    fun ipv4(): String {
        lp()?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }?.hostAddress?.let { return it }
        val raw = info()?.ipAddress ?: 0
        return if (raw == 0) "" else intToIp(raw)
    }

    fun ipv6(): List<String> = lp()?.linkAddresses?.map { it.address }?.filterIsInstance<Inet6Address>()
        ?.mapNotNull { it.hostAddress?.substringBefore('%') } ?: emptyList()

    fun hasDefaultRoute(v6: Boolean): Boolean = lp()?.routes?.any {
        it.isDefaultRoute && (if (v6) it.destination.address is Inet6Address else it.destination.address is Inet4Address)
    } ?: false

    fun gateway(): String = lp()?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        ?: runCatching { wm.dhcpInfo?.gateway?.takeIf { it != 0 }?.let { intToIp(it) } }.getOrNull() ?: ""

    fun dns(): List<String> = lp()?.dnsServers?.mapNotNull { it.hostAddress?.substringBefore('%') } ?: emptyList()

    fun validated(): Boolean = (caps ?: network?.let { cm.getNetworkCapabilities(it) })
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    fun dhcp(): Pair<String, Int> = runCatching {
        val d = wm.dhcpInfo
        (if (d.serverAddress != 0) intToIp(d.serverAddress) else "") to d.leaseDuration
    }.getOrDefault("" to 0)

    /** MAC address the ONT sees (per-SSID randomised MAC on Android 10+). Readable because targetSdk ≤ 29. */
    fun clientMac(): String {
        val ifName = lp()?.interfaceName ?: "wlan0"
        val fromIf = runCatching {
            NetworkInterface.getByName(ifName)?.hardwareAddress?.joinToString(":") { "%02X".format(it) }
        }.getOrNull()
        if (!fromIf.isNullOrBlank() && fromIf != "02:00:00:00:00:00") return fromIf
        val fromSys = runCatching { File("/sys/class/net/$ifName/address").readText().trim().uppercase() }.getOrNull()
        if (!fromSys.isNullOrBlank() && fromSys != "02:00:00:00:00:00") return fromSys
        return info()?.macAddress?.takeIf { it != "02:00:00:00:00:00" }?.uppercase() ?: "hidden by Android"
    }

    fun brief(): WifiBrief {
        val i = info()
        val enabled = isEnabled()
        val state = linkState(i)
        if (i == null || !state.connected) return WifiBrief(wifiEnabled = enabled, connected = false)
        val freq = i.frequency
        return WifiBrief(
            wifiEnabled = true,
            connected = true,
            ssid = cleanSsid(i.ssid),
            bssid = cleanBssid(i.bssid),
            band = WifiMath.bandLabel(freq),
            frequencyMhz = freq,
            channel = WifiMath.channelOf(freq),
            rssi = i.rssi,
            linkMbps = i.linkSpeed,
            txMbps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) i.txLinkSpeedMbps else 0,
            rxMbps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) i.rxLinkSpeedMbps else 0,
            standard = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WifiMath.standardName(i.wifiStandard) else "",
            clientMac = clientMac(),
            ipv4 = ipv4(),
            ipv6 = ipv6(),
            gateway = gateway(),
            dns = dns(),
            validated = validated(),
            hidden = state == LinkState.UP_HIDDEN,
        )
    }

    companion object {
        fun intToIp(v: Int): String = "${v and 0xff}.${(v shr 8) and 0xff}.${(v shr 16) and 0xff}.${(v shr 24) and 0xff}"
    }
}

/** Optional root fallback for phones where Android refuses the Wi-Fi toggle. */
object Root {
    val available: Boolean by lazy {
        listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/debug_ramdisk/su").any { File(it).exists() }
    }

    fun exec(cmd: String): Boolean {
        if (!available) return false
        return runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrDefault(false)
    }
}
