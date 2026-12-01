# Radial node marks

Chosen design for the connection marks on a collapsed group's node dot.
The owner selected the 11 + 15 arc variant on 2026-12-01; the shipped
contract is [`node-connection-marks.md`](node-connection-marks.md). The
previous square-perimeter layout shipped in wonder.BE.

## Why the square layout needed a successor

The BE layout had 24 slots on the block perimeter. Along an edge the pitch
was 2.75dp, but two marks near a corner were only 1.3dp apart, so the
corners looked crowded. The inner track also sat close to the selected
white dot, and the outer track touched the block edge.

## Reference geometry

For an 11dp block (S = 11):

- O: block centre.
- B: midpoint of the top edge; OB = S/2 = 5.5dp.
- R: the segment OB.
- S: intersection of R with the selected marker's circumference; OS is the
  selected white dot radius, 2dp in the app.
- M, N: trisection points of S-B, M lower (closer to S), N upper. With
  S = 11: OM = 3.1667dp and ON = 4.3333dp.
- Cm: circle centred on O through M, radius OM (11 tiles).
- Cn: circle centred on O through N, radius ON (15 tiles).

## Chosen tiles

- 26 tiles: 11 on Cm, 15 on Cn, equally spaced on each circle.
- Tile shape: arc along the ring, 0.5dp thick, 0.85dp long, butt caps,
  white on the block's delay colour. Both tracks use the same length.
- The selected white centre dot stays (radius 2dp); S is its edge.

Fill order, clockwise from 12 o'clock:

| Slots | Track | Radius | Arc length | Pitch |
| --- | --- | --- | --- | --- |
| 1-11 | Cm (inner) | 3.1667dp | 0.85dp | 1.81dp |
| 12-26 | Cn (outer) | 4.3333dp | 0.85dp | 1.82dp |

Slot 1 starts at M's bearing (12 o'clock); slot 12 starts at N's bearing
(12 o'clock). Mask bit i maps to slot i+1; the allocator just has 26 slots.
The fill order makes counts 1-11 read as a complete inner ring, then 12-26
grow the outer ring.

## Clearances

The trisection makes the layout symmetric:

- inner tile edge to the selected marker: 0.9167dp;
- outer tile edge to the block edge: 0.9167dp;
- between the two tracks: 0.667dp radially;
- at 11dp the outer track's outer edge is 4.583dp from O; the flat block
  edge at 12/3/6/9 o'clock is at 5.5dp.

## Equal tile length and gap

Equal tile length and equal gap on both rings require equal arc pitch:
2*pi*r1/n1 = 2*pi*r2/n2, i.e. n2/n1 = r2/r1. With the S-B trisection the
radii are fixed at 19/6 and 13/3dp, so the ratio is 26/19.

- Exact integer solutions are n1 = 19k, n2 = 26k; the smallest is 45
  tiles at 1.05dp pitch. Too fine to read at 11dp.
- The chosen 11 + 15 split gives 1.81/1.82dp pitch, a 0.35% difference;
  the 0.95dp gaps are visually equal.
- Keeping 24 tiles, 10 + 14 is the near-equal split (1.99/1.95dp, 2.3%);
  it was the alternative if the mask had to stay at 24 slots.
- Keeping 8 + 16 would force the rings to 2.5dp and 5.0dp, leaving only
  0.25dp clearance; rejected because it undoes the trisection's margins.

## Why arcs, not radial ticks

The two tracks are only 1.167dp apart. A radial tick long enough to read
would leave under 0.1dp between them and merge the tracks. An arc keeps
the radial footprint at 0.5dp and spends its length along the
circumference, so both rings stay distinct. Straight tangential bars were
also considered; the arc differs by a sagitta of about 0.05dp inner and
0.02dp outer, invisible at 11dp, but follows the ring exactly.

## Prior art

The grammar is established; the specific S-B trisection rule was not found
in a search, and looks like a reasonable refinement of it.

- Sector dials: an inner hour chapter ring and an outer minute track, with
  hour markers bolder and minute ticks finer. The same major/minor
  hierarchy. <https://monochrome-watches.com/the-abcs-of-time-guide-and-history-of-sector-dials/>
- Dial gauges and instrument clusters: major and minor tick tracks with
  inside/outside alignment options for the minor track.
  <https://www.vtscada.com/help/Content/D_Widgets/Dev_SimpleRadialScale.htm>
- Compass roses: 8 principal winds plus 8 half-winds and 16 quarter-winds
  on concentric rings; an established 8/16 split.
  <https://en.wikipedia.org/wiki/Points_of_the_compass>
- Optical rotary encoders: concentric tracks of slots at different radii,
  each track with its own slot count.
  <https://info.dynapar.com/hs-fs/hub/291699/file-275136425-pdf/Magnetic_vs_Optical_white_paper_vf3.pdf>
- Activity rings and segmented circular progress: concentric arcs starting
  at 12 o'clock and sweeping clockwise; segmented variants light discrete
  slots. <https://github.com/MarkusNeusinger/anyplot/blob/c609c1c95c2dd848590a91615a4e1034a83e77fb/plots/gauge-activity-rings/specification.md>
- Circular indicator with two concentric major/minor scales, no second
  hand. <https://patents.google.com/patent/US20160076921>

## Implementation

- `NodeMarkGeometry.kt` holds 26 tile descriptors (angle, radius, arc
  length); `GroupDotsGrid` draws each mask bit as an arc.
- `NodeMarkSlots` allocates 26 stable slots; the tracker and mask are
  otherwise unchanged.
- Tests: 26 tiles, 11/15 split, 12 o'clock order, symmetric clearance,
  arc length/thickness, and no overlap within a track.

## Open checks

- Real-device legibility at 11dp: the tracks are 0.667dp apart; confirm
  the two rings read as two on the phone.
- The 0.9167dp clearances at 3x density.
