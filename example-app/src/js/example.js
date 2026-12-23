import { Capacitor } from '@capacitor/core';
import { Directory, Filesystem } from '@capacitor/filesystem';
import { FilePicker } from '@capawesome/capacitor-file-picker';
import { VideoObjectTracking } from 'capacitor-video-object-tracking';
import { unzipSync } from 'fflate';

import clipUrl from '../assets/clip.mp4?url';
import sphereUrl from '../assets/sphere.mp4?url';
import objectUrl from '../../../test-fixtures/object/object.mp4?url';
import coverUrl from '../../../test-fixtures/object/cover.mp4?url';
import { followView, viewAngle } from './follow.js';

const HINT = 'Pause, then draw a box or tap up to three points, or load a model and detect.';
/** What a model in the app's bundle is: Core ML on iOS, LiteRT on Android. */
const MODEL_TYPE = Capacitor.getPlatform() === 'ios' ? 'mlpackage' : 'tflite';
const $ = (id) => document.getElementById(id);
const video = $('video');
const overlay = $('overlay');
const pen = overlay.getContext('2d');

/** The file the plugin reads: a path or a content URI. */
let file;
/**
 * The subject on the paused frame: `{ box }` or `{ points }` drawn, in fractions of the frame, or
 * `{ subject }`, a detection tapped.
 */
let subject;
/** The loaded model: what `loadModel()` answered, and the model's name. */
let model;
/** A model is being picked, copied or loaded: a second load now would leave the first loaded with no id held. */
let loading = false;
/** False where the plugin does not run, which keeps its buttons off. */
let usable = true;
/** What `detect()` answered for the paused frame. */
let found;
/** The track under way or last finished: `{ id, run, started, state, rows }`, rows in time order. */
let job;
/** A box being dragged out, in fractions of the frame. */
let drag;
/** Draws the follow view, or undefined where the WebView has no WebGL. */
const follow = followView($('follow'), video);
/** Where the follow view faces: the last row with a direction, held until the next. */
let facing = { yaw: 0, pitch: 0, angle: 90 };

function say(text, failure = false) {
  $('status').textContent = text;
  $('status').classList.toggle('failure', failure);
}

function mode() {
  return document.querySelector('input[name="mode"]:checked').value;
}

/** The video is a stitched 360° one, so `track()` and `detect()` are asked for the sphere. */
function sphere() {
  return $('sphere').checked;
}

function projection() {
  return sphere() ? { projection: 'equirectangular' } : {};
}

function refused(error) {
  say(`Refused (${error.code}): ${error.message}`, true);
}

function busy() {
  return job && (job.state === 'queued' || job.state === 'running');
}

/** Forgets the last track. A finished job keeps its path until `cancel()` releases it. */
function release() {
  if (!job) return;
  if (!busy()) VideoObjectTracking.cancel({ jobId: job.id }).catch(() => {});
  job = undefined;
  $('progress').value = 0;
  $('state').textContent = '';
  $('find-again-state').textContent = '';
  say(HINT);
}

function refresh() {
  $('clear').disabled = !subject || busy();
  $('track').disabled = !subject || !file || busy();
  $('detect').disabled = !model || !file || busy();
  $('benchmark').disabled = !model;
  $('find-again').disabled = !model || busy();
  $('load').disabled = loading || !usable;
  $('pick-model').disabled = loading || !usable;
  $('cancel').disabled = !busy();
  $('sphere').disabled = busy();
  $('follow').hidden = !sphere() || !follow;
  $('play').textContent = video.paused ? 'Play' : 'Pause';
}

// The video

function show(src, path, equirectangular = false) {
  release();
  file = path;
  subject = undefined;
  found = undefined;
  facing = { yaw: 0, pitch: 0, angle: 90 };
  $('sphere').checked = equirectangular;
  $('player').hidden = false;
  video.src = src;
  video.load();
  say(HINT);
  refresh();
}

/** Writes `bytes` to the file `name` in the cache, making its folders, and returns its URI. */
async function writeCache(name, bytes) {
  await Filesystem.writeFile({ path: name, directory: Directory.Cache, data: '', recursive: true });
  // A multiple of three bytes at a time, so each piece is base64 with no padding inside the file.
  const piece = 3 * 128 * 1024;
  for (let at = 0; at < bytes.length; at += piece) {
    let binary = '';
    for (const byte of bytes.subarray(at, at + piece)) binary += String.fromCharCode(byte);
    await Filesystem.appendFile({ path: name, directory: Directory.Cache, data: btoa(binary) });
  }
  return (await Filesystem.getUri({ path: name, directory: Directory.Cache })).uri;
}

/**
 * Copies what `url` serves to a file in the cache, since the plugin reads files and a web asset is
 * not one. A copy of the same size is kept unless `again`.
 */
async function cacheFile(url, name, again = false) {
  const bytes = new Uint8Array(await (await fetch(url)).arrayBuffer());
  const stat = await Filesystem.stat({ path: name, directory: Directory.Cache }).catch(() => undefined);
  if (again || !stat || stat.size !== bytes.length) return writeCache(name, bytes);
  return (await Filesystem.getUri({ path: name, directory: Directory.Cache })).uri;
}

/**
 * Unpacks the zip `url` serves into the cache, in place of the last one, and returns the URI of
 * the first `.mlpackage`, `.mlmodelc` or `.tflite` in it, or undefined.
 */
async function unpackModel(url) {
  const entries = unzipSync(new Uint8Array(await (await fetch(url)).arrayBuffer()));
  await Filesystem.rmdir({ path: 'picked-model', directory: Directory.Cache, recursive: true }).catch(() => {});
  let found;
  for (const [name, bytes] of Object.entries(entries)) {
    // Finder's resource forks and names leaving the folder are skipped.
    if (name.startsWith('__MACOSX/') || name.split('/').includes('..')) continue;
    found ??= /^(.*?\.(?:mlpackage|mlmodelc|tflite))(?:\/|$)/i.exec(name)?.[1];
    const path = `picked-model/${name}`;
    if (name.endsWith('/')) {
      await Filesystem.mkdir({ path, directory: Directory.Cache, recursive: true }).catch(() => {});
    } else {
      await writeCache(path, bytes);
    }
  }
  return found && (await Filesystem.getUri({ path: `picked-model/${found}`, directory: Directory.Cache })).uri;
}

/** Runs `work` unless a model is already being loaded, with Load and Pick a model file off meanwhile. */
async function whileLoading(work) {
  if (loading) return;
  loading = true;
  refresh();
  try {
    await work();
  } finally {
    loading = false;
    refresh();
  }
}

for (const [button, url, name, equirectangular] of [
  ['clip', clipUrl, 'generated-clip.mp4', false],
  ['sphere-clip', sphereUrl, 'sphere-clip.mp4', true],
  ['object', objectUrl, 'object-clip.mp4', false],
  ['cover', coverUrl, 'cover-clip.mp4', false],
]) {
  $(button).addEventListener('click', async () => {
    try {
      say('Copying the clip…');
      show(url, await cacheFile(url, name), equirectangular);
    } catch (error) {
      say(`The clip could not be copied: ${error.message}`, true);
    }
  });
}

$('pick').addEventListener('click', async () => {
  try {
    const { files } = await FilePicker.pickVideos({ limit: 1 });
    if (files[0]?.path) show(Capacitor.convertFileSrc(files[0].path), files[0].path);
  } catch (error) {
    if (!/cancel/i.test(error.message)) say(`No video was picked: ${error.message}`, true);
  }
});

$('play').addEventListener('click', () => (video.paused ? video.play() : video.pause()));
/** Forgets the detections, and a detection chosen as the subject, once the frame changes. */
function leaveFrame() {
  found = undefined;
  if (subject?.subject) subject = undefined;
  refresh();
}

$('seek').addEventListener('input', () => {
  leaveFrame();
  if (video.duration) video.currentTime = Number($('seek').value) * video.duration;
});
for (const event of ['play', 'pause', 'ended']) video.addEventListener(event, refresh);
video.addEventListener('play', leaveFrame);
video.addEventListener('error', () => say('The WebView cannot play this file.', true));

// The model

async function load(path, name) {
  // A track already started with this model keeps it until the track ends.
  if (model) VideoObjectTracking.unloadModel({ modelId: model.modelId }).catch(() => {});
  model = undefined;
  $('find-again').checked = false;
  found = undefined;
  for (const line of ['loaded', 'benchmarked', 'timed']) $(line).textContent = '';
  refresh();
  say(`Loading ${name}…`);
  try {
    const loaded = await VideoObjectTracking.loadModel({ path });
    model = { ...loaded, name };
    const { labels, inputSize } = loaded.description;
    $('loaded').textContent =
      `${name}: ${labels.length} labels, ${inputSize.width} × ${inputSize.height}, ` +
      `runs on ${loaded.runsOn.join(', ')}.`;
    say(file ? 'Pause on a frame and detect.' : 'Pick a video or use a clip.');
  } catch (error) {
    refused(error);
  }
  refresh();
}

$('load').addEventListener('click', () => {
  const choice = $('model').selectedOptions[0];
  whileLoading(() => load(`public/models/${choice.value}.${MODEL_TYPE}`, choice.textContent));
});

$('pick-model').addEventListener('click', () =>
  whileLoading(async () => {
    try {
      const { files } = await FilePicker.pickFiles({ limit: 1 });
      const picked = files[0];
      if (!picked?.path) return;
      // loadModel() takes a file or a folder. Android's picker gives a content:// URI, and iOS's
      // cannot choose a folder, so a Core ML model is picked as a zip.
      const url = Capacitor.convertFileSrc(picked.path);
      let path = picked.path;
      if (/\.zip$/i.test(picked.name)) {
        say(`Unpacking ${picked.name}…`);
        path = await unpackModel(url);
        if (!path) {
          say(`${picked.name} holds no .mlpackage, .mlmodelc or .tflite.`, true);
          return;
        }
      } else if (picked.path.startsWith('content://')) {
        path = await cacheFile(url, `picked-${picked.name}`, true);
      }
      await load(path, picked.name.replace(/\.zip$/i, ''));
    } catch (error) {
      if (!/cancel/i.test(error.message)) say(`No model was picked: ${error.message}`, true);
    }
  }),
);

$('benchmark').addEventListener('click', async () => {
  say('Benchmarking…');
  try {
    const { medianMs, runs, warmUpRuns, runsOn } = await VideoObjectTracking.benchmark({ modelId: model.modelId });
    $('benchmarked').textContent =
      `Benchmark: ${medianMs.toFixed(1)} ms, the median of ${runs} runs ` +
      `after ${warmUpRuns} to warm up, on ${runsOn.join(', ')}.`;
    say('Benchmarked.');
  } catch (error) {
    refused(error);
  }
});

$('detect').addEventListener('click', async () => {
  video.pause();
  subject = undefined;
  release();
  found = undefined;
  say('Detecting…');
  const asked = performance.now();
  try {
    const result = await VideoObjectTracking.detect({
      modelId: model.modelId,
      video: file,
      timeMs: Math.round(video.currentTime * 1000),
      ...projection(),
    });
    const tookMs = performance.now() - asked;
    found = result;
    $('timed').textContent = `Detect: ${tookMs.toFixed(0)} ms on the frame at ${result.timeMs} ms.`;
    const count = result.detections.length;
    say(count ? `${count} found. Tap one to track it.` : 'Nothing found on this frame.');
  } catch (error) {
    refused(error);
  }
  refresh();
});

/** The detection under a touch: the smallest box that holds it. A box may run past the right edge onto the left. */
function detectionAt(at) {
  const across = (x, box) => (x >= box.x && x <= box.x + box.width) || (x + 1 >= box.x && x + 1 <= box.x + box.width);
  const holding = (found?.detections ?? []).filter(
    ({ box }) => across(at.x, box) && at.y >= box.y && at.y <= box.y + box.height,
  );
  return holding.sort((a, b) => a.box.width * a.box.height - b.box.width * b.box.height)[0];
}

// Drawing the subject

function place(event) {
  const rect = overlay.getBoundingClientRect();
  const clamp = (value) => Math.min(1, Math.max(0, value));
  return { x: clamp((event.clientX - rect.left) / rect.width), y: clamp((event.clientY - rect.top) / rect.height) };
}

function boxOf(from, to) {
  return {
    x: Math.min(from.x, to.x),
    y: Math.min(from.y, to.y),
    width: Math.abs(to.x - from.x),
    height: Math.abs(to.y - from.y),
  };
}

overlay.addEventListener('pointerdown', (event) => {
  if (busy() || !file) return;
  video.pause();
  const at = place(event);
  const tapped = detectionAt(at);
  if (tapped) {
    subject = { subject: tapped };
    startTrack(found.timeMs);
    return;
  }
  found = undefined;
  // After a track, or after a detection was tapped, a touch starts a new subject.
  if (job || subject?.subject) subject = undefined;
  release();
  if (mode() === 'box') {
    overlay.setPointerCapture(event.pointerId);
    drag = { from: at, to: at };
  } else if (!subject?.points) {
    subject = { points: [at] };
  } else if (subject.points.length < 3) {
    subject.points.push(at);
  } else {
    say('Three points at most. Clear to start again.');
  }
  refresh();
});

overlay.addEventListener('pointermove', (event) => {
  if (drag) drag.to = place(event);
});

function drop() {
  if (!drag) return;
  const box = boxOf(drag.from, drag.to);
  drag = undefined;
  // A tap in box mode draws nothing.
  if (box.width > 0.01 && box.height > 0.01) subject = { box };
  refresh();
}
overlay.addEventListener('pointerup', drop);
overlay.addEventListener('pointercancel', drop);

$('clear').addEventListener('click', () => {
  subject = undefined;
  release();
  refresh();
});
for (const input of [...document.querySelectorAll('input[name="mode"]'), $('sphere')])
  input.addEventListener('change', () => {
    if (busy()) return;
    subject = undefined;
    release();
    refresh();
  });

// The track

/**
 * The `findAgain` option when the switch is on, or undefined. Points cannot be found again, so a
 * points track goes without it.
 */
function findAgainOption() {
  if (!$('find-again').checked || !model || subject?.points) return undefined;
  const option = { modelId: model.modelId };
  if ($('threshold').value !== '') option.threshold = Number($('threshold').value);
  if ($('max-gap').value !== '') option.maxGapMs = Number($('max-gap').value) * 1000;
  return option;
}

/** Says whether the job finds its subject again, and why not once it has stopped. */
function showFindAgain(state) {
  if (!state) return;
  $('find-again-state').textContent = state.on
    ? 'Find again is on.'
    : `Find again is off (${state.off}): ${state.message}`;
}

/** Tracks the subject from `startTimeMs`: the paused frame's time, or the time `detect()` gave. */
async function startTrack(startTimeMs) {
  video.pause();
  // The last track's path is kept until it is released.
  release();
  const started = performance.now();
  try {
    const findAgain = findAgainOption();
    const { jobId } = await VideoObjectTracking.track({
      video: file,
      startTimeMs,
      stream: true,
      ...projection(),
      ...subject,
      findAgain,
    });
    job = { id: jobId, run: 0, started, state: 'queued', rows: [] };
    $('find-again-state').textContent = findAgain ? 'Find again is on.' : '';
    $('progress').value = 0;
    $('state').textContent = 'queued';
    say('Tracking. Play the video to watch it.');
  } catch (error) {
    // A refusal: the options were wrong, and no job was made.
    refused(error);
  }
  refresh();
}

$('track').addEventListener('click', () => {
  const at = subject?.subject ? found?.timeMs : undefined;
  startTrack(at ?? Math.round(video.currentTime * 1000));
});

$('cancel').addEventListener('click', async () => {
  if (job) await VideoObjectTracking.cancel({ jobId: job.id });
});

/** Adds a batch to the rows, which stay in time order whichever way the batch runs. */
function merge(rows) {
  const byTime = new Map(job.rows.map((row) => [row.timeMs, row]));
  for (const row of rows) byTime.set(row.timeMs, row);
  job.rows = [...byTime.values()].sort((a, b) => a.timeMs - b.timeMs);
}

VideoObjectTracking.addListener('trackRows', (event) => {
  if (!job || event.jobId !== job.id) return;
  // A track that started again after the app was in the background sends its rows from the start.
  if (event.run !== job.run) {
    job.run = event.run;
    job.rows = [];
  }
  merge(event.rows);
});

/** Shows a job's state, from a `trackProgress` event or from `getJob()`. */
async function settle({ state, progress, failure, path, label, findAgain }) {
  const settling = job;
  const ended = !busy();
  settling.state = state;
  showFindAgain(findAgain);
  $('progress').value = progress;
  $('state').textContent = state === 'running' ? `${Math.round(progress * 100)} %` : state;
  if (state === 'done') {
    // The finished path, whole, in place of the batches that streamed in, and the detection's label.
    const answer = path ? { path, label } : await VideoObjectTracking.getJob({ jobId: settling.id });
    // A touch on the frame meanwhile released this job.
    if (job !== settling) return;
    if (answer.path?.rows) settling.rows = answer.path.rows;
    if (!ended) {
      const what = answer.label ? `${answer.label} tracked` : 'Tracked';
      const took = ((performance.now() - settling.started) / 1000).toFixed(1);
      const found = settling.rows.filter((row) => row.state === 'recovered').length;
      const again = found ? `, found again ${found === 1 ? 'once' : `${found} times`}` : '';
      say(`${what} in ${took} s (${settling.rows.length} rows${again}).`);
    }
  } else if (state === 'failed') {
    say(failure?.message ?? 'The track failed.', true);
  } else if (state === 'cancelled') {
    say('Cancelled.');
  } else if (state === 'unknown') {
    say('The track is gone: the app was closed while it ran.', true);
  }
  refresh();
}

VideoObjectTracking.addListener('trackProgress', (event) => {
  if (job && event.jobId === job.id) settle(event);
});

// Events sent while the app was in the background may not have arrived: ask for the job's state.
document.addEventListener('visibilitychange', async () => {
  if (document.visibilityState !== 'visible' || !busy()) return;
  const asked = job;
  const now = await VideoObjectTracking.getJob({ jobId: asked.id });
  if (job === asked && busy()) settle(now);
});

// The overlay

/**
 * The row for a time: the last one at or before it, if that is within a tenth of a second. A
 * frame in the gap between a `lost` row and a `recovered` row has none, so nothing is drawn there.
 */
function rowAt(timeMs) {
  const rows = job?.rows ?? [];
  let low = 0;
  let high = rows.length - 1;
  while (low < high) {
    const middle = (low + high + 1) >> 1;
    if (rows[middle].timeMs <= timeMs) low = middle;
    else high = middle - 1;
  }
  const row = rows[low];
  return row && row.timeMs <= timeMs + 20 && timeMs - row.timeMs < 100 ? row : undefined;
}

/** A box across the right edge is drawn in two parts, the rest of it from the left edge. */
function drawBox(box, colour) {
  pen.strokeStyle = colour;
  pen.lineWidth = 3 * devicePixelRatio;
  const top = box.y * overlay.height;
  const height = box.height * overlay.height;
  const right = Math.min(1, box.x + box.width);
  pen.strokeRect(box.x * overlay.width, top, (right - box.x) * overlay.width, height);
  if (box.x + box.width > 1) pen.strokeRect(0, top, (box.x + box.width - 1) * overlay.width, height);
}

/** Yaw, pitch and field of view as one line, for a row or a detection on the sphere. */
function direction({ yaw, pitch, fieldOfView }) {
  // Rounded first, so a yaw of -0.01 reads 0.0, not -0.0.
  const deg = (value) => (Math.round(value * 10) / 10 || 0).toFixed(1);
  return `yaw ${deg(yaw)}°, pitch ${deg(pitch)}°, field of view ${deg(fieldOfView)}°`;
}

function drawDetection({ box, label, confidence }) {
  drawBox(box, '#30d5c8');
  const text = `${label} ${Math.round(confidence * 100)} %`;
  pen.font = `${14 * devicePixelRatio}px system-ui, sans-serif`;
  const height = 20 * devicePixelRatio;
  const width = pen.measureText(text).width + 8 * devicePixelRatio;
  // Kept inside the frame: a box across the right edge has its label at the right.
  const x = Math.min(box.x * overlay.width, overlay.width - width);
  // Above the box, or inside its top edge when the box touches the top of the frame.
  const y = Math.max(0, box.y * overlay.height - height);
  pen.fillStyle = '#30d5c8';
  pen.fillRect(x, y, width, height);
  pen.fillStyle = '#000';
  pen.textBaseline = 'middle';
  pen.fillText(text, x + 4 * devicePixelRatio, y + height / 2);
}

function drawPoint(point, colour) {
  pen.fillStyle = colour;
  pen.strokeStyle = '#000';
  pen.lineWidth = devicePixelRatio;
  pen.beginPath();
  pen.arc(point.x * overlay.width, point.y * overlay.height, 7 * devicePixelRatio, 0, 2 * Math.PI);
  pen.fill();
  pen.stroke();
}

function draw() {
  const rect = overlay.getBoundingClientRect();
  const width = Math.round(rect.width * devicePixelRatio);
  const height = Math.round(rect.height * devicePixelRatio);
  if (overlay.width !== width || overlay.height !== height) Object.assign(overlay, { width, height });
  pen.clearRect(0, 0, width, height);

  const row = rowAt(video.currentTime * 1000);
  if (row?.yaw !== undefined) facing = { yaw: row.yaw, pitch: row.pitch, angle: viewAngle(row.fieldOfView) };
  let line = '';
  if (row?.yaw !== undefined) line = `Row: ${direction(row)}.`;
  else if (row?.state === 'lost' && sphere()) line = 'Row: lost. The follow view holds its direction.';
  else if (!job?.rows.length && found?.detections.some((d) => d.yaw !== undefined))
    line = found.detections.map((d) => `${d.label}: ${direction(d)}`).join('; ');
  if ($('direction').textContent !== line) $('direction').textContent = line;
  if (follow && sphere()) follow(facing);
  if (row?.box) drawBox(row.box, row.state === 'recovered' ? '#34c759' : '#ffd60a');
  for (const point of row?.points ?? []) if (point.state !== 'lost') drawPoint(point, '#ffd60a');
  // What was drawn by hand shows until rows cover this frame.
  if (!row && !job?.rows.length) {
    if (drag) drawBox(boxOf(drag.from, drag.to), '#fff');
    else if (subject?.box ?? subject?.subject) drawBox(subject.box ?? subject.subject.box, '#fff');
    else for (const detection of found?.detections ?? []) drawDetection(detection);
    for (const point of subject?.points ?? []) drawPoint(point, '#fff');
  }

  if (video.duration) {
    if (document.activeElement !== $('seek')) $('seek').value = video.currentTime / video.duration;
    $('time').textContent = `${video.currentTime.toFixed(1)} s`;
  }
  requestAnimationFrame(draw);
}
requestAnimationFrame(draw);

/** One line for `deviceInfo()`'s answer. */
function describe({ platform, model: name, chip, memoryBytes, osVersion, accelerators }) {
  const system = `${platform === 'ios' ? 'iOS' : 'Android'} ${osVersion}`;
  const memory = `${(memoryBytes / 2 ** 30).toFixed(1)} GB`;
  const states = accelerators.map(({ accelerator, state }) => `${accelerator} ${state}`).join(', ');
  return [name, chip, memory, system, states].filter(Boolean).join(' · ');
}

const { available } = await VideoObjectTracking.isAvailable();
if (available) {
  $('device').textContent = describe(await VideoObjectTracking.deviceInfo());
} else {
  usable = false;
  for (const id of ['pick', 'clip', 'sphere-clip', 'object', 'cover', 'load', 'pick-model']) $(id).disabled = true;
  say('The plugin runs on Android and iOS only.', true);
}
