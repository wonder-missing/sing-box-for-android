package io.nekohasekai.sfa.telemetry

import org.junit.Assert.assertEquals
import org.junit.Test

class NodeMarkSlotsTest {
    private val fullMask = (1 shl NodeMarkSlots.SLOT_COUNT) - 1

    @Test
    fun fillsTwentySixSlotsAndDropsExtraMarks() {
        val slots = NodeMarkSlots()
        repeat(26) { index -> slots.onNew("c$index", "node-a") }
        val full = slots.snapshot().getValue("node-a")
        assertEquals(26, full.count)
        assertEquals(fullMask, full.mask)

        slots.onNew("c26", "node-a")
        val extra = slots.snapshot().getValue("node-a")
        assertEquals(27, extra.count)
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
        repeat(26) { index -> slots.onNew("c$index", "node-a") }
        slots.onClosed("c0")
        slots.onNew("c26", "node-a")

        val mark = slots.snapshot().getValue("node-a")
        assertEquals(26, mark.count)
        assertEquals(fullMask, mark.mask)
    }

    @Test
    fun closingADroppedConnectionStillDecrementsCount() {
        val slots = NodeMarkSlots()
        repeat(26) { index -> slots.onNew("c$index", "node-a") }
        slots.onNew("c26", "node-a")
        assertEquals(27, slots.snapshot().getValue("node-a").count)

        slots.onClosed("c26")
        val afterDrop = slots.snapshot().getValue("node-a")
        assertEquals(26, afterDrop.count)
        assertEquals(fullMask, afterDrop.mask)

        slots.onClosed("c0")
        val afterSlot = slots.snapshot().getValue("node-a")
        assertEquals(25, afterSlot.count)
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
        repeat(26) { index -> slots.onNew("a$index", "node-a") }
        slots.onNew("b0", "node-b")

        val snapshot = slots.snapshot()
        assertEquals(fullMask, snapshot.getValue("node-a").mask)
        assertEquals(0b1, snapshot.getValue("node-b").mask)
        assertEquals(26, snapshot.getValue("node-a").count)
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
