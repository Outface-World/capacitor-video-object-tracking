# capacitor-video-object-tracking

Follows a subject through a video file on the device, for Capacitor apps on Android and iOS.

The app gives a video file, a time in it, and a box drawn round the subject or one to three points tapped on it. The plugin follows the box or the points forwards and backwards from that frame and returns a path: one row per sampled frame with the position, a confidence and a state. Tracking runs as a background job with progress, and can send its rows as they are tracked so an overlay can be drawn while the job is still running.

The plugin also finds subjects in one frame with an object detection model the app supplies, and a track can start from one of them. `deviceInfo()` and `benchmark()` say what the device has and how fast a model runs on it.

Everything runs on the device. The plugin makes no network request and uploads nothing.

Both work on 360° video too: a stitched equirectangular file, followed and searched over the whole sphere.

## Install

```bash
npm install capacitor-video-object-tracking
npx cap sync
```

## Minimum versions

| | Minimum |
|---|---|
| Capacitor | 7 or 8 |
| Android | 7.0 (API 24) |
| iOS | 15, with Swift Package Manager or CocoaPods |

There is no web implementation: on the web `isAvailable()` resolves `{ available: false }` and the other methods reject with the code `UNAVAILABLE`. Adding and removing listeners works on the web, and no event comes.

## Usage

```typescript
import { VideoObjectTracking } from 'capacitor-video-object-tracking';

const rows = await VideoObjectTracking.addListener('trackRows', (event) => {
  // The rows of one batch: forwards in time order first, then the part before the start frame, latest first.
  draw(event.rows);
});
const progress = await VideoObjectTracking.addListener('trackProgress', (event) => {
  if (event.state === 'failed') console.warn(event.failure?.message);
});

const { jobId } = await VideoObjectTracking.track({
  video: '/data/user/0/com.example.app/files/clip.mp4',
  startTimeMs: 4200,
  range: { startMs: 0, endMs: 30000 },
  box: { x: 0.42, y: 0.31, width: 0.12, height: 0.3 },
  stream: true,
});

// Later: the finished path, or the job's state.
const job = await VideoObjectTracking.getJob({ jobId });
if (job.state === 'done') save(job.path);

// Stop a queued or running job, or release a finished job's path.
await VideoObjectTracking.cancel({ jobId });
```

Detection, with a model the app ships in its web assets:

```typescript
const model = await VideoObjectTracking.loadModel({ path: 'public/models/detector.tflite' }); // .mlpackage on iOS
const { timeMs, detections } = await VideoObjectTracking.detect({
  modelId: model.modelId,
  video: '/data/user/0/com.example.app/files/clip.mp4',
  timeMs: 4200,
  labels: ['person'],
});
// The most confident first. Start a track from one, at the frame detect() used.
const { jobId } = await VideoObjectTracking.track({ video, startTimeMs: timeMs, subject: detections[0] });
```

## How a track runs

- **The video** is a file on the device: an absolute path, a `file://` URL or, on Android, a `content://` URI the app can read. A network URL is refused. iOS takes the container type from the file's extension, so the file needs one (`.mp4`, `.mov`).
- **Positions** are fractions of the frame as displayed, after the video's rotation: `0,0` is the top left and `1,1` the bottom right. Times are the video's presentation time in milliseconds.
- **Sampling.** Frames are tracked at up to 30 a second of video, counted from the start frame, which is always a row. A 60 fps file is tracked on every other frame.
- **Order.** The track runs forwards from the start frame to the end of the range, then backwards from the start frame to the range's beginning. A range that begins at the start time has no backward part.
- **Losing the subject.** A side of the path ends at the range's end, or with one row of state `lost` at the first sampled frame without the subject. With points, each point is lost on its own and the side ends when the last one is. The tracker loses a box when most of it is covered at once or its centre leaves the frame; a subject covered slowly can leave the box on the cover with no `lost` row. With `findAgain` the detector also checks the box, and a lost subject is looked for again ("Finding a lost subject again" below).
- **Confidence** is the tracker's own score scaled to 0–1: how closely the picture under the box or points matches the frame before. It compares rows of this plugin with each other and nothing else. It is 1 on the start frame and 0 on a `lost` row. On a `recovered` row it is the detection's likeness to the subject instead.
- **Jobs** run one at a time, in the order they were asked for. A job is `queued`, `running`, `done`, `failed` or `cancelled`; `getJob()` answers `unknown` for an id the plugin does not hold. A job that has ended is kept, a `done` one with its path, until the app calls `cancel()` for it: on Android in the app's files, across restarts of the app; on iOS in memory, until the app's process ends. Call `cancel()` once a finished path has been read, or its file stays.
- **Nothing to follow.** A box or point on flat colour or on one straight edge fails the job with the reason `nothing-to-follow`, decided from the start frame alone, also while the job is queued behind another.
- **In the background.** On Android a job is WorkManager work: it carries on with the app in the background and outlives the app's process, and a job the system stops starts again from the start frame, up to three runs in all: stopped a third time, it fails. After the app's process ends, the system can hold the new process until the app is opened again; the job carries on then. A track over more than 60 s of footage, and any track with find-again on an equirectangular video, runs as a foreground service with a notification, whose title is the `notificationTitle` option, so the system does not stop it after ten minutes. Android does not let a job that starts while the app is in the background become a foreground service; it runs as ordinary work then. On iOS jobs are held in memory: a job running when the app goes to the background is stopped and starts again from the start frame when the app returns, and jobs end with the process. A job is never `done` with part of a path.
- **A `content://` video.** Android ends the access a picker gave to a URI with the app's process, unless the app keeps it. Where the URI offers that (the system photo picker, the document picker), the plugin keeps it from `track()` until the job ends, with `takePersistableUriPermission`, and then gives it up. Access the app had kept before `track()` is left alone: an app that needs the access after the job keeps it first. Where a URI's access cannot be kept and ends with the app's process, a job that has not finished is dropped at its next run: it sends `trackProgress` with the state `unknown`, and `getJob()` answers `unknown`.
- **Streaming.** With `stream: true` the job sends `trackRows` events as it goes. A job that starts again sends its rows again with the next `run` number: drop the rows of earlier runs.

## Finding a lost subject again

```typescript
const model = await VideoObjectTracking.loadModel({ path: 'public/models/detector.tflite' });
const { jobId } = await VideoObjectTracking.track({
  video,
  startTimeMs: 4200,
  box: { x: 0.42, y: 0.31, width: 0.12, height: 0.3 }, // or subject: a detection
  findAgain: { modelId: model.modelId, threshold: 0.7, maxGapMs: 10000 },
  stream: true,
});
```

- **The option.** `findAgain` names a model from `loadModel()`. It is off by default, and a track without it runs as above. It takes a box or a detection as the subject: with points it is refused as `find-again-with-points`, and with an id the plugin does not hold as `unknown-model`.
- **The subject's label.** A drawn box takes the label of the detection on the start frame that overlaps it most, at an intersection over union of 0.3 or more, among detections of confidence 0.25 or more. A detection brings its label, and the model must find that label under the detection's box on the start frame in the same way: a detection from a model without that label finds none. With none, the track runs without find-again, and says so (below): the box can still be followed.
- **Noticing a hidden subject.** While the subject is followed, the detector runs on one frame every 200 ms of video, the first sampled frame at least 190 ms after its last run. A detection of the label "on the box" has its centre inside the box or holds the box's centre. After two runs in a row with none, the subject is lost on that frame. This notices a subject covered slowly, which the tracker alone can follow onto the cover. So a track with `findAgain` can end a stretch earlier than the same track without it, and is slower while nothing is lost.
- **Looking.** After a `lost` row, the detector runs on one frame every 200 ms of video on that side of the start frame. It scores each detection of the label for likeness to the subject and takes the most alike at or above the threshold. That frame's row is `recovered`, with the detection's box and the likeness as its confidence, and the tracker follows the box from there: the rows after it are `tracked`. A subject can be lost and found again more than once. Going back from the start frame, the `recovered` row is the earlier one in time.
- **The gap.** The frames between a `lost` row and its `recovered` row have no rows: nothing is guessed across a gap. Draw nothing there.
- **The likeness** is the plugin's own score, 0 to 1: the colours of the top and bottom halves of a box, weighted towards its middle, against a running average of the subject's colours from the detector's checks while it was followed. It uses no size, shape or place. It cannot tell apart two subjects of the label that look the same: find-again can take the other one.
- **The threshold**, 0.7 by default, is how alike a detection must be. On the generated cover clip with a second chair beside the subject (`test-fixtures/object/cover-pair.mp4`), the subject's detections after the cover scored 0.917 at the lowest and the other chair's 0.262 at the highest. 0.7 is nearer the subject's score than the other's, so a wrong subject is rarer than a missed one. Lower it for footage where the subject's look changes, with the light or as it turns; raise it where subjects of the label look alike.
- **The limit**, `maxGapMs`, is how long to look after each loss, in milliseconds of video from the `lost` row. Past it, that side of the path ends at the `lost` row. Without it, the plugin looks to the end of the range, with a detector run every 200 ms of video.
- **Find-again turns off** for the rest of the job when the drawn box has no detection under it (`no-detection-under-box`), when the model cannot be had (`model-unavailable`, below) or when a run of the detector fails (`detector-failed`). The track goes on, and a subject lost after that ends its side. `trackProgress` and `getJob()` give `findAgain`: `{ on: true }`, or `{ on: false, off, message }` with the reason and one line that says why. The path so far stands, and the job still ends `done`. A stopped job does not turn it off.
- **`unloadModel()`** while a track uses the model resolves at once. The id is gone: a new `track()`, `detect()` or `benchmark()` with it is refused as `unknown-model`. Each track asked for with the model, queued or running, keeps it until the track ends, and the model leaves memory when the last of them ends. A `detect()` on a model a track is using waits its turn with the track's runs.
- **On Android, in a new process.** A job that runs after the app's process has ended loads the model again from the path `loadModel()` was given, with the same `description`. If the file is gone or no longer loads, the track runs without find-again, turned off as `model-unavailable`. On iOS jobs end with the process.
- **On 360° video.** With `projection: 'equirectangular'` find-again works the same over the whole sphere. While the subject is followed, each check runs the model on one flat view pointed at the subject, twice its size across, from 40° to 110°. Once it is lost, each run takes the 14 views of `detect()` (below), so looking costs about 14 times a check. On Android such a track runs as a foreground service whatever its length ("In the background" above). A subject is found again across the left and right edges, and a `recovered` row carries `yaw`, `pitch` and `fieldOfView`. The checks need the model to recognise the subject in an upright view: a subject it misses there, such as one turned upside down past a pole, is lost while in plain view and found again where the model sees it. On the example app's 360° clip, whose card is upside down after it passes overhead, the card is lost from about 3.6 s to 8 s with find-again on, and followed throughout without it.
- **Streaming.** A `lost` row is sent at once, with any rows before it not sent yet, so an overlay can stop drawing while the plugin looks. `recovered` rows are sent like any other, and `trackProgress` events keep coming while the plugin looks.

## 360° video

```typescript
const { jobId } = await VideoObjectTracking.track({
  video,
  startTimeMs: 4200,
  projection: 'equirectangular',
  box: { x: 0.97, y: 0.42, width: 0.06, height: 0.17 }, // across the right edge onto the left
});
const { detections } = await VideoObjectTracking.detect({ modelId, video, timeMs: 4200, projection: 'equirectangular' });
```

- **The file.** `projection: 'equirectangular'` is for a stitched 360° video in the equirectangular projection: the whole sphere round the camera in one frame twice as wide as it is high. A file whose frame as displayed is not 2:1 within 1 % is refused as `not-equirectangular`. Nothing checks that the file is stitched: a camera's raw file of two fisheye pictures side by side can be 2:1 too, and is then followed as if it were the sphere. Stitch it first, in the camera's app or tool. A decoder that cannot open the file's size fails the job as `unreadable-video`; Android's emulators stop at 4096 pixels wide, and so do many phones (see "Measurements").
- **Directions.** Across the frame, yaw runs from -180° at the left edge through 0 at the middle to 180° at the right, positive to the right. Down the frame, pitch runs from 90° at the top (straight overhead) through 0 on the horizon, the middle row, to -90° at the bottom (straight underfoot). Yaw is 0 straight overhead and underfoot.
- **Rows and detections** carry `yaw` and `pitch`, the direction of the subject's centre, and `fieldOfView`, the angle across the smallest circle round that direction that holds the box or points, with no margin: for a box the circle through its farthest corner, for points the circle through the farthest point. A flat view pointed at `yaw` and `pitch` whose shorter side spans `fieldOfView` shows the box; on a track the subject itself may reach up to about a degree past it, as far as the track is off. Add a margin to keep it in view as it moves. A `lost` row carries none of the three.
- **Boxes across the edges.** A box across the left and right edges has `0 <= x < 1` and `x + width > 1`: it runs on past the right edge and onto the left by `x + width - 1`. Draw it in two parts. `track()` takes such a box on an equirectangular video, no wider than the frame. On a flat video a box past the right edge is refused as `position-outside-frame`.
- **Boxes over the poles.** A box round the point straight overhead or underfoot is the frame's full width, `x` 0 and `width` 1, and reaches the top or the bottom. Its `yaw` and `pitch` say where the subject is.
- **Following.** The subject is followed everywhere, across the left and right edges and over the poles, both ways in time. The plugin follows it on a 480 × 480 flat view cut round it from each frame and turns the view after it: upright, its top towards the point overhead, within 75° of the horizon, and the shortest way nearer the poles. Rows are not smoothed. Frames are read at 720 pixels high. Points must lie within 60° of their middle, inside one view: a point farther out has nothing to follow.
- **Detecting.** `detect()` runs the model on 14 square flat views, each 110° across, that cover the sphere: six round the horizon at yaw 0, ±60, ±120 and 180, and four at 60° above and four at 60° below at yaw 0, ±90 and 180. Each view is upright, so a subject standing upright at 60° above or below is upright in one; the points overhead and underfoot are 30° from the middle of four views. A subject seen in more than one view is returned once, with the label of the view surest of it; two subjects that one view returns apart, such as a bag held by a person, stay two. Two subjects come back as one when no single view returns both: two whose boxes overlap by about half, and a subject inside another of the same label, or of another label and more than a tenth of its size. This happens when each is seen by a different view, or when every view that sees both finds only one. `labels`, `minConfidence` and `maxResults` apply to the whole result. A detection on an equirectangular video can be passed to `track()` as `subject` with the same `projection`.
- **Finding again.** `findAgain` works on an equirectangular video too: see "Finding a lost subject again" above.
- **Jobs.** Streaming, `getJob()`, `cancel()`, the background and the queue work as for a flat video, and a job the system starts again keeps its projection.

`docs/how-it-works.md` → "360° video" says how the views are made and the detections merged.

## Models

The app supplies the model: the plugin loads a file and ships none.

- **The output type.** The plugin decodes one layout, YOLOX's: one output of shape `[1, N, 5 + C]`, a row for each anchor of the strides 8, 16 and 32 (`N` is the sum of `(W / s) × (H / s)`), each row the box's centre and size relative to its anchor, the objectness and one score per class, both already between 0 and 1. A model of another layout is refused as `unsupported-output-type` (a pose, segmentation or other output) or as `model-mismatch` (a layout that does not fit its description). The output of Ultralytics YOLOv8 and v11 is not decoded.
- **The files.** Android takes a `.tflite` file for LiteRT. iOS takes a Core ML `.mlpackage` or `.mlmodelc` folder; a `.mlpackage` is compiled on the device the first time it loads, and `loadModel()` returns after that. A model is a file on the device (an absolute path or a `file://` URL) or a path inside the app's bundle: the web assets are `public/` there on both platforms. Unpacking a downloaded archive is the app's concern. Models with float32 input and output only: a model whose input or output is of another type (float16, or whole numbers in a fully quantised model) is refused as `model-mismatch`.
- **The metadata.** The plugin reads one entry, `detector`, a JSON object with `outputType` (`"yolox"`), `labels` (the class names in class order) and `inputSize` (`{ "width": 416, "height": 416 }`). In a `.tflite` file it is a metadata entry of the model; in Core ML it is a user-defined metadata entry. A model without it loads with the `description` option, whose fields replace the metadata's.
- **What the plugin gives a model.** The frame, turned upright, is scaled to fit the input size with its aspect kept and placed at the top left; the rest is grey (114). One float32 image input, in BGR order, with values from 0 to 255, channels last or first. This is how YOLOX is trained. The boxes are mapped back to the frame as displayed.
- **Detections.** `detect()` reads the last frame at or before the time and returns any class the labels name: each anchor gives its most likely label, with a confidence of the objectness times that label's score. Overlapping boxes of one label (intersection over union above 0.45) are kept once, the most confident, and so are boxes of different labels over 0.7. By default detections under a confidence of 0.25 are dropped and at most 100 are returned. Calls on one model run one at a time; `detect()` does not wait for a track to end, but takes its turn with the detector runs of a track with `findAgain` on the same model.
- **What runs it.** On Android the GPU, through LiteRT's GPU delegate, and the CPU where the GPU refuses the model at load or at its first run. The plugin runs no model on an NPU, and `deviceInfo()` lists it as `not-supported`. On iOS Core ML chooses among the Neural Engine, the GPU and the CPU; from iOS 17.4 `loadModel()` and `benchmark()` report the ones it planned for the model, and before then the ones the plugin allows. A simulator runs models on the CPU. `benchmark()` runs the model alone on generated input, 3 runs to warm up and 10 timed, and returns the median.
- **Loaded models** stay loaded until `unloadModel()` or the end of the app's process; a track with `findAgain` keeps its model until the track ends. A model too large for the device is refused as `load-failed`, with the platform's error.
- **The licence.** A model's weights come with their own licence, and shipping them in an app is the app's concern.
- **On iOS in the background**, a `detect()` or `benchmark()` the system stops is refused as `interrupted`. Call it again.

### Converting a model

`tools/models.py` converts a YOLOX checkpoint (`.pth`, from the YOLOX repository's training code) into both files, with the metadata written in:

```bash
npm run models:convert -- --checkpoint my.pth --variant s --labels labels.json --size 640 --out out/ --name my-model
```

`--variant` is the size the checkpoint was trained as (`nano`, `tiny`, `s`, `m`, `l` or `x`), `--labels` a JSON list of its class names (COCO's 80 by default) and `--size` the input size, a multiple of 32. The first run makes a virtual environment in `tools/.venv` from the pinned `tools/requirements.txt`. It needs Python 3.12 on macOS or Linux. Both files are written on either; `npm run models:check`, which converts a small stand-in and compares each file's output with PyTorch's, runs the Core ML file on macOS only.

### The test model

The tests and the example app use YOLOX-Nano at 416 × 416, trained on COCO's 80 classes. `npm run models:fetch` downloads its checkpoint from the YOLOX project's release `0.1.1rc0` (<https://github.com/Megvii-BaseDetection/YOLOX/releases/tag/0.1.1rc0>) and the YOLOX source at a fixed commit, checks both against the SHA-256 in `tools/sources.json`, and converts it into `models/` and the example app's web assets. The YOLOX repository is published under the Apache License 2.0 and states no separate terms for its weights. No model file is in this repository or the npm package.

### App size

LiteRT and its GPU delegate are dependencies of the plugin on Android, so every app that uses the plugin carries them, also one that only tracks. Their native libraries add, before compression, 7.1 MB for `arm64-v8a` (`libtensorflowlite_jni.so` 4.5 MB, `libtensorflowlite_gpu_jni.so` 2.6 MB), 4.2 MB for `armeabi-v7a`, 9.0 MB for `x86_64` and 9.4 MB for `x86`. An app bundle delivers each device its own ABI only. The GPU delegate's manifest declares the system's OpenCL libraries as optional native libraries. iOS adds nothing: Core ML is part of the system.

## Android permissions

The plugin's manifest declares these, and Android merges them into the app's:

| Permission | Why |
|---|---|
| `android.permission.FOREGROUND_SERVICE` | A track over more than 60 s of footage, or with find-again on an equirectangular video, runs as a foreground service, so the system does not stop it after ten minutes |
| `android.permission.FOREGROUND_SERVICE_DATA_SYNC` | The foreground service's type on Android 14 |
| `android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING` | The foreground service's type from Android 15 |

It declares no network permission and no runtime permission, and LiteRT declares none. The foreground service's notification is shown only where the app holds the notification permission; the track runs either way. Reading a `content://` URI needs whatever access the app already has to it; "How a track runs" says how long the plugin keeps it.

WorkManager, which runs the jobs, declares permissions in its own manifest: `WAKE_LOCK`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED` and `FOREGROUND_SERVICE`. The plugin sets no network constraint on its work.

## Example app

`example-app/` is a small Capacitor app that picks a video or uses a generated clip, takes a box or up to three points on a frame, runs a streaming track and draws the result over the video. It also shows `deviceInfo()`, loads a model and benchmarks it, draws what `detect()` finds on the paused frame, and tracks the box tapped. It offers a generated cover clip and a find-again switch with threshold and limit fields, and says when find-again is off and why. With **360°** on, it tracks and detects on an equirectangular video, shows each row's yaw, pitch and field of view, and draws a follow view: a flat view of the playing video pointed where the subject is. See [CONTRIBUTING.md](CONTRIBUTING.md) for how to run it.

## Measurements

How long one track took over 30 s of the example app's generated 1080p clip (1920 × 1080, 30 frames a second, 900 rows), started from the first frame. These are measurements, not targets. An emulator or a simulator runs on the host computer's processor and says little about a phone. A debug build on iOS is far slower than a release build: the same box took 47.7 s and the same three points 19.6 s.

| Device | Box | Three points |
|---|---|---|
| Android emulator: Android 16 (API 36), arm64, on an Apple M6 Mac; debug build | 86.0 s | 62.8 s |
| iOS simulator: iPhone 18 Pro, iOS 27.0, on the same Mac; release build | 2.1 s | 2.0 s |
| Android phone | not measured | not measured |
| iPhone | not measured | not measured |

How long `detect()` took on one frame of a 1080p clip (the example app's object clip, 1920 × 1080, at 1 s, straight after **Benchmark**), and the `benchmark()` median, with the test model. Measured in the example app. The emulator and the simulator ran the model on the CPU.

| Device | `detect()` | `benchmark()` |
|---|---|---|
| Android emulator: Android 16 (API 36), arm64, on an Apple M6 Mac; debug build | 134 ms | 14.4 ms |
| iOS simulator: iPhone 18 Pro, iOS 27.0, on the same Mac; debug build | 212 ms | 14.3 ms |
| Android phone | not measured | not measured |
| iPhone | not measured | not measured |

How long one track took over the generated cover clip (`test-fixtures/object/cover.mp4`, 1280 × 720, 30 frames a second, 8 s), started from the first frame with a box round the chair, with the test model for find-again. The chair passes behind a panel. With find-again on, the path has a gap while the chair is hidden and 169 rows; with it off, the tracker follows the box onto the panel and the path has all 240 rows. Measured by the on-device tests (`FindAgainOnDeviceTest` and `FindAgainModelTests`).

| Device | Find-again off | Find-again on |
|---|---|---|
| Android emulator: Android 16 (API 36), arm64, on an Apple M6 Mac; debug build | 14.6 s | 21.9 s |
| iOS simulator: iPhone 18 Pro, iOS 27.0, on the same Mac; debug build | 11.8 s | 13.5 s |
| Android phone | not measured | not measured |
| iPhone | not measured | not measured |

360° video: how long one track took over 30 s of a stitched equirectangular clip (HEVC, 30 frames a second, 900 rows), a box drawn round the card on the first frame, and how long `detect()` took on its frame at 1 s with the test model. The clips are what `npm run fixtures:sphere -- --measure` makes, 5760 × 2880 (5.7K) and 3840 × 1920 (4K); CONTRIBUTING.md says how the table is filled. The emulator and the simulator ran the model on the CPU.

| Device | 5.7K track | 5.7K `detect()` | 4K track | 4K `detect()` |
|---|---|---|---|---|
| Android emulator: Android 16 (API 36), arm64, on an Apple M6 Mac; debug build | cannot read: its decoders stop at 4096 × 4096, and the job fails as `unreadable-video` | cannot read | 415.3 s | 26.7 s |
| iOS simulator: iPhone 18 Pro, iOS 27.0, on the same Mac; release build | 5.5 s | 856 ms | 5.6 s | 480 ms |
| Android phone | not measured | not measured | not measured | not measured |
| iPhone | not measured | not measured | not measured | not measured |

## Errors

A method that refuses rejects with an error whose `code` says why. The codes of `track()`, `loadModel()` and `detect()` are the types `TrackRefusalReason`, `LoadRefusalReason` and `DetectRefusalReason` in [`src/definitions.ts`](src/definitions.ts), with what each means:

| Method | Codes |
|---|---|
| `track()` | `UNAVAILABLE`, `invalid-options`, `network-url`, `no-subject`, `box-and-points`, `too-many-points`, `position-outside-frame`, `empty-range`, `start-outside-range`, `range-outside-video`, `not-equirectangular`, `find-again-with-points`, `unknown-model`, `threshold-outside-range`, `max-gap-not-positive` |
| `loadModel()` | `UNAVAILABLE`, `invalid-options`, `network-url`, `no-file`, `not-a-model`, `missing-description`, `unsupported-output-type`, `model-mismatch`, `load-failed` |
| `detect()` | `UNAVAILABLE`, `invalid-options`, `network-url`, `unknown-model`, `unknown-label`, `confidence-outside-range`, `max-results-below-one`, `unreadable-video`, `time-outside-video`, `not-equirectangular`, `interrupted` (iOS), `failed` |

## API

<docgen-index>

* [`isAvailable()`](#isavailable)
* [`track(...)`](#track)
* [`getJob(...)`](#getjob)
* [`cancel(...)`](#cancel)
* [`addListener('trackProgress', ...)`](#addlistenertrackprogress-)
* [`addListener('trackRows', ...)`](#addlistenertrackrows-)
* [`removeAllListeners()`](#removealllisteners)
* [`loadModel(...)`](#loadmodel)
* [`unloadModel(...)`](#unloadmodel)
* [`detect(...)`](#detect)
* [`deviceInfo()`](#deviceinfo)
* [`benchmark(...)`](#benchmark)
* [Interfaces](#interfaces)
* [Type Aliases](#type-aliases)

</docgen-index>

<docgen-api>
<!--Update the source file JSDoc comments and rerun docgen to update the docs below-->

### isAvailable()

```typescript
isAvailable() => Promise<AvailableResult>
```

Whether tracking works here: true on Android and iOS, false on the web.

**Returns:** <code>Promise&lt;<a href="#availableresult">AvailableResult</a>&gt;</code>

**Since:** 0.0.1

--------------------


### track(...)

```typescript
track(options: TrackOptions) => Promise<TrackResult>
```

Start following a box, or one to three points, through a range of a video file.

Resolves at once with the id of a background job. The job tracks forwards from the start
frame to the end of the range, then from the start frame back to the beginning of the range.
Each side ends at the end of the range or where the subject is lost, unless `findAgain` finds
it again. Tracks run one at a time: a job started while another runs is `queued`.

A request the plugin cannot run is rejected at once. The error's `code` is a
`TrackRefusalReason`.

| Param         | Type                                                  |
| ------------- | ----------------------------------------------------- |
| **`options`** | <code><a href="#trackoptions">TrackOptions</a></code> |

**Returns:** <code>Promise&lt;<a href="#trackresult">TrackResult</a>&gt;</code>

**Since:** 0.0.1

--------------------


### getJob(...)

```typescript
getJob(options: JobOptions) => Promise<TrackJob>
```

Read a job: its state, how far along it is and, once `done`, the path.

An id the plugin does not hold resolves with the state `unknown`.

| Param         | Type                                              |
| ------------- | ------------------------------------------------- |
| **`options`** | <code><a href="#joboptions">JobOptions</a></code> |

**Returns:** <code>Promise&lt;<a href="#trackjob">TrackJob</a>&gt;</code>

**Since:** 0.0.1

--------------------


### cancel(...)

```typescript
cancel(options: JobOptions) => Promise<void>
```

Cancel a queued or running job: it ends as `cancelled`, with no path, and its temporary
files are removed.

On a job that has already ended (`done`, `failed` or `cancelled`), release it: its path is
dropped and `getJob()` answers `unknown` from then on. An ended job is kept until it is
released: on Android across restarts of the app, on iOS until the app's process ends. Call
this once a finished path has been read. An id the plugin does not hold resolves without
doing anything.

| Param         | Type                                              |
| ------------- | ------------------------------------------------- |
| **`options`** | <code><a href="#joboptions">JobOptions</a></code> |

**Since:** 0.0.1

--------------------


### addListener('trackProgress', ...)

```typescript
addListener(eventName: 'trackProgress', listenerFunc: (event: TrackProgressEvent) => void) => Promise<PluginListenerHandle>
```

A job changed state or moved on. Sent for every job, at most five times a second while it
runs.

| Param              | Type                                                                                  |
| ------------------ | ------------------------------------------------------------------------------------- |
| **`eventName`**    | <code>'trackProgress'</code>                                                          |
| **`listenerFunc`** | <code>(event: <a href="#trackprogressevent">TrackProgressEvent</a>) =&gt; void</code> |

**Returns:** <code>Promise&lt;<a href="#pluginlistenerhandle">PluginListenerHandle</a>&gt;</code>

**Since:** 0.0.1

--------------------


### addListener('trackRows', ...)

```typescript
addListener(eventName: 'trackRows', listenerFunc: (event: TrackRowsEvent) => void) => Promise<PluginListenerHandle>
```

A batch of rows from a job started with `stream: true`.

| Param              | Type                                                                          |
| ------------------ | ----------------------------------------------------------------------------- |
| **`eventName`**    | <code>'trackRows'</code>                                                      |
| **`listenerFunc`** | <code>(event: <a href="#trackrowsevent">TrackRowsEvent</a>) =&gt; void</code> |

**Returns:** <code>Promise&lt;<a href="#pluginlistenerhandle">PluginListenerHandle</a>&gt;</code>

**Since:** 0.0.1

--------------------


### removeAllListeners()

```typescript
removeAllListeners() => Promise<void>
```

Remove every listener of this plugin.

**Since:** 0.0.1

--------------------


### loadModel(...)

```typescript
loadModel(options: LoadModelOptions) => Promise<LoadedModel>
```

Load a detection model the app supplies: a `.tflite` file on Android, a `.mlpackage` or
`.mlmodelc` folder on iOS.

Resolves once the model is ready to run, with a new id for `detect()`, `benchmark()` and
`unloadModel()`. Several models can be loaded at once. A loaded model stays loaded until
`unloadModel()` or the end of the app's process. A `.mlpackage` is compiled the first time it
is loaded, which takes longer than later loads.

A model the plugin cannot load is rejected, and nothing stays loaded. The error's `code` is a
`LoadRefusalReason`.

| Param         | Type                                                          |
| ------------- | ------------------------------------------------------------- |
| **`options`** | <code><a href="#loadmodeloptions">LoadModelOptions</a></code> |

**Returns:** <code>Promise&lt;<a href="#loadedmodel">LoadedModel</a>&gt;</code>

**Since:** 0.0.1

--------------------


### unloadModel(...)

```typescript
unloadModel(options: ModelOptions) => Promise<void>
```

Release a loaded model. Calls already made on it finish first. Its id is refused from then
on.

A track already asked for with this model in `findAgain`, queued or running, goes on using
it until the track ends: the model stays in memory until the last such track ends.

Rejected with `invalid-options` without an id, and `unknown-model` for an id the plugin does
not hold.

| Param         | Type                                                  |
| ------------- | ----------------------------------------------------- |
| **`options`** | <code><a href="#modeloptions">ModelOptions</a></code> |

**Since:** 0.0.1

--------------------


### detect(...)

```typescript
detect(options: DetectOptions) => Promise<DetectResult>
```

Find the subjects in one frame of a video file: the last frame shown at or before `timeMs`.

One frame per call. Calls on one model run one at a time, in the order they were made; a
call does not wait for a track, but takes its turn with the detector runs of a track that
finds again with the same model. A request the plugin cannot run is rejected. The error's
`code` is a `DetectRefusalReason`.

| Param         | Type                                                    |
| ------------- | ------------------------------------------------------- |
| **`options`** | <code><a href="#detectoptions">DetectOptions</a></code> |

**Returns:** <code>Promise&lt;<a href="#detectresult">DetectResult</a>&gt;</code>

**Since:** 0.0.1

--------------------


### deviceInfo()

```typescript
deviceInfo() => Promise<DeviceInfo>
```

What the device is and which accelerators it has, for choosing between models.

**Returns:** <code>Promise&lt;<a href="#deviceinfo">DeviceInfo</a>&gt;</code>

**Since:** 0.0.1

--------------------


### benchmark(...)

```typescript
benchmark(options: ModelOptions) => Promise<BenchmarkResult>
```

Time a loaded model on the device: the model alone, on generated input, with no frame read
and no output decoded. Warm-up runs come first and are not counted.

Rejected with `invalid-options` without an id, `unknown-model` for an id the plugin does not
hold, `interrupted` on iOS when the app went to the background during the runs, and
`failed` when a run fails.

| Param         | Type                                                  |
| ------------- | ----------------------------------------------------- |
| **`options`** | <code><a href="#modeloptions">ModelOptions</a></code> |

**Returns:** <code>Promise&lt;<a href="#benchmarkresult">BenchmarkResult</a>&gt;</code>

**Since:** 0.0.1

--------------------


### Interfaces


#### AvailableResult

| Prop            | Type                 | Description                                                                                                  | Since |
| --------------- | -------------------- | ------------------------------------------------------------------------------------------------------------ | ----- |
| **`available`** | <code>boolean</code> | False on the web, where every other method but the listener methods is rejected with the code `UNAVAILABLE`. | 0.0.1 |


#### TrackResult

| Prop        | Type                | Description                                              | Since |
| ----------- | ------------------- | -------------------------------------------------------- | ----- |
| **`jobId`** | <code>string</code> | The job's id, for `getJob()`, `cancel()` and the events. | 0.0.1 |


#### TrackOptions

| Prop                    | Type                                                          | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                      | Default                       | Since |
| ----------------------- | ------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------- | ----- |
| **`video`**             | <code>string</code>                                           | The video file on the device: an absolute path, a `file://` URL or, on Android, a `content://` URI. Any other URL is refused as `network-url`. iOS reads the container type from the file's extension. On Android the plugin keeps the app's access to a `content://` URI until the job ends, where the URI offers that. Where it does not and the access ends with the app's process, a job that has not finished is dropped and reads as `unknown`.            |                               | 0.0.1 |
| **`startTimeMs`**       | <code>number</code>                                           | The time of the start frame, the frame the box or points were placed on, in milliseconds of the video's presentation time. The start frame is the last frame shown at or before this time.                                                                                                                                                                                                                                                                       |                               | 0.0.1 |
| **`range`**             | <code><a href="#timerange">TimeRange</a></code>               | The part of the video to track. It must hold `startTimeMs`. Without it, the whole video is tracked.                                                                                                                                                                                                                                                                                                                                                              |                               | 0.0.1 |
| **`box`**               | <code><a href="#box">Box</a></code>                           | The subject as a box on the start frame. Give one of `box`, `points` and `subject`.                                                                                                                                                                                                                                                                                                                                                                              |                               | 0.0.1 |
| **`points`**            | <code>Point[]</code>                                          | The subject as one to three points on the start frame, followed together in one job. Give one of `box`, `points` and `subject`.                                                                                                                                                                                                                                                                                                                                  |                               | 0.0.1 |
| **`subject`**           | <code><a href="#detection">Detection</a></code>               | The subject as a detection from `detect()`, with the `timeMs` that `detect()` returned as `startTimeMs`. The track starts from the detection's box on that frame and runs as a track from a drawn box, and `getJob()` reports the detection's label. Give one of `box`, `points` and `subject`. The model need not stay loaded.                                                                                                                                  |                               | 0.0.1 |
| **`stream`**            | <code>boolean</code>                                          | Send the rows in `trackRows` events while the job runs. The finished path holds the same rows either way.                                                                                                                                                                                                                                                                                                                                                        | <code>false</code>            | 0.0.1 |
| **`findAgain`**         | <code><a href="#findagainoptions">FindAgainOptions</a></code> | Find the subject again with a loaded model after it is lost: the path carries on from where the detector finds it, marked `recovered`. A box or a detection only; refused with points. Without it, each side ends where the subject is lost. On an equirectangular video a `recovered` row carries `yaw`, `pitch` and `fieldOfView` like any other.                                                                                                              |                               | 0.0.2 |
| **`notificationTitle`** | <code>string</code>                                           | Android only. The title of the notification shown while a track runs as a foreground service: one over more than a minute of video, or with find-again on an equirectangular video.                                                                                                                                                                                                                                                                              | <code>"Tracking video"</code> | 0.0.1 |
| **`projection`**        | <code><a href="#projection">Projection</a></code>             | `'equirectangular'` for a stitched 360° video in the equirectangular projection, whose frame is twice as wide as it is high. The subject is followed over the whole sphere: across the left and right edges and over the points straight overhead and underfoot. Each row also carries `yaw`, `pitch` and `fieldOfView`, and a box may run on past the right edge onto the left. Without it, the video is flat. Any other value is refused as `invalid-options`. |                               | 0.0.1 |


#### TimeRange

| Prop          | Type                | Description                                                                                                                                                                                 | Default        | Since |
| ------------- | ------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------- | ----- |
| **`startMs`** | <code>number</code> | Where the range begins, in milliseconds of the video's presentation time.                                                                                                                   | <code>0</code> | 0.0.1 |
| **`endMs`**   | <code>number</code> | Where the range ends, in milliseconds of the video's presentation time. It may pass the video's own end by up to 100 ms, which absorbs rounding. Without it, the range ends with the video. |                | 0.0.1 |


#### Box

A box as fractions of the frame as displayed (after the video's rotation), from the top left.

On an equirectangular video (`projection: 'equirectangular'`) a box across the left and right
edges has `0 &lt;= x &lt; 1` and `x + width &gt; 1`: it runs on past the right edge and onto the left by
`x + width - 1`. A box over the point straight overhead or underfoot is the frame's full width,
`x` 0 and `width` 1, and reaches the top or the bottom.

| Prop         | Type                | Description                                     | Since |
| ------------ | ------------------- | ----------------------------------------------- | ----- |
| **`x`**      | <code>number</code> | The left edge, 0 to 1.                          | 0.0.1 |
| **`y`**      | <code>number</code> | The top edge, 0 to 1.                           | 0.0.1 |
| **`width`**  | <code>number</code> | The width as a fraction of the frame's width.   | 0.0.1 |
| **`height`** | <code>number</code> | The height as a fraction of the frame's height. | 0.0.1 |


#### Point

A point as fractions of the frame as displayed (after the video's rotation), from the top left.

| Prop    | Type                | Description                         | Since |
| ------- | ------------------- | ----------------------------------- | ----- |
| **`x`** | <code>number</code> | 0 at the left edge, 1 at the right. | 0.0.1 |
| **`y`** | <code>number</code> | 0 at the top edge, 1 at the bottom. | 0.0.1 |


#### Detection

| Prop              | Type                                | Description                                                                                                                                                    | Since |
| ----------------- | ----------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`box`**         | <code><a href="#box">Box</a></code> | Where the subject is, as fractions of the frame as displayed (after the video's rotation).                                                                     | 0.0.1 |
| **`label`**       | <code>string</code>                 | The model's label for the subject, as the model names it.                                                                                                      | 0.0.1 |
| **`confidence`**  | <code>number</code>                 | The model's confidence in the detection, 0 to 1.                                                                                                               | 0.0.1 |
| **`yaw`**         | <code>number</code>                 | Equirectangular videos only: the direction of the box's centre across, degrees, as `TrackRow.yaw`.                                                             | 0.0.1 |
| **`pitch`**       | <code>number</code>                 | Equirectangular videos only: the direction of the box's centre up and down, degrees, as `TrackRow.pitch`.                                                      | 0.0.1 |
| **`fieldOfView`** | <code>number</code>                 | Equirectangular videos only: the angle across a circle round `yaw` and `pitch` that holds the box, degrees, as <a href="#trackrow">`TrackRow.fieldOfView`</a>. | 0.0.1 |


#### FindAgainOptions

| Prop            | Type                | Description                                                                                                                                                                                                                                                                               | Default          | Since |
| --------------- | ------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------- | ----- |
| **`modelId`**   | <code>string</code> | A model id from `loadModel()`, loaded when `track()` is called. The track keeps the model until it ends, even if the app calls `unloadModel()` first. On Android a job that runs after the app's process has ended loads the model again from the same path, with the same `description`. |                  | 0.0.2 |
| **`threshold`** | <code>number</code> | How much a detection must look like the subject to be taken for it, 0 to 1. The likeness is the plugin's own score of the detection's colours against the subject's while it was tracked; it is the `recovered` row's `confidence`.                                                       | <code>0.7</code> | 0.0.2 |
| **`maxGapMs`**  | <code>number</code> | How long to look after each loss, in milliseconds of video counted from the `lost` row. Past it the plugin stops looking on that side of the start frame. Without it, it looks to the end of the range.                                                                                   |                  | 0.0.2 |


#### TrackJob

| Prop            | Type                                                      | Description                                                                                                                                                                                                                                 | Since |
| --------------- | --------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`jobId`**     | <code>string</code>                                       |                                                                                                                                                                                                                                             | 0.0.1 |
| **`state`**     | <code><a href="#trackjobstate">TrackJobState</a></code>   |                                                                                                                                                                                                                                             | 0.0.1 |
| **`progress`**  | <code>number</code>                                       | How far along the job is, 0 to 1. 1 when `done`.                                                                                                                                                                                            | 0.0.1 |
| **`path`**      | <code><a href="#trackpath">TrackPath</a></code>           | The finished path. Only when `done`: a job is never `done` with part of a path.                                                                                                                                                             | 0.0.1 |
| **`failure`**   | <code><a href="#trackfailure">TrackFailure</a></code>     | Why the job failed. Only when `failed`.                                                                                                                                                                                                     | 0.0.1 |
| **`label`**     | <code>string</code>                                       | The label of the detection the track started from, for a track started with `subject`. For a box tracked with `findAgain`, the label the detector gave the subject on the start frame, once the job has run that far. Absent for `unknown`. | 0.0.1 |
| **`findAgain`** | <code><a href="#findagainstate">FindAgainState</a></code> | Whether the job finds its subject again, for a track asked for with `findAgain`. Absent otherwise, and for `unknown`.                                                                                                                       | 0.0.2 |


#### TrackPath

| Prop              | Type                    | Description                                                                                                                                            | Since |
| ----------------- | ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ | ----- |
| **`startTimeMs`** | <code>number</code>     | The presentation time of the start frame, in milliseconds.                                                                                             | 0.0.1 |
| **`rows`**        | <code>TrackRow[]</code> | One row per sampled frame, in time order. Frames are sampled at up to 30 a second of video, counted from the start frame, which is always one of them. | 0.0.1 |


#### TrackRow

| Prop              | Type                                              | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          | Since |
| ----------------- | ------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`timeMs`**      | <code>number</code>                               | The frame's presentation time, in milliseconds.                                                                                                                                                                                                                                                                                                                                                                                                                                                                      | 0.0.1 |
| **`state`**       | <code><a href="#trackstate">TrackState</a></code> | `tracked` while the box, or at least one point, is followed. `lost` on the row where the subject is lost, and `recovered` on the row where `findAgain` finds it again.                                                                                                                                                                                                                                                                                                                                               | 0.0.1 |
| **`confidence`**  | <code>number</code>                               | The tracker's own score for this row, 0 to 1: how closely what it follows still matches the frame before. For points, the lowest score among the points still followed. 0 on a `lost` row. On a `recovered` row, the detection's likeness to the subject. It compares rows of this plugin with each other and nothing else.                                                                                                                                                                                          | 0.0.1 |
| **`box`**         | <code><a href="#box">Box</a></code>               | The box on this frame, for a box track. Absent on a `lost` row.                                                                                                                                                                                                                                                                                                                                                                                                                                                      | 0.0.1 |
| **`points`**      | <code>TrackedPoint[]</code>                       | Each point on this frame, in the order given to `track()`, for a points track.                                                                                                                                                                                                                                                                                                                                                                                                                                       | 0.0.1 |
| **`yaw`**         | <code>number</code>                               | Equirectangular tracks only, absent on a `lost` row. The direction of the subject's centre across, in degrees from -180 to 180: 0 at the middle of the frame, positive to the right, ±180 at the left and right edges. 0 straight overhead and underfoot. For points, the centre of the points still followed.                                                                                                                                                                                                       | 0.0.1 |
| **`pitch`**       | <code>number</code>                               | Equirectangular tracks only, absent on a `lost` row. The direction of the subject's centre up and down, in degrees from -90 to 90: 0 on the horizon, the middle row of the frame, positive up, 90 straight overhead.                                                                                                                                                                                                                                                                                                 | 0.0.1 |
| **`fieldOfView`** | <code>number</code>                               | Equirectangular tracks only, absent on a `lost` row. The angle across the smallest circle round `yaw` and `pitch` that holds the tracked box or points, in degrees, with no margin: for a box, the circle through the box's farthest corner; for points, the circle through the farthest point still followed, 0 for one. A flat view pointed at `yaw` and `pitch` whose shorter side spans this angle shows the tracked box; the subject itself may reach up to about a degree past it, as far as the track is off. | 0.0.1 |


#### TrackedPoint

| Prop        | Type                                              | Description                                                                                                                | Since |
| ----------- | ------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`state`** | <code><a href="#trackstate">TrackState</a></code> | `lost` from the first sampled frame where this point is lost, on that side of the start frame. Each point ends on its own. | 0.0.1 |
| **`x`**     | <code>number</code>                               | Absent when `lost`.                                                                                                        | 0.0.1 |
| **`y`**     | <code>number</code>                               | Absent when `lost`.                                                                                                        | 0.0.1 |


#### TrackFailure

| Prop          | Type                                                              | Description                                                                                                      | Since |
| ------------- | ----------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------- | ----- |
| **`reason`**  | <code><a href="#trackfailurereason">TrackFailureReason</a></code> |                                                                                                                  | 0.0.1 |
| **`message`** | <code>string</code>                                               | One line that says what went wrong.                                                                              | 0.0.1 |
| **`point`**   | <code>number</code>                                               | For `nothing-to-follow` on a points track: the index of the first point with nothing under it. Absent for a box. | 0.0.1 |


#### FindAgainState

| Prop          | Type                                                              | Description                                                                                                                                                     | Since |
| ------------- | ----------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`on`**      | <code>boolean</code>                                              | True while the job finds the subject again, or will once it runs. False once it has turned find-again off: the track goes on, and a lost subject ends its side. | 0.0.2 |
| **`off`**     | <code><a href="#findagainoffreason">FindAgainOffReason</a></code> | Why find-again is off. Only when `on` is false.                                                                                                                 | 0.0.2 |
| **`message`** | <code>string</code>                                               | One line that says why. Only when `on` is false.                                                                                                                | 0.0.2 |


#### JobOptions

| Prop        | Type                | Description              | Since |
| ----------- | ------------------- | ------------------------ | ----- |
| **`jobId`** | <code>string</code> | A job id from `track()`. | 0.0.1 |


#### PluginListenerHandle

| Prop         | Type                                      |
| ------------ | ----------------------------------------- |
| **`remove`** | <code>() =&gt; Promise&lt;void&gt;</code> |


#### TrackProgressEvent

| Prop            | Type                                                      | Description                                                                                                                               | Since |
| --------------- | --------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`jobId`**     | <code>string</code>                                       |                                                                                                                                           | 0.0.1 |
| **`state`**     | <code><a href="#trackjobstate">TrackJobState</a></code>   |                                                                                                                                           | 0.0.1 |
| **`progress`**  | <code>number</code>                                       | 0 to 1.                                                                                                                                   | 0.0.1 |
| **`failure`**   | <code><a href="#trackfailure">TrackFailure</a></code>     | Only when `failed`.                                                                                                                       | 0.0.1 |
| **`findAgain`** | <code><a href="#findagainstate">FindAgainState</a></code> | For a track asked for with `findAgain`, on `running` events: whether it finds the subject again, and why not once it has turned that off. | 0.0.2 |


#### TrackRowsEvent

| Prop            | Type                                 | Description                                                                                                                                                                                                                                                              | Since |
| --------------- | ------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----- |
| **`jobId`**     | <code>string</code>                  |                                                                                                                                                                                                                                                                          | 0.0.1 |
| **`run`**       | <code>number</code>                  | Which run of the job the rows are from, counted from 1. A job the system stopped (Android) or that was running when the app went to the background (iOS) starts again from the start frame and sends its rows again with the next number: drop the rows of earlier runs. | 0.0.1 |
| **`direction`** | <code>'forward' \| 'backward'</code> | `forward`: from the start frame towards the end of the range, rows in time order, the start frame's row first. `backward`: from the start frame towards the beginning of the range, sent after the forward part, rows latest first.                                      | 0.0.1 |
| **`rows`**      | <code>TrackRow[]</code>              |                                                                                                                                                                                                                                                                          | 0.0.1 |
| **`reachedMs`** | <code>number</code>                  | The video time the track has reached on this side, in milliseconds: the time of the last row of the batch.                                                                                                                                                               | 0.0.1 |


#### LoadedModel

| Prop              | Type                                                            | Description                                                                                                                                                                                               | Since |
| ----------------- | --------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`modelId`**     | <code>string</code>                                             | The id for `detect()`, `benchmark()` and `unloadModel()`. Each load gives a new one.                                                                                                                      | 0.0.1 |
| **`description`** | <code><a href="#loadeddescription">LoadedDescription</a></code> | The description the plugin runs the model by: its metadata, with the fields of the `description` option in place of the metadata's.                                                                       | 0.0.1 |
| **`runsOn`**      | <code>Accelerator[]</code>                                      | What runs the model. On Android the GPU, or the CPU where the GPU refuses the model. On iOS the accelerators the system reports for the model (iOS 17.4 and later), otherwise the ones the plugin allows. | 0.0.1 |


#### LoadedDescription

| Prop             | Type                                              | Since |
| ---------------- | ------------------------------------------------- | ----- |
| **`outputType`** | <code><a href="#outputtype">OutputType</a></code> | 0.0.1 |
| **`labels`**     | <code>string[]</code>                             | 0.0.1 |
| **`inputSize`**  | <code><a href="#size">Size</a></code>             | 0.0.1 |


#### Size

| Prop         | Type                | Since |
| ------------ | ------------------- | ----- |
| **`width`**  | <code>number</code> | 0.0.1 |
| **`height`** | <code>number</code> | 0.0.1 |


#### LoadModelOptions

| Prop              | Type                                                          | Description                                                                                                                                                                                                                                                                                                                                                       | Since |
| ----------------- | ------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`path`**        | <code>string</code>                                           | The model: an absolute path or a `file://` URL on the device, or a path inside the app's bundle (the APK's assets on Android, the app bundle on iOS), such as `public/models/detector.tflite` for a model shipped with the web assets. Android takes a `.tflite` file; iOS takes a `.mlpackage` or `.mlmodelc` folder. Any other URL is refused as `network-url`. | 0.0.1 |
| **`description`** | <code><a href="#modeldescription">ModelDescription</a></code> | What the model's metadata says, for a model without it. A field given here replaces the metadata's.                                                                                                                                                                                                                                                               | 0.0.1 |


#### ModelDescription

How the plugin reads a model: the layout of its output, the label of each class and the size
of its input. The conversion script writes all three into the model's metadata.

| Prop             | Type                                  | Description                                                              | Since |
| ---------------- | ------------------------------------- | ------------------------------------------------------------------------ | ----- |
| **`outputType`** | <code>string</code>                   | The layout of the model's output. `yolox` is the one the plugin decodes. | 0.0.1 |
| **`labels`**     | <code>string[]</code>                 | The label of each class, in the order of the model's classes.            | 0.0.1 |
| **`inputSize`**  | <code><a href="#size">Size</a></code> | The size of the image the model takes, in pixels.                        | 0.0.1 |


#### ModelOptions

| Prop          | Type                | Description                    | Since |
| ------------- | ------------------- | ------------------------------ | ----- |
| **`modelId`** | <code>string</code> | A model id from `loadModel()`. | 0.0.1 |


#### DetectResult

| Prop             | Type                     | Description                                                                                                                                                          | Since |
| ---------------- | ------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`timeMs`**     | <code>number</code>      | The presentation time of the frame used, in milliseconds: the last frame at or before `timeMs`. Pass it to `track()` as `startTimeMs` with a detection as `subject`. | 0.0.1 |
| **`detections`** | <code>Detection[]</code> | The subjects in the frame, the most confident first. Empty when the frame has none.                                                                                  | 0.0.1 |


#### DetectOptions

| Prop                | Type                                              | Description                                                                                                                                                                                                                                                                                                                                                                                       | Default           | Since |
| ------------------- | ------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------- | ----- |
| **`modelId`**       | <code>string</code>                               | A model id from `loadModel()`.                                                                                                                                                                                                                                                                                                                                                                    |                   | 0.0.1 |
| **`video`**         | <code>string</code>                               | The video file on the device, as for `track()`: an absolute path, a `file://` URL or, on Android, a `content://` URI.                                                                                                                                                                                                                                                                             |                   | 0.0.1 |
| **`timeMs`**        | <code>number</code>                               | The time of the frame, in milliseconds of the video's presentation time. The frame used is the last one shown at or before it.                                                                                                                                                                                                                                                                    |                   | 0.0.1 |
| **`labels`**        | <code>string[]</code>                             | Keep only detections with these labels. Each must be one of the model's labels.                                                                                                                                                                                                                                                                                                                   |                   | 0.0.1 |
| **`minConfidence`** | <code>number</code>                               | Drop detections whose confidence is under this, 0 to 1.                                                                                                                                                                                                                                                                                                                                           | <code>0.25</code> | 0.0.1 |
| **`maxResults`**    | <code>number</code>                               | Return at most this many detections, the most confident.                                                                                                                                                                                                                                                                                                                                          | <code>100</code>  | 0.0.1 |
| **`projection`**    | <code><a href="#projection">Projection</a></code> | `'equirectangular'` for a stitched 360° video in the equirectangular projection. The model runs on fourteen flat views that together cover the sphere, and a subject seen in more than one is returned once. `labels`, `minConfidence` and `maxResults` apply to the whole result. Each detection also carries `yaw`, `pitch` and `fieldOfView`. Any other value is refused as `invalid-options`. |                   | 0.0.1 |


#### DeviceInfo

| Prop               | Type                            | Description                                                                                                                                             | Since |
| ------------------ | ------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`platform`**     | <code>'android' \| 'ios'</code> |                                                                                                                                                         | 0.0.1 |
| **`model`**        | <code>string</code>             | The device's model: the maker and model on Android (`Google Pixel 8a`), the model identifier on iOS (`iPhone16,1`).                                     | 0.0.1 |
| **`chip`**         | <code>string</code>             | The chip's maker and model, on Android 12 and later. Absent where the system does not name it, and always on iOS.                                       | 0.0.1 |
| **`memoryBytes`**  | <code>number</code>             | The device's memory, in bytes.                                                                                                                          | 0.0.1 |
| **`osVersion`**    | <code>string</code>             | The version of Android or iOS, such as `16` or `18.2`.                                                                                                  | 0.0.1 |
| **`accelerators`** | <code>AcceleratorInfo[]</code>  | Each accelerator of the platform and whether the device has it. On iOS the Neural Engine, the GPU and the CPU; on Android the GPU, the CPU and the NPU. | 0.0.1 |


#### AcceleratorInfo

| Prop              | Type                                                          | Since |
| ----------------- | ------------------------------------------------------------- | ----- |
| **`accelerator`** | <code><a href="#accelerator">Accelerator</a></code>           | 0.0.1 |
| **`state`**       | <code><a href="#acceleratorstate">AcceleratorState</a></code> | 0.0.1 |


#### BenchmarkResult

| Prop             | Type                       | Description                                               | Since |
| ---------------- | -------------------------- | --------------------------------------------------------- | ----- |
| **`medianMs`**   | <code>number</code>        | The median time of one run of the model, in milliseconds. | 0.0.1 |
| **`runs`**       | <code>number</code>        | How many runs were timed.                                 | 0.0.1 |
| **`warmUpRuns`** | <code>number</code>        | How many runs warmed the model up first, untimed.         | 0.0.1 |
| **`runsOn`**     | <code>Accelerator[]</code> | What ran the model, as `loadModel()` reports it.          | 0.0.1 |


### Type Aliases


#### Projection

The projection of a 360° video: `'equirectangular'`, a stitched frame twice as wide as it is
high, with yaw across it and pitch down it. Nothing checks that the file is stitched.

<code>'equirectangular'</code>


#### TrackJobState

- `queued`: waiting for a running track to end, or for the system to start it.
- `running`: tracking.
- `done`: finished, with the whole path.
- `failed`: ended with a `failure` and no path.
- `cancelled`: ended by `cancel()`, with no path.
- `unknown`: the plugin holds no job of this id. Sent in `trackProgress` only when a job is
  dropped: on Android, when the app's access to the video ended with the app's process.

<code>'queued' | 'running' | 'done' | 'failed' | 'cancelled' | 'unknown'</code>


#### TrackState

- `tracked`: the subject was followed to this frame.
- `lost`: the first sampled frame without the subject. It has no position. Without
  `findAgain`, no row follows it on that side of the start frame. With it, no row follows
  until a `recovered` row, and the frames between have no rows.
- `recovered`: with `findAgain`, the first sampled frame where the detector found the subject
  again after a `lost` row. Its box is the detection's, and the rows after it are `tracked`.
  Going back from the start frame, the `recovered` row is the earlier one in time: its rows,
  in time order, read `tracked`, `recovered`, a gap, `lost`.

<code>'tracked' | 'lost' | 'recovered'</code>


#### TrackFailureReason

- `nothing-to-follow`: the start frame has nothing to follow under the box or a point (flat
  colour or one straight edge). Decided from the start frame alone, also while the job is
  queued.
- `unreadable-video`: the device cannot read the file as video.
- `failed`: anything else. `message` says what.

<code>'nothing-to-follow' | 'unreadable-video' | 'failed'</code>


#### FindAgainOffReason

- `no-detection-under-box`: the detector found nothing on the start frame that overlaps the
  drawn box enough to take its label, or, for a detection, nothing of the detection's label
  under its box, as for a detection from a model without that label.
- `model-unavailable`: Android, a job run after the app's process ended: the model's file is
  gone or no longer loads.
- `detector-failed`: a run of the detector failed. The path so far stands.

<code>'no-detection-under-box' | 'model-unavailable' | 'detector-failed'</code>


#### OutputType

- `yolox`: YOLOX's output, one row per anchor of the strides 8, 16 and 32. The README describes
  it.

<code>'yolox'</code>


#### Accelerator

- `neural-engine`: Apple's Neural Engine (iOS).
- `gpu`: the GPU.
- `cpu`: the CPU.
- `npu`: a neural processor (Android). The plugin does not run models on one.

<code>'neural-engine' | 'gpu' | 'cpu' | 'npu'</code>


#### AcceleratorState

- `available`: the device has it, and the plugin can run a model on it.
- `not-available`: the device does not have it, or the plugin cannot run a model on it.
- `unknown`: the system does not say: the Neural Engine before iOS 17.
- `not-supported`: the plugin does not run models on it, whether the device has one or not:
  the NPU on Android.

<code>'available' | 'not-available' | 'unknown' | 'not-supported'</code>

</docgen-api>

## Licence

MIT. See [LICENSE](LICENSE).
