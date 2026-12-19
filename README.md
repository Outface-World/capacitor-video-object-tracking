# capacitor-video-object-tracking

Follows a subject through a video file on the device, for Capacitor apps on Android and iOS.

The app gives a video file, a time in it, and a box drawn round the subject or one to three points tapped on it. The plugin follows the box or the points forwards and backwards from that frame and returns a path: one row per sampled frame with the position, a confidence and a state. Tracking runs as a background job with progress, and can send its rows as they are tracked so an overlay can be drawn while the job is still running.

Everything runs on the device. The plugin makes no network request and uploads nothing.

Object detection, interchangeable models and 360° footage are planned and are not in this version.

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

There is no web implementation: on the web `isAvailable()` resolves `{ available: false }` and `track()`, `getJob()` and `cancel()` reject with the code `UNAVAILABLE`.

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

## How a track runs

- **The video** is a file on the device: an absolute path, a `file://` URL or, on Android, a `content://` URI the app can read. A network URL is refused. iOS takes the container type from the file's extension, so the file needs one (`.mp4`, `.mov`).
- **Positions** are fractions of the frame as displayed, after the video's rotation: `0,0` is the top left and `1,1` the bottom right. Times are the video's presentation time in milliseconds.
- **Sampling.** Frames are tracked at up to 30 a second of video, counted from the start frame, which is always a row. A 60 fps file is tracked on every other frame.
- **Order.** The track runs forwards from the start frame to the end of the range, then backwards from the start frame to the range's beginning. A range that begins at the start time has no backward part.
- **Losing the subject.** A side of the path ends at the range's end, or with one row of state `lost` at the first sampled frame without the subject. With points, each point is lost on its own and the side ends when the last one is. A lost subject is not looked for again in this version.
- **Confidence** is the tracker's own score scaled to 0–1: how closely the picture under the box or points matches the frame before. It compares rows of this plugin with each other and nothing else. It is 1 on the start frame and 0 on a `lost` row.
- **Jobs** run one at a time, in the order they were asked for. A job is `queued`, `running`, `done`, `failed` or `cancelled`; `getJob()` answers `unknown` for an id the plugin does not hold. A job that has ended is kept, a `done` one with its path, until the app calls `cancel()` for it: on Android in the app's files, across restarts of the app; on iOS in memory, until the app's process ends. Call `cancel()` once a finished path has been read, or its file stays.
- **Nothing to follow.** A box or point on flat colour or on one straight edge fails the job with the reason `nothing-to-follow`, decided from the start frame alone, also while the job is queued behind another.
- **In the background.** On Android a job is WorkManager work: it carries on with the app in the background and outlives the app's process, and a job the system stops starts again from the start frame, up to three runs in all: stopped a third time, it fails. After the app's process ends, the system can hold the new process until the app is opened again; the job carries on then. A track over more than 60 s of footage runs as a foreground service with a notification, whose title is the `notificationTitle` option. On iOS jobs are held in memory: a job running when the app goes to the background is stopped and starts again from the start frame when the app returns, and jobs end with the process. A job is never `done` with part of a path.
- **A `content://` video.** Android ends the access a picker gave to a URI with the app's process, unless the app keeps it. Where the URI offers that (the system photo picker, the document picker), the plugin keeps it from `track()` until the job ends, with `takePersistableUriPermission`, and then gives it up. Access the app had kept before `track()` is left alone: an app that needs the access after the job keeps it first. Where a URI's access cannot be kept and ends with the app's process, a job that has not finished is dropped at its next run: it sends `trackProgress` with the state `unknown`, and `getJob()` answers `unknown`.
- **Streaming.** With `stream: true` the job sends `trackRows` events as it goes. A job that starts again sends its rows again with the next `run` number: drop the rows of earlier runs.
- **Refusals.** A request the plugin cannot run is rejected at once, and no job is made. The error's `code` is one of these, checked in this order on every platform:
  - `UNAVAILABLE`: the web.
  - `invalid-options`: `video` or `startTimeMs` is missing, or a value is not a finite number.
  - `network-url`: `video` is a URL other than `file://` or `content://`.
  - `no-subject`: neither `box` nor `points`, or `points` is empty.
  - `box-and-points`: both `box` and `points`.
  - `too-many-points`: more than three points.
  - `position-outside-frame`: the box or a point is not inside the frame (0 to 1), or the box has no width or height.
  - `empty-range`: the range ends at or before its beginning.
  - `start-outside-range`: `startTimeMs` is not inside the range.
  - `range-outside-video`: the range begins before 0 or ends after the video.

## Android permissions

The plugin's manifest declares these, and Android merges them into the app's:

| Permission | Why |
|---|---|
| `android.permission.FOREGROUND_SERVICE` | A track over more than 60 s of footage runs as a foreground service, so the system does not stop it after ten minutes |
| `android.permission.FOREGROUND_SERVICE_DATA_SYNC` | The foreground service's type on Android 14 |
| `android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING` | The foreground service's type from Android 15 |

It declares no network permission and no runtime permission. The foreground service's notification is shown only where the app holds the notification permission; the track runs either way. Reading a `content://` URI needs whatever access the app already has to it; "How a track runs" says how long the plugin keeps it.

WorkManager, which runs the jobs, declares permissions in its own manifest: `WAKE_LOCK`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED` and `FOREGROUND_SERVICE`. The plugin sets no network constraint on its work.

## Example app

`example-app/` is a small Capacitor app that picks a video or uses a generated clip, takes a box or up to three points on a frame, runs a streaming track and draws the result over the video. See [CONTRIBUTING.md](CONTRIBUTING.md) for how to run it.

## Measurements

How long one track took over 30 s of the example app's generated 1080p clip (1920 × 1080, 30 frames a second, 900 rows), started from the first frame. These are measurements, not targets. An emulator or a simulator runs on the host computer's processor and says little about a phone. A debug build on iOS is far slower than a release build: the same box took 47.7 s and the same three points 19.6 s.

| Device | Box | Three points |
|---|---|---|
| Android emulator: Android 16 (API 36), arm64, on an Apple M6 Mac; debug build | 86.0 s | 62.8 s |
| iOS simulator: iPhone 18 Pro, iOS 27.0, on the same Mac; release build | 2.1 s | 2.0 s |
| Android phone | not measured | not measured |
| iPhone | not measured | not measured |

## API

<docgen-index>

* [`isAvailable()`](#isavailable)
* [`track(...)`](#track)
* [`getJob(...)`](#getjob)
* [`cancel(...)`](#cancel)
* [`addListener('trackProgress', ...)`](#addlistenertrackprogress-)
* [`addListener('trackRows', ...)`](#addlistenertrackrows-)
* [`removeAllListeners()`](#removealllisteners)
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

**Since:** 0.1.0

--------------------


### track(...)

```typescript
track(options: TrackOptions) => Promise<TrackResult>
```

Start following a box, or one to three points, through a range of a video file.

Resolves at once with the id of a background job. The job tracks forwards from the start
frame to the end of the range, then from the start frame back to the beginning of the range.
Each side ends at the end of the range or where the subject is lost. Tracks run one at a
time: a job started while another runs is `queued`.

A request the plugin cannot run is rejected at once. The error's `code` is a
`TrackRefusalReason`.

| Param         | Type                                                  |
| ------------- | ----------------------------------------------------- |
| **`options`** | <code><a href="#trackoptions">TrackOptions</a></code> |

**Returns:** <code>Promise&lt;<a href="#trackresult">TrackResult</a>&gt;</code>

**Since:** 0.1.0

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

**Since:** 0.1.0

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

**Since:** 0.1.0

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

**Since:** 0.1.0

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

**Since:** 0.1.0

--------------------


### removeAllListeners()

```typescript
removeAllListeners() => Promise<void>
```

Remove every listener of this plugin.

**Since:** 0.1.0

--------------------


### Interfaces


#### AvailableResult

| Prop            | Type                 | Description                                                                                      | Since |
| --------------- | -------------------- | ------------------------------------------------------------------------------------------------ | ----- |
| **`available`** | <code>boolean</code> | False on the web, where `track()`, `getJob()` and `cancel()` reject with the code `UNAVAILABLE`. | 0.1.0 |


#### TrackResult

| Prop        | Type                | Description                                              | Since |
| ----------- | ------------------- | -------------------------------------------------------- | ----- |
| **`jobId`** | <code>string</code> | The job's id, for `getJob()`, `cancel()` and the events. | 0.1.0 |


#### TrackOptions

| Prop                    | Type                                            | Description                                                                                                                                                                                                                                                                                                                                                                                                                                           | Default                       | Since |
| ----------------------- | ----------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------- | ----- |
| **`video`**             | <code>string</code>                             | The video file on the device: an absolute path, a `file://` URL or, on Android, a `content://` URI. Any other URL is refused as `network-url`. iOS reads the container type from the file's extension. On Android the plugin keeps the app's access to a `content://` URI until the job ends, where the URI offers that. Where it does not and the access ends with the app's process, a job that has not finished is dropped and reads as `unknown`. |                               | 0.1.0 |
| **`startTimeMs`**       | <code>number</code>                             | The time of the start frame, the frame the box or points were placed on, in milliseconds of the video's presentation time. The start frame is the last frame shown at or before this time.                                                                                                                                                                                                                                                            |                               | 0.1.0 |
| **`range`**             | <code><a href="#timerange">TimeRange</a></code> | The part of the video to track. It must hold `startTimeMs`. Without it, the whole video is tracked.                                                                                                                                                                                                                                                                                                                                                   |                               | 0.1.0 |
| **`box`**               | <code><a href="#box">Box</a></code>             | The subject as a box on the start frame. Give either `box` or `points`.                                                                                                                                                                                                                                                                                                                                                                               |                               | 0.1.0 |
| **`points`**            | <code>Point[]</code>                            | The subject as one to three points on the start frame, followed together in one job. Give either `box` or `points`.                                                                                                                                                                                                                                                                                                                                   |                               | 0.1.0 |
| **`stream`**            | <code>boolean</code>                            | Send the rows in `trackRows` events while the job runs. The finished path holds the same rows either way.                                                                                                                                                                                                                                                                                                                                             | <code>false</code>            | 0.1.0 |
| **`notificationTitle`** | <code>string</code>                             | Android only. The title of the notification shown while a track over more than a minute of video runs as a foreground service.                                                                                                                                                                                                                                                                                                                        | <code>"Tracking video"</code> | 0.1.0 |


#### TimeRange

| Prop          | Type                | Description                                                                                                                                                                                 | Default        | Since |
| ------------- | ------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------- | ----- |
| **`startMs`** | <code>number</code> | Where the range begins, in milliseconds of the video's presentation time.                                                                                                                   | <code>0</code> | 0.1.0 |
| **`endMs`**   | <code>number</code> | Where the range ends, in milliseconds of the video's presentation time. It may pass the video's own end by up to 100 ms, which absorbs rounding. Without it, the range ends with the video. |                | 0.1.0 |


#### Box

A box as fractions of the frame as displayed (after the video's rotation), from the top left.

| Prop         | Type                | Description                                     | Since |
| ------------ | ------------------- | ----------------------------------------------- | ----- |
| **`x`**      | <code>number</code> | The left edge, 0 to 1.                          | 0.1.0 |
| **`y`**      | <code>number</code> | The top edge, 0 to 1.                           | 0.1.0 |
| **`width`**  | <code>number</code> | The width as a fraction of the frame's width.   | 0.1.0 |
| **`height`** | <code>number</code> | The height as a fraction of the frame's height. | 0.1.0 |


#### Point

A point as fractions of the frame as displayed (after the video's rotation), from the top left.

| Prop    | Type                | Description                         | Since |
| ------- | ------------------- | ----------------------------------- | ----- |
| **`x`** | <code>number</code> | 0 at the left edge, 1 at the right. | 0.1.0 |
| **`y`** | <code>number</code> | 0 at the top edge, 1 at the bottom. | 0.1.0 |


#### TrackJob

| Prop           | Type                                                    | Description                                                                     | Since |
| -------------- | ------------------------------------------------------- | ------------------------------------------------------------------------------- | ----- |
| **`jobId`**    | <code>string</code>                                     |                                                                                 | 0.1.0 |
| **`state`**    | <code><a href="#trackjobstate">TrackJobState</a></code> |                                                                                 | 0.1.0 |
| **`progress`** | <code>number</code>                                     | How far along the job is, 0 to 1. 1 when `done`.                                | 0.1.0 |
| **`path`**     | <code><a href="#trackpath">TrackPath</a></code>         | The finished path. Only when `done`: a job is never `done` with part of a path. | 0.1.0 |
| **`failure`**  | <code><a href="#trackfailure">TrackFailure</a></code>   | Why the job failed. Only when `failed`.                                         | 0.1.0 |


#### TrackPath

| Prop              | Type                    | Description                                                                                                                                            | Since |
| ----------------- | ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ | ----- |
| **`startTimeMs`** | <code>number</code>     | The presentation time of the start frame, in milliseconds.                                                                                             | 0.1.0 |
| **`rows`**        | <code>TrackRow[]</code> | One row per sampled frame, in time order. Frames are sampled at up to 30 a second of video, counted from the start frame, which is always one of them. | 0.1.0 |


#### TrackRow

| Prop             | Type                                              | Description                                                                                                                                                                                                                                                  | Since |
| ---------------- | ------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----- |
| **`timeMs`**     | <code>number</code>                               | The frame's presentation time, in milliseconds.                                                                                                                                                                                                              | 0.1.0 |
| **`state`**      | <code><a href="#trackstate">TrackState</a></code> | `tracked` while the box, or at least one point, is followed. `lost` on the row that ends a side.                                                                                                                                                             | 0.1.0 |
| **`confidence`** | <code>number</code>                               | The tracker's own score for this row, 0 to 1: how closely what it follows still matches the frame before. For points, the lowest score among the points still followed. 0 on a `lost` row. It compares rows of this plugin with each other and nothing else. | 0.1.0 |
| **`box`**        | <code><a href="#box">Box</a></code>               | The box on this frame, for a box track. Absent on a `lost` row.                                                                                                                                                                                              | 0.1.0 |
| **`points`**     | <code>TrackedPoint[]</code>                       | Each point on this frame, in the order given to `track()`, for a points track.                                                                                                                                                                               | 0.1.0 |


#### TrackedPoint

| Prop        | Type                                              | Description                                                                                                                | Since |
| ----------- | ------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------- | ----- |
| **`state`** | <code><a href="#trackstate">TrackState</a></code> | `lost` from the first sampled frame where this point is lost, on that side of the start frame. Each point ends on its own. | 0.1.0 |
| **`x`**     | <code>number</code>                               | Absent when `lost`.                                                                                                        | 0.1.0 |
| **`y`**     | <code>number</code>                               | Absent when `lost`.                                                                                                        | 0.1.0 |


#### TrackFailure

| Prop          | Type                                                              | Description                                                                                                      | Since |
| ------------- | ----------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------- | ----- |
| **`reason`**  | <code><a href="#trackfailurereason">TrackFailureReason</a></code> |                                                                                                                  | 0.1.0 |
| **`message`** | <code>string</code>                                               | One line that says what went wrong.                                                                              | 0.1.0 |
| **`point`**   | <code>number</code>                                               | For `nothing-to-follow` on a points track: the index of the first point with nothing under it. Absent for a box. | 0.1.0 |


#### JobOptions

| Prop        | Type                | Description              | Since |
| ----------- | ------------------- | ------------------------ | ----- |
| **`jobId`** | <code>string</code> | A job id from `track()`. | 0.1.0 |


#### PluginListenerHandle

| Prop         | Type                                      |
| ------------ | ----------------------------------------- |
| **`remove`** | <code>() =&gt; Promise&lt;void&gt;</code> |


#### TrackProgressEvent

| Prop           | Type                                                    | Description         | Since |
| -------------- | ------------------------------------------------------- | ------------------- | ----- |
| **`jobId`**    | <code>string</code>                                     |                     | 0.1.0 |
| **`state`**    | <code><a href="#trackjobstate">TrackJobState</a></code> |                     | 0.1.0 |
| **`progress`** | <code>number</code>                                     | 0 to 1.             | 0.1.0 |
| **`failure`**  | <code><a href="#trackfailure">TrackFailure</a></code>   | Only when `failed`. | 0.1.0 |


#### TrackRowsEvent

| Prop            | Type                                 | Description                                                                                                                                                                                                                                                              | Since |
| --------------- | ------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----- |
| **`jobId`**     | <code>string</code>                  |                                                                                                                                                                                                                                                                          | 0.1.0 |
| **`run`**       | <code>number</code>                  | Which run of the job the rows are from, counted from 1. A job the system stopped (Android) or that was running when the app went to the background (iOS) starts again from the start frame and sends its rows again with the next number: drop the rows of earlier runs. | 0.1.0 |
| **`direction`** | <code>'forward' \| 'backward'</code> | `forward`: from the start frame towards the end of the range, rows in time order, the start frame's row first. `backward`: from the start frame towards the beginning of the range, sent after the forward part, rows latest first.                                      | 0.1.0 |
| **`rows`**      | <code>TrackRow[]</code>              |                                                                                                                                                                                                                                                                          | 0.1.0 |
| **`reachedMs`** | <code>number</code>                  | The video time the track has reached on this side, in milliseconds: the time of the last row of the batch.                                                                                                                                                               | 0.1.0 |


### Type Aliases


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
- `lost`: the first sampled frame without the subject. It has no position, and no row follows
  it on that side of the start frame.
- `recovered`: reserved for a subject found again after it was lost. Not produced yet.

<code>'tracked' | 'lost' | 'recovered'</code>


#### TrackFailureReason

- `nothing-to-follow`: the start frame has nothing to follow under the box or a point (flat
  colour or one straight edge). Decided from the start frame alone, also while the job is
  queued.
- `unreadable-video`: the device cannot read the file as video.
- `failed`: anything else. `message` says what.

<code>'nothing-to-follow' | 'unreadable-video' | 'failed'</code>

</docgen-api>

## Licence

MIT. See [LICENSE](LICENSE).
