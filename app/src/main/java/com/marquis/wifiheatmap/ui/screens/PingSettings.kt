@file:OptIn(ExperimentalMaterial3Api::class)

package com.marquis.wifiheatmap.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifitest.protocol.CdConfig

/** Packet-size presets for −/+ (0 = auto). 1472 / 1452 = largest unfragmented IPv4 / IPv6 echo on a 1500-byte MTU. */
private val SIZES = listOf(0, 16, 32, 56, 64, 100, 128, 256, 512, 1000, 1024, 1232, 1400, 1452, 1472, 1480, 1500, 2000, 4000, 8000, 16000, 32000, 65000)

/**
 * Test Case 3 · Step 5 "Ping settings" (full screen). Packet size, TTL and Don't-Fragment only apply to ICMP;
 * Port applies to TCP / HTTP / HTTPS; "Treat ECONNREFUSED as reached" only to TCP.
 */
@Composable
fun PingSettingsDialog(cfg: CdConfig, enabled: Boolean, onChange: (CdConfig) -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            containerColor = Brand.Bg,
            topBar = {
                AppBar("Ping settings", cfg.pingDescribe(), onBack = onDismiss) {
                    IconButton(onClick = {
                        val d = CdConfig()
                        onChange(cfg.copy(
                            pingIpVersion = d.pingIpVersion, pingType = d.pingType, pingCount = d.pingCount,
                            pingIntervalMs = d.pingIntervalMs, pingTimeoutMs = d.pingTimeoutMs, pingGeneralTimeoutSec = d.pingGeneralTimeoutSec,
                            pingPacketSize = d.pingPacketSize, pingTtl = d.pingTtl, pingDf = d.pingDf, pingPort = d.pingPort,
                            pingRefusedAsReached = d.pingRefusedAsReached, pingResolveNames = d.pingResolveNames,
                            ipv4Target = d.ipv4Target, ipv6Target = d.ipv6Target,
                        ))
                    }, enabled = enabled) { Icon(Icons.Rounded.Refresh, "Reset to defaults") }
                }
            },
        ) { pad ->
            val icmp = cfg.isIcmp
            LazyColumn(Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp)) {
                item {
                    Group("IP Version") {
                        Segments(listOf("AUTO", "IPV4", "IPV6"), cfg.pingIpVersion, enabled) { onChange(cfg.copy(pingIpVersion = it)) }
                        Caption(when (cfg.pingIpVersion) {
                            "IPV4" -> "Only the IPv4 target is pinged."
                            "IPV6" -> "Only the IPv6 target is pinged."
                            else -> "IPv4 target, then the IPv4→IPv6 gap, then the IPv6 target (Test Case 3)."
                        })
                    }
                }
                item {
                    Group("Ping Type") {
                        Segments(listOf("ICMP", "TCP", "HTTP", "HTTPS"), cfg.pingType, enabled) { onChange(cfg.copy(pingType = it)) }
                        Caption(when (cfg.pingType) {
                            "TCP" -> "Time of the TCP handshake (SYN → SYN/ACK) to the port below."
                            "HTTP" -> "Time to the first HTTP response (HEAD /) on a fresh connection."
                            "HTTPS" -> "Time to the first HTTPS response (TCP + TLS + HEAD /) on a fresh connection."
                            else -> "ICMP echo request / reply – same as the ping command."
                        })
                    }
                }
                item {
                    Group("Targets") {
                        OutlinedTextField(cfg.ipv4Target, { onChange(cfg.copy(ipv4Target = it.trim())) }, label = { Text("IPv4 target") },
                            singleLine = true, enabled = enabled && cfg.pingV4, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(cfg.ipv6Target, { onChange(cfg.copy(ipv6Target = it.trim())) }, label = { Text("IPv6 target") },
                            singleLine = true, enabled = enabled && cfg.pingV6, modifier = Modifier.fillMaxWidth())
                    }
                }
                item { Stepper("Requests Count", null, cfg.pingCount, enabled, 1, 100, 1) { onChange(cfg.copy(pingCount = it)) } }
                item { Stepper("Interval", "Delay between pings · ms", cfg.pingIntervalMs, enabled, 100, 5000, 100) { onChange(cfg.copy(pingIntervalMs = it)) } }
                item { Stepper("Request Timeout", "Maximum wait for a reply · ms", cfg.pingTimeoutMs, enabled, 200, 10_000, 500) { onChange(cfg.copy(pingTimeoutMs = it)) } }
                item {
                    Stepper("General Timeout", "Overall session timeout · s", cfg.pingGeneralTimeoutSec, enabled, 0, 3600, 5, zero = "∞") {
                        onChange(cfg.copy(pingGeneralTimeoutSec = it))
                    }
                }
                item {
                    Stepper("Packet Size", "ICMP payload · bytes", cfg.pingPacketSize, enabled && icmp, 0, 65_000, presets = SIZES, zero = "auto") {
                        onChange(cfg.copy(pingPacketSize = it))
                    }
                }
                item { Stepper("Time To Live", "Max hops for a probe", cfg.pingTtl, enabled && icmp, 0, 255, 1, zero = "auto") { onChange(cfg.copy(pingTtl = it)) } }
                item {
                    Group("Don't Fragment Flag", dim = !icmp) {
                        Segments(listOf("DONT", "DO", "WANT"), cfg.pingDf, enabled && icmp) { onChange(cfg.copy(pingDf = it)) }
                        Caption(when (cfg.pingDf) {
                            "DO" -> "Always set the DF bit – packets larger than the path MTU fail (MTU test)."
                            "WANT" -> "Path-MTU discovery – DF set, Android fragments if the path needs it."
                            else -> "Never set the DF bit — fragmentation allowed."
                        } + if (!icmp) "  (ICMP only)" else "")
                    }
                }
                item {
                    Stepper("Port", if (icmp) "TCP / HTTP / HTTPS only" else "0 = default (${if (cfg.pingType == "HTTPS") 443 else 80})",
                        cfg.pingPort, enabled && !icmp, 0, 65_535, 1, zero = "${cfg.effectivePort}") {
                        onChange(cfg.copy(pingPort = it))
                    }
                }
                item {
                    Toggle("Treat ECONNREFUSED as reached", "TCP only – a closed port still proves the host answered",
                        cfg.pingRefusedAsReached, enabled && cfg.pingType == "TCP") { onChange(cfg.copy(pingRefusedAsReached = it)) }
                }
                item {
                    Toggle("Resolve Host Names", if (cfg.pingResolveNames) "Host names are resolved with the Wi-Fi DNS" else "Targets must be IP addresses (DNS never used)",
                        cfg.pingResolveNames, enabled) { onChange(cfg.copy(pingResolveNames = it)) }
                }
                item {
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Done") }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun Group(title: String, dim: Boolean = false, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp).alpha(if (dim) 0.45f else 1f)) {
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        content()
    }
    HorizontalDivider(color = Brand.Outline)
}

@Composable
private fun Caption(t: String) = Text(t, color = Brand.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))

@Composable
private fun Segments(options: List<String>, selected: String, enabled: Boolean, onPick: (String) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, o ->
            SegmentedButton(
                selected = selected == o, onClick = { onPick(o) }, enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(i, options.size), icon = {},
            ) { Text(o, fontFamily = FontFamily.Monospace, fontSize = 13.sp) }
        }
    }
}

@Composable
private fun Stepper(
    title: String, caption: String?, value: Int, enabled: Boolean, min: Int, max: Int, step: Int = 1,
    presets: List<Int>? = null, zero: String? = null, onChange: (Int) -> Unit,
) {
    fun show(v: Int) = if (v == 0 && zero != null) zero else v.toString()
    var text by remember(value, enabled) { mutableStateOf(show(value)) }
    fun commit(v: Int) { val c = v.coerceIn(min, max); text = show(c); onChange(c) }
    val dec = { if (presets != null) commit(presets.lastOrNull { it < value } ?: min) else commit(value - step) }
    val inc = { if (presets != null) commit(presets.firstOrNull { it > value } ?: max) else commit(value + step) }
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp).alpha(if (enabled) 1f else 0.45f), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            if (caption != null) Text(caption, color = Brand.Muted, fontSize = 12.sp)
        }
        Row(
            Modifier.height(44.dp).clip(RoundedCornerShape(6.dp)).border(1.dp, Brand.Outline, RoundedCornerShape(6.dp)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = dec, enabled = enabled && value > min, modifier = Modifier.width(48.dp).fillMaxHeight().background(Brand.SurfaceHi)) {
                Text("−", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
            Box(Modifier.width(108.dp), contentAlignment = Alignment.Center) {
                BasicTextField(
                    value = text,
                    onValueChange = { t ->
                        val d = t.filter { it.isDigit() }.take(6)
                        text = d
                        d.toIntOrNull()?.let { if (it in min..max) onChange(it) }
                        if (d.isEmpty() && zero != null && min == 0) onChange(0)
                    },
                    enabled = enabled,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = TextStyle(color = Color(0xFFE5E7EB), fontFamily = FontFamily.Monospace, fontSize = 16.sp, textAlign = TextAlign.Center),
                    cursorBrush = SolidColor(Brand.Cyan),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            TextButton(onClick = inc, enabled = enabled && value < max, modifier = Modifier.width(48.dp).fillMaxHeight().background(Brand.SurfaceHi)) {
                Text("+", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
    HorizontalDivider(color = Brand.Outline)
}

@Composable
private fun Toggle(title: String, caption: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp).alpha(if (enabled) 1f else 0.45f), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            Text(caption, color = Brand.Muted, fontSize = 12.sp)
        }
        Switch(checked, onChange, enabled = enabled)
    }
    HorizontalDivider(color = Brand.Outline)
}
