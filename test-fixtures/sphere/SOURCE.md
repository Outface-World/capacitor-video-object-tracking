# The equirectangular clips

`edge.mp4`, `above.mp4`, `below.mp4`, `overhead.mp4` and `underfoot.mp4`, with a `.json` beside
each, are made by `make-clips.mjs` (`npm run fixtures:sphere`) from `../object/side-chair.jpg`
(see `../object/SOURCE.md`) and are released under the repository's licence. Each is a stitched
equirectangular video, 1280 × 640: the chair on a card 30° high, as a camera at the centre of the
sphere sees it, moves over a generated background along one path. The card stands upright on the
horizon paths. Over the point overhead its top points to yaw 180°, and under the point underfoot to
yaw 0°, so it stands upright in the views `detect()` points at yaw 0°, 60° above and 60° below.

Each `.json` gives the card's true direction (`yaw`, `pitch`), its size as an angle (`sizeDeg`)
and its box as fractions of the frame (`box`), in every frame. Frame 45 of each clip has the card
exactly on the left and right edges, or exactly over or under the pole.

`edge-cover.mp4` and `edge-cover-pair.mp4`, with a `.json` beside each, are made by
`make-cover-clips.mjs` (`npm run fixtures:sphere-cover`) from `../object/side-chair.jpg` and
`../object/armchair.jpg` (see `../object/SOURCE.md`), under the same licence: 8 s of 1280 × 640 in
colour, the chair moving along the horizon behind a striped panel and out of it across the left
and right edge. `edge-cover-pair.mp4` adds the armchair, standing still across the edge below the
horizon. Each `.json` also says in which frames the panel hides all of the chair (`hidden`) and
none of it (`clear`).

`npm run fixtures:sphere -- --measure [file] [--size WxH]` makes 30 s of 5760 × 2880 HEVC, or the
size given, for the README's measurements, in the system's temporary folder unless a file is named.
No commit holds it.
