import XCTest
@testable import VideoObjectTrackingCore

/// Jobs that find their subject again: the state and the label a job reports, the running events
/// that carry the state, the detector held until the job ends, and find-again turned off staying
/// off when the job starts again.
extension TrackJobsTests {
    /// Holds nothing; a weak reference to it says whether a detector is still kept.
    final class Kept {}

    private func found(_ video: String, box: [Float], label: String? = nil, stream: Bool = false) throws -> TrackRequest {
        let place: [String: Any] = ["x": box[0], "y": box[1], "width": box[2], "height": box[3]]
        var options: [String: Any] = ["video": video, "startTimeMs": 0, "stream": stream, "findAgain": ["modelId": "m1"]]
        if let label = label {
            options["subject"] = ["label": label, "box": place]
        } else {
            options["box"] = place
        }
        return try TrackRequest(options, models: { $0 == "m1" }, durationMs: { _ in nil })
    }

    func testAJobThatFindsAgainReportsItsStateAndTheLabelOfADrawnBox() throws {
        let scene = CoverScene.one(130, withSecond: false)
        clips["a"] = { scene }
        let id = jobs.add(try found("a", box: scene.box(0), stream: true), detector: { frame, label, _ in
            scene.detections(CoverScene.frameAt(frame.timeUs), label)
        })
        XCTAssertNil(jobs.job(id)["label"], "a drawn box has no label until the start frame is seen")
        XCTAssertEqual(jobs.job(id)["findAgain"] as? [String: Bool], ["on": true])
        wait(id, toBe: "done")
        let job = jobs.job(id)
        XCTAssertEqual(job["label"] as? String, CoverScene.label)
        XCTAssertEqual(job["findAgain"] as? [String: Bool], ["on": true])
        let rows = try XCTUnwrap((job["path"] as? [String: Any])?["rows"] as? [[String: Any]])
        XCTAssertEqual(rows.compactMap { $0["state"] as? String }.filter { $0 != "tracked" }, ["lost", "recovered"])
        settle(id, until: ["queued", "running", "done"])
        let running = seen.findAgain(id).filter { $0.state == "running" }
        XCTAssertFalse(running.isEmpty)
        XCTAssertTrue(running.allSatisfy { ($0.findAgain as? [String: Bool]) == ["on": true] }, "running events carry the state")
        XCTAssertTrue(seen.findAgain(id).filter { $0.state != "running" }.allSatisfy { $0.findAgain == nil })
        let streamed = seen.rows(id).flatMap(\.rows).map { $0.recovered ? "recovered" : $0.anyTracked ? "tracked" : "lost" }
        XCTAssertEqual(streamed.filter { $0 != "tracked" }, ["lost", "recovered"], "lost and recovered rows stream")
        jobs.cancel(id)
        XCTAssertNil(jobs.job(id)["findAgain"], "absent for unknown")
    }

    func testAJobWithoutFindAgainHasNoFindAgainState() throws {
        clips["a"] = { Clip(30) }
        let id = jobs.add(try request("a", startTimeMs: 0))
        XCTAssertNil(jobs.job(id)["findAgain"])
        wait(id, toBe: "done")
        XCTAssertNil(jobs.job(id)["findAgain"])
        settle(id, until: ["queued", "running", "done"])
        XCTAssertTrue(seen.findAgain(id).allSatisfy { $0.findAgain == nil })
    }

    func testADrawnBoxWithNoDetectionUnderItTurnsFindAgainOffAndSaysWhy() throws {
        let scene = CoverScene.one(60, withSecond: false)
        clips["a"] = { scene }
        let id = jobs.add(try found("a", box: [0.05, 0.6, 0.2, 0.3]), detector: { frame, label, _ in
            scene.detections(CoverScene.frameAt(frame.timeUs), label)
        })
        wait(id, toBe: "done")
        let state = try XCTUnwrap(jobs.job(id)["findAgain"] as? [String: Any])
        XCTAssertEqual(state["on"] as? Bool, false)
        XCTAssertEqual(state["off"] as? String, FindAgain.offNoDetection)
        XCTAssertFalse((state["message"] as? String ?? "").isEmpty)
        XCTAssertNil(jobs.job(id)["label"])
        settle(id, until: ["queued", "running", "done"])
        XCTAssertTrue(seen.findAgain(id).contains { ($0.findAgain?["off"] as? String) == FindAgain.offNoDetection },
                      "a running event says it is off")
    }

    func testTheJobHoldsItsDetectorUntilItEnds() throws {
        let scene = CoverScene.one(60, withSecond: false)
        let held = Held(Clip(60), holdAt: 20)
        clips["first"] = { held.clip }
        clips["a"] = { scene }
        _ = jobs.add(try request("first"))
        held.waitUntilHeld()
        weak var watched: Kept?
        let id: String
        do {
            let kept = Kept()
            watched = kept
            id = jobs.add(try found("a", box: scene.box(0), label: CoverScene.label), detector: { frame, label, _ in
                _ = kept
                return scene.detections(CoverScene.frameAt(frame.timeUs), label)
            })
        }
        XCTAssertEqual(state(id), "queued")
        XCTAssertNotNil(watched, "held while the job waits behind another track")
        held.release()
        wait(id, toBe: "done")
        XCTAssertNil(watched, "let go once the job has ended")
    }

    func testFindAgainTurnedOffStaysOffWhenTheJobStartsAgain() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let gate = DispatchSemaphore(value: 0)
        clips["a"] = { scene }
        var calls = 0
        let id = jobs.add(try found("a", box: scene.box(0), label: CoverScene.label), detector: { frame, label, _ in
            calls += 1
            if calls == 2 {
                // The second run of the first try fails, then the app goes to the background.
                gate.signal()
                throw Refusal(code: "failed", message: "the model broke")
            }
            return scene.detections(CoverScene.frameAt(frame.timeUs), label)
        })
        XCTAssertEqual(gate.wait(timeout: .now() + 20), .success)
        let deadline = Date().addingTimeInterval(10)
        while (jobs.job(id)["findAgain"] as? [String: Any])?["on"] as? Bool != false && Date() < deadline { usleep(2_000) }
        jobs.setBackground(true)
        jobs.setBackground(false)
        wait(id, toBe: "done")
        let state = try XCTUnwrap(jobs.job(id)["findAgain"] as? [String: Any])
        XCTAssertEqual(state["off"] as? String, FindAgain.offDetector)
        XCTAssertEqual(state["message"] as? String, "The detector failed: the model broke")
        let rows = try XCTUnwrap((jobs.job(id)["path"] as? [String: Any])?["rows"] as? [[String: Any]])
        XCTAssertFalse(rows.contains { $0["state"] as? String == "recovered" })
    }
}
