import XCTest
@testable import VideoObjectTrackingCore

/// Find-again with the YOLOX test model on the cover clips, read from the files in colour: the
/// chair lost behind the panel and found again in both directions, within the bounds asked; the
/// armchair beside it never taken for it; the model unloaded while the track runs; `detect()` on
/// the model while the track looks; and a track cancelled while it looks. Skipped when
/// `npm run models:fetch` has not put the test model in `models/ios/`.
final class FindAgainModelTests: XCTestCase {
    private let caches = FileManager.default.temporaryDirectory.appendingPathComponent("find-again-tests-\(UUID().uuidString)")
    private lazy var models = Models(caches: caches)
    private var progress: [(id: String, state: String, findAgain: [String: Any]?)] = []
    /// The jobs that have streamed a lost row.
    private var streamedLost: Set<String> = []
    private let lock = NSLock()
    private lazy var jobs = TrackJobs(events: TrackJobs.Events(
        progress: { [unowned self] id, state, _, _, findAgain in
            self.lock.lock()
            self.progress.append((id, state, findAgain))
            self.lock.unlock()
        },
        rows: { [unowned self] id, _, _, rows in
            guard rows.contains(where: { !$0.anyTracked }) else { return }
            self.lock.lock()
            self.streamedLost.insert(id)
            self.lock.unlock()
        }))

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: caches)
    }

    /// Where the chair is on each frame, and the panel.
    private struct Truth {
        let boxes: [[Float]]
        let panel: [Float]
        let second: [Float]?

        static func read(_ url: URL) throws -> Truth {
            let root = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
            func box(_ value: Any?) throws -> [Float] {
                let b = try XCTUnwrap(value as? [String: Double])
                return [b["x"], b["y"], b["width"], b["height"]].map { Float($0 ?? 0) }
            }
            let frames = try XCTUnwrap(root["frames"] as? [[String: Any]])
            return Truth(boxes: try frames.map { try box($0["box"]) }, panel: try box(root["panel"]),
                         second: try root["second"].map { try box($0) })
        }

        func frame(_ timeMs: Double) -> Int { min(boxes.count - 1, Int((timeMs * 30 / 1000).rounded())) }

        /// Whether the panel hides all of the chair on `frame`, or none of it.
        func hidden(_ frame: Int) -> Bool {
            let b = boxes[frame]
            return b[0] >= panel[0] && b[0] + b[2] <= panel[0] + panel[2]
        }

        func clear(_ frame: Int) -> Bool {
            let b = boxes[frame]
            return b[0] + b[2] <= panel[0] || b[0] >= panel[0] + panel[2]
        }

        func timeMs(_ frame: Int) -> Double { Double(frame) * 1000 / 30 }
    }

    private func setUp(_ clip: String) throws -> (video: URL, truth: Truth, model: Models.Loaded) {
        let root = try ModelRunTests.root()
        guard FileManager.default.fileExists(atPath: root.appendingPathComponent("models/ios/yolox_nano.mlpackage").path) else {
            throw XCTSkip("npm run models:fetch puts yolox_nano.mlpackage in models/ios")
        }
        let model = try models.load(try LoadRequest(["path": "models/ios/yolox_nano.mlpackage"]), bundle: root)
        return (root.appendingPathComponent("test-fixtures/object/\(clip).mp4"),
                try Truth.read(root.appendingPathComponent("test-fixtures/object/\(clip).json")), model)
    }

    private func track(_ video: URL, _ options: [String: Any], _ model: Models.Loaded, unload: Bool = false) throws
        -> (id: String, rows: [[String: Any]]) {
        var all = options
        all["video"] = video.path
        all["findAgain"] = ["modelId": model.id]
        let request = try TrackRequest(all, models: { [models] in models.get($0) != nil }, durationMs: { _ in 8000 })
        let id = jobs.add(request, model: model)
        if unload {
            XCTAssertNotNil(models.remove(model.id))
            XCTAssertThrowsError(try TrackRequest(all, models: { [models] in models.get($0) != nil }, durationMs: { _ in 8000 })) {
                XCTAssertEqual(($0 as? Refusal)?.code, "unknown-model", "the id is refused once unloaded")
            }
        }
        let deadline = Date().addingTimeInterval(600)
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

    private func centreInside(_ row: [String: Any], _ truth: [Float]) -> Bool {
        guard let b = box(row) else { return false }
        let cx = b[0] + b[2] / 2, cy = b[1] + b[3] / 2
        return cx >= truth[0] && cx <= truth[0] + truth[2] && cy >= truth[1] && cy <= truth[1] + truth[3]
    }

    private func states(_ rows: [[String: Any]]) -> [String] {
        rows.compactMap { $0["state"] as? String }.filter { $0 != "tracked" }
    }

    private func time(_ row: [String: Any]) -> Double { row["timeMs"] as? Double ?? -1 }

    /// The recovered row's box on the chair, and a tracked row 1 s on (`direction` 1 or -1) still on it.
    private func checkFound(_ rows: [[String: Any]], _ truth: Truth, direction: Double) throws {
        let found = try XCTUnwrap(rows.first { $0["state"] as? String == "recovered" })
        XCTAssertTrue(centreInside(found, truth.boxes[truth.frame(time(found))]), "recovered on the chair: \(found)")
        XCTAssertGreaterThanOrEqual(found["confidence"] as? Double ?? 0, Double(FindAgain.defaultThreshold))
        let later = time(found) + 1000 * direction
        let after = try XCTUnwrap(rows.min { abs(time($0) - later) < abs(time($1) - later) })
        XCTAssertLessThan(abs(time(after) - later), 40)
        XCTAssertEqual(after["state"] as? String, "tracked")
        XCTAssertTrue(centreInside(after, truth.boxes[truth.frame(time(after))]), "on the chair 1 s later: \(after)")
    }

    func testADrawnBoxIsLostBehindThePanelAndFoundAgainWithTheModelUnloaded() throws {
        let (video, truth, model) = try setUp("cover")
        let start = truth.boxes[0]
        let (id, rows) = try track(video, ["startTimeMs": 0, "box": ["x": start[0], "y": start[1], "width": start[2], "height": start[3]]],
                                   model, unload: true)
        print("FindAgainModelTests cover forwards: \(rows.filter { $0["state"] as? String != "tracked" })")
        XCTAssertEqual(states(rows), ["lost", "recovered"])
        XCTAssertEqual(jobs.job(id)["label"] as? String, "chair", "the drawn box takes the detection's label")
        let hidden = try XCTUnwrap(truth.boxes.indices.first(where: truth.hidden))
        let back = try XCTUnwrap(truth.boxes.indices.first { $0 > hidden && truth.clear($0) })
        let lost = try XCTUnwrap(rows.first { $0["state"] as? String == "lost" })
        let found = try XCTUnwrap(rows.first { $0["state"] as? String == "recovered" })
        XCTAssertLessThanOrEqual(time(lost), truth.timeMs(hidden) + 500, "lost within 0.5 s of hidden")
        XCTAssertLessThanOrEqual(time(found), truth.timeMs(back) + 1000, "found within 1 s of back")
        XCTAssertFalse(rows.contains { time($0) > time(lost) && time($0) < time(found) }, "no rows across the gap")
        try checkFound(rows, truth, direction: 1)
        lock.lock()
        let events = progress.filter { $0.id == id && $0.state == "running" }
        lock.unlock()
        XCTAssertFalse(events.isEmpty)
        XCTAssertTrue(events.allSatisfy { ($0.findAgain as? [String: Bool]) == ["on": true] })
    }

    func testGoingBackTheChairIsFoundAgainAndTheArmchairIsNeverTaken() throws {
        let (video, truth, model) = try setUp("cover-pair")
        let startFrame = 220
        let start = truth.boxes[startFrame]
        let (_, rows) = try track(video, ["startTimeMs": truth.timeMs(startFrame), "subject": [
            "label": "chair", "box": ["x": start[0], "y": start[1], "width": start[2], "height": start[3]]
        ]], model)
        print("FindAgainModelTests cover-pair backwards: \(rows.filter { $0["state"] as? String != "tracked" })")
        // In time order going back: tracked, recovered, a gap, lost, tracked to the start frame.
        XCTAssertEqual(states(rows), ["recovered", "lost"])
        let hidden = try XCTUnwrap(truth.boxes.indices.last(where: truth.hidden))
        let back = try XCTUnwrap(truth.boxes.indices.last { $0 < hidden && truth.clear($0) })
        let lost = try XCTUnwrap(rows.first { $0["state"] as? String == "lost" })
        let found = try XCTUnwrap(rows.first { $0["state"] as? String == "recovered" })
        XCTAssertGreaterThanOrEqual(time(lost), truth.timeMs(hidden) - 500, "lost within 0.5 s of hidden")
        XCTAssertGreaterThanOrEqual(time(found), truth.timeMs(back) - 1000, "found within 1 s of back")
        try checkFound(rows, truth, direction: -1)
        let second = try XCTUnwrap(truth.second)
        for row in rows where box(row) != nil {
            XCTAssertFalse(centreInside(row, second), "never on the armchair: \(row)")
        }
    }

    /// A find-again job for the chair of `cover.mp4` from the first frame, as a detection.
    private func startOnTheChair(_ video: URL, _ truth: Truth, _ model: Models.Loaded) throws -> String {
        let start = truth.boxes[0]
        let request = try TrackRequest([
            "video": video.path, "startTimeMs": 0, "stream": true, "findAgain": ["modelId": model.id],
            "subject": ["label": "chair", "box": ["x": start[0], "y": start[1], "width": start[2], "height": start[3]]]
        ], models: { _ in true }, durationMs: { _ in 8000 })
        return jobs.add(request, model: model)
    }

    /// Waits until job `id` has streamed its lost row, and checks it is still running.
    private func waitForTheGap(_ id: String) throws {
        let deadline = Date().addingTimeInterval(300)
        while Date() < deadline {
            lock.lock()
            let heard = streamedLost.contains(id)
            lock.unlock()
            if heard {
                XCTAssertEqual(jobs.job(id)["state"] as? String, "running")
                return
            }
            usleep(10_000)
        }
        XCTFail("no lost row streamed")
    }

    private func wait(_ id: String, for state: String) {
        let deadline = Date().addingTimeInterval(300)
        while jobs.job(id)["state"] as? String != state && Date() < deadline { usleep(10_000) }
        XCTAssertEqual(jobs.job(id)["state"] as? String, state)
    }

    func testADetectOnTheModelWhileTheTrackLooksResolvesAndTheTrackStillFindsAgain() throws {
        let (video, truth, model) = try setUp("cover")
        let id = try startOnTheChair(video, truth, model)
        try waitForTheGap(id)
        let request = try DetectRequest(["modelId": model.id, "video": video.path, "timeMs": 1000],
                                        labels: { [models] in models.get($0)?.description.labels }, durationMs: { _ in 8000 })
        // As the plugin runs it: on the model's queue, between the track's detector runs.
        let found = try model.queue.sync { try models.detect(model, request) }
        XCTAssertEqual(jobs.job(id)["state"] as? String, "running")
        let detections = try XCTUnwrap(found["detections"] as? [[String: Any]])
        XCTAssertTrue(detections.contains { $0["label"] as? String == "chair" }, "\(detections)")
        wait(id, for: "done")
        let rows = try XCTUnwrap((jobs.job(id)["path"] as? [String: Any])?["rows"] as? [[String: Any]])
        XCTAssertEqual(states(rows), ["lost", "recovered"])
    }

    func testATrackCancelledWhileItLooksEndsCancelledAndLetsItsUnloadedModelGo() throws {
        weak var watched: Models.Loaded?
        let id: String
        do {
            let (video, truth, model) = try setUp("cover")
            watched = model
            id = try startOnTheChair(video, truth, model)
            try waitForTheGap(id)
            XCTAssertNotNil(models.remove(model.id))
        }
        XCTAssertNotNil(watched, "the track still holds the model")
        jobs.cancel(id)
        wait(id, for: "cancelled")
        XCTAssertNil(jobs.job(id)["path"], "a cancelled job has no path")
        let deadline = Date().addingTimeInterval(30)
        while watched != nil && Date() < deadline { usleep(10_000) }
        XCTAssertNil(watched, "the model goes once the cancelled track lets it go")
    }

    /// The README's measurements: how long the cover clip takes with find-again on and off, printed.
    func testHowLongTheCoverClipTakesWithFindAgainOnAndOff() throws {
        let (video, truth, model) = try setUp("cover")
        let start = truth.boxes[0]
        let box: [String: Any] = ["x": start[0], "y": start[1], "width": start[2], "height": start[3]]
        let plain = try TrackRequest(["video": video.path, "startTimeMs": 0, "box": box], durationMs: { _ in 8000 })
        for (name, model) in [("off", nil), ("on", model)] as [(String, Models.Loaded?)] {
            var options: [String: Any] = ["video": video.path, "startTimeMs": 0, "box": box]
            if let model = model { options["findAgain"] = ["modelId": model.id] }
            let request = model == nil ? plain : try TrackRequest(options, models: { _ in true }, durationMs: { _ in 8000 })
            let began = Date()
            let id = jobs.add(request, model: model)
            while !["done", "failed"].contains(jobs.job(id)["state"] as? String ?? "") { usleep(5_000) }
            let rows = ((jobs.job(id)["path"] as? [String: Any])?["rows"] as? [Any])?.count ?? 0
            print("FindAgainModelTests cover.mp4, find-again \(name): \(Date().timeIntervalSince(began)) s, \(rows) rows")
            XCTAssertEqual(jobs.job(id)["state"] as? String, "done")
        }
    }
}
