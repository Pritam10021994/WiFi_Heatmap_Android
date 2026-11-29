package com.marquis.wifiheatmap.floorplan

import android.graphics.Bitmap
import com.marquis.wifiheatmap.data.FloorPlanAnalysis
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Android entry point: downscale the plan and run the pure-Kotlin analysis. */
fun FloorPlanAnalyzer.analyze(src: Bitmap): Pair<FloorPlanAnalysis, PlanGeometry> {
    val scale = min(1f, FloorPlanAnalyzer.ANALYSIS_MAX_DIM.toFloat() / max(src.width, src.height))
    val w = max(16, (src.width * scale).roundToInt())
    val h = max(16, (src.height * scale).roundToInt())
    val bmp = if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    return analyzePixels(px, w, h, w.toFloat() / src.width)
}
