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
   * Each side ends at the end of the range or where the subject is lost. Tracks run one at a
   * time: a job started while another runs is `queued`.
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
}

export interface AvailableResult {
  /**
   * False on the web, where `track()`, `getJob()` and `cancel()` reject with the code `UNAVAILABLE`.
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
   * The subject as a box on the start frame. Give either `box` or `points`.
   *
   * @since 0.1.0
   */
  box?: Box;

  /**
   * The subject as one to three points on the start frame, followed together in one job. Give
   * either `box` or `points`.
   *
   * @since 0.1.0
   */
  points?: Point[];

  /**
   * Send the rows in `trackRows` events while the job runs. The finished path holds the same
   * rows either way.
   *
   * @default false
   * @since 0.1.0
   */
  stream?: boolean;

  /**
   * Android only. The title of the notification shown while a track over more than a minute of
   * video runs as a foreground service.
   *
   * @default "Tracking video"
   * @since 0.1.0
   */
  notificationTitle?: string;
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
}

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
 * - `lost`: the first sampled frame without the subject. It has no position, and no row follows
 *   it on that side of the start frame.
 * - `recovered`: reserved for a subject found again after it was lost. Not produced yet.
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
   * `tracked` while the box, or at least one point, is followed. `lost` on the row that ends a
   * side.
   *
   * @since 0.1.0
   */
  state: TrackState;

  /**
   * The tracker's own score for this row, 0 to 1: how closely what it follows still matches the
   * frame before. For points, the lowest score among the points still followed. 0 on a `lost`
   * row. It compares rows of this plugin with each other and nothing else.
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
 * - `UNAVAILABLE`: the web, where `track()`, `getJob()` and `cancel()` reject with it.
 * - `invalid-options`: `video` or `startTimeMs` is missing, or a value is not a finite number.
 * - `network-url`: `video` is a URL other than `file://` or `content://`.
 * - `no-subject`: neither `box` nor `points`, or `points` is empty.
 * - `box-and-points`: both `box` and `points`.
 * - `too-many-points`: more than three points.
 * - `position-outside-frame`: the box or a point is not inside the frame (0 to 1), or the box
 *   has no width or height.
 * - `empty-range`: the range ends at or before its beginning.
 * - `start-outside-range`: `startTimeMs` is not inside the range.
 * - `range-outside-video`: the range begins before 0 or ends after the video.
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
  | 'range-outside-video';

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
