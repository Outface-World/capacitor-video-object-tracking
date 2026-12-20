import XCTest
@testable import VideoObjectTrackingCore

/// The README's 360° measurements, on the clip `npm run fixtures:sphere -- --measure` makes.
/// Skipped unless `MEASURE_VIDEO` names it; on a simulator, set `TEST_RUNNER_MEASURE_VIDEO` for
/// `xcodebuild` (CONTRIBUTING.md, "Measurements"). The times are printed.
final class SphereMeasureTests: XCTestCase {
    private let caches = FileManager.default.temporaryDirectory.appendingPathComponent("sphere-measure-\(UUID().uuidString)")
    private lazy var models = Models(caches: caches)

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: caches)
    }

    private static func video() throws -> String {
        guard let path = ProcessInfo.processInfo.environment["MEASURE_VIDEO"],
              FileManager.default.isReadableFile(atPath: path) else {
            throw XCTSkip("MEASURE_VIDEO names the 5.7K clip")
        }
        return path
    }

    private static func shownSize(_ video: String) -> (Int, Int)? {
        VideoFrames.shownSize(TrackRequest.fileURL(video))
    }

    /// 30 s from the first frame, with a box round the card, which starts at the middle of the frame.
    func testTracksThirtySecondsWithABox() throws {
        let video = try Self.video()
        let request = try TrackRequest(["video": video, "startTimeMs": 0, "projection": "equirectangular",
                                        "range": ["startMs": 0, "endMs": 30000],
                                        "box": ["x": 0.46, "y": 0.417, "width": 0.08, "height": 0.166]],
                                       durationMs: { VideoFrames.durationMs(TrackRequest.fileURL($0)) },
                                       shownSize: Self.shownSize)
        let url = TrackRequest.fileURL(video)
        let began = Date()
        let rows = try TrackRun(open: { try VideoFrames(url: url, shortSide: VideoFrames.sphereShortSide) }, subject: request.subject,
                                seedUs: request.startTimeUs, startUs: request.rangeStartUs, endUs: request.rangeEndUs,
                                sphere: true).run(TrackRun.Listener()).rows
        let lost = rows.filter { !$0.anyTracked }.count
        print("SphereMeasureTests track: \(rows.count) rows, \(lost) lost, in \(Date().timeIntervalSince(began) * 1000) ms")
    }

    func testDetectsOneFrame() throws {
        let video = try Self.video()
        let root = try ModelRunTests.root()
        let file = root.appendingPathComponent("models/ios/yolox_nano.mlpackage")
        guard FileManager.default.fileExists(atPath: file.path) else {
            throw XCTSkip("npm run models:fetch puts the test model in models/ios")
        }
        let loaded = try models.load(try LoadRequest(["path": "models/ios/yolox_nano.mlpackage"]), bundle: root)
        let request = try DetectRequest(["modelId": loaded.id, "video": video, "timeMs": 1000, "projection": "equirectangular"],
                                        labels: { _ in loaded.description.labels },
                                        durationMs: { VideoFrames.durationMs(TrackRequest.fileURL($0)) },
                                        shownSize: Self.shownSize)
        let began = Date()
        let result = try models.detect(loaded, request)
        print("SphereMeasureTests detect: \(result["detections"] ?? []) in \(Date().timeIntervalSince(began) * 1000) ms")
    }
}
