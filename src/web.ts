import { WebPlugin } from '@capacitor/core';

import type { AvailableResult, TrackJob, TrackResult, VideoObjectTrackingPlugin } from './definitions';

export class VideoObjectTrackingWeb extends WebPlugin implements VideoObjectTrackingPlugin {
  async isAvailable(): Promise<AvailableResult> {
    return { available: false };
  }

  async track(): Promise<TrackResult> {
    throw this.unavailable('Tracking is not available on the web.');
  }

  async getJob(): Promise<TrackJob> {
    throw this.unavailable('Tracking is not available on the web.');
  }

  async cancel(): Promise<void> {
    throw this.unavailable('Tracking is not available on the web.');
  }
}
