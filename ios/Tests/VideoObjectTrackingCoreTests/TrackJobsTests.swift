import XCTest
@testable import VideoObjectTrackingCore

/// The job queue: one track at a time in the order asked, its states and events, cancelling and
/// releasing, the start-frame check of a track still queued, and a track stopped by the
/// background starting again. `TrackJobsFindAgainTests.swift` has the jobs that find again.
final class TrackJobsTests: XCTestCase {
    /// What the jobs sent, in order.
    final class Seen {
        private let lock = NSLock()
        private var progressEvents: [(id: String, state: String, progress: Double, failure: TrackFailure?,
                                      findAgain: [String: Any]?)] = []
        private var rowEvents: [(id: String, run: Int, forward: Bool, rows: [TrackRow])] = []

        lazy var events = TrackJobs.Events(
            progress: { [unowned self] id, state, progress, failure, findAgain in
                self.lock.lock()
                self.progressEvents.append((id, state, progress, failure, findAgain))
                self.lock.unlock()
            },
            rows: { [unowned self] id, run, forward, rows in
                self.lock.lock()
                self.rowEvents.append((id, run, forward, rows))
                self.lock.unlock()
            })

        /// The states `id` was reported in, repeats of `running` dropped.
        func states(_ id: String) -> [String] {
            lock.lock()
            defer { lock.unlock() }
            var states: [String] = []
            for event in progressEvents where event.id == id && !(event.state == "running" && states.last == "running") {
                states.append(event.state)
            }
            return states
        }

        func progress(_ id: String) -> [(state: String, progress: Double, failure: TrackFailure?)] {
            lock.lock()
            defer { lock.unlock() }
            return progressEvents.filter { $0.id == id }.map { ($0.state, $0.progress, $0.failure) }
        }

        /// The find-again state of each of `id`'s events, in order.
        func findAgain(_ id: String) -> [(state: String, findAgain: [String: Any]?)] {
            lock.lock()
            defer { lock.unlock() }
            return progressEvents.filter { $0.id == id }.map { ($0.state, $0.findAgain) }
        }

        func rows(_ id: String) -> [(run: Int, forward: Bool, rows: [TrackRow])] {
            lock.lock()
            defer { lock.unlock() }
            return rowEvents.filter { $0.id == id }.map { ($0.run, $0.forward, $0.rows) }
        }
    }

    /// A clip whose reader waits at `holdAt` frames handed over until `release()`.
    final class Held {
        let clip: Clip
        private let gate = DispatchSemaphore(value: 0)
        private let reached = DispatchSemaphore(value: 0)
        private var handed = 0

        init(_ clip: Clip, holdAt: Int) {
            self.clip = clip
            clip.beforeFrame = { [unowned self] in
                self.handed += 1
                if self.handed == holdAt {
                    self.reached.signal()
                    self.gate.wait()
                }
            }
        }

        /// Wait until the reader is held.
        func waitUntilHeld() {
            XCTAssertEqual(reached.wait(timeout: .now() + 10), .success, "the track never got to the held frame")
        }

        func release() {
            gate.signal()
        }
    }

    let seen = Seen()
    var clips: [String: () throws -> FrameReader] = [:]
    /// Whether each run opened its video as equirectangular, in order.
    private var openedAsSphere: [Bool] = []
    lazy var jobs = TrackJobs(events: seen.events) { [unowned self] request, _ in
        self.openedAsSphere.append(request.sphere)
        return try XCTUnwrap(self.clips[request.video], "no clip named \(request.video)")()
    }

    func request(_ video: String, stream: Bool = false, startTimeMs: Double = 1000) throws -> TrackRequest {
        try TrackRequest(["video": video, "startTimeMs": startTimeMs, "points": [["x": 0.4, "y": 0.5]], "stream": stream]) { _ in nil }
    }

    func state(_ id: String) -> String {
        jobs.job(id)["state"] as? String ?? ""
    }

    func wait(_ id: String, toBe state: String, within seconds: Double = 20, file: StaticString = #filePath, line: UInt = #line) {
        let deadline = Date().addingTimeInterval(seconds)
        // A job that has ended stays as it ended, so waiting longer cannot bring the state wanted.
        while self.state(id) != state && !["done", "failed", "cancelled"].contains(self.state(id)) && Date() < deadline { usleep(2_000) }
        XCTAssertEqual(self.state(id), state, file: file, line: line)
    }

    /// Let every event sent so far be delivered.
    func settle(_ id: String, until states: [String], file: StaticString = #filePath, line: UInt = #line) {
        let deadline = Date().addingTimeInterval(10)
        while seen.states(id) != states && Date() < deadline { usleep(2_000) }
        XCTAssertEqual(seen.states(id), states, file: file, line: line)
    }

    func testATrackRunsToAPathAndReportsItsStates() throws {
        clips["a"] = { Clip(60) }
        let id = jobs.add(try request("a"))
        XCTAssertEqual(id.count, 36)
        wait(id, toBe: "done")
        let job = jobs.job(id)
        XCTAssertEqual(job["jobId"] as? String, id)
        XCTAssertEqual(job["progress"] as? Double, 1)
        XCTAssertNil(job["failure"])
        let path = try XCTUnwrap(job["path"] as? [String: Any])
        XCTAssertEqual(path["startTimeMs"] as? Double, 999.99)
        XCTAssertEqual((path["rows"] as? [[String: Any]])?.count, 60)
        settle(id, until: ["queued", "running", "done"])
        let progress = seen.progress(id)
        XCTAssertEqual(progress.last?.progress, 1)
        XCTAssertTrue(progress.allSatisfy { $0.progress >= 0 && $0.progress <= 1 && $0.failure == nil })
        XCTAssertTrue(seen.rows(id).isEmpty, "no row events unless streaming is asked for")
    }

    func testAnUnknownIdIsUnknown() {
        let job = jobs.job("no-such-job")
        XCTAssertEqual(job["state"] as? String, "unknown")
        XCTAssertEqual(job["progress"] as? Double, 0)
        XCTAssertNil(job["path"])
        jobs.cancel("no-such-job")
        XCTAssertEqual(state("no-such-job"), "unknown")
    }

    func testTracksRunOneAtATimeInTheOrderAsked() throws {
        let held = Held(Clip(60), holdAt: 20)
        clips["a"] = { held.clip }
        clips["b"] = { Clip(60) }
        let a = jobs.add(try request("a"))
        held.waitUntilHeld()
        let b = jobs.add(try request("b"))
        XCTAssertEqual(state(a), "running")
        XCTAssertEqual(state(b), "queued")
        XCTAssertEqual(jobs.job(b)["progress"] as? Double, 0)
        let progress = try XCTUnwrap(jobs.job(a)["progress"] as? Double)
        XCTAssertTrue(progress > 0 && progress < 1, "\(progress)")
        XCTAssertNil(jobs.job(a)["path"], "no path until the track is done")
        held.release()
        wait(b, toBe: "done")
        XCTAssertEqual(state(a), "done")
        settle(b, until: ["queued", "running", "done"])
    }

    func testStreamingHandsOverTheRowsThePathHolds() throws {
        clips["a"] = { Clip(90, lostFrom: 70) }
        let id = jobs.add(try request("a", stream: true))
        wait(id, toBe: "done")
        settle(id, until: ["queued", "running", "done"])
        let batches = seen.rows(id)
        XCTAssertTrue(batches.allSatisfy { $0.run == 1 })
        let firstBackward = try XCTUnwrap(batches.firstIndex { !$0.forward })
        XCTAssertTrue(batches[..<firstBackward].allSatisfy(\.forward) && batches[firstBackward...].allSatisfy { !$0.forward },
                      "forwards first, then the part before the start frame")
        let forward = batches.filter(\.forward).flatMap(\.rows), backward = batches.filter { !$0.forward }.flatMap(\.rows)
        XCTAssertEqual(forward.first?.timeUs, 30 * Clip.frameUs)
        XCTAssertEqual(forward.last?.anyTracked, false)
        let path = try XCTUnwrap(jobs.job(id)["path"] as? [String: Any])
        let rows = try XCTUnwrap(path["rows"] as? [[String: Any]])
        XCTAssertEqual(rows.compactMap { $0["timeMs"] as? Double }, (backward.reversed() + forward).map { Double($0.timeUs) / 1000 })
        XCTAssertEqual(rows.last?["state"] as? String, "lost")
    }

    func testCancellingARunningTrackLeavesItCancelledWithNoPath() throws {
        let held = Held(Clip(60), holdAt: 20)
        clips["a"] = { held.clip }
        clips["b"] = { Clip(60) }
        let a = jobs.add(try request("a", stream: true))
        held.waitUntilHeld()
        let b = jobs.add(try request("b"))
        jobs.cancel(a)
        XCTAssertEqual(state(a), "cancelled")
        XCTAssertNil(jobs.job(a)["path"])
        let rowsBefore = seen.rows(a).count
        held.release()
        // The track behind it runs; the cancelled one stays cancelled and sends nothing more.
        wait(b, toBe: "done")
        XCTAssertEqual(state(a), "cancelled")
        settle(a, until: ["queued", "running", "cancelled"])
        XCTAssertEqual(seen.rows(a).count, rowsBefore)
        // Cancelling a job that has ended releases it.
        jobs.cancel(a)
        XCTAssertEqual(state(a), "unknown")
    }

    func testCancellingAQueuedTrackMeansItNeverRuns() throws {
        let held = Held(Clip(60), holdAt: 20)
        clips["a"] = { held.clip }
        clips["b"] = { Clip(60) }
        let a = jobs.add(try request("a"))
        held.waitUntilHeld()
        let b = jobs.add(try request("b"))
        jobs.cancel(b)
        XCTAssertEqual(state(b), "cancelled")
        held.release()
        wait(a, toBe: "done")
        settle(b, until: ["queued", "cancelled"])
        XCTAssertEqual(state(b), "cancelled")
    }

    func testCancellingAFinishedTrackReleasesItsPath() throws {
        clips["a"] = { Clip(30) }
        let id = jobs.add(try request("a", startTimeMs: 0))
        wait(id, toBe: "done")
        jobs.cancel(id)
        XCTAssertEqual(state(id), "unknown")
        XCTAssertNil(jobs.job(id)["path"])
    }

    func testATrackFromADetectionReportsItsLabelUntilItIsReleased() throws {
        clips["a"] = { Clip(30) }
        let detected = try TrackRequest(["video": "a", "startTimeMs": 0, "subject": [
            "label": "chair", "confidence": 0.8, "box": ["x": 0.3, "y": 0.3, "width": 0.4, "height": 0.4]
        ]]) { _ in nil }
        let id = jobs.add(detected)
        XCTAssertEqual(jobs.job(id)["label"] as? String, "chair")
        wait(id, toBe: "done")
        XCTAssertEqual(jobs.job(id)["label"] as? String, "chair")
        jobs.cancel(id)
        XCTAssertNil(jobs.job(id)["label"])
        let drawn = jobs.add(try request("a", startTimeMs: 0))
        XCTAssertNil(jobs.job(drawn)["label"])
    }

    func testNothingToFollowFailsTheTrackAndSaysWhichPoint() throws {
        let flat = Clip(60)
        flat.repaint { $0 = [UInt8](repeating: 100, count: $0.count) }
        clips["flat"] = { flat }
        let id = jobs.add(try request("flat"))
        wait(id, toBe: "failed")
        let job = jobs.job(id)
        XCTAssertNil(job["path"])
        let failure = try XCTUnwrap(job["failure"] as? [String: Any])
        XCTAssertEqual(failure["reason"] as? String, "nothing-to-follow")
        XCTAssertEqual(failure["message"] as? String, "Nothing to follow under point 1")
        XCTAssertEqual(failure["point"] as? Int, 0)
        settle(id, until: ["queued", "running", "failed"])
        XCTAssertEqual(seen.progress(id).last?.failure?.reason, "nothing-to-follow")
        XCTAssertLessThanOrEqual(flat.handed.count, 4, "decided from the start frame, before other footage is read")
    }

    func testNothingToFollowFailsATrackWhileItIsStillQueued() throws {
        let held = Held(Clip(60), holdAt: 20)
        let flat = Clip(60)
        flat.repaint { $0 = [UInt8](repeating: 100, count: $0.count) }
        clips["a"] = { held.clip }
        clips["flat"] = { flat }
        let a = jobs.add(try request("a"))
        held.waitUntilHeld()
        let b = jobs.add(try request("flat"))
        wait(b, toBe: "failed")
        XCTAssertEqual(state(a), "running", "the first track is still running")
        XCTAssertEqual((jobs.job(b)["failure"] as? [String: Any])?["reason"] as? String, "nothing-to-follow")
        held.release()
        wait(a, toBe: "done")
        settle(b, until: ["queued", "failed"])
    }

    func testAFileThatIsNotVideoFailsTheTrack() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID().uuidString).mp4")
        try Data("not a video".utf8).write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let files = TrackJobs(events: seen.events)
        let id = files.add(try request(url.path))
        let deadline = Date().addingTimeInterval(20)
        while files.job(id)["state"] as? String != "failed" && Date() < deadline { usleep(2_000) }
        let job = files.job(id)
        XCTAssertEqual(job["state"] as? String, "failed")
        XCTAssertNil(job["path"])
        let failure = try XCTUnwrap(job["failure"] as? [String: Any])
        XCTAssertEqual(failure["reason"] as? String, "unreadable-video")
        XCTAssertEqual(failure["message"] as? String, "The device cannot read this file as video: no video track")
        XCTAssertNil(failure["point"])
    }

    func testATrackStoppedByTheBackgroundStartsAgainFromTheBeginning() throws {
        let held = Held(Clip(60), holdAt: 20)
        var opened = 0
        clips["a"] = {
            opened += 1
            return opened == 1 ? held.clip : Clip(60)
        }
        let id = jobs.add(try request("a", stream: true))
        held.waitUntilHeld()
        jobs.setBackground(true)
        XCTAssertEqual(state(id), "queued")
        XCTAssertNil(jobs.job(id)["path"])
        held.release()
        settle(id, until: ["queued", "running", "queued"])
        XCTAssertEqual(state(id), "queued", "nothing runs in the background")
        jobs.setBackground(false)
        wait(id, toBe: "done")
        settle(id, until: ["queued", "running", "queued", "running", "done"])

        // The second run's rows are the whole path; the first run's stop where it was stopped.
        let batches = seen.rows(id)
        XCTAssertEqual(Set(batches.map(\.run)), [1, 2])
        XCTAssertLessThan(batches.filter { $0.run == 1 }.flatMap(\.rows).count, 30)
        let again = batches.filter { $0.run == 2 }
        let rows = again.filter { !$0.forward }.flatMap(\.rows).reversed() + again.filter(\.forward).flatMap(\.rows)
        let path = try XCTUnwrap(jobs.job(id)["path"] as? [String: Any])
        XCTAssertEqual((path["rows"] as? [[String: Any]])?.compactMap { $0["timeMs"] as? Double }, rows.map { Double($0.timeUs) / 1000 })
        XCTAssertEqual(rows.count, 60)
    }

    /// A video read through the decoder, whose reader waits at its `holdAt`th frame until `release()`.
    private final class HeldVideo: FrameReader {
        private let video: FrameReader
        private let holdAt: Int
        private let gate = DispatchSemaphore(value: 0)
        private let reached = DispatchSemaphore(value: 0)
        private var handed = 0

        init(_ video: FrameReader, holdAt: Int) {
            self.video = video
            self.holdAt = holdAt
        }

        var durationUs: Int64 { video.durationUs }
        var width: Int { video.width }
        var height: Int { video.height }

        func read(fromUs: Int64, toUs: Int64, minGapUs: Int64, _ body: (LumaFrame) throws -> Bool) throws {
            try video.read(fromUs: fromUs, toUs: toUs, minGapUs: minGapUs) { frame in
                handed += 1
                if handed == holdAt {
                    reached.signal()
                    gate.wait()
                }
                return try body(frame)
            }
        }

        func waitUntilHeld() {
            XCTAssertEqual(reached.wait(timeout: .now() + 20), .success, "the track never got to the held frame")
        }

        func release() {
            gate.signal()
        }
    }

    func testAnEquirectangularTrackStoppedByTheBackgroundKeepsItsProjection() throws {
        let root = try ModelRunTests.root()
        let url = root.appendingPathComponent("test-fixtures/sphere/edge.mp4")
        let truth = try XCTUnwrap(try JSONSerialization.jsonObject(
            with: Data(contentsOf: root.appendingPathComponent("test-fixtures/sphere/edge.json"))) as? [String: Any])
        let box = try XCTUnwrap((truth["frames"] as? [[String: Any]])?.first?["box"])
        var opened = 0
        var held: HeldVideo?
        clips[url.path] = {
            opened += 1
            let video = try VideoFrames(url: url, shortSide: VideoFrames.sphereShortSide)
            guard opened == 1 else { return video }
            held = HeldVideo(video, holdAt: 10)
            return held!
        }
        let request = try TrackRequest(["video": url.path, "startTimeMs": 0, "projection": "equirectangular", "box": box],
                                       durationMs: { VideoFrames.durationMs(TrackRequest.fileURL($0)) },
                                       shownSize: { VideoFrames.shownSize(TrackRequest.fileURL($0)) })
        let id = jobs.add(request)
        let deadline = Date().addingTimeInterval(20)
        while held == nil && Date() < deadline { usleep(2_000) }
        try XCTUnwrap(held).waitUntilHeld()
        jobs.setBackground(true)
        held?.release()
        settle(id, until: ["queued", "running", "queued"])
        jobs.setBackground(false)
        // A hosted CI runner has no GPU and reads the 360° frames several times slower than a Mac.
        wait(id, toBe: "done", within: 300)
        XCTAssertEqual(openedAsSphere, [true, true], "both runs read the video as equirectangular")
        let rows = try XCTUnwrap((jobs.job(id)["path"] as? [String: Any])?["rows"] as? [[String: Any]])
        XCTAssertEqual(rows.count, 91)
        XCTAssertTrue(rows.allSatisfy { $0["yaw"] is Double && $0["fieldOfView"] is Double }, "every row of the second run is on the sphere")
    }
}
