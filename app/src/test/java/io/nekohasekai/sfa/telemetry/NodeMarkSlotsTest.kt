package io.nekohasekai.sfa.telemetry

import org.junit.Assert.assertEquals
import org.junit.Test

class NodeMarkSlotsTest {
    private val fullMask = (1 shl NodeMarkSlots.SLOT_COUNT) - 1

    @Test
    fun fillsTwentyFourSlotsAndDropsExtraMarks() {
        val slots = NodeMarkSlots()
        repeat(24) { index -> slots.onNew("c$index", "node-a") }
        val full = slots.snapshot().getValue("node-a")
        assertEquals(24, full.count)
        assertEquals(fullMask, full.mask)

        slots.onNew("c24", "node-a")
        val extra = slots.snapshot().getValue("node-a")
        assertEquals(25, extra.count)
        assertEquals(fullMask, extra.mask)
    }

    @Test
    fun cursorDoesNotBackfillFreedSlots() {
        val slots = NodeMarkSlots()
        slots.onNew("c0", "node-a")
        slots.onNew("c1", "node-a")
        slots.onNew("c2", "node-a")
        slots.onClosed("c1")

        slots.onNew("c3", "node-a")
        val mark = slots.snapshot().getValue("node-a")
        // c0/c2 keep slots 0/2; the cursor is at 3, so c3 gets 3 instead of 1.
        assertEquals(3, mark.count)
        assertEquals(0b1101, mark.mask)
    }

    @Test
    fun cursorWrapReusesFreedSlot() {
        val slots = NodeMarkSlots()
        repeat(24) { index -> slots.onNew("c$index", "node-a") }
        slots.onClosed("c0")
        slots.onNew("c24", "node-a")

        val mark = slots.snapshot().getValue("node-a")
        assertEquals(24, mark.count)
        assertEquals(fullMask, mark.mask)
    }

    @Test
    fun closingADroppedConnectionStillDecrementsCount() {
        val slots = NodeMarkSlots()
        repeat(24) { index -> slots.onNew("c$index", "node-a") }
        slots.onNew("c24", "node-a")
        assertEquals(25, slots.snapshot().getValue("node-a").count)

        slots.onClosed("c24")
        val afterDrop = slots.snapshot().getValue("node-a")
        assertEquals(24, afterDrop.count)
        assertEquals(fullMask, afterDrop.mask)

        slots.onClosed("c0")
        val afterSlot = slots.snapshot().getValue("node-a")
        assertEquals(23, afterSlot.count)
        assertEquals(fullMask and (1 shl 0).inv(), afterSlot.mask)
    }

    @Test
    fun fullyClosedOutboundLeavesSnapshot() {
        val slots = NodeMarkSlots()
        slots.onNew("c0", "node-a")
        slots.onClosed("c0")
        assertEquals(emptyMap<String, NodeMark>(), slots.snapshot())
    }

    @Test
    fun outboundsKeepIndependentSlotsAndCursors() {
        val slots = NodeMarkSlots()
        repeat(24) { index -> slots.onNew("a$index", "node-a") }
        slots.onNew("b0", "node-b")

        val snapshot = slots.snapshot()
        assertEquals(fullMask, snapshot.getValue("node-a").mask)
        assertEquals(0b1, snapshot.getValue("node-b").mask)
        assertEquals(24, snapshot.getValue("node-a").count)
        assertEquals(1, snapshot.getValue("node-b").count)
    }

    @Test
    fun closingUnknownOrDuplicateConnectionIsHarmless() {
        val slots = NodeMarkSlots()
        slots.onClosed("missing")
        slots.onNew("c0", "node-a")
        slots.onNew("c0", "node-a")

        assertEquals(1, slots.snapshot().getValue("node-a").count)
        slots.onClosed("missing")
        assertEquals(1, slots.snapshot().getValue("node-a").count)
    }

    @Test
    fun resetClearsAllMarks() {
        val slots = NodeMarkSlots()
        slots.onNew("c0", "node-a")
        slots.reset()
        assertEquals(emptyMap<String, NodeMark>(), slots.snapshot())
    }
}
