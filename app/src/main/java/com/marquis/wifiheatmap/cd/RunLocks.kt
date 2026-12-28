package com.marquis.wifiheatmap.cd

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager

/**
 * Held by the test services during a run: the CPU stays on with the screen off, and Wi-Fi stays out of power save so
 * that delayed replies are not counted as lost pings. Newer Android versions honour the Wi-Fi part only while the
 * screen is on.
 */
class RunLocks(context: Context, tag: String, hours: Int) {
    private val app = context.applicationContext
    private val cpu = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply { setReferenceCounted(false); acquire(hours * 60 * 60 * 1000L) }

    @Suppress("DEPRECATION")
    private val wifi = runCatching {
        (app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, tag).apply { setReferenceCounted(false); acquire() }
    }.getOrNull()

    fun release() {
        runCatching { wifi?.release() }
        runCatching { cpu.release() }
    }
}
