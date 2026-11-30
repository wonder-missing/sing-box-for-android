# Node connection marks

The collapsed Groups view engraves connection marks on each node block, so
the nodes currently carrying traffic are visible without expanding a group.
One block is one group item; the marks sit directly on that block.

## Where it shows

- Only in `GroupDotsGrid` (the rows of 11dp blocks under a collapsed group).
  Expanded rows and remote-server sessions show no marks.
- A block keeps its delay color and, when selected, its white center dot.
  Marks are white strokes on the block's own square.

## Mark layout

The 24 slots use the approved equal-division layout. Five horizontal lines
(top edge, three marks, bottom edge) divide the height into four equal
parts; four vertical lines on each half (edge, two columns, centre) divide
the width into three equal parts. A mark is 1.8/24 long and 1.1/24 thick of
the block side and never touches the edge.

| Slots | Side | Ring |
| --- | --- | --- |
| 1–3 | left | outer |
| 4–6 | bottom | outer |
| 7–9 | right | outer |
| 10–12 | top | outer |
| 13–15 | left | inner |
| 16–18 | bottom | inner |
| 19–21 | right | inner |
| 22–24 | top | inner |

## Allocation

`NodeMarkSlots` assigns a stable slot per connection id and outbound tag:

- A new connection takes the next free slot after that outbound's cursor.
- A closed connection frees only its own slot; freed slots are not
  backfilled until the cursor wraps.
- When all 24 slots are busy the connection still increments `count` but
  gets no mark.
- `reset` runs when the libbox connection stream restarts (`events.reset`),
  on CommandClient disconnect, and on ViewModel clear.

`NodeMarkTracker` applies libbox connection events: NEW allocates, CLOSED
frees, DNS outbounds and already-closed entries in the initial snapshot are
ignored. Marks are local-session only; a remote dashboard has no local
outbound tags.

## Code

- `telemetry/NodeMarkSlots.kt`: allocator, tracker, `NodeMark(mask, count)`.
- `compose/screen/dashboard/NodeMarkGeometry.kt`: normalized 24-slot
  geometry; list index and mask bit share the same order.
- `compose/screen/dashboard/GroupsCard.kt`: `GroupDotsGrid` draws marks.
- `compose/screen/dashboard/groups/GroupsViewModel.kt`: owns the Connections
  CommandClient and exposes `GroupsUiState.marks`.

## Tests

- `NodeMarkSlotsTest`: fill/drop, no backfill before wrap, wrap reuse,
  per-outbound independence, duplicate/unknown close, reset.
- `NodeMarkGeometryTest`: 24 distinct in-bounds slots, 12 horizontal and 12
  vertical, slot order, mark size.
