package com.marquis.wifitest.protocol

/**
 * State of the phone's Wi-Fi link as one answer for every test.
 *
 * Android hides the SSID, the BSSID and the network ID from an app that has no location access at that moment
 * (app minimized, screen off, phone-call screen on top): SSID = `<unknown ssid>`, BSSID = 02:00:00:00:00:00,
 * networkId = -1. The link itself is still up, so those three fields must never be used to decide "disconnected".
 * Supplicant state, frequency, RSSI and the Wi-Fi Network object are not hidden.
 */
enum class LinkState {
    DOWN,
    /** Associated, and Android tells us which AP. */
    UP,
    /** Associated, but Android hides which AP (no location access right now). Not a disconnect. */
    UP_HIDDEN;

    val connected: Boolean get() = this != DOWN

    companion object {
        /**
         * @param supplicant `WifiInfo.supplicantState` name
         * @param freqMhz `WifiInfo.frequency` (-1 / 0 while not associated)
         * @param hasNetwork a Wi-Fi `Network` is currently available to the app
         */
        fun of(wifiEnabled: Boolean, supplicant: String?, bssid: String?, freqMhz: Int, hasNetwork: Boolean): LinkState = when {
            !wifiEnabled || supplicant != "COMPLETED" -> DOWN
            isRealBssid(bssid) -> UP
            freqMhz > 0 || hasNetwork -> UP_HIDDEN
            else -> DOWN
        }

        fun isRealBssid(b: String?): Boolean = !b.isNullOrBlank() && b != "02:00:00:00:00:00" && b != "00:00:00:00:00:00"
    }
}

/** Notes about stretches of a run in which Android limited what the app could see. */
object Visibility {
    /** Below this the stretch is too short to matter for a verdict. */
    const val MIN_MS = 3_000L

    fun hiddenNote(ms: Long): String? = if (ms < MIN_MS) null else
        "Android hid the AP name (BSSID) for ${Ux.dur(ms)} because the app had no location access. Wi-Fi stayed connected; steers in that time may be missing or have no exact time. " +
            "Set Location to 'Allow all the time' for this app and keep Location ON"

    fun screenOffNote(ms: Long): String? = if (ms < MIN_MS) null else
        "The screen was off for ${Ux.dur(ms)}. Many phones stop refreshing RSSI and link speed then, so those values can be old; ping, steering and disconnect results are not affected by this"
}
