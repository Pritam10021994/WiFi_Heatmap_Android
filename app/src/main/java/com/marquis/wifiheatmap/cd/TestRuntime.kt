package com.marquis.wifiheatmap.cd

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.marquis.wifiheatmap.MainActivity
import com.marquis.wifiheatmap.R
import com.marquis.wifiheatmap.data.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Process-wide owner of the Test Case 3 engine and the slave agent, so tests keep running when the
 * user leaves the screen. A foreground service is kept alive whenever a test runs or slave mode is on.
 */
class TestRuntime private constructor(val app: Context) {
    val settings = AppSettings(app)
    val link = WifiLink(app).also { it.start() }
    val store = CdRunStore(app)
    val engine = CdEngine(app, link, store, settings)
    val slave = SlaveAgent(app, settings, engine, link)
    /** Test 5 – band / AP steering under live calls (overlay). */
    val ux = com.marquis.wifiheatmap.ux.UxEngine(app, link)
    /** Test 4 – ONT boot-up cycle on the phone (Wi-Fi client). */
    val boot = com.marquis.wifiheatmap.boot.BootEngine(app, link)
    /** Test 6 – live mesh monitor (topology, steering, browsing / VoIP / video KPIs, per-failure logs) with the lab PC hub. */
    val mesh = com.marquis.wifiheatmap.mesh.MeshEngine(app, link) { ux.labels() }
    /** Text of a survey capture (Test 1 / 2) in progress; keeps [TestService] running meanwhile. */
    val capture = MutableStateFlow<String?>(null)
    /** Test 7 – Wi-Fi security validation (pinned lab SSID: wrong-password rejection + control + lockout). */
    val sec = com.marquis.wifiheatmap.sec.SecEngine(app, link)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var serviceWanted = false

    init {
        // safety net: if the app died while it had Wi-Fi switched OFF, switch it back ON
        if (link.forcedOff && !link.isEnabled()) link.setEnabled(true)
        slave.resumeIfEnabled()
        scope.launch {
            // the only place that starts / stops TestService, so one test ending never takes it away from another
            combine(engine.ui, slave.ui, boot.ui, capture, sec.ui) { e, s, b, c, t -> t.running || e.running || e.state.name == "WIFI_OFF_TIMER" || s.enabled || b.running || c != null }
                .distinctUntilChanged()
                .collect { active -> serviceWanted = active; if (active) TestService.start(app) else TestService.stop(app) }
        }
        scope.launch {
            slave.identify.collect { secs -> identify(secs) }
        }
    }

    /**
     * Called whenever the app comes to the front. Android gives a foreground service location access only when it was
     * started while the app was visible, so services that Android (re)started in the background are started again here.
     */
    fun onAppVisible() {
        if (serviceWanted) TestService.start(app)
        if (ux.live.value.running) com.marquis.wifiheatmap.ux.UxOverlayService.start(app)
        if (mesh.live.value.running) com.marquis.wifiheatmap.mesh.MeshService.start(app)
    }

    @Suppress("DEPRECATION")
    private fun identify(secs: Int) {
        runCatching {
            val v = app.getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createWaveform(LongArray(secs.coerceIn(1, 10) * 2) { if (it % 2 == 0) 300 else 200 }, -1))
        }
        runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100).startTone(ToneGenerator.TONE_PROP_BEEP2, 600) }
    }

    companion object {
        @SuppressLint("StaticFieldLeak")
        @Volatile private var instance: TestRuntime? = null
        fun get(context: Context): TestRuntime =
            instance ?: synchronized(this) { instance ?: TestRuntime(context.applicationContext).also { instance = it } }
    }
}

class TestService : Service() {
    private var locks: RunLocks? = null
    private var lastText = "Preparing…"
    private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Wi-Fi tests", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIF_ID, build(lastText))
        locks = RunLocks(this, "ontwifi:test", hours = 12)
        val rt = TestRuntime.get(this)
        job = scope.launch {
            combine(rt.engine.ui, rt.slave.ui, rt.boot.ui, rt.capture, rt.sec.ui) { e, s, b, c, t ->
                when {
                    b.running -> "Test 4 · boot-up ${b.iteration}/${b.total} · ${b.phase}"
                    e.running -> "Iteration ${e.iteration}${if (e.total > 0) "/${e.total}" else ""} · ${e.phase}"
                    e.state.name == "WIFI_OFF_TIMER" -> e.phase
                    c != null -> c
                    t.running -> "Test 7 · ${t.phase}"
                    s.enabled -> "Slave mode · ${s.status}"
                    else -> "Idle"
                }
            }.distinctUntilChanged().collect { text -> lastText = text; nm.notify(NOTIF_ID, build(text)) }
        }
    }

    private fun build(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("ONT Wi-Fi test")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, build(lastText))      // again on every start: renews the location access, see onAppVisible()
        return START_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        locks?.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "tests"
        private const val NOTIF_ID = 42
        fun start(c: Context) { runCatching { ContextCompat.startForegroundService(c, Intent(c, TestService::class.java)) } }
        fun stop(c: Context) { c.stopService(Intent(c, TestService::class.java)) }
    }
}
