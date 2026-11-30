package io.nekohasekai.sfa.compose.screen.dashboard

/**
 * One engraving slot on a node block, in normalized block coordinates.
 *
 * The 24 slots are the visual counterpart of a NodeMark mask: bit 0 is the
 * first left-edge dash, and the order matches the allocator's slot numbers.
 */
internal data class NodeMarkLine(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
)

/** Half length of one engraving mark, as a fraction of the block side. */
internal const val NODE_MARK_HALF_LENGTH = 0.0375f

/** Stroke width of one engraving mark, as a fraction of the block side. */
internal const val NODE_MARK_THICKNESS = 1.1f / 24f

/**
 * The approved 24-slot layout: five horizontal lines (top edge, three marks,
 * bottom edge) divide the block height into four equal parts; four vertical
 * lines on each half (edge, two columns, centre) divide the width into three
 * equal parts. Marks therefore sit on x = 1/6 or 1/3 of each half.
 */
internal val NODE_MARK_LINES: List<NodeMarkLine> = buildList {
    val rows = listOf(0.25f, 0.5f, 0.75f)
    val half = NODE_MARK_HALF_LENGTH

    fun horizontal(x: Float, y: Float) = add(NodeMarkLine(x - half, y, x + half, y))
    fun vertical(x: Float, y: Float) = add(NodeMarkLine(x, y - half, x, y + half))

    // 1-3 left outer
    rows.forEach { horizontal(1f / 6f, it) }
    // 4-6 bottom outer
    rows.forEach { vertical(it, 5f / 6f) }
    // 7-9 right outer
    rows.asReversed().forEach { horizontal(5f / 6f, it) }
    // 10-12 top outer
    rows.asReversed().forEach { vertical(it, 1f / 6f) }
    // 13-15 left inner
    rows.forEach { horizontal(1f / 3f, it) }
    // 16-18 bottom inner
    rows.forEach { vertical(it, 2f / 3f) }
    // 19-21 right inner
    rows.asReversed().forEach { horizontal(2f / 3f, it) }
    // 22-24 top inner
    rows.asReversed().forEach { vertical(it, 1f / 3f) }
}
