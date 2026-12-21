import XCTest
@testable import VideoObjectTrackingCore

/// The refusals `track()` makes, from the cases the Android tests run too.
final class TrackRequestTests: XCTestCase {
    /// `test-vectors/refusals.json` at the repository's root.
    static func vectors() throws -> [[String: Any]] {
        var directory = URL(fileURLWithPath: #filePath).resolvingSymlinksInPath().deletingLastPathComponent()
        while !FileManager.default.fileExists(atPath: directory.appendingPathComponent("test-vectors/refusals.json").path) {
            guard directory.path != "/" else { throw XCTSkip("test-vectors/refusals.json is not on this machine") }
            directory.deleteLastPathComponent()
        }
        let data = try Data(contentsOf: directory.appendingPathComponent("test-vectors/refusals.json"))
        let root = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        return try XCTUnwrap(root["cases"] as? [[String: Any]])
    }

    /// A case's `shownSize`, (width, height); nil when absent or null.
    static func shownSize(_ item: [String: Any]) -> (Int, Int)? {
        guard let size = item["shownSize"] as? [Int], size.count == 2 else { return nil }
        return (size[0], size[1])
    }

    func testEveryCaseIsRefusedWithItsCodeOrAccepted() throws {
        let cases = try Self.vectors()
        XCTAssertGreaterThan(cases.count, 30)
        for item in cases {
            let name = try XCTUnwrap(item["name"] as? String)
            let options = try XCTUnwrap(item["options"] as? [String: Any], name)
            let duration = item["durationMs"] as? Double
            let expected = item["code"] as? String
            let models = item["models"] as? [String] ?? []
            let shown = Self.shownSize(item)
            do {
                _ = try TrackRequest(options, models: { models.contains($0) }, durationMs: { _ in duration },
                                     shownSize: { _ in shown })
                XCTAssertNil(expected, "\(name): accepted, expected \(expected ?? "")")
            } catch let refusal as Refusal {
                XCTAssertEqual(refusal.code, expected, "\(name): \(refusal.message)")
                XCTAssertFalse(refusal.message.isEmpty, name)
            }
        }
    }

    func testANetworkURLIsRefusedWithoutOpeningIt() throws {
        var asked = false
        XCTAssertThrowsError(try TrackRequest(["video": "https://example.com/a.mp4", "startTimeMs": 0, "points": [["x": 0.5, "y": 0.5]]]) { _ in
            asked = true
            return nil
        })
        XCTAssertFalse(asked)
    }

    func testAnAcceptedRequestHoldsItsTimesInMicroseconds() throws {
        let request = try TrackRequest([
            "video": "file:///data/a%20clip.mp4", "startTimeMs": 2000.5, "range": ["startMs": 1000], "stream": true,
            "box": ["x": 0.25, "y": 0.5, "width": 0.25, "height": 0.25]
        ]) { _ in 10_000 }
        XCTAssertEqual(request.startTimeUs, 2_000_500)
        XCTAssertEqual(request.rangeStartUs, 1_000_000)
        XCTAssertEqual(request.rangeEndUs, 10_000_000, "a range with no end runs to the end of the video")
        XCTAssertEqual(request.subject, .box(x: 0.25, y: 0.5, width: 0.25, height: 0.25))
        XCTAssertTrue(request.stream)
        XCTAssertEqual(request.url.path, "/data/a clip.mp4")
        let open = try TrackRequest(["video": "/data/clip.mp4", "startTimeMs": 0, "points": [["x": 0.5, "y": 0.5]]]) { _ in nil }
        XCTAssertEqual(open.rangeEndUs, .max, "no end and no duration: to the end of the file")
        XCTAssertFalse(open.stream)
    }

    func testASubjectIsTrackedByItsBoxAndKeepsItsLabel() throws {
        let request = try TrackRequest([
            "video": "/data/clip.mp4", "startTimeMs": 0,
            "subject": ["label": "chair", "confidence": 0.8, "box": ["x": 0.25, "y": 0.5, "width": 0.125, "height": 0.25]]
        ]) { _ in 10_000 }
        XCTAssertEqual(request.subject, .box(x: 0.25, y: 0.5, width: 0.125, height: 0.25))
        XCTAssertEqual(request.label, "chair")
        let drawn = try TrackRequest(["video": "/data/clip.mp4", "startTimeMs": 0,
                                      "box": ["x": 0.25, "y": 0.5, "width": 0.125, "height": 0.25]]) { _ in 10_000 }
        XCTAssertNil(drawn.label)
    }

    func testFindAgainIsReadWithItsDefaults() throws {
        let box: [String: Any] = ["x": 0.25, "y": 0.5, "width": 0.125, "height": 0.25]
        let plain = try TrackRequest(["video": "/data/clip.mp4", "startTimeMs": 0, "box": box]) { _ in 10_000 }
        XCTAssertNil(plain.findAgainModelId)
        let found = try TrackRequest(["video": "/data/clip.mp4", "startTimeMs": 0, "box": box, "findAgain": ["modelId": "m1"]],
                                     models: { $0 == "m1" }, durationMs: { _ in 10_000 })
        XCTAssertEqual(found.findAgainModelId, "m1")
        XCTAssertEqual(found.threshold, FindAgain.defaultThreshold)
        XCTAssertEqual(found.maxGapUs, .max)
        let limited = try TrackRequest(["video": "/data/clip.mp4", "startTimeMs": 0, "box": box,
                                        "findAgain": ["modelId": "m1", "threshold": 0.5, "maxGapMs": 1500]],
                                       models: { $0 == "m1" }, durationMs: { _ in 10_000 })
        XCTAssertEqual(limited.threshold, 0.5)
        XCTAssertEqual(limited.maxGapUs, 1_500_000)
    }
}
