package io.nekohasekai.sfa.activity

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.theme.LocalStatusColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class ActivityColors(
    val service: Color,
    val serviceStop: Color,
    val network: Color,
    val tailscale: Color,
    val telemetry: Color,
    val subscription: Color,
    val subscriptionChanged: Color,
    val group: Color,
    val version: Color,
    val connection: Color,
    val powerAwake: Color,
    val powerScreenOff: Color,
    val powerDoze: Color,
    val powerSave: Color,
    val system: Color,
    val obstacle: Color,
    val selection: Color,
    val axis: Color,
    val muted: Color,
    val surface: Color,
)

@Composable
internal fun activityColors(): ActivityColors {
    val scheme = MaterialTheme.colorScheme
    val status = LocalStatusColors.current
    return ActivityColors(
        service = scheme.primary,
        serviceStop = scheme.outline,
        network = scheme.secondary,
        tailscale = scheme.tertiary,
        telemetry = scheme.primary.copy(alpha = 0.55f),
        subscription = scheme.tertiary,
        subscriptionChanged = status.medium,
        group = scheme.secondary,
        version = scheme.onSurface,
        connection = scheme.error,
        powerAwake = scheme.outline,
        powerScreenOff = scheme.tertiary,
        powerDoze = scheme.primary,
        powerSave = scheme.secondary,
        system = scheme.error,
        obstacle = scheme.error,
        selection = scheme.onSurface,
        axis = scheme.outlineVariant,
        muted = scheme.onSurfaceVariant,
        surface = scheme.surface,
    )
}

private data class PlotPoint(
    val event: ActivityEvent,
    val x: Float,
    val lane: Int,
    val axis: Boolean = false,
)

private const val COALESCE_MS = 5L * 60L * 1_000L

/** Horizontal inset of the time plot. Gestures measure focal position against it. */
internal val ActivityPlotInset = 6.dp

/**
 * One silhouette per lane. Fill is not a lane difference: every mark is filled,
 * and color carries state.
 */
internal enum class ActivityMarkShape {
    CIRCLE,
    DIAMOND,
    DOWN_TRIANGLE,
    UP_TRIANGLE,
    VERTICAL_BAR,
    HORIZONTAL_BAR,
    SQUARE,
    RIGHT_TRIANGLE,
    PLUS,
    CROSS,
}

internal fun ActivityLane.markShape(): ActivityMarkShape = when (this) {
    ActivityLane.SERVICE -> ActivityMarkShape.CIRCLE
    ActivityLane.NETWORK -> ActivityMarkShape.DIAMOND
    ActivityLane.CONNECTION -> ActivityMarkShape.DOWN_TRIANGLE
    ActivityLane.TAILSCALE -> ActivityMarkShape.UP_TRIANGLE
    ActivityLane.POWER -> ActivityMarkShape.VERTICAL_BAR
    ActivityLane.TELEMETRY -> ActivityMarkShape.HORIZONTAL_BAR
    ActivityLane.SUBSCRIPTION -> ActivityMarkShape.SQUARE
    ActivityLane.GROUP -> ActivityMarkShape.RIGHT_TRIANGLE
    ActivityLane.VERSION -> ActivityMarkShape.PLUS
    ActivityLane.SYSTEM -> ActivityMarkShape.CROSS
}

/** Why a subscription mark uses the changed color. Failures stay red and are omitted. */
internal enum class SubscriptionMarkNote {
    NONE,
    CHANGED,
    SWITCHED,
    CHANGED_OR_SWITCHED,
}

internal fun subscriptionMarkNote(events: Iterable<ActivityEvent>): SubscriptionMarkNote {
    var changed = false
    var switched = false
    for (event in events) {
        if (event.lane != ActivityLane.SUBSCRIPTION || event.ok == false) continue
        if (event.type == ActivityTypes.PROFILE_SWITCH) switched = true
        else if (event.changed == true) changed = true
    }
    return when {
        changed && switched -> SubscriptionMarkNote.CHANGED_OR_SWITCHED
        changed -> SubscriptionMarkNote.CHANGED
        switched -> SubscriptionMarkNote.SWITCHED
        else -> SubscriptionMarkNote.NONE
    }
}

/** Null when the timestamp is outside the window, so marks are not piled on the edges. */
private fun fractionInWindow(ts: Long, windowStart: Long, windowEnd: Long): Float? {
    if (ts < windowStart || ts > windowEnd) return null
    return fractionClamped(ts, windowStart, windowEnd)
}

private fun fractionClamped(ts: Long, windowStart: Long, windowEnd: Long): Float {
    val span = (windowEnd - windowStart).coerceAtLeast(1L)
    return ((ts - windowStart).toFloat() / span).coerceIn(0f, 1f)
}

/** Periodic marks represent their five-minute bucket, not the first flush inside it. */
private fun displayTs(event: ActivityEvent): Long =
    if (event.lane == ActivityLane.TELEMETRY ||
        (event.lane == ActivityLane.CONNECTION && event.type == ActivityTypes.CONNECTION_ERROR)
    ) {
        event.ts / COALESCE_MS * COALESCE_MS
    } else {
        event.ts
    }

private fun ActivityLane.color(colors: ActivityColors): Color = when (this) {
    ActivityLane.SERVICE -> colors.service
    ActivityLane.NETWORK -> colors.network
    ActivityLane.TAILSCALE -> colors.tailscale
    ActivityLane.TELEMETRY -> colors.telemetry
    ActivityLane.SUBSCRIPTION -> colors.subscription
    ActivityLane.GROUP -> colors.group
    ActivityLane.VERSION -> colors.version
    ActivityLane.CONNECTION -> colors.connection
    ActivityLane.POWER -> colors.powerAwake
    ActivityLane.SYSTEM -> colors.system
}

/**
 * Color carries the state inside a lane; the glyph still carries the lane.
 * Red is reserved for events that also project onto the issue axis.
 */
private fun markColor(event: ActivityEvent, lane: ActivityLane, colors: ActivityColors): Color =
    when (lane) {
        ActivityLane.SERVICE ->
            when {
                event.obstacle -> colors.obstacle
                event.type == ActivityTypes.SERVICE_STOP -> colors.serviceStop
                else -> colors.service
            }
        ActivityLane.NETWORK ->
            if (event.type == ActivityTypes.NETWORK_LOST) colors.obstacle else colors.network
        ActivityLane.TAILSCALE ->
            if (event.ok == false) colors.obstacle else colors.tailscale
        ActivityLane.GROUP ->
            if (event.obstacle) colors.obstacle else colors.group
        ActivityLane.SUBSCRIPTION ->
            when {
                event.ok == false -> colors.obstacle
                event.changed == true || event.type == ActivityTypes.PROFILE_SWITCH ->
                    colors.subscriptionChanged
                else -> colors.subscription
            }
        ActivityLane.POWER ->
            when (event.subject) {
                "screen off" -> colors.powerScreenOff
                "doze" -> colors.powerDoze
                "power save" -> colors.powerSave
                else -> colors.powerAwake
            }
        else -> lane.color(colors)
    }

@Composable
fun ActivityScatterChart(
    events: List<ActivityEvent>,
    windowStart: Long,
    windowEnd: Long,
    onEventTap: (ActivityEvent) -> Unit,
    selectedEventId: Long? = null,
    serviceRunningAtStart: Boolean = false,
    boundStart: Long = windowStart,
    boundEnd: Long = windowEnd,
    onWindowChange: (start: Long, end: Long) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    height: Int = 300,
    showAxis: Boolean = true,
) {
    val colors = activityColors()
    val density = LocalDensity.current
    val axisColor = colors.axis
    val mutedArgb = colors.muted.toArgb()
    val labelSize = with(density) { 9.sp.toPx() }
    val textPaint =
        remember(mutedArgb, labelSize) {
            Paint().apply {
                isAntiAlias = true
                color = mutedArgb
                textSize = labelSize
                textAlign = Paint.Align.CENTER
            }
        }
    val labelFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val laneCount = ActivityLane.entries.size
    val nowLabel = stringResource(R.string.activity_now)

    fun PlotPoint.position(size: androidx.compose.ui.geometry.Size, density: Density): Offset = with(density) {
        val left = ActivityPlotInset.toPx()
        val right = size.width - ActivityPlotInset.toPx()
        val top = 6.dp.toPx()
        val bottom = if (showAxis) size.height - 22.dp.toPx() else size.height - 6.dp.toPx()
        val laneHeight = (bottom - top) / laneCount
        val y = if (axis) bottom else top + (lane + 0.5f) * laneHeight
        Offset(left + x * (right - left), y)
    }

    val plotPoints =
        remember(events, windowStart, windowEnd) {
            buildList {
                events.forEach { event ->
                    val x = fractionInWindow(displayTs(event), windowStart, windowEnd) ?: return@forEach
                    add(PlotPoint(event, x, event.lane.ordinal))
                    if (event.obstacle) add(PlotPoint(event, x, -1, axis = true))
                }
            }
        }

    Canvas(
        modifier =
        modifier
            .fillMaxWidth()
            .height(height.dp)
            .activityChartGestures(
                windowStart = windowStart,
                windowEnd = windowEnd,
                boundStart = boundStart,
                boundEnd = boundEnd,
                onWindowChange = onWindowChange,
            ) { tap, area ->
                val hit =
                    plotPoints.minByOrNull { point ->
                        (point.position(area, density) - tap).getDistance()
                    }
                if (hit != null) {
                    val position = hit.position(area, density)
                    if ((position - tap).getDistance() <= with(density) { 22.dp.toPx() }) {
                        onEventTap(hit.event)
                    }
                }
            },
    ) {
        val left = ActivityPlotInset.toPx()
        val right = size.width - ActivityPlotInset.toPx()
        val top = 6.dp.toPx()
        val bottom = if (showAxis) size.height - 22.dp.toPx() else size.height - 6.dp.toPx()
        val laneHeight = (bottom - top) / laneCount
        fun laneY(index: Int) = top + (index + 0.5f) * laneHeight
        fun xAt(fraction: Float) = left + fraction * (right - left)

        if (showAxis) {
            drawLine(axisColor, Offset(left, bottom), Offset(right, bottom), 1.dp.toPx())
        }

        // Service is a continuous state: draw the session line, then its points.
        // Starts and stops outside the window still decide whether the line is open.
        fun drawServiceSegment(fromTs: Long, toTs: Long) {
            val from = maxOf(fromTs, windowStart)
            val to = minOf(toTs, windowEnd)
            if (from > to) return
            drawLine(
                colors.service,
                Offset(xAt(fractionClamped(from, windowStart, windowEnd)), laneY(0)),
                Offset(xAt(fractionClamped(to, windowStart, windowEnd)), laneY(0)),
                2.dp.toPx(),
            )
        }
        val service = events.filter { it.lane == ActivityLane.SERVICE }.sortedBy { it.ts }
        var openAt: Long? = null
        var knewBeforeWindow = false
        for (event in service) {
            if (event.ts > windowStart) break
            when (event.type) {
                ActivityTypes.SERVICE_START -> {
                    openAt = event.ts
                    knewBeforeWindow = true
                }
                ActivityTypes.SERVICE_STOP -> {
                    openAt = null
                    knewBeforeWindow = true
                }
            }
        }
        if (!knewBeforeWindow && serviceRunningAtStart) openAt = windowStart
        for (event in service) {
            if (event.ts <= windowStart) continue
            when (event.type) {
                ActivityTypes.SERVICE_START -> openAt = event.ts
                ActivityTypes.SERVICE_STOP -> {
                    openAt?.let { drawServiceSegment(it, event.ts) }
                    openAt = null
                }
            }
        }
        openAt?.let { drawServiceSegment(it, windowEnd) }

        selectedEventId?.let { id ->
            plotPoints.firstOrNull { it.event.id == id }?.let { point ->
                val cursorX = xAt(point.x)
                drawLine(
                    colors.selection.copy(alpha = 0.18f),
                    Offset(cursorX, top),
                    Offset(cursorX, bottom),
                    1.dp.toPx(),
                )
            }
        }

        events.forEach { event ->
            val fraction = fractionInWindow(displayTs(event), windowStart, windowEnd) ?: return@forEach
            val x = xAt(fraction)
            val y = laneY(event.lane.ordinal)
            drawActivityMark(event, Offset(x, y), event.lane, colors)
            if (event.obstacle) {
                // Issues are a rug plot on the time axis, not a separate lane.
                // The dome is not a lane shape; the diamond belongs to Network.
                drawIssueTick(Offset(x, bottom), 3.2.dp.toPx(), colors.obstacle)
            }
        }

        selectedEventId?.let { id ->
            plotPoints.filter { it.event.id == id }.forEach { point ->
                val position = point.position(size, this)
                // Ring only: the original marker shape must stay readable.
                drawCircle(
                    colors.selection,
                    7.dp.toPx(),
                    position,
                    style = Stroke(1.5.dp.toPx()),
                )
            }
        }

        if (showAxis) {
            val rightNow = windowEnd >= System.currentTimeMillis() - 2 * 60_000L
            val ticks = listOf(0f, 1f / 3f, 2f / 3f, 1f)
            ticks.forEachIndexed { index, fraction ->
                val text =
                    if (index == ticks.lastIndex && rightNow) {
                        nowLabel
                    } else {
                        labelFormat.format(Date(windowStart + ((windowEnd - windowStart).toFloat() * fraction).toLong()))
                    }
                textPaint.textAlign =
                    when (index) {
                        0 -> Paint.Align.LEFT
                        ticks.lastIndex -> Paint.Align.RIGHT
                        else -> Paint.Align.CENTER
                    }
                drawContext.canvas.nativeCanvas.drawText(
                    text,
                    xAt(fraction),
                    size.height - 5.dp.toPx(),
                    textPaint,
                )
            }
        }
    }
}

private fun DrawScope.drawActivityMark(
    event: ActivityEvent,
    center: Offset,
    lane: ActivityLane,
    colors: ActivityColors,
) {
    val color = markColor(event, lane, colors)
    // The service session line runs through this point. A plate keeps the dot readable.
    if (lane == ActivityLane.SERVICE) {
        drawCircle(colors.surface, 4.6.dp.toPx(), center)
    }
    drawMarkShape(lane.markShape(), center, color)
}

private fun DrawScope.drawMarkShape(shape: ActivityMarkShape, center: Offset, color: Color) {
    when (shape) {
        ActivityMarkShape.CIRCLE -> drawCircle(color, 3.2.dp.toPx(), center)
        ActivityMarkShape.DIAMOND -> drawDiamond(center, 3.6.dp.toPx(), color)
        ActivityMarkShape.DOWN_TRIANGLE -> drawDownTriangle(center, 4.dp.toPx(), color)
        ActivityMarkShape.UP_TRIANGLE -> drawTriangle(center, 4.dp.toPx(), color)
        ActivityMarkShape.VERTICAL_BAR -> drawBar(center, 2.2.dp.toPx(), 7.dp.toPx(), color)
        ActivityMarkShape.HORIZONTAL_BAR -> drawBar(center, 7.dp.toPx(), 2.2.dp.toPx(), color)
        ActivityMarkShape.SQUARE -> drawSquare(center, 3.2.dp.toPx(), color)
        ActivityMarkShape.RIGHT_TRIANGLE -> drawRightTriangle(center, 4.dp.toPx(), color)
        ActivityMarkShape.PLUS -> drawPlus(center, 3.6.dp.toPx(), color)
        ActivityMarkShape.CROSS -> drawCross(center, 3.6.dp.toPx(), color)
    }
}

private fun diamondPath(center: Offset, radius: Float): Path = Path().apply {
    moveTo(center.x, center.y - radius)
    lineTo(center.x + radius, center.y)
    lineTo(center.x, center.y + radius)
    lineTo(center.x - radius, center.y)
    close()
}

private fun trianglePath(center: Offset, radius: Float): Path = Path().apply {
    moveTo(center.x, center.y - radius)
    lineTo(center.x + radius * 0.9f, center.y + radius * 0.8f)
    lineTo(center.x - radius * 0.9f, center.y + radius * 0.8f)
    close()
}

private fun DrawScope.drawDiamond(center: Offset, radius: Float, color: Color) {
    drawPath(diamondPath(center, radius), color)
}

private fun DrawScope.drawTriangle(center: Offset, radius: Float, color: Color) {
    drawPath(trianglePath(center, radius), color)
}

/** Flat edge on the axis, dome toward the plot. Not used by any lane. */
private fun DrawScope.drawIssueTick(center: Offset, radius: Float, color: Color) {
    drawArc(
        color,
        startAngle = 180f,
        sweepAngle = -180f,
        useCenter = true,
        topLeft = Offset(center.x - radius, center.y - radius),
        size = androidx.compose.ui.geometry.Size(radius * 2, radius * 2),
    )
}

private fun DrawScope.drawRightTriangle(center: Offset, radius: Float, color: Color) {
    val path = Path().apply {
        moveTo(center.x + radius, center.y)
        lineTo(center.x - radius * 0.75f, center.y - radius * 0.9f)
        lineTo(center.x - radius * 0.75f, center.y + radius * 0.9f)
        close()
    }
    drawPath(path, color)
}

private fun DrawScope.drawBar(center: Offset, width: Float, height: Float, color: Color) {
    drawRect(
        color,
        topLeft = Offset(center.x - width / 2f, center.y - height / 2f),
        size = androidx.compose.ui.geometry.Size(width, height),
    )
}

private fun DrawScope.drawPlus(center: Offset, radius: Float, color: Color) {
    val stroke = 1.6.dp.toPx()
    drawLine(color, Offset(center.x - radius, center.y), Offset(center.x + radius, center.y), stroke)
    drawLine(color, Offset(center.x, center.y - radius), Offset(center.x, center.y + radius), stroke)
}

private fun DrawScope.drawDownTriangle(center: Offset, radius: Float, color: Color) {
    val path = Path().apply {
        moveTo(center.x, center.y + radius)
        lineTo(center.x + radius * 0.9f, center.y - radius * 0.8f)
        lineTo(center.x - radius * 0.9f, center.y - radius * 0.8f)
        close()
    }
    drawPath(path, color)
}

private fun DrawScope.drawSquare(center: Offset, radius: Float, color: Color) {
    drawRect(color, topLeft = Offset(center.x - radius, center.y - radius), size = androidx.compose.ui.geometry.Size(radius * 2, radius * 2))
}

private fun DrawScope.drawCross(center: Offset, radius: Float, color: Color) {
    drawLine(
        color,
        Offset(center.x - radius, center.y - radius),
        Offset(center.x + radius, center.y + radius),
        1.6.dp.toPx(),
    )
    drawLine(
        color,
        Offset(center.x - radius, center.y + radius),
        Offset(center.x + radius, center.y - radius),
        1.6.dp.toPx(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ActivityLegend(
    showPowerStates: Boolean = false,
    subscriptionNote: SubscriptionMarkNote = SubscriptionMarkNote.NONE,
    modifier: Modifier = Modifier,
) {
    val colors = activityColors()
    val items =
        listOf(
            ActivityLane.SERVICE to R.string.activity_legend_service,
            ActivityLane.NETWORK to R.string.activity_legend_network,
            ActivityLane.CONNECTION to R.string.activity_legend_connection,
            ActivityLane.TAILSCALE to R.string.activity_legend_tailscale,
            ActivityLane.POWER to R.string.activity_legend_power,
            ActivityLane.TELEMETRY to R.string.activity_legend_telemetry,
            ActivityLane.SUBSCRIPTION to R.string.activity_legend_subscription,
            ActivityLane.GROUP to R.string.activity_legend_group,
            ActivityLane.VERSION to R.string.activity_legend_version,
            ActivityLane.SYSTEM to R.string.activity_legend_system,
        )
    Column(modifier = modifier.fillMaxWidth()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            items.forEach { (lane, label) ->
                LegendItem(label) { center ->
                    drawMarkShape(lane.markShape(), center, lane.color(colors))
                }
            }
            LegendItem(R.string.activity_legend_obstacle) { center ->
                drawIssueTick(center, 3.2.dp.toPx(), colors.obstacle)
            }
        }
        if (subscriptionNote != SubscriptionMarkNote.NONE) {
            val note = when (subscriptionNote) {
                SubscriptionMarkNote.CHANGED -> R.string.activity_legend_subscription_changed
                SubscriptionMarkNote.SWITCHED -> R.string.activity_legend_subscription_switched
                SubscriptionMarkNote.CHANGED_OR_SWITCHED ->
                    R.string.activity_legend_subscription_changed_or_switched
                SubscriptionMarkNote.NONE -> R.string.activity_legend_subscription_changed
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 5.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Canvas(Modifier.size(10.dp)) {
                    drawSquare(
                        Offset(size.width / 2f, size.height / 2f),
                        3.2.dp.toPx(),
                        colors.subscriptionChanged,
                    )
                }
                Spacer(Modifier.width(3.dp))
                Text(
                    text = stringResource(note),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (showPowerStates) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.activity_legend_power_states),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PowerStateItem(colors.powerAwake, R.string.activity_power_awake)
                PowerStateItem(colors.powerScreenOff, R.string.activity_power_screen_off)
                PowerStateItem(colors.powerDoze, R.string.activity_power_doze)
                PowerStateItem(colors.powerSave, R.string.activity_power_save)
            }
        }
    }
}

@Composable
private fun LegendItem(label: Int, draw: DrawScope.(Offset) -> Unit) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Canvas(Modifier.size(10.dp)) {
            draw(Offset(size.width / 2f, size.height / 2f))
        }
        Spacer(Modifier.width(3.dp))
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PowerStateItem(color: Color, label: Int) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Canvas(Modifier.size(10.dp)) {
            drawBar(
                Offset(size.width / 2f, size.height / 2f),
                2.2.dp.toPx(),
                7.dp.toPx(),
                color,
            )
        }
        Spacer(Modifier.width(3.dp))
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
