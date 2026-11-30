package io.nekohasekai.sfa.compose.screen.dashboard

import io.nekohasekai.sfa.telemetry.NodeMarkSlots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeMarkGeometryTest {
    @Test
    fun hasOneSlotPerAllocatorSlot() {
        assertEquals(NodeMarkSlots.SLOT_COUNT, NODE_MARK_LINES.size)
    }

    @Test
    fun everySlotStaysInsideTheBlock() {
        NODE_MARK_LINES.forEach { line ->
            listOf(line.x1, line.x2, line.y1, line.y2).forEach { value ->
                assertTrue("coordinate $value outside 0..1", value > 0f && value < 1f)
            }
        }
    }

    @Test
    fun slotsAreDistinct() {
        val midpoints = NODE_MARK_LINES.map {
            (it.x1 + it.x2) / 2f to (it.y1 + it.y2) / 2f
        }
        assertEquals(midpoints.size, midpoints.toSet().size)
    }

    @Test
    fun alternatesTwelveHorizontalAndTwelveVertical() {
        val horizontal = NODE_MARK_LINES.count { it.y1 == it.y2 }
        val vertical = NODE_MARK_LINES.count { it.x1 == it.x2 }
        assertEquals(12, horizontal)
        assertEquals(12, vertical)
    }

    @Test
    fun slotOrderStartsAtTheLeftAndGoesClockwise() {
        assertHorizontal(NODE_MARK_LINES[0], 1f / 6f, 0.25f)
        assertVertical(NODE_MARK_LINES[3], 0.25f, 5f / 6f)
        assertHorizontal(NODE_MARK_LINES[6], 5f / 6f, 0.75f)
        assertVertical(NODE_MARK_LINES[9], 0.75f, 1f / 6f)
        assertHorizontal(NODE_MARK_LINES[12], 1f / 3f, 0.25f)
        assertVertical(NODE_MARK_LINES[15], 0.25f, 2f / 3f)
        assertHorizontal(NODE_MARK_LINES[18], 2f / 3f, 0.75f)
        assertVertical(NODE_MARK_LINES[21], 0.75f, 1f / 3f)
    }

    @Test
    fun markLengthAndThicknessMatchTheApprovedGeometry() {
        val mark = NODE_MARK_LINES[0]
        assertEquals(2f * NODE_MARK_HALF_LENGTH, mark.x2 - mark.x1, 1e-6f)
        assertEquals(1.1f / 24f, NODE_MARK_THICKNESS, 1e-6f)
    }

    private fun assertHorizontal(line: NodeMarkLine, x: Float, y: Float) {
        assertEquals(y, line.y1, 1e-6f)
        assertEquals(y, line.y2, 1e-6f)
        assertEquals(x, (line.x1 + line.x2) / 2f, 1e-6f)
    }

    private fun assertVertical(line: NodeMarkLine, x: Float, y: Float) {
        assertEquals(x, line.x1, 1e-6f)
        assertEquals(x, line.x2, 1e-6f)
        assertEquals(y, (line.y1 + line.y2) / 2f, 1e-6f)
    }
}
