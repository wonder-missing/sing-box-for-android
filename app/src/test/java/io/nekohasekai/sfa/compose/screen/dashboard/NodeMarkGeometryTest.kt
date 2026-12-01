package io.nekohasekai.sfa.compose.screen.dashboard

import io.nekohasekai.sfa.telemetry.NodeMarkSlots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeMarkGeometryTest {
    private val innerCount = 11
    private val outerCount = 15
    private val innerRadius = 19f / 66f
    private val outerRadius = 13f / 33f

    @Test
    fun hasOneTilePerAllocatorSlot() {
        assertEquals(NodeMarkSlots.SLOT_COUNT, NODE_MARK_TILES.size)
        assertEquals(26, NODE_MARK_TILES.size)
    }

    @Test
    fun fillsElevenInnerThenFifteenOuter() {
        assertEquals(innerCount, NODE_MARK_TILES.count { it.radius == innerRadius })
        assertEquals(outerCount, NODE_MARK_TILES.count { it.radius == outerRadius })
        assertEquals(innerRadius, NODE_MARK_TILES[0].radius, 1e-6f)
        assertEquals(innerRadius, NODE_MARK_TILES[innerCount - 1].radius, 1e-6f)
        assertEquals(outerRadius, NODE_MARK_TILES[innerCount].radius, 1e-6f)
    }

    @Test
    fun bothTracksStartAtTwelveAndAdvanceClockwise() {
        assertEquals(-90f, NODE_MARK_TILES[0].angle, 1e-4f)
        assertEquals(-90f, NODE_MARK_TILES[innerCount].angle, 1e-4f)
        assertEquals(-90f + 360f * 10 / 11, NODE_MARK_TILES[innerCount - 1].angle, 1e-4f)
        assertEquals(-90f + 360f * 14 / 15, NODE_MARK_TILES[innerCount + outerCount - 1].angle, 1e-4f)
    }

    @Test
    fun tilesStayInsideTheBlockWithSymmetricClearance() {
        val half = NODE_MARK_THICKNESS / 2f
        val innerGap = innerRadius - half - NODE_MARK_SELECTED_RADIUS
        val outerGap = 0.5f - outerRadius - half
        assertEquals(innerGap, outerGap, 1e-4f)
        assertTrue(innerGap > 0f)
    }

    @Test
    fun arcsDoNotTouchWithinATrack() {
        NODE_MARK_TILES.groupBy { it.radius }.forEach { (_, tiles) ->
            val pitch = Math.toRadians(360.0 / tiles.size)
            tiles.forEach { tile ->
                val sweep = (tile.arcLength / tile.radius).toDouble()
                assertTrue("sweep $sweep must stay under pitch $pitch", sweep < pitch)
            }
        }
    }

    @Test
    fun arcLengthAndThicknessMatchTheApprovedDesign() {
        assertEquals(0.85f / 11f, NODE_MARK_TILES[0].arcLength, 1e-6f)
        assertEquals(0.5f / 11f, NODE_MARK_THICKNESS, 1e-6f)
        assertEquals(2f / 11f, NODE_MARK_SELECTED_RADIUS, 1e-6f)
    }
}
