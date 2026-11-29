package com.marquis.wifiheatmap.ui

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.marquis.wifiheatmap.data.FloorPlanAnalysis
import com.marquis.wifiheatmap.data.MeasurementPoint
import com.marquis.wifiheatmap.data.NPoint
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Zoomable floor-plan surface used by placement and survey steps.
 * • one-finger tap → [onTap] / [onPointTap]   • one-finger drag on a point → [onDragPoint]
 * • pinch → zoom, two-finger (or one-finger when zoomed) → pan
 */
@Composable
fun FloorPlanCanvas(
    bitmap: Bitmap,
    modifier: Modifier = Modifier,
    analysis: FloorPlanAnalysis? = null,
    showFeatures: Boolean = false,
    ont: NPoint? = null,
    ontLabel: String = "",
    points: List<MeasurementPoint> = emptyList(),
    activeIndex: Int? = null,
    colorByRssi: Boolean = false,
    dragEnabled: Boolean = false,
    onTap: (NPoint) -> Unit = {},
    onPointTap: (Int) -> Unit = {},
    onDragPoint: (Int, NPoint) -> Unit = { _, _ -> },
    onDragEnd: () -> Unit = {},
) {
    val image: ImageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    val tapCb by rememberUpdatedState(onTap)
    val pointTapCb by rememberUpdatedState(onPointTap)
    val dragCb by rememberUpdatedState(onDragPoint)
    val dragEndCb by rememberUpdatedState(onDragEnd)
    val pts by rememberUpdatedState(points)
    val canDrag by rememberUpdatedState(dragEnabled)

    // fitted (contain) rectangle of the image inside the view, before zoom/pan
    fun fit(): Pair<Offset, Size> {
        if (size.width == 0 || size.height == 0) return Offset.Zero to Size(1f, 1f)
        val s = min(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height)
        val w = bitmap.width * s; val h = bitmap.height * s
        return Offset((size.width - w) / 2f, (size.height - h) / 2f) to Size(w, h)
    }

    fun toScreen(p: NPoint): Offset {
        val (o, s) = fit()
        return Offset(o.x + p.x * s.width, o.y + p.y * s.height) * scale + offset
    }

    fun toNorm(screen: Offset): NPoint {
        val (o, s) = fit()
        val unscaled = (screen - offset) / scale
        return NPoint(((unscaled.x - o.x) / s.width).coerceIn(0f, 1f), ((unscaled.y - o.y) / s.height).coerceIn(0f, 1f))
    }

    val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
        initialValue = 1f, targetValue = 1.9f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "pulseAnim",
    )

    val labelPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    }
    val tagPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(17, 24, 39); typeface = Typeface.DEFAULT_BOLD }
    }
    val haloPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; typeface = Typeface.DEFAULT_BOLD; style = Paint.Style.STROKE }
    }

    Canvas(
        modifier
            .fillMaxSize()
            .clipToBounds()
            .background(Color(0xFFE9ECF1))
            .onSizeChanged { size = it }
            .pointerInput(bitmap) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val hitRadius = 28.dp2px(density)
                    val hit = pts.minByOrNull { (toScreen(it.pos) - down.position).getDistance() }
                        ?.takeIf { (toScreen(it.pos) - down.position).getDistance() <= hitRadius }
                    var moved = false
                    var multi = false
                    var dragging: Int? = if (canDrag) hit?.index else null
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            multi = true
                            if (dragging != null) { dragEndCb(); dragging = null }
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            val centroid = event.calculateCentroid()
                            val newScale = (scale * zoom).coerceIn(1f, 6f)
                            val z = newScale / scale
                            offset = (offset - centroid) * z + centroid + pan
                            scale = newScale
                            event.changes.forEach { it.consume() }
                        } else {
                            val ch = pressed[0]
                            if (!moved && (ch.position - down.position).getDistance() > slop) moved = true
                            if (moved && !multi) {
                                val d = dragging
                                if (d != null) dragCb(d, toNorm(ch.position))
                                else if (scale > 1f) offset += ch.position - ch.previousPosition
                                ch.consume()
                            }
                        }
                    }
                    if (dragging != null && moved) dragEndCb()
                    if (!moved && !multi) {
                        if (hit != null) pointTapCb(hit.index) else tapCb(toNorm(down.position))
                    }
                    if (scale <= 1.001f) { scale = 1f; offset = Offset.Zero }
                }
            }
    ) {
        val (o, s) = fit()
        withTransform({
            translate(offset.x, offset.y)
            scale(scale, scale, pivot = Offset.Zero)
        }) {
            drawImage(
                image,
                dstOffset = IntOffset(o.x.roundToInt(), o.y.roundToInt()),
                dstSize = IntSize(s.width.roundToInt(), s.height.roundToInt()),
            )
        }
        val px = density

        // detected features
        if (showFeatures && analysis != null) {
            for (c in analysis.corners) drawCircle(Color(0xFFF59E0B), 4f * px, toScreen(c))
            for (d in analysis.doors) {
                val col = if (d.isGate) Color(0xFFD946EF) else Color(0xFF10B981)
                drawLine(col, toScreen(d.a), toScreen(d.b), strokeWidth = 5f * px, cap = StrokeCap.Round)
            }
        }

        // walking route
        val ordered = points.sortedBy { it.index }
        for (i in 1 until ordered.size) {
            drawLine(Color(0xAA2563EB), toScreen(ordered[i - 1].pos), toScreen(ordered[i].pos), strokeWidth = 2f * px)
        }

        // measurement points
        labelPaint.textSize = 10f * px
        tagPaint.textSize = 11f * px
        haloPaint.textSize = 11f * px; haloPaint.strokeWidth = 3f * px
        for (p in ordered) {
            val c = toScreen(p.pos)
            val fill = when {
                colorByRssi && p.captured -> rssiColor(p.avgRssi)
                p.captured -> Color(0xFF10B981)
                else -> Color(0xFF2563EB)
            }
            if (p.index == activeIndex) {
                drawCircle(Color(0x553B82F6), 14f * px * pulse, c)
                drawCircle(Color(0xFF22D3EE), 14f * px, c, style = Stroke(3f * px))
            }
            drawCircle(Color.White, 11f * px, c)
            drawCircle(fill, 8.5f * px, c)
            drawContext.canvas.nativeCanvas.drawText("${p.index}", c.x, c.y + 3.6f * px, labelPaint)
            if (p.captured) {
                val t = "${p.avgRssi.roundToInt()} dBm"
                drawContext.canvas.nativeCanvas.drawText(t, c.x + 13f * px, c.y - 8f * px, haloPaint)
                drawContext.canvas.nativeCanvas.drawText(t, c.x + 13f * px, c.y - 8f * px, tagPaint)
            }
        }

        // ONT reference point
        if (ont != null) {
            val c = toScreen(ont)
            drawCircle(Color(0x3310B981), 26f * px, c)
            drawRoundRect(
                Color.White, topLeft = c - Offset(13f * px, 13f * px), size = Size(26f * px, 26f * px),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(6f * px),
            )
            for (i in 1..2) {
                val r = 4.2f * px * i
                drawArc(
                    Color(0xFF10B981), 225f, 90f, false,
                    topLeft = Offset(c.x - r, c.y + 1f * px - r), size = Size(2 * r, 2 * r),
                    style = Stroke(2.2f * px, cap = StrokeCap.Round),
                )
            }
            drawCircle(Color(0xFF10B981), 1.8f * px, Offset(c.x, c.y + 1f * px))
            if (ontLabel.isNotBlank()) {
                tagPaint.color = android.graphics.Color.WHITE
                haloPaint.color = Color(0xFF111827).toArgb()
                drawContext.canvas.nativeCanvas.drawText(ontLabel, c.x - 13f * px, c.y + 27f * px, haloPaint)
                drawContext.canvas.nativeCanvas.drawText(ontLabel, c.x - 13f * px, c.y + 27f * px, tagPaint)
                tagPaint.color = android.graphics.Color.rgb(17, 24, 39)
                haloPaint.color = android.graphics.Color.WHITE
            }
        }
    }
}

private fun Int.dp2px(density: Float): Float = this * density
