package com.marquis.wifiheatmap.cd

import android.content.Context
import android.content.pm.PackageManager
import com.marquis.wifitest.protocol.LowerLayerLog
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Captures Android system logcat (wpa_supplicant, Wi-Fi framework, DHCP/IpClient, NetworkMonitor…) while a
 * Test Case 3 run is active, so failures can be explained with the exact lower-layer cause.
 *
 * Normal apps may only read their own logs. Grant once from a PC:
 *   adb shell pm grant com.marquis.wifiheatmap android.permission.READ_LOGS
 * (Android 13+ also shows a one-time "allow access to device logs" prompt when the capture starts.)
 */
class LogCapture(private val file: File, private val extraKeep: Regex? = null) {
    private var proc: Process? = null
    private var reader: Thread? = null
    private var writer: BufferedWriter? = null
    private val recent = ConcurrentLinkedDeque<Pair<Long, String>>()
    private val writeLock = Any()
    @Volatile var lines = 0
        private set

    companion object {
        const val GRANT_CMD = "adb shell pm grant com.marquis.wifiheatmap android.permission.READ_LOGS"
        fun permitted(ctx: Context): Boolean =
            ctx.checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED
        private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun start(): Boolean = try {
        file.parentFile?.mkdirs()
        writer = file.bufferedWriter()
        mark("ONT WiFi Heatmap – lower-layer log capture started")
        val p = ProcessBuilder("logcat", "-v", "threadtime", "-b", "main", "-b", "system", "-b", "events", "-T", "1")
            .redirectErrorStream(true).start()
        proc = p
        reader = Thread({
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (!LowerLayerLog.KEEP.containsMatchIn(line) && extraKeep?.containsMatchIn(line) != true) return@forEachLine
                    val ts = LowerLayerLog.timestamp(line) ?: System.currentTimeMillis()
                    recent += ts to line
                    while (recent.size > 30_000) recent.pollFirst()
                    write(line)
                }
            } catch (_: Exception) {
            }
        }, "logcat-capture").apply { isDaemon = true; start() }
        true
    } catch (e: Exception) {
        stop()
        false
    }

    private fun write(line: String) = synchronized(writeLock) {
        runCatching {
            writer?.apply { write(line); newLine() }
            if (++lines % 50 == 0) writer?.flush()
        }
    }

    /** Writes a marker line (same format as logcat) so iterations are easy to find in the file. */
    fun mark(text: String) = write("${synchronized(stamp) { stamp.format(Date()) }}     0     0 I ONT-TEST: ===== $text =====")

    fun between(from: Long, to: Long): List<String> = LowerLayerLog.window(recent.toList(), from, to)

    fun stop() {
        runCatching { proc?.destroy() }
        proc = null
        synchronized(writeLock) { runCatching { writer?.flush(); writer?.close() }; writer = null }
    }
}
