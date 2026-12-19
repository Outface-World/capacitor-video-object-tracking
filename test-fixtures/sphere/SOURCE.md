# The equirectangular clips

`edge.mp4`, `above.mp4`, `below.mp4`, `overhead.mp4` and `underfoot.mp4`, with a `.json` beside
each, are made by `make-clips.mjs` (`npm run fixtures:sphere`) from `../object/side-chair.jpg`
(see `../object/SOURCE.md`) and are released under the repository's licence. Each is a stitched
equirectangular video, 1280 × 640: the chair on a card 30° high, as a camera at the centre of the
sphere sees it, moves over a generated background along one path. The card stands upright on the
horizon paths. On the paths over the poles its top points the way it is going, so it stands upright
in the top view, whose top edge points to yaw 180°, and in the bottom view, whose top edge points to
yaw 0°.

Each `.json` gives the card's true direction (`yaw`, `pitch`), its size as an angle (`sizeDeg`)
and its box as fractions of the frame (`box`), in every frame. Frame 45 of each clip has the card
exactly on the left and right edges, or exactly over or under the pole.

`npm run fixtures:sphere -- --measure [file] [--size WxH]` makes 30 s of 5760 × 2880 HEVC, or the
size given, for the README's measurements, in the system's temporary folder unless a file is named.
No commit holds it.
