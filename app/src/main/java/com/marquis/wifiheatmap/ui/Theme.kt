package com.marquis.wifiheatmap.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marquis.wifiheatmap.heatmap.HeatField

object Brand {
    val Bg = Color(0xFF0B1220)
    val Surface = Color(0xFF111A2E)
    val SurfaceHi = Color(0xFF17223A)
    val Outline = Color(0xFF26324D)
    val Primary = Color(0xFF3B82F6)
    val Cyan = Color(0xFF22D3EE)
    val Green = Color(0xFF10B981)
    val Amber = Color(0xFFF59E0B)
    val Red = Color(0xFFEF4444)
    val Muted = Color(0xFF94A3B8)
    val HeroGradient = Brush.linearGradient(listOf(Color(0xFF1E3A8A), Color(0xFF0E7490)))
}

private val scheme = darkColorScheme(
    primary = Brand.Primary,
    onPrimary = Color.White,
    secondary = Brand.Cyan,
    tertiary = Brand.Amber,
    background = Brand.Bg,
    onBackground = Color(0xFFE5E7EB),
    surface = Brand.Surface,
    onSurface = Color(0xFFE5E7EB),
    surfaceVariant = Brand.SurfaceHi,
    onSurfaceVariant = Brand.Muted,
    surfaceContainer = Brand.Surface,
    surfaceContainerHigh = Brand.SurfaceHi,
    surfaceContainerHighest = Color(0xFF1C2944),
    outline = Brand.Outline,
    error = Brand.Red,
)

@Composable
fun HeatmapTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Colour for an RSSI value on the fixed −90…−30 dBm scale (same palette as the heatmap). */
fun rssiColor(rssi: Double): Color = Color(0xFF000000.toInt() or HeatField.colorFor(rssi, -90, -30))

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Brand.Surface),
    ) {
        Column(Modifier.padding(16.dp)) {
            if (title != null) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = Brand.Muted, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
            }
            content()
        }
    }
}

@Composable
fun Chip(text: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun KeyValue(k: String, v: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(k, color = Brand.Muted, fontSize = 13.sp)
        Spacer(Modifier.width(12.dp))
        Text(v.ifBlank { "—" }, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Color(0xFFE5E7EB))
    }
}

/** Five-bar signal indicator. */
@Composable
fun SignalBars(level: Int, color: Color, barWidth: Dp = 5.dp) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (i in 0..4) {
            Box(
                Modifier
                    .width(barWidth)
                    .height((8 + i * 5).dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (i <= level) color else Brand.Outline)
            )
        }
    }
}

@Composable
fun Dot(color: Color, size: Dp = 10.dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(50)).background(color))
}
