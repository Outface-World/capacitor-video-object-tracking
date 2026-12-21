# How the plugin works

What the native code does and why, for people changing it. The README says what an app sees; the
code's comments hold only what a line needs.

Android (`android/src/main/java/…/videoobjecttracking/`) and iOS
(`ios/Sources/VideoObjectTrackingCore/`) hold the same tracker under the same names, with the same
steps and thresholds. A change to one side is made on the other.

## Frames

The tracker sees each frame's brightness only, scaled so its short side is 360 pixels and turned
upright, so its coordinates are the picture as the player shows it. A 1080p frame is 640 × 360.

- **Android: `FrameSource`.** MediaCodec decodes into byte buffers, not a surface, so frames never
  pass through the GPU or the WebView. A range is decoded forwards from the sync frame before it.
  Frames are held back in a queue of `REORDER` and handed over in presentation order: not every
  decoder gives them in that order, and a tracker fed frames out of order jumps back and forth.
  `downscale` area-averages the brightness plane, reading each source row out of the decoder's
  buffer once. `Stall` gives up on a decoder that takes and gives no buffer for `STALL_MS`, counted
  in polls of `POLL_MS` at most: the system can freeze a background process for minutes, and that
  is not the decoder stalling.
- **iOS: `VideoFrames`** in `FrameReader.swift` reads the same frames with `AVAssetReader`.

Both are a `FrameReader`, which the tests replace with generated frames.

## Optical flow

`OpticalFlow` is pyramidal Lucas–Kanade: where a small patch of one frame went in the next. It is
the tracker's one primitive. It is written out in the plugin: Android has no platform tracker that
starts from a box or a point, and the libraries that have one add tens of megabytes to an app for a
few hundred lines of arithmetic. iOS runs the same arithmetic, so both platforms follow a subject
the same way. Coordinates are pixels of the pyramid's level 0, the frame as decoded for tracking.

## A point

`SubjectTracker` follows one to three points in one direction. A point follows the picture under
it: a 15 px patch tracked by `OpticalFlow` to the next frame, then tracked back again. It is lost,
for good, the first frame the round trip misses by more than `POINT_FB_MAX`, the patch stops
looking like the one it came from (`POINT_NCC_MIN`), or it leaves the frame. Both checks are
needed. Given a frame where the picture has changed entirely, the flow still settles on some
look-alike nearby, and on generated texture a looser pair of thresholds (1.5 px, 0.5 over 9 px)
let one point in seven through. A point knows nothing of what it is on: a point on a knee follows
the cloth over the knee.

## A box

`SubjectBox` follows a box drawn loosely round a subject. The box keeps the size it was drawn at
and moves by its points' moves.

**Its points.** A `GRID`-square grid of points is placed over the box on the start frame, and each
is followed there and back, frame after frame. A point is dropped the first frame its round trip
misses by more than `DROP_FB` or its patch stops looking like the one it came from (`DROP_NCC`).
Once fewer than `REFILL` of them are left, the dropped ones are placed again at their places in the
box, each keeping its place's running measure (below).

**The subject.** A box drawn loosely round a player is mostly background, and the median move of
all its points is the background's, so on its own the box would stay put while the player moves on.
The box therefore also follows a ring of points outside it, whose median move is the background's,
and each of its own points keeps a running measure (`MEMORY`) of how far it moves otherwise. Points
past `MOVING` are the subject, when there are at least `SUBJECT_MIN_POINTS` of them covering at
least `SUBJECT_MIN_SHARE` of the ellipse in the box.

Over the first `DECIDE_STEPS` frames in which a subject shows, the box settles whether it is mostly
background: whether the median move of all its points is nearer the background's than the
subject's.

- If it is, it moves from then on by its subject's points alone, each weighted by how near the
  middle of the box it was placed (a Gaussian, `MIDDLE_SIGMA` of the half-size). Of two things
  moving in the box it follows the one nearer the middle.
- If not, the box is mostly its subject: it moves by the median of all its points and stops
  following the ring.
- Until it has settled, each frame goes by the evidence so far. With nothing moving otherwise, it
  moves by all its points.

It must settle within `DECIDE_WITHIN` frames of the start frame, about 1 s. By then, if too little
has moved otherwise, the box is its subject for good, so someone passing through a box round a
player standing still is never taken for the player.

**Lost**, for good, when too few of its points come back (`BOX_MIN_POINTS`), when they disagree too
much (`BOX_FB_MAX`, `BOX_NCC_MIN`), when fewer than 4 are kept, or when its centre leaves the
frame. Points over plain background drop every frame, which loses nothing.

**Nothing to follow** is asked of the box or the points as drawn, on the start frame alone.

## A run

`TrackRun` is one track: from the start frame forwards to the end of the range, then from the start
frame backwards to its beginning, each side ending where the last point is lost. It hands its rows
to a listener in batches and returns the whole path.

- The start frame is read on its own first, and whether it has anything to follow is answered
  before any other footage is read. It is the last frame at or before the start time: looked for
  just before it, then up to `SEED_LOOKBACK_US` before it, then as far back as fits the memory
  budget at 30 frames a second (sparse or variable-frame-rate footage), and only then, for a start
  time before the first frame, the first one after.
- Backwards is read in pieces of at most `PIECE_US` of footage. A stretch before the start frame is
  decoded forwards into memory and tracked in reverse, then the stretch before it. A subject lost
  going back costs at most one piece past the loss, and a long clip is slower but never fails for
  its length. A piece also fits `bufferBytes`: footage too dense for it gets shorter pieces.
- Frames are taken at up to 30 a second, counted from the start frame in both directions.

## Jobs on Android

`TrackJobs` starts a track, reads its job and cancels it. Each track is a WorkManager job
(`TrackWorker`) appended to one chain, so tracks run one at a time and a job outlives the app's
process.

- **Who holds a job's state.** WorkManager says whether a job is queued or running. `JobFiles`
  says how a job ended: `<id>.json` is a finished path, and `<id>.end` says cancelled, failed or
  released. `getJob()` reads the files first. WorkManager cannot hold an end. A cancel or a
  failure at its level takes the jobs queued behind in the chain along, so the worker always
  succeeds there. It drops the result of a worker it has stopped and starts that worker again.
  It drops a finished job's record about a day after the job was asked for. A worker reads the
  files when its turn comes and does nothing for a job that has ended.
- **One order.** `TrackEvents.ORDER` is held to record a job's end and send its last event, and
  to send any other event of a job. So nothing of a job is sent after its last event, `queued`
  is sent before `running`, and a worker that finishes as `cancel()` arrives is either done and
  released or cancelled, never both. Nothing that waits on another app is done under it: every
  call of the plugin waits for it.
- **One run speaks for a job.** `TrackEvents` holds, for each job, the run that speaks for it:
  the latest one to start in this process, until the job ends, by `cancel()`, the start-frame
  check or a worker. The number only rises, and a run counts from the moment its worker
  reaches the job, before it asks or sends anything. A run that does not speak stops at its
  next frame, records nothing and sends nothing. So a worker's progress and rows stop with the
  job's end, and of two runs of one job only the later is heard.
- **A stopped run returns late.** A worker the system stopped goes on until its next check,
  and WorkManager can start the next run first. The stopped worker is behind it wherever it
  waits with `TrackEvents.ORDER` free: for its turn at the lock, for the provider asked about
  its access, for the video to open, for a frame, for the foreground service. So each block of
  `TrackWorker.doWork` that takes the lock first reads the run's standing (`Standing.of`): the
  job has ended, or a later run has started, and it does nothing; otherwise it goes on from
  where it is. The two other takes, a run's progress (`TrackEvents.running`) and its rows
  (`TrackEvents.rows`), send only while the run speaks (`TrackEvents.speaks`). An earlier run
  never changes what the latest run does. Which run returns first can still decide the end
  for run 3. Stopped with its path whole, it ends the job `done`; stopped while the provider
  is asked, where the provider then refuses, it ends the job `unknown`. Each holds where run 3
  returns before the fourth start; where the fourth start comes first, the job is `failed`.
- **Files.** `JobFiles` keeps one folder in the app's files that are not backed up
  (`getNoBackupFilesDir()`), which the system does not clear when storage is short. A path is
  written through `<id>.json.part`, removed again where the write fails. An ended job's file
  stays until `cancel()` releases the job.
  `TrackJobs.prune`, at each load of the plugin, removes part-written files, a released job's
  marker once WorkManager has dropped the job, and kept access no job needs.
- **The start-frame check.** `SeedChecks` runs beside WorkManager as soon as a track is asked for,
  so "nothing to follow" never waits for the job's turn. Nothing to follow is handed to `Outcomes`,
  which fails the job. Any other outcome is dropped and the job reports it when it runs. A check
  whose job is already running is skipped, since the job checks its own start frame first. A check
  that finishes after its job was cancelled leaves nothing behind.
- **A whole path or none.** The path is kept only once both directions are done, so a stopped or
  cancelled track never leaves part of a path to report as finished. A path that is whole when
  the system stops the worker is kept: the job is done, and the run WorkManager starts next
  finds it so. Where that run has started before the path is kept, the stopped run drops its
  path: the new run tracks again, or fails the job where the stopped run was the last allowed.
- **Stopped by the system.** WorkManager starts a stopped track again from the beginning, once
  10 s for each run so far have passed since the job's turn came. A run stopped later than that
  is started again at once. A track is started at most `MAX_ATTEMPTS` times in all: the stop of
  the last one records the job as failed. WorkManager still starts the worker once more, which
  finds the job failed and returns, and the jobs queued behind wait for that.
- **Between a stop and its record.** WorkManager marks a stopped run enqueued at once. The
  worker learns of the stop at its next frame and records it then: `queued`, or `failed` for
  the last run. A run stopped before it began, while the provider was asked, records the same
  and sends no `running`. Until then `getJob()` answers `queued`, or `running` once the next
  run has started. WorkManager starts the next run as soon as its wait is over, which for a
  run stopped late is at once, before the stopped one has returned. The new run then speaks
  for the job and the stopped one goes silent. A start past the last run allowed, in a
  process that has seen an earlier run of the job, records the job as failed itself: each
  run allowed was stopped and none has ended the job. After the process has ended nothing
  says which runs started, and that start tracks.
- **Long footage.** An ordinary worker gets about ten minutes. A track over more than
  `foregroundAfterSeconds` of footage promotes itself to WorkManager's foreground service first
  (media processing from Android 15, data sync before), with a notification while it runs.
- **Access to a `content://` video.** Android ends the access a picker gave with the app's
  process. `TrackJobs.add` keeps it with `takePersistableUriPermission` where the URI offers
  that, and notes it in `<id>.access`. The access is given up when the last job that notes the
  URI ends. Access the app had kept itself is never noted, so never given up. Each job carries
  `TrackEvents.PROCESS` of the process that took its request. A worker in a later process whose
  video's provider refuses to open it drops the job: it reads as `unknown`, as a job does on
  iOS after the process ends. The worker asks the provider with `TrackEvents.ORDER` free and
  reads its standing again under it, so a `cancel()` that arrives meanwhile stands, and so
  does a later run started meanwhile. In the process that took the request, a video that
  cannot be opened fails the job as unreadable.
- **Plugin instances.** An activity replaced in the same process loads a new plugin before the
  old one is destroyed. `TrackEvents.unlisten` clears the sink only when it is still the
  destroyed plugin's.

## Jobs on iOS

`TrackJobs` runs the tracks one at a time off the main thread, with the start-frame check each gets
as soon as it is asked for. Jobs are held in memory and end with the process. iOS takes the decoder
away from an app in the background, so a track running then is stopped and put back in the queue,
and starts again from the beginning when the app returns. A stopped or cancelled track never leaves
part of a path.

## Models

`Models` holds the loaded models for the life of the process, by id, on both platforms. A model is
loaded, checked, run and closed on a thread of its own on Android. On iOS loads run on one shared
concurrent queue, several at once, and a loaded model's calls run on a serial queue of its own. On
both platforms calls on one model run one at a time in the order made, and a slow model holds up
only its own calls.

- **Loading.** `LoadRequest` checks the options and `ModelDescription.resolve` merges the file's
  metadata with the `description` option, naming every field still missing. Android reads the
  metadata from the `.tflite` flatbuffer itself (`TfliteFile`): the model's `metadata` list, entry
  `detector`, whose buffer is inline or, for files over 2 GB, after the flatbuffer. iOS reads
  `MLModelDescription`'s user-defined metadata. `YoloxLayout.check` then compares the model's
  tensors with the description: one float32 image input of the input size, channels last or
  first, and one float32 output of `[1, N, 5 + C]`. A mismatch names what was expected and found.
  Nothing is kept until every check passes, and a model that fails is closed.
- **Android: where it runs.** `Accelerators` opens the model with LiteRT's GPU delegate where
  `CompatibilityList` offers the GPU, else on the CPU, and runs it once on generated input before
  `loadModel()` returns. A GPU that refuses the model at either step is closed and the model is
  opened on the CPU: some GPU drivers accept a graph and fail at the first run. LiteRT reads the
  `.tflite` in place, so its buffer (the file mapped, or a compressed asset read whole) is kept
  with the runner.
- **iOS: where it runs.** A `.mlpackage` is compiled with `MLModel.compileModel` into the caches
  directory, named by a hash of its path and its `Manifest.json`'s modification time, so a model
  changed in place is compiled again, and the copy compiled from the earlier version at that path
  is removed. A `.mlmodelc` loads as it is. The model is loaded with
  `computeUnits = .all`. From iOS 17.4 `MLComputePlan` says which devices the plan uses for the
  model's operations, and that is what `runsOn` reports.
- **The device.** `DeviceInfo` reads the model and memory from the system. Android names the chip
  from API 31 (`Build.SOC_MANUFACTURER`, `SOC_MODEL`); the GPU is `available` where LiteRT's
  `CompatibilityList` offers it, and the NPU is always `not-supported`. iOS lists
  `MLComputeDevice.allComputeDevices` from iOS 17; before then the Neural Engine is `unknown` and
  the GPU is `available` where Metal has a device.
- **`Benchmark`** fills the input once with a fixed spread of values from 0 to 255, runs it 3 times
  untimed and 10 times timed, and returns the median. It reads no frame and decodes no output.

`test-vectors/models.json` holds the load requests and tensor shapes both platforms check, with the
answer each gives.

## Detections

`detect()` reads one frame in colour, fits it into the model's input, runs the model and decodes
its output.

- **The frame.** The last frame shown at or before the time, or the first frame for a time before
  it, as the tracker takes the start frame. Android's `ColorFrames` decodes with MediaCodec from the
  sync frame before the time, reading the samples' times up to a second past it, since a frame
  shown earlier can be stored later. iOS's `ColorFrames` reads with `AVAssetReader` from a second
  before the time, the decoder scaling to the fitted size in BGRA.
- **`Letterbox`** turns the frame upright, scales it to fit the input with its aspect kept and
  places it at the input's top left, the rest grey (114), as blue, green and red from 0 to 255:
  YOLOX was trained on images prepared so. Android converts YUV with the colour standard (BT.601,
  BT.709 or BT.2020) and range the decoder's output names, else the file's; where neither says,
  BT.709 above 576 lines and BT.601 at or below, limited range. It averages up to 4 × 4 samples
  per input pixel; 10-bit frames are read by their high byte. On iOS `AVAssetReader` converts to
  BGRA by the file's own colour tags.
- **`YoloxDecoder`** takes each row's box from its anchor (`(t + grid) × stride` for the centre,
  `exp(t) × stride` for the size), its most likely label, and a confidence of objectness × that
  label's score. Rows under the confidence or of labels not asked for are dropped before the
  boxes are compared. Boxes of one label that overlap above 0.45 intersection over union, and of
  any labels above 0.7, are one object: the most confident is kept. The sort is stable, so equal
  confidences keep the output's order on both platforms. Boxes are mapped back through the fit to
  fractions of the frame as displayed and clipped to it. Each edge is rounded to a 100,000th, as
  track rows are, and the width and height are taken between the rounded edges, so a box that
  reaches the frame's edge ends at 1 and `track()` takes it.
- **`DetectRequest`** checks a `detect()` call's options in the order `src/definitions.ts` lists
  the reasons, before any frame is read.

`test-vectors/yolox.json` holds made-up outputs with the detections each must give, and
`test-vectors/detect-refusals.json` the refused calls. Both platforms run both.

## 360° video

With `projection: 'equirectangular'` a frame is the whole sphere round the camera: yaw runs across
it from -180° at the left edge to 180° at the right, and pitch down it from 90° at the top to -90°
at the bottom. `Sphere` holds the geometry on both platforms. A direction is a unit vector, x to
the right (yaw 90°), y up, z forward (yaw 0°). Frame positions are pixel centres.

- **Why views.** The flat tracker and a detector trained on flat photographs both expect a
  picture in which straight lines are straight and a subject keeps its shape as it moves. The
  equirectangular frame stretches a subject sideways towards the poles, cuts it in two at the left
  and right edges and spreads the point overhead across the whole top row. A flat view cut from
  the sphere, a perspective camera at its centre pointed at a direction (`Sphere.View`), has none
  of that. `View.render` draws a view's brightness from the frame bilinearly; `Letterbox.fillView`
  draws a model's input in colour, averaging up to 4 × 4 samples per input pixel.
- **Frames.** An equirectangular track reads frames at 720 pixels high (`SPHERE_SHORT_SIDE`,
  `sphereShortSide`), so a view's pixel is about as fine as the frame's. `detect()` reads the frame
  at up to 1024 pixels high on iOS and at its own size on Android.
- **Following (`SphereFollower`).** The tracker runs on a 480 × 480 view pointed at the subject,
  twice as wide as the subject as an angle, at most 120°, and never so narrow that its middle
  samples the frame finer than the frame's own rows (`viewDeg`): about 93° on a frame 720 high.
  A narrower view enlarges the frame, which smooths a point's patch until it has no texture to
  follow. Once the subject's centre is more than 60 px from the view's middle, the view turns to
  point at it, and the tracker's points and box are carried into the new view
  (`SubjectTracker.move`) and the view drawn again from the same frame. A point the new view
  cannot place, more than 90° from its middle, is lost; one the start view cannot place has
  nothing to follow. Within 75° of the horizon the view turns upright, its top towards the point
  overhead, so a subject standing upright stays upright in it. Nearer the poles it turns the
  shortest way, since "upright" turns half a circle as the subject passes over the pole. A subject
  is followed across the edges and over the poles with no special case: the view never sees either.
- **The box turns with the view.** The tracker's box stays square to the view, so where the view
  is not upright at the box, the box is the box round the one drawn, turned by how far the view is
  turned from upright there (`uprightRoll`, `SubjectBox.turn`). It is worked out on every turn of
  the view, and on every frame while the view turns the shortest way, always from the drawn size,
  so it never grows step by step. A tall box round a standing subject stays tall after the view
  turns upright again on its way down from near a pole.
- **The start box.** A box drawn on the frame is carried into the view as the box round its middle
  (the box's own middle, yaw and pitch halfway across) with the same spread as its area seen in
  the view (`Sphere.region`, `Sphere.viewBox`). The box round its outline would be mostly
  background near a pole, where a box of the frame covers far more than its subject. A box as wide
  as the frame has no middle yaw: its middle is the mean of its area, the pole for a box that
  reaches the top or the bottom. In the view, the tracker follows the subject's own points and not
  the picture across the whole box (`SubjectTracker.forBoxAroundSubject` on Android, `SubjectTracker(…, aroundSubject: true)` on iOS), since the box may hold
  some background.
- **Rows.** A row's box is the box of the frame round the tracked box's outline (`Sphere.frameBox`):
  across the edges it starts before 1 and runs past it, and over a pole it is the frame's width
  and reaches the top or the bottom. Its `yaw` and `pitch` are the direction of the box's centre,
  or the mean of the points still followed. Its `fieldOfView` is the smallest circle round that
  direction that holds the whole box, through its farthest corner, or every point still followed,
  with no margin. The tracker carries the start box at its size, so the subject's own corners can
  lie a little outside it: up to 0.42° on the unit tests' generated paths, which allow 1°.
- **Detecting (`SphereDetect`).** The model runs on fourteen square views 110° across: six round
  the horizon every 60°, and four at 60° above and four at 60° below, every 90°. Each is upright,
  so a subject standing upright at 60° above or below is upright and whole in one, and the point
  overhead and underfoot is 30° from the middle of four. A detection's direction is the middle of
  its box seen straight on (`Sphere.middle`): far from a view's axis the view stretches the far
  side of a subject, and the middle of its box lies off the subject's.
- **Merging.** Views overlap, so a subject is seen more than once, whole or cut by a view's edge
  (a box within 2 px of it), and the model can name it a chair from one angle and a bench from
  another. The decoder has already settled each pair of boxes in one view, in that view's pixels:
  one subject past an intersection over union of 0.7, or 0.45 for one label. Every pair from one
  view that reaches the merge is two subjects, and nothing joins them. Boxes from two views are
  compared in a view pointed between them, where they are alike when more of the smaller lies
  inside the larger than 0.7, or 0.4 where a view's edge cuts one (a piece's box near a view's edge
  holds background, so it may be the larger), and the smaller is more than a tenth of the larger.
  Detections are taken whole ones first, then nearest their view's middle, in two stages. First
  each joins the group it overlaps best of its own label from another view: past 0.45, or the same
  share inside with no size floor, since a view far from its axis turns and stretches a subject.
  Then two groups join, the best pair first, where no view holds a member of each and a pair from
  two views overlaps past 0.45 or is alike, whatever the labels. A bag on a person, a rider on a
  horse or a child before an adult is seen by one view as two, so stays two. The tenth is a floor
  across labels only: a box of another label under a tenth of a box's size is never the same
  subject, while two boxes of one label join on the share inside whatever their sizes. Each group
  stands as its first, whole and nearest its view's middle, with the label and confidence of its
  most confident. Then the most confident first, and `maxResults` of them. A `labels` filter drops
  other labels before the merge. Where no view returns two subjects as two, because each is seen by
  a different view or every view that sees both returns one, the merge cannot tell them from one
  subject seen twice, and joins them: two overlapping by half, and one inside another where both
  have one label or the inner is more than a tenth of the outer's size.
- **The merge's cost.** The merge checks every pair from two views against two cheap bounds, and
  compares in full and queues only the pairs that pass them, so it never rescans every two groups
  after a join. A box's reach is the largest angle from its centre to its outline. In the view
  pointed between two boxes θ apart, a box whose centre is θ/2 from the middle and whose reach is
  r lies from tan(θ/2 − r) to tan(θ/2 + r) along the line through its centre, and within
  sin r / cos(θ/2 + r) of that line, while θ/2 + r is under 80°. Two such regions whose middles lie
  √2 times the sum of their half-diagonals apart hold boxes that do not overlap. Otherwise the box
  round each outline is the box round its four corners, since the rest of the outline lies on the
  straight edges between them, which a view shows straight: a corner behind the view leaves the
  pair apart, as the full comparison does, and the corners' boxes bound the overlap, the
  intersection over union and the share inside from above, so a pair that cannot pass them is left
  out. The best pair between each two groups is kept in a queue as groups join, the best first and
  the earliest groups on a tie, so the merge returns what a scan of every two groups after each
  join returns. `SphereMergeTest` (JUnit) and `SphereMergeTests` (XCTest) compare the two on random
  subjects and boxes.
- **Refusals.** A video whose frame as displayed is not twice as wide as high, within 1 %, is
  refused as `not-equirectangular` before a frame is decoded. Nothing checks that it is stitched.

`test-vectors/sphere.json` holds directions, frame positions, boxes as regions and views, which both
platforms check. `SphereTrackTest`, `SphereTest` and `SphereDetectTest` (JUnit, generated frames and
a stand-in model), and `SphereTests` and `SphereDetectTests` (XCTest, the clips, a generated path
near the point overhead in `SphereScene.swift`, and the same stand-in model) hold the rest. Each merge
test is named by the case it holds, and a sweep runs one subject seen twice, a piece and its whole
named differently, a bag inside a person and a rider on a horse with the card's centre at every 5°
of yaw from 0° to 180° and of pitch from -85° to 85°.

## Requests

`TrackRequest` checks a `track()` call's options on each platform, in the order
`src/definitions.ts` lists the refusal reasons. Both platforms run the cases in
`test-vectors/refusals.json`.

## The tests' footage

`KnownMotion` draws the generated test scene on each platform: a textured square moving at known
positions over a textured background that moves another way. The unit tests track its frames as
they are. The device tests and `npm run test:ios` encode them into video files first.
`ExampleClipTests` tracks the example app's generated clip, whose card moves round a known ellipse.

The model tests use `test-fixtures/object/`: a chair cut out of a public-domain photograph, moving at
known positions over a generated background, in landscape and stored turned a quarter with a
rotation flag (`positions.json` has the true box of each frame). With the test model from
`npm run models:fetch`, the chair is found once in both clips, its centre within 5 % of the frame's
width (`ModelsOnDeviceTest`, `ModelRunTests`). On the Android emulator, the iOS simulator and a Mac
it is within 0.7 %. With no checkpoint, `npm run models:check` makes a
stand-in with YOLOX's tensors and no training, which finds bright patches: the tests check that
its detections lie on the cut-out and are the same in both clips, which tests the loading, the
fit, the turn and the decoding without a trained model.

The 360° tests use `test-fixtures/sphere/`: the same chair on a card 30° high, drawn as a camera at
the sphere's centre sees it, moving across the left and right edges, along 60° above and below the
horizon, and over the points overhead and underfoot, each clip with the card's true direction, size
and box in every frame. A box drawn on frame 0, 45 or 90 is followed through the whole clip with
every row within 3° of the card (`SphereOnDeviceTest`, `SphereTests`), and the test model finds the
chair once on each path, also within 3°. On the Android emulator and on a Mac the rows are within
2.1° and the detections within 2.3°.
