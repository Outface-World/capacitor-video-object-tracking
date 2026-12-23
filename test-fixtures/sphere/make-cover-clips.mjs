// `npm run fixtures:sphere-cover`: makes the equirectangular cover clips again with ffmpeg, which
// must be on the PATH. Each is 241 frames (8 s) of 1280 × 640 at 30 frames a second, in colour,
// drawn as scene.mjs draws the sphere: the chair of ../object/side-chair.jpg on a card 30° high
// moves along the horizon from yaw 70° to yaw -130°, 20° a second, across the right edge onto the
// left. On the way it passes behind a striped panel, 50° wide and 44° high, centred at yaw 145°,
// whose far side is 10° short of the edge, so the chair comes out from behind it across the edge.
//
// - edge-cover.mp4 holds only that.
// - edge-cover-pair.mp4 also holds the armchair of ../object/armchair.jpg on a card of the same height,
//   standing still at yaw 180° and 48° below the horizon, across the edges and in view the whole
//   time: a second chair that looks different.
//
// Beside each, <name>.json gives the side chair's true direction, size and box in every frame, as
// make-clips.mjs does, and whether the panel hides all of it (`hidden`) or none of it (`clear`).
// edge-cover-pair.json also gives the armchair's.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { backgroundPicture as greyPicture, card, cardBox, direction, ffmpeg, yawPitch } from './scene.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const WIDTH = 1280;
const HEIGHT = 640;
const FPS = 30;
const FRAMES = 241;
const RAD = Math.PI / 180;
/** The chairs and the floor round them in the photographs, as ../object/make-cover-clips.mjs crops them. */
const SIDE_CROP = { x: 110, y: 30, width: 740, height: 1220 };
const ARM_CROP = { x: 140, y: 70, width: 720, height: 1180 };
const TEXTURE_WIDTH = 240;
const PATH = { fromYaw: 70, degreesPerSecond: 20 };
const PANEL = { yaw: 145, pitch: 0, widthDeg: 50, heightDeg: 44 };
const ARMCHAIR = { yaw: 180, pitch: -48 };

const dot = (a, b) => a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
const scale = (a, s) => [a[0] * s, a[1] * s, a[2] * s];
const add = (a, b) => [a[0] + b[0], a[1] + b[1], a[2] + b[2]];
const unit = (a) => scale(a, 1 / Math.hypot(a[0], a[1], a[2]));
const round = (value, digits) => Number(value.toFixed(digits));

/** A photograph's crop as RGB bytes, `width` pixels wide. */
function picture(file, crop, width) {
  const height = Math.round((width * crop.height) / crop.width);
  const work = fs.mkdtempSync(path.join(os.tmpdir(), 'sphere-cover-'));
  try {
    const raw = path.join(work, 'picture.raw');
    ffmpeg(
      '-i',
      path.join(here, '../object', file),
      '-vf',
      `crop=${crop.width}:${crop.height}:${crop.x}:${crop.y},scale=${width}:${height}:flags=area,format=rgb24`,
      ...['-f', 'rawvideo', raw],
    );
    return { width, height, pixels: fs.readFileSync(raw) };
  } finally {
    fs.rmSync(work, { recursive: true, force: true });
  }
}

/** A card standing upright at `yawDeg`, `pitchDeg`, as scene.mjs places one along a latitude. */
function upright(yawDeg, pitchDeg, texture) {
  return card(direction(yawDeg, pitchDeg), direction(yawDeg, pitchDeg + 90), texture);
}

/** Where `d` meets card `k`'s plane, `[s, t]` from -1 to 1 across it; null where it misses the card. */
function onCard(k, d) {
  const along = dot(d, k.c);
  if (along <= 0) return null;
  const s = dot(d, k.r) / along / k.halfWidth;
  const t = dot(d, k.u) / along / k.halfHeight;
  return Math.abs(s) <= 1 && Math.abs(t) <= 1 ? [s, t] : null;
}

/** The picture's colour at `[s, t]` on its card, bilinear. */
function colourAt(texture, [s, t]) {
  const tx = Math.min(texture.width - 1.001, Math.max(0, ((s + 1) / 2) * texture.width - 0.5));
  const ty = Math.min(texture.height - 1.001, Math.max(0, ((1 - t) / 2) * texture.height - 0.5));
  const x0 = Math.floor(tx);
  const y0 = Math.floor(ty);
  const fx = tx - x0;
  const fy = ty - y0;
  const p = texture.pixels;
  const w = texture.width;
  const out = [0, 0, 0];
  for (let c = 0; c < 3; c++) {
    const at = (x, y) => p[3 * (y * w + x) + c];
    const top = at(x0, y0) * (1 - fx) + at(x0 + 1, y0) * fx;
    const bottom = at(x0, y0 + 1) * (1 - fx) + at(x0 + 1, y0 + 1) * fx;
    out[c] = top * (1 - fy) + bottom * fy;
  }
  return out;
}

/** The panel's stripes at `[s, t]`, in blue, as ../object/make-cover-clips.mjs draws its panel. */
function panelAt([s, t]) {
  const stripe = Math.floor(((s * PANEL.widthDeg + t * PANEL.heightDeg) / 2.4 + 1000) % 2) === 0 ? 1 : 0;
  return [70 + 40 * stripe, 90 + 50 * stripe, 130 + 60 * stripe];
}

/** The background as one picture: scene.mjs's grey, tinted as ../object/make-cover-clips.mjs tints its. */
function backgroundPicture(grey) {
  const out = new Uint8Array(3 * WIDTH * HEIGHT);
  for (let i = 0; i < WIDTH * HEIGHT; i++) {
    out[3 * i] = Math.round(0.8 * grey[i]);
    out[3 * i + 1] = grey[i];
    out[3 * i + 2] = Math.round(0.9 * grey[i]);
  }
  return out;
}

/** The direction of the point `(x, y)` of the frame, in pixels from its top left corner. */
function at(x, y) {
  return direction((x / WIDTH) * 360 - 180, 90 - (y / HEIGHT) * 180);
}

/** Every direction round card `k`'s edge, as scene.mjs's cardBox walks it. */
function outline(k) {
  const out = [];
  const n = 64;
  for (let i = 0; i <= n; i++) {
    const a = -1 + (2 * i) / n;
    for (const [s, t] of [
      [a, -1],
      [a, 1],
      [-1, a],
      [1, a],
    ]) {
      out.push(unit(add(k.c, add(scale(k.r, s * k.halfWidth), scale(k.u, t * k.halfHeight)))));
    }
  }
  return out;
}

/**
 * One frame: each pixel the cards or the panel can reach sampled 3 × 3, the panel in front, the
 * side chair behind it and the armchair behind both. `ground` is the rest.
 */
function frame(ground, layers, background) {
  const out = Uint8Array.from(ground);
  const sample = (d) => {
    for (const { k, colour } of layers) {
      const st = onCard(k, d);
      if (st) return colour(st);
    }
    return null;
  };
  for (const { k } of layers) {
    const { pitch } = yawPitch(k.c);
    const half = k.sizeDeg / 2 + 1;
    const top = Math.max(0, Math.floor(((90 - Math.min(90, pitch + half)) / 180) * HEIGHT) - 1);
    const bottom = Math.min(HEIGHT - 1, Math.ceil(((90 - Math.max(-90, pitch - half)) / 180) * HEIGHT) + 1);
    const reach = Math.cos((k.sizeDeg / 2) * RAD + ((2 * 180) / HEIGHT) * RAD);
    for (let y = top; y <= bottom; y++) {
      for (let x = 0; x < WIDTH; x++) {
        if (dot(at(x + 0.5, y + 0.5), k.c) < reach) continue;
        const sum = [0, 0, 0];
        for (let j = 0; j < 3; j++) {
          for (let i = 0; i < 3; i++) {
            const d = at(x + (i + 0.5) / 3, y + (j + 0.5) / 3);
            const rgb = sample(d) ?? background(d);
            sum[0] += rgb[0];
            sum[1] += rgb[1];
            sum[2] += rgb[2];
          }
        }
        for (let c = 0; c < 3; c++) out[3 * (y * WIDTH + x) + c] = Math.max(0, Math.min(255, Math.round(sum[c] / 9)));
      }
    }
  }
  return out;
}

function truth(k) {
  const { yaw, pitch } = yawPitch(k.c);
  const box = cardBox(k);
  return {
    yaw: round(yaw, 4),
    pitch: round(pitch, 4),
    sizeDeg: round(k.sizeDeg, 4),
    box: { x: round(box.x, 6), y: round(box.y, 6), width: round(box.width, 6), height: round(box.height, 6) },
  };
}

function encode(file, frames) {
  const work = fs.mkdtempSync(path.join(os.tmpdir(), 'sphere-cover-'));
  try {
    const raw = path.join(work, 'frames.raw');
    const out = fs.openSync(raw, 'w');
    for (const f of frames) fs.writeSync(out, f);
    fs.closeSync(out);
    ffmpeg(
      ...['-f', 'rawvideo', '-pix_fmt', 'rgb24', '-s', `${WIDTH}x${HEIGHT}`, '-r', `${FPS}`, '-i', raw],
      ...['-vf', 'format=yuv420p', '-c:v', 'libx264', '-profile:v', 'high', '-preset', 'slow', '-crf', '24'],
      ...['-g', `${FPS}`, '-an', '-movflags', '+faststart', file],
    );
  } finally {
    fs.rmSync(work, { recursive: true, force: true });
  }
}

const ground = backgroundPicture(greyPicture(WIDTH, HEIGHT));
const background = (d) => {
  const x = Math.min(WIDTH - 1, Math.max(0, Math.floor(((yawPitch(d).yaw + 180) / 360) * WIDTH)));
  const y = Math.min(HEIGHT - 1, Math.max(0, Math.floor(((90 - yawPitch(d).pitch) / 180) * HEIGHT)));
  const i = 3 * (y * WIDTH + x);
  return [ground[i], ground[i + 1], ground[i + 2]];
};
const side = picture('side-chair.jpg', SIDE_CROP, TEXTURE_WIDTH);
const arm = picture('armchair.jpg', ARM_CROP, TEXTURE_WIDTH);
const panelCard = (() => {
  const halfHeight = Math.tan((PANEL.heightDeg / 2) * RAD);
  const halfWidth = Math.tan((PANEL.widthDeg / 2) * RAD);
  const k = upright(PANEL.yaw, PANEL.pitch, { width: 1, height: 1 });
  return { ...k, halfWidth, halfHeight, sizeDeg: (2 * Math.atan(Math.hypot(halfWidth, halfHeight))) / RAD };
})();
const panel = { k: panelCard, colour: panelAt };
const armchair = { k: upright(ARMCHAIR.yaw, ARMCHAIR.pitch, arm), colour: (st) => colourAt(arm, st) };

for (const pair of [false, true]) {
  const name = pair ? 'edge-cover-pair' : 'edge-cover';
  const frames = [];
  const rows = [];
  for (let n = 0; n < FRAMES; n++) {
    const yaw = PATH.fromYaw + (PATH.degreesPerSecond * n) / FPS;
    const chair = { k: upright(yaw, 0, side), colour: (st) => colourAt(side, st) };
    const layers = pair ? [panel, chair, armchair] : [panel, chair];
    frames.push(frame(ground, layers, background));
    const covered = outline(chair.k).map((d) => onCard(panelCard, d) !== null);
    rows.push({
      timeMs: round((n * 1000) / FPS, 3),
      ...truth(chair.k),
      hidden: covered.every(Boolean),
      clear: !covered.some(Boolean),
    });
  }
  encode(path.join(here, `${name}.mp4`), frames);
  const about =
    `Where the side chair card is in each frame of ${name}.mp4 (${WIDTH} × ${HEIGHT}, equirectangular), as ` +
    'make-clips.mjs gives it for its clips, and whether the panel hides all of it (`hidden`) or none of it ' +
    '(`clear`). A detector names it chair.' +
    (pair ? ' `second` is the armchair card, which stands still and is never hidden.' : '') +
    ' Made by make-cover-clips.mjs.';
  const json = { about, label: 'chair', width: WIDTH, height: HEIGHT };
  if (pair) json.second = truth(armchair.k);
  json.frames = rows;
  fs.writeFileSync(path.join(here, `${name}.json`), JSON.stringify(json, null, 1) + '\n');
  console.log(`wrote ${name}.mp4 and ${name}.json`);
}
