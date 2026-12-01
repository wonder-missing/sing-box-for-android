package io.nekohasekai.sfa.compose.screen.dashboard

/**
 * One engraving tile on a node block, in normalized block coordinates.
 *
 * [angle] is the tile centre in degrees from 3 o'clock, positive clockwise,
 * so -90 is 12 o'clock. [radius] and [arcLength] are fractions of the block
 * side; the tile is an arc of [arcLength] at [radius]. The list index is the
 * mask bit, in fill order: 11 inner tiles, then 15 outer tiles.
 */
internal data class NodeMarkTile(
    val angle: Float,
    val radius: Float,
    val arcLength: Float,
)

/** Stroke width of one arc, as a fraction of the block side. */
internal const val NODE_MARK_THICKNESS = 0.5f / 11f

/** Radius of the selected white dot, as a fraction of the block side. */
internal const val NODE_MARK_SELECTED_RADIUS = 2f / 11f

/**
 * The two tracks, inner 11 then outer 15, clockwise from 12 o'clock.
 * Radii come from the S-B trisection on an 11dp block: OM = 19/6 dp,
 * ON = 13/3 dp; the arc length is 0.85dp on both tracks.
 */
internal val NODE_MARK_TILES: List<NodeMarkTile> = buildList {
    val tracks = listOf(
        11 to 19f / 66f,
        15 to 13f / 33f,
    )
    for ((count, radius) in tracks) {
        for (index in 0 until count) {
            add(
                NodeMarkTile(
                    angle = -90f + 360f * index / count,
                    radius = radius,
                    arcLength = 0.85f / 11f,
                ),
            )
        }
    }
}
