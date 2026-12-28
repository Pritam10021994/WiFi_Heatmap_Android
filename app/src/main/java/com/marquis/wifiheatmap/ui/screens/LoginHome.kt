@file:OptIn(ExperimentalMaterial3Api::class)

package com.marquis.wifiheatmap.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SyncAlt
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.data.SessionStatus
import com.marquis.wifiheatmap.data.TestSession
import com.marquis.wifiheatmap.data.UserStore
import com.marquis.wifiheatmap.radio.WifiMath
import com.marquis.wifiheatmap.radio.WifiSnapshot
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.SignalBars
import com.marquis.wifiheatmap.ui.rssiColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ============================================================================ LOGIN

@Composable
fun LoginScreen(vm: AppViewModel, onLoggedIn: () -> Unit) {
    var id by rememberSaveable { mutableStateOf("") }
    var pw by rememberSaveable { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Box(
        Modifier
            .fillMaxSize()
            .background(Brand.Bg)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(320.dp)
                .background(Brand.HeroGradient)
        )
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(48.dp))
            Box(
                Modifier.size(84.dp).clip(RoundedCornerShape(26.dp)).background(Color.White.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Wifi, null, tint = Color.White, modifier = Modifier.size(48.dp)) }
            Spacer(Modifier.height(18.dp))
            Text("ONT WiFi Heatmap", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("2.4 / 5 GHz coverage survey · Marquis Technologies", color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp)
            Spacer(Modifier.height(40.dp))
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = Brand.Surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(22.dp)) {
                    Text("Sign in", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("Use one of the ${UserStore.MAX_USERS} tester IDs", color = Brand.Muted, fontSize = 13.sp)
                    Spacer(Modifier.height(18.dp))
                    OutlinedTextField(
                        value = id, onValueChange = { id = it; error = null },
                        label = { Text("User ID") }, singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Person, null) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = pw, onValueChange = { pw = it; error = null },
                        label = { Text("Password") }, singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Lock, null) },
                        trailingIcon = {
                            IconButton(onClick = { show = !show }) {
                                Icon(if (show) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
                            }
                        },
                        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (error != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(error!!, color = Brand.Red, fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(18.dp))
                    Button(
                        onClick = { if (vm.login(id, pw)) onLoggedIn() else error = "Invalid user ID or password" },
                        enabled = id.isNotBlank() && pw.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("Login", fontWeight = FontWeight.SemiBold) }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "First run: ${UserStore.DEFAULT_ADMIN} / ${UserStore.DEFAULT_ADMIN_PASSWORD} — admin can add up to " +
                            "${UserStore.MAX_USERS} IDs in Settings or pull them from the Google Sheet.",
                        color = Brand.Muted, fontSize = 12.sp,
                    )
                }
            }
        }
    }
}

// ============================================================================ HOME

private val listDate = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US)

@Composable
fun HomeScreen(
    vm: AppViewModel,
    onNewSurvey: () -> Unit,
    onOpen: (String) -> Unit,
    onRadio: () -> Unit,
    onSteering: () -> Unit = {},
    onMesh: () -> Unit = {},
    onBootup: () -> Unit = {},
    onSecurity: () -> Unit = {},
    onConnDisc: () -> Unit,
    onSettings: () -> Unit,
    onLogout: () -> Unit,
) {
    val user by vm.user.collectAsStateWithLifecycle()
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val syncing by vm.syncing.collectAsStateWithLifecycle()
    var toDelete by remember { mutableStateOf<TestSession?>(null) }
    val pending = sessions.count { it.status == SessionStatus.COMPLETED }

    Scaffold(containerColor = Brand.Bg) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Hi, ${user ?: ""} 👋", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text("Ready to map some Wi-Fi?", color = Brand.Muted, fontSize = 13.sp)
                    }
                    IconButton(onClick = onSettings) { Icon(Icons.Rounded.Settings, "Settings") }
                    IconButton(onClick = onLogout) { Icon(Icons.AutoMirrored.Rounded.Logout, "Logout") }
                }
            }
            item { LiveWifiCard(live) }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionTile("New survey", "TC1+2 · RSSI + throughput heatmap", Icons.Rounded.Add, Brand.Primary, Modifier.weight(1f), onNewSurvey)
                    ActionTile("Radio monitor", "Wi-Fi + cellular L1/L2", Icons.Rounded.Radar, Brand.Cyan, Modifier.weight(1f), onRadio)
                }
            }
            item {
                ActionTile(
                    "Connect–Disconnect test", "TC3 · Wi-Fi OFF/ON, auto-connect, IPv4/IPv6 + ping · Master/slave",
                    Icons.Rounded.SyncAlt, Brand.Amber, Modifier.fillMaxWidth(), onConnDisc,
                )
            }
            item {
                ActionTile(
                    "ONT boot-up cycle", "Test 4 · IPv4 / IPv6 / Internet time after every ONT power-ON · 10 + 10 pings",
                    Icons.Rounded.Refresh, Brand.Green, Modifier.fillMaxWidth(), onBootup,
                )
            }
            item {
                ActionTile(
                    "Steering under live calls", "Test 5 · band / AP steering over WhatsApp, Zoom, Meet · floating monitor",
                    Icons.Rounded.Call, Brand.Cyan, Modifier.fillMaxWidth(), onSteering,
                )
            }
            item {
                ActionTile(
                    "Mesh live monitor", "Test 6 · ONT + M1/M2/M3 topology, steering, browsing / VoIP / video KPIs · logs per failure",
                    Icons.Rounded.AccountTree, Brand.Primary, Modifier.fillMaxWidth(), onMesh,
                )
            }
            item {
                ActionTile(
                    "WiFi security validation", "Test 7 · lab SSID WPA2/WPA3 + PMF · wrong-password rejection, control, lockout",
                    Icons.Rounded.Security, Brand.Red, Modifier.fillMaxWidth(), onSecurity,
                )
            }
            item {
                ActionTile(
                    if (syncing) "Syncing…" else "Sync to server",
                    if (pending == 0) "All completed surveys are synced" else "$pending survey(s) waiting → Google Sheet + Drive",
                    Icons.Rounded.CloudUpload, Brand.Green, Modifier.fillMaxWidth(),
                ) { if (!syncing) vm.syncAllPending() }
            }
            item {
                Text("Recent surveys", fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp))
            }
            if (sessions.isEmpty()) {
                item {
                    Text(
                        "No surveys yet. Tap “New survey”, enter the ONT details, upload the home layout and walk the points.",
                        color = Brand.Muted, fontSize = 13.sp,
                    )
                }
            }
            items(sessions, key = { it.id }) { s -> SessionRow(s, onClick = { onOpen(s.id) }, onDelete = { toDelete = s }) }
            item { Spacer(Modifier.height(40.dp)) }
        }
    }

    toDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete survey?") },
            text = { Text("${s.ont.model.ifBlank { "Untitled" }} · ${s.ont.firmware}\nLocal data will be removed. Synced copies in Google Sheet/Drive stay.") },
            confirmButton = { TextButton(onClick = { vm.delete(s.id); toDelete = null }) { Text("Delete", color = Brand.Red) } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
fun LiveWifiCard(w: WifiSnapshot) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(Brand.HeroGradient)
            .padding(20.dp)
    ) {
        if (!w.connected) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.WifiOff, null, tint = Color.White, modifier = Modifier.size(36.dp))
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("Not connected to Wi-Fi", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text(
                        when {
                            !w.wifiEnabled -> "Turn Wi-Fi on and join the ONT SSID"
                            w.locationOff -> "Location is off – Android hides Wi-Fi details without it"
                            else -> "Join the ONT (DUT) SSID to start"
                        },
                        color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp,
                    )
                }
            }
        } else {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Connected to", color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
                        Text(w.ssid.ifBlank { "<SSID hidden – enable Location>" }, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(w.bssid, color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("${w.rssi}", color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Black)
                        Text("dBm · ${WifiMath.quality(w.rssi)}", color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    SignalBars(w.signalLevel, rssiColor(w.rssi.toDouble()))
                    Spacer(Modifier.width(4.dp))
                    Chip(WifiMath.bandLabel(w.frequencyMhz), Color.White)
                    Chip("Ch ${w.channel}", Color.White)
                    if (w.channelWidthMhz > 0) Chip("${w.channelWidthMhz} MHz", Color.White)
                    Chip("${w.linkSpeedMbps} Mbps", Color.White)
                }
            }
        }
    }
}

@Composable
private fun ActionTile(title: String, sub: String, icon: ImageVector, color: Color, modifier: Modifier, onClick: () -> Unit) {
    Card(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Brand.Surface),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(color.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = color)
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(sub, color = Brand.Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun SessionRow(s: TestSession, onClick: () -> Unit, onDelete: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Brand.Surface),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            val cap = s.captured
            val avg = if (cap.isEmpty()) null else cap.map { it.avgRssi }.average()
            Box(
                Modifier.size(48.dp).clip(RoundedCornerShape(14.dp))
                    .background((avg?.let { rssiColor(it) } ?: Brand.Outline).copy(alpha = 0.25f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(s.ont.wifiTech.short, fontWeight = FontWeight.Black, color = avg?.let { rssiColor(it) } ?: Brand.Muted)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("${s.ont.model.ifBlank { "Untitled ONT" }} · ${s.ont.firmware}", fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${listDate.format(Date(s.createdAt))} · ${s.capturedCount}/${s.points.size} pts" +
                        (avg?.let { " · avg %.0f dBm".format(Locale.US, it) } ?: ""),
                    color = Brand.Muted, fontSize = 12.sp,
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Chip(statusLabel(s.status), statusColor(s.status))
                    if (s.ont.channel > 0) Chip("Ch ${s.ont.channel}", Brand.Muted)
                    Chip(s.createdBy, Brand.Muted)
                }
            }
            IconButton(onClick = onDelete) { Icon(Icons.Rounded.DeleteOutline, "Delete", tint = Brand.Muted) }
        }
    }
}
