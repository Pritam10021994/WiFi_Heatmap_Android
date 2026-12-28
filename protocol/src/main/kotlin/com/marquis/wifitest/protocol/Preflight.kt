package com.marquis.wifitest.protocol

/** What the phone looks like just before a test (filled by the app). */
data class PhoneCheck(
    val wifiConnected: Boolean = true,
    val locationOn: Boolean = true,
    val locationAllowed: Boolean = true,
    val rssi: Int = 0,
    val mobileData: Boolean = false,
    val vpn: Boolean = false,
    val batteryPct: Int = 100,
    val charging: Boolean = false,
    val batterySaverExempt: Boolean = true,
    val logGranted: Boolean = true,
    val freeMb: Long = Long.MAX_VALUE,
)

enum class CheckFix { NONE, WIFI, LOCATION, APP_SETTINGS, MOBILE_DATA, VPN, BATTERY }

data class CheckItem(val blocking: Boolean, val text: String, val fix: CheckFix = CheckFix.NONE)

/** Finds conditions that would make a result wrong before the test starts. An empty list = ready. */
object Preflight {
    const val HEATMAP = 1; const val CONNECT = 3; const val BOOT = 4; const val STEERING = 5; const val MESH = 6

    fun check(test: Int, p: PhoneCheck): List<CheckItem> {
        val out = ArrayList<CheckItem>()
        if (!p.wifiConnected) out += CheckItem(true, "Wi-Fi is not connected. Connect to the ONT first", CheckFix.WIFI)
        if (!p.locationAllowed) out += CheckItem(true, "Location permission is missing. Android hides the Wi-Fi name without it", CheckFix.APP_SETTINGS)
        else if (!p.locationOn) out += CheckItem(true, "Location is OFF. Android hides the Wi-Fi name without it", CheckFix.LOCATION)
        if (p.vpn && test != HEATMAP) out += CheckItem(false, "A VPN is active (PCAPdroid counts too). It makes ping times higher", CheckFix.VPN)
        if (p.mobileData && test == STEERING) out += CheckItem(false, "Mobile data is ON. The call can move to mobile data and hide a Wi-Fi problem", CheckFix.MOBILE_DATA)
        if (p.wifiConnected && p.rssi in -126..-75 && (test == CONNECT || test == BOOT))
            out += CheckItem(false, "Weak signal (${p.rssi} dBm). Move closer to the ONT, or failures may come from the distance", CheckFix.NONE)
        if (p.batteryPct < 20 && !p.charging) out += CheckItem(false, "Battery is at ${p.batteryPct}%. Connect the charger", CheckFix.NONE)
        if (!p.batterySaverExempt && test != HEATMAP) out += CheckItem(false, "Battery saving is active for this app. The phone may pause a long test", CheckFix.BATTERY)
        if (p.freeMb < 200) out += CheckItem(false, "Only ${p.freeMb} MB storage is free. Logs may be cut", CheckFix.NONE)
        if (!p.logGranted && test != HEATMAP) out += CheckItem(false, "Wi-Fi log access is not granted, so the exact cause of a failure will be missing", CheckFix.NONE)
        return out
    }
}
