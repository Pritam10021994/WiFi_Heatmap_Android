package com.marquis.wifitest.protocol

/**
 * Test 4: was a Wi-Fi loss really the ONT losing power? The phone cannot see the power itself, but an ONT that was
 * switched off cannot be back on the air within a few seconds.
 */
object PowerLoss {
    /** No ONT boots its Wi-Fi faster than this. */
    const val MIN_OFF_MS = 20_000L
    /** Beacons received just before the loss may still be reported for a moment. */
    private const val STALE_MS = 3_000L

    /** Wi-Fi was away for [offlineMs]: a short drop (deauth, channel change, roam), not a power cycle? */
    fun isShortDrop(offlineMs: Long): Boolean = offlineMs < MIN_OFF_MS

    /** A beacon of the ONT heard at [heardAt] proves that it was still powered after the loss at [lossAt]. */
    fun provesPowered(lossAt: Long, heardAt: Long): Boolean = heardAt - lossAt in STALE_MS until MIN_OFF_MS

    /** False when the phone joined some other saved network ("" = unknown / hidden, not held against it). */
    fun isSameOnt(baseSsid: String, baseBssid: String, ssid: String, bssid: String): Boolean =
        baseSsid.isBlank() || ssid.isBlank() || ssid == baseSsid || (baseBssid.isNotBlank() && bssid.isNotBlank() && ApNamer.sameNode(baseBssid, bssid))
}
