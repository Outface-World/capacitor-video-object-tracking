import XCTest
@testable import VideoObjectTrackingCore

/// Find-again with the YOLOX test model on the equirectangular cover clips of
/// `test-fixtures/sphere`, read from the files in colour: the chair lost behind the panel and
/// found again where it comes out across the left and right edge, and going back, within the
/// bounds asked; the armchair across the edge never taken for it. Skipped when
/// `npm run models:fetch` has not put the test model in `models/ios/`. Android's
/// `FindAgainOnDeviceTest` runs the same clips.
final class SphereFindAgainModelTests: XCTestCase {
    private let caches = FileManager.default.temporaryDirectory.appendingPathComponent("sphere-find-again-tests-\(UUID().uuidString)")
    private lazy var models = Models(caches: caches)
    private lazy var jobs = TrackJobs(events: TrackJobs.Events(progress: { _, _, _, _, _ in }, rows: { _, _, _, _ in }))

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: caches)
    }

    /// Where the chair is on each frame, whether the panel hides all of it or none of it, and the armchair.
    private struct Truth {
        let boxes: [[Float]]
        let hidden: [Bool]
        let clear: [Bool]
        let second: [Float]?

        static func read(_ url: URL) throws -> Truth {
            let root = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
            func box(_ value: Any?) throws -> [Float] {
                let b = try XCTUnwrap(value as? [String: Double])
                return [b["x"], b["y"], b["width"], b["height"]].map { Float($0 ?? 0) }
            }
            let frames = try XCTUnwrap(root["frames"] as? [[String: Any]])
            let second = (root["second"] as? [String: Any])?["box"]
            return Truth(boxes: try frames.map { try box($0["box"]) }, hidden: frames.map { $0["hidden"] as? Bool ?? false },
                         clear: frames.map { $0["clear"] as? Bool ?? false }, second: try second.map { try box($0) })
        }

        func frame(_ timeMs: Double) -> Int { min(boxes.count - 1, Int((timeMs * 30 / 1000).rounded())) }

        func timeMs(_ frame: Int) -> Double { Double(frame) * 1000 / 30 }
    }

    private func setUp(_ clip: String) throws -> (video: URL, truth: Truth, model: Models.Loaded) {
        let root = try ModelRunTests.root()
        guard FileManager.default.fileExists(atPath: root.appendingPathComponent("models/ios/yolox_nano.mlpackage").path) else {
            throw XCTSkip("npm run models:fetch puts yolox_nano.mlpackage in models/ios")
        }
        let model = try models.load(try LoadRequest(["path": "models/ios/yolox_nano.mlpackage"]), bundle: root)
        return (root.appendingPathComponent("test-fixtures/sphere/\(clip).mp4"),
                try Truth.read(root.appendingPathComponent("test-fixtures/sphere/\(clip).json")), model)
    }

    private func track(_ video: URL, _ options: [String: Any], _ model: Models.Loaded) throws -> (id: String, rows: [[String: Any]]) {
        var all = options
        all["video"] = video.path
        all["projection"] = "equirectangular"
        all["findAgain"] = ["modelId": model.id]
        let request = try TrackRequest(all, models: { [models] in models.get($0) != nil }, durationMs: { _ in 8000 },
                                       shownSize: { VideoFrames.shownSize(TrackRequest.fileURL($0)) })
        let id = jobs.add(request, model: model)
        let deadline = Date().addingTimeInterval(900)
        while !["done", "failed"].contains(jobs.job(id)["state"] as? String ?? "") && Date() < deadline { usleep(20_000) }
        let job = jobs.job(id)
        XCTAssertEqual(job["state"] as? String, "done", "\(job["failure"] ?? "")")
        XCTAssertEqual(job["findAgain"] as? [String: Bool], ["on": true])
        return (id, try XCTUnwrap((job["path"] as? [String: Any])?["rows"] as? [[String: Any]]))
    }

    private func box(_ row: [String: Any]) -> [Float]? {
        guard let b = row["box"] as? [String: Double] else { return nil }
        return [b["x"], b["y"], b["width"], b["height"]].map { Float($0 ?? 0) }
    }

    /// Whether the centre of `row`'s box lies inside `truth`, a turn either way round included.
    private func centreInside(_ row: [String: Any], _ truth: [Float]) -> Bool {
        guard let b = box(row) else { return false }
        let cx = b[0] + b[2] / 2, cy = b[1] + b[3] / 2
        if cy < truth[1] || cy > truth[1] + truth[3] { return false }
        return [-1, 0, 1].contains { cx + Float($0) >= truth[0] && cx + Float($0) <= truth[0] + truth[2] }
    }

    private func states(_ rows: [[String: Any]]) -> [String] {
        rows.compactMap { $0["state"] as? String }.filter { $0 != "tracked" }
    }

    private func time(_ row: [String: Any]) -> Double { row["timeMs"] as? Double ?? -1 }

    /// The recovered row on the chair with its direction, and a tracked row 1 s on (`direction` 1 or -1) still on it.
    private func checkFound(_ rows: [[String: Any]], _ truth: Truth, direction: Double) throws {
        let found = try XCTUnwrap(rows.first { $0["state"] as? String == "recovered" })
        XCTAssertTrue(centreInside(found, truth.boxes[truth.frame(time(found))]), "recovered on the chair: \(found)")
        XCTAssertGreaterThanOrEqual(found["confidence"] as? Double ?? 0, Double(FindAgain.defaultThreshold))
        XCTAssertNotNil(found["yaw"], "the recovered row has its direction")
        XCTAssertNotNil(found["fieldOfView"])
        let later = time(found) + 1000 * direction
        let after = try XCTUnwrap(rows.min { abs(time($0) - later) < abs(time($1) - later) })
        XCTAssertLessThan(abs(time(after) - later), 40)
        XCTAssertEqual(after["state"] as? String, "tracked")
        XCTAssertTrue(centreInside(after, truth.boxes[truth.frame(time(after))]), "on the chair 1 s later: \(after)")
    }

    func testADrawnBoxIsLostBehindThePanelAndFoundAgainAcrossTheEdge() throws {
        let (video, truth, model) = try setUp("edge-cover")
        let start = truth.boxes[0]
        let (id, rows) = try track(video, ["startTimeMs": 0, "box": ["x": start[0], "y": start[1], "width": start[2], "height": start[3]]], model)
        print("SphereFindAgainModelTests edge-cover forwards: \(rows.filter { $0["state"] as? String != "tracked" })")
        XCTAssertEqual(states(rows), ["lost", "recovered"])
        XCTAssertEqual(jobs.job(id)["label"] as? String, "chair", "the drawn box takes the detection's label")
        let hidden = try XCTUnwrap(truth.hidden.firstIndex(of: true))
        let clear = try XCTUnwrap(truth.clear.indices.first { $0 > hidden && truth.clear[$0] })
        let lost = try XCTUnwrap(rows.first { $0["state"] as? String == "lost" })
        let found = try XCTUnwrap(rows.first { $0["state"] as? String == "recovered" })
        XCTAssertLessThanOrEqual(time(lost), truth.timeMs(hidden) + 500, "lost within 0.5 s of hidden")
        XCTAssertLessThanOrEqual(time(found), truth.timeMs(clear) + 1000, "found within 1 s of clear")
        XCTAssertFalse(rows.contains { time($0) > time(lost) && time($0) < time(found) }, "no rows across the gap")
        try checkFound(rows, truth, direction: 1)
        XCTAssertTrue(truth.boxes[clear][0] + truth.boxes[clear][2] > 1, "the chair comes out from behind the panel across the edge")
    }

    func testGoingBackTheChairIsFoundAgainAndTheArmchairAcrossTheEdgeIsNeverTaken() throws {
        let (video, truth, model) = try setUp("edge-cover-pair")
        let startFrame = 220
        let start = truth.boxes[startFrame]
        let (_, rows) = try track(video, ["startTimeMs": truth.timeMs(startFrame), "subject": [
            "label": "chair", "box": ["x": start[0], "y": start[1], "width": start[2], "height": start[3]]
        ]], model)
        print("SphereFindAgainModelTests edge-cover-pair backwards: \(rows.filter { $0["state"] as? String != "tracked" })")
        XCTAssertEqual(states(rows), ["recovered", "lost"])
        let hidden = try XCTUnwrap(truth.hidden.lastIndex(of: true))
        let clear = try XCTUnwrap(truth.clear.indices.last { $0 < hidden && truth.clear[$0] })
        let lost = try XCTUnwrap(rows.first { $0["state"] as? String == "lost" })
        let found = try XCTUnwrap(rows.first { $0["state"] as? String == "recovered" })
        XCTAssertGreaterThanOrEqual(time(lost), truth.timeMs(hidden) - 500, "lost within 0.5 s of hidden")
        XCTAssertGreaterThanOrEqual(time(found), truth.timeMs(clear) - 1000, "found within 1 s of clear")
        try checkFound(rows, truth, direction: -1)
        let second = try XCTUnwrap(truth.second)
        XCTAssertTrue(rows.contains { ($0["state"] as? String) == "tracked" && (box($0).map { $0[0] + $0[2] > 1 } ?? false) },
                      "followed across the edge before the panel")
        for row in rows where box(row) != nil {
            XCTAssertFalse(centreInside(row, second), "never on the armchair: \(row)")
        }
    }
}
