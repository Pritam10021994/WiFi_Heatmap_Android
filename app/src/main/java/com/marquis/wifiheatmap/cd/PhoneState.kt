package com.marquis.wifiheatmap.cd

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.telephony.TelephonyManager
import com.marquis.wifitest.protocol.PhoneCheck

/** Reads the phone conditions that [com.marquis.wifitest.protocol.Preflight] judges. */
object PhoneState {
    @Suppress("DEPRECATION")
    fun read(ctx: Context, link: WifiLink): PhoneCheck {
        val app = ctx.applicationContext
        val b = link.brief()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val bat = app.getSystemService(BatteryManager::class.java)
        return PhoneCheck(
            wifiConnected = b.connected,
            locationOn = runCatching { app.getSystemService(LocationManager::class.java).isLocationEnabled }.getOrDefault(true),
            locationAllowed = app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED,
            rssi = b.rssi,
            mobileData = runCatching { app.getSystemService(TelephonyManager::class.java).let { it.simState == TelephonyManager.SIM_STATE_READY && it.isDataEnabled } }.getOrDefault(false),
            vpn = runCatching { cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true } }.getOrDefault(false),
            batteryPct = bat.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 1..100 } ?: 100,
            charging = bat.isCharging,
            batterySaverExempt = app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName),
            logGranted = LogCapture.permitted(app),
            freeMb = app.filesDir.usableSpace / 1_000_000,
        )
    }
}
