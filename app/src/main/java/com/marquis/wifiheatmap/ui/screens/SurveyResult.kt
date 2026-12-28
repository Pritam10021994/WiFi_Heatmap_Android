@file:OptIn(ExperimentalMaterial3Api::class)

package com.marquis.wifiheatmap.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.data.SessionStatus
import com.marquis.wifiheatmap.heatmap.HeatMetric
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import com.marquis.wifiheatmap.radio.WifiMath
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.FloorPlanCanvas
import com.marquis.wifiheatmap.ui.rssiColor
import java.util.Locale

// ============================================================================ STEP 10/11 – SURVEY

@Composable
fun SurveyScreen(vm: AppViewModel, onBack: () -> Unit, onEditPlan: () -> Unit, onDone: () -> Unit) {
    val session by vm.current.collectAsStateWithLifecycle()
    val plan by vm.plan.collectAsStateWithLifecycle()
    val cap by vm.capture.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    KeepScreenOn(cap.running)
    val s = session ?: return
    val bmp = plan ?: return
    var confirmPartial by remember { mutableStateOf(false) }
    val total = s.points.size
    val done = s.capturedCount
    val active = s.points.firstOrNull { it.index == cap.pointIndex }

    Scaffold(
        containerColor = Brand.Bg,
        topBar = {
            AppBar("Survey", "Step 4 of 4 · $done / $total points captured", onBack) {
                IconButton(onClick = onEditPlan, enabled = !cap.running) { Icon(Icons.Rounded.Edit, "Edit points") }
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding())) {
            LinearProgressIndicator(
                progress = { if (total == 0) 0f else done / total.toFloat() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = Brand.Green, trackColor = Brand.Outline,
            )
            Box(Modifier.weight(1f).fillMaxWidth().padding(12.dp).clip(RoundedCornerShape(18.dp))) {
                FloorPlanCanvas(
                    bitmap = bmp,
                    ont = s.ontPosition,
                    ontLabel = s.ont.wifiTech.short,
                    points = s.points,
                    activeIndex = cap.pointIndex,
                    colorByRssi = true,
                    onPointTap = { vm.selectPoint(it) },
                )
            }
            Surface(color = Brand.Surface, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                    if (active == null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.TouchApp, null, tint = Brand.Cyan)
                            Spacer(Modifier.width(8.dp))
                            Text("Tap a point on the layout to measure it.", color = Brand.Muted, fontSize = 13.sp)
                        }
                    } else {
                        CapturePanel(vm, active.index, active.captured, active.avgRssi, active.minRssi, active.maxRssi, cap.running,
                            cap.elapsed, cap.total, cap.liveRssi, live.rssi, live.connected, live.ssid, live.channel, active.roamed,
                            cap.tputPhase, cap.liveMbps, active.dlMbps, active.ulMbps, active.tputError)
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { if (done == total) vm.generateHeatmap(onDone) else confirmPartial = true },
                        enabled = done > 0 && !cap.running,
                        modifier = Modifier.fillMaxWidth().height(54.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = if (done == total && total > 0) Brand.Green else Brand.Primary),
                    ) {
                        Icon(Icons.Rounded.Thermostat, null); Spacer(Modifier.width(8.dp))
                        Text("Submit data & generate heatmap", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (confirmPartial) {
        AlertDialog(
            onDismissRequest = { confirmPartial = false },
            icon = { Icon(Icons.Rounded.Warning, null, tint = Brand.Amber) },
            title = { Text("${total - done} point(s) not captured") },
            text = { Text("The heatmap will be interpolated from the $done captured point(s). Continue anyway?") },
            confirmButton = { TextButton(onClick = { confirmPartial = false; vm.generateHeatmap(onDone) }) { Text("Generate") } },
            dismissButton = { TextButton(onClick = { confirmPartial = false }) { Text("Keep surveying") } },
        )
    }
}

@Composable
private fun CapturePanel(
    vm: AppViewModel, index: Int, captured: Boolean, avg: Double, min: Int, max: Int,
    running: Boolean, elapsed: Int, total: Int, samples: List<Int>,
    liveRssi: Int, connected: Boolean, ssid: String, channel: Int, roamed: Boolean,
    tputPhase: String, liveMbps: Double, dl: Double?, ul: Double?, tputError: String,
) {
    val inTput = running && tputPhase.isNotBlank()
    Row(verticalAlignment = Alignment.CenterVertically) {
        // circular countdown
        Box(Modifier.size(92.dp), contentAlignment = Alignment.Center) {
            val prog = if (running && !inTput) elapsed / total.toFloat() else if (captured || inTput) 1f else 0f
            val ringColor = if (captured && !running) rssiColor(avg) else Brand.Cyan
            Canvas(Modifier.fillMaxSize()) {
                drawArc(Brand.Outline, -90f, 360f, false, style = Stroke(8.dp.toPx(), cap = StrokeCap.Round))
                drawArc(ringColor, -90f, 360f * prog, false, style = Stroke(8.dp.toPx(), cap = StrokeCap.Round))
            }
            val shown = when {
                running && samples.isNotEmpty() -> samples.last()
                captured -> kotlin.math.round(avg).toInt()
                else -> liveRssi
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (inTput) {
                    Text("%.0f".format(Locale.US, liveMbps), fontSize = 24.sp, fontWeight = FontWeight.Black, color = Brand.Cyan)
                    Text("Mbps", fontSize = 11.sp, color = Brand.Muted)
                } else {
                    Text(if (connected || captured) "$shown" else "--", fontSize = 26.sp, fontWeight = FontWeight.Black,
                        color = if (connected || captured) rssiColor(shown.toDouble()) else Brand.Muted)
                    Text(if (running) "${total - elapsed}s" else "dBm", fontSize = 11.sp, color = Brand.Muted)
                }
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text("Point #$index", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Text(
                if (connected) "$ssid · Ch $channel" else "Wi-Fi not connected",
                color = if (connected) Brand.Muted else Brand.Red, fontSize = 12.sp,
            )
            Spacer(Modifier.height(4.dp))
            when {
                inTput -> Text("Throughput test: $tputPhase…", color = Brand.Cyan, fontSize = 13.sp)
                running -> Text("Hold still… sampling RSSI ${elapsed}/${total}s", color = Brand.Cyan, fontSize = 13.sp)
                captured -> Column {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip("avg ${"%.1f".format(Locale.US, avg)}", rssiColor(avg))
                        Chip("min $min", Brand.Muted)
                        Chip("max $max", Brand.Muted)
                    }
                    if (dl != null || ul != null) {
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            dl?.let { Chip("↓ ${"%.0f".format(Locale.US, it)} Mbps", Brand.Cyan) }
                            ul?.let { Chip("↑ ${"%.0f".format(Locale.US, it)} Mbps", Brand.Green) }
                        }
                    }
                    if (tputError.isNotBlank()) Text("Throughput: $tputError", color = Brand.Amber, fontSize = 11.sp, maxLines = 2)
                }
                else -> Text("Walk to the marked point and press Capture.", color = Brand.Muted, fontSize = 13.sp)
            }
            if (roamed && captured) Text("⚠ captured on a different BSSID (mesh/extender?)", color = Brand.Amber, fontSize = 11.sp)
            if (samples.size > 1 && !inTput) Sparkline(samples, Modifier.fillMaxWidth().height(26.dp).padding(top = 6.dp))
        }
    }
    Spacer(Modifier.height(12.dp))
    if (running) {
        OutlinedButton(onClick = { vm.cancelCapture() }, modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(16.dp)) {
            Icon(Icons.Rounded.Close, null); Spacer(Modifier.width(6.dp)); Text("Cancel capture")
        }
    } else {
        FilledTonalButton(
            onClick = { vm.capture() }, enabled = connected,
            modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(16.dp),
        ) {
            val extra = if (vm.settings.tputMode != "OFF") " + throughput" else ""
            Text(if (captured) "Re-capture point #$index$extra" else "Capture #$index (${total}s RSSI$extra)", fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun Sparkline(values: List<Int>, modifier: Modifier) {
    Canvas(modifier) {
        val lo = (values.min() - 2).toFloat(); val hi = (values.max() + 2).toFloat()
        val step = size.width / (values.size - 1).coerceAtLeast(1)
        for (i in 1 until values.size) {
            val y0 = size.height * (1 - (values[i - 1] - lo) / (hi - lo))
            val y1 = size.height * (1 - (values[i] - lo) / (hi - lo))
            drawLine(Brand.Cyan, Offset((i - 1) * step, y0), Offset(i * step, y1), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

// ============================================================================ STEP 12–14 – RESULT

@Composable
fun ResultScreen(vm: AppViewModel, onBack: () -> Unit, onHome: () -> Unit, onEditSurvey: () -> Unit) {
    val session by vm.current.collectAsStateWithLifecycle()
    val heatRssi by vm.heatmap.collectAsStateWithLifecycle()
    val tputMaps by vm.tputMaps.collectAsStateWithLifecycle()
    val syncing by vm.syncing.collectAsStateWithLifecycle()
    val s = session ?: return
    var metric by remember { mutableStateOf(HeatMetric.RSSI) }
    val available = listOf(HeatMetric.RSSI) + tputMaps.keys.sortedBy { it.ordinal }
    if (metric !in available) metric = HeatMetric.RSSI
    val heat = if (metric == HeatMetric.RSSI) heatRssi else tputMaps[metric]
    var autoScale by remember { mutableStateOf(vm.settings.autoScale) }
    var walkPath by remember { mutableStateOf(vm.settings.showWalkPath) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }

    Scaffold(
        containerColor = Brand.Bg,
        topBar = {
            AppBar("Heatmap", "${s.ont.model} · ${s.ont.firmware} · ${s.ont.wifiTech.label}", onBack) {
                IconButton(onClick = onEditSurvey) { Icon(Icons.Rounded.Edit, "Back to survey") }
                IconButton(onClick = onHome) { Icon(Icons.Rounded.Home, "Home") }
            }
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (available.size > 1) item {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    available.forEachIndexed { i, m ->
                        SegmentedButton(
                            selected = metric == m, onClick = { metric = m },
                            shape = SegmentedButtonDefaults.itemShape(i, available.size),
                        ) { Text(when (m) { HeatMetric.RSSI -> "RSSI"; HeatMetric.DOWNLOAD -> "↓ Download"; HeatMetric.UPLOAD -> "↑ Upload" }) }
                    }
                }
            }
            item {
                Box(
                    Modifier.fillMaxWidth().height(380.dp).padding(horizontal = 12.dp).clip(RoundedCornerShape(18.dp))
                        .background(Color(0xFFE9ECF1))
                        .pointerInput(Unit) {
                            detectTransformGestures { _, p, z, _ ->
                                zoom = (zoom * z).coerceIn(1f, 6f)
                                pan = if (zoom == 1f) Offset.Zero else pan + p
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val h = heat
                    if (h == null) CircularProgressIndicator()
                    else Image(
                        bitmap = remember(h) { h.asImageBitmap() }, contentDescription = "Heatmap",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().graphicsLayer {
                            scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y
                        },
                    )
                }
            }
            item {
                val st = s.stats
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile("≥ −67 dBm", st?.let { "${it.coverageGoodPct}%" } ?: "—", Brand.Green, Modifier.weight(1f))
                    StatTile("≥ −75 dBm", st?.let { "${it.coverageFairPct}%" } ?: "—", Brand.Amber, Modifier.weight(1f))
                    val avg = s.captured.map { it.avgRssi }.average()
                    StatTile("Avg RSSI", if (s.captured.isEmpty()) "—" else "%.1f".format(Locale.US, avg), rssiColor(avg), Modifier.weight(1f))
                }
                if (s.hasThroughput) {
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatTile("Avg ↓ Mbps", s.avgDl?.let { "%.0f".format(Locale.US, it) } ?: "—", Brand.Cyan, Modifier.weight(1f))
                        StatTile("Avg ↑ Mbps", s.avgUl?.let { "%.0f".format(Locale.US, it) } ?: "—", Brand.Green, Modifier.weight(1f))
                        StatTile("Min ↓ Mbps", s.points.mapNotNull { it.dlMbps }.minOrNull()?.let { "%.0f".format(Locale.US, it) } ?: "—",
                            Brand.Amber, Modifier.weight(1f))
                    }
                }
            }
            item {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Text("Download", color = Brand.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { vm.exportJpg(metric) }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.Image, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("JPG")
                        }
                        FilledTonalButton(onClick = { vm.exportCsv() }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.GridOn, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("CSV")
                        }
                        FilledTonalButton(onClick = { vm.exportPdf() }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.PictureAsPdf, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("PDF")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { vm.shareAll() }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                        Icon(Icons.Rounded.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Share JPG + CSV + PDF")
                    }
                    Spacer(Modifier.height(10.dp))
                    val synced = s.status == SessionStatus.SYNCED
                    Button(
                        onClick = { vm.syncCurrent() }, enabled = !syncing,
                        modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = if (synced) Brand.Green else Brand.Primary),
                    ) {
                        if (syncing) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                        else Icon(if (synced) Icons.Rounded.CloudDone else Icons.Rounded.CloudUpload, null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when { syncing -> "Syncing to Google Sheet & Drive…"; synced -> "Synced · tap to re-sync"; else -> "Sync to server (Sheet + Drive)" },
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto colour scale (data-driven)", Modifier.weight(1f), fontSize = 14.sp)
                        Switch(checked = autoScale, onCheckedChange = { autoScale = it; vm.settings.autoScale = it; vm.rerender() })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Show walking route", Modifier.weight(1f), fontSize = 14.sp)
                        Switch(checked = walkPath, onCheckedChange = { walkPath = it; vm.settings.showWalkPath = it; vm.rerender() })
                    }
                }
            }
            item {
                Text("Point-by-point readings", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    listOf("#" to 0.6f, "Avg" to 1f, "Min" to 0.8f, "Max" to 0.8f, "SD" to 0.7f, "↓" to 0.9f, "↑" to 0.9f).forEach { (t, w) ->
                        Text(t, Modifier.weight(w), color = Brand.Muted, fontSize = 12.sp)
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Brand.Outline)
            }
            items(s.points.sortedBy { it.index }, key = { it.index }) { p ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${p.index}", Modifier.weight(0.6f), fontWeight = FontWeight.Bold)
                    if (p.captured) {
                        Text("%.1f".format(Locale.US, p.avgRssi), Modifier.weight(1f), color = rssiColor(p.avgRssi), fontWeight = FontWeight.Bold)
                        Text("${p.minRssi}", Modifier.weight(0.8f), fontSize = 13.sp)
                        Text("${p.maxRssi}", Modifier.weight(0.8f), fontSize = 13.sp)
                        Text("${p.stdDev}", Modifier.weight(0.7f), fontSize = 13.sp)
                        Text(p.dlMbps?.let { "%.0f".format(Locale.US, it) } ?: "—", Modifier.weight(0.9f), fontSize = 13.sp, color = Brand.Cyan)
                        Text(p.ulMbps?.let { "%.0f".format(Locale.US, it) } ?: "—", Modifier.weight(0.9f), fontSize = 13.sp, color = Brand.Green)
                    } else {
                        Text("not captured", Modifier.weight(5.1f), color = Brand.Muted, fontSize = 13.sp)
                    }
                }
            }
            item { Spacer(Modifier.height(32.dp).navigationBarsPadding()) }
        }
    }
}

@Composable
private fun StatTile(label: String, value: String, color: Color, modifier: Modifier) {
    Surface(modifier, color = Brand.Surface, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text(value, color = color, fontWeight = FontWeight.Black, fontSize = 20.sp)
            Text(label, color = Brand.Muted, fontSize = 11.sp)
        }
    }
}
