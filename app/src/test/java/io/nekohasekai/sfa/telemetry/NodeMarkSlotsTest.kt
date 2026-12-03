package io.nekohasekai.sfa.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NodeMarkSlotsTest {
    private val fullMask = (1 shl NodeMarkSlots.SLOT_COUNT) - 1
    private val chainless = ""

    @Test
    fun fillsTwentySixSlotsAndDropsExtraMarks() {
        val slots = NodeMarkSlots()
        repeat(26) { index -> slots.onNew("c$index", chainless, "node-a") }
        val full = slots.snapshot().getValue(chainless).getValue("node-a")
        assertEquals(26, full.count)
        assertEquals(fullMask, full.mask)

        slots.onNew("c26", chainless, "node-a")
        val extra = slots.snapshot().getValue(chainless).getValue("node-a")
        assertEquals(27, extra.count)
        assertEquals(fullMask, extra.mask)
    }

    @Test
    fun cursorDoesNotBackfillFreedSlots() {
        val slots = NodeMarkSlots()
        slots.onNew("c0", chainless, "node-a")
        slots.onNew("c1", chainless, "node-a")
        slots.onNew("c2", chainless, "node-a")
        slots.onClosed("c1")

        slots.onNew("c3", chainless, "node-a")
        val mark = slots.snapshot().getValue(chainless).getValue("node-a")
        // c0/c2 keep slots 0/2; the cursor is at 3, so c3 gets 3 instead of 1.
        assertEquals(3, mark.count)
        assertEquals(0b1101, mark.mask)
    }

    @Test
    fun cursorWrapReusesFreedSlot() {
        val slots = NodeMarkSlots()
        repeat(26) { index -> slots.onNew("c$index", chainless, "node-a") }
        slots.onClosed("c0")
        slots.onNew("c26", chainless, "node-a")

        val mark = slots.snapshot().getValue(chainless).getValue("node-a")
        assertEquals(26, mark.count)
        assertEquals(fullMask, mark.mask)
    }

    @Test
    fun closingADroppedConnectionStillDecrementsCount() {
        val slots = NodeMarkSlots()
        repeat(26) { index -> slots.onNew("c$index", chainless, "node-a") }
        slots.onNew("c26", chainless, "node-a")
        assertEquals(27, slots.snapshot().getValue(chainless).getValue("node-a").count)

        slots.onClosed("c26")
        val afterDrop = slots.snapshot().getValue(chainless).getValue("node-a")
        assertEquals(26, afterDrop.count)
        assertEquals(fullMask, afterDrop.mask)

        slots.onClosed("c0")
        val afterSlot = slots.snapshot().getValue(chainless).getValue("node-a")
        assertEquals(25, afterSlot.count)
        assertEquals(fullMask and (1 shl 0).inv(), afterSlot.mask)
    }

    @Test
    fun fullyClosedOutboundLeavesSnapshot() {
        val slots = NodeMarkSlots()
        slots.onNew("c0", chainless, "node-a")
        slots.onClosed("c0")
        assertEquals(emptyMap<String, Map<String, NodeMark>>(), slots.snapshot())
    }

    @Test
    fun outboundsKeepIndependentSlotsAndCursors() {
        val slots = NodeMarkSlots()
        repeat(26) { index -> slots.onNew("a$index", chainless, "node-a") }
        slots.onNew("b0", chainless, "node-b")

        val snapshot = slots.snapshot().getValue(chainless)
        assertEquals(fullMask, snapshot.getValue("node-a").mask)
        assertEquals(0b1, snapshot.getValue("node-b").mask)
        assertEquals(26, snapshot.getValue("node-a").count)
        assertEquals(1, snapshot.getValue("node-b").count)
    }

    @Test
    fun closingUnknownOrDuplicateConnectionIsHarmless() {
        val slots = NodeMarkSlots()
        slots.onClosed("missing")
        slots.onNew("c0", chainless, "node-a")
        slots.onNew("c0", chainless, "node-a")

        assertEquals(1, slots.snapshot().getValue(chainless).getValue("node-a").count)
        slots.onClosed("missing")
        assertEquals(1, slots.snapshot().getValue(chainless).getValue("node-a").count)
    }

    @Test
    fun resetClearsAllGroups() {
        val slots = NodeMarkSlots()
        slots.onNew("c0", "group-a", "node-a")
        slots.onNew("c1", chainless, "node-b")
        slots.reset()
        assertEquals(emptyMap<String, Map<String, NodeMark>>(), slots.snapshot())
    }

    @Test
    fun sameOutboundMarksOnlyTheGroupThatUsedIt() {
        val slots = NodeMarkSlots()
        slots.onNew("c0", "group-a", "node")

        val snapshot = slots.snapshot()
        assertEquals(0b1, snapshot.getValue("group-a").getValue("node").mask)
        assertNull(snapshot["group-b"])
    }

    @Test
    fun closingFreesTheConnectionGroupOnly() {
        val slots = NodeMarkSlots()
        slots.onNew("c0", "group-a", "node")
        slots.onNew("c1", "group-b", "node")
        slots.onClosed("c0")

        val snapshot = slots.snapshot()
        assertNull(snapshot["group-a"])
        assertEquals(1, snapshot.getValue("group-b").getValue("node").count)
        assertEquals(0b1, snapshot.getValue("group-b").getValue("node").mask)
    }

    @Test
    fun nestedChainMarksNearestGroup() {
        val chain = listOf("M-新加坡SG-HY2", "♻️ 自动选择", "🚀 节点选择")
        assertEquals("♻️ 自动选择", selectingGroup(chain))

        val slots = NodeMarkSlots()
        slots.onNew("c0", selectingGroup(chain), chain.first())

        val snapshot = slots.snapshot()
        assertEquals(0b1, snapshot.getValue("♻️ 自动选择").getValue("M-新加坡SG-HY2").mask)
        assertNull(snapshot["🚀 节点选择"])
    }

    @Test
    fun chainlessConnectionUsesTheEmptyGroupFallback() {
        assertEquals("", selectingGroup(listOf("node")))
        assertEquals("", selectingGroup(emptyList()))
        assertEquals("group", selectingGroup(listOf("node", "", "group")))

        val slots = NodeMarkSlots()
        slots.onNew("c0", selectingGroup(listOf("node")), "node")
        assertEquals(0b1, slots.snapshot().getValue("").getValue("node").mask)
    }
}
