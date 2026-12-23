import XCTest
@testable import VideoObjectTrackingCore

/// Find-again over generated frames with a scripted detector: one `lost` row, no rows across the
/// gap, one `recovered` row on the subject and `tracked` rows after, both ways from the start
/// frame; the second object of another look left alone; the limit; the label of a drawn box; and
/// the detector failing or the track stopping while it runs. `FindAgainTest.java` runs the same
/// cases on Android.
final class FindAgainTests: XCTestCase {
    /// What a run told its listener.
    private final class Heard {
        var labels: [String] = []
        var off: [String] = []
        var streamed: [TrackRow] = []
        var stop = false

        var heardLost: Bool { streamed.contains { !$0.anyTracked } }

        var listener: TrackRun.Listener {
            var listener = TrackRun.Listener()
            listener.stopped = { [unowned self] in self.stop }
            listener.label = { [unowned self] in self.labels.append($0) }
            listener.rows = { [unowned self] _, batch in self.streamed += batch }
            listener.findAgainOff = { [unowned self] reason, message in
                XCTAssertFalse(message.isEmpty)
                self.off.append(reason)
            }
            return listener
        }
    }

    private struct Broken: Error {}

    private final class Counter {
        var runs = 0
    }

    private func scripted(_ scene: CoverScene, _ counter: Counter = Counter()) -> FindAgain.Detector {
        { frame, label, _ in
            counter.runs += 1
            return scene.detections(CoverScene.frameAt(frame.timeUs), label)
        }
    }

    private func run(_ scene: CoverScene, _ startFrame: Int, _ box: [Float], _ detector: FindAgain.Detector?, _ label: String?,
                     maxGapUs: Int64 = .max, heard: Heard = Heard()) throws -> TrackPath {
        let settings = detector.map {
            TrackRun.FindAgainSettings(detector: $0, label: label, threshold: FindAgain.defaultThreshold, maxGapUs: maxGapUs)
        }
        let track = TrackRun(open: { scene }, subject: .box(x: box[0], y: box[1], width: box[2], height: box[3]),
                             seedUs: CoverScene.timeUs(startFrame), startUs: 0, endUs: scene.durationUs, findAgain: settings)
        return try track.run(scene, heard.listener)
    }

    private func state(_ row: TrackRow) -> String {
        row.recovered ? "recovered" : row.anyTracked ? "tracked" : "lost"
    }

    /// The rows' states in time order, runs of tracked rows as one `tracked`.
    private func shape(_ rows: [TrackRow]) -> [String] {
        var shape: [String] = []
        for row in rows {
            let s = state(row)
            if s == "tracked" && shape.last == "tracked" { continue }
            shape.append(s)
        }
        return shape
    }

    private func only(_ rows: [TrackRow], _ state: String, file: StaticString = #filePath, line: UInt = #line) throws -> TrackRow {
        let found = rows.filter { self.state($0) == state }
        XCTAssertEqual(found.count, 1, "one \(state) row", file: file, line: line)
        return try XCTUnwrap(found.first, file: file, line: line)
    }

    private func centreInside(_ row: TrackRow, _ truth: [Float]) -> Bool {
        let cx = row.values[0] + row.values[2] / 2
        let cy = row.values[1] + row.values[3] / 2
        return cx >= truth[0] && cx <= truth[0] + truth[2] && cy >= truth[1] && cy <= truth[1] + truth[3]
    }

    private func row(_ rows: [TrackRow], at timeUs: Int64) -> TrackRow? {
        rows.min { abs($0.timeUs - timeUs) < abs($1.timeUs - timeUs) }
    }

    /// The bounds asked of a cover clip, held on the generated scene: lost within 0.5 s of being
    /// hidden, found within 1 s of being back, on the subject then and 1 s later.
    private func holdsTheBounds(_ scene: CoverScene, _ rows: [TrackRow], forward: Bool) throws {
        let lost = try only(rows, "lost")
        let recovered = try only(rows, "recovered")
        let lostFrame = CoverScene.frameAt(lost.timeUs)
        let foundFrame = CoverScene.frameAt(recovered.timeUs)
        if forward {
            let hidden = scene.firstHidden(0)
            let back = scene.firstBack(hidden)
            XCTAssertLessThanOrEqual(lost.timeUs, CoverScene.timeUs(hidden) + 500_000, "lost \(lostFrame), hidden \(hidden)")
            XCTAssertLessThanOrEqual(recovered.timeUs, CoverScene.timeUs(back) + 1_000_000, "found \(foundFrame), back \(back)")
            XCTAssertGreaterThan(foundFrame, lostFrame)
        } else {
            XCTAssertLessThan(foundFrame, lostFrame)
        }
        XCTAssertTrue(centreInside(recovered, scene.box(foundFrame)), "found on the subject")
        XCTAssertTrue(recovered.confidence >= FindAgain.defaultThreshold && recovered.confidence <= 1)
        let detected = try XCTUnwrap(scene.detections(foundFrame, CoverScene.label).first)
        XCTAssertEqual(recovered.values, FindAgain.box(of: detected), "the recovered row's box is the detection's")
        let later = recovered.timeUs + (forward ? 1_000_000 : -1_000_000)
        let after = try XCTUnwrap(row(rows, at: later))
        XCTAssertTrue(after.anyTracked && abs(after.timeUs - later) < 40_000, "tracked 1 s after the recovered row")
        XCTAssertTrue(centreInside(after, scene.box(CoverScene.frameAt(after.timeUs))), "still on the subject 1 s after")
    }

    func testASubjectHiddenAndBackIsLostOnceAndRecoveredForwards() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let counter = Counter()
        let rows = try run(scene, 0, scene.box(0), scripted(scene, counter), CoverScene.label).rows
        XCTAssertEqual(shape(rows), ["tracked", "lost", "recovered", "tracked"])
        let lost = try only(rows, "lost")
        let recovered = try only(rows, "recovered")
        XCTAssertFalse(rows.contains { $0.timeUs > lost.timeUs && $0.timeUs < recovered.timeUs }, "no rows across the gap")
        try holdsTheBounds(scene, rows, forward: true)
        XCTAssertEqual(rows.last?.values[2], recovered.values[2], "rows after it keep the detection's size")
        // About every 0.2 s of video, and once on the start frame for its look.
        XCTAssertTrue((18...24).contains(counter.runs), "the detector ran \(counter.runs) times")
    }

    func testTheLostRowIsStreamedBeforeTheSubjectIsLookedFor() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let heard = Heard()
        // Each detector run's time, and whether the listener had a lost row by then.
        var runs: [(timeUs: Int64, heardLost: Bool)] = []
        let detector: FindAgain.Detector = { frame, label, _ in
            runs.append((frame.timeUs, heard.heardLost))
            return scene.detections(CoverScene.frameAt(frame.timeUs), label)
        }
        let rows = try run(scene, 0, scene.box(0), detector, CoverScene.label, heard: heard).rows
        let lost = try only(rows, "lost")
        let recovered = try only(rows, "recovered")
        let inGap = runs.filter { $0.timeUs > lost.timeUs && $0.timeUs <= recovered.timeUs }
        XCTAssertGreaterThan(inGap.count, 1, "the detector ran in the gap")
        for run in inGap {
            XCTAssertTrue(run.heardLost, "the lost row was heard before the run at \(run.timeUs) µs")
        }
    }

    func testItWorksTheSameBackwards() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let start = 120
        let rows = try run(scene, start, scene.box(start), scripted(scene), CoverScene.label).rows
        // In time order going back: tracked, recovered, a gap, lost, tracked to the start frame.
        XCTAssertEqual(shape(rows), ["tracked", "recovered", "lost", "tracked"])
        let lost = try only(rows, "lost")
        let recovered = try only(rows, "recovered")
        let hidden = try XCTUnwrap(stride(from: start, through: 0, by: -1).first { scene.visible($0) <= 0 })
        let back = try XCTUnwrap(stride(from: hidden, through: 0, by: -1).first { scene.visible($0) >= 1 })
        XCTAssertGreaterThanOrEqual(lost.timeUs, CoverScene.timeUs(hidden) - 500_000, "lost within 0.5 s of hidden")
        XCTAssertGreaterThanOrEqual(recovered.timeUs, CoverScene.timeUs(back) - 1_000_000, "found within 1 s of back")
        try holdsTheBounds(scene, rows, forward: false)
    }

    func testASubjectLostTwiceIsFoundTwice() throws {
        let scene = CoverScene(150, startX: 4, speed: 1, covers: [(40, 74), (98, 132)], second: nil)
        let rows = try run(scene, 0, scene.box(0), scripted(scene), CoverScene.label).rows
        XCTAssertEqual(shape(rows), ["tracked", "lost", "recovered", "tracked", "lost", "recovered", "tracked"])
    }

    func testTheSecondObjectOfAnotherLookIsNotTakenForTheSubject() throws {
        let scene = CoverScene.one(130, withSecond: true)
        let rows = try run(scene, 0, scene.box(0), scripted(scene), CoverScene.label).rows
        XCTAssertEqual(shape(rows), ["tracked", "lost", "recovered", "tracked"])
        let secondX = try XCTUnwrap(scene.second).x / Float(CoverScene.w)
        for row in rows where row.anyTracked {
            XCTAssertFalse(abs(row.values[0] - secondX) < 0.02 && row.values[1] > 0.5, "never on the second object")
        }
        let recovered = try only(rows, "recovered")
        XCTAssertTrue(centreInside(recovered, scene.box(CoverScene.frameAt(recovered.timeUs))))
    }

    func testASubjectThatNeverComesBackEndsAtItsLostRow() throws {
        // The cover reaches the right edge: the square never comes out.
        let scene = CoverScene(120, startX: 10, speed: 1.5, covers: [(70, 160)], second: (20, 60))
        let counter = Counter()
        let rows = try run(scene, 0, scene.box(0), scripted(scene, counter), CoverScene.label).rows
        XCTAssertEqual(shape(rows), ["tracked", "lost"])
        XCTAssertEqual(rows.last.map(state), "lost", "the lost row is the last")
        // It looked to the end of the range.
        XCTAssertGreaterThanOrEqual(counter.runs, 18)
    }

    func testTheLimitEndsTheSideAndTheOtherSideStillRuns() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let start = 30
        // The square is out of sight for longer than 0.3 s.
        let rows = try run(scene, start, scene.box(start), scripted(scene), CoverScene.label, maxGapUs: 300_000).rows
        XCTAssertEqual(shape(rows), ["tracked", "lost"])
        XCTAssertEqual(rows.first?.timeUs, 0, "the backward side ran to the beginning")
        let lost = try only(rows, "lost")
        XCTAssertEqual(rows.last, lost, "the lost row ends the path")
        // Each loss has the whole limit: two covers, each crossed within it, are both found again.
        let twice = CoverScene(150, startX: 4, speed: 3, covers: [(40, 70), (100, 130)], second: nil)
        let both = try run(twice, 0, twice.box(0), scripted(twice), CoverScene.label, maxGapUs: 700_000).rows
        XCTAssertEqual(shape(both), ["tracked", "lost", "recovered", "tracked", "lost", "recovered", "tracked"])
    }

    func testADrawnBoxTakesTheLabelOfTheDetectionUnderIt() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let heard = Heard()
        var loose = scene.box(0)
        loose[0] -= 0.02
        loose[2] += 0.04
        loose[3] += 0.05
        let rows = try run(scene, 0, loose, scripted(scene), nil, heard: heard).rows
        XCTAssertEqual(heard.labels, [CoverScene.label])
        XCTAssertTrue(heard.off.isEmpty)
        XCTAssertTrue(shape(rows).contains("recovered"))
    }

    func testADrawnBoxWithNothingUnderItTracksWithoutFindAgain() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let heard = Heard()
        let elsewhere: [Float] = [0.05, 0.6, 0.2, 0.3]
        let counter = Counter()
        let with = try run(scene, 0, elsewhere, scripted(scene, counter), nil, heard: heard)
        let without = try run(scene, 0, elsewhere, nil, nil)
        XCTAssertEqual(heard.off, [FindAgain.offNoDetection])
        XCTAssertTrue(heard.labels.isEmpty)
        XCTAssertEqual(counter.runs, 1, "only the start frame")
        XCTAssertEqual(with, without)
    }

    func testADetectionOfALabelTheModelLacksTracksWithoutFindAgain() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let heard = Heard()
        let counter = Counter()
        // A detection from another model: this one never finds its label.
        let with = try run(scene, 0, scene.box(0), scripted(scene, counter), "giraffe", heard: heard)
        let without = try run(scene, 0, scene.box(0), nil, nil)
        XCTAssertEqual(heard.off, [FindAgain.offNoDetection])
        XCTAssertEqual(counter.runs, 1, "only the start frame")
        XCTAssertEqual(with, without)
    }

    func testADetectorThatFailsWhileLookingLeavesThePathEndedAndTheRunDone() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let heard = Heard()
        // Half a second into the stretch where the square is hidden, after its lost row.
        let looking = scene.firstHidden(0) + 15
        let failing: FindAgain.Detector = { frame, label, _ in
            if CoverScene.frameAt(frame.timeUs) > looking { throw Broken() }
            return scene.detections(CoverScene.frameAt(frame.timeUs), label)
        }
        let rows = try run(scene, 0, scene.box(0), failing, CoverScene.label, heard: heard).rows
        XCTAssertEqual(heard.off, [FindAgain.offDetector])
        XCTAssertEqual(shape(rows), ["tracked", "lost"])
    }

    func testADetectorThatFailsWhileTrackingLeavesThePlainTrack() throws {
        let scene = CoverScene.one(60, withSecond: false)
        let heard = Heard()
        let failing: FindAgain.Detector = { frame, label, _ in
            if frame.timeUs > 0 { throw Broken() }
            return scene.detections(0, label)
        }
        let path = try run(scene, 0, scene.box(0), failing, CoverScene.label, heard: heard)
        XCTAssertEqual(heard.off, [FindAgain.offDetector])
        XCTAssertEqual(path.startUs, 0)
        XCTAssertFalse(shape(path.rows).contains("recovered"))
    }

    func testAStopDuringADetectorRunIsAStopNotAFailure() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let heard = Heard()
        let stopping: FindAgain.Detector = { frame, label, _ in
            if frame.timeUs > 1_000_000 {
                heard.stop = true
                throw Broken()
            }
            return scene.detections(CoverScene.frameAt(frame.timeUs), label)
        }
        XCTAssertThrowsError(try run(scene, 0, scene.box(0), stopping, CoverScene.label, heard: heard)) {
            XCTAssertTrue($0 is TrackStopped)
        }
        XCTAssertTrue(heard.off.isEmpty)
    }

    func testWithoutFindAgainThePathEndsWhereTheTrackerLosesIt() throws {
        let scene = CoverScene.one(130, withSecond: false)
        let shape = shape(try run(scene, 0, scene.box(0), nil, nil).rows)
        XCTAssertFalse(shape.contains("recovered"))
        XCTAssertLessThanOrEqual(shape.count, 2)
    }

    func testTheRecoveredRowReadsAsRecovered() {
        let recovered = TrackRow.recovered(timeUs: 1_000_000, box: [0.1, 0.2, 0.3, 0.4], likeness: 0.8125).json
        XCTAssertEqual(recovered["timeMs"] as? Double, 1000)
        XCTAssertEqual(recovered["state"] as? String, "recovered")
        XCTAssertEqual(recovered["confidence"] as? Double, 0.813)
        XCTAssertEqual(recovered["box"] as? [String: Double], ["x": 0.1, "y": 0.2, "width": 0.3, "height": 0.4])
        let lost = TrackRow.lost(timeUs: 2_000_000).json
        XCTAssertEqual(lost["state"] as? String, "lost")
        XCTAssertEqual(lost["confidence"] as? Double, 0)
        XCTAssertNil(lost["box"])
    }
}
