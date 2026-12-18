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

## Requests

`TrackRequest` checks a `track()` call's options on each platform, in the order
`src/definitions.ts` lists the refusal reasons. Both platforms run the cases in
`test-vectors/refusals.json`.

## The tests' footage

`KnownMotion` draws the generated test scene on each platform: a textured square moving at known
positions over a textured background that moves another way. The unit tests track its frames as
they are. The device tests and `npm run test:ios` encode them into video files first.
`ExampleClipTests` tracks the example app's generated clip, whose card moves round a known ellipse.
