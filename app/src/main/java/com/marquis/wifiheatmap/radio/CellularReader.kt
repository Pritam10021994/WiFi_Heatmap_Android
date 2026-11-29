package com.marquis.wifiheatmap.radio

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import com.marquis.wifiheatmap.data.CellSnapshot
import java.util.concurrent.Executors

/** Reads serving + neighbour cell measurements (LTE/NR/WCDMA/GSM). */
class CellularReader(context: Context) {
    private val app = context.applicationContext
    private val tm: TelephonyManager? = app.getSystemService(TelephonyManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var latest: List<CellInfo> = emptyList()

    val available: Boolean get() = tm != null && tm.phoneType != TelephonyManager.PHONE_TYPE_NONE

    /** Ask the modem for fresh measurements; results land in [latest]. */
    @SuppressLint("MissingPermission")
    fun refresh() {
        val t = tm ?: return
        runCatching {
            t.requestCellInfoUpdate(executor, object : TelephonyManager.CellInfoCallback() {
                override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                    latest = cellInfo.toList()
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    fun cells(): List<CellSnapshot> {
        val t = tm ?: return emptyList()
        val infos = latest.ifEmpty { runCatching { t.allCellInfo ?: emptyList() }.getOrDefault(emptyList()) }
        val opName = runCatching { t.networkOperatorName ?: "" }.getOrDefault("")
        val netType = networkTypeName()
        return infos.mapNotNull { parse(it, opName, netType) }
            .sortedByDescending { if (it.cellId.startsWith("*")) 1 else 0 }
    }

    /** Serving (registered) cell, or null when no SIM / no permission. */
    fun serving(): CellSnapshot? = cells().firstOrNull { it.cellId.startsWith("*") }
        ?.let { it.copy(cellId = it.cellId.removePrefix("*")) }

    @SuppressLint("MissingPermission")
    fun networkTypeName(): String {
        val t = tm ?: return ""
        val type = runCatching { t.dataNetworkType }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)
        return when (type) {
            TelephonyManager.NETWORK_TYPE_NR -> "5G NR (SA)"
            TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"
            TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
            TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            TelephonyManager.NETWORK_TYPE_UNKNOWN -> "Unknown"
            else -> "Type $type"
        }
    }

    private fun v(x: Int): Int? = if (x == CellInfo.UNAVAILABLE || x == Int.MIN_VALUE) null else x

    private fun parse(ci: CellInfo, op: String, netType: String): CellSnapshot? {
        val reg = if (ci.isRegistered) "*" else ""
        return when (ci) {
            is CellInfoLte -> {
                val id = ci.cellIdentity
                val s = ci.cellSignalStrength
                val bands = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) id.bands.joinToString("/") { "B$it" } else ""
                CellSnapshot(
                    rat = "LTE", operator = id.operatorAlphaShort?.toString() ?: op, networkType = netType,
                    pci = v(id.pci), arfcn = v(id.earfcn), band = bands,
                    rsrp = v(s.rsrp), rsrq = v(s.rsrq), sinr = v(s.rssnr), rssi = v(s.rssi),
                    dbm = v(s.dbm), level = s.level, cellId = reg + (v(id.ci)?.toString() ?: ""), tac = v(id.tac),
                )
            }
            is CellInfoNr -> {
                val id = ci.cellIdentity as? CellIdentityNr
                val s = ci.cellSignalStrength as? CellSignalStrengthNr
                val bands = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && id != null) id.bands.joinToString("/") { "n$it" } else ""
                CellSnapshot(
                    rat = "NR", operator = id?.operatorAlphaShort?.toString() ?: op, networkType = netType,
                    pci = id?.pci?.let { v(it) }, arfcn = id?.nrarfcn?.let { v(it) }, band = bands,
                    rsrp = s?.ssRsrp?.let { v(it) }, rsrq = s?.ssRsrq?.let { v(it) }, sinr = s?.ssSinr?.let { v(it) },
                    dbm = s?.dbm?.let { v(it) }, level = s?.level,
                    cellId = reg + (id?.nci?.takeIf { it != Long.MAX_VALUE }?.toString() ?: ""), tac = id?.tac?.let { v(it) },
                )
            }
            is CellInfoWcdma -> {
                val id = ci.cellIdentity
                val s = ci.cellSignalStrength
                CellSnapshot(
                    rat = "WCDMA", operator = id.operatorAlphaShort?.toString() ?: op, networkType = netType,
                    pci = v(id.psc), arfcn = v(id.uarfcn), dbm = v(s.dbm), level = s.level,
                    cellId = reg + (v(id.cid)?.toString() ?: ""), tac = v(id.lac),
                )
            }
            is CellInfoGsm -> {
                val id = ci.cellIdentity
                val s = ci.cellSignalStrength
                CellSnapshot(
                    rat = "GSM", operator = id.operatorAlphaShort?.toString() ?: op, networkType = netType,
                    arfcn = v(id.arfcn), dbm = v(s.dbm), level = s.level,
                    cellId = reg + (v(id.cid)?.toString() ?: ""), tac = v(id.lac),
                )
            }
            else -> null
        }
    }
}
