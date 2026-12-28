package com.marquis.wifiheatmap.radio

import com.marquis.wifiheatmap.data.CellSnapshot
import com.marquis.wifiheatmap.data.MeasurementPoint
import com.marquis.wifiheatmap.data.RssiSample
import kotlinx.coroutines.delay
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Captures RSSI for a fixed window (10–12 s) at 1 Hz at one measurement point,
 * then reduces the samples into a point summary.
 */
class CaptureEngine(private val wifi: WifiReader, private val cell: CellularReader) {

    suspend fun capture(
        seconds: Int,
        onTick: (elapsedSec: Int, snapshot: WifiSnapshot, samples: List<RssiSample>) -> Unit,
    ): Pair<List<RssiSample>, CellSnapshot?> {
        wifi.requestScan()
        cell.refresh()
        val samples = ArrayList<RssiSample>()
        val start = System.currentTimeMillis()
        for (i in 0 until seconds) {
            val s = wifi.snapshot()
            if (s.connected) {
                samples += RssiSample(
                    tMs = System.currentTimeMillis() - start,
                    rssi = s.rssi,
                    linkSpeedMbps = s.linkSpeedMbps,
                    txLinkMbps = s.txLinkMbps,
                    rxLinkMbps = s.rxLinkMbps,
                    frequencyMhz = s.frequencyMhz,
                    bssid = s.bssid,
                )
            }
            onTick(i + 1, s, samples.toList())
            // keep a steady 1 Hz cadence regardless of how long the read took
            val next = start + (i + 1) * 1000L
            delay((next - System.currentTimeMillis()).coerceAtLeast(50))
        }
        return samples to cell.serving()
    }

    companion object {
        /** Mean of dBm values computed in the linear (mW) domain – the RF-correct average. */
        fun powerMeanDbm(values: List<Int>): Double {
            if (values.isEmpty()) return 0.0
            val mw = values.map { 10.0.pow(it / 10.0) }.average()
            return 10 * log10(mw)
        }

        const val MIN_SHARE = 0.8

        fun summarize(
            base: MeasurementPoint,
            all: List<RssiSample>,
            cell: CellSnapshot?,
            ontBssid: String,
            planned: Int = 0,
        ): MeasurementPoint {
            // Wi-Fi was away for part of the time: the few samples left do not describe this point
            if (all.isEmpty() || all.size < planned * MIN_SHARE) return base.copy(captured = false, sampleCount = all.size)
            // after a roam during the capture, only the samples of the AP used most count; two APs must not be averaged
            val main = all.filter { it.bssid.isNotEmpty() }.groupingBy { it.bssid }.eachCount().maxByOrNull { it.value }?.key ?: ""
            val samples = all.filter { it.bssid.isEmpty() || it.bssid == main }
            val r = samples.map { it.rssi }
            val sorted = r.sorted()
            val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2].toDouble()
            else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
            val mean = r.average()
            val sd = sqrt(r.sumOf { (it - mean) * (it - mean) } / r.size)
            val freq = samples.groupingBy { it.frequencyMhz }.eachCount().maxByOrNull { it.value }?.key ?: 0
            val bssid = main
            val roamed = ontBssid.isNotEmpty() && bssid.isNotEmpty() && !bssid.equals(ontBssid, true)
            return base.copy(
                captured = true,
                avgRssi = round1(powerMeanDbm(r)),
                minRssi = sorted.first(),
                maxRssi = sorted.last(),
                medianRssi = median,
                stdDev = round1(sd),
                sampleCount = r.size,
                avgLinkSpeed = round1(samples.map { it.linkSpeedMbps }.average()),
                frequencyMhz = freq,
                channel = WifiMath.channelOf(freq),
                bssid = bssid,
                roamed = roamed,
                capturedAt = System.currentTimeMillis(),
                samples = samples,
                cell = cell,
            )
        }

        fun round1(v: Double) = kotlin.math.round(v * 10) / 10.0
    }
}
