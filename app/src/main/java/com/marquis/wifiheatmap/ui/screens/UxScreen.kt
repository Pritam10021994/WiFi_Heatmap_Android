package com.marquis.wifiheatmap.ui.screens

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.cd.LogCapture
import com.marquis.wifiheatmap.cd.TestRuntime
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.SectionCard
import com.marquis.wifiheatmap.ux.PcapDroid
import com.marquis.wifiheatmap.ux.UxLive
import com.marquis.wifiheatmap.ux.UxRunInfo
import com.marquis.wifitest.protocol.ApNamer
import com.marquis.wifitest.protocol.CallApps
import com.marquis.wifitest.protocol.Steering
import com.marquis.wifitest.protocol.Ux
import com.marquis.wifitest.protocol.UxCases
import com.marquis.wifitest.protocol.UxConfig
import com.marquis.wifitest.protocol.UxEventType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** Phone-side logcat started over adb: runs as the shell user, so it needs no READ_LOGS grant and keeps running after unplugging. */
private const val PHONE_LOG_START = "adb shell \"setsid nohup logcat -b main,system,events,radio,crash -v threadtime -f /sdcard/Download/ux_wifi.log </dev/null >/dev/null 2>&1 &\""
private const val PHONE_LOG_STOP = "adb shell pkill -f ux_wifi.log"
private const val DUMP_CMD = "adb shell pm grant com.marquis.wifiheatmap android.permission.DUMP"

/** One scanned radio for the AP-naming card. */
private data class Radio(val bssid: String, val band: String, val channel: Int, val rssi: Int)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UxScreen(vm: AppViewModel, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val rt = remember { TestRuntime.get(ctx) }
    val eng = rt.ux
    val live by eng.live.collectAsStateWithLifecycle()
    val runs by eng.runs.collectAsStateWithLifecycle()
    val clip = LocalClipboardManager.current

    var cfg by remember { mutableStateOf(eng.config()) }
    fun setCfg(c: UxConfig) { cfg = c; eng.saveConfig(c) }
    var labels by remember { mutableStateOf(eng.labels()) }
    val case = UxCases.byId(cfg.caseId)

    // permissions / tools, re-checked every 1.5 s (user comes back from Settings)
    var overlayOk by remember { mutableStateOf(eng.overlayPermitted()) }
    var usageOk by remember { mutableStateOf(eng.usagePermitted()) }
    var logOk by remember { mutableStateOf(eng.logcatPermitted()) }
    var dumpOk by remember { mutableStateOf(eng.dumpPermitted()) }
    var pcapApp by remember { mutableStateOf(PcapDroid.installed(ctx)) }
    var brief by remember { mutableStateOf(rt.link.brief()) }
    LaunchedEffect(Unit) {
        while (true) {
            overlayOk = eng.overlayPermitted(); usageOk = eng.usagePermitted(); logOk = eng.logcatPermitted(); dumpOk = eng.dumpPermitted()
            pcapApp = PcapDroid.installed(ctx)
            brief = withContext(Dispatchers.IO) { rt.link.brief() }
            delay(1500)
        }
    }
    val callApps = CallApps.forCase(case)
    val installed = remember(case.id) { callApps.associateWith { eng.installedPackage(it.packages) } }
    LaunchedEffect(case.id) {
        if (callApps.none { it.name == cfg.callApp }) {
            val a = callApps.firstOrNull { installed[it] != null } ?: callApps.first()
            setCfg(cfg.copy(callApp = a.name, callPackage = installed[a] ?: a.packages.first()))
        }
    }

    fun launchCallApp() {
        val i = ctx.packageManager.getLaunchIntentForPackage(cfg.callPackage)
        if (i != null) ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) else vm.toast("${cfg.callApp} is not installed – start the call yourself")
    }
    fun begin(pcap: String) {
        if (eng.start(cfg, vm.user.value ?: "", pcap)) { vm.toast("Test 5 recording – start the ${cfg.callApp} call, then move between ONT / mesh"); launchCallApp() }
    }
    var importFor by remember { mutableStateOf<UxRunInfo?>(null) }
    val logPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val r = importFor
        if (uri != null && r != null) { vm.toast("Reading the Wi-Fi log…"); eng.importLog(r, uri) { vm.toast(it) } }
    }
    var pendingPcap by remember { mutableStateOf("") }
    val pcapLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) begin(pendingPcap) else { vm.toast("PCAPdroid capture was not started – running without .pcap"); begin("") }
    }
    fun start() {
        if (!overlayOk) {
            vm.toast("Allow \"Display over other apps\" for the floating steering monitor")
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        if (cfg.pcap && pcapApp) {
            pendingPcap = "UX_${case.id}_${System.currentTimeMillis() / 1000}.pcap"
            runCatching { pcapLauncher.launch(PcapDroid.startIntent(pendingPcap, if (cfg.pcapAllApps) null else cfg.callPackage)) }
                .onFailure { vm.toast("PCAPdroid could not be opened: ${it.message}"); begin("") }
        } else begin("")
    }

    Scaffold(containerColor = Brand.Bg, topBar = { AppBar("Steering – user experience", "Test5_User_Exp · band / AP steering under live calls", onBack) }) { pad ->
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (live.running) item { LiveCard(live, onMark = { eng.mark() }, onStop = { eng.stop("Stopped in the app") }, onCall = { launchCallApp() }) }

            if (!live.running) item { PreflightCard(com.marquis.wifitest.protocol.Preflight.STEERING) }
            // ------------------------------------------------------------ STEP 1 – case
            item {
                SectionCard(title = "STEP 1 · TEST CASE (ONT_MESH_1 – 12)") {
                    Text("Android runs the Android cases and the Zoom / Meet cases as an Android variant. iOS cases need an iPhone.", color = Brand.Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    UxCases.all.chunked(3).forEach { group ->
                        Text("${group.first().topology} · ${group.first().steering.label}", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
                        group.forEach { c ->
                            val sel = c.id == cfg.caseId
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                    .background(if (sel) Brand.Primary.copy(alpha = 0.18f) else Color.Transparent)
                                    .clickable(enabled = c.runnableOnAndroid && !live.running) { setCfg(cfg.copy(caseId = c.id)) }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(14.dp).clip(RoundedCornerShape(50)).border(2.dp, if (sel) Brand.Primary else Brand.Muted, RoundedCornerShape(50))
                                    .background(if (sel) Brand.Primary else Color.Transparent))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(c.id, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = if (c.runnableOnAndroid) Color.Unspecified else Brand.Muted)
                                    Text("${c.app} conference call (${c.platform})", fontSize = 12.sp, color = Brand.Muted)
                                }
                                Chip(c.platform, when (c.platform) { "Android" -> Brand.Green; "Windows" -> Brand.Cyan; else -> Brand.Muted })
                            }
                        }
                    }
                    if (case.androidNote.isNotBlank()) Text(case.androidNote, color = Brand.Amber, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("Call app", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        callApps.forEach { a ->
                            val pkg = installed[a]
                            val sel = a.name == cfg.callApp
                            OutlinedButton(onClick = { setCfg(cfg.copy(callApp = a.name, callPackage = pkg ?: a.packages.first())) }, enabled = !live.running,
                                colors = ButtonDefaults.outlinedButtonColors(containerColor = if (sel) Brand.Primary.copy(alpha = 0.2f) else Color.Transparent)) {
                                Text(a.name + if (pkg == null) " (not installed)" else "")
                            }
                        }
                    }
                    Text("Expected: ${if (case.steering == Steering.BAND) "the ONT/mesh moves the phone 2.4 ⇄ 5 GHz on the same unit" else "the phone moves to another unit (ONT ⇄ Mesh1 ⇄ Mesh2)"} during the call, with no audible / visible break.",
                        color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }

            // ------------------------------------------------------------ STEP 2 – AP names
            item { ApNamesCard(ctx, brief.ssid, brief.bssid, labels, enabled = !live.running) { m -> labels = m; eng.saveLabels(m); vm.toast("AP names saved") } }

            // ------------------------------------------------------------ STEP 3 – rules
            item {
                SectionCard(title = "STEP 3 · PASS / FAIL RULES") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Good ≤ ms", cfg.goodInterruptMs, Modifier.weight(1f)) { setCfg(cfg.copy(goodInterruptMs = it)) }
                        NumField("Fail > ms", cfg.maxInterruptMs, Modifier.weight(1f)) { setCfg(cfg.copy(maxInterruptMs = it)) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumField("Probe every ms", cfg.probeIntervalMs, Modifier.weight(1f)) { setCfg(cfg.copy(probeIntervalMs = it.coerceIn(50, 2000))) }
                        NumField("Steers needed", cfg.minExpectedSteers, Modifier.weight(1f)) { setCfg(cfg.copy(minExpectedSteers = it.coerceIn(0, 50))) }
                    }
                    OutlinedTextField(cfg.probeTarget, { setCfg(cfg.copy(probeTarget = it.trim())) }, label = { Text("Probe target (blank = ONT gateway ${brief.gateway})") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text("Interruption = gap in gateway ping replies (every ${cfg.probeIntervalMs} ms) around each steer. Voice calls feel a break above ~150 ms and freeze above ~500 ms.",
                        color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    Spacer(Modifier.height(8.dp))
                    Text("Overlay transparency: ${(100 - cfg.overlayAlpha * 100).toInt()}% see-through", fontSize = 13.sp)
                    Slider(cfg.overlayAlpha, { setCfg(cfg.copy(overlayAlpha = (it * 20).toInt() / 20f)) }, valueRange = 0.15f..0.9f)
                }
            }

            // ------------------------------------------------------------ STEP 4 – logs
            item {
                SectionCard(title = "STEP 4 · DEVICE WI-FI LOGS & WIRESHARK") {
                    ToggleRow("Device Wi-Fi log (logcat)", if (logOk) "wpa_supplicant, Wi-Fi framework, roam / BTM / deauth lines → .log + evidence in the report" else "Needs a one-time grant from a PC (below)",
                        cfg.logcat) { setCfg(cfg.copy(logcat = it)) }
                    if (!logOk) {
                        CmdRow(LogCapture.GRANT_CMD) { clip.setText(AnnotatedString(it)); vm.toast("Copied") }
                        Text("Grant refused (OnePlus / OPPO / Realme / Xiaomi: \"GRANT_RUNTIME_PERMISSIONS\")? No problem – let the phone log by itself: run Phone_WiFi_Log_Start.bat on the PC before the test and " +
                            "Phone_WiFi_Log_Stop.bat after it, then tap \"Add Wi-Fi log\" on the result and pick the .log from Download.", color = Brand.Amber, fontSize = 12.sp)
                        CmdRow(PHONE_LOG_START) { clip.setText(AnnotatedString(it)); vm.toast("Copied") }
                        CmdRow(PHONE_LOG_STOP) { clip.setText(AnnotatedString(it)); vm.toast("Copied") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("For 802.11k/v/r detail turn on Developer options → Enable Wi-Fi verbose logging. Full driver logs: Developer options → Take bug report.",
                            color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }) { Text("Open") }
                    }
                    Text(if (dumpOk) "✓ dumpsys wifi snapshot at start and stop" else "Optional: dumpsys wifi snapshots (start / stop) after this grant:", fontSize = 12.sp,
                        color = if (dumpOk) Brand.Green else Brand.Muted)
                    if (!dumpOk) CmdRow(DUMP_CMD) { clip.setText(AnnotatedString(it)); vm.toast("Copied") }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Brand.Outline)
                    ToggleRow("Wireshark .pcap of the call (PCAPdroid)", if (pcapApp) "No root needed. IP packets of ${if (cfg.pcapAllApps) "all apps" else cfg.callApp} → Download/PCAPdroid/*.pcap" else "Install PCAPdroid (free) to enable",
                        cfg.pcap && pcapApp, enabled = pcapApp) { setCfg(cfg.copy(pcap = it)) }
                    if (!pcapApp) TextButton(onClick = { runCatching { ctx.startActivity(PcapDroid.storeIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }) { Text("Install PCAPdroid") }
                    if (cfg.pcap && pcapApp) ToggleRow("Capture all apps", "Off = only ${cfg.callApp}", cfg.pcapAllApps) { setCfg(cfg.copy(pcapAllApps = it)) }
                    Text("A phone cannot capture 802.11 management frames itself. To see BTM requests, deauths and (re)associations, sniff over the air with a laptop in monitor mode, using these Wireshark filters:",
                        color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    var showF by remember { mutableStateOf(false) }
                    TextButton(onClick = { showF = !showF }) { Text(if (showF) "Hide Wireshark filters" else "Show Wireshark filters") }
                    if (showF) Ux.wiresharkFilters(brief.clientMac).forEach { (t, f) ->
                        Text(t, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        CmdRow(f) { clip.setText(AnnotatedString(it)); vm.toast("Filter copied") }
                    }
                }
            }

            // ------------------------------------------------------------ permissions + start
            item {
                SectionCard(title = "PERMISSIONS") {
                    PermRow("Display over other apps (floating monitor)", overlayOk, required = true) {
                        ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    PermRow("Usage access (names the app in front during the call)", usageOk, required = false) {
                        ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
            item {
                Button(onClick = { start() }, enabled = !live.running && case.runnableOnAndroid, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)) {
                    Text(if (live.running) "Recording ${live.caseId}…" else "Start ${case.id} & open ${cfg.callApp}", fontWeight = FontWeight.SemiBold)
                }
                Text("Then: start the call, keep it running, walk between the ONT and mesh units (or towards the edge of 5 GHz). Watch the floating panel; tap ■ STOP twice to save.",
                    color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }

            // ------------------------------------------------------------ results
            if (runs.isNotEmpty()) item { Text("Results", fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.padding(top = 4.dp)) }
            items(runs, key = { it.runId }) { r ->
                RunCard(r,
                    onOpen = { openPdf(ctx, eng.files(r)) { vm.toast(it) } },
                    onShare = { Exporters.shareFiles(ctx, eng.files(r), "Test5 ${r.caseId} ${r.verdict}") },
                    onImport = { importFor = r; runCatching { logPicker.launch(arrayOf("text/*", "application/octet-stream", "*/*")) } },
                    onDelete = { eng.delete(r) })
            }
        }
    }
}

// ================================================================== pieces
@Composable
private fun LiveCard(l: UxLive, onMark: () -> Unit, onStop: () -> Unit, onCall: () -> Unit) {
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Brand.SurfaceHi)) {
        Column(Modifier.padding(16.dp)) {
            var now by remember { mutableStateOf(System.currentTimeMillis()) }
            LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
            Text("● REC ${Ux.dur(now - l.startedAt)} · ${l.caseId} · ${l.app}", color = Brand.Red, fontWeight = FontWeight.Bold)
            val s = l.sample
            Text(if (s?.connected == true) "${l.node.ifBlank { "Connected (AP hidden)" }} · ${Ux.bandOf(s.freq)} ch${s.channel} · ${s.rssi} dBm" else "Wi-Fi not connected", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("RTT ${l.rttMs?.let { "%.0f ms".format(it) } ?: "lost"} · loss ${l.loss10s}% (10 s) · ${if (s?.call == true) "call active" else "no call yet"}", color = Brand.Muted, fontSize = 13.sp)
            Text("Band steers ${l.bandSteers} · AP steers ${l.apSteers} · drops ${l.drops}", color = Brand.Amber, fontSize = 13.sp)
            l.events.filter { it.type != UxEventType.CALL_START && it.type != UxEventType.CALL_END }.take(4).forEach { e ->
                Text("${Ux.time(e.t).dropLast(4)} ${e.type.label}${if (e.isSteer) " ${e.fromLabel} → ${e.toLabel}" else ""}${e.interruptMs?.let { " · $it ms" } ?: ""}",
                    fontSize = 12.sp, color = when (e.grade) { "GOOD" -> Brand.Green; "OK" -> Brand.Amber; "BAD" -> Brand.Red; else -> Brand.Muted })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = onMark) { Text("Mark") }
                OutlinedButton(onClick = onCall) { Text("Back to call") }
                Button(onClick = onStop, enabled = !l.stopping, colors = ButtonDefaults.buttonColors(containerColor = Brand.Red)) { Text(if (l.stopping) "Saving…" else "Stop & save") }
            }
        }
    }
}

@Composable
internal fun ApNamesCard(ctx: Context, ssid: String, current: String, labels: Map<String, String>, enabled: Boolean, title: String = "STEP 2 · NAME THE UNITS (ONT / MESH1 / MESH2)", onSave: (Map<String, String>) -> Unit) {
    var radios by remember { mutableStateOf<List<Radio>>(emptyList()) }
    var names by remember(labels) { mutableStateOf(labels) }
    SectionCard(title = title) {
        val namer = remember(labels) { ApNamer(labels) }
        Text(if (current.isNotBlank()) "Connected: ${namer.name(current)} · $current" else "Not connected", fontSize = 13.sp)
        Text("Scan, then name each unit. Radios of one unit (2.4 + 5 GHz) are grouped automatically by MAC – check the grouping.", color = Brand.Muted, fontSize = 12.sp)
        OutlinedButton(onClick = {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION") runCatching { wm.startScan() }
            radios = runCatching { wm.scanResults }.getOrDefault(emptyList())
                .filter { ssid.isBlank() || it.SSID == ssid }
                .map { Radio(it.BSSID.lowercase(), Ux.bandOf(it.frequency), Ux.channelOf(it.frequency), it.level) }
                .sortedByDescending { it.rssi }
        }, enabled = enabled, modifier = Modifier.padding(vertical = 6.dp)) { Text("Scan ${ssid.ifBlank { "nearby" }} radios") }
        val groups = ApNamer.group(radios.map { it.bssid } + names.keys.filter { k -> radios.none { it.bssid == k } })
        groups.forEachIndexed { gi, g ->
            val name = g.firstNotNullOfOrNull { names[it] } ?: ""
            OutlinedTextField(name, { v -> names = names + g.associateWith { v } }, label = { Text("Unit ${gi + 1} name (e.g. ${listOf("ONT", "Mesh1", "Mesh2").getOrElse(gi) { "Mesh$gi" }})") },
                singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            g.forEach { b ->
                val r = radios.firstOrNull { it.bssid == b }
                Text("   $b · ${r?.let { "${Ux.shortBand(it.band)} ch${it.channel} · ${it.rssi} dBm" } ?: "saved"}${if (b.equals(current, true)) " · connected" else ""}",
                    fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Brand.Muted)
            }
        }
        if (groups.isNotEmpty()) Button(onClick = { onSave(names) }, enabled = enabled, modifier = Modifier.padding(top = 8.dp)) { Text("Save names") }
    }
}

@Composable
internal fun NumField(label: String, v: Int, modifier: Modifier, onChange: (Int) -> Unit) {
    var t by remember(v) { mutableStateOf(v.toString()) }
    OutlinedTextField(t, { s -> t = s.filter { it.isDigit() }.take(5); t.toIntOrNull()?.let(onChange) }, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = modifier)
}

@Composable
internal fun ToggleRow(title: String, sub: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(sub, color = Brand.Muted, fontSize = 12.sp)
        }
        Switch(on, onChange, enabled = enabled)
    }
}

@Composable
internal fun CmdRow(cmd: String, onCopy: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp)).background(Brand.Bg).padding(8.dp)) {
        Text(cmd, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { onCopy(cmd) }) { Text("Copy") }
    }
}

@Composable
internal fun PermRow(title: String, ok: Boolean, required: Boolean, onGrant: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 3.dp)) {
        Text(if (ok) "✓" else if (required) "✗" else "–", color = if (ok) Brand.Green else if (required) Brand.Red else Brand.Muted, fontWeight = FontWeight.Bold, modifier = Modifier.width(22.dp))
        Text(title + if (!required) " · optional" else "", fontSize = 13.sp, modifier = Modifier.weight(1f))
        if (!ok) TextButton(onClick = onGrant) { Text("Allow") }
    }
}

@Composable
private fun RunCard(r: UxRunInfo, onOpen: () -> Unit, onShare: () -> Unit, onImport: () -> Unit, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${r.caseId} · ${r.app}", fontWeight = FontWeight.SemiBold)
                Text("${Ux.date(r.startedAt)} · ${Ux.dur(r.endedAt - r.startedAt)}", color = Brand.Muted, fontSize = 12.sp)
            }
            Chip(r.verdict, when (r.verdict) { "PASS" -> Brand.Green; "FAIL" -> Brand.Red; else -> Brand.Amber })
        }
        Text("Band steers ${r.bandSteers} · AP steers ${r.apSteers} · max gap ${r.maxInterruptMs?.let { "$it ms" } ?: "-"}${if (r.pcapName.isNotBlank()) " · pcap ✓" else ""}",
            fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        r.reasons.take(2).forEach { Text("• $it", color = Brand.Red, fontSize = 12.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onOpen) { Text("Open PDF") }
            TextButton(onClick = onShare) { Text("Share") }
            TextButton(onClick = onImport) { Text("Add Wi-Fi log") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { if (confirm) onDelete() else confirm = true }) { Text(if (confirm) "Confirm delete" else "Delete", color = Brand.Red) }
        }
    }
}

internal fun openPdf(ctx: Context, files: List<File>, toast: (String) -> Unit) {
    val pdf = files.firstOrNull { it.name.endsWith(".pdf") } ?: return toast("No PDF in this run")
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", pdf)
    runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { toast("No PDF viewer – use Share") }
}
