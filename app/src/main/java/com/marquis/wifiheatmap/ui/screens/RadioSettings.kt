@file:OptIn(ExperimentalMaterial3Api::class)

package com.marquis.wifiheatmap.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.BuildConfig
import com.marquis.wifiheatmap.data.CellSnapshot
import com.marquis.wifiheatmap.data.UserStore
import com.marquis.wifiheatmap.data.currentDeviceInfo
import com.marquis.wifiheatmap.radio.WifiMath
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.KeyValue
import com.marquis.wifiheatmap.ui.SectionCard
import com.marquis.wifiheatmap.ui.rssiColor

// ============================================================================ RADIO MONITOR

@Composable
fun RadioScreen(vm: AppViewModel, onBack: () -> Unit) {
    val w by vm.live.collectAsStateWithLifecycle()
    val aps by vm.aps.collectAsStateWithLifecycle()
    val cells by vm.cells.collectAsStateWithLifecycle()

    Scaffold(containerColor = Brand.Bg, topBar = { AppBar("Radio monitor", "Wi-Fi & cellular lower-layer info · 1 s refresh", onBack) }) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { LiveWifiCard(w) }
            item {
                SectionCard(title = "WI-FI LINK (PHY / MAC)") {
                    KeyValue("SSID", w.ssid)
                    KeyValue("BSSID", w.bssid)
                    KeyValue("RSSI", if (w.connected) "${w.rssi} dBm (${WifiMath.quality(w.rssi)})" else "—")
                    KeyValue("Frequency / band", if (w.connected) "${w.frequencyMhz} MHz · ${WifiMath.bandLabel(w.frequencyMhz)}" else "—")
                    KeyValue("Channel / width", if (w.connected) "${w.channel} · ${if (w.channelWidthMhz > 0) "${w.channelWidthMhz} MHz" else "n/a"}" else "—")
                    KeyValue("Standard", w.standard)
                    KeyValue("Link speed", if (w.connected) "${w.linkSpeedMbps} Mbps" else "—")
                    KeyValue("Tx / Rx PHY rate", if (w.connected) "${w.txLinkMbps} / ${w.rxLinkMbps} Mbps" else "—")
                    if (w.locationOff) Text("Location is OFF – SSID/BSSID and scan results are hidden by Android.", color = Brand.Amber, fontSize = 12.sp)
                }
            }
            item {
                SectionCard(title = "CELLULAR (SERVING + NEIGHBOURS)") {
                    if (cells.isEmpty()) Text("No cell info (no SIM, airplane mode or permission denied).", color = Brand.Muted, fontSize = 13.sp)
                    cells.take(8).forEachIndexed { i, c ->
                        if (i > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Brand.Outline)
                        CellRow(c)
                    }
                }
            }
            item { Text("Nearby access points (${aps.size})", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp)) }
            items(aps.take(40)) { ap ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(ap.ssid, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (ap.bssid.equals(w.bssid, true)) Brand.Cyan else androidx.compose.ui.graphics.Color.Unspecified)
                        Text("${ap.bssid} · Ch ${ap.channel} · ${WifiMath.bandLabel(ap.frequencyMhz)} · ${ap.channelWidthMhz} MHz · ${ap.security}",
                            color = Brand.Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text("${ap.rssi}", color = rssiColor(ap.rssi.toDouble()), fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun CellRow(c: CellSnapshot) {
    val serving = c.cellId.startsWith("*")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Chip(c.rat, if (serving) Brand.Green else Brand.Muted)
        Spacer(Modifier.width(8.dp))
        Text(
            (if (serving) "Serving · " else "Neighbour · ") + c.operator.ifBlank { "—" } + (if (c.band.isNotBlank()) " · ${c.band}" else ""),
            fontWeight = FontWeight.Medium, fontSize = 13.sp,
        )
    }
    Spacer(Modifier.height(4.dp))
    val parts = listOfNotNull(
        c.pci?.let { "PCI $it" }, c.arfcn?.let { "ARFCN $it" }, c.rsrp?.let { "RSRP $it dBm" },
        c.rsrq?.let { "RSRQ $it dB" }, c.sinr?.let { "SINR $it dB" }, c.rssi?.let { "RSSI $it" },
        if (c.rsrp == null) c.dbm?.let { "$it dBm" } else null, c.tac?.let { "TAC/LAC $it" },
    )
    Text(parts.joinToString("  ·  "), color = Brand.Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    if (serving) Text("Network: ${c.networkType} · Cell ${c.cellId.removePrefix("*")}", color = Brand.Muted, fontSize = 12.sp)
}

// ============================================================================ SETTINGS

@Composable
fun SettingsScreen(vm: AppViewModel, onBack: () -> Unit) {
    var url by remember { mutableStateOf(vm.settings.scriptUrl) }
    var key by remember { mutableStateOf(vm.settings.apiKey) }
    var secs by remember { mutableIntStateOf(vm.settings.captureSeconds) }
    var auto by remember { mutableStateOf(vm.settings.autoScale) }
    var walk by remember { mutableStateOf(vm.settings.showWalkPath) }
    var users by remember { mutableStateOf(vm.users.users()) }
    var newId by remember { mutableStateOf("") }
    var newPw by remember { mutableStateOf("") }
    var newAdmin by remember { mutableStateOf(false) }
    val admin = vm.isAdmin
    val dev = remember { currentDeviceInfo() }
    var tMode by remember { mutableStateOf(vm.settings.tputMode) }
    var tHost by remember { mutableStateOf(vm.settings.tputHost) }
    var tPort by remember { mutableStateOf(vm.settings.tputPort.toString()) }
    var tSecs by remember { mutableIntStateOf(vm.settings.tputSeconds) }
    var tStreams by remember { mutableIntStateOf(vm.settings.tputStreams) }
    var tDir by remember { mutableStateOf(vm.settings.tputDirection) }
    var oHost by remember { mutableStateOf(vm.settings.ooklaHost) }
    var oName by remember { mutableStateOf(vm.settings.ooklaName) }
    var oDl by remember { mutableIntStateOf(vm.settings.ooklaDlSeconds) }
    var oGap by remember { mutableIntStateOf(vm.settings.ooklaGapSeconds) }
    var oUl by remember { mutableIntStateOf(vm.settings.ooklaUlSeconds) }
    var oMode by remember { mutableStateOf(vm.settings.ooklaMode) }
    var oFallback by remember { mutableStateOf(vm.settings.ooklaAutoFallback) }

    Scaffold(containerColor = Brand.Bg, topBar = { AppBar("Settings", null, onBack) }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SectionCard(title = "SERVER · GOOGLE SHEET + DRIVE") {
                Text("Paste the Apps Script Web App URL (Deploy → Web app → Anyone). See apps-script/README in the repo.",
                    color = Brand.Muted, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(url, { url = it; vm.settings.scriptUrl = it }, label = { Text("Apps Script URL") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(key, { key = it; vm.settings.apiKey = it }, label = { Text("API key (must match Code.gs)") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { vm.testConnection() }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.NetworkCheck, null); Spacer(Modifier.width(6.dp)); Text("Test")
                    }
                    FilledTonalButton(onClick = { vm.pullUsers() }, enabled = admin, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.CloudSync, null); Spacer(Modifier.width(6.dp)); Text("Pull users")
                    }
                }
            }

            SectionCard(title = "MEASUREMENT") {
                Text("Capture window per point", fontSize = 14.sp)
                Spacer(Modifier.height(6.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf(10, 11, 12).forEachIndexed { i, v ->
                        SegmentedButton(selected = secs == v, onClick = { secs = v; vm.settings.captureSeconds = v },
                            shape = SegmentedButtonDefaults.itemShape(i, 3)) { Text("$v s") }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto colour scale", fontSize = 14.sp)
                        Text("Off = fixed −90 … −30 dBm for comparing ONTs", color = Brand.Muted, fontSize = 12.sp)
                    }
                    Switch(auto, { auto = it; vm.settings.autoScale = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Draw walking route on heatmap", Modifier.weight(1f), fontSize = 14.sp)
                    Switch(walk, { walk = it; vm.settings.showWalkPath = it })
                }
            }

            SectionCard(title = "THROUGHPUT PER POINT (TEST CASE 2)") {
                Text("Runs right after the RSSI capture at every point, always over Wi-Fi (even if mobile data is on).",
                    color = Brand.Muted, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("OOKLA" to "Ookla", "LAN" to "LAN server", "OFF" to "Off").forEachIndexed { i, (k, l) ->
                        SegmentedButton(selected = tMode == k, onClick = { tMode = k; vm.settings.tputMode = k },
                            shape = SegmentedButtonDefaults.itemShape(i, 3)) { Text(l) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                when (tMode) {
                    "OOKLA" -> {
                        Text("Ookla speedtest server (Ookla TCP protocol on port 8080, HTTP fallback). Timed = download for the DL time, " +
                            "wait the gap, then upload. One-shot = DL then UL straight away (~${com.marquis.wifitest.protocol.SpeedtestConfig().standardSeconds} s each), like the Ookla app.",
                            color = Brand.Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(6.dp))
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            listOf("TIMED" to "Timed DL/gap/UL", "STANDARD" to "One-shot DL+UL").forEachIndexed { i, (k, l) ->
                                SegmentedButton(selected = oMode == k, onClick = { oMode = k; vm.settings.ooklaMode = k },
                                    shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(l, fontSize = 13.sp) }
                            }
                        }
                        if (oMode == "TIMED") Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("If the timed run fails, redo it as one-shot DL+UL", fontSize = 13.sp, modifier = Modifier.weight(1f))
                            androidx.compose.material3.Switch(checked = oFallback, onCheckedChange = { oFallback = it; vm.settings.ooklaAutoFallback = it })
                        }
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(oHost, { oHost = it; vm.settings.ooklaHost = it }, label = { Text("Server host:port") },
                            singleLine = true, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(oName, { oName = it; vm.settings.ooklaName = it }, label = { Text("Server name") },
                            singleLine = true, modifier = Modifier.fillMaxWidth())
                        androidx.compose.material3.TextButton(onClick = {
                            oHost = com.marquis.wifitest.protocol.SpeedtestConfig.DEFAULT_HOST; vm.settings.ooklaHost = oHost
                            oName = com.marquis.wifitest.protocol.SpeedtestConfig.DEFAULT_NAME; vm.settings.ooklaName = oName
                        }) { Text("Reset to Bharti Airtel – Gurgaon") }
                        if (oMode == "TIMED") {
                        Text("Download: $oDl s", fontSize = 14.sp)
                        androidx.compose.material3.Slider(value = oDl.toFloat(), onValueChange = { oDl = it.toInt(); vm.settings.ooklaDlSeconds = oDl },
                            valueRange = 5f..60f, steps = 10)
                        Text("Gap before upload: $oGap s", fontSize = 14.sp)
                        androidx.compose.material3.Slider(value = oGap.toFloat(), onValueChange = { oGap = it.toInt(); vm.settings.ooklaGapSeconds = oGap },
                            valueRange = 0f..30f, steps = 29)
                        Text("Upload: $oUl s", fontSize = 14.sp)
                        androidx.compose.material3.Slider(value = oUl.toFloat(), onValueChange = { oUl = it.toInt(); vm.settings.ooklaUlSeconds = oUl },
                            valueRange = 5f..60f, steps = 10)
                        }
                    }
                    "LAN" -> {
                        Text("WTH1 server on the ONT LAN – Master app on ANOTHER device, or tools/wifi_test_server.py on a PC wired to the ONT. " +
                            "Never run the Master on the phone being tested.",
                            color = Brand.Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(tHost, { tHost = it; vm.settings.tputHost = it }, label = { Text("Server IP (blank = Master app)") },
                                singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedTextField(tPort, { v -> tPort = v.filter { it.isDigit() }.take(5); tPort.toIntOrNull()?.let { vm.settings.tputPort = it } },
                                label = { Text("Port") }, singleLine = true, modifier = Modifier.width(96.dp))
                        }
                        Text("Duration per direction: $tSecs s", fontSize = 14.sp)
                        androidx.compose.material3.Slider(value = tSecs.toFloat(), onValueChange = { tSecs = it.toInt(); vm.settings.tputSeconds = tSecs },
                            valueRange = 3f..30f, steps = 26)
                    }
                    else -> Text("Only RSSI is captured at each point.", color = Brand.Muted, fontSize = 12.sp)
                }
                if (tMode != "OFF") {
                    Spacer(Modifier.height(10.dp))
                    Text("Direction", fontSize = 14.sp)
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        listOf("BOTH" to "↓ + ↑", "DOWN" to "↓ only", "UP" to "↑ only").forEachIndexed { i, (k, l) ->
                            SegmentedButton(selected = tDir == k, onClick = { tDir = k; vm.settings.tputDirection = k },
                                shape = SegmentedButtonDefaults.itemShape(i, 3)) { Text(l) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Parallel TCP connections: $tStreams", fontSize = 14.sp)
                    androidx.compose.material3.Slider(value = tStreams.toFloat(), onValueChange = { tStreams = it.toInt(); vm.settings.tputStreams = tStreams },
                        valueRange = 1f..16f, steps = 14)
                    Text("Results higher than the phone's Wi-Fi PHY rate are rejected automatically.", color = Brand.Muted, fontSize = 11.sp)
                }
            }

            SectionCard(title = "USER IDS (${users.size}/${UserStore.MAX_USERS})") {
                users.forEach { u ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(u.userId, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                        Chip(u.role, if (u.role == "admin") Brand.Amber else Brand.Muted)
                        if (admin) IconButton(onClick = {
                            vm.users.remove(u.userId)?.let { vm.toast(it) }
                            users = vm.users.users()
                        }) { Icon(Icons.Rounded.DeleteOutline, "Remove", tint = Brand.Muted) }
                    }
                }
                if (admin) {
                    HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Brand.Outline)
                    Text("Add / reset a user", color = Brand.Muted, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(newId, { newId = it }, label = { Text("User ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(newPw, { newPw = it }, label = { Text("Password") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Admin rights", Modifier.weight(1f), fontSize = 14.sp)
                        Switch(newAdmin, { newAdmin = it })
                    }
                    Button(
                        onClick = {
                            val err = vm.users.addOrUpdate(newId, newPw, if (newAdmin) "admin" else "tester")
                            vm.toast(err ?: "Saved user ${newId.trim().lowercase()}")
                            if (err == null) { newId = ""; newPw = ""; newAdmin = false }
                            users = vm.users.users()
                        },
                        enabled = newId.isNotBlank() && newPw.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
                    ) { Icon(Icons.Rounded.GroupAdd, null); Spacer(Modifier.width(6.dp)); Text("Save user") }
                } else {
                    Text("Only an admin can manage user IDs.", color = Brand.Muted, fontSize = 12.sp)
                }
            }

            SectionCard(title = "ABOUT") {
                KeyValue("App version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                KeyValue("Probe phone", "${dev.manufacturer} ${dev.model}")
                KeyValue("Android / API", "${dev.androidVersion} / ${dev.sdkInt}")
                KeyValue("Build firmware", dev.buildFirmware)
                KeyValue("Security patch", dev.securityPatch)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
