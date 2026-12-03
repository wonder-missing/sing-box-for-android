# Node connection marks

The collapsed Groups view engraves connection marks on each node block, so
the nodes currently carrying traffic are visible without expanding a group.
One block is one group item; the marks sit directly on that block.

Design rationale and rejected alternatives: [`node-mark-radial.md`](node-mark-radial.md).

## Where it shows

- Only in `GroupDotsGrid` (the rows of 11dp blocks under a collapsed group).
  Expanded rows and remote-server sessions show no marks.
- A block keeps its delay color and, when selected, its white center dot.
  Marks are white arcs on the block's own square.

## Mark layout

The 26 slots form two concentric tracks, filled clockwise from 12 o'clock:

| Slots | Track | Radius | Arc length | Pitch |
| --- | --- | --- | --- | --- |
| 1-11 | inner | 3.1667dp | 0.85dp | 1.81dp |
| 12-26 | outer | 4.3333dp | 0.85dp | 1.82dp |

The radii come from the S-B trisection: S is the selected marker's edge
(2dp), B the top edge midpoint (5.5dp), and the tracks sit at the two
trisection points (19/6dp and 13/3dp). Arc thickness is 0.5dp; the inner
edge clears the selected marker and the outer edge clears the block rim by
0.9167dp on both sides. Arcs use butt caps.

## Allocation

`NodeMarkSlots` assigns a stable slot per connection id, selecting group and
outbound tag. The selecting group is the first non-blank chain entry after
the outbound: the nearest group when groups are nested. A node shared by
several groups is marked only on the group whose chain used it.

- A new connection takes the next free slot after its key's cursor.
- A closed connection frees only its own slot; freed slots are not
  backfilled until the cursor wraps.
- When all 26 slots are busy the connection still increments `count` but
  gets no mark.
- A chain without a group (fewer than two entries) falls back to the empty
  group key; `GroupDotsGrid` draws it on any group that has no
  group-specific mark for that node.
- `reset` runs when the libbox connection stream restarts (`events.reset`),
  on CommandClient disconnect, and on ViewModel clear.

`NodeMarkTracker` applies libbox connection events: NEW allocates, CLOSED
frees, DNS outbounds and already-closed entries in the initial snapshot are
ignored. Marks are local-session only; a remote dashboard has no local
outbound tags.

## Code

- `telemetry/NodeMarkSlots.kt`: allocator, tracker, `NodeMark(mask, count)`.
- `compose/screen/dashboard/NodeMarkGeometry.kt`: 26 tile descriptors
  (angle, radius, arc length); list index and mask bit share one order.
- `compose/screen/dashboard/GroupsCard.kt`: `GroupDotsGrid` draws arcs.
- `compose/screen/dashboard/groups/GroupsViewModel.kt`: owns the Connections
  CommandClient and exposes `GroupsUiState.marks`.

## Tests

- `NodeMarkSlotsTest`: fill/drop, no backfill before wrap, wrap reuse,
  per-outbound independence, duplicate/unknown close, dropped-close count,
  reset, same outbound marked only on the group that used it, nested chain
  uses the nearest group, chainless fallback.
- `NodeMarkGeometryTest`: 26 tiles, 11/15 split, 12 o'clock order, symmetric
  clearance, arc length/thickness, no overlap within a track.
