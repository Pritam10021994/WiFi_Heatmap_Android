@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package com.marquis.wifimaster

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.PictureAsPdf
import com.marquis.wifitest.protocol.OntInfo
import com.marquis.wifitest.protocol.RootCauseAnalyzer
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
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
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifitest.protocol.CdConfig
import com.marquis.wifitest.protocol.CdIteration
import com.marquis.wifitest.protocol.CdRun
import com.marquis.wifitest.protocol.SlaveState
import com.marquis.wifitest.protocol.summary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private object C {
    val Bg = Color(0xFF0C0A09)
    val Surface = Color(0xFF1C1917)
    val SurfaceHi = Color(0xFF292524)
    val Outline = Color(0xFF44403C)
    val Accent = Color(0xFFF59E0B)
    val Green = Color(0xFF10B981)
    val Red = Color(0xFFEF4444)
    val Cyan = Color(0xFF22D3EE)
    val Muted = Color(0xFFA8A29E)
}

private fun ms(v: Long?): String = if (v == null) "—" else "%.2f s".format(Locale.US, v / 1000.0)
private val hm = SimpleDateFormat("dd MMM HH:mm", Locale.US)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        MasterService.start(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = C.Accent, background = C.Bg, surface = C.Surface, secondary = C.Cyan)) {
                Surface(Modifier.fillMaxSize(), color = C.Bg) { MasterApp() }
            }
        }
    }
}

@Composable
private fun MasterApp() {
    val ctx = LocalContext.current
    val hub = remember { MasterHub.get(ctx) }
    var tab by remember { mutableIntStateOf(0) }
    val snack = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        while (true) { hub.refreshInfo(); delay(2000) }
    }
    fun toast(s: String) { scope.launch { snack.showSnackbar(s) } }

    Scaffold(
        containerColor = C.Bg,
        snackbarHost = { SnackbarHost(snack) },
        topBar = {
            val info by hub.info.collectAsStateWithLifecycle()
            TopAppBar(
                title = {
                    Column {
                        Text("ONT Wi-Fi Master", fontWeight = FontWeight.Bold)
                        Text(
                            if (info.running) "${hub.settings.name} · ${info.ip.ifBlank { "no network" }}:47877" +
                                if (hub.settings.throughputServer) " · tput :5299${if (info.tputActive > 0) " (${info.tputActive} active)" else ""}" else ""
                            else "Server stopped ${info.error}",
                            fontSize = 12.sp, color = if (info.running) C.Muted else C.Red,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = C.Bg),
            )
        },
        bottomBar = {
            NavigationBar(containerColor = C.Surface) {
                listOf("Devices" to Icons.Rounded.Devices, "Timers" to Icons.Rounded.Timer, "Results" to Icons.Rounded.Insights, "Settings" to Icons.Rounded.Settings)
                    .forEachIndexed { i, (l, ic) ->
                        NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Icon(ic, l) }, label = { Text(l) })
                    }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> DevicesTab(hub, ::toast)
                1 -> TimersTab(hub)
                2 -> ResultsTab(hub, ::toast)
                else -> SettingsTab(hub, ::toast)
            }
        }
    }
}

// ============================================================================ Devices

@Composable
private fun DevicesTab(hub: MasterHub, toast: (String) -> Unit) {
    val devices by hub.devices.collectAsStateWithLifecycle()
    val runs by hub.runs.collectAsStateWithLifecycle()
    val selected = remember { mutableStateListOf<String>() }
    var renaming by remember { mutableStateOf<Device?>(null) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val list = devices.values.sortedBy { it.name.lowercase() }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${list.count { it.online }} online · ${list.size} known · ${selected.size} selected", color = C.Muted, fontSize = 13.sp,
                        modifier = Modifier.weight(1f))
                    TextButton(onClick = { selected.clear(); selected.addAll(list.map { it.deviceId }) }) { Text("All") }
                    TextButton(onClick = { selected.clear() }) { Text("None") }
                }
            }
            if (list.isEmpty()) item {
                Card(colors = CardDefaults.cardColors(containerColor = C.Surface), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Waiting for slave phones…", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "On each test phone (5–10): install ONT-WiFi-Heatmap.apk → connect to the ONT Wi-Fi → Connect–Disconnect test → " +
                                "switch ON \"Controlled by Master app\". Phones on the same ONT find this Master automatically (UDP beacon), " +
                                "or enter this IP on the phone.",
                            color = C.Muted, fontSize = 13.sp,
                        )
                    }
                }
            }
            items(list, key = { it.deviceId }) { d ->
                val run = runs.firstOrNull { it.deviceId == d.deviceId && it.runId == d.status?.runId } ?: runs.firstOrNull { it.deviceId == d.deviceId }
                DeviceCard(d, run, d.deviceId in selected, now, hub.isBusy(d),
                    onToggle = { if (d.deviceId in selected) selected.remove(d.deviceId) else selected.add(d.deviceId) },
                    onLong = { renaming = d })
            }
        }
        // action bar
        Surface(color = C.Surface, shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                val cfg = hub.settings.config
                Text(
                    "Plan: ${cfg.describe()}${if (hub.settings.staggerSec > 0) " · stagger ${hub.settings.staggerSec}s" else ""}",
                    color = C.Muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                val ids = selected.toList()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { val r = hub.startTest(ids, hub.settings.config); toast("Start sent to ${ids.size} device(s) · run $r") },
                        enabled = ids.isNotEmpty(), modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = C.Green),
                    ) { Icon(Icons.Rounded.PlayArrow, null); Text("Start") }
                    Button(
                        onClick = { hub.stop(ids); toast("Stop sent to ${ids.size} device(s)") },
                        enabled = ids.isNotEmpty(), modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = C.Red),
                    ) { Icon(Icons.Rounded.Stop, null); Text("Stop") }
                }
                Spacer(Modifier.height(6.dp))
                Button(
                    onClick = {
                        val (r, n) = hub.startAll(hub.settings.config)
                        toast(if (n == 0) "No idle online phones" else "Test 3 started on ALL $n phones · run $r – results, logs and the comparative report collect in Results")
                    },
                    enabled = list.any { it.online && !hub.isBusy(it) }, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = C.Cyan),
                ) { Icon(Icons.Rounded.PlayArrow, null); Text("Start Test 3 on ALL ${list.count { it.online && !hub.isBusy(it) }} online phones") }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = { hub.wifiOff(ids, hub.settings.oneShotOffSec); toast("Wi-Fi OFF ${hub.settings.oneShotOffSec}s → auto ON, on ${ids.size} device(s)") },
                        enabled = ids.isNotEmpty(), modifier = Modifier.weight(1f),
                    ) { Icon(Icons.Rounded.WifiOff, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Wi-Fi OFF ${hub.settings.oneShotOffSec}s → ON") }
                    FilledTonalButton(onClick = { hub.identify(ids) }, enabled = ids.isNotEmpty()) {
                        Icon(Icons.Rounded.Vibration, null, Modifier.size(18.dp))
                    }
                }
                Text("A phone is unreachable while its Wi-Fi is OFF – it switches itself back ON when its timer ends and reports in.",
                    color = C.Muted, fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }

    renaming?.let { d ->
        var name by remember { mutableStateOf(d.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Device ${d.deviceId}") },
            text = {
                Column {
                    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                    Text("${d.model} · Android ${d.android}\n${d.firmware}", color = C.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = { TextButton(onClick = { hub.rename(d.deviceId, name); renaming = null }) { Text("Rename") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { hub.forget(d.deviceId); renaming = null }) { Text("Forget", color = C.Red) }
                    TextButton(onClick = { renaming = null }) { Text("Close") }
                }
            },
        )
    }
}

@Composable
private fun DeviceCard(d: Device, run: CdRun?, selected: Boolean, now: Long, busy: Boolean, onToggle: () -> Unit, onLong: () -> Unit) {
    val st = d.status
    val age = (now - d.lastSeen) / 1000
    val stateText = when {
        d.online && st != null -> when (st.state) {
            SlaveState.RUNNING, SlaveState.STARTING -> "Running ${st.iteration}${if (st.total > 0) "/${st.total}" else ""} · ${st.phase}"
            SlaveState.WIFI_OFF_TIMER -> st.phase
            SlaveState.STOPPING -> "Stopping…"
            SlaveState.ERROR -> "Error ${st.message}"
            SlaveState.IDLE -> "Idle" + if (st.phase.isNotBlank() && st.phase != "Idle") " · ${st.phase}" else ""
        }
        d.online -> "Connected"
        busy -> "Wi-Fi cycling (expected) · last seen ${age}s ago"
        else -> "Offline · last seen ${if (d.lastSeen == 0L) "never" else "${age}s ago"}"
    }
    val dot = when { d.online -> C.Green; busy -> C.Accent; else -> C.Red }
    Card(
        modifier = Modifier.fillMaxWidth()
            .border(if (selected) 2.dp else 0.dp, if (selected) C.Accent else Color.Transparent, RoundedCornerShape(18.dp))
            .combinedClickable(onClick = onToggle, onLongClick = onLong),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = C.Surface),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (selected) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank, null, tint = if (selected) C.Accent else C.Muted)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(50)).background(dot))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.name.ifBlank { d.deviceId }, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${d.model} · ${d.host}", color = C.Muted, fontSize = 11.sp, maxLines = 1)
                }
                st?.wifi?.takeIf { it.connected }?.let { w ->
                    Column(horizontalAlignment = Alignment.End) {
                        Text("${w.rssi} dBm", fontWeight = FontWeight.Bold, color = C.Cyan)
                        Text("${w.band} ch${w.channel}", color = C.Muted, fontSize = 11.sp)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(stateText, color = if (d.online) Color.White else C.Muted, fontSize = 13.sp)
            if (d.queued.isNotBlank()) Text("Queued: ${d.queued} (delivered on reconnect)", color = C.Accent, fontSize = 11.sp)
            run?.let { r ->
                val s = r.summary()
                Spacer(Modifier.height(4.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Tag("${s.passed}✓ ${s.failed}✗", if (s.failed == 0) C.Green else C.Red)
                    Tag("conn ${ms(s.avgConnectMs)}", C.Cyan)
                    Tag("v4 ${ms(s.avgIpv4Ms)}", C.Cyan)
                    Tag("v6 ${ms(s.avgIpv6Ms)}", C.Cyan)
                    Tag("ping ${s.avgPing4Ms ?: "—"}/${s.avgPing6Ms ?: "—"} ms", C.Cyan)
                }
                r.iterations.lastOrNull()?.takeIf { !it.passed }?.let { Text("Last fail: ${it.reason}", color = C.Red, fontSize = 11.sp, maxLines = 2) }
            }
            if (d.lastAck.isNotBlank()) Text(d.lastAck, color = C.Muted, fontSize = 10.sp, maxLines = 1)
            if ((st?.pendingUploads ?: 0) > 0) Text("${st?.pendingUploads} result(s) uploading…", color = C.Accent, fontSize = 10.sp)
        }
    }
}

@Composable
private fun Tag(t: String, c: Color) {
    Box(Modifier.clip(RoundedCornerShape(50)).background(c.copy(alpha = 0.15f)).padding(horizontal = 8.dp, vertical = 3.dp)) {
        Text(t, color = c, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

// ============================================================================ Timers

@Composable
private fun TimersTab(hub: MasterHub) {
    var cfg by remember { mutableStateOf(hub.settings.config) }
    var stagger by remember { mutableIntStateOf(hub.settings.staggerSec) }
    var oneShot by remember { mutableIntStateOf(hub.settings.oneShotOffSec) }
    fun set(c: CdConfig) { cfg = c; hub.settings.config = c }
    var ont by remember { mutableStateOf(hub.settings.ont) }
    fun setOnt(o: OntInfo) { ont = o; hub.settings.ont = o }
    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("Test Case 3 plan sent to the selected slaves", fontWeight = FontWeight.Bold) }
        item { Num("Wi-Fi OFF duration per iteration (s)", cfg.offSeconds) { set(cfg.copy(offSeconds = it)) } }
        item { Num("Iterations (0 = until stopped)", cfg.iterations) { set(cfg.copy(iterations = it)) } }
        item { Num("Gap between iterations (s)", cfg.gapSeconds) { set(cfg.copy(gapSeconds = it)) } }
        item { Num("Auto-connect timeout (s)", cfg.connectTimeoutSec) { set(cfg.copy(connectTimeoutSec = it)) } }
        item { Num("Max ping loss for PASS (%)", cfg.maxPingLossPct) { set(cfg.copy(maxPingLossPct = it.coerceIn(0, 99))) } }
        item { Num("Stop after failures in a row (0 = off)", cfg.stopAfterFails) { set(cfg.copy(stopAfterFails = it)) } }
        item { Num("IPv4/IPv6 timeout (s)", cfg.ipTimeoutSec) { set(cfg.copy(ipTimeoutSec = it)) } }
        item { Num("Wait after IPv4/IPv6 obtained, before ping (s)", cfg.prePingDelaySec) { set(cfg.copy(prePingDelaySec = it)) } }
        item { Num("Gap between IPv4 and IPv6 ping (s)", cfg.pingGapSec) { set(cfg.copy(pingGapSec = it)) } }
        item {
            OutlinedTextField(cfg.ipv4Target, { set(cfg.copy(ipv4Target = it.trim())) }, label = { Text("IPv4 ping target") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
        }
        item {
            OutlinedTextField(cfg.ipv6Target, { set(cfg.copy(ipv6Target = it.trim())) }, label = { Text("IPv6 ping target") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("IPv6 mandatory for PASS", Modifier.weight(1f))
                Switch(cfg.requireIpv6, { set(cfg.copy(requireIpv6 = it)) })
            }
        }
        item { HorizontalDivider(color = C.Outline) }
        item { Text("Ping settings", fontWeight = FontWeight.Bold) }
        item { Text(cfg.pingDescribe(), color = C.Muted, fontSize = 12.sp) }
        item { Choice("IP Version", listOf("AUTO", "IPV4", "IPV6"), cfg.pingIpVersion, true) { set(cfg.copy(pingIpVersion = it)) } }
        item { Choice("Ping Type", listOf("ICMP", "TCP", "HTTP", "HTTPS"), cfg.pingType, true) { set(cfg.copy(pingType = it)) } }
        item { Num("Requests count", cfg.pingCount) { set(cfg.copy(pingCount = it.coerceIn(1, 100))) } }
        item { Num("Interval – delay between pings (ms)", cfg.pingIntervalMs) { set(cfg.copy(pingIntervalMs = it)) } }
        item { Num("Request timeout – max wait for a reply (ms)", cfg.pingTimeoutMs) { set(cfg.copy(pingTimeoutMs = it)) } }
        item { Num("General timeout – overall session (s, 0 = ∞)", cfg.pingGeneralTimeoutSec) { set(cfg.copy(pingGeneralTimeoutSec = it)) } }
        if (cfg.isIcmp) {
            item { Num("Packet size – ICMP payload (bytes, 0 = auto)", cfg.pingPacketSize) { set(cfg.copy(pingPacketSize = it)) } }
            item { Num("Time To Live – max hops (0 = auto)", cfg.pingTtl) { set(cfg.copy(pingTtl = it.coerceIn(0, 255))) } }
            item { Choice("Don't Fragment flag", listOf("DONT", "DO", "WANT"), cfg.pingDf, true) { set(cfg.copy(pingDf = it)) } }
        } else {
            item { Text("Packet size, TTL and Don't-Fragment apply to ICMP only.", color = C.Muted, fontSize = 12.sp) }
            item { Num("Port (0 = ${if (cfg.pingType == "HTTPS") 443 else 80})", cfg.pingPort) { set(cfg.copy(pingPort = it.coerceIn(0, 65_535))) } }
        }
        if (cfg.pingType == "TCP") item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Treat ECONNREFUSED as reached", Modifier.weight(1f))
                Switch(cfg.pingRefusedAsReached, { set(cfg.copy(pingRefusedAsReached = it)) })
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Resolve host names (off = IP targets only)", Modifier.weight(1f))
                Switch(cfg.pingResolveNames, { set(cfg.copy(pingResolveNames = it)) })
            }
        }
        item { HorizontalDivider(color = C.Outline) }
        item { Text("ONT under test (printed in CSV / PDF / Sheet)", fontWeight = FontWeight.Bold) }
        item {
            OutlinedTextField(ont.model, { setOnt(ont.copy(model = it)) }, label = { Text("ONT model") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        item {
            OutlinedTextField(ont.firmware, { setOnt(ont.copy(firmware = it)) }, label = { Text("ONT firmware") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        item {
            OutlinedTextField(ont.serial, { setOnt(ont.copy(serial = it)) }, label = { Text("ONT serial (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        item { HorizontalDivider(color = C.Outline) }
        item { Text("Scheduling", fontWeight = FontWeight.Bold) }
        item { Num("Start delay for all devices (s)", cfg.startDelaySec) { set(cfg.copy(startDelaySec = it)) } }
        item {
            Num("Stagger between devices (s) – device k starts k × this later", stagger) { stagger = it; hub.settings.staggerSec = it }
        }
        item { Num("One-shot \"Wi-Fi OFF → ON\" duration (s)", oneShot) { oneShot = it; hub.settings.oneShotOffSec = it } }
        item {
            Text(
                "Tip: stagger 0 = all phones drop Wi-Fi together (stress the ONT re-association/DHCP burst). " +
                    "Stagger > 0 = devices cycle one after another.",
                color = C.Muted, fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun Choice(label: String, options: List<String>, selected: String, enabled: Boolean, onPick: (String) -> Unit) {
    Column {
        Text(label, fontSize = 13.sp, color = C.Muted)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { i, o ->
                SegmentedButton(
                    selected = selected == o, onClick = { onPick(o) }, enabled = enabled, icon = {},
                    shape = SegmentedButtonDefaults.itemShape(i, options.size),
                ) { Text(o, fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun Num(label: String, value: Int, onChange: (Int) -> Unit) {
    var t by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        t, { v -> t = v.filter { it.isDigit() }.take(6); t.toIntOrNull()?.let(onChange) },
        label = { Text(label) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

// ============================================================================ Results

@Composable
private fun ResultsTab(hub: MasterHub, toast: (String) -> Unit) {
    val ctx = LocalContext.current
    val runs by hub.runs.collectAsStateWithLifecycle()
    val log by hub.log.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var syncing by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val logs by hub.logs.collectAsStateWithLifecycle()
    fun share(f: java.io.File, type: String, title: String) {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            this.type = type; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, title))
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val (n, err) = withContext(Dispatchers.IO) {
                hub.importCsv(uris.mapNotNull { u -> runCatching { ctx.contentResolver.openInputStream(u)?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull() })
            }
            toast(if (n > 0) "Imported $n run(s) – root causes re-analysed" else "Import failed: $err")
        }
    }
    val batches = runs.groupBy { it.runId }.entries.sortedByDescending { e -> e.value.maxOf { it.startedAt } }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = {
                    if (runs.isEmpty()) { toast("No results yet"); return@FilledTonalButton }
                    val f = hub.csv(runs)
                    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
                    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/csv"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "Share CSV"))
                }, modifier = Modifier.weight(1f)) { Icon(Icons.Rounded.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("CSV") }
                FilledTonalButton(onClick = {
                    if (runs.isEmpty()) { toast("No results yet"); return@FilledTonalButton }
                    scope.launch {
                        val f = runCatching { withContext(Dispatchers.IO) { hub.pdf(runs) } }.getOrElse { toast("PDF failed: ${it.message}"); return@launch }
                        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
                        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            type = "application/pdf"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, "Share PDF report"))
                    }
                }, modifier = Modifier.weight(1f)) { Icon(Icons.Rounded.PictureAsPdf, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("PDF") }
                FilledTonalButton(onClick = {
                    syncing = true
                    scope.launch {
                        val (ok, bad, err) = withContext(Dispatchers.IO) { hub.syncRuns(runs.filter { !it.synced }) }
                        syncing = false
                        toast(if (bad == 0) "Synced $ok run(s) to Google Sheet" else "Synced $ok, failed $bad: $err")
                    }
                }, enabled = !syncing, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.CloudUpload, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(if (syncing) "Syncing…" else "Sync")
                }
                OutlinedButton(onClick = { confirmClear = true }) { Text("Clear") }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { importer.launch(arrayOf("text/*", "text/csv", "text/comma-separated-values", "application/vnd.ms-excel", "application/octet-stream")) },
                    modifier = Modifier.weight(1f)) { Text("Import CSV files") }
                OutlinedButton(onClick = { toast("Log requested from ${hub.requestLogs(runs)} online phone(s)") }, modifier = Modifier.weight(1f)) { Text("Collect logs") }
            }
        }
        if (runs.isEmpty()) item { Text("Results appear here live as each slave finishes an iteration. Or import CSV files from the phones.", color = C.Muted) }
        batches.forEach { (runId, group) ->
            item(key = "batch_$runId") {
                BatchCard(runId, group, logs, hub,
                    onPdf = {
                        scope.launch {
                            val f = runCatching { withContext(Dispatchers.IO) { hub.pdf(group) } }.getOrElse { toast("PDF failed: ${it.message}"); return@launch }
                            share(f, "application/pdf", "Share comparative report")
                        }
                    },
                    onZip = {
                        scope.launch {
                            val f = runCatching { withContext(Dispatchers.IO) { hub.bundle(group) } }.getOrElse { toast("ZIP failed: ${it.message}"); return@launch }
                            share(f, "application/zip", "Share report + CSV + logs")
                        }
                    })
            }
            items(group.sortedBy { it.deviceName.lowercase() }, key = { it.deviceId + it.runId }) { r -> RunCard(r, logs[r.deviceId + "_" + r.runId] ?: if (hub.logFile(r).exists()) "log on Master" else "") }
        }
        if (log.isNotEmpty()) {
            item { Text("Activity log", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp)) }
            item {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF0A0A0A)).padding(10.dp)) {
                    log.takeLast(40).reversed().forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = C.Muted) }
                }
            }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear all results on this Master?") },
        text = { Text("Unsynced results will be lost. Slaves keep their own copies.") },
        confirmButton = { TextButton(onClick = { hub.clearRuns(); confirmClear = false }) { Text("Clear", color = C.Red) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
    )
}

@Composable
private fun BatchCard(runId: String, group: List<CdRun>, logs: Map<String, String>, hub: MasterHub, onPdf: () -> Unit, onZip: () -> Unit) {
    val its = group.sumOf { it.iterations.size }
    val pass = group.sumOf { r -> r.iterations.count { it.passed } }
    val withLogs = group.count { logs[it.deviceId + "_" + it.runId]?.contains("KB") == true || hub.logFile(it).exists() }
    val top = group.flatMap { RootCauseAnalyzer.findings(it).filter { f -> f.code.startsWith("RC-") } }.groupBy { it.code }
        .entries.sortedByDescending { e -> e.value.sumOf { it.count } }.take(3)
    Card(shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = C.SurfaceHi)) {
        Column(Modifier.padding(14.dp)) {
            Text("Run $runId", fontWeight = FontWeight.Black)
            Text("${group.size} phone(s) · $its iterations · $pass pass (${if (its > 0) pass * 100 / its else 0}%) · logs $withLogs/${group.size}",
                color = C.Muted, fontSize = 12.sp)
            top.forEach { (code, fs) ->
                Text("${code.removePrefix("RC-")}: ${fs.first().title} – ${fs.size} phone(s), ${fs.sumOf { it.count }} it.", color = C.Red, fontSize = 12.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPdf, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.PictureAsPdf, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                    Text(if (group.size > 1) "Comparative PDF" else "PDF report")
                }
                FilledTonalButton(onClick = onZip, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("ZIP + logs")
                }
            }
        }
    }
}

@Composable
private fun RunCard(r: CdRun, logStatus: String = "") {
    var open by remember { mutableStateOf(false) }
    val s = r.summary()
    Card(
        modifier = Modifier.fillMaxWidth().clickable { open = !open },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = C.Surface),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.deviceName, fontWeight = FontWeight.Bold)
                    Text("${r.runId} · ${if (r.startedAt > 0) hm.format(Date(r.startedAt)) else ""}${if (r.synced) " · synced" else ""}",
                        color = C.Muted, fontSize = 11.sp)
                }
                Text("${s.successPct}%", fontWeight = FontWeight.Black, fontSize = 18.sp,
                    color = if (s.successPct >= 95) C.Green else if (s.successPct >= 80) C.Accent else C.Red)
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Tag("${s.passed}/${s.done} pass", C.Green)
                Tag("conn ${ms(s.avgConnectMs)} (${ms(s.minConnectMs)}–${ms(s.maxConnectMs)})", C.Cyan)
                Tag("v4 ${ms(s.avgIpv4Ms)}", C.Cyan)
                Tag("v6 ${ms(s.avgIpv6Ms)}", C.Cyan)
                Tag("loss ${s.ping4LossPct ?: "—"}%/${s.ping6LossPct ?: "—"}%", C.Cyan)
            }
            RootCauseAnalyzer.findings(r).filter { it.code.startsWith("RC-") }.take(2).forEach { f ->
                Text("Root cause ${f.code.removePrefix("RC-")}: ${f.title} · ${f.count}/${f.of} ${f.pattern} · ${f.owner}", color = C.Red, fontSize = 11.sp)
            }
            if (logStatus.isNotBlank()) Text("Log: $logStatus", color = C.Muted, fontSize = 11.sp)
            if (r.stoppedReason.isNotBlank()) Text(r.stoppedReason, color = C.Muted, fontSize = 11.sp)
            AnimatedVisibility(open) {
                Column(Modifier.padding(top = 6.dp)) {
                    HorizontalDivider(color = C.Outline)
                    r.iterations.forEach { IterRow(it) }
                }
            }
        }
    }
}

@Composable
private fun IterRow(itn: CdIteration) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Row {
            Text("#${itn.index}", Modifier.width(36.dp), fontWeight = FontWeight.Bold)
            Text(if (itn.passed) "PASS" else "FAIL ${itn.failStage.label}", Modifier.width(110.dp), color = if (itn.passed) C.Green else C.Red, fontSize = 12.sp)
            Text("c ${ms(itn.connectMs)} · v4 ${ms(itn.ipv4Ms)} · v6 ${ms(itn.ipv6Ms)} · p ${itn.ping4?.avgMs ?: "—"}/${itn.ping6?.avgMs ?: "—"}",
                fontSize = 11.sp, color = C.Muted)
        }
        if (itn.reason.isNotBlank()) Text(itn.reason, color = C.Red, fontSize = 11.sp, modifier = Modifier.padding(start = 36.dp))
        itn.rootCause?.let { rc ->
            Text("Root cause ${rc.code.removePrefix("RC-")}: ${rc.title} (${rc.owner}, ${rc.confidence})", color = C.Red, fontSize = 11.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 36.dp))
        }
        if (itn.logCause.isNotBlank()) Text("Lower-layer: ${itn.logCause}", color = C.Accent, fontSize = 11.sp, modifier = Modifier.padding(start = 36.dp))
    }
}

// ============================================================================ Settings

@Composable
private fun SettingsTab(hub: MasterHub, toast: (String) -> Unit) {
    val ctx = LocalContext.current
    val info by hub.info.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf(hub.settings.name) }
    var url by remember { mutableStateOf(hub.settings.scriptUrl) }
    var key by remember { mutableStateOf(hub.settings.apiKey) }
    var tput by remember { mutableStateOf(hub.settings.throughputServer) }
    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            OutlinedTextField(name, { name = it; hub.settings.name = it }, label = { Text("Master name (shown on slaves)") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
        }
        item {
            OutlinedTextField(url, { url = it; hub.settings.scriptUrl = it }, label = { Text("Apps Script Web App URL (same as tester app)") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
        }
        item {
            OutlinedTextField(key, { key = it; hub.settings.apiKey = it }, label = { Text("API key") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Throughput server (TCP 5299)")
                    Text("Lets testers measure Test Case 2 throughput against this phone. Restart master to apply.", color = C.Muted, fontSize = 12.sp)
                }
                Switch(tput, { tput = it; hub.settings.throughputServer = it })
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { hub.shutdown(); hub.start(); toast("Master restarted") }, modifier = Modifier.weight(1f)) { Text("Restart master") }
                OutlinedButton(onClick = { MasterService.stop(ctx); toast("Master stopped") }, modifier = Modifier.weight(1f)) { Text("Stop master") }
            }
        }
        item {
            Text(
                "Status: ${if (info.running) "running" else "stopped"} · IP ${info.ip.ifBlank { "—" }}\n" +
                    "Control TCP 47877 · discovery UDP 47878 · throughput TCP 5299\n" +
                    "Best practice: keep this phone on the ONT LAN with stable power (or on Ethernet via USB-C adapter). " +
                    "It never toggles its own Wi-Fi.",
                color = C.Muted, fontSize = 12.sp,
            )
        }
    }
}
