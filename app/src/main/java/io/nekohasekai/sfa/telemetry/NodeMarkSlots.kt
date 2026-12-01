package io.nekohasekai.sfa.telemetry

import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox

/** 26 connection marks for one node, in the same order as the Canvas tiles. */
data class NodeMark(
    val mask: Int = 0,
    val count: Int = 0,
)

/**
 * Stable 26-slot allocation per outbound tag.
 *
 * A new connection takes the next free slot after the outbound's cursor, so a
 * freed slot is not backfilled until the cursor wraps. When all 26 slots are
 * busy the connection still counts, but gets no mark. Closing a connection
 * frees only its own slot.
 */
class NodeMarkSlots {
    private val lock = Any()
    private val slotByConnection = HashMap<String, Int>()
    private val outboundByConnection = HashMap<String, String>()
    private val used = HashMap<String, BooleanArray>()
    private val cursor = HashMap<String, Int>()
    private val counts = HashMap<String, Int>()

    fun onNew(id: String, outbound: String) {
        if (id.isEmpty() || outbound.isEmpty()) return
        synchronized(lock) {
            if (outboundByConnection.containsKey(id)) return
            counts[outbound] = (counts[outbound] ?: 0) + 1
            outboundByConnection[id] = outbound
            val slots = used.getOrPut(outbound) { BooleanArray(SLOT_COUNT) }
            val start = cursor[outbound] ?: 0
            var slot = -1
            for (step in 0 until SLOT_COUNT) {
                val candidate = (start + step) % SLOT_COUNT
                if (!slots[candidate]) {
                    slot = candidate
                    break
                }
            }
            // A full node still counts the connection, but draws no mark.
            if (slot < 0) return
            slots[slot] = true
            slotByConnection[id] = slot
            cursor[outbound] = (slot + 1) % SLOT_COUNT
        }
    }

    fun onClosed(id: String) {
        synchronized(lock) {
            val outbound = outboundByConnection.remove(id) ?: return
            slotByConnection.remove(id)?.let { slot ->
                used[outbound]?.set(slot, false)
            }
            val remaining = (counts[outbound] ?: 1) - 1
            if (remaining > 0) {
                counts[outbound] = remaining
            } else {
                counts.remove(outbound)
                used.remove(outbound)
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            slotByConnection.clear()
            outboundByConnection.clear()
            used.clear()
            cursor.clear()
            counts.clear()
        }
    }

    fun snapshot(): Map<String, NodeMark> {
        synchronized(lock) {
            val result = HashMap<String, NodeMark>(used.size)
            for ((outbound, slots) in used) {
                var mask = 0
                for (index in 0 until SLOT_COUNT) {
                    if (slots[index]) mask = mask or (1 shl index)
                }
                result[outbound] = NodeMark(mask, counts[outbound] ?: 0)
            }
            return result
        }
    }

    companion object {
        const val SLOT_COUNT = 26
    }
}

/** Applies libbox connection events to [NodeMarkSlots] for the Groups sheet. */
class NodeMarkTracker {
    private val slots = NodeMarkSlots()

    fun apply(events: ConnectionEvents): Map<String, NodeMark> {
        if (events.reset) slots.reset()
        val iterator = runCatching { events.iterator() }.getOrNull() ?: return slots.snapshot()
        while (iterator.hasNext()) {
            val event = iterator.next() ?: continue
            when (event.type.toInt()) {
                Libbox.ConnectionEventNew.toInt() -> {
                    val connection = event.connection ?: continue
                    if (connection.outboundType == "dns") continue
                    // The initial snapshot also lists recently closed
                    // connections as NEW; they must not take a slot.
                    if (connection.closedAt > 0) continue
                    slots.onNew(event.id.orEmpty(), connection.outbound.orEmpty())
                }

                Libbox.ConnectionEventClosed.toInt() -> slots.onClosed(event.id.orEmpty())
            }
        }
        return slots.snapshot()
    }

    fun reset() {
        slots.reset()
    }
}
