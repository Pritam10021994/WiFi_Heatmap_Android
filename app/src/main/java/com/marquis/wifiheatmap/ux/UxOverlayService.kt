package com.marquis.wifiheatmap.ux

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.marquis.wifiheatmap.MainActivity
import com.marquis.wifiheatmap.R
import com.marquis.wifiheatmap.cd.RunLocks
import com.marquis.wifiheatmap.cd.TestRuntime
import com.marquis.wifitest.protocol.Ux
import com.marquis.wifitest.protocol.UxEventType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Foreground service of a Test 5 run + the floating overlay drawn over WhatsApp / Zoom / Meet:
 *  - info panel: transparent, NOT touchable (touches go to the call app underneath; window alpha ≤ 0.8 so Android 12+
 *    lets touches pass through), shows AP / band / RSSI / RTT / steering events live and flashes on every steer;
 *  - control bar: small, draggable, touchable – Mark, transparency, collapse, Stop (tap twice).
 */
class UxOverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var wm: WindowManager? = null
    private var bar: LinearLayout? = null
    private var panel: LinearLayout? = null
    private var barLp: WindowManager.LayoutParams? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private val ui = Handler(Looper.getMainLooper())
    private var locks: RunLocks? = null
    private var lastSteer = 0L
    private var stopArmedAt = 0L
    private var collapsed = false
    private var bgAlpha = 0.55f

    // panel text views
    private lateinit var tTitle: TextView
    private lateinit var tLink: TextView
    private lateinit var tBssid: TextView
    private lateinit var tData: TextView
    private lateinit var tCall: TextView
    private lateinit var tCounts: TextView
    private lateinit var tEvents: LinearLayout
    private lateinit var bRec: TextView
    private lateinit var bStop: TextView

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Steering test (Test 5)", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIF_ID, notif("Recording steering…"))
        locks = RunLocks(this, "ontwifi:ux", hours = 6)
        val eng = TestRuntime.get(this).ux
        bgAlpha = eng.config().overlayAlpha
        if (Settings.canDrawOverlays(this)) runCatching { addOverlay() }
        var wasRunning = false
        job = scope.launch {
            eng.live.collect { l ->
                if (l.running) { wasRunning = true; render(l) }
                else if (wasRunning) { removeOverlay(); stopSelf() }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notif(lastNotif.ifBlank { "Recording steering…" }))      // renews the location access, see TestRuntime.onAppVisible()
        val eng = TestRuntime.get(this).ux
        when (intent?.action) {
            ACTION_STOP -> eng.stop("Stopped from the notification")
            ACTION_MARK -> eng.mark()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        job?.cancel(); scope.coroutineContext[Job]?.cancel()
        removeOverlay()
        locks?.release()
        super.onDestroy()
    }

    // ============================================================ overlay views
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun tv(size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size); setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(3f, 0f, 1f, Color.BLACK); includeFontPadding = false
    }
    private fun round(color: Int, r: Int = 14, stroke: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(r).toFloat(); setColor(color); stroke?.let { setStroke(dp(2), it) }
    }
    private fun panelBg(flash: Boolean) = round(if (flash) Color.argb((bgAlpha * 255).toInt().coerceAtLeast(120), 180, 83, 9) else Color.argb((bgAlpha * 255).toInt(), 8, 12, 24),
        stroke = if (flash) Color.rgb(251, 191, 36) else Color.argb(90, 148, 163, 184))

    @SuppressLint("ClickableViewAccessibility")
    private fun addOverlay() {
        val w = getSystemService(WindowManager::class.java); wm = w
        // ---- control bar (touchable)
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = round(Color.argb(215, 15, 23, 42), 20); setPadding(dp(10), dp(6), dp(6), dp(6))
        }
        bRec = tv(12f, true).apply { text = "● REC"; setTextColor(Color.rgb(248, 113, 113)); setPadding(0, 0, dp(8), 0) }
        fun btn(label: String, bg: Int, click: () -> Unit) = tv(13f, true).apply {
            text = label; gravity = Gravity.CENTER; minWidth = dp(38); setPadding(dp(8), dp(5), dp(8), dp(5))
            background = round(bg, 14); setOnClickListener { click() }
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(4)
        }
        val eng = TestRuntime.get(this).ux
        b.addView(bRec)
        b.addView(btn("📍", Color.argb(200, 30, 64, 175)) { eng.mark(); toastBar("Marked") }, gap())
        b.addView(btn("◐", Color.argb(200, 51, 65, 85)) { cycleAlpha() }, gap())
        b.addView(btn("▾", Color.argb(200, 51, 65, 85)) { collapsed = !collapsed; panel?.visibility = if (collapsed) View.GONE else View.VISIBLE }, gap())
        bStop = btn("■ STOP", Color.argb(230, 185, 28, 28)) {
            val now = System.currentTimeMillis()
            if (now - stopArmedAt < 2500) { bStop.text = "Saving…"; eng.stop("Stopped from the overlay") }
            else { stopArmedAt = now; bStop.text = "Tap again"; ui.postDelayed({ if (::bStop.isInitialized && bStop.text == "Tap again") bStop.text = "■ STOP" }, 2500) }
        }
        b.addView(bStop, gap())
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val blp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            // keep the screen on during the run: many phones stop refreshing RSSI when it is off
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = dp(8); y = dp(90)
        }
        // drag by the REC label / bar background
        var sx = 0; var sy = 0; var rx = 0f; var ry = 0f; var moved = false
        val drag = View.OnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = blp.x; sy = blp.y; rx = e.rawX; ry = e.rawY; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - rx).toInt(); val dy = (e.rawY - ry).toInt()
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(4)) moved = true
                    blp.x = sx + dx; blp.y = sy + dy
                    runCatching { w.updateViewLayout(b, blp) }; placePanel(); true
                }
                else -> moved
            }
        }
        bRec.setOnTouchListener(drag); b.setOnTouchListener(drag)

        // ---- info panel (pass-through)
        val p = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = panelBg(false); setPadding(dp(12), dp(9), dp(12), dp(9)) }
        tTitle = tv(11f, color = Color.rgb(203, 213, 225))
        tLink = tv(16f, true)
        tBssid = tv(11f, color = Color.rgb(203, 213, 225))
        tData = tv(12f)
        tCall = tv(12f, true)
        tCounts = tv(12f, true, Color.rgb(253, 230, 138))
        tEvents = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, 0) }
        listOf(tTitle, tLink, tBssid, tData, tCall, tCounts).forEach { p.addView(it, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) }) }
        p.addView(tEvents)
        val plp = WindowManager.LayoutParams(dp(300), WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; alpha = 0.8f     // ≤ 0.8: Android 12+ passes touches through to the call app
        }
        w.addView(b, blp); w.addView(p, plp)
        bar = b; panel = p; barLp = blp; panelLp = plp
        b.post { placePanel() }
    }

    private fun gap() = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(5) }

    private fun placePanel() {
        val w = wm ?: return; val b = bar ?: return; val p = panel ?: return; val blp = barLp ?: return; val plp = panelLp ?: return
        plp.x = blp.x; plp.y = blp.y + (b.height.takeIf { it > 0 } ?: dp(40)) + dp(4)
        runCatching { w.updateViewLayout(p, plp) }
    }

    private fun cycleAlpha() {
        val levels = listOf(0.25f, 0.45f, 0.65f, 0.85f)
        bgAlpha = levels.firstOrNull { it > bgAlpha + 0.01f } ?: levels.first()
        panel?.background = panelBg(false)
        val eng = TestRuntime.get(this).ux
        eng.saveConfig(eng.config().copy(overlayAlpha = bgAlpha))
        toastBar("Panel ${(100 - bgAlpha * 100).toInt()}% transparent")
    }

    private fun toastBar(s: String) {
        if (!::bRec.isInitialized) return
        val old = bRec.text; bRec.text = s; ui.postDelayed({ if (bRec.text == s) bRec.text = old }, 1200)
    }

    private fun removeOverlay() {
        val w = wm ?: return
        bar?.let { runCatching { w.removeView(it) } }; panel?.let { runCatching { w.removeView(it) } }
        bar = null; panel = null; wm = null
    }

    private fun rssiColor(r: Int) = when { r >= -60 -> Color.rgb(74, 222, 128); r >= -70 -> Color.rgb(251, 191, 36); else -> Color.rgb(248, 113, 113) }

    private fun render(l: UxLive) {
        updateNotif(l)
        if (panel == null || !::tTitle.isInitialized) return
        val el = (System.currentTimeMillis() - l.startedAt).coerceAtLeast(0)
        if (bRec.text.startsWith("●")) bRec.text = "● ${Ux.dur(el)}  ${l.caseId}"
        tTitle.text = "Test5_User_Exp · ${l.app}" + (if (l.logOn) " · log ✓" else "") + (if (l.pcapOn) " · pcap ✓" else "")
        val s = l.sample
        if (s == null || !s.connected) {
            tLink.text = "Wi-Fi not connected"; tLink.setTextColor(Color.rgb(248, 113, 113)); tBssid.text = ""
        } else {
            tLink.text = "${l.node.ifBlank { "Connected (AP hidden)" }} · ${Ux.shortBand(Ux.bandOf(s.freq))} ch${s.channel} · ${s.rssi} dBm"
            tLink.setTextColor(rssiColor(s.rssi))
            tBssid.text = "${s.bssid.ifBlank { "Android hides the BSSID" }} · link ${s.txMbps}/${s.rxMbps} Mbps"
        }
        tData.text = "GW ${l.gateway}  RTT ${l.rttMs?.let { "%.0f ms".format(it) } ?: "lost"} · loss ${l.loss10s}%  ↓${s?.rxKbps ?: 0} ↑${s?.txKbps ?: 0} kbps"
        tData.setTextColor(if (l.rttMs == null || l.loss10s >= 10) Color.rgb(248, 113, 113) else Color.WHITE)
        val call = s?.call == true
        tCall.text = if (call) "📞 Call active${s?.fg?.takeIf { it.isNotBlank() }?.let { " · ${it.substringAfterLast('.')}" } ?: ""}" else "☎ No call yet – start the ${l.app} call"
        tCall.setTextColor(if (call) Color.rgb(74, 222, 128) else Color.rgb(251, 191, 36))
        tCounts.text = "Band steers ${l.bandSteers} · AP steers ${l.apSteers} · drops ${l.drops}" + if (l.stopping) " · saving…" else ""
        tEvents.removeAllViews()
        l.events.filter { it.type != UxEventType.CALL_START && it.type != UxEventType.CALL_END || l.events.size <= 3 }.take(4).forEach { e ->
            val gap = when {
                !(e.isSteer || e.type == UxEventType.RECONNECT) -> ""
                e.grade.isBlank() -> " · measuring…"
                e.interruptMs != null -> " · ${e.interruptMs} ms"
                else -> " · no recovery"
            }
            val text = "${Ux.time(e.t).dropLast(4)} ${e.type.label.uppercase()}" +
                (if (e.isSteer) " ${e.fromLabel} → ${e.toLabel}" else if (e.note.isNotBlank() && e.type == UxEventType.MARK) " ${e.note}" else "") + gap
            tEvents.addView(tv(11f, e.isSteer, when (e.grade) {
                "GOOD" -> Color.rgb(74, 222, 128); "OK" -> Color.rgb(251, 191, 36); "BAD" -> Color.rgb(248, 113, 113); else -> Color.rgb(226, 232, 240)
            }).apply { this.text = text })
        }
        if (l.lastSteerAt != 0L && l.lastSteerAt != lastSteer) {
            lastSteer = l.lastSteerAt
            panel?.background = panelBg(true)
            ui.postDelayed({ panel?.background = panelBg(false) }, 1500)
            runCatching { getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(90, 180)) }
        }
        placePanel()
    }

    // ============================================================ notification
    private var lastNotif = ""
    private fun updateNotif(l: UxLive) {
        val s = l.sample
        val text = "${l.caseId} · ${if (s?.connected == true) "${l.node.ifBlank { "connected" }} ${Ux.shortBand(Ux.bandOf(s.freq))} ${s.rssi} dBm" else "not connected"} · band ${l.bandSteers} · AP ${l.apSteers}"
        if (text == lastNotif) return
        lastNotif = text
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif(text))
    }

    private fun openApp() = PendingIntent.getActivity(this, 5, Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN, "ux")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun action(a: String, code: Int) = PendingIntent.getService(this, code, Intent(this, UxOverlayService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)

    private fun notif(text: String): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setContentTitle("Steering test running (Test 5)")
        .setContentText(text)
        .setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(openApp())
        .addAction(0, "Mark", action(ACTION_MARK, 1))
        .addAction(0, "Stop & save", action(ACTION_STOP, 2))
        .build()

    companion object {
        private const val CHANNEL = "ux"
        private const val CHANNEL_DONE = "ux_done"
        private const val NOTIF_ID = 77
        private const val NOTIF_DONE = 78
        const val ACTION_STOP = "com.marquis.wifiheatmap.ux.STOP"
        const val ACTION_MARK = "com.marquis.wifiheatmap.ux.MARK"
        fun start(c: Context) { runCatching { ContextCompat.startForegroundService(c, Intent(c, UxOverlayService::class.java)) } }

        /** Result notification (posted by the engine, so it survives the service stopping). */
        fun notifyDone(c: Context, info: UxRunInfo) {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Steering test results", NotificationManager.IMPORTANCE_DEFAULT))
            val pi = PendingIntent.getActivity(c, 6, Intent(c, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN, "ux")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            runCatching {
                nm.notify(NOTIF_DONE, NotificationCompat.Builder(c, CHANNEL_DONE)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("Test 5 ${info.caseId}: ${info.verdict}")
                    .setContentText("Band ${info.bandSteers} · AP ${info.apSteers} · max gap ${info.maxInterruptMs ?: "-"} ms · report in Downloads/ONT_Heatmaps")
                    .setContentIntent(pi).setAutoCancel(true).build())
            }
        }
    }
}
