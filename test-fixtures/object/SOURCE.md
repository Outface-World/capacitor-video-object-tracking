# The object clips

`side-chair.jpg` is "Side Chair", a photograph from The Metropolitan Museum of Art's Open Access
collection, released under [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) (public
domain dedication). The file is the 960-pixel-wide copy on Wikimedia Commons:
<https://commons.wikimedia.org/wiki/File:Side_Chair_MET_213686.jpg>. No person is in it.

`object.mp4`, `object-turned.mp4` and `positions.json` are made from it by `make-clips.mjs`
(`npm run fixtures:object`) and are released under the repository's licence. A cut-out of the chair
moves across a generated background; `positions.json` gives its box in every frame. The on-device
tests detect it in both clips and check the box's centre against the box there.

`armchair.jpg` is "Armchair", a photograph from The Metropolitan Museum of Art's Open Access
collection, released under [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) (public
domain dedication). The file is the 960-pixel-wide copy on Wikimedia Commons:
<https://commons.wikimedia.org/wiki/File:Armchair_MET_DP-13325-001.jpg>. No person is in it.

`cover.mp4`, `cover-pair.mp4`, `cover.json` and `cover-pair.json` are made from the two photographs
by `make-cover-clips.mjs` (`npm run fixtures:cover`) and are released under the repository's
licence. A cut-out of the side chair moves along the top of the frame and passes behind a striped
panel; in `cover-pair.mp4` a cut-out of the armchair stands below the panel throughout. The JSON
files give the side chair's box in every frame and the frames where the panel hides it entirely.
The find-again tests track the side chair through the panel and check where it is lost and found.
