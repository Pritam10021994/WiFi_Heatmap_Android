package com.marquis.wifiheatmap.sync

import android.graphics.Bitmap
import android.util.Base64
import com.marquis.wifiheatmap.data.AppJson
import com.marquis.wifiheatmap.data.TestSession
import com.marquis.wifiheatmap.data.UserAccount
import com.marquis.wifiheatmap.export.Exporters
import com.marquis.wifiheatmap.radio.WifiMath
import com.marquis.wifitest.protocol.CdExport
import com.marquis.wifitest.protocol.CdRun
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

data class SyncResult(val ok: Boolean, val message: String, val heatmapUrl: String = "")

/**
 * Talks to the Google Apps Script web app (apps-script/Code.gs) which writes rows to the
 * Google Sheet and stores the heatmap JPG + raw JSON + floor plan in Google Drive.
 * No Google sign-in is needed on the phone; the script runs as the sheet owner.
 */
class SyncClient(private val url: String, private val apiKey: String) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private suspend fun post(body: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        require(url.startsWith("https://")) { "Set the Apps Script Web App URL in Settings" }
        val req = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${text.take(200)}")
            if (text.trimStart().startsWith("<")) error("Script returned HTML – check deployment access is \"Anyone\"")
            AppJson.parseToJsonElement(text).jsonObject
        }
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull ?: ""

    suspend fun ping(): SyncResult = runCatching {
        val r = post(buildJsonObject { put("action", "ping"); put("apiKey", apiKey) })
        SyncResult(r.str("ok") == "true", r.str("message").ifBlank { "Connected" })
    }.getOrElse { SyncResult(false, it.message ?: "Failed") }

    suspend fun pullUsers(): Result<List<UserAccount>> = runCatching {
        val r = post(buildJsonObject { put("action", "users"); put("apiKey", apiKey) })
        if (r.str("ok") != "true") error(r.str("message"))
        r["users"]!!.jsonArray.map {
            val o = it.jsonObject
            UserAccount(o.str("userId").lowercase(), o.str("passwordHash"), o.str("role").ifBlank { "tester" })
        }
    }

    suspend fun syncSession(
        s: TestSession,
        heatmap: Bitmap?,
        floorPlan: Bitmap?,
        heatmapDl: Bitmap? = null,
        heatmapUl: Bitmap? = null,
    ): SyncResult = runCatching {
        val cap = s.captured
        val avg = if (cap.isEmpty()) 0.0 else cap.map { it.avgRssi }.average()
        val body = buildJsonObject {
            put("action", "sync")
            put("apiKey", apiKey)
            put("sessionId", s.id)
            put("fileBaseName", Exporters.baseName(s))
            put("summary", buildJsonObject {
                put("sessionId", s.id)
                put("testDate", Exporters.fmt(s.testStart).take(10))
                put("tester", s.createdBy)
                put("ontModel", s.ont.model)
                put("ontFirmware", s.ont.firmware)
                put("wifiTech", s.ont.wifiTech.label)
                put("channel", s.ont.channel)
                put("frequencyMhz", s.ont.frequencyMhz)
                put("channelWidthMhz", s.ont.channelWidthMhz)
                put("wifiStandard", s.ont.wifiStandard)
                put("ssid", s.ont.ssid)
                put("bssid", s.ont.bssid)
                put("ontSerial", s.ont.serialNumber)
                put("site", s.ont.location)
                put("notes", s.ont.notes)
                put("phoneModel", "${s.device.manufacturer} ${s.device.model}")
                put("phoneFirmware", "Android ${s.device.androidVersion} (API ${s.device.sdkInt}) · ${s.device.buildFirmware}")
                put("testStart", Exporters.fmt(s.testStart))
                put("testEnd", Exporters.fmt(s.testEnd))
                put("points", cap.size)
                put("avgRssi", Math.round(avg * 10) / 10.0)
                put("minRssi", cap.minOfOrNull { it.minRssi } ?: 0)
                put("maxRssi", cap.maxOfOrNull { it.maxRssi } ?: 0)
                put("coverageGood", s.stats?.coverageGoodPct ?: 0.0)
                put("coverageFair", s.stats?.coverageFairPct ?: 0.0)
                put("pathLossN", s.stats?.pathLossExponent ?: 0.0)
                put("wallLossDb", s.stats?.wallLossDb ?: 0.0)
                put("avgDlMbps", s.avgDl?.let { Math.round(it * 10) / 10.0 })
                put("avgUlMbps", s.avgUl?.let { Math.round(it * 10) / 10.0 })
                put("tputServer", s.points.firstOrNull { it.tputServer.isNotBlank() }?.tputServer ?: "")
            })
            put("readings", buildJsonArray {
                for (p in s.points.sortedBy { it.index }.filter { it.captured }) add(buildJsonObject {
                    put("point", p.index)
                    put("x", Math.round(p.pos.x * 10000) / 10000.0)
                    put("y", Math.round(p.pos.y * 10000) / 10000.0)
                    put("avg", p.avgRssi); put("min", p.minRssi); put("max", p.maxRssi)
                    put("median", p.medianRssi); put("std", p.stdDev); put("samples", p.sampleCount)
                    put("quality", WifiMath.quality(p.avgRssi))
                    put("linkMbps", p.avgLinkSpeed); put("channel", p.channel); put("freq", p.frequencyMhz)
                    put("bssid", p.bssid); put("roamed", p.roamed)
                    put("time", Exporters.fmt(p.capturedAt))
                    put("cellRat", p.cell?.rat ?: ""); put("cellPci", p.cell?.pci?.toString() ?: "")
                    put("cellRsrp", p.cell?.rsrp?.toString() ?: ""); put("cellRsrq", p.cell?.rsrq?.toString() ?: "")
                    put("cellSinr", p.cell?.sinr?.toString() ?: "")
                    put("dlMbps", p.dlMbps)
                    put("ulMbps", p.ulMbps)
                    put("tputError", p.tputError)
                    put("pingMs", p.pingMs)
                    put("jitterMs", p.jitterMs)
                })
            })
            heatmap?.let { put("heatmapJpeg", b64(it, 90)) }
            heatmapDl?.let { put("heatmapDlJpeg", b64(it, 88)) }
            heatmapUl?.let { put("heatmapUlJpeg", b64(it, 88)) }
            floorPlan?.let { put("floorPlanJpeg", b64(it, 85)) }
            put("rawJson", AppJson.encodeToString(s))
        }
        val r = post(body)
        if (r.str("ok") != "true") error(r.str("message").ifBlank { "Sync rejected" })
        SyncResult(true, r.str("message").ifBlank { "Synced" }, r.str("heatmapUrl"))
    }.getOrElse { SyncResult(false, it.message ?: "Sync failed") }

    /** Test Case 3 run → CD_Runs / CD_Iterations tabs + raw JSON in Drive. */
    suspend fun syncCdRun(run: CdRun, pdf: ByteArray? = null, logText: String? = null): SyncResult = runCatching {
        val r = post(CdExport.sheetPayload(run, apiKey, pdf, logText))
        if (r.str("ok") != "true") error(r.str("message").ifBlank { "Sync rejected" })
        SyncResult(true, r.str("message").ifBlank { "Synced" })
    }.getOrElse { SyncResult(false, it.message ?: "Sync failed") }

    private fun b64(b: Bitmap, q: Int): String {
        val bos = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, q, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
