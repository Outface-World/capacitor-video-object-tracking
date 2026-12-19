// The generated 360° scene that make-clips.mjs and the example app's make-clip.mjs draw: the
// chair of ../object/side-chair.jpg on a flat card, as a camera at the centre of the sphere sees
// it, over a textured background that stands still. Every picture is equirectangular: x from yaw
// -180° (left edge) to 180° (right edge), y from pitch 90° (top) to -90° (bottom).
//
// Directions are unit vectors: x to the right (yaw 90°), y up, z ahead (yaw 0°). The card stands
// on the plane that touches the sphere at its centre, with its up vector along that plane; it
// keeps its size as an angle wherever it is.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));

/** The chair and the floor round it in the photograph, as make-clips.mjs in ../object crops it. */
const CROP = { x: 110, y: 30, width: 740, height: 1220 };
/** The card's height as an angle, degrees. Its width keeps the crop's shape. */
export const CARD_HEIGHT_DEG = 30;

const RAD = Math.PI / 180;

export function ffmpeg(...args) {
  const { status, stderr } = spawnSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y', ...args], {
    encoding: 'utf8',
    maxBuffer: 1 << 30,
  });
  if (status !== 0) throw new Error(`ffmpeg failed: ${stderr || 'is it on the PATH?'}`);
}

export function direction(yawDeg, pitchDeg) {
  const y = yawDeg * RAD;
  const p = pitchDeg * RAD;
  return [Math.cos(p) * Math.sin(y), Math.sin(p), Math.cos(p) * Math.cos(y)];
}

/** Yaw and pitch of `d`, degrees; yaw 0 straight up and down. */
export function yawPitch(d) {
  const flat = Math.hypot(d[0], d[2]);
  return { yaw: flat < 1e-12 ? 0 : Math.atan2(d[0], d[2]) / RAD, pitch: Math.atan2(d[1], flat) / RAD };
}

const dot = (a, b) => a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
const cross = (a, b) => [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
const scale = (a, s) => [a[0] * s, a[1] * s, a[2] * s];
const add = (a, b) => [a[0] + b[0], a[1] + b[1], a[2] + b[2]];
const unit = (a) => scale(a, 1 / Math.hypot(a[0], a[1], a[2]));

/** The chair's picture, grey, as raw bytes: the crop scaled to `width` pixels wide. */
export function chair(width) {
  const height = Math.round((width * CROP.height) / CROP.width);
  const file = path.join(fs.mkdtempSync(path.join(fs.realpathSync(path.join(here, '..')), '.chair-')), 'chair.raw');
  try {
    ffmpeg(
      '-i',
      path.join(here, '../object/side-chair.jpg'),
      '-vf',
      `crop=${CROP.width}:${CROP.height}:${CROP.x}:${CROP.y},scale=${width}:${height}:flags=area,format=gray`,
      ...['-f', 'rawvideo', file],
    );
    return { width, height, pixels: fs.readFileSync(file) };
  } finally {
    fs.rmSync(path.dirname(file), { recursive: true, force: true });
  }
}

/** A lattice value from 0 to 1 at whole coordinates. */
function lattice(i, j, k) {
  let h = Math.imul(i, 374761393) ^ Math.imul(j, 668265263) ^ Math.imul(k, 1440662683);
  h = Math.imul(h ^ (h >>> 13), 1274126177);
  return ((h ^ (h >>> 16)) >>> 0) / 4294967296;
}

/** Smooth value noise from 0 to 1 over space. */
function noise(x, y, z) {
  const i = Math.floor(x);
  const j = Math.floor(y);
  const k = Math.floor(z);
  const s = (t) => t * t * (3 - 2 * t);
  const u = s(x - i);
  const v = s(y - j);
  const w = s(z - k);
  const lerp = (a, b, t) => a + (b - a) * t;
  const plane = (kk) =>
    lerp(
      lerp(lattice(i, j, kk), lattice(i + 1, j, kk), u),
      lerp(lattice(i, j + 1, kk), lattice(i + 1, j + 1, kk), u),
      v,
    );
  return lerp(plane(k), plane(k + 1), w);
}

/** The background's brightness in direction `d`: two scales of noise, a few degrees and about one. */
function background(d) {
  const coarse = noise(d[0] * 22 + 31, d[1] * 22 + 57, d[2] * 22 + 11);
  const fine = noise(d[0] * 64 + 5, d[1] * 64 + 91, d[2] * 64 + 43);
  return 66 + 80 * (coarse - 0.5) + 50 * (fine - 0.5);
}

/**
 * The card at centre direction `centre` with up vector `up` (along the touching plane): its
 * frame, half its width and height on the plane at distance 1, and its true size, the angle
 * across the smallest circle round its centre that holds it.
 */
export function card(centre, up, texture) {
  const c = unit(centre);
  const u = unit(add(up, scale(c, -dot(up, c))));
  const r = cross(u, c);
  const halfHeight = Math.tan((CARD_HEIGHT_DEG / 2) * RAD);
  const halfWidth = (halfHeight * texture.width) / texture.height;
  const sizeDeg = (2 * Math.atan(Math.hypot(halfWidth, halfHeight))) / RAD;
  return { c, u, r, halfWidth, halfHeight, sizeDeg };
}

/** The card's brightness in direction `d`, or -1 where `d` misses it. */
function cardAt(k, texture, d) {
  const along = dot(d, k.c);
  if (along <= 0) return -1;
  const s = dot(d, k.r) / along / k.halfWidth;
  const t = dot(d, k.u) / along / k.halfHeight;
  if (s < -1 || s > 1 || t < -1 || t > 1) return -1;
  const tx = Math.min(texture.width - 1.001, Math.max(0, ((s + 1) / 2) * texture.width - 0.5));
  const ty = Math.min(texture.height - 1.001, Math.max(0, ((1 - t) / 2) * texture.height - 0.5));
  const x0 = Math.floor(tx);
  const y0 = Math.floor(ty);
  const fx = tx - x0;
  const fy = ty - y0;
  const p = texture.pixels;
  const w = texture.width;
  const top = p[y0 * w + x0] * (1 - fx) + p[y0 * w + x0 + 1] * fx;
  const bottom = p[(y0 + 1) * w + x0] * (1 - fx) + p[(y0 + 1) * w + x0 + 1] * fx;
  return top * (1 - fy) + bottom * fy;
}

/** The direction of the centre of equirectangular pixel `(x, y)` of a `width × height` picture. */
function pixelDirection(x, y, width, height) {
  return direction(((x + 0.5) / width) * 360 - 180, 90 - ((y + 0.5) / height) * 180);
}

/** The background as one picture, grey bytes, row-major. */
export function backgroundPicture(width, height) {
  const out = new Uint8Array(width * height);
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      out[y * width + x] = Math.max(0, Math.min(255, Math.round(background(pixelDirection(x, y, width, height)))));
    }
  }
  return out;
}

/**
 * One frame: the background with the card drawn on it, 3 × 3 samples a pixel where the card is.
 * `ground` is backgroundPicture's, reused for every frame.
 */
export function frame(ground, width, height, k, texture) {
  const out = Uint8Array.from(ground);
  const reach = Math.cos((k.sizeDeg / 2) * RAD + ((2 * 180) / height) * RAD);
  // Rows the card can reach: its centre's pitch, give or take its half size and a margin.
  const { pitch } = yawPitch(k.c);
  const half = k.sizeDeg / 2 + 1;
  const top = Math.max(0, Math.floor(((90 - Math.min(90, pitch + half)) / 180) * height) - 1);
  const bottom = Math.min(height - 1, Math.ceil(((90 - Math.max(-90, pitch - half)) / 180) * height) + 1);
  for (let y = top; y <= bottom; y++) {
    for (let x = 0; x < width; x++) {
      if (dot(pixelDirection(x, y, width, height), k.c) < reach) continue;
      let sum = 0;
      for (let j = 0; j < 3; j++) {
        for (let i = 0; i < 3; i++) {
          const d = direction(((x + (i + 0.5) / 3) / width) * 360 - 180, 90 - ((y + (j + 0.5) / 3) / height) * 180);
          const v = cardAt(k, texture, d);
          sum += v < 0 ? background(d) : v;
        }
      }
      out[y * width + x] = Math.max(0, Math.min(255, Math.round(sum / 9)));
    }
  }
  return out;
}

/**
 * The card's box as fractions of the equirectangular frame: the box round its outline, across
 * the left and right edges where it lies across them (x + width > 1), and as wide as the frame,
 * reaching the top or bottom, where it covers the point straight overhead or underfoot.
 */
export function cardBox(k) {
  const outline = [];
  const n = 64;
  for (let i = 0; i <= n; i++) {
    const a = -1 + (2 * i) / n;
    for (const [s, t] of [
      [a, -1],
      [a, 1],
      [-1, a],
      [1, a],
    ]) {
      outline.push(unit(add(k.c, add(scale(k.r, s * k.halfWidth), scale(k.u, t * k.halfHeight)))));
    }
  }
  const pitches = outline.map((d) => yawPitch(d).pitch);
  const low = Math.min(...pitches);
  const high = Math.max(...pitches);
  // A pole is on the card where it lies inside the card's outline on the touching plane.
  for (const [pole, sign] of [
    [[0, 1, 0], 1],
    [[0, -1, 0], -1],
  ]) {
    const along = dot(pole, k.c);
    if (along <= 0) continue;
    const s = dot(pole, k.r) / along / k.halfWidth;
    const t = dot(pole, k.u) / along / k.halfHeight;
    if (Math.abs(s) <= 1 && Math.abs(t) <= 1) {
      return sign > 0
        ? { x: 0, y: 0, width: 1, height: (90 - low) / 180 }
        : { x: 0, y: (90 - high) / 180, width: 1, height: 1 - (90 - high) / 180 };
    }
  }
  const centreYaw = yawPitch(k.c).yaw;
  let left = Infinity;
  let right = -Infinity;
  for (const d of outline) {
    let off = yawPitch(d).yaw - centreYaw;
    off -= 360 * Math.round(off / 360);
    left = Math.min(left, off);
    right = Math.max(right, off);
  }
  let x = (centreYaw + left + 180) / 360;
  x -= Math.floor(x);
  return { x, y: (90 - high) / 180, width: (right - left) / 360, height: (high - low) / 180 };
}

/**
 * The paths the test clips follow, each `frames` long: the card's centre and up vector at a
 * frame. Along a latitude the card stands upright (up towards the point overhead); over a pole
 * it moves along a meridian with its up vector carried along, so it stands upright in the
 * plugin's top view straight overhead (its top towards yaw 180°) and in its bottom view straight
 * underfoot (its top towards yaw 0°).
 */
export const PATHS = {
  // Along the horizon from yaw 150° to -150°, across the right edge onto the left.
  edge: (t) => latitude(0, 150 + 60 * t),
  // Along 60° above the horizon from yaw 120° to -120°, across the edges too.
  above: (t) => latitude(60, 120 + 120 * t),
  below: (t) => latitude(-60, 120 + 120 * t),
  // From 45° above the horizon at yaw 0°, over the point straight overhead, to 45° at yaw 180°.
  overhead: (t) => {
    const a = (45 + 90 * t) * RAD;
    return { centre: [0, Math.sin(a), Math.cos(a)], up: [0, Math.cos(a), -Math.sin(a)] };
  },
  // From 45° below the horizon at yaw 0°, under the point straight underfoot, to 45° below at yaw 180°.
  underfoot: (t) => {
    const a = (45 + 90 * t) * RAD;
    return { centre: [0, -Math.sin(a), Math.cos(a)], up: [0, Math.cos(a), Math.sin(a)] };
  },
};

function latitude(pitchDeg, yawDeg) {
  const centre = direction(yawDeg, pitchDeg);
  return { centre, up: direction(yawDeg, pitchDeg + 90) };
}

/**
 * `count` grey frames from `frameAt(n)`, encoded as H.264 (or `codec`) at `fps`, `width × height`,
 * then scaled to `outWidth × outHeight` where given.
 */
export function encode(
  file,
  width,
  height,
  fps,
  count,
  frameAt,
  { crf = 24, codec = 'libx264', outWidth, outHeight } = {},
) {
  const raw = path.join(fs.mkdtempSync(path.join(path.dirname(file), '.frames-')), 'frames.raw');
  try {
    const out = fs.openSync(raw, 'w');
    for (let n = 0; n < count; n++) fs.writeSync(out, frameAt(n));
    fs.closeSync(out);
    const codecArgs =
      codec === 'libx265'
        ? ['-c:v', 'libx265', '-tag:v', 'hvc1', '-preset', 'fast', '-crf', `${crf}`, '-x265-params', 'log-level=error']
        : ['-c:v', 'libx264', '-profile:v', 'high', '-preset', 'slow', '-crf', `${crf}`];
    const scaled = outWidth ? `scale=${outWidth}:${outHeight}:flags=lanczos,` : '';
    ffmpeg(
      ...['-f', 'rawvideo', '-pix_fmt', 'gray', '-s', `${width}x${height}`, '-r', `${fps}`, '-i', raw],
      ...['-vf', `${scaled}format=yuv420p`, ...codecArgs, '-g', `${fps}`, '-an', '-movflags', '+faststart'],
      file,
    );
  } finally {
    fs.rmSync(path.dirname(raw), { recursive: true, force: true });
  }
}
