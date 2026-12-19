# Contributing

## Setup

1. Clone the repository and run `npm install`.
2. Android: JDK 21 (`JAVA_HOME`) and the Android SDK (`ANDROID_HOME`).
3. iOS: macOS with Xcode. Capacitor 8's binaries need Xcode 26; Capacitor 7's build with Xcode 16.
4. SwiftLint on the `PATH` (`brew install swiftlint`) for `npm run lint`.

## Layout

| Path | Holds |
|---|---|
| `src/definitions.ts` | The public API and its doc comments. `npm run docgen` writes the README's API section from them |
| `src/index.ts`, `src/web.ts` | Plugin registration and the web stub |
| `android/src/main/` | The Android implementation (Java): the tracker, the `MediaCodec` frame reader, and the WorkManager jobs |
| `ios/Sources/VideoObjectTrackingCore/` | The iOS tracker, the `AVAssetReader` frame reader and the job queue. No Capacitor import |
| `ios/Sources/VideoObjectTrackingPlugin/` | The Capacitor bridge over the core |
| `ios/CoreTests/` | A Swift package of symlinks that builds the core and its tests without Capacitor |
| `test-vectors/refusals.json` | The options `track()` refuses and the code for each. All three unit suites read it |
| `example-app/` | A Capacitor app that draws a streamed track over the playing video |
| `scripts/` | `build-in-app.mjs` and `test-ios-simulator.mjs` |
| `docs/how-it-works.md` | How the tracker, a run and the jobs work on each platform, and why |

Both platforms hold the same tracker, and `docs/how-it-works.md` describes it. A code comment
holds a constraint in one to three lines; how the tracker works and why goes on that page. A change
to how a subject is followed, sampled or lost is made on both, with the same test on each side
(`TrackRunTest.java` and `TrackRunTests.swift`, `KnownMotionTest.java` and
`KnownMotionTests.swift`).

## Commands

| Command | Does |
|---|---|
| `npm run build` | `docgen`, `tsc`, `rollup` |
| `npm run lint` / `npm run fmt` | ESLint, Prettier (TypeScript and Java) and SwiftLint; `fmt` fixes what it can |
| `npm run typecheck` | `tsc --noEmit` over the source and over the tests |
| `npm test` | Vitest: the web stub, the refusal table and the package's declared versions and permissions |
| `npm run test:android` | JUnit on the JVM: the tracker on generated frames, the run, the job files, the order of a job's events, a run's standing and the refusals |
| `npm run test:ios` | XCTest on the Mac (`swift test`): the same suites in Swift, plus the frame reader on generated video files |
| `npm run verify` | Builds each platform: `verify:ios` (`xcodebuild`), `verify:android` (`./gradlew clean build test`), `verify:web` |
| `npm run test:android:device` | The instrumented tests on a connected device or emulator: generated video files through `MediaCodec`, and jobs through WorkManager |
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
- No test and no part of the plugin makes a network request.

## The example app

```shell
npm run build
cd example-app
npm install
npm run sync
npx cap run android   # or: npx cap run ios
```

`example-app/README.md` says what the app shows. Its generated clip is committed;
`npm run clip` in `example-app/` makes it again with `ffmpeg`.

## Measurements

The README's Measurements table is filled from the example app: use the generated clip, start a
track with a box and then with three points, and write down the time the app shows. Name the
device, the OS version and the build. Measure a release build where the device runs one
(`npx cap run ios --configuration Release`): a debug build on iOS is many times slower. A row
nobody has measured says `not measured`.

## The workflows

- `ci.yml` runs on every pull request and on `main`, on GitHub's runners. `Checks` (macOS) builds,
  lints, typechecks, runs Vitest, JUnit and XCTest, and runs `npm run verify`. The `Capacitor 7 app` and
  `Capacitor 8 app` jobs run `npm run test:app` for Android (Linux) and for iOS with Swift Package
  Manager and with CocoaPods (macOS). `Workflow checks` runs zizmor and actionlint. `Verify` passes
  when every other job has.
- `release.yml` publishes to npm when a GitHub release is published, and at no other time.
- Actions are pinned to commit SHAs. Dependabot offers their updates weekly.

## Releasing

1. Set the version in `package.json` and date its entry in `CHANGELOG.md` (`## X.Y.Z (YYYY-MM-DD)`).
2. Merge to `main`.
3. Publish a GitHub release tagged `vX.Y.Z` on that commit. `release.yml` checks the tag, the
   version and the changelog, runs ESLint and Prettier (not SwiftLint), the typecheck, Vitest,
   the build, JUnit, XCTest and the iOS build, and runs `npm publish`. A release marked
   pre-release is published under the `next` dist-tag.
4. Running `Release` by hand does the same checks less the tag and ends in
   `npm publish --dry-run`.

One-time npm setup: the package's trusted publisher on npmjs.com names this repository and
`release.yml`. `npm publish --provenance` needs the repository to be public.
