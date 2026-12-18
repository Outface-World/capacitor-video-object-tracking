import { Capacitor } from '@capacitor/core';
import { Directory, Filesystem } from '@capacitor/filesystem';
import { FilePicker } from '@capawesome/capacitor-file-picker';
import { VideoObjectTracking } from 'capacitor-video-object-tracking';

import clipUrl from '../assets/clip.mp4?url';

const HINT = 'Pause, then draw a box or tap up to three points.';
const $ = (id) => document.getElementById(id);
const video = $('video');
const overlay = $('overlay');
const pen = overlay.getContext('2d');

/** The file the plugin reads: a path or a content URI. */
let file;
/** What the user drew on the paused frame: `{ box }` or `{ points }`, in fractions of the frame. */
let subject;
/** The track under way or last finished: `{ id, run, started, state, rows }`, rows in time order. */
let job;
/** A box being dragged out, in fractions of the frame. */
let drag;

function say(text, failure = false) {
  $('status').textContent = text;
  $('status').classList.toggle('failure', failure);
}

function mode() {
  return document.querySelector('input[name="mode"]:checked').value;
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
  say(HINT);
}

function refresh() {
  $('clear').disabled = !subject || busy();
  $('track').disabled = !subject || !file || busy();
  $('cancel').disabled = !busy();
  $('play').textContent = video.paused ? 'Play' : 'Pause';
}

// The video

function show(src, path) {
  release();
  file = path;
  subject = undefined;
  $('player').hidden = false;
  video.src = src;
  video.load();
  say(HINT);
  refresh();
}

/** Copies the bundled clip to a file, since the plugin reads files and a web asset is not one. */
async function clipFile() {
  const name = 'generated-clip.mp4';
  const bytes = new Uint8Array(await (await fetch(clipUrl)).arrayBuffer());
  const stat = await Filesystem.stat({ path: name, directory: Directory.Cache }).catch(() => undefined);
  if (!stat || stat.size !== bytes.length) {
    // A multiple of three bytes at a time, so each piece is base64 with no padding inside the file.
    const piece = 3 * 128 * 1024;
    for (let at = 0; at < bytes.length; at += piece) {
      let binary = '';
      for (const byte of bytes.subarray(at, at + piece)) binary += String.fromCharCode(byte);
      const write = at === 0 ? Filesystem.writeFile : Filesystem.appendFile;
      await write({ path: name, directory: Directory.Cache, data: btoa(binary) });
    }
  }
  return (await Filesystem.getUri({ path: name, directory: Directory.Cache })).uri;
}

$('clip').addEventListener('click', async () => {
  try {
    say('Copying the generated clip…');
    show(clipUrl, await clipFile());
  } catch (error) {
    say(`The clip could not be copied: ${error.message}`, true);
  }
});

$('pick').addEventListener('click', async () => {
  try {
    const { files } = await FilePicker.pickVideos({ limit: 1 });
    if (files[0]?.path) show(Capacitor.convertFileSrc(files[0].path), files[0].path);
  } catch (error) {
    if (!/cancel/i.test(error.message)) say(`No video was picked: ${error.message}`, true);
  }
});

$('play').addEventListener('click', () => (video.paused ? video.play() : video.pause()));
$('seek').addEventListener('input', () => {
  if (video.duration) video.currentTime = Number($('seek').value) * video.duration;
});
for (const event of ['play', 'pause', 'ended']) video.addEventListener(event, refresh);
video.addEventListener('error', () => say('The WebView cannot play this file.', true));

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
  // After a track, a touch starts a new subject.
  if (job) subject = undefined;
  release();
  const at = place(event);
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
for (const input of document.querySelectorAll('input[name="mode"]'))
  input.addEventListener('change', () => {
    if (busy()) return;
    subject = undefined;
    release();
    refresh();
  });

// The track

$('track').addEventListener('click', async () => {
  video.pause();
  // The last track's path is kept until it is released.
  release();
  const started = performance.now();
  try {
    const { jobId } = await VideoObjectTracking.track({
      video: file,
      startTimeMs: Math.round(video.currentTime * 1000),
      stream: true,
      ...subject,
    });
    job = { id: jobId, run: 0, started, state: 'queued', rows: [] };
    $('progress').value = 0;
    $('state').textContent = 'queued';
    say('Tracking. Play the video to watch it.');
  } catch (error) {
    // A refusal: the options were wrong, and no job was made.
    say(`Refused (${error.code}): ${error.message}`, true);
  }
  refresh();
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
async function settle({ state, progress, failure, path }) {
  const settling = job;
  const ended = !busy();
  settling.state = state;
  $('progress').value = progress;
  $('state').textContent = state === 'running' ? `${Math.round(progress * 100)} %` : state;
  if (state === 'done') {
    // The finished path, whole, in place of the batches that streamed in.
    const rows = (path ?? (await VideoObjectTracking.getJob({ jobId: settling.id })).path)?.rows;
    // A touch on the frame meanwhile released this job.
    if (job !== settling) return;
    if (rows) settling.rows = rows;
    if (!ended) {
      say(`Tracked in ${((performance.now() - settling.started) / 1000).toFixed(1)} s (${settling.rows.length} rows).`);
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

/** The row for a time: the last one at or before it, if that is within a tenth of a second. */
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

function drawBox(box, colour) {
  pen.strokeStyle = colour;
  pen.lineWidth = 3 * devicePixelRatio;
  pen.strokeRect(box.x * overlay.width, box.y * overlay.height, box.width * overlay.width, box.height * overlay.height);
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
  if (row?.box) drawBox(row.box, '#ffd60a');
  for (const point of row?.points ?? []) if (point.state !== 'lost') drawPoint(point, '#ffd60a');
  // What was drawn by hand shows until rows cover this frame.
  if (!row && !job?.rows.length) {
    if (drag) drawBox(boxOf(drag.from, drag.to), '#fff');
    else if (subject?.box) drawBox(subject.box, '#fff');
    for (const point of subject?.points ?? []) drawPoint(point, '#fff');
  }

  if (video.duration) {
    if (document.activeElement !== $('seek')) $('seek').value = video.currentTime / video.duration;
    $('time').textContent = `${video.currentTime.toFixed(1)} s`;
  }
  requestAnimationFrame(draw);
}
requestAnimationFrame(draw);

const { available } = await VideoObjectTracking.isAvailable();
if (!available) {
  $('pick').disabled = true;
  $('clip').disabled = true;
  say('The plugin runs on Android and iOS only.', true);
}
