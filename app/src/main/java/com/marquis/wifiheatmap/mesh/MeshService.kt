package com.marquis.wifiheatmap.mesh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.marquis.wifiheatmap.MainActivity
import com.marquis.wifiheatmap.R
import com.marquis.wifiheatmap.cd.TestRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Keeps a Test 6 run alive (foreground + partial wake lock) with a live notification; stops itself when the run ends. */
class MeshService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Mesh live monitor (Test 6)", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIF_ID, build("Starting…"))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ontwifi:mesh").apply { setReferenceCounted(false); acquire(24 * 60 * 60 * 1000L) }
        val mesh = TestRuntime.get(this).mesh
        job = scope.launch {
            mesh.live.map { l ->
                if (!l.running) null else {
                    val s = l.sample
                    val link = if (s?.connected == true) "${l.node} · ${s.rssi} dBm (${l.zone.label})" else "Wi-Fi disconnected"
                    val f = l.counts.filterKeys { it != "Mark" && it != "Throughput" }.entries.joinToString(" ") { "${it.key} ${it.value}" }
                    "$link · loss ${l.gateway.lossPct}%${if (f.isNotBlank()) " · $f" else ""}"
                }
            }.distinctUntilChanged().collect { text ->
                if (text == null) { stopSelf(); return@collect }
                nm.notify(NOTIF_ID, build(text))
            }
        }
    }

    private fun build(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Test 6 · Mesh live monitor")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        job?.cancel()
        runCatching { wakeLock?.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "mesh"
        private const val NOTIF_ID = 46
        fun start(c: Context) { runCatching { ContextCompat.startForegroundService(c, Intent(c, MeshService::class.java)) } }
    }
}
