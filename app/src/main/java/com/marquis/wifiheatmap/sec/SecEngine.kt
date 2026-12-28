package com.marquis.wifiheatmap.sec

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifiheatmap.cd.WifiLink
import com.marquis.wifitest.protocol.Expect
import com.marquis.wifitest.protocol.Pmf
import com.marquis.wifitest.protocol.Proto
import com.marquis.wifitest.protocol.SecAttempt
import com.marquis.wifitest.protocol.SecConfig
import com.marquis.wifitest.protocol.SecMode
import com.marquis.wifitest.protocol.SecRun
import com.marquis.wifitest.protocol.Signature
import com.marquis.wifitest.protocol.Verdict
import com.marquis.wifitest.protocol.WifiSecurityAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Test 7 – Wi-Fi Security Validation (Android).
 *
 * DEFENSIVE QA test, pinned to ONE SSID (the lab ONT). It is NOT a cracker: it never searches for an
 * unknown key. It feeds a defined list of KNOWN-WRONG passwords plus the one known-good control
 * password the tester types at run time, and verifies each wrong one is rejected with the right
 * 802.11 signature while the control connects.
 *
 * On Android 10+ the app targets SDK 28, so the legacy [WifiConfiguration] add/enable path still works
 * and lets the test set a specific passphrase per attempt. The control password lives only in memory
 * for the duration of the run — it is never written to prefs, the run JSON or the report.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class SecEngine(
    private val context: Context,
    private val link: WifiLink,
) {
    private val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val scope = CoroutineScope(Dispatchers.Default)
    private val prefs = context.getSharedPreferences("sec_cfg", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "sec_runs").apply { mkdirs() }

    private val _ui = MutableStateFlow(SecUi())
    val ui: StateFlow<SecUi> = _ui.asStateFlow()
    private var job: Job? = null

    data class SecUi(
        val running: Boolean = false,
        val phase: String = "Idle",
        val attemptIndex: Int = 0,
        val total: Int = 0,
        val live: List<String> = emptyList(),
        val run: SecRun? = null,
        val message: String = "",
    )

    fun loadConfig(): SecConfig = prefs.getString("cfg", null)
        ?.let { runCatching { Proto.json.decodeFromString(SecConfig.serializer(), it) }.getOrNull() } ?: SecConfig()

    fun saveConfig(c: SecConfig) {
        // Only the config (SSID, decoy wrong passwords, timeouts) is stored — never the control password.
        prefs.edit().putString("cfg", Proto.json.encodeToString(SecConfig.serializer(), c)).apply()
    }

    /** True when the SSID under test is visible in the latest scan. (visible?, capabilities) */
    fun scanInfo(ssid: String): Pair<Boolean, String> {
        link.requestScan()
        return runCatching {
            val res = wm.scanResults ?: emptyList()
            val hit = res.filter { it.SSID == ssid }.maxByOrNull { it.level }
            (hit != null) to (hit?.capabilities ?: "")
        }.getOrDefault(false to "")
    }

    /**
     * Start a run. [controlPassword] is the tester's one known-good password; pass "" to skip the control.
     * Returns an error message, or null when the run started.
     */
    fun start(config: SecConfig, controlPassword: String): String? {
        if (job?.isActive == true) return "A security test is already running"
        val cfg = config.sanitized()
        if (cfg.targetSsid.isBlank())
            return "Enter the lab SSID first. This test only ever runs against the one SSID you name — never a blind scan of every network."
        if (!link.isEnabled()) {
            if (!link.setEnabled(true)) return "Wi-Fi is OFF and Android refused to turn it on"
        }
        val useControl = cfg.useControl && controlPassword.isNotEmpty()
        _ui.value = SecUi(running = true, phase = "Starting", total = cfg.wrongPasswords.size + if (useControl) 1 else 0)
        job = scope.launch { execute(cfg, controlPassword.takeIf { useControl }) }
        return null
    }

    fun stop() {
        job?.cancel()
    }

    private fun phase(p: String) = _ui.update { it.copy(phase = p) }
    private fun log(s: String) = _ui.update { it.copy(live = (it.live + s).takeLast(60)) }

    private suspend fun execute(cfg: SecConfig, controlPassword: String?) {
        val runId = "SEC-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date()) +
            "-" + UUID.randomUUID().toString().take(4)
        var logs: LogCapture? = null
        var note = ""
        val attempts = ArrayList<SecAttempt>()
        var mode = SecMode.UNKNOWN
        var pmf = Pmf.UNKNOWN
        var caps = ""
        var bssid = cfg.targetBssid
        val startedAt = System.currentTimeMillis()
        try {
            // --- detect mode + PMF from the scan
            phase("Scanning for \"${cfg.targetSsid}\"")
            var visible = false
            repeat(6) {
                val (v, c) = scanInfo(cfg.targetSsid)
                if (v) { visible = true; caps = c }
                if (v) return@repeat
                delay(1500)
            }
            if (!visible) {
                note = "SSID \"${cfg.targetSsid}\" was not found in any scan. Make sure the lab ONT is on, in range, and the SSID is spelled exactly (Location must be ON for scans)."
                log(note)
            } else {
                val (m, p) = WifiSecurityAnalyzer.detectFromCapabilities(caps)
                mode = m; pmf = p
                log("Detected: ${mode.label} · PMF ${pmf.label}")
                log("Scan flags: $caps")
            }

            if (visible) {
                if (LogCapture.permitted(context)) {
                    val lc = LogCapture(File(dir, "$runId.log"))
                    if (lc.start()) logs = lc else note = "logcat could not be started"
                } else {
                    note = "READ_LOGS not granted — the exact 802.11 reject code can't be read, so some rejections may show as inconclusive. Grant once with: adb shell pm grant com.marquis.wifiheatmap android.permission.READ_LOGS"
                    log(note)
                }

                // --- wrong passwords (negative cases), then the control
                val plan = cfg.wrongPasswords.mapIndexed { i, pw -> Triple("Wrong #${i + 1}", pw, false) } +
                    (controlPassword?.let { listOf(Triple("Control (known-good)", it, true)) } ?: emptyList())

                for ((idx, item) in plan.withIndex()) {
                    if (!currentCoroutineContext().isActive) { note = "Stopped by user"; break }
                    val (label, pw, isControl) = item
                    _ui.update { it.copy(attemptIndex = idx + 1, phase = "Attempt ${idx + 1}/${plan.size}: $label") }
                    log("── $label ──")
                    val a = attempt(idx + 1, label, pw, isControl, cfg, bssid, logs)
                    attempts += a
                    log("${label}: ${if (a.connected) "CONNECTED" else "rejected"} · ${a.signature.label}")
                    _ui.update { st ->
                        st.copy(run = WifiSecurityAnalyzer.finalize(
                            SecRun(runId, "Android", device(), cfg.targetSsid, bssid, startedAt, 0, caps, mode, pmf, attempts.toList()),
                            cfg.requirePmf,
                        ))
                    }
                    if (idx < plan.lastIndex) delay(cfg.gapMs)
                }
            }
        } catch (e: CancellationException) {
            note = "Stopped by user"
        } catch (e: Exception) {
            note = "Error: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            withContext(NonCancellable) {
                logs?.stop()
                // restore: drop any temp config and let the phone rejoin its normal saved network
                runCatching { wm.reconnect() }
                val base = SecRun(
                    runId = runId, platform = "Android", device = device(), ssid = cfg.targetSsid, bssid = bssid,
                    startedAt = startedAt, endedAt = System.currentTimeMillis(),
                    capabilities = caps, detectedMode = mode, pmf = pmf, attempts = attempts.toList(), note = note,
                )
                val run = WifiSecurityAnalyzer.finalize(base, cfg.requirePmf)
                runCatching { File(dir, "$runId.json").writeText(Proto.json.encodeToString(SecRun.serializer(), run)) }
                _ui.update { it.copy(running = false, phase = phaseFor(run), run = run, message = note) }
            }
        }
    }

    private fun phaseFor(run: SecRun): String = when {
        run.note.contains("Stopped") -> "Stopped"
        run.attempts.isEmpty() -> "Could not run"
        else -> "Done · ${run.verdict}"
    }

    /** One connect attempt with one passphrase. Removes the temporary config afterwards. */
    private suspend fun attempt(
        index: Int, label: String, pass: String, isControl: Boolean,
        cfg: SecConfig, bssid: String, logs: LogCapture?,
    ): SecAttempt {
        val start = System.currentTimeMillis()
        logs?.mark("SEC attempt $index $label START")
        val conf = WifiConfiguration().apply {
            SSID = "\"${cfg.targetSsid}\""
            preSharedKey = "\"$pass\""
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
            status = WifiConfiguration.Status.ENABLED
            if (bssid.isNotBlank()) BSSID = bssid.lowercase(Locale.US)
        }
        val netId = runCatching { wm.addNetwork(conf) }.getOrDefault(-1)
        if (netId == -1) {
            return SecAttempt(index, label, isControl, expect(isControl), false, Signature.NO_ATTEMPT,
                elapsedMs = 0, logCause = "Android refused to add the test network (addNetwork returned -1).")
        }
        link.resetAuthErrors()
        var connected = false
        try {
            runCatching { wm.disconnect() }
            runCatching { wm.enableNetwork(netId, true) }
            runCatching { wm.reconnect() }
            val deadline = start + cfg.attemptTimeoutSec * 1000L
            var stableOk = 0
            var wasDown = false
            while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
                val info = link.info()
                val state = link.linkState(info)
                if (!state.connected) wasDown = true
                // Android can hide the network ID and SSID while the app is in the background. Then a link that came up after
                // the disconnect above counts: the test network is the only one enabled during an attempt.
                val hidden = info == null || info.networkId == -1 || link.cleanSsid(info.ssid).isBlank()
                val onTarget = if (hidden) wasDown else info!!.networkId == netId && link.cleanSsid(info.ssid) == cfg.targetSsid
                if (state.connected && onTarget) {
                    // require it to hold briefly so a momentary COMPLETED during the handshake isn't a false pass
                    stableOk++
                    if (stableOk >= 3 || !link.ipv4().isNullOrBlank()) { connected = true; break }
                } else {
                    stableOk = 0
                    // an auth failure (supplicant reported ERROR_AUTHENTICATING) is a fast wrong-key signal
                    if (link.authErrors > 0 && !isControl) { /* keep polling briefly to let the log line land */ }
                }
                delay(300)
            }
        } finally {
            runCatching { wm.disableNetwork(netId) }
            runCatching { wm.removeNetwork(netId) }
        }
        val elapsed = System.currentTimeMillis() - start
        logs?.mark("SEC attempt $index $label END ${if (connected) "CONNECTED" else "rejected"}")
        // give logd a moment, then decode the window for this attempt
        delay(1200)
        val lines = logs?.between(start - 300, System.currentTimeMillis()) ?: emptyList()
        var (sig, status, reason) = WifiSecurityAnalyzer.signatureOf(connected, lines)
        // fall back to the legacy supplicant auth-error broadcast when logcat was unavailable
        if (!connected && sig == Signature.NO_ATTEMPT && link.authErrors > 0) sig = Signature.HANDSHAKE_FAIL
        return SecAttempt(
            index = index, label = label, isControl = isControl, expect = expect(isControl),
            connected = connected, signature = sig, statusCode = status, reasonCode = reason,
            elapsedMs = elapsed, logLines = lines.takeLast(10),
            logCause = if (lines.isEmpty() && logs == null) "No logs captured (READ_LOGS not granted)." else "",
        )
    }

    private fun expect(isControl: Boolean) = if (isControl) Expect.CONNECT else Expect.REJECT

    private fun device(): String = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"

    /** Plain-text report for sharing. Never contains any password. */
    fun reportText(run: SecRun): String = buildString {
        appendLine("ONT Wi-Fi Security Validation — ${run.platform}")
        appendLine("SSID: ${run.ssid}${if (run.bssid.isNotBlank()) " (${run.bssid})" else ""}")
        appendLine("Device: ${run.device}")
        appendLine("Encryption: ${run.detectedMode.label} · PMF ${run.pmf.label}")
        if (run.capabilities.isNotBlank()) appendLine("Scan flags: ${run.capabilities}")
        appendLine()
        appendLine("VERDICT: ${run.verdict}")
        appendLine(run.verdictReason)
        if (run.note.isNotBlank()) appendLine("Note: ${run.note}")
        appendLine()
        appendLine("Anti-brute-force: ${if (run.lockout.observed) "rate-limiting observed" else "no rate-limiting"} (${run.lockout.confidence})")
        appendLine(run.lockout.detail)
        appendLine()
        appendLine("Attempts:")
        run.attempts.forEach { a ->
            appendLine("  [${a.verdict}] ${a.label}: ${if (a.connected) "CONNECTED" else "rejected"} — ${a.signature.label}" +
                (a.statusCode?.let { " (status $it)" } ?: "") + (a.reasonCode?.let { " (reason $it)" } ?: ""))
            if (a.detail.isNotBlank()) appendLine("      ${a.detail}")
        }
    }
}
