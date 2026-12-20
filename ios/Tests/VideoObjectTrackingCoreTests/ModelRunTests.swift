import CoreML
import XCTest
@testable import VideoObjectTrackingCore

/// Models loaded, run and timed with Core ML on the object clips, on a Mac and on a simulator. The
/// test model and the stand-in are read from `models/ios/`, where `npm run models:fetch` and
/// `npm run models:check` put them; a test whose model is missing is skipped.
final class ModelRunTests: XCTestCase {
    /// The YOLOX test model's bound on the box's centre, as a fraction of the frame's width.
    static let testModelBound = 0.05
    /// The stand-in marks 32-pixel cells of a 416 input: its boxes are a cell out at most.
    static let standInBound = 1.5 * 32 / 416
    static let timesMs: [Double] = [0, 1000, 2500]

    // XCTest makes an instance for each test, so each has its own cache.
    private let caches = FileManager.default.temporaryDirectory.appendingPathComponent("model-run-tests-\(UUID().uuidString)")
    private lazy var models = Models(caches: caches)

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: caches)
    }

    /// The repository's root, found from this file.
    static func root() throws -> URL {
        var directory = URL(fileURLWithPath: #filePath).resolvingSymlinksInPath().deletingLastPathComponent()
        while !FileManager.default.fileExists(atPath: directory.appendingPathComponent("test-fixtures/object").path) {
            guard directory.path != "/" else { throw XCTSkip("test-fixtures/object is not on this machine") }
            directory.deleteLastPathComponent()
        }
        return directory
    }

    private func model(_ name: String, how: String) throws -> URL {
        let url = try Self.root().appendingPathComponent("models/ios/\(name)")
        guard FileManager.default.fileExists(atPath: url.path) else { throw XCTSkip("\(how) puts \(name) in models/ios") }
        return url
    }

    private func load(_ options: [String: Any]) throws -> Models.Loaded {
        try models.load(try LoadRequest(options), bundle: try Self.root())
    }

    private func refusal(_ options: [String: Any]) -> String? {
        do {
            let loaded = try load(options)
            models.remove(loaded.id)
            return nil
        } catch let refusal as Refusal {
            XCTAssertFalse(refusal.message.isEmpty)
            return refusal.code
        } catch {
            XCTFail("\(error)")
            return nil
        }
    }

    /// The detections in each object clip at each of `timesMs`, with the cut-out's box in the frame used.
    private func detections(_ model: Models.Loaded) throws -> [(clip: String, timeMs: Double, found: [[String: Any]], want: [String: Double])] {
        let root = try Self.root()
        let data = try Data(contentsOf: root.appendingPathComponent("test-fixtures/object/positions.json"))
        let positions = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let frames = try XCTUnwrap(positions["frames"] as? [[String: Any]])
        var all: [(clip: String, timeMs: Double, found: [[String: Any]], want: [String: Double])] = []
        for clip in ["object.mp4", "object-turned.mp4"] {
            let video = root.appendingPathComponent("test-fixtures/object/\(clip)").path
            for timeMs in Self.timesMs {
                let request = try DetectRequest(["modelId": model.id, "video": video, "timeMs": timeMs],
                                                labels: { _ in model.description.labels }, durationMs: { _ in 3000 })
                let result = try models.detect(model, request)
                let found = try XCTUnwrap(result["detections"] as? [[String: Any]])
                let used = try XCTUnwrap(result["timeMs"] as? Double)
                print("ModelRunTests \(clip) at \(timeMs) ms, frame at \(used) ms: \(found)")
                XCTAssertLessThanOrEqual(used, timeMs + 0.5, "\(clip) at \(timeMs) ms used a frame after the time")
                XCTAssertGreaterThan(used, timeMs - 34, "\(clip) at \(timeMs) ms used a frame before the one shown")
                let want = try XCTUnwrap(frames[Int((used * 30 / 1000).rounded())]["box"] as? [String: Double])
                all.append((clip, timeMs, found, want))
            }
        }
        return all
    }

    private static func centre(_ box: [String: Double]) -> (x: Double, y: Double) {
        ((box["x"] ?? 0) + (box["width"] ?? 0) / 2, (box["y"] ?? 0) + (box["height"] ?? 0) / 2)
    }

    func testFilesThatAreNotModelsAreRefused() throws {
        let root = try Self.root()
        XCTAssertEqual(refusal(["path": "/no/such/model.mlpackage"]), "no-file")
        XCTAssertEqual(refusal(["path": "models/no-such-model.mlpackage"]), "no-file")
        XCTAssertEqual(refusal(["path": root.appendingPathComponent("test-fixtures/object/object.mp4").path]), "not-a-model")
        XCTAssertEqual(refusal(["path": root.appendingPathComponent("test-fixtures/object").path]), "not-a-model")
        let empty = caches.appendingPathComponent("empty.mlpackage")
        try FileManager.default.createDirectory(at: empty, withIntermediateDirectories: true)
        XCTAssertEqual(refusal(["path": empty.path]), "not-a-model")
    }

    func testTheStandInLoadsFromTheBundleAndFindsTheCutOutInBothClips() throws {
        _ = try model("bright.mlpackage", how: "npm run models:check")
        let loaded = try load(["path": "models/ios/bright.mlpackage"])
        print("ModelRunTests stand-in \(loaded.json)")
        XCTAssertEqual(loaded.description, ModelDescription(outputType: "yolox", labels: ["bright", "dark"],
                                                            inputWidth: 416, inputHeight: 416))
        XCTAssertFalse(loaded.runsOn.isEmpty)
        let found = try detections(loaded)
        for (clip, timeMs, detections, want) in found {
            // Each bright cell the cut-out covers is a detection; each lies on the cut-out, give or take a cell.
            XCTAssertFalse(detections.isEmpty, "\(clip) at \(timeMs) ms")
            for detection in detections {
                let box = try XCTUnwrap(detection["box"] as? [String: Double])
                let (x, y) = Self.centre(box)
                XCTAssertTrue(x >= want["x"]! - Self.standInBound && x <= want["x"]! + want["width"]! + Self.standInBound &&
                              y >= want["y"]! - Self.standInBound && y <= want["y"]! + want["height"]! + Self.standInBound,
                              "\(clip) at \(timeMs) ms: \(box) is off the cut-out \(want)")
            }
        }
        // The turned clip shows what the landscape one does, so the model is sure of the same cells.
        // Cells on the edge of the threshold differ with the two encodings, so only the sure ones count.
        func sure(_ detections: [[String: Any]]) -> Set<[Double]> {
            Set(detections.filter { ($0["confidence"] as? Double ?? 0) >= 0.9 }.compactMap { detection in
                (detection["box"] as? [String: Double]).map { [$0["x"] ?? -1, $0["y"] ?? -1] }
            })
        }
        for (flat, turned) in zip(found.prefix(Self.timesMs.count), found.suffix(Self.timesMs.count)) {
            XCTAssertFalse(sure(flat.found).isEmpty, "at \(flat.timeMs) ms")
            XCTAssertEqual(sure(flat.found), sure(turned.found), "at \(flat.timeMs) ms")
        }
        let benchmark = try models.benchmark(loaded)
        print("ModelRunTests stand-in benchmark \(benchmark)")
        XCTAssertEqual(benchmark["runs"] as? Int, 10)
        XCTAssertEqual(benchmark["runsOn"] as? [String], loaded.runsOn)
        // A second load of the package uses the compiled copy kept from the first.
        let kept = try FileManager.default.contentsOfDirectory(atPath: caches.path)
        XCTAssertEqual(kept.count, 1)
        _ = try load(["path": "models/ios/bright.mlpackage"])
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: caches.path), kept)
    }

    func testACompiledModelLoadsByItsPathAndFindsWhatItsPackageFinds() throws {
        let package = try model("bright.mlpackage", how: "npm run models:check")
        let made = try MLModel.compileModel(at: package)
        let compiled = caches.appendingPathComponent("compiled/bright.mlmodelc")
        try FileManager.default.createDirectory(at: compiled.deletingLastPathComponent(), withIntermediateDirectories: true)
        try FileManager.default.moveItem(at: made, to: compiled)
        let loaded = try load(["path": compiled.path])
        XCTAssertEqual(loaded.description, ModelDescription(outputType: "yolox", labels: ["bright", "dark"],
                                                            inputWidth: 416, inputHeight: 416))
        let fromPackage = try load(["path": "models/ios/bright.mlpackage"])
        for (one, other) in zip(try detections(loaded), try detections(fromPackage)) {
            XCTAssertFalse(one.found.isEmpty, "\(one.clip) at \(one.timeMs) ms")
            XCTAssertEqual(one.found.count, other.found.count, "\(one.clip) at \(one.timeMs) ms")
        }
    }

    func testANewVersionOfAPackageReplacesItsCompiledCopy() throws {
        let package = try model("bright.mlpackage", how: "npm run models:check")
        let work = FileManager.default.temporaryDirectory.appendingPathComponent("model-run-tests-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: work) }
        let copy = work.appendingPathComponent("bright.mlpackage")
        try FileManager.default.createDirectory(at: work, withIntermediateDirectories: true)
        try FileManager.default.copyItem(at: package, to: copy)
        func kept() throws -> [String] { try FileManager.default.contentsOfDirectory(atPath: caches.path).sorted() }

        let first = try load(["path": copy.path])
        let before = try kept()
        XCTAssertEqual(before.count, 1)
        try FileManager.default.setAttributes([.modificationDate: Date().addingTimeInterval(60)],
                                              ofItemAtPath: copy.appendingPathComponent("Manifest.json").path)
        _ = try load(["path": copy.path])
        let after = try kept()
        XCTAssertEqual(after.count, 1)
        XCTAssertNotEqual(after, before)
        // The model loaded from the removed copy still runs.
        XCTAssertNoThrow(try models.benchmark(first))
        // Another path keeps a copy of its own.
        _ = try load(["path": "models/ios/bright.mlpackage"])
        XCTAssertEqual(try kept().count, 2)
    }

    func testADescriptionReplacesTheMetadataAndAMismatchIsRefused() throws {
        _ = try model("bright.mlpackage", how: "npm run models:check")
        let loaded = try load(["path": "models/ios/bright.mlpackage", "description": ["labels": ["light", "shade"]]])
        XCTAssertEqual(loaded.description.labels, ["light", "shade"])
        XCTAssertEqual(refusal(["path": "models/ios/bright.mlpackage", "description": ["labels": ["one"]]]), "model-mismatch")
        XCTAssertEqual(refusal(["path": "models/ios/bright.mlpackage",
                                "description": ["inputSize": ["width": 320, "height": 320]]]), "model-mismatch")
        XCTAssertEqual(refusal(["path": "models/ios/bright.mlpackage", "description": ["outputType": "ssd"]]),
                       "unsupported-output-type")
    }

    func testTheTestModelFindsTheChairOnceAllOverTheSphereWithAndWithoutALabelFilter() throws {
        _ = try model("yolox_nano.mlpackage", how: "npm run models:fetch")
        let loaded = try load(["path": "models/ios/yolox_nano.mlpackage"])
        let root = try Self.root()
        for filtered in [true, false] {
            // At the horizon, across the edges, at 60° above and below, overhead and underfoot.
            for (clip, frame) in [("edge", 0), ("edge", 45), ("above", 45), ("below", 45), ("overhead", 45), ("underfoot", 45)] {
                let data = try Data(contentsOf: root.appendingPathComponent("test-fixtures/sphere/\(clip).json"))
                let truth = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
                let frames = try XCTUnwrap(truth["frames"] as? [[String: Any]])
                let want = frames[frame]
                try foundOnce(loaded, root.appendingPathComponent("test-fixtures/sphere/\(clip).mp4"),
                              timeMs: try XCTUnwrap(want["timeMs"] as? Double),
                              want: Sphere.direction(yaw: try XCTUnwrap(want["yaw"] as? Double), pitch: try XCTUnwrap(want["pitch"] as? Double)),
                              filtered: filtered)
            }
            // The example app's clip with the card at 45° above, which two views see.
            try foundOnce(loaded, root.appendingPathComponent("example-app/src/assets/sphere.mp4"), timeMs: 1500,
                          want: Sphere.direction(yaw: 0, pitch: 45), filtered: filtered)
        }
    }

    /// `detect()` at `timeMs` of `video` finds one subject, within 3° of `want`, with or without a chair filter.
    private func foundOnce(_ loaded: Models.Loaded, _ video: URL, timeMs: Double, want: Direction, filtered: Bool) throws {
        var options: [String: Any] = ["modelId": loaded.id, "video": video.path, "timeMs": timeMs, "projection": "equirectangular"]
        if filtered { options["labels"] = ["chair"] }
        let request = try DetectRequest(options, labels: { _ in loaded.description.labels }, durationMs: { _ in 12_000 },
                                        shownSize: { VideoFrames.shownSize(TrackRequest.fileURL($0)) })
        let began = Date()
        let result = try models.detect(loaded, request)
        let found = try XCTUnwrap(result["detections"] as? [[String: Any]])
        let at = "\(video.lastPathComponent) at \(timeMs) ms\(filtered ? ", chairs" : ", any label")"
        print("ModelRunTests \(at) in \(Date().timeIntervalSince(began) * 1000) ms: \(found)")
        XCTAssertEqual(found.count, 1, "\(at): \(found)")
        guard let first = found.first else { return }
        let off = Sphere.angle(want, Sphere.direction(yaw: try XCTUnwrap(first["yaw"] as? Double), pitch: try XCTUnwrap(first["pitch"] as? Double)))
        print("ModelRunTests \(at): \(off)° off")
        XCTAssertLessThanOrEqual(off, SphereTests.directionBound, at)
    }

    func testTheTestModelFindsTheChairInBothClips() throws {
        _ = try model("yolox_nano.mlpackage", how: "npm run models:fetch")
        let loaded = try load(["path": "models/ios/yolox_nano.mlpackage"])
        XCTAssertEqual(loaded.description.labels.count, 80)
        for (clip, timeMs, detections, want) in try detections(loaded) {
            let chairs = detections.filter { $0["label"] as? String == "chair" }
            XCTAssertEqual(chairs.count, 1, "\(clip) at \(timeMs) ms: \(detections)")
            guard let box = chairs.first?["box"] as? [String: Double] else { continue }
            let (x, y) = Self.centre(box)
            let (wx, wy) = Self.centre(want)
            let off = ((x - wx) * (x - wx) + ((y - wy) * 1080 / 1920) * ((y - wy) * 1080 / 1920)).squareRoot()
            print("ModelRunTests \(clip) at \(timeMs) ms: the chair's centre is off by \(off) of the width")
            XCTAssertLessThanOrEqual(off, Self.testModelBound, "\(clip) at \(timeMs) ms")
        }
        let video = try Self.root().appendingPathComponent("test-fixtures/object/object.mp4").path
        let request = try DetectRequest(["modelId": loaded.id, "video": video, "timeMs": 1000],
                                        labels: { _ in loaded.description.labels }, durationMs: { _ in 3000 })
        let began = Date()
        _ = try models.detect(loaded, request)
        print("ModelRunTests test model detect on a 1080p frame took \(Date().timeIntervalSince(began) * 1000) ms")
        print("ModelRunTests test model benchmark \(try models.benchmark(loaded))")
    }
}
