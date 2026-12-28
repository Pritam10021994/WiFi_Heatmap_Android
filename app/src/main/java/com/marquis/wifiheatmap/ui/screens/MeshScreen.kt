package com.marquis.wifiheatmap.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifiheatmap.cd.TestRuntime
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifiheatmap.mesh.MeshLive
import com.marquis.wifiheatmap.mesh.MeshRunInfo
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.SectionCard
import com.marquis.wifitest.protocol.MeshConfig
import com.marquis.wifitest.protocol.MeshKpi
import com.marquis.wifitest.protocol.PingKpi
import com.marquis.wifitest.protocol.RssiZone
import com.marquis.wifitest.protocol.Ux
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val DUMP_GRANT = "adb shell pm grant com.marquis.wifiheatmap android.permission.DUMP"

/** Web-GUI zone colours (blue / green / yellow / red). */
internal fun zoneColor(z: RssiZone): Color = when (z) {
    RssiZone.GOOD -> Color(0xFF3B82F6); RssiZone.MODERATE -> Color(0xFF10B981); RssiZone.POOR -> Color(0xFFFACC15); RssiZone.BAD -> Color(0xFFEF4444); RssiZone.NONE -> Brand.Muted
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MeshScreen(vm: AppViewModel, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val rt = remember { TestRuntime.get(ctx) }
    val eng = rt.mesh
    val live by eng.live.collectAsStateWithLifecycle()
    KeepScreenOn(live.running)
    val runs by eng.runs.collectAsStateWithLifecycle()
    val clip = LocalClipboardManager.current
    fun copy(s: String) { clip.setText(AnnotatedString(s)); vm.toast("Copied") }

    var cfg by remember { mutableStateOf(eng.config()) }
    fun setCfg(c: MeshConfig) { cfg = c; eng.saveConfig(c) }
    var labels by remember { mutableStateOf(rt.ux.labels()) }
    var logOk by remember { mutableStateOf(eng.logcatPermitted()) }
    var dumpOk by remember { mutableStateOf(eng.dumpPermitted()) }
    var brief by remember { mutableStateOf(rt.link.brief()) }
    LaunchedEffect(Unit) {
        while (true) {
            logOk = eng.logcatPermitted(); dumpOk = eng.dumpPermitted()
            brief = withContext(Dispatchers.IO) { rt.link.brief() }
            delay(1500)
        }
    }

    Scaffold(containerColor = Brand.Bg, topBar = { AppBar("Mesh live monitor", "Test6_Mesh_Live · topology, steering, browsing / VoIP / video KPIs", onBack) }) { pad ->
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (live.running) item { MeshLiveCard(live, cfg, onMark = { eng.mark() }, onStop = { eng.stop("Stopped in the app") { i -> i?.let { vm.toast("Saved: ${it.verdict} – PDF + CSV in Download") } } }) }

            if (!live.running) item { PreflightCard(com.marquis.wifitest.protocol.Preflight.MESH) }
            // ------------------------------------------------------------ STEP 1 – topology + hub
            item {
                SectionCard(title = "STEP 1 · TOPOLOGY & LAB PC HUB") {
                    Text("Topology built in the lab (the hub on the PC detects the real tree and reports every change).", color = Brand.Muted, fontSize = 12.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Star", "Daisy", "Hybrid").forEach { t ->
                            val sel = cfg.topology == t
                            OutlinedButton(onClick = { setCfg(cfg.copy(topology = t)) }, enabled = !live.running,
                                colors = ButtonDefaults.outlinedButtonColors(containerColor = if (sel) Brand.Primary.copy(alpha = 0.2f) else Color.Transparent)) { Text(t) }
                        }
                    }
                    OutlinedTextField(cfg.hubUrl, { setCfg(cfg.copy(hubUrl = it.trim())) }, label = { Text("Hub URL, e.g. http://192.168.1.50:8080 (blank = phone only)") },
                        singleLine = true, enabled = !live.running, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(cfg.phoneName, { setCfg(cfg.copy(phoneName = it)) }, label = { Text("Name on the map (blank = phone model)") },
                        singleLine = true, enabled = !live.running, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                    Text("Run tools/mesh_monitor/mesh_hub.py on the laptop on the ONT LAN, then open its address in a browser: live topology, RSSI rings, every client, " +
                        "and node logs (ONT / M1 / M2 / M3) captured at the moment of each failure this phone reports.", color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }

            // ------------------------------------------------------------ STEP 2 – AP names
            item {
                ApNamesCard(ctx, brief.ssid, brief.bssid, labels, enabled = !live.running, title = "STEP 2 · NAME THE UNITS (ONT / M1 / M2 / M3)") { m ->
                    labels = m; rt.ux.saveLabels(m); vm.toast("Unit names saved (shared with Test 5)")
                }
            }

            // ------------------------------------------------------------ STEP 3 – KPIs & failure rules
            item {
                SectionCard(title = "STEP 3 · KPIs & FAILURE RULES") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Ping fail > s", cfg.pingFailSec, Modifier.weight(1f)) { setCfg(cfg.copy(pingFailSec = it.coerceIn(2, 600))) }
                        NumField("Buffering > ms", cfg.stallFailMs, Modifier.weight(1f)) { setCfg(cfg.copy(stallFailMs = it.coerceIn(200, 60000))) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Gateway ping ms", cfg.gatewayProbeMs, Modifier.weight(1f)) { setCfg(cfg.copy(gatewayProbeMs = it.coerceIn(100, 5000))) }
                        NumField("Internet ping ms", cfg.internetProbeMs, Modifier.weight(1f)) { setCfg(cfg.copy(internetProbeMs = it.coerceIn(200, 5000))) }
                    }
                    OutlinedTextField(cfg.gatewayTarget, { setCfg(cfg.copy(gatewayTarget = it.trim())) }, label = { Text("Gateway target (blank = ONT ${brief.gateway})") },
                        singleLine = true, enabled = !live.running, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(cfg.internetTarget, { setCfg(cfg.copy(internetTarget = it.trim())) }, label = { Text("Internet target") },
                        singleLine = true, enabled = !live.running, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Brand.Outline)
                    ToggleRow("Video streaming emulation", "${cfg.videoKbps / 1000.0} Mb/s stream in ${cfg.videoSegmentSec} s segments, ${cfg.videoBufferSec} s buffer. Buffering > ${cfg.stallFailMs} ms = failure.", cfg.video, enabled = !live.running) {
                        setCfg(cfg.copy(video = it))
                    }
                    if (cfg.video) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NumField("Stream kb/s", cfg.videoKbps, Modifier.weight(1f)) { setCfg(cfg.copy(videoKbps = it.coerceIn(300, 50000))) }
                            NumField("Buffer s", cfg.videoBufferSec, Modifier.weight(1f)) { setCfg(cfg.copy(videoBufferSec = it.coerceIn(4, 60))) }
                        }
                        OutlinedTextField(cfg.videoUrl, { setCfg(cfg.copy(videoUrl = it.trim())) },
                            label = { Text("Video source (blank = Ookla server; hub: http://PC:8080/video?bytes={bytes})") }, singleLine = true, enabled = !live.running,
                            modifier = Modifier.fillMaxWidth())
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                        NumField("Speed burst every min (0 off)", cfg.burstEveryMin, Modifier.weight(1f)) { setCfg(cfg.copy(burstEveryMin = it.coerceIn(0, 240))) }
                        NumField("Burst s", cfg.burstSec, Modifier.weight(1f)) { setCfg(cfg.copy(burstSec = it.coerceIn(3, 30))) }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Brand.Outline)
                    Text("RSSI zones (same rings as the web map)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Blue ≥", -cfg.good, Modifier.weight(1f)) { setCfg(cfg.copy(good = -it)) }
                        NumField("Green ≥", -cfg.moderate, Modifier.weight(1f)) { setCfg(cfg.copy(moderate = -it)) }
                        NumField("Yellow ≥", -cfg.poor, Modifier.weight(1f)) { setCfg(cfg.copy(poor = -it)) }
                    }
                    Text("Enter dBm without the minus sign. Blue ≥ ${cfg.good} · Green ≥ ${cfg.moderate} · Yellow ≥ ${cfg.poor} · Red below ${cfg.poor}.", color = Brand.Muted, fontSize = 12.sp)
                }
            }

            // ------------------------------------------------------------ STEP 4 – logs
            item {
                SectionCard(title = "STEP 4 · PHONE LOGS PER FAILURE") {
                    Text("Every Wi-Fi disconnect, ping outage > ${cfg.pingFailSec} s, buffering > ${cfg.stallFailMs / 1000.0} s, band steer and AP steer gets its own folder: " +
                        "logcat ${cfg.logBeforeSec} s before to ${cfg.logAfterSec} s after, samples.csv, probes.csv, dumpsys wifi and event.json. It is also sent to the hub.",
                        color = Brand.Muted, fontSize = 12.sp)
                    ToggleRow("Device Wi-Fi log (logcat)", if (logOk) "Ready" else "Needs a one-time grant from a PC", cfg.logcat, enabled = !live.running) { setCfg(cfg.copy(logcat = it)) }
                    if (!logOk) CmdRow(LogCapture.GRANT_CMD) { copy(it) }
                    Text(if (dumpOk) "✓ dumpsys wifi per event" else "Optional: dumpsys wifi per event after this grant:", fontSize = 12.sp, color = if (dumpOk) Brand.Green else Brand.Muted)
                    if (!dumpOk) CmdRow(DUMP_GRANT) { copy(it) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Log before s", cfg.logBeforeSec, Modifier.weight(1f)) { setCfg(cfg.copy(logBeforeSec = it.coerceIn(5, 600))) }
                        NumField("Log after s", cfg.logAfterSec, Modifier.weight(1f)) { setCfg(cfg.copy(logAfterSec = it.coerceIn(5, 300))) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("For more roam / BTM detail: Developer options → Enable Wi-Fi verbose logging.", color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }) { Text("Open") }
                    }
                }
            }

            item {
                Button(onClick = { if (eng.start(cfg, vm.user.value ?: "")) vm.toast("Test 6 running – keep the phone in use, walk between ONT and mesh units") },
                    enabled = !live.running, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)) {
                    Text(if (live.running) "Monitoring ${live.runId}…" else "Start mesh live monitor (${cfg.topology})", fontWeight = FontWeight.SemiBold)
                }
                Text("Runs in the background until you stop it (hours are fine). Each test phone runs it at the same time; the hub shows them all on one map.",
                    color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }

            if (runs.isNotEmpty()) item { Text("Results", fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.padding(top = 4.dp)) }
            items(runs, key = { it.runId }) { r ->
                MeshRunCard(r,
                    onOpen = { openPdf(ctx, eng.files(r)) { vm.toast(it) } },
                    onShare = { Exporters.shareFiles(ctx, eng.files(r), "Test6 ${r.topology} ${r.verdict}") },
                    onDelete = { eng.delete(r) })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MeshLiveCard(l: MeshLive, cfg: MeshConfig, onMark: () -> Unit, onStop: () -> Unit) {
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Brand.SurfaceHi)) {
        Column(Modifier.padding(16.dp)) {
            var now by remember { mutableStateOf(System.currentTimeMillis()) }
            LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("● LIVE ${Ux.dur(now - l.startedAt)} · ${cfg.topology}", color = Brand.Red, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                when (l.hubOk) {
                    true -> Chip("hub ✓", Brand.Green)
                    false -> Chip("hub ✗", Brand.Red)
                    null -> Chip("phone only", Brand.Muted)
                }
            }
            val s = l.sample
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(50)).border(5.dp, zoneColor(l.zone), RoundedCornerShape(50)), contentAlignment = Alignment.Center) {
                    Text(if (s?.connected == true) "${s.rssi}" else "–", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(if (s?.connected == true) "${l.node.ifBlank { "Connected (AP hidden)" }} · ${Ux.shortBand(Ux.bandOf(s.freq))} ch${s.channel}" else "Wi-Fi disconnected", fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    Text(if (s?.connected == true) "${l.zone.label} zone · link ${s.txMbps}/${s.rxMbps} Mb/s · ↓${s.rxKbps / 1000.0} ↑${s.txKbps / 1000.0} Mb/s" else "",
                        color = Brand.Muted, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(8.dp))
            KpiLine("Gateway", l.gateway)
            KpiLine("Internet", l.internet)
            val v = l.video
            if (cfg.video) Text(
                if (l.bursting) "Video paused (speed burst running)" else
                    "Video ${if (v.playing) "▶ playing" else "⏸ buffering"} · buffer ${"%.1f".format(v.bufferMs / 1000.0)} s · stalls ${v.stalls} (${v.longStalls} > ${cfg.stallFailMs / 1000.0} s)",
                fontSize = 13.sp, color = if (v.playing || l.bursting) Color.Unspecified else Brand.Amber)
            l.lastBurstMbps?.let { Text("Last speed burst: $it Mb/s", fontSize = 13.sp) }
            if (l.counts.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                l.counts.filterKeys { it != "Mark" }.forEach { (k, n) -> Chip("$k $n", if (k.contains("steer") || k.contains("Roam") || k.contains("Throughput")) Brand.Cyan else Brand.Red) }
            }
            l.events.take(5).forEach { e ->
                Text("${Ux.time(e.t).dropLast(4)} ${e.label}${e.interruptMs?.let { " · gap $it ms" } ?: ""}${if (e.logFolder.isNotBlank()) " · logs ✓" else ""}",
                    fontSize = 12.sp, color = when (e.grade) { "GOOD" -> Brand.Green; "OK" -> Brand.Amber; "BAD" -> Brand.Red; else -> Brand.Muted })
            }
            if (!l.logOn) Text("logcat off – event folders hold samples / probes only", color = Brand.Amber, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = onMark) { Text("Mark") }
                Button(onClick = onStop, enabled = !l.stopping, colors = ButtonDefaults.buttonColors(containerColor = Brand.Red)) { Text(if (l.stopping) "Saving…" else "Stop & save") }
            }
        }
    }
}

@Composable
private fun KpiLine(name: String, k: PingKpi) {
    Text("$name: ${k.avgMs?.let { "%.0f ms".format(it) } ?: "-"} · jitter ${k.jitterMs?.let { "%.0f ms".format(it) } ?: "-"} · loss ${k.lossPct}% · " +
        "VoIP MOS ${k.mos?.let { "%.1f".format(it) } ?: "-"} (${MeshKpi.mosLabel(k.mos)})",
        fontSize = 13.sp, color = if (k.lossPct >= 5 || (k.mos ?: 5.0) < 3.6) Brand.Amber else Color.Unspecified)
}

@Composable
private fun MeshRunCard(r: MeshRunInfo, onOpen: () -> Unit, onShare: () -> Unit, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${r.topology} · ${r.runId}", fontWeight = FontWeight.SemiBold)
                Text("${Ux.date(r.startedAt)} · ${Ux.dur(r.endedAt - r.startedAt)}", color = Brand.Muted, fontSize = 12.sp)
            }
            Chip(r.verdict, when (r.verdict) { "PASS" -> Brand.Green; "FAIL" -> Brand.Red; else -> Brand.Amber })
        }
        Text("Band steers ${r.bandSteers} · AP steers ${r.apSteers} · failures ${r.failures}", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        r.reasons.take(3).forEach { Text("• $it", color = Brand.Red, fontSize = 12.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onOpen) { Text("Open PDF") }
            TextButton(onClick = onShare) { Text("Share all") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { if (confirm) onDelete() else confirm = true }) { Text(if (confirm) "Confirm delete" else "Delete", color = Brand.Red) }
        }
    }
}
