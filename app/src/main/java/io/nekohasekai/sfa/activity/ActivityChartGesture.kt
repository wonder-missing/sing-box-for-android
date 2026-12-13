package io.nekohasekai.sfa.activity

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot

private enum class ChartDragMode {
    UNDECIDED,
    HORIZONTAL,
    PINCH,
    VERTICAL,
}

/**
 * One-finger horizontal drag pans the time window. Two-finger pinch zooms
 * around the centroid and pans with it. A vertical drag is left unconsumed
 * so the page can scroll. A press that never leaves the touch slop is a tap.
 */
@Composable
internal fun Modifier.activityChartGestures(
    windowStart: Long,
    windowEnd: Long,
    boundStart: Long,
    boundEnd: Long,
    onWindowChange: (start: Long, end: Long) -> Unit,
    onTap: (Offset, Size) -> Unit,
): Modifier {
    val windowStartState = rememberUpdatedState(windowStart)
    val windowEndState = rememberUpdatedState(windowEnd)
    val boundStartState = rememberUpdatedState(boundStart)
    val boundEndState = rememberUpdatedState(boundEnd)
    val onChangeState = rememberUpdatedState(onWindowChange)
    val onTapState = rememberUpdatedState(onTap)
    val scope = rememberCoroutineScope()
    val generation = remember { AtomicInteger(0) }
    return pointerInput(Unit) {
        val touchSlop = viewConfiguration.touchSlop
        val minFling = viewConfiguration.minimumFlingVelocity
        val decay = splineBasedDecay<Float>(this)
        val insetPx = ActivityPlotInset.toPx()
        fun plotWidth(): Float = (size.width - insetPx * 2f).coerceAtLeast(1f)
        fun emit(span: ActivitySpan) {
            onChangeState.value(span.start, span.end)
        }
        awaitEachGesture {
            val token = generation.incrementAndGet()
            val down = awaitFirstDown(requireUnconsumed = false)
            var span = ActivitySpan(windowStartState.value, windowEndState.value)
            var mode = ChartDragMode.UNDECIDED
            val tracker = VelocityTracker()
            tracker.addPointerInputChange(down)
            while (true) {
                val event = awaitPointerEvent()
                val pressed = event.changes.filter { it.pressed }
                if (pressed.isEmpty()) {
                    when (mode) {
                        ChartDragMode.UNDECIDED -> {
                            val up = event.changes.firstOrNull() ?: down
                            onTapState.value(up.position, Size(size.width.toFloat(), size.height.toFloat()))
                        }
                        ChartDragMode.HORIZONTAL -> {
                            val velocity = runCatching { tracker.calculateVelocity().x }.getOrDefault(0f)
                            if (velocity.isFinite() && abs(velocity) >= minFling) {
                                launchFling(
                                    scope = scope,
                                    initial = span,
                                    velocityPxPerSec = velocity,
                                    plotWidthPx = plotWidth(),
                                    token = token,
                                    generation = generation,
                                    decay = decay,
                                    boundStart = boundStartState.value,
                                    boundEnd = boundEndState.value,
                                    readBoundStart = { boundStartState.value },
                                    readBoundEnd = { boundEndState.value },
                                    readShownStart = { windowStartState.value },
                                    readShownEnd = { windowEndState.value },
                                    emit = ::emit,
                                )
                            }
                        }
                        ChartDragMode.PINCH, ChartDragMode.VERTICAL -> Unit
                    }
                    break
                }
                if (pressed.size >= 2) {
                    if (mode != ChartDragMode.PINCH) {
                        mode = ChartDragMode.PINCH
                        event.changes.forEach { it.consume() }
                        continue
                    }
                    val width = plotWidth()
                    val centroid = event.calculateCentroid(useCurrent = true)
                    val fraction = ((centroid.x - insetPx) / width).coerceIn(0f, 1f)
                    val next =
                        ActivityWindow.transform(
                            start = span.start,
                            end = span.end,
                            panPx = event.calculatePan().x,
                            zoomFactor = event.calculateZoom(),
                            focalFraction = fraction,
                            plotWidthPx = width,
                            boundStart = boundStartState.value,
                            boundEnd = boundEndState.value,
                        )
                    if (next != span) {
                        span = next
                        emit(span)
                    }
                    event.changes.forEach { it.consume() }
                    continue
                }
                if (mode == ChartDragMode.PINCH) {
                    mode = ChartDragMode.HORIZONTAL
                    tracker.resetTracking()
                    event.changes.forEach { it.consume() }
                    continue
                }
                val change = pressed.first()
                tracker.addPointerInputChange(change)
                if (mode == ChartDragMode.UNDECIDED) {
                    val totalX = change.position.x - down.position.x
                    val totalY = change.position.y - down.position.y
                    if (hypot(totalX, totalY) <= touchSlop) continue
                    mode =
                        if (abs(totalX) >= abs(totalY)) {
                            ChartDragMode.HORIZONTAL
                        } else {
                            ChartDragMode.VERTICAL
                        }
                }
                if (mode == ChartDragMode.VERTICAL) break
                val dx = change.position.x - change.previousPosition.x
                val next =
                    ActivityWindow.transform(
                        start = span.start,
                        end = span.end,
                        panPx = dx,
                        zoomFactor = 1f,
                        focalFraction = 0.5f,
                        plotWidthPx = plotWidth(),
                        boundStart = boundStartState.value,
                        boundEnd = boundEndState.value,
                    )
                if (next != span) {
                    span = next
                    emit(span)
                }
                event.changes.forEach { it.consume() }
            }
        }
    }
}

private fun launchFling(
    scope: CoroutineScope,
    initial: ActivitySpan,
    velocityPxPerSec: Float,
    plotWidthPx: Float,
    token: Int,
    generation: AtomicInteger,
    decay: DecayAnimationSpec<Float>,
    boundStart: Long,
    boundEnd: Long,
    readBoundStart: () -> Long,
    readBoundEnd: () -> Long,
    readShownStart: () -> Long,
    readShownEnd: () -> Long,
    emit: (ActivitySpan) -> Unit,
) {
    scope.launch {
        var span = initial
        var consumed = 0f
        var frames = 0
        val recent = mutableListOf(initial)
        AnimationState(initialValue = 0f, initialVelocity = velocityPxPerSec).animateDecay(decay) {
            if (generation.get() != token || readBoundStart() != boundStart || readBoundEnd() != boundEnd) {
                cancelAnimation()
                return@animateDecay
            }
            frames += 1
            // The composed window lags the fling by a frame or two, and the
            // screen stores the span as float hours. A slider or reset lands
            // outside that recent set and stops the coast.
            if (frames > 2 && recent.none { it.echoes(readShownStart(), readShownEnd()) }) {
                cancelAnimation()
                return@animateDecay
            }
            val dx = value - consumed
            consumed = value
            val next =
                ActivityWindow.transform(
                    start = span.start,
                    end = span.end,
                    panPx = dx,
                    zoomFactor = 1f,
                    focalFraction = 0.5f,
                    plotWidthPx = plotWidthPx,
                    boundStart = boundStart,
                    boundEnd = boundEnd,
                )
            if (next == span) {
                cancelAnimation()
                return@animateDecay
            }
            span = next
            recent.add(next)
            if (recent.size > 4) recent.removeAt(0)
            emit(next)
        }
    }
}

/** Float-hour round trip of a published span stays inside half a second. */
private fun ActivitySpan.echoes(shownStart: Long, shownEnd: Long): Boolean =
    abs(shownStart - start) <= 500L && abs(shownEnd - end) <= 500L
