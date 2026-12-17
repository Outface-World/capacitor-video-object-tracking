# Example app

A small Capacitor 8 app for trying the plugin on a device, an emulator or a simulator.

1. **Pick a video** from the device, or **Use the generated clip**.
2. Pause on a frame. Choose **Box** and drag a box round the subject, or choose **Points** and tap
   up to three points on it. **Clear** starts again.
3. **Track** starts a streaming track from that frame. The bar shows its progress and **Cancel**
   stops it.
4. Play the video. The box or the points are drawn over it from the rows that have arrived; the
   part before the start frame fills in after the part that follows it.
5. The line at the bottom says how long a finished track took, or why a track failed.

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

## What it uses

- `@capawesome/capacitor-file-picker` to pick a video. It returns a content URI on Android and a
  file path on iOS, and `track()` takes either.
- `@capacitor/filesystem` to copy the generated clip to a file.
