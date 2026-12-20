import { WebPlugin } from '@capacitor/core';

import type {
  AvailableResult,
  BenchmarkResult,
  DetectResult,
  DeviceInfo,
  LoadedModel,
  TrackJob,
  TrackResult,
  VideoObjectTrackingPlugin,
} from './definitions';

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

  async loadModel(): Promise<LoadedModel> {
    throw this.unavailable('Detection is not available on the web.');
  }

  async unloadModel(): Promise<void> {
    throw this.unavailable('Detection is not available on the web.');
  }

  async detect(): Promise<DetectResult> {
    throw this.unavailable('Detection is not available on the web.');
  }

  async deviceInfo(): Promise<DeviceInfo> {
    throw this.unavailable('Device checks are not available on the web.');
  }

  async benchmark(): Promise<BenchmarkResult> {
    throw this.unavailable('Detection is not available on the web.');
  }
}
