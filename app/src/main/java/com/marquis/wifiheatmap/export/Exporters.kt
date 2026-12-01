package com.marquis.wifiheatmap.export

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.marquis.wifiheatmap.data.TestSession
import com.marquis.wifiheatmap.heatmap.HeatMetric
import com.marquis.wifiheatmap.radio.WifiMath
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Exporters {

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private fun clean(s: String) = s.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifBlank { "NA" }

    /** "<ont_model>_<ont_Firmware>_<WiFi_Tech>_Date" */
    fun baseName(s: TestSession): String {
        val tech = s.ont.wifiTech.label.replace(" ", "")
        val day = dayFmt.format(Date(if (s.testStart > 0) s.testStart else s.createdAt))
        return "${clean(s.ont.model)}_${clean(s.ont.firmware)}_${tech}_$day"
    }

    fun fmt(ts: Long): String = if (ts > 0) tsFmt.format(Date(ts)) else ""

    private fun csvCell(v: Any?): String {
        val t = v?.toString() ?: ""
        return if (t.contains(',') || t.contains('"') || t.contains('\n')) "\"" + t.replace("\"", "\"\"") + "\"" else t
    }

    fun csv(s: TestSession): String {
        val sb = StringBuilder()
        fun kv(k: String, v: Any?) { sb.append(csvCell(k)).append(',').append(csvCell(v)).append('\n') }
        sb.append("ONT WiFi Heatmap Report\n")
        kv("Session ID", s.id)
        kv("ONT Model", s.ont.model)
        kv("ONT Firmware", s.ont.firmware)
        kv("WiFi Technology", s.ont.wifiTech.label)
        kv("Channel", s.ont.channel)
        kv("Frequency (MHz)", s.ont.frequencyMhz)
        kv("Channel Width (MHz)", s.ont.channelWidthMhz)
        kv("WiFi Standard", s.ont.wifiStandard)
        kv("SSID", s.ont.ssid)
        kv("BSSID", s.ont.bssid)
        kv("ONT Serial", s.ont.serialNumber)
        kv("Site / Location", s.ont.location)
        kv("Test Start", fmt(s.testStart))
        kv("Test End", fmt(s.testEnd))
        kv("Tester", s.createdBy)
        kv("Phone", "${s.device.manufacturer} ${s.device.model}")
        kv("Phone Android / Firmware", "Android ${s.device.androidVersion} (API ${s.device.sdkInt}) / ${s.device.buildFirmware}")
        if (s.hasThroughput) {
            kv("Avg download (Mbps)", s.avgDl?.let { "%.1f".format(Locale.US, it) })
            kv("Avg upload (Mbps)", s.avgUl?.let { "%.1f".format(Locale.US, it) })
            kv("Throughput server", s.points.firstOrNull { it.tputServer.isNotBlank() }?.tputServer)
        }
        s.stats?.let {
            kv("Coverage >= -67 dBm (%)", it.coverageGoodPct)
            kv("Coverage >= -75 dBm (%)", it.coverageFairPct)
            kv("Path-loss exponent", it.pathLossExponent)
            kv("Wall loss (dB)", it.wallLossDb)
        }
        sb.append('\n')
        sb.append("Point,X (norm),Y (norm),Avg RSSI (dBm),Min,Max,Median,Std Dev,Samples,Quality,Avg Link (Mbps),Channel,Freq (MHz),BSSID,Roamed,Captured At,")
        sb.append("Cell RAT,Cell PCI,Cell ARFCN,Cell Band,RSRP,RSRQ,SINR,")
        sb.append("DL (Mbps),UL (Mbps),DL peak,UL peak,Throughput server,Streams,Seconds,Throughput error,Ping (ms),Jitter (ms),Wi-Fi PHY (Mbps),DL bytes,UL bytes\n")
        for (p in s.points.sortedBy { it.index }) {
            val cell = p.cell
            val row = listOf(
                p.index, "%.4f".format(Locale.US, p.pos.x), "%.4f".format(Locale.US, p.pos.y),
                if (p.captured) p.avgRssi else "", if (p.captured) p.minRssi else "", if (p.captured) p.maxRssi else "",
                if (p.captured) p.medianRssi else "", if (p.captured) p.stdDev else "", p.sampleCount,
                if (p.captured) WifiMath.quality(p.avgRssi) else "not captured",
                if (p.captured) p.avgLinkSpeed else "", p.channel.takeIf { it > 0 } ?: "", p.frequencyMhz.takeIf { it > 0 } ?: "",
                p.bssid, if (p.roamed) "YES" else "", fmt(p.capturedAt),
                cell?.rat ?: "", cell?.pci ?: "", cell?.arfcn ?: "", cell?.band ?: "", cell?.rsrp ?: "", cell?.rsrq ?: "", cell?.sinr ?: "",
                p.dlMbps ?: "", p.ulMbps ?: "", p.dlPeakMbps ?: "", p.ulPeakMbps ?: "", p.tputServer,
                p.tputStreams.takeIf { it > 0 } ?: "", p.tputSeconds.takeIf { it > 0 } ?: "", p.tputError,
                p.pingMs ?: "", p.jitterMs ?: "", p.phyMbps.takeIf { it > 0 } ?: "", p.dlBytes.takeIf { it > 0 } ?: "", p.ulBytes.takeIf { it > 0 } ?: "",
            )
            sb.append(row.joinToString(",") { csvCell(it) }).append('\n')
        }
        return sb.toString()
    }

    /** A4 PDF: page 1 summary + heatmap, following pages point-by-point table. */
    fun pdf(s: TestSession, maps: Map<HeatMetric, Bitmap>, out: File) {
        val heatmap = maps[HeatMetric.RSSI]
        val doc = PdfDocument()
        val W = 595; val H = 842; val m = 36f
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 18f; typeface = Typeface.DEFAULT_BOLD; color = Color.rgb(15, 23, 42) }
        val h2 = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f; typeface = Typeface.DEFAULT_BOLD; color = Color.rgb(15, 23, 42) }
        val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9f; color = Color.rgb(55, 65, 81) }
        val muted = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 8f; color = Color.rgb(120, 128, 140) }
        val line = Paint().apply { color = Color.rgb(226, 232, 240); strokeWidth = 0.7f }
        val th = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 8.5f; typeface = Typeface.DEFAULT_BOLD; color = Color.rgb(15, 23, 42) }

        var pageNo = 1
        var page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, pageNo).create())
        var c = page.canvas
        c.drawText("ONT WiFi Coverage Report", m, m + 14, title)
        c.drawText(baseName(s), m, m + 30, muted)

        val info = listOf(
            "ONT Model" to s.ont.model, "Firmware" to s.ont.firmware,
            "WiFi Technology" to s.ont.wifiTech.label, "Channel / Freq" to "Ch ${s.ont.channel} / ${s.ont.frequencyMhz} MHz",
            "Channel width" to if (s.ont.channelWidthMhz > 0) "${s.ont.channelWidthMhz} MHz" else "—",
            "Standard" to s.ont.wifiStandard.ifBlank { "—" },
            "SSID" to s.ont.ssid.ifBlank { "—" }, "BSSID" to s.ont.bssid.ifBlank { "—" },
            "Test start" to fmt(s.testStart), "Test end" to fmt(s.testEnd),
            "Tester" to s.createdBy, "Phone" to "${s.device.manufacturer} ${s.device.model} · Android ${s.device.androidVersion}",
            "Phone firmware" to s.device.buildFirmware,
            "Coverage ≥ −67 dBm" to (s.stats?.coverageGoodPct?.let { "$it %" } ?: "—"),
            "Coverage ≥ −75 dBm" to (s.stats?.coverageFairPct?.let { "$it %" } ?: "—"),
            "Points captured" to "${s.capturedCount} / ${s.points.size}",
            "Avg download" to (s.avgDl?.let { "%.1f Mbps".format(Locale.US, it) } ?: "—"),
            "Avg upload" to (s.avgUl?.let { "%.1f Mbps".format(Locale.US, it) } ?: "—"),
        )
        var y = m + 52
        val colW = (W - 2 * m) / 2
        info.forEachIndexed { i, (k, v) ->
            val x = m + (i % 2) * colW
            c.drawText(k, x, y, muted)
            c.drawText(v.take(48), x + 92, y, body)
            if (i % 2 == 1) y += 14
        }
        y += 10
        heatmap?.let {
            val maxW = W - 2 * m
            val maxH = H - y - m
            val sc = minOf(maxW / it.width, maxH / it.height)
            val dw = it.width * sc; val dh = it.height * sc
            c.drawBitmap(it, null, RectF(m, y, m + dw, y + dh), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        doc.finishPage(page)

        // Test Case 2 heatmaps, one page each
        for (metric in listOf(HeatMetric.DOWNLOAD, HeatMetric.UPLOAD)) {
            val bmp = maps[metric] ?: continue
            pageNo++
            page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, pageNo).create())
            c = page.canvas
            c.drawText("${metric.title} heatmap (Test Case 2)", m, m + 12, h2)
            val maxW = W - 2 * m
            val maxH = H - 2 * m - 24
            val sc = minOf(maxW / bmp.width, maxH / bmp.height)
            c.drawBitmap(bmp, null, RectF(m, m + 24, m + bmp.width * sc, m + 24 + bmp.height * sc), Paint(Paint.FILTER_BITMAP_FLAG))
            doc.finishPage(page)
        }

        // table pages
        val cols = listOf("Pt", "Avg", "Min", "Max", "SD", "N", "Quality", "Link", "Ch", "↓Mbps", "↑Mbps", "BSSID", "Time")
        val xs = floatArrayOf(0f, 22f, 52f, 78f, 104f, 128f, 148f, 202f, 232f, 254f, 292f, 330f, 452f)
        val rows = s.points.sortedBy { it.index }
        var idx = 0
        while (idx < rows.size || idx == 0) {
            pageNo++
            page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, pageNo).create())
            c = page.canvas
            c.drawText("Point-by-point RSSI readings", m, m + 12, h2)
            y = m + 32
            cols.forEachIndexed { i, t -> c.drawText(t, m + xs[i], y, th) }
            y += 6
            c.drawLine(m, y, W - m, y, line)
            y += 12
            while (idx < rows.size && y < H - m) {
                val p = rows[idx]
                val v = if (p.captured) listOf(
                    "${p.index}", "%.1f".format(Locale.US, p.avgRssi), "${p.minRssi}", "${p.maxRssi}",
                    "%.1f".format(Locale.US, p.stdDev), "${p.sampleCount}",
                    WifiMath.quality(p.avgRssi), "%.0f".format(Locale.US, p.avgLinkSpeed), "${p.channel}",
                    p.dlMbps?.let { "%.0f".format(Locale.US, it) } ?: "—", p.ulMbps?.let { "%.0f".format(Locale.US, it) } ?: "—",
                    p.bssid + if (p.roamed) " (roamed)" else "", fmt(p.capturedAt).takeLast(8),
                ) else listOf("${p.index}", "—", "", "", "", "0", "not captured", "", "", "", "", "", "")
                v.forEachIndexed { i, t -> c.drawText(t, m + xs[i], y, body) }
                y += 13
                idx++
            }
            doc.finishPage(page)
            if (rows.isEmpty()) break
        }
        out.outputStream().use { doc.writeTo(it) }
        doc.close()
    }

    // ------------------------------------------------------------ saving / sharing

    data class Saved(val uri: Uri, val where: String)

    /**
     * Saves into Downloads/ONT_Heatmaps. Tries MediaStore (Android 10+), then the legacy public folder,
     * then the app's own external folder – so exports never silently fail.
     */
    fun saveToDownloads(ctx: Context, name: String, mime: String, write: (java.io.OutputStream) -> Unit): Saved? {
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ONT_Heatmaps")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("insert failed")
            try {
                resolver.openOutputStream(uri)?.use(write) ?: error("no stream")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return Saved(uri, "Downloads/ONT_Heatmaps/$name")
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        @Suppress("DEPRECATION")
        runCatching {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ONT_Heatmaps").apply { mkdirs() }
            val f = File(dir, name)
            f.outputStream().use(write)
            return Saved(Uri.fromFile(f), "Downloads/ONT_Heatmaps/$name")
        }
        return runCatching {
            val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "ONT_Heatmaps").apply { mkdirs() }
            val f = File(dir, name)
            f.outputStream().use(write)
            Saved(Uri.fromFile(f), f.absolutePath.substringAfter("/Android/").let { "Android/$it" })
        }.getOrNull()
    }

    fun saveJpg(ctx: Context, s: TestSession, bmp: Bitmap, suffix: String = ""): Saved? =
        saveToDownloads(ctx, baseName(s) + suffix + ".jpg", "image/jpeg") { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }

    fun saveCsv(ctx: Context, s: TestSession): Saved? =
        saveToDownloads(ctx, baseName(s) + ".csv", "text/csv") { it.write(csv(s).toByteArray()) }

    fun saveText(ctx: Context, name: String, mime: String, text: String): Saved? =
        saveToDownloads(ctx, name, mime) { it.write(text.toByteArray()) }

    fun savePdf(ctx: Context, s: TestSession, maps: Map<HeatMetric, Bitmap>): Saved? {
        val tmp = File(ctx.cacheDir, "exports").apply { mkdirs() }.let { File(it, baseName(s) + ".pdf") }
        pdf(s, maps, tmp)
        return saveToDownloads(ctx, tmp.name, "application/pdf") { os -> tmp.inputStream().use { it.copyTo(os) } }
    }

    /** Share JPG(s) + CSV + PDF together (mail, WhatsApp, Teams, Drive…). */
    fun shareAll(ctx: Context, s: TestSession, maps: Map<HeatMetric, Bitmap>) {
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val files = ArrayList<File>()
        for ((m, b) in maps) {
            File(dir, baseName(s) + m.fileSuffix + ".jpg").also { f -> f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }; files += f }
        }
        File(dir, baseName(s) + ".csv").also { it.writeText(csv(s)); files += it }
        File(dir, baseName(s) + ".pdf").also { pdf(s, maps, it); files += it }
        shareFiles(ctx, files, "WiFi heatmap – ${baseName(s)}")
    }

    fun shareFiles(ctx: Context, files: List<File>, subject: String) {
        val uris = ArrayList<Uri>(files.map { FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", it) })
        val intent = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(intent, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
