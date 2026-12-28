package com.marquis.wifiheatmap.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marquis.wifiheatmap.cd.PhoneState
import com.marquis.wifiheatmap.cd.TestRuntime
import com.marquis.wifiheatmap.ui.Brand
import com.marquis.wifiheatmap.ui.Dot
import com.marquis.wifiheatmap.ui.SectionCard
import com.marquis.wifitest.protocol.CheckFix
import com.marquis.wifitest.protocol.CheckItem
import com.marquis.wifitest.protocol.Preflight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** "Ready to test?" – shows what would spoil the result, with a shortcut to the setting. Refreshes itself. */
@Composable
fun PreflightCard(test: Int) {
    val ctx = LocalContext.current
    val link = remember { TestRuntime.get(ctx).link }
    var items by remember { mutableStateOf<List<CheckItem>?>(null) }
    LaunchedEffect(test) { while (true) { items = withContext(Dispatchers.IO) { Preflight.check(test, PhoneState.read(ctx, link)) }; delay(3000) } }
    val list = items ?: return
    SectionCard(title = "READY TO TEST?") {
        Column {
            if (list.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically) { Dot(Brand.Green); Spacer(Modifier.width(8.dp)); Text("Yes. Nothing on this phone will disturb the result.", fontSize = 13.sp) }
            list.forEach { c ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dot(if (c.blocking) Brand.Red else Brand.Amber)
                    Spacer(Modifier.width(8.dp))
                    Text(c.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    if (c.fix != CheckFix.NONE) TextButton(onClick = { openSettings(ctx, c.fix) }) { Text("Fix") }
                }
            }
        }
    }
}

@SuppressLint("BatteryLife")
private fun openSettings(ctx: Context, fix: CheckFix) {
    val pkg = Uri.parse("package:${ctx.packageName}")
    val i = when (fix) {
        CheckFix.WIFI -> Intent(Settings.ACTION_WIFI_SETTINGS)
        CheckFix.LOCATION -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        CheckFix.APP_SETTINGS -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        CheckFix.MOBILE_DATA -> Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
        CheckFix.VPN -> Intent(Settings.ACTION_VPN_SETTINGS)
        CheckFix.BATTERY -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
        CheckFix.NONE -> return
    }
    runCatching { ctx.startActivity(i) }.onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
}
