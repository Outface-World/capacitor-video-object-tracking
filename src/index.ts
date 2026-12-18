import { registerPlugin } from '@capacitor/core';

import type { VideoObjectTrackingPlugin } from './definitions';

const VideoObjectTracking = registerPlugin<VideoObjectTrackingPlugin>('VideoObjectTracking', {
  web: () => import('./web').then((m) => new m.VideoObjectTrackingWeb()),
});

export * from './definitions';
export { VideoObjectTracking };
