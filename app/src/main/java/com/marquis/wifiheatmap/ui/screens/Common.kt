@file:OptIn(ExperimentalMaterial3Api::class)

package com.marquis.wifiheatmap.ui.screens

import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import com.marquis.wifiheatmap.data.SessionStatus
import com.marquis.wifiheatmap.ui.Brand

/** Keeps the screen on while [active]: with the screen off many phones stop refreshing RSSI and scan less for Wi-Fi. */
@Composable
fun KeepScreenOn(active: Boolean) {
    val view = LocalView.current
    DisposableEffect(active) { view.keepScreenOn = active; onDispose { view.keepScreenOn = false } }
}

@Composable
fun AppBar(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    CenterAlignedTopAppBar(
        title = {
            androidx.compose.foundation.layout.Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.labelSmall, color = Brand.Muted)
            }
        },
        navigationIcon = {
            if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
        },
        actions = actions,
        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = Brand.Bg),
    )
}

fun statusLabel(s: SessionStatus) = when (s) {
    SessionStatus.DRAFT -> "Draft"
    SessionStatus.SURVEYING -> "Surveying"
    SessionStatus.COMPLETED -> "Ready to sync"
    SessionStatus.SYNCED -> "Synced"
}

fun statusColor(s: SessionStatus) = when (s) {
    SessionStatus.DRAFT -> Brand.Muted
    SessionStatus.SURVEYING -> Brand.Amber
    SessionStatus.COMPLETED -> Brand.Cyan
    SessionStatus.SYNCED -> Brand.Green
}
