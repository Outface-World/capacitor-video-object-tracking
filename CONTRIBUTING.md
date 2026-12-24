# Contributing

## Setup

1. Clone the repository and run `npm install`.
2. Android: JDK 21 (`JAVA_HOME`) and the Android SDK (`ANDROID_HOME`).
3. iOS: macOS with Xcode. Capacitor 8's binaries need Xcode 26; Capacitor 7's build with Xcode 16.
4. SwiftLint on the `PATH` (`brew install swiftlint`) for `npm run lint`.
5. For the model tools: Python 3.12 on macOS or Linux. Their first run makes `tools/.venv`.

## Layout

| Path | Holds |
|---|---|
| `src/definitions.ts` | The public API and its doc comments. `npm run docgen` writes the README's API section from them |
| `src/index.ts`, `src/web.ts` | Plugin registration and the web stub |
| `android/src/main/` | The Android implementation (Java): the tracker, the `MediaCodec` frame reader, the WorkManager jobs, and the LiteRT models and detection |
| `ios/Sources/VideoObjectTrackingCore/` | The iOS tracker, the `AVAssetReader` frame reader, the job queue, and the Core ML models and detection. No Capacitor import |
| `ios/Sources/VideoObjectTrackingPlugin/` | The Capacitor bridge over the core |
| `ios/CoreTests/` | A Swift package of symlinks that builds the core and its tests without Capacitor |
| `test-vectors/` | Cases every platform runs: `refusals.json` (`track()`), `models.json` (`loadModel()`), `detect-refusals.json`, `yolox.json` (the decoder) and `sphere.json` (directions, views and boxes on the sphere). The JUnit and XCTest suites read them all; Vitest reads all but `sphere.json` |
| `tools/` | `models.py`, which converts YOLOX checkpoints and fetches the test model, and its pinned requirements and tests |
| `test-fixtures/object/` | The object clips for the model tests, made from one public-domain photograph by `make-clips.mjs`, and the cover clips for find-again, made from two by `make-cover-clips.mjs` |
| `test-fixtures/sphere/` | The equirectangular clips for the 360° tests, the same photograph on a card drawn over the sphere by `make-clips.mjs`, with the card's true direction in every frame, and the two cover clips by `make-cover-clips.mjs`, where the chair comes out from behind a panel across the left and right edge |
| `example-app/` | A Capacitor app that draws a streamed track over the playing video |
| `scripts/` | `build-in-app.mjs` and `test-ios-simulator.mjs` |
| `docs/how-it-works.md` | How the tracker, a run, finding a subject again, the jobs, the models, detection and 360° video work on each platform, and why |

Both platforms hold the same tracker, and `docs/how-it-works.md` describes it. A code comment
holds a constraint in one to three lines; how the tracker works and why goes on that page. A change
to how a subject is followed, sampled or lost is made on both, with the same test on each side
(`TrackRunTest.java` and `TrackRunTests.swift`, `KnownMotionTest.java` and
`KnownMotionTests.swift`, `FindAgainTest.java` and `FindAgainTests.swift`).

## Commands

| Command | Does |
|---|---|
| `npm run build` | `docgen`, `tsc`, `rollup` |
| `npm run lint` / `npm run fmt` | ESLint, Prettier (TypeScript and Java) and SwiftLint; `fmt` fixes what it can |
| `npm run typecheck` | `tsc --noEmit` over the source and over the tests |
| `npm test` | Vitest: the web stub, the shared test vectors against the API's reasons, and the package's declared versions and permissions |
| `npm run test:android` | JUnit on the JVM: the tracker on generated frames, the run, find-again with scripted detections and the likeness, the job files, the order of a job's events, a run's standing, the refusals, the model checks, letterbox, decoder and benchmark, and the 360° directions, views, following, detection, merging and find-again on generated equirectangular frames |
| `npm run test:ios` | XCTest on the Mac (`swift test`): the same suites in Swift, plus the frame reader on generated video files and the models in `models/ios/` on the object clips, the cover clips and the 360° clips, the 360° cover clips included |
| `npm run verify` | Builds each platform: `verify:ios` (`xcodebuild`), `verify:android` (`./gradlew clean build test`), `verify:web` |
| `npm run test:android:device` | The instrumented tests on a connected device or emulator: generated video files through `MediaCodec`, jobs through WorkManager, and the models in `models/android/` on the object clips and the cover clips, find-again included, and 360° following, detection and find-again on the clips in `test-fixtures/sphere/` and the example app's `sphere.mp4` |
| `npm run models:check` | Converts a stand-in model with YOLOX's tensors and no checkpoint, compares both files' output with PyTorch's (`tools/test_models.py`), and puts it in `models/` and the example app |
| `npm run models:fetch` | Downloads, checks and converts the test model into `models/` and the example app |
| `npm run models:convert -- …` | Converts a YOLOX checkpoint; the README's "Converting a model" has the options |
| `npm run fixtures:object` | Makes the object clips again from the photograph, with `ffmpeg` |
| `npm run fixtures:cover` | Makes the cover clips and their true boxes again from the two photographs, with `ffmpeg` |
| `npm run fixtures:sphere` | Makes the equirectangular clips again, with `ffmpeg`; `-- --measure [file] [--size WxH]` makes the 30 s clip for the 360° measurements instead, 5760 × 2880 unless sized |
| `npm run fixtures:sphere-cover` | Makes the equirectangular cover clips and their true boxes again from the two photographs, with `ffmpeg` |
| `npm run test:ios:simulator -- <UDID>` | The XCTest suite on a booted iOS simulator |
| `npm run test:app -- <capacitor>` | Packs the plugin, installs it in a new app made by that Capacitor's CLI and builds the app. `<capacitor>` is `7`, `8` or an exact release; `--platforms android,ios-spm,ios-cocoapods` picks the builds |

`npm run test:app` skips a build the machine cannot do and says why. Capacitor 7's CLI needs
CocoaPods to add iOS, whichever package manager the app uses.

## Tests

A change to behaviour comes with a test that fails without it.

- The tracker's tests draw their own frames: a textured subject moving a known way over a textured
  background (`KnownMotion`). They hold the tracker's centre within 2 % of the frame's width.
- The device tests and `test:ios` encode those frames as H.264 files, one of them stored turned a
  quarter with a rotation flag, and read them back through the platform's decoder.
- The Android device tests read what a worker or WorkManager records on another thread only
  through a wait (`waitFor`, `waitForWork`). To read between a stop and the stopped worker's
  next frame, a test holds that worker in the rows sink (`heldUntilTheSystemStops`). `TestVideos`
  is the test app's own `content://` video, which a test can keep from opening, one open at a
  time, and have refuse.
- A test has the system stop only a run it holds: in the rows sink, at the provider or opening
  its video. A run the test does not hold can track the clip to the end before the stop lands.
- A test that has the system stop a run it holds passes on both sides of WorkManager's wait
  for the next start. By default the stop lands before the wait is over. The runner argument
  `stopDelayMs` delays each such stop, and 12000 lands it after. Run both:

  ```shell
  cd android
  ./gradlew connectedAndroidTest
  ./gradlew connectedAndroidTest -Pandroid.testInstrumentationRunnerArguments.stopDelayMs=12000
  ```

  `npm run test:android:device -- <argument>` does not pass the argument on to Gradle. The
  delay a run used is in its logcat: "the stop of a held run is delayed".
- `StandingTest` (JUnit) holds what a run does at each place its worker takes the lock, for
  every later run that can have started meanwhile. A device test can hold a worker only at the
  provider and at the rows sink.
- A refusal is added to `test-vectors/refusals.json` first, then to `TrackRequest` on each
  platform.
- The model tests on a device and `test:ios` read the models in `models/`, which no commit holds:
  run `npm run models:check` for the stand-in and `npm run models:fetch` for the test model
  first. A test whose model is missing is skipped and says so. With the test model, the chair of
  the object clip is found once, its centre within 5 % of the frame's width, in both clips.
- Find-again's unit tests give `TrackSide` scripted detections over a generated cover scene
  (`CoverScene`), so each check, loss, search and turn-off has a known answer. The model tests
  track the cover clips with the test model and hold the path to the true boxes in
  `cover.json` and `cover-pair.json`. `FindAgainOnDeviceTest` also runs a job in a process after
  the one that took it, the model reloaded or gone, and logs how long the cover clip takes with
  find-again on and off for the README's table, as `FindAgainModelTests` does on iOS. On 360°
  video the same tests track `test-fixtures/sphere/edge-cover.mp4` and `edge-cover-pair.mp4`, whose
  chair comes out from behind the panel across the left and right edge, to the same bounds
  (`FindAgainOnDeviceTest`, `SphereFindAgainModelTests`). Each of those jobs takes 4 to 8 minutes on
  the Android phone emulator, and the device tests wait up to 20. `FindAgainOnDeviceTest` also
  checks that such a track runs as a foreground service.
- A change to how a model is checked or its output decoded is added to `test-vectors/` first,
  then made on both platforms.
- A change to the sphere's geometry is added to `test-vectors/sphere.json` first, then made on
  both platforms. The 360° tests on a device and `test:ios` track and detect on the clips of
  `test-fixtures/sphere/`, each row and detection within 3° of the card's true direction.
- No test and no part of the plugin makes a network request. Only `tools/models.py fetch`
  downloads, and it checks each download's SHA-256.

## The example app

```shell
npm run build
cd example-app
npm install
npm run sync
npx cap run android   # or: npx cap run ios
```

`example-app/README.md` says what the app shows. Its generated clips are committed;
`npm run clip` and `npm run clip:sphere` in `example-app/` make them again with `ffmpeg`.

## Measurements

The README's Measurements table is filled from the example app: use the generated clip, start a
track with a box and then with three points, and write down the time the app shows. Name the
device, the OS version and the build. Measure a release build where the device runs one
(`npx cap run ios --configuration Release`): a debug build on iOS is many times slower. A row
nobody has measured says `not measured`.

The detection table is filled from the example app with the test model: **Benchmark**, then
**Use the object clip**, pause at 1 s, **Detect**, and write down the two times the app shows.

The find-again table is filled from the model tests, which track `test-fixtures/object/cover.mp4`
from its first frame with find-again on and off: on Android
`FindAgainOnDeviceTest.howLongTheCoverClipTakesWithFindAgainOnAndOff`, its times and rows in logcat
under `FindAgainOnDeviceTest`; on iOS `FindAgainModelTests.testHowLongTheCoverClipTakesWithFindAgainOnAndOff`,
its times and rows in the test's output.

The 360° table is filled from the measurement tests, on the clips that `npm run fixtures:sphere --
--measure` (5760 × 2880) and `-- --measure --size 3840x1920` make: a box tracked over 30 s from
the first frame, and `detect()` with the test model on the frame at 1 s. The tests are skipped
unless they are given a clip.

- Android: push the clip, then run `SphereMeasureTest` with it named (its comment has the commands).
  The times are in logcat under `SphereMeasureTest`.
- iOS simulator: `xcodebuild test` in `ios/CoreTests` with
  `-only-testing:VideoObjectTrackingCoreTests/SphereMeasureTests`, `-configuration Release` and
  `ENABLE_TESTABILITY=YES`, and the clip's path in `TEST_RUNNER_MEASURE_VIDEO`. The times are in the
  test's output.

## The workflows

- `ci.yml` runs on every pull request and on `main`, on GitHub's runners. `Checks` (macOS) builds,
  lints, typechecks, runs Vitest, JUnit and XCTest, and runs `npm run verify`. The
  `Capacitor 7 app` and `Capacitor 8 app` jobs run `npm run test:app` for Android (Linux) and for iOS with Swift Package
  Manager and with CocoaPods (macOS). `Workflow checks` runs zizmor and actionlint. `Verify` passes
  when every other job has.
- `release.yml` publishes to npm when a GitHub release is published, and at no other time.
- Actions are pinned to commit SHAs. Dependabot offers their updates weekly.

## Releasing

1. Set the version in `package.json`.
2. Merge to `main`.
3. Publish a GitHub release tagged `vX.Y.Z` on that commit, its notes made with **Generate release
   notes**. The release notes are the record of what changed. `release.yml` checks the tag and the
   version, runs ESLint and Prettier (not SwiftLint, which CI runs on every pull request), the
   three unit suites and the iOS build, and runs `npm publish`. A release marked pre-release is
   published under the `next` dist-tag.
4. Running `Release` by hand does the same checks but the tag check, and ends in
   `npm publish --dry-run`.

One-time npm setup: the package's trusted publisher on npmjs.com names this repository and
`release.yml`. npm offers a trusted publisher only once the package exists, so the first publish
signs in with the repository secret `NPM_TOKEN`, a granular npm token with write access. `npm publish --provenance` needs the repository to be public.
