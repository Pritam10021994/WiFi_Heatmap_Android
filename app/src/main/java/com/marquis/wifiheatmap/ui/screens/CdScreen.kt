@file:OptIn(ExperimentalMaterial3Api::class)

package com.marquis.wifiheatmap.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Description
import androidx.compose.foundation.text.selection.SelectionContainer
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifitest.protocol.CdReport
import com.marquis.wifitest.protocol.RootCauseAnalyzer
import com.marquis.wifitest.protocol.OntInfo
import com.marquis.wifitest.protocol.events
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.cd.TestRuntime
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifiheatmap.sync.SyncClient
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.Dot
import com.marquis.wifiheatmap.ui.KeyValue
import com.marquis.wifiheatmap.ui.SectionCard
import com.marquis.wifiheatmap.ui.rssiColor
import com.marquis.wifitest.protocol.CdConfig
import com.marquis.wifitest.protocol.Preflight
import com.marquis.wifitest.protocol.CdDiagnosis
import com.marquis.wifitest.protocol.CdExport
import com.marquis.wifitest.protocol.CdIteration
import com.marquis.wifitest.protocol.CdRun
import com.marquis.wifitest.protocol.PingStats
import com.marquis.wifitest.protocol.WifiBrief
import com.marquis.wifitest.protocol.summary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val hhmmss = SimpleDateFormat("HH:mm:ss", Locale.US)
private val dayTime = SimpleDateFormat("dd MMM, HH:mm", Locale.US)

private fun ms(v: Long?): String = when {
    v == null -> "—"
    v < 10_000 -> "%.2f s".format(Locale.US, v / 1000.0)
    else -> "%.1f s".format(Locale.US, v / 1000.0)
}

@Composable
fun CdScreen(vm: AppViewModel, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val rt = remember { TestRuntime.get(ctx) }
    val ui by rt.engine.ui.collectAsStateWithLifecycle()
    val slave by rt.slave.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var brief by remember { mutableStateOf(WifiBrief()) }
    LaunchedEffect(Unit) {
        while (true) {
            brief = withContext(Dispatchers.IO) { rt.engine.currentBrief() }
            delay(1000)
        }
    }
    var cfg by remember { mutableStateOf(rt.engine.loadConfig()) }
    var showPing by remember { mutableStateOf(false) }
    fun setCfg(c: CdConfig) { cfg = c; rt.engine.saveConfig(c) }
    var history by remember { mutableStateOf(rt.store.all()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(ui.run?.iterations?.size, ui.state) { history = withContext(Dispatchers.IO) { rt.store.all() } }

    val shown: CdRun? = when {
        ui.running -> ui.run
        selectedId != null -> history.firstOrNull { it.runId == selectedId }
        else -> ui.run ?: history.firstOrNull()
    }
    val busy = ui.running || ui.state.name == "WIFI_OFF_TIMER"
    KeepScreenOn(busy)
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(busy) { while (busy) { now = System.currentTimeMillis(); delay(250) } }

    fun baseName(run: CdRun) = "WiFi_ConnDisc_${run.deviceName.replace(Regex("[^A-Za-z0-9]+"), "-")}_${run.runId}"
    fun pdfOf(run: CdRun) = CdReport.pdf(listOf(run), "Wi-Fi Connect-Disconnect Test Report", "ONT WiFi Heatmap (tester)")

    fun export(run: CdRun, share: Boolean) {
        scope.launch {
            val name = baseName(run)
            val csv = CdExport.runCsv(run)
            if (share) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
                        val files = mutableListOf(
                            File(dir, "$name.csv").apply { writeText(csv) },
                            File(dir, "$name.pdf").apply { writeBytes(pdfOf(run)) },
                        )
                        rt.store.logFile(run.runId).takeIf { it.exists() && it.length() > 0 }
                            ?.let { lf -> files += File(dir, "$name.log").also { lf.copyTo(it, overwrite = true) } }
                        Exporters.shareFiles(ctx, files, "Wi-Fi connect-disconnect – ${run.runId}")
                    }
                }.onFailure { vm.toast("Share failed: ${it.message}") }
            } else {
                val saved = withContext(Dispatchers.IO) { Exporters.saveText(ctx, "$name.csv", "text/csv", csv) }
                vm.toast(saved?.let { "CSV saved to ${it.where}" } ?: "CSV export failed – use Share")
            }
        }
    }

    fun exportPdf(run: CdRun) {
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { pdfOf(run) }.getOrNull()?.let { b ->
                    Exporters.saveToDownloads(ctx, "${baseName(run)}.pdf", "application/pdf") { it.write(b) }
                }
            }
            vm.toast(saved?.let { "PDF report saved to ${it.where}" } ?: "PDF export failed – use Share")
        }
    }

    fun exportLog(run: CdRun) {
        scope.launch {
            val f = rt.store.logFile(run.runId)
            if (!f.exists() || f.length() == 0L) { vm.toast("No lower-layer log for this run – grant READ_LOGS first"); return@launch }
            val saved = withContext(Dispatchers.IO) {
                Exporters.saveToDownloads(ctx, "${baseName(run)}.log", "text/plain") { o -> f.inputStream().use { it.copyTo(o) } }
            }
            vm.toast(saved?.let { "Log saved to ${it.where}" } ?: "Log export failed – use Share")
        }
    }

    fun sync(run: CdRun) {
        if (vm.settings.scriptUrl.isBlank()) { vm.toast("Add the Apps Script URL in Settings first"); return }
        scope.launch {
            val (pdf, log) = withContext(Dispatchers.IO) {
                runCatching { pdfOf(run) }.getOrNull() to
                    rt.store.logFile(run.runId).takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() }
            }
            val r = SyncClient(vm.settings.scriptUrl, vm.settings.apiKey).syncCdRun(run, pdf, log)
            if (r.ok) {
                withContext(Dispatchers.IO) { rt.store.save(run.copy(synced = true)) }
                history = withContext(Dispatchers.IO) { rt.store.all() }
            }
            vm.toast(if (r.ok) "Synced ${run.runId} → CD_Runs / CD_Iterations (+ PDF & log on Drive)" else "Sync failed: ${r.message}")
        }
    }

    var ont by remember { mutableStateOf(rt.engine.loadOnt()) }
    fun setOnt(o: OntInfo) { ont = o; rt.engine.saveOnt(o) }
    var logsOk by remember { mutableStateOf(LogCapture.permitted(ctx)) }
    LaunchedEffect(Unit) { while (true) { logsOk = LogCapture.permitted(ctx); delay(3000) } }

    if (showPing) PingSettingsDialog(cfg, enabled = !busy, onChange = { setCfg(it) }, onDismiss = { showPing = false })

    Scaffold(containerColor = Brand.Bg, topBar = { AppBar("Connect–Disconnect", "Test Case 3 · Wi-Fi auto-reconnect + IPv4/IPv6 ping", onBack) }) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---------------------------------------------------------------- Step 1
            item {
                SectionCard(title = "STEP 1 · CURRENT CONNECTION") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Dot(if (brief.connected) Brand.Green else Brand.Red)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when {
                                !brief.wifiEnabled -> "Wi-Fi is OFF"
                                !brief.connected -> "Not connected"
                                else -> brief.ssid.ifBlank { "<SSID hidden – enable Location>" }
                            },
                            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        if (brief.connected) Text("${brief.rssi} dBm", color = rssiColor(brief.rssi.toDouble()), fontWeight = FontWeight.Bold)
                    }
                    if (brief.connected) {
                        Spacer(Modifier.height(6.dp))
                        KeyValue("WLAN technology", "${brief.band} · Ch ${brief.channel} · ${brief.frequencyMhz} MHz")
                        KeyValue("Standard", brief.standard)
                        KeyValue("AP BSSID", brief.bssid)
                        KeyValue("Client MAC (seen by ONT)", brief.clientMac)
                        KeyValue("Link speed", "${brief.linkMbps} Mbps (Tx ${brief.txMbps} / Rx ${brief.rxMbps})")
                        KeyValue("IPv4 / gateway", "${brief.ipv4.ifBlank { "—" }} / ${brief.gateway.ifBlank { "—" }}")
                        KeyValue("IPv6 (global)", CdDiagnosis.globalIpv6(brief.ipv6).firstOrNull() ?: "none")
                        KeyValue("DNS", brief.dns.joinToString(", "))
                        KeyValue("Internet (Android validated)", if (brief.validated) "Yes" else "No")
                    }
                }
            }

            if (!busy) item { PreflightCard(Preflight.CONNECT) }
            // ---------------------------------------------------------------- config
            item {
                SectionCard(title = "TEST SETTINGS (EDITABLE)") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Wi-Fi OFF (s)", cfg.offSeconds, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(offSeconds = it)) }
                        NumField("Iterations (0=∞)", cfg.iterations, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(iterations = it)) }
                        NumField("Gap (s)", cfg.gapSeconds, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(gapSeconds = it)) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Connect timeout (s)", cfg.connectTimeoutSec, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(connectTimeoutSec = it)) }
                        NumField("IP timeout (s)", cfg.ipTimeoutSec, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(ipTimeoutSec = it)) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Wait before ping (s)", cfg.prePingDelaySec, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(prePingDelaySec = it)) }
                        NumField("IPv4→IPv6 ping gap (s)", cfg.pingGapSec, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(pingGapSec = it)) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Max ping loss (%)", cfg.maxPingLossPct, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(maxPingLossPct = it.coerceIn(0, 99))) }
                        NumField("Stop after fails (0=off)", cfg.stopAfterFails, !busy, Modifier.weight(1f)) { setCfg(cfg.copy(stopAfterFails = it)) }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { showPing = true }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp)) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("Ping settings ›", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(
                                "${listOfNotNull(cfg.ipv4Target.takeIf { cfg.pingV4 }, cfg.ipv6Target.takeIf { cfg.pingV6 }).joinToString(" → ")} · ${cfg.pingDescribe()}",
                                color = Brand.Muted, fontSize = 12.sp,
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("IPv6 mandatory for PASS", fontSize = 14.sp)
                            Text("Off = missing IPv6 is only a warning", color = Brand.Muted, fontSize = 12.sp)
                        }
                        Switch(cfg.requireIpv6, { setCfg(cfg.copy(requireIpv6 = it)) }, enabled = !busy)
                    }
                }
            }

            item {
                SectionCard(title = "ONT DETAILS (GO INTO CSV / PDF / SHEET)") {
                    OutlinedTextField(ont.model, { setOnt(ont.copy(model = it)) }, label = { Text("ONT model") },
                        singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(ont.firmware, { setOnt(ont.copy(firmware = it)) }, label = { Text("ONT firmware") },
                            singleLine = true, enabled = !busy, modifier = Modifier.weight(1f))
                        OutlinedTextField(ont.serial, { setOnt(ont.copy(serial = it)) }, label = { Text("Serial (optional)") },
                            singleLine = true, enabled = !busy, modifier = Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Dot(if (logsOk) Brand.Green else Brand.Amber)
                        Spacer(Modifier.width(8.dp))
                        Text(if (logsOk) "Lower-layer log capture: ON" else "Lower-layer log capture: OFF", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }
                    Text(
                        if (logsOk) "wpa_supplicant / Wi-Fi / DHCP / NetworkMonitor lines are saved per run (.log) and the exact cause is added to failed iterations."
                        else "To get the exact 802.11 / DHCP cause for failures, connect the phone to a PC once and run:",
                        color = Brand.Muted, fontSize = 12.sp,
                    )
                    if (!logsOk) {
                        SelectionContainer {
                            Text(LogCapture.GRANT_CMD, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Brand.Cyan,
                                modifier = Modifier.padding(top = 4.dp).fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFF0A0F1C)).padding(8.dp))
                        }
                        Text("Then restart the app. (Developer options → Wi-Fi verbose logging gives even more detail.)", color = Brand.Muted, fontSize = 11.sp)
                    }
                }
            }

            // ---------------------------------------------------------------- run control
            item {
                Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Brand.SurfaceHi)) {
                    Column(Modifier.padding(16.dp)) {
                        if (busy) {
                            val left = if (ui.phaseEndsAt > 0) ((ui.phaseEndsAt - now) / 1000.0).coerceAtLeast(0.0) else null
                            Text(
                                if (ui.state.name == "WIFI_OFF_TIMER") "Remote Wi-Fi OFF timer"
                                else "Iteration ${ui.iteration}${if (ui.total > 0) " / ${ui.total}" else " (until stopped)"}",
                                fontWeight = FontWeight.Bold, fontSize = 18.sp,
                            )
                            Text(ui.phase + (left?.let { " · %.0f s left".format(Locale.US, it) } ?: " · ${(now - ui.phaseStartedAt) / 1000}s"),
                                color = Brand.Cyan, fontSize = 13.sp)
                            if (ui.total > 0) {
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(
                                    progress = { ((ui.iteration - 1).coerceAtLeast(0)) / ui.total.toFloat() },
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                                    color = Brand.Green, trackColor = Brand.Outline,
                                )
                            }
                            if (ui.live.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF0A0F1C)).padding(10.dp)) {
                                    ui.live.takeLast(10).forEach { e ->
                                        Text("+%.2fs  %s".format(Locale.US, e.tMs / 1000.0, e.event), fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp, color = eventColor(e.event), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Button(
                                onClick = { rt.engine.stop() }, enabled = ui.state.name != "STOPPING" && ui.state.name != "WIFI_OFF_TIMER",
                                modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Brand.Red),
                            ) { Icon(Icons.Rounded.Stop, null); Spacer(Modifier.width(6.dp)); Text("Stop test", fontWeight = FontWeight.SemiBold) }
                        } else {
                            Text("Step 2 → 5 per iteration", fontWeight = FontWeight.Bold)
                            Text(
                                "Wi-Fi OFF ${cfg.offSeconds}s → ON → auto-connect to \"${brief.ssid.ifBlank { "current SSID" }}\" → IPv4 + IPv6 → wait ${cfg.prePingDelaySec}s → ${cfg.pingType} ping ${listOfNotNull(cfg.ipv4Target.takeIf { cfg.pingV4 }, cfg.ipv6Target.takeIf { cfg.pingV6 }).joinToString(" → gap ${cfg.pingGapSec}s → ")}",
                                color = Brand.Muted, fontSize = 13.sp,
                            )
                            if (ui.message.isNotBlank()) Text(ui.message, color = Brand.Amber, fontSize = 12.sp)
                            Spacer(Modifier.height(10.dp))
                            Button(
                                onClick = {
                                    val err = rt.engine.start(cfg, tester = vm.user.value ?: "", ont = ont)
                                    if (err != null) vm.toast(err) else selectedId = null
                                },
                                enabled = brief.connected,
                                modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Brand.Green),
                            ) { Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Start test", fontWeight = FontWeight.SemiBold) }
                            Text("Phone stays awake and the test continues in the background (notification).", color = Brand.Muted, fontSize = 11.sp,
                                modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
            }

            // ---------------------------------------------------------------- summary of shown run
            shown?.let { run ->
                item { RunSummaryCard(run, onCsv = { export(run, false) }, onPdf = { exportPdf(run) }, onLog = { exportLog(run) }, onShare = { export(run, true) }, onSync = { sync(run) }) }
                items(run.iterations.reversed(), key = { "${run.runId}-${it.index}" }) { itn -> IterationCard(itn) }
            }

            // ---------------------------------------------------------------- slave mode
            item {
                SectionCard(title = "REMOTE CONTROL · SLAVE MODE") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.SettingsRemote, null, tint = Brand.Cyan)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Controlled by Master app", fontWeight = FontWeight.SemiBold)
                            Text("Master on the same ONT sends timers, start/stop and Wi-Fi OFF commands", color = Brand.Muted, fontSize = 12.sp)
                        }
                        Switch(slave.enabled, { rt.slave.setEnabled(it) })
                    }
                    var name by remember { mutableStateOf(vm.settings.deviceName) }
                    var host by remember { mutableStateOf(vm.settings.masterHost) }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(name, { name = it; vm.settings.deviceName = it }, label = { Text("Device name on Master (blank = model)") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(host, { host = it; vm.settings.masterHost = it }, label = { Text("Master IP (blank = auto-discover)") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (slave.enabled) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Dot(if (slave.connected) Brand.Green else Brand.Amber)
                            Spacer(Modifier.width(8.dp))
                            Text(slave.status, fontSize = 13.sp)
                        }
                        if (slave.masterName.isNotBlank()) KeyValue("Master", "${slave.masterName} (${slave.masterHost})")
                        KeyValue("Device ID", vm.settings.deviceId)
                        if (slave.pending > 0) KeyValue("Results waiting to upload", "${slave.pending}")
                        if (slave.lastCommand.isNotBlank()) KeyValue("Last command", slave.lastCommand)
                    }
                }
            }

            // ---------------------------------------------------------------- history
            if (history.isNotEmpty()) {
                item { Text("History", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp)) }
                items(history.take(30), key = { "h-" + it.runId }) { r ->
                    val s = r.summary()
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable(enabled = !ui.running) { selectedId = r.runId },
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = if (shown?.runId == r.runId) Brand.SurfaceHi else Brand.Surface),
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("${dayTime.format(Date(r.startedAt))} · ${r.baseline.ssid} (${r.baseline.band})", fontWeight = FontWeight.Medium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${s.passed}/${s.done} pass · ${s.successPct}% · ${r.source}${if (r.synced) " · synced" else ""}",
                                    color = Brand.Muted, fontSize = 12.sp)
                            }
                            IconButton(onClick = { rt.store.delete(r.runId); history = rt.store.all(); if (selectedId == r.runId) selectedId = null },
                                enabled = !(ui.running && ui.runId == r.runId)) {
                                Icon(Icons.Rounded.DeleteOutline, "Delete", tint = Brand.Muted)
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

private fun eventColor(e: String): Color = when {
    e.startsWith("FAIL") -> Brand.Red
    e.startsWith("WARN") -> Brand.Amber
    e == "PASS" -> Brand.Green
    e.startsWith("IPv4") || e.startsWith("IPv6") || e.startsWith("Associated") || e.startsWith("Android VALIDATED") -> Brand.Cyan
    else -> Color(0xFFCBD5E1)
}

@Composable
private fun NumField(label: String, value: Int, enabled: Boolean, modifier: Modifier, onChange: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { v ->
            text = v.filter { it.isDigit() }.take(6)
            text.toIntOrNull()?.let(onChange)
        },
        label = { Text(label, fontSize = 11.sp, maxLines = 1) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}

@Composable
private fun RunSummaryCard(run: CdRun, onCsv: () -> Unit, onPdf: () -> Unit, onLog: () -> Unit, onShare: () -> Unit, onSync: () -> Unit) {
    val s = run.summary()
    val e = run.iterations.events(run.config.maxPingLossPct)
    SectionCard(title = "RESULT · ${run.runId}") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("Pass", "${s.passed}/${s.done}", Brand.Green, Modifier.weight(1f))
            Stat("Success", "${s.successPct}%", if (s.successPct >= 95) Brand.Green else if (s.successPct >= 80) Brand.Amber else Brand.Red, Modifier.weight(1f))
            Stat("Auto-connect", ms(s.avgConnectMs), Brand.Cyan, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("IPv4 after ON", ms(s.avgIpv4Ms), Brand.Cyan, Modifier.weight(1f))
            Stat("IPv6 after ON", ms(s.avgIpv6Ms), Brand.Cyan, Modifier.weight(1f))
            Stat("Ping v4 / v6", "${s.avgPing4Ms?.let { "%.0f".format(Locale.US, it) } ?: "—"} / ${s.avgPing6Ms?.let { "%.0f".format(Locale.US, it) } ?: "—"} ms",
                Brand.Cyan, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        RootCauseAnalyzer.findings(run).filter { it.code.startsWith("RC-") }.take(3).forEach { f ->
            KeyValue("Root cause ${f.code.removePrefix("RC-")}", "${f.title} · ${f.count}/${f.of} ${f.pattern}")
        }
        KeyValue("Iterations performed", "${e.iterations}")
        KeyValue("IPv4 address pass/fail", e.ipv4.text())
        KeyValue("IPv4 ping pass/fail", e.ping4.text())
        KeyValue("IPv6 address pass/fail", e.ipv6.text())
        KeyValue("IPv6 ping pass/fail", e.ping6.text())
        KeyValue("Device", "${run.deviceName} · ${run.deviceModel} · Android ${run.android}")
        if (run.ont.model.isNotBlank()) KeyValue("ONT", listOf(run.ont.model, run.ont.firmware, run.ont.serial).filter { it.isNotBlank() }.joinToString(" · "))
        if (run.logCapture.isNotBlank()) KeyValue("Lower-layer logs", run.logCapture)
        KeyValue("SSID / band", "${run.baseline.ssid} · ${run.baseline.band} Ch ${run.baseline.channel}")
        KeyValue("Auto-connect min / max", "${ms(s.minConnectMs)} / ${ms(s.maxConnectMs)}")
        KeyValue("Ping loss v4 / v6", "${s.ping4LossPct ?: "—"}% / ${s.ping6LossPct ?: "—"}%")
        KeyValue("Config", run.config.describe())
        if (run.stoppedReason.isNotBlank()) KeyValue("Status", run.stoppedReason)
        if (s.topReason.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text("Most common failure: ${s.topReason}", color = Brand.Red, fontSize = 12.sp)
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = onCsv, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.GridOn, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("CSV")
            }
            FilledTonalButton(onClick = onPdf, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.PictureAsPdf, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("PDF")
            }
            FilledTonalButton(onClick = onLog, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.Description, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Log")
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = onShare, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Share all")
            }
            FilledTonalButton(onClick = onSync, enabled = run.endedAt > 0, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.CloudUpload, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(if (run.synced) "Re-sync" else "Sync")
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String, color: Color, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(14.dp)).background(Brand.SurfaceHi).padding(10.dp)) {
        Text(value, color = color, fontWeight = FontWeight.Black, fontSize = 15.sp, maxLines = 1)
        Text(label, color = Brand.Muted, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun IterationCard(itn: CdIteration) {
    var open by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth().clickable { open = !open },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Brand.Surface),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background((if (itn.passed) Brand.Green else Brand.Red).copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center,
                ) { Text("${itn.index}", fontWeight = FontWeight.Black, color = if (itn.passed) Brand.Green else Brand.Red) }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (itn.passed) "PASS" else "FAIL · ${itn.failStage.label}", fontWeight = FontWeight.Bold,
                        color = if (itn.passed) Brand.Green else Brand.Red)
                    Text("${hhmmss.format(Date(itn.startedAt))} · ${itn.link.ssid.ifBlank { "—" }} ${if (itn.link.rssi != 0) "${itn.link.rssi} dBm" else ""}",
                        color = Brand.Muted, fontSize = 12.sp)
                }
                Icon(if (itn.passed) Icons.Rounded.PlayArrow else Icons.Rounded.WifiOff, null, tint = Brand.Muted, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("connect ${ms(itn.connectMs)}", Brand.Cyan)
                Chip("v4 ${ms(itn.ipv4Ms)}", if (itn.ipv4Ms != null) Brand.Cyan else Brand.Red)
                Chip("v6 ${ms(itn.ipv6Ms)}", if (itn.ipv6Ms != null) Brand.Cyan else Brand.Amber)
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PingChip("ping4", itn.ping4)
                PingChip("ping6", itn.ping6)
            }
            if (itn.reason.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text("Reason: ${itn.reason}", color = Brand.Red, fontSize = 12.sp)
            }
            itn.rootCause?.let { rc ->
                Text("Root cause ${rc.code.removePrefix("RC-")}: ${rc.title}", color = Brand.Red, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                Text("${rc.owner} · ${rc.confidence} confidence – ${rc.fix}", color = Brand.Muted, fontSize = 11.sp)
            }
            if (itn.logCause.isNotBlank()) {
                Text("Lower-layer: ${itn.logCause}", color = Brand.Amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            itn.warnings.forEach { w -> Text("⚠ $w", color = Brand.Amber, fontSize = 11.sp) }
            AnimatedVisibility(open) {
                Column(Modifier.padding(top = 8.dp)) {
                    HorizontalDivider(color = Brand.Outline)
                    Spacer(Modifier.height(6.dp))
                    KeyValue("OFF confirm / held", "${ms(itn.offConfirmMs)} / ${ms(itn.offHeldMs)}")
                    KeyValue("Radio ON", ms(itn.radioOnMs))
                    KeyValue("IPv4 after association", ms(itn.ipv4AfterAssocMs))
                    KeyValue("IPv6 after association", ms(itn.ipv6AfterAssocMs))
                    KeyValue("Internet validated (Android)", ms(itn.validatedMs))
                    if (itn.logLines.isNotEmpty()) {
                        Text("Lower-layer log evidence", color = Brand.Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFF0A0F1C)).padding(8.dp)) {
                            itn.logLines.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 9.sp, color = Brand.Muted) }
                        }
                    }
                    KeyValue("IPv4", itn.link.ipv4)
                    KeyValue("IPv6", CdDiagnosis.globalIpv6(itn.link.ipv6).joinToString(" "))
                    KeyValue("BSSID / Ch", "${itn.link.bssid} / ${itn.link.channel}")
                    KeyValue("DHCP server / lease", "${itn.dhcpServer.ifBlank { "—" }} / ${if (itn.leaseSec > 0) "${itn.leaseSec}s" else "—"}")
                    itn.ping4?.let { p -> KeyValue("Ping4 ${p.target}", pingText(p)) }
                    itn.ping6?.let { p -> KeyValue("Ping6 ${p.target}", pingText(p)) }
                    Spacer(Modifier.height(6.dp))
                    itn.timeline.forEach { e ->
                        Text("+%.2fs  %s".format(Locale.US, e.tMs / 1000.0, e.event), fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = eventColor(e.event))
                    }
                }
            }
        }
    }
}

private fun pingText(p: PingStats): String =
    "${p.received}/${p.sent} · avg ${p.avgMs ?: "—"} ms · first reply ${p.firstReplyMs?.let { "$it ms" } ?: "—"} · total ${p.totalMs} ms"

@Composable
private fun PingChip(label: String, p: PingStats?) {
    when {
        p == null -> Chip("$label skipped", Brand.Muted)
        p.received == 0 -> Chip("$label 0/${p.sent}", Brand.Red)
        else -> Chip("$label ${p.avgMs?.let { "%.0f".format(Locale.US, it) } ?: "—"} ms · ${p.received}/${p.sent}",
            if (p.received == p.sent) Brand.Green else Brand.Amber)
    }
}
