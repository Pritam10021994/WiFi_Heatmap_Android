@file:OptIn(ExperimentalMaterial3Api::class)

package com.marquis.wifiheatmap.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marquis.wifiheatmap.AppViewModel
import com.marquis.wifiheatmap.data.WifiTech
import com.marquis.wifiheatmap.radio.WifiMath
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Chip
import com.marquis.wifiheatmap.ui.Dot
import com.marquis.wifiheatmap.ui.FloorPlanCanvas
import com.marquis.wifiheatmap.ui.KeyValue
import com.marquis.wifiheatmap.ui.SectionCard
import kotlin.math.roundToInt

// ============================================================================ STEP 4/5 – ONT DETAILS

@Composable
fun OntDetailsScreen(vm: AppViewModel, onBack: () -> Unit, onNext: () -> Unit) {
    val session by vm.current.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val s = session ?: return
    val ont = s.ont

    LaunchedEffect(live.connected, live.channel) {
        if (live.connected && (ont.channel == 0 || ont.channel != live.channel) && s.testStart == 0L) vm.autoFillFromWifi()
    }

    Scaffold(
        containerColor = Brand.Bg,
        topBar = { AppBar("ONT details", "Step 1 of 4 · Device under test", onBack) },
        bottomBar = {
            Surface(color = Brand.Bg) {
                Button(
                    onClick = onNext,
                    enabled = ont.model.isNotBlank() && ont.firmware.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text("Next · Upload home layout", fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(8.dp))
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, null)
                }
            }
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SectionCard(title = "DEVICE UNDER TEST") {
                OutlinedTextField(ont.model, { vm.updateOnt(ont.copy(model = it)) }, label = { Text("ONT model *") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(ont.firmware, { vm.updateOnt(ont.copy(firmware = it)) }, label = { Text("Firmware version *") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(14.dp))
                Text("Wi-Fi technology under test", color = Brand.Muted, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    WifiTech.entries.forEachIndexed { i, t ->
                        SegmentedButton(
                            selected = ont.wifiTech == t,
                            onClick = { vm.updateOnt(ont.copy(wifiTech = t)) },
                            shape = SegmentedButtonDefaults.itemShape(i, WifiTech.entries.size),
                        ) { Text(t.label) }
                    }
                }
                if (live.connected && live.band != null && live.band != ont.wifiTech) {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Warning, null, tint = Brand.Amber, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Phone is on ${live.band!!.label}. Join the ONT's ${ont.wifiTech.label} SSID before testing.",
                            color = Brand.Amber, fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(ont.serialNumber, { vm.updateOnt(ont.copy(serialNumber = it)) }, label = { Text("ONT serial no. (optional)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(ont.location, { vm.updateOnt(ont.copy(location = it)) }, label = { Text("Site / customer / lab bench (optional)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(ont.notes, { vm.updateOnt(ont.copy(notes = it)) }, label = { Text("Notes (optional)") },
                    modifier = Modifier.fillMaxWidth(), minLines = 2)
            }

            SectionCard(title = "AUTO-DETECTED ON CONNECTION") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dot(if (live.connected) Brand.Green else Brand.Red)
                    Spacer(Modifier.width(8.dp))
                    Text(if (live.connected) "Live link · ${live.rssi} dBm" else "Not connected", Modifier.weight(1f), fontSize = 13.sp)
                    TextButton(onClick = { if (!vm.autoFillFromWifi()) vm.toast("Connect to the ONT Wi-Fi first") }) {
                        Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Re-detect")
                    }
                }
                KeyValue("Channel", if (ont.channel > 0) "${ont.channel}" else "—")
                KeyValue("Frequency", if (ont.frequencyMhz > 0) "${ont.frequencyMhz} MHz (${WifiMath.bandLabel(ont.frequencyMhz)})" else "—")
                KeyValue("Channel width", if (ont.channelWidthMhz > 0) "${ont.channelWidthMhz} MHz" else "—")
                KeyValue("Standard", ont.wifiStandard)
                KeyValue("SSID", ont.ssid)
                KeyValue("BSSID", ont.bssid)
            }

            SectionCard(title = "TEST TIMING") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Schedule, null, tint = Brand.Cyan)
                    Spacer(Modifier.width(10.dp))
                    Text("Start time is stamped automatically when the survey starts; completion when you submit the data and generate the heatmap.",
                        color = Brand.Muted, fontSize = 13.sp)
                }
                Spacer(Modifier.height(6.dp))
                KeyValue("Tester", s.createdBy)
                KeyValue("Probe phone", "${s.device.manufacturer} ${s.device.model} · Android ${s.device.androidVersion}")
                KeyValue("Phone firmware", s.device.buildFirmware)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

// ============================================================================ STEP 6–9 – LAYOUT, ONT, POINTS

@Composable
fun PlanScreen(vm: AppViewModel, onBack: () -> Unit, onStart: () -> Unit) {
    val session by vm.current.collectAsStateWithLifecycle()
    val plan by vm.plan.collectAsStateWithLifecycle()
    val s = session ?: return
    var mode by rememberSaveable { mutableStateOf(if (s.ontPosition == null) 0 else 1) }   // 0 = ONT, 1 = points
    var showFeatures by rememberSaveable { mutableStateOf(true) }
    var selected by remember { mutableStateOf<Int?>(null) }
    var autoDialog by remember { mutableStateOf(false) }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) { vm.loadFloorPlan(uri); mode = 0 }
    }
    val pickDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { vm.loadFloorPlan(uri); mode = 0 }
    }

    val bmp = plan
    Scaffold(
        containerColor = Brand.Bg,
        topBar = {
            AppBar(
                "Home layout",
                if (bmp == null) "Step 2 of 4 · Upload drawing" else if (mode == 0) "Step 2 of 4 · Place the ONT" else "Step 3 of 4 · Measurement points",
                onBack,
            ) {
                if (bmp != null) {
                    IconButton(onClick = { showFeatures = !showFeatures }) {
                        Icon(if (showFeatures) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff, "Detected features")
                    }
                    IconButton(onClick = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                        Icon(Icons.Rounded.SwapHoriz, "Replace layout")
                    }
                }
            }
        },
    ) { pad ->
        if (bmp == null) {
            Column(
                Modifier.fillMaxSize().padding(pad).padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.size(96.dp).clip(RoundedCornerShape(28.dp)).background(Brand.Primary.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Image, null, tint = Brand.Primary, modifier = Modifier.size(48.dp))
                }
                Spacer(Modifier.height(20.dp))
                Text("Upload the home / building layout", fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "A drawing with rooms, kitchen, living room and bathrooms. The app will detect walls, corners, doors and main gates automatically.",
                    color = Brand.Muted, fontSize = 14.sp,
                )
                Spacer(Modifier.height(28.dp))
                Button(
                    onClick = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp),
                ) { Icon(Icons.Rounded.Image, null); Spacer(Modifier.width(8.dp)); Text("Choose image (JPG / PNG)") }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { pickDoc.launch(arrayOf("application/pdf", "image/*")) },
                    modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp),
                ) { Icon(Icons.Rounded.PictureAsPdf, null); Spacer(Modifier.width(8.dp)); Text("Import PDF / file") }
            }
            return@Scaffold
        }

        Column(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding())) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                SegmentedButton(selected = mode == 0, onClick = { mode = 0 }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("① Place ONT") }
                SegmentedButton(
                    selected = mode == 1, onClick = { if (s.ontPosition != null) mode = 1 else vm.toast("Place the ONT first") },
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                ) { Text("② Points (${s.points.size}/50)") }
            }
            if (showFeatures && s.analysis != null) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip("● ${s.analysis.corners.size} corners", Brand.Amber)
                    Chip("▬ ${s.analysis.doors.count { !it.isGate }} doors", Brand.Green)
                    Chip("▬ ${s.analysis.doors.count { it.isGate }} gates", androidx.compose.ui.graphics.Color(0xFFD946EF))
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().padding(12.dp).clip(RoundedCornerShape(18.dp))) {
                FloorPlanCanvas(
                    bitmap = bmp,
                    analysis = s.analysis,
                    showFeatures = showFeatures,
                    ont = s.ontPosition,
                    ontLabel = s.ont.wifiTech.short,
                    points = s.points,
                    activeIndex = selected,
                    dragEnabled = mode == 1,
                    onTap = { p ->
                        if (mode == 0) vm.placeOnt(p) else { vm.addPoint(p); selected = null }
                    },
                    onPointTap = { idx ->
                        if (mode == 1) selected = if (selected == idx) null else idx
                        else s.points.firstOrNull { it.index == idx }?.let { vm.placeOnt(it.pos) }
                    },
                    onDragPoint = { idx, p -> vm.movePoint(idx, p) },
                    onDragEnd = { vm.commitMove() },
                )
            }
            Surface(color = Brand.Surface, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                    if (mode == 0) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Router, null, tint = Brand.Green)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                if (s.ontPosition == null) "Tap a wall or corner where the ONT is installed. It snaps to the nearest detected wall/corner."
                                else "ONT set as the Wi-Fi radiating reference point. Tap elsewhere to move it.",
                                color = Brand.Muted, fontSize = 13.sp,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = { mode = 1 }, enabled = s.ontPosition != null,
                            modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp),
                        ) { Text("Confirm ONT position"); Spacer(Modifier.width(8.dp)); Icon(Icons.AutoMirrored.Rounded.ArrowForward, null) }
                    } else {
                        val sel = selected
                        Text(
                            if (sel != null) "Point #$sel selected – drag to move or delete it."
                            else "Tap to drop measurement points (1–50) in the order you will walk. Drag to adjust, pinch to zoom.",
                            color = Brand.Muted, fontSize = 13.sp,
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { autoDialog = true }, modifier = Modifier.weight(1f)) {
                                Icon(Icons.Rounded.AutoAwesome, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Auto")
                            }
                            FilledTonalButton(
                                onClick = {
                                    if (sel != null) { vm.removePoint(sel); selected = null }
                                    else s.points.maxByOrNull { it.index }?.let { vm.removePoint(it.index) }
                                },
                                enabled = s.points.isNotEmpty(), modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.Undo, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                                Text(if (sel != null) "Delete #$sel" else "Undo")
                            }
                            FilledTonalButton(onClick = { vm.clearPoints(); selected = null }, enabled = s.points.isNotEmpty(), modifier = Modifier.weight(1f)) {
                                Icon(Icons.Rounded.DeleteSweep, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Clear")
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = onStart, enabled = s.points.isNotEmpty() && s.ontPosition != null,
                            modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp),
                        ) { Text("Start test · ${s.points.size} point(s)", fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }
    }

    if (autoDialog) {
        var n by remember { mutableFloatStateOf(15f) }
        AlertDialog(
            onDismissRequest = { autoDialog = false },
            title = { Text("Auto-place points") },
            text = {
                Column {
                    Text("Spread ${n.roundToInt()} points evenly across the rooms as a serpentine walking route. This replaces current points.",
                        color = Brand.Muted, fontSize = 13.sp)
                    Slider(value = n, onValueChange = { n = it }, valueRange = 5f..50f, steps = 44)
                }
            },
            confirmButton = { TextButton(onClick = { vm.autoPlace(n.roundToInt()); autoDialog = false; selected = null }) { Text("Place") } },
            dismissButton = { TextButton(onClick = { autoDialog = false }) { Text("Cancel") } },
        )
    }
}
