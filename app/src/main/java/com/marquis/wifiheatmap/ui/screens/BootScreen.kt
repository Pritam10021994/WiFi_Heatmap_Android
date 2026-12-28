package com.marquis.wifiheatmap.ui.screens

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.boot.BootRunInfo
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifiheatmap.cd.TestRuntime
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.SectionCard
import com.marquis.wifitest.protocol.Ux
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** Test Case 4 – ONT boot-up cycle on the phone (Wi-Fi client of the ONT). */
@Composable
fun BootScreen(vm: AppViewModel, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val rt = remember { TestRuntime.get(ctx) }
    val eng = rt.boot
    val ui by eng.ui.collectAsStateWithLifecycle()
    val runs by eng.runs.collectAsStateWithLifecycle()
    var cfg by remember { mutableStateOf(eng.config()) }
    var ontModel by remember { mutableStateOf(eng.ontModel()) }
    var ontFw by remember { mutableStateOf(eng.ontFirmware()) }
    var brief by remember { mutableStateOf(rt.link.brief()) }
    LaunchedEffect(Unit) { while (true) { brief = withContext(Dispatchers.IO) { rt.link.brief() }; delay(2000) } }

    // the phone must stay awake to notice the ONT coming back quickly
    val view = LocalView.current
    DisposableEffect(ui.running) { view.keepScreenOn = ui.running; onDispose { view.keepScreenOn = false } }

    Scaffold(containerColor = Brand.Bg, topBar = { AppBar("ONT boot-up cycle", "Test Case 4 · Wi-Fi client · IPv4 / IPv6 / Internet after ONT power-ON", onBack) }) { pad ->
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (ui.running || ui.done.isNotEmpty()) item { LiveBoot(ui, onStop = { eng.stop() }) }

            item {
                SectionCard(title = "HOW IT RUNS") {
                    listOf(
                        "1. Phone on the ONT Wi-Fi (laptop on Ethernet runs Run_Test4.bat at the same time).",
                        "2. Start here, then power the ONT OFF / run the PDU power script – the app never touches the ONT power and never logs in to the ONT.",
                        "3. ONT ON = the moment the phone rejoins the ONT Wi-Fi (T0). From T0: IPv4 + IPv6 from the ONT, ONT LAN reply, Internet IPv4 / IPv6 time, Android validation, then ${cfg.pingCount} pings to ${cfg.ipv4Target} and ${cfg.pingCount} to ${cfg.ipv6Target} (${cfg.pingIntervalMs} ms gap).",
                        "4. After the last iteration: CSV (same columns as the laptop) + PDF in Downloads/ONT_Heatmaps.",
                    ).forEach { Text(it, fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)) }
                    Text("Now: ${if (brief.connected) "${brief.ssid} · ${brief.band} ch${brief.channel} · ${brief.rssi} dBm · ${brief.ipv4} · gw ${brief.gateway}" else "Wi-Fi not connected (ONT off?)"}",
                        color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }

            if (!ui.running) item { PreflightCard(com.marquis.wifitest.protocol.Preflight.BOOT) }
            item {
                SectionCard(title = "SETTINGS") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IntField("Iterations (boot-ups)", cfg.iterations, Modifier.weight(1f), !ui.running) { cfg = cfg.copy(iterations = it.coerceIn(1, 1000)) }
                        IntField("Boot timeout (s)", cfg.bootTimeoutSec, Modifier.weight(1f), !ui.running) { cfg = cfg.copy(bootTimeoutSec = it.coerceIn(30, 1800)) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IntField("Pings per family", cfg.pingCount, Modifier.weight(1f), !ui.running) { cfg = cfg.copy(pingCount = it.coerceIn(1, 100)) }
                        IntField("Ping gap (ms)", cfg.pingIntervalMs, Modifier.weight(1f), !ui.running) { cfg = cfg.copy(pingIntervalMs = it.coerceIn(200, 5000)) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IntField("Settle before ping (s)", cfg.settleSec, Modifier.weight(1f), !ui.running) { cfg = cfg.copy(settleSec = it.coerceIn(0, 120)) }
                        IntField("Max ping loss (%)", cfg.maxPingLossPct, Modifier.weight(1f), !ui.running) { cfg = cfg.copy(maxPingLossPct = it.coerceIn(0, 99)) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(ontModel, { ontModel = it }, label = { Text("ONT model") }, singleLine = true, enabled = !ui.running, modifier = Modifier.weight(1f))
                        OutlinedTextField(ontFw, { ontFw = it }, label = { Text("ONT firmware") }, singleLine = true, enabled = !ui.running, modifier = Modifier.weight(1f))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("IPv6 mandatory", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("Off = a missing IPv6 is a warning, not a FAIL", color = Brand.Muted, fontSize = 12.sp)
                        }
                        Switch(!cfg.ipv6Optional, { cfg = cfg.copy(ipv6Optional = !it) }, enabled = !ui.running)
                    }
                    Text(if (LogCapture.permitted(ctx)) "✓ Wi-Fi log (logcat) on – lower-layer cause for failures"
                        else "Lower-layer cause needs the log grant (${LogCapture.GRANT_CMD}); everything else works without it.",
                        color = if (LogCapture.permitted(ctx)) Brand.Green else Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }

            item {
                Button(onClick = {
                    eng.saveOnt(ontModel.trim(), ontFw.trim())
                    if (eng.start(cfg, vm.user.value ?: "")) vm.toast("Test 4 started – now power-cycle the ONT (${cfg.iterations} boot-ups)")
                }, enabled = !ui.running, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)) {
                    Text(if (ui.running) "Running ${ui.iteration}/${ui.total}…" else "Start – capture ${cfg.iterations} ONT boot-ups", fontWeight = FontWeight.SemiBold)
                }
                Text("Keep this screen open (it stays awake) so the phone rejoins the ONT Wi-Fi as soon as it is back.", color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }

            if (runs.isNotEmpty()) item { Text("Results", fontWeight = FontWeight.SemiBold, fontSize = 16.sp) }
            items(runs, key = { it.runId }) { r -> BootRunCard(r, ctx, eng.files(r), onDelete = { eng.delete(r) }, toast = { vm.toast(it) }) }
        }
    }
}

@Composable
private fun LiveBoot(ui: com.marquis.wifiheatmap.boot.BootUi, onStop: () -> Unit) {
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Brand.SurfaceHi)) {
        Column(Modifier.padding(16.dp)) {
            var now by remember { mutableStateOf(System.currentTimeMillis()) }
            LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
            if (ui.running) {
                Text("● Boot-up ${ui.iteration}/${ui.total} · ${ui.passed} pass · ${ui.failed} fail", color = Brand.Red, fontWeight = FontWeight.Bold)
                Text(ui.phase, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
                Text("for ${Ux.dur(now - ui.since)}", color = Brand.Muted, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                ui.lines.forEach { Text(it, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
            } else Text(ui.phase, fontWeight = FontWeight.SemiBold)
            if (ui.done.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                ui.done.takeLast(10).reversed().forEach { Text(it, fontSize = 12.sp, color = if (it.contains("PASS")) Brand.Green else Brand.Red) }
            }
            if (ui.running) Button(onClick = onStop, colors = ButtonDefaults.buttonColors(containerColor = Brand.Red), modifier = Modifier.padding(top = 8.dp)) { Text("Stop & save") }
        }
    }
}

@Composable
private fun IntField(label: String, v: Int, modifier: Modifier, enabled: Boolean, onChange: (Int) -> Unit) {
    var t by remember(v) { mutableStateOf(v.toString()) }
    OutlinedTextField(t, { s -> t = s.filter { it.isDigit() }.take(5); t.toIntOrNull()?.let(onChange) }, label = { Text(label) }, singleLine = true, enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = modifier)
}

@Composable
private fun BootRunCard(r: BootRunInfo, ctx: Context, files: List<File>, onDelete: () -> Unit, toast: (String) -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(r.runId, fontWeight = FontWeight.SemiBold)
                Text("${Ux.date(r.startedAt)} · ${Ux.dur(r.endedAt - r.startedAt)} · ${r.stopped}", color = Brand.Muted, fontSize = 12.sp)
            }
            Chip("${r.passed}/${r.iterations} PASS", if (r.passed == r.iterations && r.iterations > 0) Brand.Green else Brand.Red)
        }
        Row {
            TextButton(onClick = {
                val pdf = files.firstOrNull { it.name.endsWith(".pdf") } ?: return@TextButton toast("No PDF")
                val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", pdf)
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { toast("No PDF viewer – use Share") }
            }) { Text("Open PDF") }
            TextButton(onClick = { Exporters.shareFiles(ctx, files, "Test 4 ${r.runId}") }) { Text("Share CSV + PDF") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { if (confirm) onDelete() else confirm = true }) { Text(if (confirm) "Confirm" else "Delete", color = Brand.Red) }
        }
    }
}
