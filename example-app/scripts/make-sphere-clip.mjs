// `npm run clip:sphere`: makes src/assets/sphere.mp4 again with ffmpeg, which must be on the PATH.
// The clip is 12 s of a stitched equirectangular video, 1440 × 720 at 30 frames a second: the chair
// card of the plugin's sphere test clips going once round the meridian of yaw 0° and 180°, up over
// the point overhead, across the left and right edges at the back, and under the point underfoot.
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { backgroundPicture, card, chair, encode, frame } from '../../test-fixtures/sphere/scene.mjs';

const out = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../src/assets/sphere.mp4');
const width = 1440;
const height = 720;
const fps = 30;
const frames = 12 * fps;
const texture = chair(240);
const ground = backgroundPicture(width, height);

encode(out, width, height, fps, frames, (n) => {
  const a = (2 * Math.PI * n) / frames;
  return frame(ground, width, height, card([0, Math.sin(a), Math.cos(a)], [0, Math.cos(a), -Math.sin(a)], texture), texture);
});
console.log(`wrote ${out}`);
