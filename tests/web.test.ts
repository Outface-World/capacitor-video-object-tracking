import { describe, expect, it } from 'vitest';

import { VideoObjectTrackingWeb } from '../src/web';

describe('the web', () => {
  const web = new VideoObjectTrackingWeb();

  it('is not available', async () => {
    expect(await web.isAvailable()).toEqual({ available: false });
  });

  it('refuses every other method as unavailable', async () => {
    const calls = [
      () => web.track(),
      () => web.getJob(),
      () => web.cancel(),
      () => web.loadModel(),
      () => web.unloadModel(),
      () => web.detect(),
      () => web.deviceInfo(),
      () => web.benchmark(),
    ];
    for (const call of calls) {
      await expect(call()).rejects.toMatchObject({ code: 'UNAVAILABLE' });
    }
  });
});
