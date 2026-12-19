import type { PluginListenerHandle } from '@capacitor/core';

export interface VideoObjectTrackingPlugin {
  /**
   * Whether tracking works here: true on Android and iOS, false on the web.
   *
   * @since 0.1.0
   */
  isAvailable(): Promise<AvailableResult>;

  /**
   * Start following a box, or one to three points, through a range of a video file.
   *
   * Resolves at once with the id of a background job. The job tracks forwards from the start
   * frame to the end of the range, then from the start frame back to the beginning of the range.
   * Each side ends at the end of the range or where the subject is lost, unless `findAgain` finds
   * it again. Tracks run one at a time: a job started while another runs is `queued`.
   *
   * A request the plugin cannot run is rejected at once. The error's `code` is a
   * `TrackRefusalReason`.
   *
   * @since 0.1.0
   */
  track(options: TrackOptions): Promise<TrackResult>;

  /**
   * Read a job: its state, how far along it is and, once `done`, the path.
   *
   * An id the plugin does not hold resolves with the state `unknown`.
   *
   * @since 0.1.0
   */
  getJob(options: JobOptions): Promise<TrackJob>;

  /**
   * Cancel a queued or running job: it ends as `cancelled`, with no path, and its temporary
   * files are removed.
   *
   * On a job that has already ended (`done`, `failed` or `cancelled`), release it: its path is
   * dropped and `getJob()` answers `unknown` from then on. An ended job is kept until it is
   * released: on Android across restarts of the app, on iOS until the app's process ends. Call
   * this once a finished path has been read. An id the plugin does not hold resolves without
   * doing anything.
   *
   * @since 0.1.0
   */
  cancel(options: JobOptions): Promise<void>;

  /**
   * A job changed state or moved on. Sent for every job, at most five times a second while it
   * runs.
   *
   * @since 0.1.0
   */
  addListener(
    eventName: 'trackProgress',
    listenerFunc: (event: TrackProgressEvent) => void,
  ): Promise<PluginListenerHandle>;

  /**
   * A batch of rows from a job started with `stream: true`.
   *
   * @since 0.1.0
   */
  addListener(eventName: 'trackRows', listenerFunc: (event: TrackRowsEvent) => void): Promise<PluginListenerHandle>;

  /**
   * Remove every listener of this plugin.
   *
   * @since 0.1.0
   */
  removeAllListeners(): Promise<void>;

  /**
   * Load a detection model the app supplies: a `.tflite` file on Android, a `.mlpackage` or
   * `.mlmodelc` folder on iOS.
   *
   * Resolves once the model is ready to run, with a new id for `detect()`, `benchmark()` and
   * `unloadModel()`. Several models can be loaded at once. A loaded model stays loaded until
   * `unloadModel()` or the end of the app's process. A `.mlpackage` is compiled the first time it
   * is loaded, which takes longer than later loads.
   *
   * A model the plugin cannot load is rejected, and nothing stays loaded. The error's `code` is a
   * `LoadRefusalReason`.
   *
   * @since 0.2.0
   */
  loadModel(options: LoadModelOptions): Promise<LoadedModel>;

  /**
   * Release a loaded model. Calls already made on it finish first. Its id is refused from then
   * on.
   *
   * A track already asked for with this model in `findAgain`, queued or running, goes on using
   * it until the track ends: the model stays in memory until the last such track ends.
   *
   * Rejected with `invalid-options` without an id, and `unknown-model` for an id the plugin does
   * not hold.
   *
   * @since 0.2.0
   */
  unloadModel(options: ModelOptions): Promise<void>;

  /**
   * Find the subjects in one frame of a video file: the last frame shown at or before `timeMs`.
   *
   * One frame per call. Calls on one model run one at a time, in the order they were made; a
   * call does not wait for a track, but takes its turn with the detector runs of a track that
   * finds again with the same model. A request the plugin cannot run is rejected. The error's
   * `code` is a `DetectRefusalReason`.
   *
   * @since 0.2.0
   */
  detect(options: DetectOptions): Promise<DetectResult>;

  /**
   * What the device is and which accelerators it has, for choosing between models.
   *
   * @since 0.2.0
   */
  deviceInfo(): Promise<DeviceInfo>;

  /**
   * Time a loaded model on the device: the model alone, on generated input, with no frame read
   * and no output decoded. Warm-up runs come first and are not counted.
   *
   * Rejected with `invalid-options` without an id, `unknown-model` for an id the plugin does not
   * hold, `interrupted` on iOS when the app went to the background during the runs, and
   * `failed` when a run fails.
   *
   * @since 0.2.0
   */
  benchmark(options: ModelOptions): Promise<BenchmarkResult>;
}

export interface AvailableResult {
  /**
   * False on the web, where every other method is rejected with the code `UNAVAILABLE`.
   *
   * @since 0.1.0
   */
  available: boolean;
}

export interface TrackOptions {
  /**
   * The video file on the device: an absolute path, a `file://` URL or, on Android, a
   * `content://` URI. Any other URL is refused as `network-url`. iOS reads the container type
   * from the file's extension.
   *
   * On Android the plugin keeps the app's access to a `content://` URI until the job ends, where
   * the URI offers that. Where it does not and the access ends with the app's process, a job
   * that has not finished is dropped and reads as `unknown`.
   *
   * @since 0.1.0
   */
  video: string;

  /**
   * The time of the start frame, the frame the box or points were placed on, in milliseconds of
   * the video's presentation time. The start frame is the last frame shown at or before this
   * time.
   *
   * @since 0.1.0
   */
  startTimeMs: number;

  /**
   * The part of the video to track. It must hold `startTimeMs`. Without it, the whole video is
   * tracked.
   *
   * @since 0.1.0
   */
  range?: TimeRange;

  /**
   * The subject as a box on the start frame. Give one of `box`, `points` and `subject`.
   *
   * @since 0.1.0
   */
  box?: Box;

  /**
   * The subject as one to three points on the start frame, followed together in one job. Give
   * one of `box`, `points` and `subject`.
   *
   * @since 0.1.0
   */
  points?: Point[];

  /**
   * The subject as a detection from `detect()`, with the `timeMs` that `detect()` returned as
   * `startTimeMs`. The track starts from the detection's box on that frame and runs as a track
   * from a drawn box, and `getJob()` reports the detection's label. Give one of `box`, `points`
   * and `subject`. The model need not stay loaded.
   *
   * @since 0.2.0
   */
  subject?: Detection;

  /**
   * Send the rows in `trackRows` events while the job runs. The finished path holds the same
   * rows either way.
   *
   * @default false
   * @since 0.1.0
   */
  stream?: boolean;

  /**
   * Find the subject again with a loaded model after it is lost: the path carries on from where
   * the detector finds it, marked `recovered`. A box or a detection only; refused with points.
   * Without it, each side ends where the subject is lost.
   *
   * @since 0.3.0
   */
  findAgain?: FindAgainOptions;

  /**
   * Android only. The title of the notification shown while a track over more than a minute of
   * video runs as a foreground service.
   *
   * @default "Tracking video"
   * @since 0.1.0
   */
  notificationTitle?: string;
}

export interface FindAgainOptions {
  /**
   * A model id from `loadModel()`, loaded when `track()` is called. The track keeps the model
   * until it ends, even if the app calls `unloadModel()` first. On Android a job that runs after
   * the app's process has ended loads the model again from the same path, with the same
   * `description`.
   *
   * @since 0.3.0
   */
  modelId: string;

  /**
   * How much a detection must look like the subject to be taken for it, 0 to 1. The likeness is
   * the plugin's own score of the detection's colours against the subject's while it was
   * tracked; it is the `recovered` row's `confidence`.
   *
   * @default 0.7
   * @since 0.3.0
   */
  threshold?: number;

  /**
   * How long to look after each loss, in milliseconds of video counted from the `lost` row. Past
   * it the plugin stops looking on that side of the start frame. Without it, it looks to the end
   * of the range.
   *
   * @since 0.3.0
   */
  maxGapMs?: number;
}

export interface TimeRange {
  /**
   * Where the range begins, in milliseconds of the video's presentation time.
   *
   * @default 0
   * @since 0.1.0
   */
  startMs?: number;

  /**
   * Where the range ends, in milliseconds of the video's presentation time. It may pass the
   * video's own end by up to 100 ms, which absorbs rounding. Without it, the range ends with
   * the video.
   *
   * @since 0.1.0
   */
  endMs?: number;
}

/**
 * A box as fractions of the frame as displayed (after the video's rotation), from the top left.
 */
export interface Box {
  /**
   * The left edge, 0 to 1.
   *
   * @since 0.1.0
   */
  x: number;

  /**
   * The top edge, 0 to 1.
   *
   * @since 0.1.0
   */
  y: number;

  /**
   * The width as a fraction of the frame's width.
   *
   * @since 0.1.0
   */
  width: number;

  /**
   * The height as a fraction of the frame's height.
   *
   * @since 0.1.0
   */
  height: number;
}

/**
 * A point as fractions of the frame as displayed (after the video's rotation), from the top left.
 */
export interface Point {
  /**
   * 0 at the left edge, 1 at the right.
   *
   * @since 0.1.0
   */
  x: number;

  /**
   * 0 at the top edge, 1 at the bottom.
   *
   * @since 0.1.0
   */
  y: number;
}

export interface TrackResult {
  /**
   * The job's id, for `getJob()`, `cancel()` and the events.
   *
   * @since 0.1.0
   */
  jobId: string;
}

export interface JobOptions {
  /**
   * A job id from `track()`.
   *
   * @since 0.1.0
   */
  jobId: string;
}

/**
 * - `queued`: waiting for a running track to end, or for the system to start it.
 * - `running`: tracking.
 * - `done`: finished, with the whole path.
 * - `failed`: ended with a `failure` and no path.
 * - `cancelled`: ended by `cancel()`, with no path.
 * - `unknown`: the plugin holds no job of this id. Sent in `trackProgress` only when a job is
 *   dropped: on Android, when the app's access to the video ended with the app's process.
 */
export type TrackJobState = 'queued' | 'running' | 'done' | 'failed' | 'cancelled' | 'unknown';

export interface TrackJob {
  /**
   * @since 0.1.0
   */
  jobId: string;

  /**
   * @since 0.1.0
   */
  state: TrackJobState;

  /**
   * How far along the job is, 0 to 1. 1 when `done`.
   *
   * @since 0.1.0
   */
  progress: number;

  /**
   * The finished path. Only when `done`: a job is never `done` with part of a path.
   *
   * @since 0.1.0
   */
  path?: TrackPath;

  /**
   * Why the job failed. Only when `failed`.
   *
   * @since 0.1.0
   */
  failure?: TrackFailure;

  /**
   * The label of the detection the track started from, for a track started with `subject`. For
   * a box tracked with `findAgain`, the label the detector gave the subject on the start frame,
   * once the job has run that far. Absent for `unknown`.
   *
   * @since 0.2.0
   */
  label?: string;

  /**
   * Whether the job finds its subject again, for a track asked for with `findAgain`. Absent
   * otherwise, and for `unknown`.
   *
   * @since 0.3.0
   */
  findAgain?: FindAgainState;
}

export interface FindAgainState {
  /**
   * True while the job finds the subject again, or will once it runs. False once it has turned
   * find-again off: the track goes on, and a lost subject ends its side.
   *
   * @since 0.3.0
   */
  on: boolean;

  /**
   * Why find-again is off. Only when `on` is false.
   *
   * @since 0.3.0
   */
  off?: FindAgainOffReason;

  /**
   * One line that says why. Only when `on` is false.
   *
   * @since 0.3.0
   */
  message?: string;
}

/**
 * - `no-detection-under-box`: the detector found nothing on the start frame that overlaps the
 *   drawn box enough to take its label, or, for a detection, nothing of the detection's label
 *   under its box, as for a detection from a model without that label.
 * - `model-unavailable`: Android, a job run after the app's process ended: the model's file is
 *   gone or no longer loads.
 * - `detector-failed`: a run of the detector failed. The path so far stands.
 */
export type FindAgainOffReason = 'no-detection-under-box' | 'model-unavailable' | 'detector-failed';

export interface TrackPath {
  /**
   * The presentation time of the start frame, in milliseconds.
   *
   * @since 0.1.0
   */
  startTimeMs: number;

  /**
   * One row per sampled frame, in time order. Frames are sampled at up to 30 a second of video,
   * counted from the start frame, which is always one of them.
   *
   * @since 0.1.0
   */
  rows: TrackRow[];
}

/**
 * - `tracked`: the subject was followed to this frame.
 * - `lost`: the first sampled frame without the subject. It has no position. Without
 *   `findAgain`, no row follows it on that side of the start frame. With it, no row follows
 *   until a `recovered` row, and the frames between have no rows.
 * - `recovered`: with `findAgain`, the first sampled frame where the detector found the subject
 *   again after a `lost` row. Its box is the detection's, and the rows after it are `tracked`.
 *   Going back from the start frame, the `recovered` row is the earlier one in time: its rows,
 *   in time order, read `tracked`, `recovered`, a gap, `lost`.
 */
export type TrackState = 'tracked' | 'lost' | 'recovered';

export interface TrackRow {
  /**
   * The frame's presentation time, in milliseconds.
   *
   * @since 0.1.0
   */
  timeMs: number;

  /**
   * `tracked` while the box, or at least one point, is followed. `lost` on the row where the
   * subject is lost, and `recovered` on the row where `findAgain` finds it again.
   *
   * @since 0.1.0
   */
  state: TrackState;

  /**
   * The tracker's own score for this row, 0 to 1: how closely what it follows still matches the
   * frame before. For points, the lowest score among the points still followed. 0 on a `lost`
   * row. On a `recovered` row, the detection's likeness to the subject. It compares rows of this
   * plugin with each other and nothing else.
   *
   * @since 0.1.0
   */
  confidence: number;

  /**
   * The box on this frame, for a box track. Absent on a `lost` row.
   *
   * @since 0.1.0
   */
  box?: Box;

  /**
   * Each point on this frame, in the order given to `track()`, for a points track.
   *
   * @since 0.1.0
   */
  points?: TrackedPoint[];
}

export interface TrackedPoint {
  /**
   * `lost` from the first sampled frame where this point is lost, on that side of the start
   * frame. Each point ends on its own.
   *
   * @since 0.1.0
   */
  state: TrackState;

  /**
   * Absent when `lost`.
   *
   * @since 0.1.0
   */
  x?: number;

  /**
   * Absent when `lost`.
   *
   * @since 0.1.0
   */
  y?: number;
}

/**
 * - `nothing-to-follow`: the start frame has nothing to follow under the box or a point (flat
 *   colour or one straight edge). Decided from the start frame alone, also while the job is
 *   queued.
 * - `unreadable-video`: the device cannot read the file as video.
 * - `failed`: anything else. `message` says what.
 */
export type TrackFailureReason = 'nothing-to-follow' | 'unreadable-video' | 'failed';

export interface TrackFailure {
  /**
   * @since 0.1.0
   */
  reason: TrackFailureReason;

  /**
   * One line that says what went wrong.
   *
   * @since 0.1.0
   */
  message: string;

  /**
   * For `nothing-to-follow` on a points track: the index of the first point with nothing under
   * it. Absent for a box.
   *
   * @since 0.1.0
   */
  point?: number;
}

/**
 * The `code` of the error `track()` rejects with, checked in this order on every platform:
 *
 * - `UNAVAILABLE`: the web. Every method but `isAvailable()` rejects with it there.
 * - `invalid-options`: `video` or `startTimeMs` is missing, a value is not a finite number,
 *   `subject` has no box or no label, or `findAgain` is not an object or has no `modelId`.
 * - `network-url`: `video` is a URL other than `file://` or `content://`.
 * - `no-subject`: none of `box`, `points` and `subject`, or `points` is empty.
 * - `box-and-points`: more than one of `box`, `points` and `subject`.
 * - `too-many-points`: more than three points.
 * - `position-outside-frame`: the box, the subject's box or a point is not inside the frame (0
 *   to 1), or a box has no width or height.
 * - `empty-range`: the range ends at or before its beginning.
 * - `start-outside-range`: `startTimeMs` is not inside the range.
 * - `range-outside-video`: the range begins before 0 or ends after the video.
 * - `find-again-with-points`: `findAgain` with `points` as the subject.
 * - `unknown-model`: no model of `findAgain.modelId` is loaded.
 * - `threshold-outside-range`: `findAgain.threshold` is not between 0 and 1.
 * - `max-gap-not-positive`: `findAgain.maxGapMs` is not above 0.
 */
export type TrackRefusalReason =
  | 'UNAVAILABLE'
  | 'invalid-options'
  | 'network-url'
  | 'no-subject'
  | 'box-and-points'
  | 'too-many-points'
  | 'position-outside-frame'
  | 'empty-range'
  | 'start-outside-range'
  | 'range-outside-video'
  | 'find-again-with-points'
  | 'unknown-model'
  | 'threshold-outside-range'
  | 'max-gap-not-positive';

export interface TrackProgressEvent {
  /**
   * @since 0.1.0
   */
  jobId: string;

  /**
   * @since 0.1.0
   */
  state: TrackJobState;

  /**
   * 0 to 1.
   *
   * @since 0.1.0
   */
  progress: number;

  /**
   * Only when `failed`.
   *
   * @since 0.1.0
   */
  failure?: TrackFailure;

  /**
   * For a track asked for with `findAgain`, on `running` events: whether it finds the subject
   * again, and why not once it has turned that off.
   *
   * @since 0.3.0
   */
  findAgain?: FindAgainState;
}

export interface TrackRowsEvent {
  /**
   * @since 0.1.0
   */
  jobId: string;

  /**
   * Which run of the job the rows are from, counted from 1. A job the system stopped (Android)
   * or that was running when the app went to the background (iOS) starts again from the start
   * frame and sends its rows again with the next number: drop the rows of earlier runs.
   *
   * @since 0.1.0
   */
  run: number;

  /**
   * `forward`: from the start frame towards the end of the range, rows in time order, the start
   * frame's row first. `backward`: from the start frame towards the beginning of the range,
   * sent after the forward part, rows latest first.
   *
   * @since 0.1.0
   */
  direction: 'forward' | 'backward';

  /**
   * @since 0.1.0
   */
  rows: TrackRow[];

  /**
   * The video time the track has reached on this side, in milliseconds: the time of the last
   * row of the batch.
   *
   * @since 0.1.0
   */
  reachedMs: number;
}

export interface LoadModelOptions {
  /**
   * The model: an absolute path or a `file://` URL on the device, or a path inside the app's
   * bundle (the APK's assets on Android, the app bundle on iOS), such as
   * `public/models/detector.tflite` for a model shipped with the web assets. Android takes a
   * `.tflite` file; iOS takes a `.mlpackage` or `.mlmodelc` folder. Any other URL is refused as
   * `network-url`.
   *
   * @since 0.2.0
   */
  path: string;

  /**
   * What the model's metadata says, for a model without it. A field given here replaces the
   * metadata's.
   *
   * @since 0.2.0
   */
  description?: ModelDescription;
}

/**
 * How the plugin reads a model: the layout of its output, the label of each class and the size
 * of its input. The conversion script writes all three into the model's metadata.
 */
export interface ModelDescription {
  /**
   * The layout of the model's output. `yolox` is the one the plugin decodes.
   *
   * @since 0.2.0
   */
  outputType?: string;

  /**
   * The label of each class, in the order of the model's classes.
   *
   * @since 0.2.0
   */
  labels?: string[];

  /**
   * The size of the image the model takes, in pixels.
   *
   * @since 0.2.0
   */
  inputSize?: Size;
}

export interface Size {
  /**
   * @since 0.2.0
   */
  width: number;

  /**
   * @since 0.2.0
   */
  height: number;
}

/**
 * - `yolox`: YOLOX's output, one row per anchor of the strides 8, 16 and 32. The README describes
 *   it.
 */
export type OutputType = 'yolox';

/**
 * - `neural-engine`: Apple's Neural Engine (iOS).
 * - `gpu`: the GPU.
 * - `cpu`: the CPU.
 * - `npu`: a neural processor (Android). The plugin does not run models on one.
 */
export type Accelerator = 'neural-engine' | 'gpu' | 'cpu' | 'npu';

export interface LoadedModel {
  /**
   * The id for `detect()`, `benchmark()` and `unloadModel()`. Each load gives a new one.
   *
   * @since 0.2.0
   */
  modelId: string;

  /**
   * The description the plugin runs the model by: its metadata, with the fields of the
   * `description` option in place of the metadata's.
   *
   * @since 0.2.0
   */
  description: LoadedDescription;

  /**
   * What runs the model. On Android the GPU, or the CPU where the GPU refuses the model. On iOS
   * the accelerators the system reports for the model (iOS 17.4 and later), otherwise the ones
   * the plugin allows.
   *
   * @since 0.2.0
   */
  runsOn: Accelerator[];
}

export interface LoadedDescription {
  /**
   * @since 0.2.0
   */
  outputType: OutputType;

  /**
   * @since 0.2.0
   */
  labels: string[];

  /**
   * @since 0.2.0
   */
  inputSize: Size;
}

/**
 * The `code` of the error `loadModel()` rejects with, checked in this order on every platform:
 *
 * - `UNAVAILABLE`: the web.
 * - `invalid-options`: `path` is missing, or a field of `description` is not of its type: labels
 *   a list of strings that is not empty, the input size whole numbers above 0, the output type a
 *   string.
 * - `network-url`: `path` is a URL other than `file://`.
 * - `no-file`: nothing is at the path.
 * - `not-a-model`: the file is not a model for this platform.
 * - `missing-description`: the model's metadata and `description` between them lack a field.
 *   The message names each.
 * - `unsupported-output-type`: the plugin does not decode the output type.
 * - `model-mismatch`: the model's input or output does not fit its output type and description.
 *   The message says what was expected and what was found. A model of whole numbers only (fully
 *   quantised) is refused so.
 * - `load-failed`: the platform could not load or run the model, such as a model too large for
 *   the device. The message passes on the platform's error.
 */
export type LoadRefusalReason =
  | 'UNAVAILABLE'
  | 'invalid-options'
  | 'network-url'
  | 'no-file'
  | 'not-a-model'
  | 'missing-description'
  | 'unsupported-output-type'
  | 'model-mismatch'
  | 'load-failed';

export interface ModelOptions {
  /**
   * A model id from `loadModel()`.
   *
   * @since 0.2.0
   */
  modelId: string;
}

export interface DetectOptions {
  /**
   * A model id from `loadModel()`.
   *
   * @since 0.2.0
   */
  modelId: string;

  /**
   * The video file on the device, as for `track()`: an absolute path, a `file://` URL or, on
   * Android, a `content://` URI.
   *
   * @since 0.2.0
   */
  video: string;

  /**
   * The time of the frame, in milliseconds of the video's presentation time. The frame used is
   * the last one shown at or before it.
   *
   * @since 0.2.0
   */
  timeMs: number;

  /**
   * Keep only detections with these labels. Each must be one of the model's labels.
   *
   * @since 0.2.0
   */
  labels?: string[];

  /**
   * Drop detections whose confidence is under this, 0 to 1.
   *
   * @default 0.25
   * @since 0.2.0
   */
  minConfidence?: number;

  /**
   * Return at most this many detections, the most confident.
   *
   * @default 100
   * @since 0.2.0
   */
  maxResults?: number;
}

export interface DetectResult {
  /**
   * The presentation time of the frame used, in milliseconds: the last frame at or before
   * `timeMs`. Pass it to `track()` as `startTimeMs` with a detection as `subject`.
   *
   * @since 0.2.0
   */
  timeMs: number;

  /**
   * The subjects in the frame, the most confident first. Empty when the frame has none.
   *
   * @since 0.2.0
   */
  detections: Detection[];
}

export interface Detection {
  /**
   * Where the subject is, as fractions of the frame as displayed (after the video's rotation).
   *
   * @since 0.2.0
   */
  box: Box;

  /**
   * The model's label for the subject, as the model names it.
   *
   * @since 0.2.0
   */
  label: string;

  /**
   * The model's confidence in the detection, 0 to 1.
   *
   * @since 0.2.0
   */
  confidence: number;
}

/**
 * The `code` of the error `detect()` rejects with. The first seven are checked in this order on
 * every platform, before any frame is read:
 *
 * - `UNAVAILABLE`: the web.
 * - `invalid-options`: `modelId`, `video` or `timeMs` is missing, a value is not of its type,
 *   `labels` is empty, or `maxResults` is not a whole number.
 * - `network-url`: `video` is a URL other than `file://` or `content://`.
 * - `unknown-model`: no model of this id is loaded.
 * - `unknown-label`: a label in `labels` is not one of the model's.
 * - `confidence-outside-range`: `minConfidence` is not between 0 and 1.
 * - `max-results-below-one`: `maxResults` is under 1.
 * - `unreadable-video`: the device cannot read the file as video.
 * - `time-outside-video`: `timeMs` is before 0 or more than 100 ms after the video's end.
 * - `interrupted`: iOS stopped the call when the app went to the background. Call again.
 * - `failed`: anything else. The message says what.
 */
export type DetectRefusalReason =
  | 'UNAVAILABLE'
  | 'invalid-options'
  | 'network-url'
  | 'unknown-model'
  | 'unknown-label'
  | 'confidence-outside-range'
  | 'max-results-below-one'
  | 'unreadable-video'
  | 'time-outside-video'
  | 'interrupted'
  | 'failed';

export interface DeviceInfo {
  /**
   * @since 0.2.0
   */
  platform: 'android' | 'ios';

  /**
   * The device's model: the maker and model on Android (`Google Pixel 8a`), the model
   * identifier on iOS (`iPhone16,1`).
   *
   * @since 0.2.0
   */
  model: string;

  /**
   * The chip's maker and model, on Android 12 and later. Absent where the system does not name
   * it, and always on iOS.
   *
   * @since 0.2.0
   */
  chip?: string;

  /**
   * The device's memory, in bytes.
   *
   * @since 0.2.0
   */
  memoryBytes: number;

  /**
   * The version of Android or iOS, such as `16` or `18.2`.
   *
   * @since 0.2.0
   */
  osVersion: string;

  /**
   * Each accelerator of the platform and whether the device has it. On iOS the Neural Engine,
   * the GPU and the CPU; on Android the GPU, the CPU and the NPU.
   *
   * @since 0.2.0
   */
  accelerators: AcceleratorInfo[];
}

/**
 * - `available`: the device has it, and the plugin can run a model on it.
 * - `not-available`: the device does not have it, or the plugin cannot run a model on it.
 * - `unknown`: the system does not say: the Neural Engine before iOS 17.
 * - `not-supported`: the plugin does not run models on it, whether the device has one or not:
 *   the NPU on Android.
 */
export type AcceleratorState = 'available' | 'not-available' | 'unknown' | 'not-supported';

export interface AcceleratorInfo {
  /**
   * @since 0.2.0
   */
  accelerator: Accelerator;

  /**
   * @since 0.2.0
   */
  state: AcceleratorState;
}

export interface BenchmarkResult {
  /**
   * The median time of one run of the model, in milliseconds.
   *
   * @since 0.2.0
   */
  medianMs: number;

  /**
   * How many runs were timed.
   *
   * @since 0.2.0
   */
  runs: number;

  /**
   * How many runs warmed the model up first, untimed.
   *
   * @since 0.2.0
   */
  warmUpRuns: number;

  /**
   * What ran the model, as `loadModel()` reports it.
   *
   * @since 0.2.0
   */
  runsOn: Accelerator[];
}
