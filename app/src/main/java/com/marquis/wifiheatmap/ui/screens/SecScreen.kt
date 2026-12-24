@file:OptIn(ExperimentalMaterial3Api::class)

package com.marquis.wifiheatmap.ui.screens

import android.content.Intent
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.cd.TestRuntime
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.KeyValue
import com.marquis.wifiheatmap.ui.SectionCard
import com.marquis.wifitest.protocol.SecAttempt
import com.marquis.wifitest.protocol.SecRun
import com.marquis.wifitest.protocol.Verdict

private fun verdictColor(v: Verdict) = when (v) {
    Verdict.PASS -> Brand.Green
    Verdict.FAIL -> Brand.Red
    Verdict.WARN -> Brand.Amber
}

@Composable
fun SecScreen(vm: AppViewModel, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val rt = remember { TestRuntime.get(ctx) }
    val engine = rt.sec
    val ui by engine.ui.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()

    var cfg by remember { mutableStateOf(engine.loadConfig()) }
    var ssid by remember { mutableStateOf(cfg.targetSsid) }
    var bssid by remember { mutableStateOf(cfg.targetBssid) }
    var requirePmf by remember { mutableStateOf(cfg.requirePmf) }
    var control by remember { mutableStateOf("") }

    fun persist() {
        cfg = cfg.copy(targetSsid = ssid.trim(), targetBssid = bssid.trim(), requirePmf = requirePmf)
        engine.saveConfig(cfg)
    }

    Scaffold(
        containerColor = Brand.Bg,
        topBar = { AppBar("WiFi Security · Test 7", "Validate the lab ONT's Wi-Fi key security", onBack) },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                SectionCard(title = "What this does") {
                    Text(
                        "A defensive QA check — never a password cracker. It runs only against the one SSID you name " +
                            "below. It reads the encryption mode from the air, confirms every wrong password is rejected " +
                            "with the correct handshake signature, checks the one known-good password connects, and looks " +
                            "for rate-limiting after repeated failures.",
                        color = Brand.Muted, fontSize = 13.sp,
                    )
                }
            }

            item {
                SectionCard(title = "Target (pinned SSID)") {
                    OutlinedTextField(
                        value = ssid, onValueChange = { ssid = it; persist() },
                        label = { Text("Lab ONT Wi-Fi name (SSID)") }, singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Wifi, null) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (live.connected && live.ssid.isNotBlank() && live.ssid != ssid) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Use connected: ${live.ssid}",
                            color = Brand.Cyan, fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth().padding(4.dp)
                                .background(Brand.Cyan.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                                .clickable { ssid = live.ssid; persist() }.padding(8.dp),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = bssid, onValueChange = { bssid = it; persist() },
                        label = { Text("BSSID lock (optional)") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Require PMF (802.11w)", fontWeight = FontWeight.Medium)
                            Text("WPA3 should have it; fail/warn if off", color = Brand.Muted, fontSize = 12.sp)
                        }
                        Switch(checked = requirePmf, onCheckedChange = { requirePmf = it; persist() })
                    }
                }
            }

            item {
                SectionCard(title = "Passwords") {
                    Text("Wrong passwords (deliberately incorrect decoys — must all be rejected):", color = Brand.Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    cfg.wrongPasswords.forEachIndexed { i, _ ->
                        Text("• Wrong #${i + 1}", fontSize = 13.sp, color = Color(0xFFE5E7EB))
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = control, onValueChange = { control = it },
                        label = { Text("Known-good control password") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Stays on this phone only — it is never saved, synced or put in the report. Leave blank to skip the control.",
                        color = Brand.Muted, fontSize = 12.sp,
                    )
                }
            }

            item {
                val canRun = ssid.isNotBlank() && !ui.running
                if (ui.running) {
                    Button(
                        onClick = { engine.stop() },
                        colors = ButtonDefaults.buttonColors(containerColor = Brand.Red),
                        modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp),
                    ) { Icon(Icons.Rounded.Stop, null); Spacer(Modifier.height(0.dp)); Text("  Stop") }
                } else {
                    Button(
                        onClick = {
                            persist()
                            engine.start(cfg, control)?.let { vm.toast(it) }
                        },
                        enabled = canRun,
                        modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp),
                    ) { Icon(Icons.Rounded.PlayArrow, null); Text("  Run security test") }
                }
            }

            if (ui.running || ui.phase != "Idle") {
                item {
                    SectionCard(title = "Progress") {
                        Text(ui.phase, fontWeight = FontWeight.Medium)
                        if (ui.running && ui.total > 0) {
                            Spacer(Modifier.height(8.dp))
                            LinearProgressIndicator(
                                progress = { ui.attemptIndex.toFloat() / ui.total.coerceAtLeast(1) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (ui.live.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Column(
                                Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState())
                                    .background(Brand.Bg, RoundedCornerShape(10.dp)).padding(10.dp),
                            ) {
                                ui.live.forEach { Text(it, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Brand.Muted) }
                            }
                        }
                    }
                }
            }

            ui.run?.let { run ->
                if (run.attempts.isNotEmpty() || run.note.isNotBlank()) {
                    item { VerdictCard(run, ctx) }
                    items(run.attempts, key = { it.index }) { a -> AttemptRow(a) }
                }
            }
            item { Spacer(Modifier.height(40.dp)) }
        }
    }
}

@Composable
private fun VerdictCard(run: SecRun, ctx: android.content.Context) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Security, null, tint = verdictColor(run.verdict))
            Spacer(Modifier.height(0.dp))
            Text("  Verdict", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Chip(run.verdict.name, verdictColor(run.verdict))
        }
        Spacer(Modifier.height(10.dp))
        KeyValue("Encryption", run.detectedMode.label)
        KeyValue("PMF (802.11w)", run.pmf.label)
        KeyValue("Anti-brute-force", if (run.lockout.observed) "rate-limited (${run.lockout.confidence})" else "none")
        Spacer(Modifier.height(8.dp))
        Text(run.verdictReason, fontSize = 13.sp, color = Color(0xFFE5E7EB))
        if (run.note.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(run.note, fontSize = 12.sp, color = Brand.Amber)
        }
        Spacer(Modifier.height(6.dp))
        Text(run.lockout.detail, fontSize = 12.sp, color = Brand.Muted)
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = {
                val text = TestRuntime.get(ctx).sec.reportText(run)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "ONT Wi-Fi Security — ${run.ssid} — ${run.verdict}")
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                runCatching { ctx.startActivity(Intent.createChooser(send, "Share security report").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            },
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
        ) { Icon(Icons.Rounded.Share, null); Text("  Share report") }
    }
}

@Composable
private fun AttemptRow(a: SecAttempt) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(a.label, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Chip(a.verdict.name, verdictColor(a.verdict))
        }
        Spacer(Modifier.height(6.dp))
        Text(
            (if (a.connected) "CONNECTED — " else "rejected — ") + a.signature.label +
                (a.statusCode?.let { " · status $it" } ?: "") + (a.reasonCode?.let { " · reason $it" } ?: ""),
            fontSize = 13.sp, color = Color(0xFFE5E7EB),
        )
        if (a.detail.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(a.detail, fontSize = 12.sp, color = Brand.Muted)
        }
        if (a.logLines.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            SelectionContainer {
                Column(Modifier.fillMaxWidth().background(Brand.Bg, RoundedCornerShape(8.dp)).padding(8.dp)) {
                    a.logLines.forEach { Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Brand.Muted) }
                }
            }
        }
    }
}
