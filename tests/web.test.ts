import { describe, expect, it } from 'vitest';

import { VideoObjectTrackingWeb } from '../src/web';

describe('the web', () => {
  const web = new VideoObjectTrackingWeb();

  it('is not available', async () => {
    expect(await web.isAvailable()).toEqual({ available: false });
  });

  it('refuses every other method as unavailable', async () => {
    for (const call of [() => web.track(), () => web.getJob(), () => web.cancel()]) {
      await expect(call()).rejects.toMatchObject({ code: 'UNAVAILABLE' });
    }
  });
});
