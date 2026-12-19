// `npm run fixtures:object`: makes the object clips again with ffmpeg, which must be on the PATH.
// object.mp4 is 3 s of 1920 × 1080 at 30 frames a second: a cut-out of side-chair.jpg, 328 × 540,
// that moves 12 px to the right each frame over a dark textured background that stands still.
// object-turned.mp4 holds the same frames stored turned a quarter anticlockwise (1080 × 1920),
// with a rotation flag that shows them a quarter clockwise, so it plays as object.mp4 does.
// positions.json gives the cut-out's box in each frame, as fractions of the frame as shown.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'object-'));

const WIDTH = 1920;
const HEIGHT = 1080;
const FPS = 30;
const FRAMES = 90;
// The chair and the floor round it in the photograph, and its size in the clip.
const CROP = { x: 110, y: 30, width: 740, height: 1220 };
const CUT = { width: 328, height: 540 };
const START = { x: 200, y: 270 };
const STEP = 12;

function ffmpeg(...args) {
  const { status, stderr } = spawnSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y', ...args], {
    encoding: 'utf8',
  });
  if (status !== 0) throw new Error(`ffmpeg failed: ${stderr || 'is it on the PATH?'}`);
}

const encode = ['-c:v', 'libx264', '-profile:v', 'high', '-preset', 'slow', '-crf', '26', '-g', '30', '-an'];

try {
  const background = path.join(work, 'background.png');
  const lum = '44+20*sin(X/37)*sin(Y/29)+12*sin((X+2*Y)/13)';
  const channel = (weight) => `clip(${weight}*(${lum}),0,255)`;
  ffmpeg(
    ...['-f', 'lavfi', '-i', `nullsrc=s=${WIDTH}x${HEIGHT},format=rgb24`],
    ...['-vf', `geq=r='${channel(0.8)}':g='${channel(1)}':b='${channel(0.9)}'`, '-frames:v', '1', background],
  );
  const cut = `crop=${CROP.width}:${CROP.height}:${CROP.x}:${CROP.y},scale=${CUT.width}:${CUT.height}`;
  const landscape = path.join(here, 'object.mp4');
  ffmpeg(
    ...['-loop', '1', '-framerate', `${FPS}`, '-i', background],
    ...['-loop', '1', '-framerate', `${FPS}`, '-i', path.join(here, 'side-chair.jpg')],
    '-filter_complex',
    `[1]${cut}[cut];[0][cut]overlay=x='${START.x}+${STEP}*n':y=${START.y}:eval=frame,format=yuv420p`,
    ...['-frames:v', `${FRAMES}`, '-r', `${FPS}`, ...encode, '-movflags', '+faststart'],
    landscape,
  );
  // Turned a quarter anticlockwise and flagged to be shown a quarter clockwise.
  const turned = path.join(work, 'turned.mp4');
  ffmpeg('-i', landscape, '-vf', 'transpose=2', ...encode, turned);
  ffmpeg(
    '-display_rotation',
    '-90',
    '-i',
    turned,
    '-c',
    'copy',
    '-movflags',
    '+faststart',
    path.join(here, 'object-turned.mp4'),
  );

  const frames = [];
  for (let n = 0; n < FRAMES; n++) {
    frames.push({
      timeMs: Math.round((n * 1000) / FPS),
      box: {
        x: (START.x + STEP * n) / WIDTH,
        y: START.y / HEIGHT,
        width: CUT.width / WIDTH,
        height: CUT.height / HEIGHT,
      },
    });
  }
  const about =
    'Where the cut-out of side-chair.jpg is in each frame of object.mp4 and object-turned.mp4, as fractions ' +
    'of the frame as shown (1920 × 1080). A detector names it chair. Made by make-clips.mjs.';
  fs.writeFileSync(
    path.join(here, 'positions.json'),
    JSON.stringify({ about, label: 'chair', width: WIDTH, height: HEIGHT, frames }, null, 2) + '\n',
  );
  console.log(`wrote ${landscape}, object-turned.mp4 and positions.json`);
} finally {
  fs.rmSync(work, { recursive: true, force: true });
}
