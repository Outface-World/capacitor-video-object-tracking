import XCTest
@testable import VideoObjectTrackingCore

/// Find-again on an equirectangular scene with a scripted detector (`SphereScene.Path.cover`): the
/// card is lost behind a cover, found again across the left and right edge, and followed on, both
/// ways from the start frame, with a dark patch of another look across the edge left alone; and
/// the box sums that wrap round the sphere. `SphereFindAgainTest.java` runs the same cases on
/// Android.
final class SphereFindAgainTests: XCTestCase {
    static let frames = 241
    static let label = "thing"

    /// The scripted detector's calls: each whole-frame look and each look round a box.
    private final class Script {
        let scene: SphereScene
        var whole: [Int64] = []
        var near: [[Float]] = []

        init(_ scene: SphereScene) {
            self.scene = scene
        }

        var detector: FindAgain.Detector {
            { [unowned self] frame, label, box in
                if let box = box { self.near.append(box) } else { self.whole.append(frame.timeUs) }
                return self.detections(frame, label)
            }
        }

        /// The card where at least half of it is in view, and the patch, both named `label`.
        func detections(_ frame: LumaFrame, _ label: String?) -> [Detection] {
            if let label = label, label != SphereFindAgainTests.label { return [] }
            var found: [Detection] = []
            let f = SphereFindAgainTests.frameAt(frame.timeUs)
            if scene.visible(f) >= 0.5 { found.append(SphereFindAgainTests.detection(scene.box(f), 0.9)) }
            found.append(SphereFindAgainTests.detection(SphereScene.secondBox, 0.8))
            return found
        }
    }

    private static func detection(_ box: [Float], _ confidence: Float) -> Detection {
        Detection(label: label, confidence: confidence, x: box[0], y: box[1], width: box[2], height: box[3])
    }

    private static func frameAt(_ timeUs: Int64) -> Int {
        Int((Double(timeUs) * SphereScene.fps / 1e6).rounded())
    }

    private func rows(_ scene: SphereScene, _ seed: Int, _ script: Script) throws -> [TrackRow] {
        let box = scene.box(seed)
        let settings = TrackRun.FindAgainSettings(detector: script.detector, label: Self.label,
                                                  threshold: FindAgain.defaultThreshold, maxGapUs: .max)
        return try TrackRun(open: { scene }, subject: .box(x: box[0], y: box[1], width: box[2], height: box[3]),
                            seedUs: scene.timeUs(seed), startUs: 0, endUs: .max, sphere: true, findAgain: settings)
            .run(TrackRun.Listener()).rows
    }

    private func state(_ row: TrackRow) -> String {
        row.recovered ? "recovered" : row.anyTracked ? "tracked" : "lost"
    }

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

    /// Whether the centre of `row`'s box lies inside `truth`, a turn either way round included.
    private func centreInside(_ row: TrackRow, _ truth: [Float]) -> Bool {
        let cx = row.values[0] + row.values[2] / 2
        let cy = row.values[1] + row.values[3] / 2
        if cy < truth[1] || cy > truth[1] + truth[3] { return false }
        return [-1, 0, 1].contains { cx + Float($0) >= truth[0] && cx + Float($0) <= truth[0] + truth[2] }
    }

    private func firstFrame(_ scene: SphereScene, from: Int, step: Int, hidden: Bool) -> Int? {
        var f = from
        while f >= 0 && f < Self.frames {
            if hidden ? scene.visible(f) <= 1e-9 : scene.visible(f) >= 1 - 1e-9 { return f }
            f += step
        }
        return nil
    }

    /// Lost within 0.5 s of hidden, found within 1 s of clear, on the card then and 1 s later; the patch never taken.
    private func holdsTheBounds(_ scene: SphereScene, _ rows: [TrackRow], seed: Int, forward: Bool) throws {
        let step = forward ? 1 : -1
        let hidden = try XCTUnwrap(firstFrame(scene, from: seed, step: step, hidden: true), "the card is hidden")
        let clear = try XCTUnwrap(firstFrame(scene, from: hidden, step: step, hidden: false), "the card is clear again")
        let lost = try only(rows, "lost")
        let recovered = try only(rows, "recovered")
        if forward {
            XCTAssertLessThanOrEqual(lost.timeUs, scene.timeUs(hidden) + 500_000, "lost within 0.5 s of hidden")
            XCTAssertLessThanOrEqual(recovered.timeUs, scene.timeUs(clear) + 1_000_000, "found within 1 s of clear")
            XCTAssertGreaterThan(recovered.timeUs, lost.timeUs)
            XCTAssertFalse(rows.contains { $0.timeUs > lost.timeUs && $0.timeUs < recovered.timeUs }, "no rows across the gap")
        } else {
            XCTAssertGreaterThanOrEqual(lost.timeUs, scene.timeUs(hidden) - 500_000, "lost within 0.5 s of hidden")
            XCTAssertGreaterThanOrEqual(recovered.timeUs, scene.timeUs(clear) - 1_000_000, "found within 1 s of clear")
            XCTAssertLessThan(recovered.timeUs, lost.timeUs)
            XCTAssertFalse(rows.contains { $0.timeUs < lost.timeUs && $0.timeUs > recovered.timeUs }, "no rows across the gap")
        }
        XCTAssertTrue(centreInside(recovered, scene.box(Self.frameAt(recovered.timeUs))), "found on the card")
        XCTAssertNotNil(recovered.sphere, "the recovered row has its direction")
        XCTAssertTrue(recovered.confidence >= FindAgain.defaultThreshold && recovered.confidence <= 1)
        let later = recovered.timeUs + Int64(step) * 1_000_000
        let after = try XCTUnwrap(rows.min { abs($0.timeUs - later) < abs($1.timeUs - later) })
        XCTAssertTrue(after.anyTracked && abs(after.timeUs - later) < 40_000, "tracked 1 s after the recovered row")
        XCTAssertTrue(centreInside(after, scene.box(Self.frameAt(after.timeUs))), "still on the card 1 s after")
        let patch = SphereScene.secondBox
        for row in rows where row.anyTracked {
            XCTAssertLessThanOrEqual(row.values[1] + row.values[3] / 2, patch[1], "never on the patch at \(row.timeUs)")
        }
    }

    func testACardLostBehindTheCoverIsFoundAgainAcrossTheEdge() throws {
        let scene = SphereScene(.cover, frames: Self.frames)
        let script = Script(scene)
        let rows = try rows(scene, 0, script)
        XCTAssertEqual(shape(rows), ["tracked", "lost", "recovered", "tracked"])
        try holdsTheBounds(scene, rows, seed: 0, forward: true)
        let recovered = try only(rows, "recovered")
        XCTAssertGreaterThan(recovered.values[0] + recovered.values[2], 1, "the recovered box runs on past the right edge")
        XCTAssertTrue(recovered.values[0] >= 0 && recovered.values[0] < 1, "its x is below 1")
        XCTAssertTrue(rows.contains { $0.timeUs > recovered.timeUs && $0.anyTracked && $0.values[0] < 0.5 },
                      "followed on onto the left of the frame")
        XCTAssertFalse(script.near.isEmpty, "the detector looked round the followed box")
        let lost = try only(rows, "lost")
        XCTAssertTrue(script.whole.contains { $0 > lost.timeUs && $0 <= recovered.timeUs },
                      "the detector looked over the whole frame once the card was lost")
    }

    func testItWorksTheSameBackwardsAcrossTheEdgeBeforeTheCover() throws {
        let scene = SphereScene(.cover, frames: Self.frames)
        let seed = Self.frames - 1
        let rows = try rows(scene, seed, Script(scene))
        XCTAssertEqual(shape(rows), ["tracked", "recovered", "lost", "tracked"])
        try holdsTheBounds(scene, rows, seed: seed, forward: false)
        XCTAssertTrue(rows.contains { $0.anyTracked && $0.values[0] + $0.values[2] > 1 }, "a followed box lay across the edge")
    }

    func testBoxesAcrossTheEdgeOverlapTheSameBoxOnTheOtherSide() {
        let right: [Float] = [0.97, 0.4, 0.06, 0.1]
        let left: [Float] = [-0.03, 0.4, 0.06, 0.1]
        let leftWrapped: [Float] = [0, 0.4, 0.03, 0.1]
        XCTAssertEqual(FindAgain.iou(right, leftWrapped), 0)
        XCTAssertEqual(FindAgain.iou(right, leftWrapped, wraps: true), 0.5, accuracy: 1e-5)
        XCTAssertEqual(FindAgain.iou(right, left, wraps: true), 1, accuracy: 1e-5)
        let sliver: [Float] = [0.995, 0.4, 0.01, 0.1]
        XCTAssertFalse(FindAgain.onBox(sliver, leftWrapped))
        XCTAssertTrue(FindAgain.onBox(sliver, leftWrapped, wraps: true))
        XCTAssertFalse(FindAgain.onBox(sliver, [0.5, 0.4, 0.1, 0.1], wraps: true))
        let found = [Detection(label: Self.label, confidence: 0.9, x: 0.98, y: 0.4, width: 0.05, height: 0.1)]
        XCTAssertNil(FindAgain.under(found, [0, 0.4, 0.03, 0.1]))
        XCTAssertNotNil(FindAgain.under(found, [0, 0.4, 0.03, 0.1], wraps: true))
    }

    func testTheViewRoundAFollowedSubjectIsTwiceItsSizeWithinItsBounds() {
        let box: [Float] = [0.99, 0.4167, 0.0512, 0.1667]
        let chair = SphereDetect.near(box, width: 416, height: 416)
        let region = Sphere.region(x: Double(box[0]), y: Double(box[1]), width: Double(box[2]), height: Double(box[3]))
        XCTAssertEqual(Sphere.angle(chair.ray(207.5, 207.5), region.centre), 0, accuracy: 1e-6, "pointed at the middle, across the edge")
        XCTAssertEqual(Self.fov(chair), 2 * region.sizeDeg, accuracy: 1e-6)
        XCTAssertEqual(Self.fov(SphereDetect.near([0.5, 0.5, 0.005, 0.01], width: 416, height: 416)), SphereDetect.nearMinDeg, accuracy: 1e-6)
        XCTAssertEqual(Self.fov(SphereDetect.near([0.4, 0.3, 0.3, 0.4], width: 416, height: 416)), SphereDetect.viewDeg, accuracy: 1e-6)
    }

    /// A view's angle across its shorter side, degrees.
    private static func fov(_ view: Sphere.View) -> Double {
        2 * atan(Double(min(view.width, view.height)) / 2 / view.focal) / Sphere.rad
    }

    func testWhatLiesAcrossTheEdgeLooksAsItDoesInTheMiddle() {
        let w = 64, h = 32, cw = (w + 1) / 2, ch = (h + 1) / 2
        // A textured patch in colour across the edge, and the same frame turned half a turn round.
        var y = [UInt8](repeating: 0, count: w * h)
        var cb = [UInt8](repeating: 0, count: cw * ch)
        var cr = [UInt8](repeating: 0, count: cw * ch)
        for j in 0..<h { for i in 0..<w { y[j * w + i] = UInt8(20 + (i * 37 + j * 11) % 200) } }
        for j in 0..<ch {
            for i in 0..<cw {
                cb[j * cw + i] = UInt8(90 + (i * 13) % 60)
                cr[j * cw + i] = UInt8(100 + (j * 7 + i) % 50)
            }
        }
        func roll(_ plane: [UInt8], _ w: Int, _ h: Int, _ by: Int) -> [UInt8] {
            var out = plane
            for j in 0..<h { for i in 0..<w { out[j * w + (i + by) % w] = plane[j * w + i] } }
            return out
        }
        let matrix = Letterbox.Matrix(standard: Letterbox.Matrix.bt601, fullRange: false)
        let frame = LumaFrame(width: w, height: h, pixels: y, timeUs: 0, cb: cb, cr: cr, matrix: matrix)
        let turned = LumaFrame(width: w, height: h, pixels: roll(y, w, h, w / 2), timeUs: 0, cb: roll(cb, cw, ch, cw / 2),
                               cr: roll(cr, cw, ch, cw / 2), matrix: matrix)
        let across: [Float] = [1 - 8 / Float(w), 8 / Float(h), 16 / Float(w), 16 / Float(h)]
        let middle: [Float] = [0.5 - 8 / Float(w), 8 / Float(h), 16 / Float(w), 16 / Float(h)]
        let wrapped = Appearance.of(frame, across, wraps: true)
        let plain = Appearance.of(turned, middle)
        XCTAssertEqual(wrapped.count, plain.count)
        for i in plain.indices { XCTAssertEqual(wrapped[i], plain[i], accuracy: 1e-6, "bin \(i)") }
        var template = Appearance.Template()
        template.add(plain)
        XCTAssertGreaterThan(template.score(wrapped), 0.999)
        XCTAssertLessThan(template.score(Appearance.of(frame, across)), 0.999, "the flat sum leaves out the left side")
    }
}
