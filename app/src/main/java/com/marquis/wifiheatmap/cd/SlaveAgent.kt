package com.marquis.wifiheatmap.cd

import android.content.Context
import android.os.Build
import com.marquis.wifiheatmap.BuildConfig
import com.marquis.wifiheatmap.data.AppSettings
import com.marquis.wifiheatmap.radio.MasterDiscovery
import com.marquis.wifiheatmap.radio.WifiNet
import com.marquis.wifitest.protocol.Ack
import com.marquis.wifitest.protocol.CmdIdentify
import com.marquis.wifitest.protocol.CmdRename
import com.marquis.wifitest.protocol.CmdStart
import com.marquis.wifitest.protocol.CmdGetLog
import com.marquis.wifitest.protocol.LogChunk
import com.marquis.wifitest.protocol.CmdStop
import com.marquis.wifitest.protocol.CmdWifiOff
import com.marquis.wifitest.protocol.Hello
import com.marquis.wifitest.protocol.LineConnection
import com.marquis.wifitest.protocol.Msg
import com.marquis.wifitest.protocol.Ports
import com.marquis.wifitest.protocol.ResultMsg
import com.marquis.wifitest.protocol.RunMsg
import com.marquis.wifitest.protocol.Status
import com.marquis.wifitest.protocol.summary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.ConcurrentLinkedQueue

data class SlaveUi(
    val enabled: Boolean = false,
    val connected: Boolean = false,
    val masterHost: String = "",
    val masterName: String = "",
    val status: String = "Off",
    val pending: Int = 0,
    val lastCommand: String = "",
)

/**
 * Slave side of the Master ⇄ slave control link (step 6).
 * Keeps (re)connecting to the Master over Wi-Fi, executes its commands with [CdEngine], and uploads
 * iteration results – queuing them while its own Wi-Fi is OFF and flushing on reconnect.
 */
class SlaveAgent(
    private val context: Context,
    private val settings: AppSettings,
    private val engine: CdEngine,
    private val link: WifiLink,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _ui = MutableStateFlow(SlaveUi())
    val ui: StateFlow<SlaveUi> = _ui.asStateFlow()
    /** Emits seconds to vibrate/flash when the Master asks this phone to identify itself. */
    val identify = MutableSharedFlow<Int>(extraBufferCapacity = 4)

    private var job: Job? = null
    @Volatile private var conn: LineConnection? = null
    private val pending = ConcurrentLinkedQueue<Msg>()
    private val flushLock = Any()

    init {
        engine.onIteration = { run, itn -> enqueue(ResultMsg(settings.deviceId, run.runId, itn)) }
        engine.onRunFinished = { run -> if (run.source != "Standalone") enqueue(RunMsg(run)) }
    }

    fun setEnabled(on: Boolean) {
        settings.slaveEnabled = on
        if (on) start() else stop()
    }

    private fun start() {
        if (job?.isActive == true) return
        _ui.update { it.copy(enabled = true, status = "Starting…") }
        job = scope.launch { loop() }
    }

    private fun stop() {
        job?.cancel()
        conn?.close()
        conn = null
        _ui.value = SlaveUi(enabled = false, status = "Off")
    }

    private fun enqueue(m: Msg) {
        pending += m
        _ui.update { it.copy(pending = pending.size) }
        flush()
    }

    private fun flush() = synchronized(flushLock) {
        val c = conn ?: return
        while (true) {
            val m = pending.peek() ?: break
            if (!c.send(m)) break
            pending.poll()
        }
        _ui.update { it.copy(pending = pending.size) }
    }

    private fun hello() = Hello(
        deviceId = settings.deviceId,
        name = engine.deviceName,
        model = "${Build.MANUFACTURER} ${Build.MODEL}",
        android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        firmware = Build.DISPLAY,
        appVersion = BuildConfig.VERSION_NAME,
    )

    private fun status(): Status {
        val u = engine.ui.value
        val s = u.run?.iterations?.summary()
        return Status(
            deviceId = settings.deviceId,
            state = u.state,
            runId = u.runId,
            iteration = u.iteration,
            total = u.total,
            phase = u.phase,
            phaseElapsedSec = ((System.currentTimeMillis() - u.phaseStartedAt) / 1000).toInt().coerceAtLeast(0),
            passed = s?.passed ?: 0,
            failed = s?.failed ?: 0,
            wifi = link.brief(),
            pendingUploads = pending.size,
            message = u.message,
            ts = System.currentTimeMillis(),
        )
    }

    private fun target(): Pair<String, Int>? {
        settings.masterHost.takeIf { it.isNotBlank() }?.let { h ->
            val host = h.substringBefore(':')
            val port = h.substringAfter(':', "").toIntOrNull() ?: Ports.CONTROL
            return host to port
        }
        val m = MasterDiscovery.cached(5 * 60_000L) ?: MasterDiscovery.discover(context, 3000) ?: return null
        _ui.update { it.copy(masterName = m.second.name) }
        return m.first to m.second.port
    }

    private suspend fun loop() {
        while (scope.isActive) {
            val net = WifiNet.wifiNetwork(context)
            if (net == null || !link.brief().connected) {
                _ui.update { it.copy(connected = false, status = if (engine.ui.value.running) "Wi-Fi cycling – will reconnect" else "Waiting for Wi-Fi…") }
                delay(1000)
                continue
            }
            _ui.update { it.copy(status = "Searching for Master…") }
            val t = target()
            if (t == null) {
                _ui.update { it.copy(connected = false, status = "Master not found – open the Master app on the same ONT, or enter its IP") }
                delay(2500)
                continue
            }
            try {
                val c = runInterruptible { LineConnection.connect(t.first, t.second, net.socketFactory) }
                conn = c
                c.send(hello())
                _ui.update { it.copy(connected = true, masterHost = t.first, status = "Connected to Master ${t.first}") }
                flush()
                val ticker = scope.launch {
                    while (isActive && !c.isClosed) {
                        c.send(status())
                        flush()
                        delay(2000)
                    }
                }
                while (true) {
                    val m = runInterruptible { c.read() } ?: break
                    handle(c, m)
                }
                ticker.cancel()
            } catch (e: Exception) {
                _ui.update { it.copy(status = "Master ${t.first}: ${e.message ?: e.javaClass.simpleName}") }
                // forget a stale discovery so the next round listens for a fresh beacon
                if (settings.masterHost.isBlank()) MasterDiscovery.forget()
            } finally {
                conn?.close()
                conn = null
                _ui.update { it.copy(connected = false) }
            }
            delay(1500)
        }
    }

    private fun handle(c: LineConnection, m: Msg) {
        if (m is com.marquis.wifitest.protocol.Heartbeat) return   // keep-alive from the Master
        when (m) {
            is CmdStart -> {
                _ui.update { it.copy(lastCommand = "Start test (${m.config.describe()})") }
                val err = engine.start(m.config, m.source, m.runId, tester = m.source, ont = if (m.ont.model.isNotBlank()) m.ont else engine.loadOnt())
                c.send(Ack("cmd_start", err == null, err ?: "Started ${m.runId}"))
            }
            is CmdStop -> {
                _ui.update { it.copy(lastCommand = "Stop") }
                engine.stop(m.reason)
                c.send(Ack("cmd_stop", true, "Stopping"))
            }
            is CmdWifiOff -> {
                _ui.update { it.copy(lastCommand = "Wi-Fi OFF ${m.seconds}s") }
                val err = engine.wifiOffFor(m.seconds)
                c.send(Ack("cmd_wifi_off", err == null, err ?: "Wi-Fi OFF for ${m.seconds}s"))
            }
            is CmdIdentify -> {
                _ui.update { it.copy(lastCommand = "Identify") }
                identify.tryEmit(m.seconds)
                c.send(Ack("cmd_identify", true))
            }
            is CmdGetLog -> {
                _ui.update { it.copy(lastCommand = "Send log ${m.runId}") }
                scope.launch {
                    val (text, kind) = engine.logText(m.runId)
                    if (text.isEmpty()) { c.send(LogChunk(settings.deviceId, m.runId, 0, 0, note = kind)); return@launch }
                    val parts = text.chunked(48_000)
                    parts.forEachIndexed { i, t -> if (!c.send(LogChunk(settings.deviceId, m.runId, i, parts.size, t, kind))) return@launch }
                }
            }
            is CmdRename -> {
                settings.deviceName = m.name
                c.send(hello())
            }
            else -> Unit
        }
        c.send(status())
    }

    fun resumeIfEnabled() { if (settings.slaveEnabled) start() }
}
