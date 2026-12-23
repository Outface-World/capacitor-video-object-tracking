// `npm run fixtures:cover`: makes the cover clips again with ffmpeg, which must be on the PATH.
// Each is 8 s of 1280 × 720 at 30 frames a second over a dark textured background that stands
// still. A cut-out of side-chair.jpg, 200 × 330, moves 6 px to the right each frame along the top
// of the frame, passes behind a striped panel that hangs from the top edge, comes out on the other
// side and stops short of the right edge.
// cover.mp4 holds only that. cover-pair.mp4 also holds a cut-out of armchair.jpg, the same size,
// standing still below the panel in view the whole time: a second chair that looks different.
// cover.json and cover-pair.json give, for each frame, the side chair's box as fractions of the
// frame and whether the panel hides it entirely; cover-pair.json also gives the armchair's box.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'cover-'));

const WIDTH = 1280;
const HEIGHT = 720;
const FPS = 30;
const FRAMES = 240;
// The chairs and the floor round them in the photographs, and their size in the clip.
const SIDE_CROP = { x: 110, y: 30, width: 740, height: 1220 };
const ARM_CROP = { x: 140, y: 70, width: 720, height: 1180 };
const CUT = { width: 200, height: 330 };
const START = { x: 20, y: 20 };
const STEP = 6;
const STOP_X = 1060;
const PANEL = { x: 634, y: 0, width: 400, height: 380 };
const ARMCHAIR = { x: 700, y: 380 };

function ffmpeg(...args) {
  const { status, stderr } = spawnSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y', ...args], {
    encoding: 'utf8',
  });
  if (status !== 0) throw new Error(`ffmpeg failed: ${stderr || 'is it on the PATH?'}`);
}

const encode = ['-c:v', 'libx264', '-profile:v', 'high', '-preset', 'slow', '-crf', '26', '-g', '30', '-an'];

/** The side chair's left edge in frame `n`. */
const sideX = (n) => Math.min(START.x + STEP * n, STOP_X);

const box = (x, y) => ({ x: x / WIDTH, y: y / HEIGHT, width: CUT.width / WIDTH, height: CUT.height / HEIGHT });

try {
  const background = path.join(work, 'background.png');
  const lum = '44+20*sin(X/37)*sin(Y/29)+12*sin((X+2*Y)/13)';
  const channel = (weight) => `clip(${weight}*(${lum}),0,255)`;
  ffmpeg(
    ...['-f', 'lavfi', '-i', `nullsrc=s=${WIDTH}x${HEIGHT},format=rgb24`],
    ...['-vf', `geq=r='${channel(0.8)}':g='${channel(1)}':b='${channel(0.9)}'`, '-frames:v', '1', background],
  );
  const panel = path.join(work, 'panel.png');
  const stripe = 'if(lt(mod(X+Y,48),24),1,0)';
  ffmpeg(
    ...['-f', 'lavfi', '-i', `nullsrc=s=${PANEL.width}x${PANEL.height},format=rgb24`],
    ...['-vf', `geq=r='70+40*${stripe}':g='90+50*${stripe}':b='130+60*${stripe}'`, '-frames:v', '1', panel],
  );
  const cut = (crop) => `crop=${crop.width}:${crop.height}:${crop.x}:${crop.y},scale=${CUT.width}:${CUT.height}`;
  const moving = `x='min(${START.x}+${STEP}*n,${STOP_X})':y=${START.y}:eval=frame`;
  const panelAt = `x=${PANEL.x}:y=${PANEL.y}`;
  const loop = (file) => ['-loop', '1', '-framerate', `${FPS}`, '-i', file];
  const out = ['-frames:v', `${FRAMES}`, '-r', `${FPS}`, ...encode, '-movflags', '+faststart'];
  ffmpeg(
    ...loop(background),
    ...loop(path.join(here, 'side-chair.jpg')),
    ...loop(panel),
    '-filter_complex',
    `[1]${cut(SIDE_CROP)}[side];[0][side]overlay=${moving}[a];[a][2]overlay=${panelAt},format=yuv420p`,
    ...out,
    path.join(here, 'cover.mp4'),
  );
  ffmpeg(
    ...loop(background),
    ...loop(path.join(here, 'side-chair.jpg')),
    ...loop(panel),
    ...loop(path.join(here, 'armchair.jpg')),
    '-filter_complex',
    `[1]${cut(SIDE_CROP)}[side];[3]${cut(ARM_CROP)}[arm];[0][arm]overlay=x=${ARMCHAIR.x}:y=${ARMCHAIR.y}[b];` +
      `[b][side]overlay=${moving}[a];[a][2]overlay=${panelAt},format=yuv420p`,
    ...out,
    path.join(here, 'cover-pair.mp4'),
  );

  const frames = [];
  for (let n = 0; n < FRAMES; n++) {
    const x = sideX(n);
    const hidden =
      x >= PANEL.x && x + CUT.width <= PANEL.x + PANEL.width && START.y + CUT.height <= PANEL.y + PANEL.height;
    frames.push({ timeMs: Math.round((n * 1000) / FPS), box: box(x, START.y), hidden });
  }
  const about = (pair) =>
    `Where the cut-out of side-chair.jpg is in each frame of ${pair ? 'cover-pair.mp4' : 'cover.mp4'}, as fractions ` +
    'of the frame (1280 × 720), and whether the panel hides all of it. A detector names it chair.' +
    (pair ? ' `second` is the cut-out of armchair.jpg, which stands still and is never hidden.' : '') +
    ' Made by make-cover-clips.mjs.';
  const common = { label: 'chair', width: WIDTH, height: HEIGHT, panel: box(PANEL.x, PANEL.y) };
  common.panel.width = PANEL.width / WIDTH;
  common.panel.height = PANEL.height / HEIGHT;
  fs.writeFileSync(
    path.join(here, 'cover.json'),
    JSON.stringify({ about: about(false), ...common, frames }, null, 2) + '\n',
  );
  fs.writeFileSync(
    path.join(here, 'cover-pair.json'),
    JSON.stringify({ about: about(true), ...common, second: box(ARMCHAIR.x, ARMCHAIR.y), frames }, null, 2) + '\n',
  );
  console.log('wrote cover.mp4, cover-pair.mp4, cover.json and cover-pair.json');
} finally {
  fs.rmSync(work, { recursive: true, force: true });
}
