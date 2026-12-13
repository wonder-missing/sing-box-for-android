package io.nekohasekai.sfa.activity

import kotlin.math.roundToLong

/** Inclusive time span used by the activity raster. */
internal data class ActivitySpan(
    val start: Long,
    val end: Long,
)

/**
 * Pan and zoom for the activity raster, in the same sense as a price chart.
 *
 * Positive [panPx] moves the window earlier, so the marks follow the finger.
 * [zoomFactor] above 1 shortens the span (fingers moved apart). The time under
 * [focalFraction] stays put unless the window is against the retained bounds.
 * A window already shorter than [minSpanMs] is left alone by a zoom-in, so a
 * slider can still narrow the range past the pinch floor.
 */
internal object ActivityWindow {
    const val MIN_SPAN_MS = 15L * 60L * 1_000L

    fun transform(
        start: Long,
        end: Long,
        panPx: Float,
        zoomFactor: Float,
        focalFraction: Float,
        plotWidthPx: Float,
        boundStart: Long,
        boundEnd: Long,
        minSpanMs: Long = MIN_SPAN_MS,
    ): ActivitySpan {
        if (end < start || boundEnd <= boundStart) return ActivitySpan(start, end)
        val safeZoom = if (zoomFactor.isFinite() && zoomFactor > 0f) zoomFactor.toDouble() else 1.0
        if (safeZoom == 1.0 && panPx == 0f) return ActivitySpan(start, end)
        if (!plotWidthPx.isFinite() || plotWidthPx <= 1f) return ActivitySpan(start, end)

        val span = (end - start).toDouble()
        val width = plotWidthPx.toDouble()
        val focal = focalFraction.toDouble().coerceIn(0.0, 1.0)
        val boundSpan = (boundEnd - boundStart).toDouble()
        val minSpan = minSpanMs.toDouble().coerceAtMost(boundSpan).coerceAtLeast(1.0)
        val timeAtFocal = start + (focal - panPx.toDouble() / width) * span
        val zoomed = (if (span == 0.0) span else span / safeZoom).coerceAtMost(boundSpan)
        val newSpan =
            when {
                safeZoom == 1.0 -> span.coerceAtMost(boundSpan)
                safeZoom > 1.0 && span > minSpan && zoomed < minSpan -> minSpan
                safeZoom > 1.0 && span <= minSpan -> span
                else -> zoomed
            }
        return place(timeAtFocal - focal * newSpan, newSpan, boundStart, boundEnd)
    }

    private fun place(
        start: Double,
        span: Double,
        boundStart: Long,
        boundEnd: Long,
    ): ActivitySpan {
        val bound = (boundEnd - boundStart).toDouble()
        val used = span.coerceIn(0.0, bound)
        var origin = start
        if (origin < boundStart) origin = boundStart.toDouble()
        if (origin + used > boundEnd) origin = boundEnd - used
        val startMs = origin.roundToLong().coerceIn(boundStart, boundEnd)
        val endMs = (startMs + used.roundToLong()).coerceIn(startMs, boundEnd)
        return ActivitySpan(startMs, endMs)
    }
}
