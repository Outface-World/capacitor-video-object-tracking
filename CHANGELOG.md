# Changelog

Every release is listed here, newest first. Versions follow [semantic versioning](https://semver.org/).

## 0.3.0 (unreleased)

- `track()` takes `findAgain`: with a loaded model, a box or a detection lost from view is found
  again by the detector, and the path carries on from a `recovered` row. The frames between have
  no rows. A threshold sets how alike a detection must be (0.7 by default), and a limit how long
  to look after each loss.
- With `findAgain` the detector checks the box as the subject is followed, so a subject covered
  slowly is lost instead of the box staying on the cover.
- `getJob()` and `trackProgress` give `findAgain`: whether it is on, and if not, the reason. A
  drawn box takes its label from the detector on the start frame, and `getJob()` reports it.
- `unloadModel()` leaves a model in use by a find-again track loaded until the track ends. On
  Android a job in a new process loads its model again from the same file.
- New refusals: `find-again-with-points`, `unknown-model`, `threshold-outside-range`,
  `max-gap-not-positive`.
- The example app offers the cover clip, a find-again switch with threshold and limit, and says
  when find-again is off and why.

## 0.2.0 (unreleased)

- `loadModel()` loads an object detection model the app supplies: a `.tflite` file on Android, a
  `.mlpackage` or `.mlmodelc` on iOS, from the device or the app's bundle. The model's metadata
  says its labels, input size and output type, or the `description` option does. `unloadModel()`
  releases it.
- `detect()` finds the subjects in one frame of a video file with a loaded model. YOLOX's output
  is the one decoded.
- `track()` takes a detection as its `subject`, and `getJob()` reports its label.
- `deviceInfo()` reports the device's model, chip, memory, OS version and accelerators;
  `benchmark()` times a loaded model alone.
- Models run on the GPU on Android, through LiteRT, with the CPU as fallback, and on the
  accelerators Core ML chooses on iOS. LiteRT and its GPU delegate are new Android dependencies.
- `tools/models.py` converts a YOLOX checkpoint into both files and fetches the test model.
- The example app loads a model from its bundle or a picked file (on iOS a zipped `.mlpackage`
  or `.mlmodelc`), shows the benchmark, draws the detections on a frame and tracks the one tapped.

## 0.1.0 (unreleased)

- `track()` follows a box or up to three points through a video file on the device, both ways from
  a start frame, and returns a job id at once.
- A track runs as a background job with `trackProgress` events, `getJob()` and `cancel()`. Tracks
  run one at a time; later ones queue.
- With `stream`, a running track sends its rows in `trackRows` events, forwards from the start
  frame first.
- `isAvailable()` is false on the web, where every other method is refused as `UNAVAILABLE`.
- Capacitor 7 and 8, Android 7.0 (API 24) and iOS 15, with Swift Package Manager and CocoaPods.
- An example app that draws a streamed track over the playing video.
