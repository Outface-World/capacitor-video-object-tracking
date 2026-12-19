// `npm run fixtures:sphere`: makes the equirectangular clips again with ffmpeg, which must be on
// the PATH. Each is 91 frames (3 s) of 1280 × 640 at 30 frames a second: the chair of ../object/side-chair.jpg
// on a card 30° high, drawn as a camera at the centre of the sphere sees it (scene.mjs), moving
// along one path over a background that stands still:
//
// - edge.mp4: along the horizon, across the right edge onto the left;
// - above.mp4, below.mp4: along 60° above and 60° below the horizon, across the edges too;
// - overhead.mp4, underfoot.mp4: over the point straight overhead and under the point straight
//   underfoot, from yaw 0° to yaw 180°.
//
// Beside each, <name>.json gives the card's true direction (yaw and pitch, degrees), its true
// size as an angle and its box as fractions of the frame, in every frame.
//
// `npm run fixtures:sphere -- --measure [file] [--size WxH]` makes a clip for the README's
// measurements instead: 30 s of 5760 × 2880 HEVC, or the size given, the card going round a
// meridian once every 12 s. It is written to equirectangular-<width>.mp4 in the system's temporary
// folder unless a file is named, so no commit and no test app holds it.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { PATHS, backgroundPicture, card, cardBox, chair, encode, frame, yawPitch } from './scene.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const FPS = 30;

const round = (value, digits) => Number(value.toFixed(digits));

function clips() {
  const width = 1280;
  const height = 640;
  const frames = 91;
  const texture = chair(240);
  const ground = backgroundPicture(width, height);
  for (const [name, at] of Object.entries(PATHS)) {
    const cards = [];
    for (let n = 0; n < frames; n++) {
      const { centre, up } = at(n / (frames - 1));
      cards.push(card(centre, up, texture));
    }
    encode(path.join(here, `${name}.mp4`), width, height, FPS, frames, (n) =>
      frame(ground, width, height, cards[n], texture),
    );
    const truth = cards.map((k, n) => {
      const { yaw, pitch } = yawPitch(k.c);
      const box = cardBox(k);
      return {
        timeMs: round((n * 1000) / FPS, 3),
        yaw: round(yaw, 4),
        pitch: round(pitch, 4),
        sizeDeg: round(k.sizeDeg, 4),
        box: { x: round(box.x, 6), y: round(box.y, 6), width: round(box.width, 6), height: round(box.height, 6) },
      };
    });
    const about =
      `Where the chair card is in each frame of ${name}.mp4 (${width} × ${height}, equirectangular): the direction ` +
      'of its centre (yaw 0 at the middle of the frame and positive to the right, pitch 0 at the horizon and ' +
      'positive upwards, degrees), its size as the angle across the smallest circle round that direction that ' +
      'holds it, and its box as fractions of the frame. A detector names it chair. Made by make-clips.mjs.';
    fs.writeFileSync(
      path.join(here, `${name}.json`),
      JSON.stringify({ about, label: 'chair', width, height, frames: truth }, null, 1) + '\n',
    );
    console.log(`wrote ${name}.mp4 and ${name}.json`);
  }
}

function measure(file, outWidth, outHeight) {
  const width = 1440;
  const height = 720;
  const frames = 30 * FPS;
  const texture = chair(240);
  const ground = backgroundPicture(width, height);
  encode(
    file,
    width,
    height,
    FPS,
    frames,
    (n) => {
      // Round the meridian of yaw 0° and 180°: up over the point overhead, down under the point underfoot.
      const a = ((2 * Math.PI * n) / (12 * FPS)) % (2 * Math.PI);
      const centre = [0, Math.sin(a), Math.cos(a)];
      return frame(ground, width, height, card(centre, [0, Math.cos(a), -Math.sin(a)], texture), texture);
    },
    { codec: 'libx265', crf: 26, outWidth, outHeight },
  );
  console.log(`wrote ${file}`);
}

const args = process.argv.slice(2);
const sized = args.indexOf('--size');
const [outWidth, outHeight] = sized >= 0 ? args.splice(sized, 2)[1].split('x').map(Number) : [5760, 2880];
if (!(outWidth > 0 && outHeight > 0)) throw new Error('--size is WIDTHxHEIGHT, such as 3840x1920');
if (args[0] === '--measure') {
  const named = args[1] ?? path.join(os.tmpdir(), `equirectangular-${outWidth}.mp4`);
  measure(path.resolve(named), outWidth, outHeight);
} else {
  clips();
}
