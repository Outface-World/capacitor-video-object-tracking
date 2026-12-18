import XCTest
@testable import VideoObjectTrackingCore

/// A whole track over generated frames: forwards then backwards from the start frame, backwards
/// in pieces, the range respected, each side ending with one lost row, each point ending on its
/// own, the rows handed over as they are tracked, and the failures it reports instead of a path.
final class TrackRunTests: XCTestCase {
    private static let frameUs = Clip.frameUs
    private static let frameBytes = Clip.w * Clip.h

    private func points(_ coords: [Float], startTimeUs: Int64, rangeStartUs: Int64 = 0, rangeEndUs: Int64 = .max,
                        buffer: Int = TrackRun.bufferBytes) -> TrackRun {
        TrackRun(open: { throw Unreadable("not opened in this test") }, subject: .points(coords), seedUs: startTimeUs,
                 startUs: rangeStartUs, endUs: rangeEndUs, bufferBytes: buffer)
    }

    private func failure(_ body: () throws -> Void, file: StaticString = #filePath, line: UInt = #line) -> TrackFailure? {
        do {
            try body()
            XCTFail("expected a failure", file: file, line: line)
        } catch let failure as TrackFailure {
            return failure
        } catch {
            XCTFail("\(error)", file: file, line: line)
        }
        return nil
    }

    func testTracksForwardsThenBackwardsFromTheStartFrameAcrossPieces() throws {
        let clip = Clip(90)
        // Room for ten frames a piece, so going back from 1.5 s takes several.
        let rows = try points([Clip.nx(70), 0.5], startTimeUs: 1_500_000, buffer: 10 * Self.frameBytes)
            .run(clip, TrackRun.Listener()).rows
        XCTAssertEqual(rows.count, 90)
        XCTAssertEqual(rows[0].timeUs, 0)
        XCTAssertEqual(rows[89].timeUs, 89 * Self.frameUs)
        XCTAssertTrue(rows.allSatisfy(\.anyTracked), "followed the whole way")
        // The start frame on its own, then forwards in one read, then 1.5 s back in pieces of ten frames.
        XCTAssertEqual(clip.reads, 1 + 1 + 5, "read in pieces")
        XCTAssertGreaterThan(clip.calls[1].from, 1_500_000 - Self.frameUs, "forwards is read before anything behind the start frame")
        XCTAssertLessThanOrEqual(clip.mostBefore(1_500_000 - Self.frameUs), 10, "no piece holds more than fits")
        // Where it is at the start and the end: the texture moved 1.5 px a frame.
        XCTAssertEqual(rows[0].values[0], Clip.nx(70 - 1.5 * 45), accuracy: 0.6 / Float(Clip.w))
        XCTAssertEqual(rows[89].values[0], Clip.nx(70 + 1.5 * 44), accuracy: 0.6 / Float(Clip.w))
    }

    func testTheStartFrameIsTheFrameShownAtTheStartTime() throws {
        // 0.51 s falls between frames 15 (0.4999 s) and 16 (0.5333 s): frame 15 is showing.
        let path = try points([0.5, 0.5], startTimeUs: 510_000).run(Clip(30), TrackRun.Listener())
        XCTAssertEqual(path.json["startTimeMs"] as? Double, 499.995)
        // The same when the range begins at the start time: the frame showing, not the next one.
        let rows = try points([0.5, 0.5], startTimeUs: 510_000, rangeStartUs: 510_000).run(Clip(30), TrackRun.Listener()).rows
        XCTAssertEqual(rows[0].timeUs, 15 * Self.frameUs)
    }

    func testTheStartFrameIsKeptOnFootageFasterThanTheSampling() throws {
        // 60 fps: thinning to 30 a second counted from a piece's start would keep only even frames.
        let frameUs: Int64 = 16_667
        let startUs = 61 * frameUs
        let rows = try points([0.5, 0.5], startTimeUs: startUs).run(Clip(120, frameUs: frameUs), TrackRun.Listener()).rows
        let start = try XCTUnwrap(rows.firstIndex { $0.timeUs == startUs }, "the start frame is a row")
        XCTAssertTrue(rows[start].anyTracked)
        // The first row forwards is the next frame at least 30 ms on.
        let gap = rows[start + 1].timeUs - startUs
        XCTAssertTrue(gap >= 30_000 && gap < 34_000)
        // Backwards too, counted from the start frame: frames 59, 57, … until the point slides
        // out of the picture, where one lost row ends that side.
        XCTAssertGreaterThanOrEqual(start, 20)
        XCTAssertFalse(rows[0].anyTracked)
        for k in 1...start {
            XCTAssertEqual(rows[start - k].timeUs, Int64(61 - 2 * k) * frameUs, "row \(k) back")
            if k < start { XCTAssertTrue(rows[start - k].anyTracked) }
        }
    }

    func testGoingBackStopsReadingAtTheLoss() throws {
        // 8 s; the picture before frame 150 (5 s) is another one, so going back from the start
        // frame at 156 the point is lost on frame 149.
        let clip = Clip(240, lostBefore: 150, speed: 0.3)
        let rows = try points([0.5, 0.5], startTimeUs: 156 * Self.frameUs).run(clip, TrackRun.Listener()).rows
        let lostAt = 149 * Self.frameUs
        XCTAssertEqual(rows[0].timeUs, lostAt, "the path begins with the lost row")
        XCTAssertFalse(rows[0].anyTracked)
        XCTAssertEqual(rows[1].timeUs, 150 * Self.frameUs)
        XCTAssertTrue(rows[1].anyTracked)
        let earliest = try XCTUnwrap(clip.handed.min())
        XCTAssertLessThanOrEqual(lostAt - earliest, TrackRun.pieceUs, "read at most a piece past the loss")
        XCTAssertGreaterThan(earliest, 2_500_000, "nowhere near the start of the range")
    }

    func testGoingBackReadsAllTheWayWhenNothingIsLost() throws {
        let rows = try points([0.5, 0.5], startTimeUs: 200 * Self.frameUs).run(Clip(240, speed: 0.3), TrackRun.Listener()).rows
        XCTAssertEqual(rows[0].timeUs, 0)
        XCTAssertEqual(rows.count, 240)
        XCTAssertTrue(rows.allSatisfy(\.anyTracked), "no lost row when the subject is followed to both ends")
    }

    func testDenseFootageGetsShorterPiecesAndTheSameSampling() throws {
        // 240 fps, room for 20 frames: a 2 s piece would hold 480.
        let frameUs: Int64 = 4_167
        let clip = Clip(600, frameUs: frameUs, speed: 0.15)
        let startUs = 400 * frameUs
        let rows = try points([0.5, 0.5], startTimeUs: startUs, buffer: 20 * Self.frameBytes).run(clip, TrackRun.Listener()).rows
        XCTAssertLessThanOrEqual(clip.mostBefore(startUs), 21, "held at most what fits, and one over")
        let start = try XCTUnwrap(rows.firstIndex { $0.timeUs == startUs })
        // Every eighth frame (33 ms) back from the start frame, to the beginning.
        for k in 1...start {
            XCTAssertEqual(rows[start - k].timeUs, Int64(400 - 8 * k) * frameUs, "row \(k) back")
        }
        XCTAssertEqual(400 - 8 * start, 0)
    }

    func testNothingToFollowIsAnsweredFromTheStartFrameAlone() throws {
        let flat = Clip(90)
        flat.repaint { $0 = [UInt8](repeating: 100, count: $0.count) }
        let startUs = 45 * Self.frameUs
        let failed = failure { _ = try points([0.5, 0.5], startTimeUs: startUs).run(flat, TrackRun.Listener()) }
        XCTAssertEqual(failed?.reason, TrackFailure.nothingToFollow)
        XCTAssertEqual(failed?.message, "Nothing to follow under point 1", "the reason says which point")
        XCTAssertEqual(failed?.point, 0)
        XCTAssertEqual(flat.reads, 1)
        XCTAssertTrue(flat.handed.allSatisfy { $0 <= startUs && startUs - $0 <= 100_000 })
        XCTAssertLessThanOrEqual(flat.handed.count, 4)
    }

    /// A clip whose right half is flat on every frame.
    private func halfFlat(_ count: Int) -> Clip {
        let clip = Clip(count)
        clip.repaint { pixels in
            for y in 0..<Clip.h {
                for x in (Clip.w / 2)..<Clip.w { pixels[y * Clip.w + x] = 100 }
            }
        }
        return clip
    }

    func testTheStartFrameCheckGivesTheSameAnswerAndReadsOnlyTheStartFrame() throws {
        let clip = halfFlat(90)
        let startUs = 45 * Self.frameUs
        // A point on the texture can be followed: no answer, and no more read.
        try points([0.2, 0.5], startTimeUs: startUs).check(clip)
        XCTAssertEqual(clip.reads, 1)
        XCTAssertLessThanOrEqual(clip.handed.count, 4)
        // One on the flat half can't, and is named.
        let failed = failure { try points([0.2, 0.5, 0.8, 0.5], startTimeUs: startUs).check(clip) }
        XCTAssertEqual(failed?.reason, TrackFailure.nothingToFollow)
        XCTAssertEqual(failed?.point, 1)
        // A start time with no frame is still unreadable.
        let empty = failure { try points([0.5, 0.5], startTimeUs: 0).check(Clip(0)) }
        XCTAssertEqual(empty?.reason, TrackFailure.unreadableVideo)
    }

    func testSparseFootageStartsOnTheLastFrameBeforeAGap() throws {
        // No frames from 0.5 s to 3.5 s: at 3 s the frame showing is the one at about 0.5 s,
        // 2.5 s back, past the first two looks.
        let clip = Clip(150)
        clip.frames.removeAll { $0.timeUs > 500_000 && $0.timeUs < 3_500_000 }
        let path = try points([0.6, 0.5], startTimeUs: 3_000_000).run(clip, TrackRun.Listener())
        XCTAssertEqual(path.startUs, 499_995)
    }

    func testStaysInsideTheRange() throws {
        let rows = try points([0.4, 0.5], startTimeUs: 1_000_000, rangeStartUs: 500_000, rangeEndUs: 2_000_000)
            .run(Clip(90), TrackRun.Listener()).rows
        let first = try XCTUnwrap(rows.first?.timeUs), last = try XCTUnwrap(rows.last?.timeUs)
        XCTAssertTrue(first >= 500_000 && first < 534_000)
        XCTAssertTrue(last <= 2_000_000 && last > 1_966_000)
    }

    func testASideEndsWithOneLostRowAtTheFirstFrameWithoutTheSubject() throws {
        // The picture changes at frame 60 (2 s): forwards, frame 59 is the last one followed.
        let path = try points([0.3, 0.4, 0.6, 0.6], startTimeUs: 1_000_000).run(Clip(90, lostFrom: 60), TrackRun.Listener())
        let rows = path.rows
        let last = try XCTUnwrap(rows.last)
        XCTAssertEqual(last.timeUs, 60 * Self.frameUs, "no row follows the lost one")
        XCTAssertFalse(last.anyTracked)
        XCTAssertEqual(last.confidence, 0)
        let before = rows[rows.count - 2]
        XCTAssertEqual(before.timeUs, 59 * Self.frameUs)
        XCTAssertEqual(before.tracked, [true, true])
        // The other side is not affected: followed back to the first frame.
        XCTAssertEqual(rows[0].timeUs, 0)
        XCTAssertTrue(rows[0].anyTracked)
        XCTAssertEqual(rows.filter { !$0.anyTracked }.count, 1)
        let json = last.json
        XCTAssertEqual(json["state"] as? String, "lost")
        XCTAssertEqual(json["confidence"] as? Double, 0)
        XCTAssertEqual(json["points"] as? [[String: String]], [["state": "lost"], ["state": "lost"]])
    }

    func testEachPointEndsOnItsOwn() throws {
        // From frame 40 the right half of the picture is another one: the point there is lost,
        // the one on the left is followed to the end.
        let clip = Clip(90, speed: 0.3)
        let other = Clip.texture(2)
        clip.repaint(from: 40) { pixels in
            for y in 0..<Clip.h {
                for x in (Clip.w / 2)..<Clip.w { pixels[y * Clip.w + x] = UInt8(other[y * (Clip.w + 200) + x + 100].rounded()) }
            }
        }
        let rows = try points([Clip.nx(30), 0.5, Clip.nx(120), 0.5], startTimeUs: 0).run(clip, TrackRun.Listener()).rows
        XCTAssertEqual(rows.count, 90, "the track runs to the end on its other point")
        for (f, row) in rows.enumerated() {
            XCTAssertEqual(row.tracked, [true, f < 40], "frame \(f)")
            XCTAssertTrue(row.confidence > 0.5 && row.confidence <= 1)
        }
        let json = rows[40].json
        XCTAssertEqual(json["timeMs"] as? Double, 1333.32)
        XCTAssertEqual(json["state"] as? String, "tracked")
        let points = try XCTUnwrap(json["points"] as? [[String: Any]])
        XCTAssertEqual(points[0]["state"] as? String, "tracked")
        XCTAssertNotNil(points[0]["x"] as? Double)
        XCTAssertEqual(points[1].keys.sorted(), ["state"], "a lost point has no position")
        XCTAssertEqual(points[1]["state"] as? String, "lost")
    }

    func testABoxTracksToo() throws {
        let path = try TrackRun(open: { Clip(60) }, subject: .box(x: 0.3, y: 0.3, width: 0.3, height: 0.4), seedUs: 1_000_000,
                                startUs: 0, endUs: .max).run(TrackRun.Listener())
        let rows = path.rows
        let start = try XCTUnwrap(rows.firstIndex { $0.timeUs == 30 * Self.frameUs })
        let row = rows[start]
        XCTAssertTrue(row.isBox)
        // The box as drawn, on the start frame.
        for (value, drawn) in zip(row.values, [0.3, 0.3, 0.3, 0.4] as [Float]) { XCTAssertEqual(value, drawn, accuracy: 1e-4) }
        XCTAssertEqual(row.confidence, 1)
        // One frame on, it has moved with the texture: 1.5 px to the right.
        XCTAssertEqual(rows[start + 1].values[0], 0.3 + 1.5 / Float(Clip.w), accuracy: 0.6 / Float(Clip.w))
        let json = row.json
        XCTAssertEqual(json["timeMs"] as? Double, 999.99)
        XCTAssertEqual(json["confidence"] as? Double, 1)
        XCTAssertEqual(json["box"] as? [String: Double], ["x": 0.3, "y": 0.3, "width": 0.3, "height": 0.4])
        XCTAssertNil(json["points"])
    }

    func testReportsWhatCantBeFollowedInsteadOfAPath() throws {
        let flat = halfFlat(30)
        let point = failure { _ = try points([0.2, 0.5, 0.8, 0.5], startTimeUs: 500_000).run(flat, TrackRun.Listener()) }
        XCTAssertEqual(point, TrackFailure(reason: "nothing-to-follow", message: "Nothing to follow under point 2", point: 1))
        let box = failure {
            _ = try TrackRun(open: { flat }, subject: .box(x: 0.6, y: 0.2, width: 0.3, height: 0.5), seedUs: 500_000, startUs: 0,
                             endUs: .max).run(TrackRun.Listener())
        }
        XCTAssertEqual(box, TrackFailure(reason: "nothing-to-follow", message: "Nothing to follow in the box"))
        XCTAssertEqual(box?.json.keys.sorted(), ["message", "reason"])
    }

    func testAFileThatCannotBeOpenedIsUnreadable() throws {
        let failed = failure {
            _ = try TrackRun(open: { throw Unreadable("no video track") }, subject: .points([0.5, 0.5]), seedUs: 0, startUs: 0,
                             endUs: .max).run(TrackRun.Listener())
        }
        XCTAssertEqual(failed, TrackFailure(reason: "unreadable-video",
                                            message: "The device cannot read this file as video: no video track"))
    }

    func testAStoppedTrackGivesNoPath() throws {
        var asked = 0
        var listener = TrackRun.Listener()
        listener.stopped = {
            asked += 1
            return asked > 10
        }
        XCTAssertThrowsError(try points([0.5, 0.5], startTimeUs: 1_000_000).run(Clip(60), listener)) {
            XCTAssertTrue($0 is TrackStopped)
        }
    }

    func testProgressRunsFromZeroToOne() throws {
        var seen: [Double] = []
        var listener = TrackRun.Listener()
        listener.progress = { seen.append($0) }
        _ = try points([0.5, 0.5], startTimeUs: 1_000_000).run(Clip(60), listener)
        for i in 1..<seen.count { XCTAssertGreaterThanOrEqual(seen[i], seen[i - 1] - 1e-9) }
        XCTAssertLessThan(try XCTUnwrap(seen.first), 0.1)
        XCTAssertEqual(try XCTUnwrap(seen.last), 1, accuracy: 0.05)
    }

    func testRowsAreHandedOverForwardsFirstInTimeOrderThenBackwardsLatestFirst() throws {
        // Lost going forwards at frame 70, followed back to the first frame.
        var batches: [(forward: Bool, rows: [TrackRow])] = []
        var listener = TrackRun.Listener()
        listener.rows = { batches.append(($0, $1)) }
        let startUs = 30 * Self.frameUs
        let path = try points([0.4, 0.5], startTimeUs: startUs).run(Clip(90, lostFrom: 70), listener)

        let firstBackward = try XCTUnwrap(batches.firstIndex { !$0.forward }, "there is a backward part")
        XCTAssertGreaterThan(firstBackward, 0)
        XCTAssertTrue(batches[firstBackward...].allSatisfy { !$0.forward }, "no forward batch after a backward one")
        XCTAssertTrue(batches.allSatisfy { !$0.rows.isEmpty && $0.rows.count <= TrackRun.batch })

        let forward = batches.filter(\.forward).flatMap(\.rows)
        XCTAssertEqual(forward.first?.timeUs, startUs, "the start frame's row comes first")
        XCTAssertEqual(forward.map(\.timeUs), forward.map(\.timeUs).sorted())
        XCTAssertEqual(forward.last?.timeUs, 70 * Self.frameUs, "the forward part ends with its lost row")
        XCTAssertEqual(forward.last?.anyTracked, false)

        let backward = batches.filter { !$0.forward }.flatMap(\.rows)
        XCTAssertEqual(backward.first?.timeUs, 29 * Self.frameUs)
        XCTAssertEqual(backward.map(\.timeUs), backward.map(\.timeUs).sorted(by: >))
        XCTAssertEqual(backward.last?.timeUs, 0)

        // The finished path holds the same rows as were handed over.
        XCTAssertEqual(path.rows, backward.reversed() + forward)
    }

    func testARangeThatBeginsAtTheStartFrameHasNoBackwardPart() throws {
        let clip = Clip(60)
        var sides: [Bool] = []
        var listener = TrackRun.Listener()
        listener.rows = { forward, _ in sides.append(forward) }
        let startUs = 30 * Self.frameUs
        let rows = try points([0.4, 0.5], startTimeUs: startUs, rangeStartUs: startUs).run(clip, listener).rows
        XCTAssertFalse(sides.contains(false))
        XCTAssertEqual(rows[0].timeUs, startUs)
        XCTAssertEqual(rows.count, 30)
        XCTAssertEqual(clip.reads, 2, "the start frame and the forward read, nothing behind")
    }
}
