package com.marquis.wifiheatmap.data

import kotlinx.serialization.Serializable

/** Wi-Fi technology under test (ONT radio). */
@Serializable
enum class WifiTech(val label: String, val short: String) {
    GHZ_2_4("2.4 GHz", "2G"),
    GHZ_5("5 GHz", "5G");

    companion object {
        fun fromFrequency(mhz: Int): WifiTech? = when {
            mhz in 2400..2500 -> GHZ_2_4
            mhz in 4900..5925 -> GHZ_5
            else -> null
        }
    }
}

@Serializable
data class UserAccount(
    val userId: String,
    val passwordHash: String,
    val role: String = "tester", // "admin" | "tester"
)

/** Step 4 + Step 5: ONT (DUT) details, part manual and part auto-filled. */
@Serializable
data class OntDetails(
    val model: String = "",
    val firmware: String = "",
    val wifiTech: WifiTech = WifiTech.GHZ_5,
    // auto-detected on connection
    val ssid: String = "",
    val bssid: String = "",
    val channel: Int = 0,
    val frequencyMhz: Int = 0,
    val channelWidthMhz: Int = 0,
    val wifiStandard: String = "",
    val serialNumber: String = "",
    val location: String = "",
    val notes: String = "",
)

/** Android phone used as the measurement probe. */
@Serializable
data class DeviceInfo(
    val manufacturer: String = "",
    val model: String = "",
    val androidVersion: String = "",
    val sdkInt: Int = 0,
    val buildFirmware: String = "",
    val securityPatch: String = "",
)

/** Normalised (0..1) position on the floor-plan image. */
@Serializable
data class NPoint(val x: Float, val y: Float)

@Serializable
data class DoorFeature(
    val a: NPoint,
    val b: NPoint,
    val isGate: Boolean, // true = opening on the outer boundary (main door / gate)
)

@Serializable
data class FloorPlanAnalysis(
    val corners: List<NPoint> = emptyList(),
    val doors: List<DoorFeature> = emptyList(),
    val wallThicknessPx: Float = 0f,
    val analysedWidth: Int = 0,
    val analysedHeight: Int = 0,
)

/** One 1-second sample taken during a point capture. */
@Serializable
data class RssiSample(
    val tMs: Long,
    val rssi: Int,
    val linkSpeedMbps: Int = 0,
    val txLinkMbps: Int = 0,
    val rxLinkMbps: Int = 0,
    val frequencyMhz: Int = 0,
    val bssid: String = "",
)

/** Snapshot of the serving cellular cell at capture time. */
@Serializable
data class CellSnapshot(
    val rat: String = "",            // LTE / NR / WCDMA / GSM
    val operator: String = "",
    val networkType: String = "",
    val pci: Int? = null,
    val arfcn: Int? = null,
    val band: String = "",
    val rsrp: Int? = null,
    val rsrq: Int? = null,
    val sinr: Int? = null,
    val rssi: Int? = null,
    val dbm: Int? = null,
    val level: Int? = null,
    val cellId: String = "",
    val tac: Int? = null,
)

@Serializable
data class MeasurementPoint(
    val index: Int,                 // 1-based, order of placement
    val pos: NPoint,
    val captured: Boolean = false,
    val avgRssi: Double = 0.0,
    val minRssi: Int = 0,
    val maxRssi: Int = 0,
    val medianRssi: Double = 0.0,
    val stdDev: Double = 0.0,
    val sampleCount: Int = 0,
    val avgLinkSpeed: Double = 0.0,
    val frequencyMhz: Int = 0,
    val channel: Int = 0,
    val bssid: String = "",
    val roamed: Boolean = false,    // BSSID differed from the ONT BSSID
    val capturedAt: Long = 0,
    val samples: List<RssiSample> = emptyList(),
    val cell: CellSnapshot? = null,
    // ---- Test Case 2: throughput at the same point
    val dlMbps: Double? = null,
    val ulMbps: Double? = null,
    val dlPeakMbps: Double? = null,
    val ulPeakMbps: Double? = null,
    val tputServer: String = "",
    val tputStreams: Int = 0,
    val tputSeconds: Int = 0,
    val tputError: String = "",
    val pingMs: Double? = null,
    val jitterMs: Double? = null,
    val dlBytes: Long = 0,
    val ulBytes: Long = 0,
    /** Wi-Fi PHY rate (max of link/Tx/Rx) while the throughput test ran – sanity reference. */
    val phyMbps: Int = 0,
)

@Serializable
enum class SessionStatus { DRAFT, SURVEYING, COMPLETED, SYNCED }

@Serializable
data class HeatmapStats(
    val minScale: Int = -90,
    val maxScale: Int = -30,
    val coverageGoodPct: Double = 0.0,   // area >= -67 dBm
    val coverageFairPct: Double = 0.0,   // area >= -75 dBm
    val pathLossExponent: Double = 0.0,
    val wallLossDb: Double = 0.0,
)

@Serializable
data class TestSession(
    val id: String,
    val createdBy: String,
    val createdAt: Long,
    val ont: OntDetails = OntDetails(),
    val device: DeviceInfo = DeviceInfo(),
    val floorPlanFile: String? = null,  // file name inside the session dir
    val floorPlanWidth: Int = 0,
    val floorPlanHeight: Int = 0,
    val analysis: FloorPlanAnalysis? = null,
    val ontPosition: NPoint? = null,
    val points: List<MeasurementPoint> = emptyList(),
    val testStart: Long = 0,
    val testEnd: Long = 0,
    val status: SessionStatus = SessionStatus.DRAFT,
    val heatmapFile: String? = null,
    val heatmapDlFile: String? = null,
    val heatmapUlFile: String? = null,
    val stats: HeatmapStats? = null,
    val syncedAt: Long = 0,
    val driveUrl: String = "",
) {
    val capturedCount: Int get() = points.count { it.captured }
    val captured: List<MeasurementPoint> get() = points.filter { it.captured }
    val hasThroughput: Boolean get() = points.any { it.dlMbps != null || it.ulMbps != null }
    val avgDl: Double? get() = points.mapNotNull { it.dlMbps }.takeIf { it.isNotEmpty() }?.average()
    val avgUl: Double? get() = points.mapNotNull { it.ulMbps }.takeIf { it.isNotEmpty() }?.average()
}
