package io.nekohasekai.sfa.activity

import org.junit.Assert.assertEquals
import org.junit.Test

class ActivityWindowTest {
    private val hour = 3_600_000L
    private val boundEnd = 48 * hour

    private fun move(
        start: Long,
        end: Long,
        panPx: Float = 0f,
        zoomFactor: Float = 1f,
        focalFraction: Float = 0.5f,
        plotWidthPx: Float = 200f,
        minSpanMs: Long = ActivityWindow.MIN_SPAN_MS,
    ) = ActivityWindow.transform(
        start = start,
        end = end,
        panPx = panPx,
        zoomFactor = zoomFactor,
        focalFraction = focalFraction,
        plotWidthPx = plotWidthPx,
        boundStart = 0L,
        boundEnd = boundEnd,
        minSpanMs = minSpanMs,
    )

    @Test
    fun `pan right moves the window earlier by the same fraction of the span`() {
        val next = move(start = 24 * hour, end = 48 * hour, panPx = 100f, plotWidthPx = 200f)
        assertEquals(12 * hour, next.start)
        assertEquals(36 * hour, next.end)
    }

    @Test
    fun `pan left moves the window later`() {
        val next = move(start = 12 * hour, end = 36 * hour, panPx = -100f, plotWidthPx = 200f)
        assertEquals(24 * hour, next.start)
        assertEquals(48 * hour, next.end)
    }

    @Test
    fun `pan clamps on the left bound and keeps the span`() {
        val next = move(start = 2 * hour, end = 26 * hour, panPx = 60f, plotWidthPx = 240f)
        assertEquals(0L, next.start)
        assertEquals(24 * hour, next.end)
    }

    @Test
    fun `pan clamps on the right bound and keeps the span`() {
        val next = move(start = 22 * hour, end = 46 * hour, panPx = -60f, plotWidthPx = 240f)
        assertEquals(24 * hour, next.start)
        assertEquals(48 * hour, next.end)
    }

    @Test
    fun `zero pan and unit zoom keep the window`() {
        val next = move(start = 10 * hour, end = 34 * hour, panPx = 0f, zoomFactor = 1f, focalFraction = 0.3f)
        assertEquals(10 * hour, next.start)
        assertEquals(34 * hour, next.end)
    }

    @Test
    fun `zoom in keeps the time under the focal fraction`() {
        val next = move(start = 0L, end = 48 * hour, zoomFactor = 2f, focalFraction = 0.25f)
        assertEquals(6 * hour, next.start)
        assertEquals(30 * hour, next.end)
        val focal = next.start + ((next.end - next.start) * 0.25f).toLong()
        assertEquals(12 * hour, focal)
    }

    @Test
    fun `zoom in at the right edge stays on that edge`() {
        val next = move(start = 0L, end = 48 * hour, zoomFactor = 2f, focalFraction = 1f)
        assertEquals(24 * hour, next.start)
        assertEquals(48 * hour, next.end)
    }

    @Test
    fun `zoom out clamps to the full retained range`() {
        val next = move(start = 12 * hour, end = 36 * hour, zoomFactor = 0.25f, focalFraction = 0f)
        assertEquals(0L, next.start)
        assertEquals(48 * hour, next.end)
    }

    @Test
    fun `zoom in clamps to fifteen minutes around the focal time`() {
        val next = move(start = 0L, end = 48 * hour, zoomFactor = 10_000f, focalFraction = 0.5f)
        val half = ActivityWindow.MIN_SPAN_MS / 2
        assertEquals(24 * hour - half, next.start)
        assertEquals(24 * hour + half, next.end)
    }

    @Test
    fun `pan does not enlarge a window already under the pinch floor`() {
        val start = 1_000_000L
        val next = move(start = start, end = start + 5 * 60_000L, panPx = 10f, plotWidthPx = 100f)
        assertEquals(970_000L, next.start)
        assertEquals(1_270_000L, next.end)
    }

    @Test
    fun `zoom in does not enlarge a window already under the pinch floor`() {
        val start = 1_000_000L
        val next = move(start = start, end = start + 5 * 60_000L, zoomFactor = 2f, focalFraction = 0.5f)
        assertEquals(start, next.start)
        assertEquals(start + 5 * 60_000L, next.end)
    }

    @Test
    fun `pan and zoom together keep the pre-move focal time`() {
        val next =
            move(
                start = 10 * hour,
                end = 34 * hour,
                panPx = 50f,
                zoomFactor = 2f,
                focalFraction = 0.5f,
                plotWidthPx = 200f,
            )
        assertEquals(10 * hour, next.start)
        assertEquals(22 * hour, next.end)
    }

    @Test
    fun `a missing plot width or a bad zoom does not move the window`() {
        val start = 8 * hour
        val end = 20 * hour
        assertEquals(ActivitySpan(start, end), move(start, end, panPx = 40f, plotWidthPx = 0f))
        assertEquals(ActivitySpan(start, end), move(start, end, panPx = 0f, zoomFactor = Float.NaN))
    }

    @Test
    fun `a bad zoom still pans`() {
        val next = move(start = 24 * hour, end = 48 * hour, panPx = 100f, zoomFactor = Float.NaN, plotWidthPx = 200f)
        assertEquals(12 * hour, next.start)
        assertEquals(36 * hour, next.end)
    }
}
