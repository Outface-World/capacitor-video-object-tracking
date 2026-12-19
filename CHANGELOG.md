# Changelog

Every release is listed here, newest first. Versions follow [semantic versioning](https://semver.org/).

## 0.1.0 (unreleased)

- `track()` follows a box or up to three points through a video file on the device, both ways from
  a start frame, and returns a job id at once.
- A track runs as a background job with `trackProgress` events, `getJob()` and `cancel()`. Tracks
  run one at a time; later ones queue.
- With `stream`, a running track sends its rows in `trackRows` events, forwards from the start
  frame first.
- `isAvailable()` is false on the web, where `track()`, `getJob()` and `cancel()` are refused as `UNAVAILABLE`.
- Capacitor 7 and 8, Android 7.0 (API 24) and iOS 15, with Swift Package Manager and CocoaPods.
- An example app that draws a streamed track over the playing video.
