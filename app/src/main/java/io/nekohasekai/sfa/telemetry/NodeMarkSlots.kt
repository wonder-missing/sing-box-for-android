package io.nekohasekai.sfa.telemetry

import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.sfa.ktx.toList

/** 26 connection marks for one node, in the same order as the Canvas tiles. */
data class NodeMark(
    val mask: Int = 0,
    val count: Int = 0,
)

/**
 * The group that selected the outbound for a connection.
 *
 * A sing-box chain lists the outbound first, then the groups that routed it,
 * nearest first. The first non-blank entry after the outbound is therefore the
 * group whose dots should carry the mark, even when groups are nested. A
 * connection that was not routed by a group returns the empty sentinel, the
 * chainless fallback used by [NodeMarkSlots.snapshot].
 */
internal fun selectingGroup(chain: List<String>): String =
    chain.drop(1).firstOrNull { it.isNotBlank() }.orEmpty()

/**
 * Stable 26-slot allocation per (group, outbound).
 *
 * A new connection takes the next free slot after its key's cursor, so a
 * freed slot is not backfilled until the cursor wraps. When all 26 slots are
 * busy the connection still counts, but gets no mark. Closing a connection
 * frees only its own slot. Keying by the selecting group as well as the
 * outbound keeps the mark on the group whose chain actually used the node;
 * the empty group is the chainless fallback for connections outside a group.
 */
class NodeMarkSlots {
    private data class Key(val group: String, val outbound: String)

    private class Slots {
        val used = BooleanArray(SLOT_COUNT)
        var cursor = 0
        var count = 0
    }

    private val lock = Any()
    private val slotByConnection = HashMap<String, Int>()
    private val keyByConnection = HashMap<String, Key>()
    private val marks = HashMap<Key, Slots>()

    fun onNew(id: String, group: String, outbound: String) {
        if (id.isEmpty() || outbound.isEmpty()) return
        synchronized(lock) {
            if (keyByConnection.containsKey(id)) return
            val key = Key(group, outbound)
            val slots = marks.getOrPut(key) { Slots() }
            slots.count++
            keyByConnection[id] = key
            var slot = -1
            for (step in 0 until SLOT_COUNT) {
                val candidate = (slots.cursor + step) % SLOT_COUNT
                if (!slots.used[candidate]) {
                    slot = candidate
                    break
                }
            }
            // A full node still counts the connection, but draws no mark.
            if (slot < 0) return
            slots.used[slot] = true
            slotByConnection[id] = slot
            slots.cursor = (slot + 1) % SLOT_COUNT
        }
    }

    fun onClosed(id: String) {
        synchronized(lock) {
            val key = keyByConnection.remove(id) ?: return
            val slots = marks[key] ?: return
            slotByConnection.remove(id)?.let { slot ->
                slots.used[slot] = false
            }
            if (--slots.count > 0) return
            marks.remove(key)
        }
    }

    fun reset() {
        synchronized(lock) {
            slotByConnection.clear()
            keyByConnection.clear()
            marks.clear()
        }
    }

    fun snapshot(): Map<String, Map<String, NodeMark>> {
        synchronized(lock) {
            val result = HashMap<String, HashMap<String, NodeMark>>()
            for ((key, slots) in marks) {
                var mask = 0
                for (index in 0 until SLOT_COUNT) {
                    if (slots.used[index]) mask = mask or (1 shl index)
                }
                result.getOrPut(key.group) { HashMap() }[key.outbound] = NodeMark(mask, slots.count)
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

    fun apply(events: ConnectionEvents): Map<String, Map<String, NodeMark>> {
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
                    val chain = runCatching { connection.chain().toList() }.getOrDefault(emptyList())
                    slots.onNew(
                        event.id.orEmpty(),
                        selectingGroup(chain),
                        connection.outbound.orEmpty(),
                    )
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
