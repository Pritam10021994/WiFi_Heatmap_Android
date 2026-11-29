package com.marquis.wifiheatmap.radio

import android.annotation.SuppressLint
import android.content.Context
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.marquis.wifiheatmap.data.WifiTech

/** Lower-layer view of the current Wi-Fi association. */
data class WifiSnapshot(
    val connected: Boolean = false,
    val ssid: String = "",
    val bssid: String = "",
    val rssi: Int = -127,
    val frequencyMhz: Int = 0,
    val channel: Int = 0,
    val band: WifiTech? = null,
    val linkSpeedMbps: Int = 0,
    val txLinkMbps: Int = 0,
    val rxLinkMbps: Int = 0,
    val standard: String = "",
    val channelWidthMhz: Int = 0,
    val signalLevel: Int = 0,      // 0..4
    val locationOff: Boolean = false,
    val wifiEnabled: Boolean = true,
    val timestamp: Long = System.currentTimeMillis(),
)

data class ApInfo(
    val ssid: String,
    val bssid: String,
    val rssi: Int,
    val frequencyMhz: Int,
    val channel: Int,
    val channelWidthMhz: Int,
    val standard: String,
    val security: String,
)

object WifiMath {
    fun channelOf(freq: Int): Int = when {
        freq == 2484 -> 14
        freq in 2412..2472 -> (freq - 2407) / 5
        freq in 5160..5885 -> (freq - 5000) / 5
        freq in 5955..7115 -> (freq - 5950) / 5
        else -> 0
    }

    fun bandLabel(freq: Int): String = when {
        freq in 2400..2500 -> "2.4 GHz"
        freq in 4900..5925 -> "5 GHz"
        freq in 5925..7125 -> "6 GHz"
        else -> "—"
    }

    fun standardName(std: Int): String = when (std) {
        1 -> "802.11a/b/g"
        4 -> "Wi-Fi 4 (802.11n)"
        5 -> "Wi-Fi 5 (802.11ac)"
        6 -> "Wi-Fi 6 (802.11ax)"
        7 -> "802.11ad"
        8 -> "Wi-Fi 7 (802.11be)"
        else -> "Unknown"
    }

    fun widthMhz(cw: Int): Int = when (cw) {
        0 -> 20; 1 -> 40; 2 -> 80; 3 -> 160; 4 -> 160; 5 -> 320
        else -> 0
    }

    /** Industry-typical quality buckets for survey RSSI. */
    fun quality(rssi: Number): String {
        val r = rssi.toDouble()
        return when {
            r >= -50 -> "Excellent"
            r >= -60 -> "Very good"
            r >= -67 -> "Good"
            r >= -75 -> "Fair"
            r >= -82 -> "Weak"
            else -> "Poor"
        }
    }
}

class WifiReader(context: Context) {
    private val app = context.applicationContext
    private val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    @Volatile private var callbackInfo: WifiInfo? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    private inner class WifiCallback : ConnectivityManager.NetworkCallback {
        constructor() : super()
        constructor(flags: Int) : super(flags)

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            (caps.transportInfo as? WifiInfo)?.let { callbackInfo = it }
        }

        override fun onLost(network: Network) {
            callbackInfo = null
        }
    }

    /** Registers a callback that, on Android 12+, receives location-bearing WifiInfo (SSID/BSSID). */
    fun start() {
        if (callback != null) return
        val cb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            WifiCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
        else WifiCallback()
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        runCatching { cm.registerNetworkCallback(req, cb); callback = cb }
    }

    fun stop() {
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
    }

    private fun locationEnabled(): Boolean = runCatching {
        val lm = app.getSystemService(LocationManager::class.java)
        lm.isLocationEnabled
    }.getOrDefault(true)

    private fun cleanSsid(s: String?): String {
        if (s == null) return ""
        val t = s.removePrefix("\"").removeSuffix("\"")
        return if (t == WifiManager.UNKNOWN_SSID.removePrefix("\"").removeSuffix("\"") || t == "<unknown ssid>") "" else t
    }

    private fun cleanBssid(b: String?): String =
        if (b == null || b == "02:00:00:00:00:00" || b == "00:00:00:00:00:00") "" else b.uppercase()

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun snapshot(): WifiSnapshot {
        val enabled = runCatching { wm.isWifiEnabled }.getOrDefault(true)
        val info: WifiInfo? = runCatching { wm.connectionInfo }.getOrNull()
        val cb = callbackInfo
        val primary = info ?: cb
        if (primary == null) return WifiSnapshot(wifiEnabled = enabled, locationOff = !locationEnabled())

        val freq = if (primary.frequency > 0) primary.frequency else (cb?.frequency ?: 0)
        val rssi = primary.rssi
        val connected = enabled && freq > 0 && rssi > -127 &&
            (info == null || info.supplicantState == SupplicantState.COMPLETED || cb != null)
        if (!connected) return WifiSnapshot(wifiEnabled = enabled, locationOff = !locationEnabled())

        val ssid = cleanSsid(info?.ssid).ifEmpty { cleanSsid(cb?.ssid) }
        val bssid = cleanBssid(info?.bssid).ifEmpty { cleanBssid(cb?.bssid) }
        val std = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WifiMath.standardName(primary.wifiStandard) else ""
        val width = if (bssid.isNotEmpty()) {
            runCatching { wm.scanResults.firstOrNull { it.BSSID.equals(bssid, true) }?.let { WifiMath.widthMhz(it.channelWidth) } }
                .getOrNull() ?: 0
        } else 0
        val level = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            (wm.calculateSignalLevel(rssi) * 4 / maxOf(1, wm.maxSignalLevel)).coerceIn(0, 4)
        else WifiManager.calculateSignalLevel(rssi, 5)

        return WifiSnapshot(
            connected = true,
            ssid = ssid,
            bssid = bssid,
            rssi = rssi,
            frequencyMhz = freq,
            channel = WifiMath.channelOf(freq),
            band = WifiTech.fromFrequency(freq),
            linkSpeedMbps = primary.linkSpeed,
            txLinkMbps = primary.txLinkSpeedMbps,
            rxLinkMbps = primary.rxLinkSpeedMbps,
            standard = std,
            channelWidthMhz = width,
            signalLevel = level,
            locationOff = !locationEnabled(),
            wifiEnabled = enabled,
        )
    }

    /** Requests a fresh scan (Android throttles this to 4 per 2 minutes in foreground). */
    @Suppress("DEPRECATION")
    fun requestScan(): Boolean = runCatching { wm.startScan() }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun scanResults(): List<ApInfo> = runCatching {
        wm.scanResults.map { r: ScanResult ->
            val std = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WifiMath.standardName(r.wifiStandard) else ""
            ApInfo(
                ssid = r.SSID?.ifBlank { "<hidden>" } ?: "<hidden>",
                bssid = r.BSSID?.uppercase() ?: "",
                rssi = r.level,
                frequencyMhz = r.frequency,
                channel = WifiMath.channelOf(r.frequency),
                channelWidthMhz = WifiMath.widthMhz(r.channelWidth),
                standard = std,
                security = securityOf(r.capabilities ?: ""),
            )
        }.sortedByDescending { it.rssi }
    }.getOrDefault(emptyList())

    private fun securityOf(caps: String): String = when {
        caps.contains("SAE") -> "WPA3"
        caps.contains("WPA2") || caps.contains("RSN") -> "WPA2"
        caps.contains("WPA") -> "WPA"
        caps.contains("WEP") -> "WEP"
        else -> "Open"
    }
}
