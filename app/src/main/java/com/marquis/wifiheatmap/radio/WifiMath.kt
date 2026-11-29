package com.marquis.wifiheatmap.radio

/** Pure helpers for 802.11 channel / band / standard naming. */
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
