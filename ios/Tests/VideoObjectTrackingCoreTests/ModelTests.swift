import XCTest
@testable import VideoObjectTrackingCore

/// `loadModel()`'s requests, descriptions and tensor fits (models.json), `detect()`'s refusals
/// (detect-refusals.json) and YOLOX decoding (yolox.json): the cases the Android tests run too.
final class ModelTests: XCTestCase {
    /// A file of `test-vectors/` at the repository's root.
    static func vectors(_ name: String) throws -> [String: Any] {
        var directory = URL(fileURLWithPath: #filePath).resolvingSymlinksInPath().deletingLastPathComponent()
        while !FileManager.default.fileExists(atPath: directory.appendingPathComponent("test-vectors/\(name)").path) {
            guard directory.path != "/" else { throw XCTSkip("test-vectors/\(name) is not on this machine") }
            directory.deleteLastPathComponent()
        }
        let data = try Data(contentsOf: directory.appendingPathComponent("test-vectors/\(name)"))
        return try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    private static func cases(_ file: String, _ key: String) throws -> [[String: Any]] {
        try XCTUnwrap(try vectors(file)[key] as? [[String: Any]])
    }

    func testEveryLoadRequestIsReadOrRefusedAsItSays() throws {
        let cases = try Self.cases("models.json", "requests")
        XCTAssertGreaterThan(cases.count, 5)
        for item in cases {
            let name = try XCTUnwrap(item["name"] as? String)
            let expected = item["code"] as? String
            do {
                let request = try LoadRequest(try XCTUnwrap(item["options"] as? [String: Any]))
                XCTAssertNil(expected, "\(name): accepted")
                if let file = item["file"] as? String { XCTAssertEqual(request.location, .file(file), name) }
                if let bundle = item["bundle"] as? String { XCTAssertEqual(request.location, .bundle(bundle), name) }
            } catch let refusal as Refusal {
                XCTAssertEqual(refusal.code, expected, "\(name): \(refusal.message)")
            }
        }
    }

    func testEveryDescriptionResolvesOrIsRefusedAsItSays() throws {
        let cases = try Self.cases("models.json", "descriptions")
        XCTAssertGreaterThan(cases.count, 10)
        for item in cases {
            let name = try XCTUnwrap(item["name"] as? String)
            let expected = item["code"] as? String
            do {
                let given = try ModelDescription.given(item["given"])
                let description = try ModelDescription.resolve(metadata: ModelDescription.metadata(item["metadata"] as? String),
                                                               given: given)
                XCTAssertNil(expected, "\(name): resolved")
                let want = try XCTUnwrap(item["expected"] as? [String: Any], name)
                XCTAssertEqual(description.outputType, want["outputType"] as? String, name)
                XCTAssertEqual(description.labels, want["labels"] as? [String], name)
                let size = try XCTUnwrap(want["inputSize"] as? [String: Int], name)
                XCTAssertEqual(description.inputWidth, size["width"], name)
                XCTAssertEqual(description.inputHeight, size["height"], name)
            } catch let refusal as Refusal {
                XCTAssertEqual(refusal.code, expected, "\(name): \(refusal.message)")
                if let missing = item["missing"] as? [String] {
                    for field in ["outputType", "labels", "inputSize"] {
                        XCTAssertEqual(refusal.message.contains(field), missing.contains(field), "\(name): \(refusal.message)")
                    }
                }
            }
        }
    }

    private static func tensors(_ value: Any?) throws -> [Tensor] {
        try XCTUnwrap(value as? [[String: Any]]).map {
            Tensor(type: try XCTUnwrap($0["type"] as? String), shape: try XCTUnwrap($0["shape"] as? [Int]))
        }
    }

    func testEveryModelFitsOrIsRefusedSayingWhatWasExpectedAndFound() throws {
        let cases = try Self.cases("models.json", "fits")
        XCTAssertGreaterThan(cases.count, 10)
        for item in cases {
            let name = try XCTUnwrap(item["name"] as? String)
            let expected = item["code"] as? String
            let d = try XCTUnwrap(item["description"] as? [String: Any])
            let size = try XCTUnwrap(d["inputSize"] as? [String: Int])
            let count = try XCTUnwrap(d["labelCount"] as? Int)
            let description = ModelDescription(outputType: try XCTUnwrap(d["outputType"] as? String),
                                               labels: (0..<count).map { "label \($0)" },
                                               inputWidth: size["width"]!, inputHeight: size["height"]!)
            do {
                let layout = try YoloxLayout.check(description, inputs: try Self.tensors(item["inputs"]),
                                                   outputs: try Self.tensors(item["outputs"]))
                XCTAssertNil(expected, "\(name): fits")
                XCTAssertEqual(layout.channelsFirst, item["channelsFirst"] as? Bool, name)
                XCTAssertEqual(layout.labels, count, name)
            } catch let refusal as Refusal {
                XCTAssertEqual(refusal.code, expected, "\(name): \(refusal.message)")
                for says in try XCTUnwrap(item["says"] as? [String], name) {
                    XCTAssertTrue(refusal.message.contains(says), "\(name): \(refusal.message) lacks \(says)")
                }
            }
        }
    }

    func testAnchorsCountEveryStride() {
        XCTAssertEqual(YoloxLayout.anchors(width: 416, height: 416), 3549)
        XCTAssertEqual(YoloxLayout.anchors(width: 640, height: 640), 8400)
        XCTAssertEqual(YoloxLayout.anchors(width: 640, height: 384), 5040)
    }

    func testEveryDetectRequestIsAcceptedOrRefusedAsItSays() throws {
        let file = try Self.vectors("detect-refusals.json")
        let models = try XCTUnwrap(file["models"] as? [String: [String]])
        let cases = try XCTUnwrap(file["cases"] as? [[String: Any]])
        XCTAssertGreaterThan(cases.count, 20)
        for item in cases {
            let name = try XCTUnwrap(item["name"] as? String)
            let expected = item["code"] as? String
            let duration = item["durationMs"] as? Double
            do {
                let shown = TrackRequestTests.shownSize(item)
                _ = try DetectRequest(try XCTUnwrap(item["options"] as? [String: Any]), labels: { models[$0] },
                                      durationMs: { _ in duration }, shownSize: { _ in shown })
                XCTAssertNil(expected, "\(name): accepted")
            } catch let refusal as Refusal {
                XCTAssertEqual(refusal.code, expected, "\(name): \(refusal.message)")
                XCTAssertFalse(refusal.message.isEmpty, name)
            }
        }
    }

    func testAnAcceptedDetectRequestHasItsDefaultsAndTheTimeHeldToTheVideo() throws {
        let request = try DetectRequest(["modelId": "m1", "video": "/v.mp4", "timeMs": 10_050.5],
                                        labels: { _ in ["person", "chair"] }, durationMs: { _ in 10_000 })
        XCTAssertEqual(request.timeUs, 10_000_000)
        XCTAssertNil(request.keep)
        XCTAssertEqual(request.minConfidence, 0.25)
        XCTAssertEqual(request.maxResults, 100)
        let chosen = try DetectRequest(["modelId": "m1", "video": "/v.mp4", "timeMs": 1.5, "labels": ["chair"],
                                        "minConfidence": 0, "maxResults": 2],
                                       labels: { _ in ["person", "chair"] }, durationMs: { _ in 10_000 })
        XCTAssertEqual(chosen.timeUs, 1500)
        XCTAssertEqual(chosen.keep, [false, true])
        XCTAssertEqual(chosen.minConfidence, 0)
        XCTAssertEqual(chosen.maxResults, 2)
    }

    func testEveryOutputDecodesToItsDetections() throws {
        let cases = try Self.cases("yolox.json", "cases")
        XCTAssertGreaterThan(cases.count, 10)
        for item in cases {
            let name = try XCTUnwrap(item["name"] as? String)
            let labels = try XCTUnwrap(item["labels"] as? [String])
            let input = try XCTUnwrap(item["inputSize"] as? [String: Int])
            let description = ModelDescription(outputType: "yolox", labels: labels, inputWidth: input["width"]!,
                                               inputHeight: input["height"]!)
            let anchors = YoloxLayout.anchors(width: input["width"]!, height: input["height"]!)
            let row = YoloxLayout.head + labels.count
            let layout = try YoloxLayout.check(description,
                                               inputs: [Tensor(type: "float32", shape: [1, input["height"]!, input["width"]!, 3])],
                                               outputs: [Tensor(type: "float32", shape: [1, anchors, row])])
            var output = [Float](repeating: 0, count: anchors * row)
            for (index, values) in try XCTUnwrap(item["rows"] as? [String: [Double]]) {
                XCTAssertEqual(values.count, row, name)
                for (v, value) in values.enumerated() { output[Int(index)! * row + v] = Float(value) }
            }
            let options = try XCTUnwrap(item["options"] as? [String: Any])
            let keep = (options["labels"] as? [String]).map { wanted in labels.map(wanted.contains) }
            let frame = try XCTUnwrap(item["frame"] as? [String: Int])
            let found = YoloxDecoder.decode(output, layout: layout, labels: labels, frameWidth: frame["width"]!,
                                            frameHeight: frame["height"]!,
                                            YoloxDecoder.Options(keep: keep,
                                                                 minConfidence: Float(options["minConfidence"] as? Double ?? 0.25),
                                                                 maxResults: options["maxResults"] as? Int ?? 100))
            let expected = try XCTUnwrap(item["expected"] as? [[String: Any]])
            XCTAssertEqual(found.count, expected.count, "\(name): \(found)")
            for (want, have) in zip(expected, found.map(\.json)) {
                XCTAssertEqual(have["label"] as? String, want["label"] as? String, name)
                XCTAssertEqual(try XCTUnwrap(have["confidence"] as? Double), try XCTUnwrap(want["confidence"] as? Double),
                               accuracy: 0.0015, name)
                let box = try XCTUnwrap(have["box"] as? [String: Double])
                let wantBox = try XCTUnwrap(want["box"] as? [String: Double])
                for key in ["x", "y", "width", "height"] {
                    XCTAssertEqual(try XCTUnwrap(box[key]), try XCTUnwrap(wantBox[key]), accuracy: 1e-4, "\(name) \(key)")
                }
            }
            for detection in found {
                XCTAssertNoThrow(try TrackRequest(["video": "/data/clip.mp4", "startTimeMs": 0, "subject": detection.json]) { _ in
                    10_000
                }, "\(name): track() takes the detection")
            }
        }
    }

    // MARK: - The letterbox and the benchmark

    /// A BGRA frame whose pixels each have blue `value(x, y)`, green 1 and red 2.
    private func frame(_ width: Int, _ height: Int, _ value: (Int, Int) -> UInt8) -> [UInt8] {
        var bytes = [UInt8](repeating: 0, count: width * height * 4)
        for y in 0..<height {
            for x in 0..<width {
                bytes[(y * width + x) * 4] = value(x, y)
                bytes[(y * width + x) * 4 + 1] = 1
                bytes[(y * width + x) * 4 + 2] = 2
                bytes[(y * width + x) * 4 + 3] = 255
            }
        }
        return bytes
    }

    func testATurnedFrameIsReadUprightFromTheTopLeft() {
        // Coded 4 × 2, shown 2 × 4 after a quarter turn clockwise, in a 4 × 4 input: the right half is grey.
        let bytes = frame(4, 2) { x, y in UInt8(10 * (y * 4 + x + 1)) }
        var out = [Float](repeating: -1, count: 3 * 16)
        bytes.withUnsafeBufferPointer {
            Letterbox.fill(Letterbox.Frame(bgra: $0, width: 4, height: 2, rowBytes: 16, turn: .right), width: 4, height: 4,
                           channelsFirst: false, out: &out)
        }
        // Shown (0, 0) is coded (0, 1); shown (1, 0) is coded (0, 0); shown (1, 3) is coded (3, 0).
        XCTAssertEqual(out[0], 50)
        XCTAssertEqual(out[3], 10)
        XCTAssertEqual(out[3 * (3 * 4 + 1)], 40)
        XCTAssertEqual(Array(out[1...2]), [1, 2], "blue, green, red")
        for y in 0..<4 {
            for x in 2..<4 { XCTAssertEqual(out[3 * (y * 4 + x)], Letterbox.pad, "\(x),\(y)") }
        }
        XCTAssertEqual(Letterbox.coded(.down, width: 4, height: 2, x: 0, y: 0).x, 3)
        XCTAssertEqual(Letterbox.coded(.left, width: 4, height: 2, x: 0, y: 0).x, 3)
        XCTAssertEqual(Letterbox.coded(.left, width: 4, height: 2, x: 0, y: 0).y, 0)
    }

    func testChannelsFirstPutsEachColourInItsOwnPlane() {
        let bytes = frame(2, 1) { _, _ in 7 }
        var out = [Float](repeating: -1, count: 3 * 4)
        bytes.withUnsafeBufferPointer {
            Letterbox.fill(Letterbox.Frame(bgra: $0, width: 2, height: 1, rowBytes: 8, turn: .none), width: 2, height: 2,
                           channelsFirst: true, out: &out)
        }
        XCTAssertEqual(out, [7, 7, 114, 114, 1, 1, 114, 114, 2, 2, 114, 114])
    }

    func testAFrameIsFittedWithItsAspectKept() {
        XCTAssertTrue(Letterbox.fit(shownWidth: 1920, shownHeight: 1080, width: 416, height: 416) == (416, 234))
        XCTAssertTrue(Letterbox.fit(shownWidth: 1080, shownHeight: 1920, width: 416, height: 416) == (234, 416))
        XCTAssertTrue(Letterbox.fit(shownWidth: 100, shownHeight: 100, width: 640, height: 384) == (384, 384))
    }

    private final class Fake: ModelRunner {
        var inputs: [Tensor] = []
        var outputs: [Tensor] = []
        var runs = 0

        func run(_ input: [Float], _ output: inout [Float]) throws {
            runs += 1
        }
    }

    func testTheBenchmarkTimesOnlyTheTimedRunsAndTakesTheirMedian() throws {
        let runner = Fake()
        let lengths: [UInt64] = [5, 1, 9, 3, 7, 2, 8, 4, 6, 10]
        var reads = 0
        var now: UInt64 = 0
        var input = [Float](repeating: 0, count: 16)
        var output = [Float](repeating: 0, count: 1)
        let result = try Benchmark.run(runner, input: &input, output: &output) {
            // Each timed run reads the clock twice; the second read is the run's length later.
            if reads % 2 == 1 { now += lengths[reads / 2] * 1_000_000 }
            reads += 1
            return now
        }
        XCTAssertEqual(runner.runs, 13)
        XCTAssertEqual(result, Benchmark(medianMs: 5.5, runs: 10, warmUpRuns: 3))
        var again = [Float](repeating: 0, count: 16)
        Benchmark.generate(&again)
        XCTAssertEqual(input, again, "the same input every call")
        XCTAssertTrue(input.allSatisfy { $0 >= 0 && $0 <= 255 })
        XCTAssertEqual(Benchmark.median([9, 3, 1]), 3)
        XCTAssertEqual(Benchmark.median([4, 1, 2, 3]), 2.5)
    }

    func testTheDeviceListsEachAcceleratorOnce() {
        let info = DeviceInfo.json(osVersion: "17.4")
        XCTAssertEqual(info["platform"] as? String, "ios")
        XCTAssertFalse((info["model"] as? String ?? "").isEmpty)
        XCTAssertGreaterThan(info["memoryBytes"] as? Double ?? 0, 0)
        let accelerators = info["accelerators"] as? [[String: String]] ?? []
        XCTAssertEqual(accelerators.map { $0["accelerator"] }, ["neural-engine", "gpu", "cpu"])
        XCTAssertEqual(accelerators.last?["state"], "available")
    }
}
