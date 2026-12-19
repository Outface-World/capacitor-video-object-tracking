# Changelog

Every release is listed here, newest first. Versions follow [semantic versioning](https://semver.org/).

## 0.3.0 (unreleased)

- `track()` and `detect()` take `projection: 'equirectangular'` for a stitched 360° video. A
  subject is followed across the left and right edges and over the points straight overhead and
  underfoot, and `detect()` searches the whole sphere on 14 flat views and returns each subject
  once.
- Rows and detections on such a video carry `yaw`, `pitch` and `fieldOfView`. A box may run on
  past the right edge onto the left, and a box over a pole is the frame's full width.
- A video not twice as wide as high, within 1 %, is refused as `not-equirectangular`.
- The example app has a 360° clip and switch, shows each row's direction and draws a follow view
  pointed at the subject.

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
