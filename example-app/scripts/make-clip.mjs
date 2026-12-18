// `npm run clip`: makes src/assets/clip.mp4 again with ffmpeg, which must be on the PATH.
// The clip is 30 s of 1920 × 1080 at 30 frames a second: a textured card, 240 × 360, that moves
// once round an ellipse over a textured background that stands still. Both textures are functions
// of the pixel's position, so every run draws the same frames.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const out = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../src/assets/clip.mp4');
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'clip-'));

function ffmpeg(...args) {
  const { status, stderr } = spawnSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y', ...args], {
    encoding: 'utf8',
  });
  if (status !== 0) throw new Error(`ffmpeg failed: ${stderr || 'is it on the PATH?'}`);
}

/** One still picture whose brightness is `lum`, an ffmpeg expression of X and Y, tinted by `tint`. */
function still(file, size, lum, [r, g, b]) {
  const channel = (weight) => `clip(${weight}*(${lum}),0,255)`;
  const geq = `geq=r='${channel(r)}':g='${channel(g)}':b='${channel(b)}'`;
  ffmpeg('-f', 'lavfi', '-i', `nullsrc=s=${size},format=rgb24,${geq}`, '-frames:v', '1', file);
}

try {
  const background = path.join(work, 'background.png');
  const card = path.join(work, 'card.png');
  still(background, '1920x1080', '120+45*sin(X/37)*sin(Y/29)+28*sin((X+2*Y)/13)+22*sin((3*X-Y)/17)', [0.55, 1, 0.65]);
  still(card, '240x360', '50+38*mod(floor(X/30)*7+floor(Y/30)*13,5)+18*sin(X/5)*sin(Y/7)', [1, 0.72, 0.3]);
  ffmpeg(
    ...['-loop', '1', '-framerate', '30', '-i', background],
    ...['-loop', '1', '-framerate', '30', '-i', card],
    '-filter_complex',
    "[0][1]overlay=x='840+520*sin(2*PI*t/30)':y='360-260*cos(2*PI*t/30)':eval=frame,format=yuv420p",
    ...['-t', '30', '-r', '30'],
    ...['-c:v', 'libx264', '-profile:v', 'high', '-preset', 'slow', '-crf', '28', '-g', '60'],
    ...['-movflags', '+faststart', '-an'],
    out,
  );
  console.log(`wrote ${out} (${(fs.statSync(out).size / 1e6).toFixed(1)} MB)`);
} finally {
  fs.rmSync(work, { recursive: true, force: true });
}
