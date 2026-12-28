package com.marquis.wifiheatmap

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.marquis.wifiheatmap.data.AppSettings
import com.marquis.wifiheatmap.data.MeasurementPoint
import com.marquis.wifiheatmap.data.NPoint
import com.marquis.wifiheatmap.data.OntDetails
import com.marquis.wifiheatmap.data.SessionRepository
import com.marquis.wifiheatmap.data.SessionStatus
import com.marquis.wifiheatmap.data.TestSession
import com.marquis.wifiheatmap.data.UserStore
import com.marquis.wifiheatmap.data.currentDeviceInfo
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifiheatmap.floorplan.FloorPlanAnalyzer
import com.marquis.wifiheatmap.floorplan.PlanGeometry
import com.marquis.wifiheatmap.floorplan.analyze
import com.marquis.wifiheatmap.heatmap.HeatMetric
import com.marquis.wifiheatmap.heatmap.HeatmapRenderer
import com.marquis.wifiheatmap.radio.ApInfo
import com.marquis.wifiheatmap.radio.CaptureEngine
import com.marquis.wifiheatmap.radio.CellularReader
import com.marquis.wifiheatmap.radio.ThroughputRunner
import com.marquis.wifiheatmap.radio.WifiReader
import com.marquis.wifiheatmap.radio.WifiSnapshot
import com.marquis.wifiheatmap.sync.SyncClient
import com.marquis.wifiheatmap.data.CellSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

data class CaptureUi(
    val pointIndex: Int? = null,
    val running: Boolean = false,
    val elapsed: Int = 0,
    val total: Int = 12,
    val liveRssi: List<Int> = emptyList(),
    /** "" while sampling RSSI, otherwise the running throughput phase (e.g. "↓ Download"). */
    val tputPhase: String = "",
    val liveMbps: Double = 0.0,
    val lastDl: Double? = null,
    val lastUl: Double? = null,
)

class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx get() = getApplication<Application>()
    val repo = SessionRepository(app)
    val users = UserStore(app)
    val settings = AppSettings(app)
    private val wifi = WifiReader(app)
    private val cell = CellularReader(app)
    private val engine = CaptureEngine(wifi, cell)
    val tput = ThroughputRunner(app)

    private val _user = MutableStateFlow(users.currentUser)
    val user: StateFlow<String?> = _user.asStateFlow()

    private val _sessions = MutableStateFlow<List<TestSession>>(emptyList())
    val sessions: StateFlow<List<TestSession>> = _sessions.asStateFlow()

    private val _current = MutableStateFlow<TestSession?>(null)
    val current: StateFlow<TestSession?> = _current.asStateFlow()

    private val _plan = MutableStateFlow<Bitmap?>(null)
    val plan: StateFlow<Bitmap?> = _plan.asStateFlow()
    private var geom: PlanGeometry? = null

    private val _busy = MutableStateFlow<String?>(null)          // non-null = blocking progress text
    val busy: StateFlow<String?> = _busy.asStateFlow()

    private val _live = MutableStateFlow(WifiSnapshot())
    val live: StateFlow<WifiSnapshot> = _live.asStateFlow()

    private val _aps = MutableStateFlow<List<ApInfo>>(emptyList())
    val aps: StateFlow<List<ApInfo>> = _aps.asStateFlow()
    private val _cells = MutableStateFlow<List<CellSnapshot>>(emptyList())
    val cells: StateFlow<List<CellSnapshot>> = _cells.asStateFlow()

    private val _capture = MutableStateFlow(CaptureUi())
    val capture: StateFlow<CaptureUi> = _capture.asStateFlow()
    private var captureJob: Job? = null

    private val _heatmap = MutableStateFlow<Bitmap?>(null)
    val heatmap: StateFlow<Bitmap?> = _heatmap.asStateFlow()
    /** Test Case 2 heatmaps (download / upload), empty when no throughput was measured. */
    private val _tputMaps = MutableStateFlow<Map<HeatMetric, Bitmap>>(emptyMap())
    val tputMaps: StateFlow<Map<HeatMetric, Bitmap>> = _tputMaps.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    init {
        wifi.start()
        refreshSessions()
        viewModelScope.launch(Dispatchers.Default) {
            var tick = 0
            while (isActive) {
                _live.value = wifi.snapshot()
                if (tick % 5 == 0) {
                    _aps.value = wifi.scanResults()
                    cell.refresh()
                    _cells.value = cell.cells()
                }
                tick++
                delay(1000)
            }
        }
    }

    override fun onCleared() {
        wifi.stop()
        super.onCleared()
    }

    fun toast(msg: String) { _messages.tryEmit(msg) }

    // ------------------------------------------------------------------ auth

    fun login(id: String, pw: String): Boolean {
        val acc = users.authenticate(id, pw) ?: return false
        users.currentUser = acc.userId
        _user.value = acc.userId
        return true
    }

    fun logout() {
        users.currentUser = null
        _user.value = null
        _current.value = null
    }

    val isAdmin: Boolean get() = users.users().firstOrNull { it.userId == _user.value }?.role == "admin"

    // ------------------------------------------------------------------ sessions

    fun refreshSessions() {
        viewModelScope.launch(Dispatchers.IO) { _sessions.value = repo.all() }
    }

    private fun update(s: TestSession) {
        _current.value = s
        viewModelScope.launch(Dispatchers.IO) {
            repo.save(s)
            _sessions.value = repo.all()
        }
    }

    fun newSession() {
        val s = TestSession(
            id = UUID.randomUUID().toString(),
            createdBy = _user.value ?: "unknown",
            createdAt = System.currentTimeMillis(),
            device = currentDeviceInfo(),
        )
        _plan.value = null; geom = null; _heatmap.value = null; _tputMaps.value = emptyMap()
        _capture.value = CaptureUi(total = settings.captureSeconds)
        _current.value = s
        autoFillFromWifi()
    }

    fun open(id: String, onLoaded: (TestSession) -> Unit = {}) {
        viewModelScope.launch {
            _busy.value = "Opening survey…"
            val s = withContext(Dispatchers.IO) { repo.load(id) }
            if (s == null) { _busy.value = null; toast("Survey not found"); return@launch }
            val (bmp, hm, g) = withContext(Dispatchers.Default) {
                val b = repo.loadBitmap(id, s.floorPlanFile)
                val h = repo.loadBitmap(id, s.heatmapFile)
                _tputMaps.value = buildMap {
                    repo.loadBitmap(id, s.heatmapDlFile)?.let { put(HeatMetric.DOWNLOAD, it) }
                    repo.loadBitmap(id, s.heatmapUlFile)?.let { put(HeatMetric.UPLOAD, it) }
                }
                Triple(b, h, b?.let { runCatching { FloorPlanAnalyzer.analyze(it).second }.getOrNull() })
            }
            _plan.value = bmp
            geom = g
            _heatmap.value = hm
            _capture.value = CaptureUi(pointIndex = s.points.sortedBy { it.index }.firstOrNull { !it.captured }?.index, total = settings.captureSeconds)
            _current.value = s
            _busy.value = null
            onLoaded(s)
        }
    }

    fun delete(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.delete(id)
            if (_current.value?.id == id) _current.value = null
            _sessions.value = repo.all()
        }
    }

    // ------------------------------------------------------------------ step 4/5: ONT details

    fun updateOnt(o: OntDetails) { _current.value?.let { update(it.copy(ont = o)) } }

    /** Fill channel / frequency / SSID / BSSID / standard / bandwidth from the live association. */
    fun autoFillFromWifi(): Boolean {
        val s = _current.value ?: return false
        val w = wifi.snapshot()
        if (!w.connected) return false
        val o = s.ont.copy(
            ssid = w.ssid.ifBlank { s.ont.ssid },
            bssid = w.bssid.ifBlank { s.ont.bssid },
            channel = w.channel,
            frequencyMhz = w.frequencyMhz,
            channelWidthMhz = if (w.channelWidthMhz > 0) w.channelWidthMhz else s.ont.channelWidthMhz,
            wifiStandard = w.standard.ifBlank { s.ont.wifiStandard },
            wifiTech = w.band ?: s.ont.wifiTech,
        )
        update(s.copy(ont = o))
        return true
    }

    // ------------------------------------------------------------------ step 6/7: floor plan

    fun loadFloorPlan(uri: Uri) {
        val s = _current.value ?: return
        viewModelScope.launch {
            _busy.value = "Analysing layout – walls, corners, doors & gates…"
            try {
                val result = withContext(Dispatchers.Default) {
                    val bmp = decode(uri)
                    val saved = repo.saveBitmap(s.id, "floorplan.jpg", bmp, 94)
                    val (analysis, g) = FloorPlanAnalyzer.analyze(bmp)
                    Triple(bmp, saved.name, analysis to g)
                }
                val (bmp, name, ag) = result
                _plan.value = bmp
                geom = ag.second
                _heatmap.value = null
                _tputMaps.value = emptyMap()
                update(
                    s.copy(
                        floorPlanFile = name, floorPlanWidth = bmp.width, floorPlanHeight = bmp.height,
                        analysis = ag.first, ontPosition = null, points = emptyList(),
                    )
                )
                val a = ag.first
                toast("Detected ${a.corners.size} corners, ${a.doors.count { !it.isGate }} doors, ${a.doors.count { it.isGate }} gates")
            } catch (e: Exception) {
                toast("Could not read layout: ${e.message}")
            } finally {
                _busy.value = null
            }
        }
    }

    private fun decode(uri: Uri): Bitmap {
        val cr = ctx.contentResolver
        val mime = cr.getType(uri) ?: ""
        val bmp = if (mime == "application/pdf") {
            val pfd: ParcelFileDescriptor = cr.openFileDescriptor(uri, "r") ?: error("Cannot open PDF")
            pfd.use { fd ->
                PdfRenderer(fd).use { r ->
                    r.openPage(0).use { page ->
                        val sc = 2200f / max(page.width, page.height)
                        val b = Bitmap.createBitmap((page.width * sc).toInt(), (page.height * sc).toInt(), Bitmap.Config.ARGB_8888)
                        b.eraseColor(Color.WHITE)
                        page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        b
                    }
                }
            }
        } else {
            val src = ImageDecoder.createSource(cr, uri)
            ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width; val h = info.size.height
                val sc = min(1f, 2400f / max(w, h))
                if (sc < 1f) decoder.setTargetSize((w * sc).toInt(), (h * sc).toInt())
            }
        }
        // flatten transparency on white, guarantee ARGB_8888
        val out = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        c.drawColor(Color.WHITE)
        c.drawBitmap(bmp, 0f, 0f, null)
        return out
    }

    /** Step 7/8: ONT snaps to the nearest corner or wall and becomes the radiating reference point. */
    fun placeOnt(tap: NPoint) {
        val s = _current.value ?: return
        val g = geom
        val snapped = if (g != null) FloorPlanAnalyzer.snapToWall(tap, g, s.analysis?.corners ?: emptyList()) else null
        update(s.copy(ontPosition = snapped?.point ?: tap))
        when (snapped?.kind) {
            "corner" -> toast("ONT snapped to corner")
            "wall" -> toast("ONT snapped to wall")
            else -> toast("ONT placed (no wall nearby)")
        }
    }

    // ------------------------------------------------------------------ step 9: measurement points

    fun addPoint(p: NPoint) {
        val s = _current.value ?: return
        if (s.points.size >= 50) { toast("Maximum 50 measurement points"); return }
        val idx = (s.points.maxOfOrNull { it.index } ?: 0) + 1
        update(s.copy(points = s.points + MeasurementPoint(idx, p)))
    }

    fun movePoint(index: Int, p: NPoint) {
        val s = _current.value ?: return
        _current.value = s.copy(points = s.points.map { if (it.index == index) it.copy(pos = p) else it })
    }

    fun commitMove() { _current.value?.let { update(it) } }

    fun removePoint(index: Int) {
        val s = _current.value ?: return
        val left = s.points.filter { it.index != index }.sortedBy { it.index }.mapIndexed { i, mp -> mp.copy(index = i + 1) }
        update(s.copy(points = left))
    }

    fun clearPoints() { _current.value?.let { update(it.copy(points = emptyList())) } }

    fun autoPlace(n: Int) {
        val s = _current.value ?: return
        val g = geom ?: run { toast("Upload a layout first"); return }
        viewModelScope.launch {
            val pts = withContext(Dispatchers.Default) { FloorPlanAnalyzer.autoPlace(g, n) }
            if (pts.isEmpty()) { toast("Couldn't find the building interior – place points manually"); return@launch }
            update(s.copy(points = pts.mapIndexed { i, p -> MeasurementPoint(i + 1, p) }))
            toast("Placed ${pts.size} points along a walking route")
        }
    }

    // ------------------------------------------------------------------ step 10/11: survey

    fun beginSurvey() {
        val s = _current.value ?: return
        val first = s.points.sortedBy { it.index }.firstOrNull { !it.captured }?.index
        _capture.value = CaptureUi(pointIndex = first, total = settings.captureSeconds)
        update(s.copy(status = if (s.status == SessionStatus.DRAFT) SessionStatus.SURVEYING else s.status,
            testStart = if (s.testStart == 0L) System.currentTimeMillis() else s.testStart))
    }

    fun selectPoint(index: Int) {
        if (_capture.value.running) return
        _capture.value = _capture.value.copy(pointIndex = index, elapsed = 0, liveRssi = emptyList())
    }

    fun capture() {
        val idx = _capture.value.pointIndex ?: return
        if (captureJob?.isActive == true) return
        val secs = settings.captureSeconds
        captureJob = viewModelScope.launch {
            _capture.value = CaptureUi(idx, true, 0, secs, emptyList())
            val (samples, servingCell) = withContext(Dispatchers.Default) {
                engine.capture(secs) { el, _, smp ->
                    _capture.value = CaptureUi(idx, true, el, secs, smp.map { it.rssi })
                }
            }
            val s = _current.value ?: return@launch
            val base = s.points.firstOrNull { it.index == idx } ?: return@launch
            var updated = CaptureEngine.summarize(base, samples, servingCell, s.ont.bssid, planned = secs)
            if (!updated.captured) toast(if (samples.isEmpty()) "No Wi-Fi samples – connect the phone to the ONT SSID" else "Wi-Fi was lost during the capture (${samples.size} of $secs samples) – measure point $idx again")
            else if (updated.sampleCount < samples.size) toast("Point $idx: the phone changed AP during the capture – only the main AP is used, better measure again")
            else if (updated.roamed) toast("Point $idx: phone was on a different BSSID (${updated.bssid})")

            // ---- Test Case 2: throughput at the same point
            if (updated.captured && settings.tputMode != "OFF") {
                val rssiList = samples.map { it.rssi }
                val out = tput.run(settings) { phase, mbps ->
                    _capture.value = CaptureUi(idx, true, secs, secs, rssiList, tputPhase = phase, liveMbps = mbps)
                }
                // sanity: over Wi-Fi the result can never exceed the Wi-Fi PHY rate
                val w = wifi.snapshot()
                val phy = maxOf(w.linkSpeedMbps, w.txLinkMbps, w.rxLinkMbps, samples.maxOfOrNull { maxOf(it.linkSpeedMbps, it.txLinkMbps, it.rxLinkMbps) } ?: 0)
                val limit = phy * 1.2 + 5
                val errs = mutableListOf<String>()
                if (out.error.isNotBlank()) errs += out.error
                fun valid(r: com.marquis.wifitest.protocol.ThroughputResult?, tag: String): Boolean {
                    if (r == null || !r.ok) return false
                    if (phy > 0 && r.mbps > limit) {
                        errs += "$tag ${r.mbps} Mbps rejected – higher than the Wi-Fi PHY rate $phy Mbps (test did not run over the ONT Wi-Fi)"
                        return false
                    }
                    return true
                }
                val dlOk = valid(out.dl, "DL")
                val ulOk = valid(out.ul, "UL")
                updated = updated.copy(
                    dlMbps = out.dl?.takeIf { dlOk }?.mbps,
                    ulMbps = out.ul?.takeIf { ulOk }?.mbps,
                    dlPeakMbps = out.dl?.takeIf { dlOk }?.peakMbps,
                    ulPeakMbps = out.ul?.takeIf { ulOk }?.peakMbps,
                    dlBytes = out.dl?.bytes ?: 0,
                    ulBytes = out.ul?.bytes ?: 0,
                    pingMs = out.pingMs,
                    jitterMs = out.jitterMs,
                    phyMbps = phy,
                    tputServer = out.server + (if (out.note.isNotBlank()) " · ${out.note}" else ""),
                    tputStreams = settings.tputStreams,
                    tputSeconds = if (settings.tputMode == "OOKLA") ((out.dl?.durationMs ?: out.ul?.durationMs ?: 0L) / 1000L).toInt() else settings.tputSeconds,
                    tputError = errs.joinToString("; "),
                )
                if (errs.isNotEmpty()) toast("Point $idx throughput: ${errs.first()}")
                else if (out.note.isNotBlank()) toast("Point $idx: ${out.note.substringAfter("→ ").ifBlank { out.note }}")
            }

            val pts = s.points.map { if (it.index == idx) updated else it }
            update(s.copy(points = pts, testStart = if (s.testStart == 0L) System.currentTimeMillis() else s.testStart,
                status = SessionStatus.SURVEYING))
            val next = pts.sortedBy { it.index }.firstOrNull { !it.captured && it.index > idx }?.index
                ?: pts.sortedBy { it.index }.firstOrNull { !it.captured }?.index
            _capture.value = CaptureUi(pointIndex = next ?: idx, running = false, elapsed = secs, total = secs,
                liveRssi = samples.map { it.rssi }, lastDl = updated.dlMbps, lastUl = updated.ulMbps)
        }.also { j ->
            // foreground service + locks during the capture, so minimizing the app does not pause it or hide the BSSID
            val rt = com.marquis.wifiheatmap.cd.TestRuntime.get(ctx)
            rt.capture.value = "Measuring point $idx"
            j.invokeOnCompletion { if (captureJob === j) rt.capture.value = null }
        }
    }

    fun cancelCapture() {
        captureJob?.cancel()
        _capture.value = _capture.value.copy(running = false, elapsed = 0)
    }

    // ------------------------------------------------------------------ step 12/13: heatmap

    /** Renders RSSI (TC1) and – when measured – download/upload (TC2) heatmaps and saves them. */
    private suspend fun renderAll(plan: Bitmap, s: TestSession): TestSession {
        val maps = withContext(Dispatchers.Default) {
            buildMap {
                put(HeatMetric.RSSI, HeatmapRenderer.render(plan, s, geom, settings.autoScale, settings.showWalkPath, HeatMetric.RSSI))
                if (s.points.any { it.dlMbps != null }) put(HeatMetric.DOWNLOAD, HeatmapRenderer.render(plan, s, geom, settings.autoScale, settings.showWalkPath, HeatMetric.DOWNLOAD))
                if (s.points.any { it.ulMbps != null }) put(HeatMetric.UPLOAD, HeatmapRenderer.render(plan, s, geom, settings.autoScale, settings.showWalkPath, HeatMetric.UPLOAD))
            }
        }
        withContext(Dispatchers.IO) {
            repo.saveBitmap(s.id, "heatmap.jpg", maps.getValue(HeatMetric.RSSI).bitmap, 93)
            maps[HeatMetric.DOWNLOAD]?.let { repo.saveBitmap(s.id, "heatmap_dl.jpg", it.bitmap, 93) }
            maps[HeatMetric.UPLOAD]?.let { repo.saveBitmap(s.id, "heatmap_ul.jpg", it.bitmap, 93) }
        }
        _heatmap.value = maps.getValue(HeatMetric.RSSI).bitmap
        _tputMaps.value = maps.filterKeys { it != HeatMetric.RSSI }.mapValues { it.value.bitmap }
        return s.copy(
            heatmapFile = "heatmap.jpg",
            heatmapDlFile = if (HeatMetric.DOWNLOAD in maps) "heatmap_dl.jpg" else null,
            heatmapUlFile = if (HeatMetric.UPLOAD in maps) "heatmap_ul.jpg" else null,
            stats = maps.getValue(HeatMetric.RSSI).stats,
        )
    }

    fun generateHeatmap(onDone: () -> Unit) {
        val s0 = _current.value ?: return
        val plan = _plan.value ?: run { toast("No layout loaded"); return }
        if (s0.capturedCount < 1) { toast("Capture at least one point"); return }
        viewModelScope.launch {
            _busy.value = if (s0.hasThroughput) "Generating RSSI + throughput heatmaps…" else "Generating heatmap…"
            try {
                val s = renderAll(plan, s0.copy(testEnd = System.currentTimeMillis()))
                update(s.copy(status = if (s.status == SessionStatus.SYNCED) SessionStatus.SYNCED else SessionStatus.COMPLETED))
                onDone()
            } catch (e: Exception) {
                toast("Heatmap failed: ${e.message}")
            } finally {
                _busy.value = null
            }
        }
    }

    /** Re-render (e.g. after toggling auto-scale) without changing the test end time. */
    fun rerender() {
        val s = _current.value ?: return
        val plan = _plan.value ?: return
        if (s.capturedCount < 1) return
        viewModelScope.launch {
            _busy.value = "Re-rendering…"
            try { update(renderAll(plan, s)) } finally { _busy.value = null }
        }
    }

    private fun bitmapFor(m: HeatMetric): Bitmap? = if (m == HeatMetric.RSSI) _heatmap.value else _tputMaps.value[m]

    private fun allMaps(): Map<HeatMetric, Bitmap> = buildMap {
        _heatmap.value?.let { put(HeatMetric.RSSI, it) }
        putAll(_tputMaps.value)
    }

    fun exportJpg(metric: HeatMetric = HeatMetric.RSSI) = export("JPG") { s -> bitmapFor(metric)?.let { Exporters.saveJpg(ctx, s, it, metric.fileSuffix) } }
    fun exportCsv() = export("CSV") { s -> Exporters.saveCsv(ctx, s) }
    fun exportPdf() = export("PDF") { s -> Exporters.savePdf(ctx, s, allMaps()) }

    private fun export(kind: String, block: (TestSession) -> Exporters.Saved?) {
        val s = _current.value ?: return
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { block(s) }.getOrNull() }
            toast(if (saved != null) "$kind saved to ${saved.where}" else "$kind export failed – use Share instead")
        }
    }

    fun shareAll() {
        val s = _current.value ?: return
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { Exporters.shareAll(ctx, s, allMaps()) } }
                .onFailure { toast("Share failed: ${it.message}") }
        }
    }

    // ------------------------------------------------------------------ step 14: sync

    private fun client() = SyncClient(settings.scriptUrl, settings.apiKey)

    fun syncCurrent() {
        val s = _current.value ?: return
        viewModelScope.launch { syncOne(s)?.let { _current.value = it } }
    }

    private suspend fun syncOne(s: TestSession): TestSession? {
        if (settings.scriptUrl.isBlank()) { toast("Add the Apps Script URL in Settings first"); return null }
        if (s.heatmapFile == null) { toast("Generate the heatmap before syncing"); return null }
        _syncing.value = true
        try {
            val hm = withContext(Dispatchers.IO) { repo.loadBitmap(s.id, s.heatmapFile) }
            val dlMap = withContext(Dispatchers.IO) { repo.loadBitmap(s.id, s.heatmapDlFile) }
            val ulMap = withContext(Dispatchers.IO) { repo.loadBitmap(s.id, s.heatmapUlFile) }
            val fp = withContext(Dispatchers.IO) { repo.loadBitmap(s.id, s.floorPlanFile) }
            val r = client().syncSession(s, hm, fp, dlMap, ulMap)
            return if (r.ok) {
                val ns = s.copy(status = SessionStatus.SYNCED, syncedAt = System.currentTimeMillis(), driveUrl = r.heatmapUrl)
                withContext(Dispatchers.IO) { repo.save(ns); _sessions.value = repo.all() }
                toast("Synced ${Exporters.baseName(s)} → Sheet & Drive")
                ns
            } else { toast("Sync failed: ${r.message}"); null }
        } finally {
            _syncing.value = false
        }
    }

    fun syncAllPending() {
        viewModelScope.launch {
            val pending = _sessions.value.filter { it.status == SessionStatus.COMPLETED }
            if (pending.isEmpty()) { toast("Nothing to sync – all completed surveys are on the server"); return@launch }
            var ok = 0
            for (s in pending) if (syncOne(s) != null) ok++
            toast("Synced $ok of ${pending.size} survey(s)")
        }
    }

    fun testConnection() {
        viewModelScope.launch {
            val r = client().ping()
            toast(if (r.ok) "Server OK – ${r.message}" else "Connection failed: ${r.message}")
        }
    }

    fun pullUsers() {
        viewModelScope.launch {
            client().pullUsers()
                .onSuccess { list ->
                    if (list.isEmpty()) toast("No users in the sheet")
                    else { users.replaceAll(list); toast("Loaded ${minOf(5, list.size)} user ID(s) from the sheet") }
                }
                .onFailure { toast("Pull failed: ${it.message}") }
        }
    }
}
