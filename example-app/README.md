# Example app

A small Capacitor 8 app for trying the plugin on a device, an emulator or a simulator.

The line under the buttons is what `deviceInfo()` answers.

1. **Pick a video** from the device, **Use the generated clip**, **Use the 360° clip**, **Use the
   object clip** or **Use the cover clip**.
2. Pause on a frame. Choose **Box** and drag a box round the subject, or choose **Points** and tap
   up to three points on it. **Clear** starts again.
3. **Track** starts a streaming track from that frame. The bar shows its progress and **Cancel**
   stops it.
4. Play the video. The box or the points are drawn over it from the rows that have arrived; the
   part before the start frame fills in after the part that follows it.
5. The line at the bottom says how long a finished track took, or why a track failed. A refused
   call shows its code and reason there.

On a 360° video:

1. **Use the 360° clip**, which turns **360°** on, or pick a stitched equirectangular video and
   turn **360°** on. `track()` and `detect()` are then called with
   `projection: 'equirectangular'`. A flat video with **360°** on is refused as
   `not-equirectangular`.
2. Draw a box or points and **Track**, or **Detect** and tap a box. A box across the left and right
   edges is drawn in two parts, the rest of it from the left edge.
3. The line under the video shows the row's yaw, pitch and field of view as numbers, or each
   detection's.
4. The follow view under it is a smaller flat view of the playing video pointed at the row's
   direction, 1.4 times as wide as the row's field of view, from 20° to 150°. Before the first row
   and after a lost row it holds the last direction it had; at first it faces yaw 0, pitch 0,
   90° wide. It needs WebGL, and is hidden where the WebView has none.

To detect:

1. Choose the test model or the stand-in and **Load** it, or **Pick a model file**. The line under
   the buttons says what the model is and what runs it.
2. **Benchmark** runs the model alone and shows the median time of a run.
3. Pause on a frame and **Detect**. The boxes found are drawn with their label and confidence, and
   the line says how long `detect()` took.
4. Tap a box to track it from the frame `detect()` used. The finished track names the label.

To find a lost subject again:

1. Load the test model, then turn on **Find again**. It is off while no model is loaded.
2. **Threshold** is how much a detection must look like the subject to be taken for it, 0.7 when
   left as it is. **Limit, s** is how long to look after each loss, in seconds of video; left
   empty, the plugin looks to the end of the clip.
3. Use the cover clip, draw a box round the chair on the first frame, or detect and tap it, and
   **Track**. A points track goes without find-again, since points cannot be found again.
4. Play the video. The box goes while the panel hides the chair: no row covers the gap, so nothing
   is drawn there. The box on the frame where the chair is found again is green. The line at the
   bottom says how many times the subject was found again.
5. The line above **Track** says whether find-again is on, and once it is off, the reason and why.
   Draw a box over empty ground to see it go off with `no-detection-under-box`.

## The models

The app loads models from its web assets: `src/public/models/` becomes `public/models/` in the
app's bundle. Neither model is committed. From the repository's root:

- `npm run models:fetch` puts the test model there, `yolox_nano.tflite` and
  `yolox_nano.mlpackage`.
- `npm run models:check` puts the stand-in there, `bright.tflite` and `bright.mlpackage`. It is
  not trained: it finds bright patches on a dark ground, with the labels `bright` and `dark`, and
  finds the chair of the object clip as several boxes. It needs no download.

Run `npm run sync` again after either.

**Pick a model file** loads a model from the device. On Android it copies the picked `.tflite`
to the app's cache first, since `loadModel()` takes a file and the picker gives a `content://`
URI. On iOS a Core ML model is a folder, which the picker cannot choose: compress the
`.mlpackage` or `.mlmodelc` into a zip (**Compress** in Files or Finder) and pick the zip. A zip
is unpacked into the app's cache, in place of the last one, and the first model in it is loaded.
**Load** and **Pick a model file** are off while a model loads.

## Run it

From the repository's root:

```shell
npm install
npm run build
cd example-app
npm install
npm run sync
npx cap run android   # or: npx cap run ios
```

The app depends on the plugin in the folder above (`file:..`), so a change to the plugin's native
code is picked up by the next build. After a change to `src/`, run `npm run build` at the root
again.

## The generated clip

`src/assets/clip.mp4` is 30 s of 1920 × 1080 at 30 frames a second: a textured card that moves
once round an ellipse over a background that stands still. `npm run clip` makes it again with
`ffmpeg` (`scripts/make-clip.mjs`). The plugin reads files, so the app copies the clip from its
web assets to its cache directory before tracking it.

The README's Measurements table is filled from this clip: start a track from the first frame with
a box round the card, and again with three points on it.

## The 360° clip

`src/assets/sphere.mp4` is 12 s of a stitched equirectangular video, 1440 × 720 at 30 frames a
second: the chair card of the plugin's 360° test clips going once round the meridian of yaw 0° and
180°, over the point overhead at 3 s, across the left and right edges at 6 s and under the point
underfoot at 9 s. `npm run clip:sphere` makes it again with `ffmpeg`
(`scripts/make-sphere-clip.mjs`, from `test-fixtures/sphere/scene.mjs`).

## What it uses

- `@capawesome/capacitor-file-picker` to pick a video, and a model file or a zip of one. It
  returns a content URI on Android and a file path on iOS, and `track()` takes either.
- `@capacitor/filesystem` to copy the clips, a model picked on Android and the files of a picked
  zip, to files.
- `fflate` to unpack a picked zip.

## The object clip and the cover clip

`npm run fixtures:object` at the root makes the object clip from `test-fixtures/object/`: a chair
cut out of a photograph, moving over a generated background. `npm run fixtures:cover` makes the
cover clip there: the same chair moves along the top of the frame, passes behind a striped panel
and comes out on the other side. The app copies each as it copies the generated clip.

The README's find-again measurements are taken on the cover clip by the device tests
(`FindAgainOnDeviceTest`, `FindAgainModelTests`), not in the app: a box round the chair on the
first frame, tracked with find-again on and off.
