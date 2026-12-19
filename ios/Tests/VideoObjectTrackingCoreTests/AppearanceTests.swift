import XCTest
@testable import VideoObjectTrackingCore

/// The likeness find-again scores a detection by: the same look anywhere scores high, another
/// look low. `AppearanceTest.java` runs the same cases on Android.
final class AppearanceTests: XCTestCase {
    private static let w = 64
    private static let h = 48

    /// A frame of flat grey with a `side`-pixel patch at `(x, y)`: red over blue, or blue over red.
    private func frame(_ x: Int, _ y: Int, _ side: Int, redOnTop: Bool, limited: Bool = false) -> LumaFrame {
        let w = Self.w, h = Self.h
        let cw = LumaFrame.chromaWidth(w)
        var luma = [UInt8](repeating: 90, count: w * h)
        var u = [UInt8](repeating: 128, count: cw * LumaFrame.chromaHeight(h))
        var v = u
        for j in y..<(y + side) {
            for i in x..<(x + side) {
                let red = (j < y + side / 2) == redOnTop
                luma[j * w + i] = red ? 80 : 40
                u[(j / 2) * cw + i / 2] = red ? 100 : 200
                v[(j / 2) * cw + i / 2] = red ? 210 : 110
            }
        }
        return LumaFrame(width: w, height: h, pixels: luma, timeUs: 0, cb: u, cr: v,
                         matrix: Letterbox.Matrix(standard: Letterbox.Matrix.bt709, fullRange: !limited))
    }

    private func box(_ x: Int, _ y: Int, _ side: Int) -> [Float] {
        [Float(x) / Float(Self.w), Float(y) / Float(Self.h), Float(side) / Float(Self.w), Float(side) / Float(Self.h)]
    }

    func testTheSameLookElsewhereScoresNearOne() {
        let here = Appearance.of(frame(4, 4, 16, redOnTop: true), box(4, 4, 16))
        let there = Appearance.of(frame(40, 26, 16, redOnTop: true), box(40, 26, 16))
        XCTAssertGreaterThan(Appearance.likeness(here, there), 0.99)
    }

    func testTheSameColoursTheOtherWayUpScoreLow() {
        let here = Appearance.of(frame(4, 4, 16, redOnTop: true), box(4, 4, 16))
        let flipped = Appearance.of(frame(4, 4, 16, redOnTop: false), box(4, 4, 16))
        XCTAssertLessThan(Appearance.likeness(here, flipped), 0.2)
    }

    func testEachHalfSumsToOneAndAnEmptyBoxToNothing() {
        let look = Appearance.of(frame(4, 4, 16, redOnTop: true), box(4, 4, 16))
        XCTAssertEqual(look[..<Appearance.bins].reduce(0, +), 1, accuracy: 1e-4)
        XCTAssertEqual(look[Appearance.bins...].reduce(0, +), 1, accuracy: 1e-4)
        let empty = Appearance.of(frame(4, 4, 16, redOnTop: true), [0.5, 0.5, 0, 0])
        XCTAssertEqual(Appearance.likeness(empty, look), 0)
    }

    func testLimitedRangeIsReadAsFullRange() {
        XCTAssertEqual(Appearance.fullLuma(16), 0)
        XCTAssertEqual(Appearance.fullLuma(235), 255)
        XCTAssertEqual(Appearance.fullChroma(128), 128)
        XCTAssertEqual(Appearance.fullChroma(240), 255)
        let limited = Appearance.of(frame(4, 4, 16, redOnTop: true, limited: true), box(4, 4, 16))
        let full = Appearance.of(frame(4, 4, 16, redOnTop: true), box(4, 4, 16))
        // The same samples read in another range land in other bins.
        XCTAssertLessThan(Appearance.likeness(limited, full), 1)
    }

    func testTheTemplateFollowsAGradualChangeAndForgetsSlowly() {
        var template = Appearance.Template()
        let a = Appearance.of(frame(4, 4, 16, redOnTop: true), box(4, 4, 16))
        let b = Appearance.of(frame(4, 4, 16, redOnTop: false), box(4, 4, 16))
        XCTAssertEqual(template.score(a), 0)
        template.add(a)
        XCTAssertGreaterThan(template.score(a), 0.99)
        template.add(b)
        let half = template.score(b)
        XCTAssertTrue(half > 0.5 && half < 0.9, "\(half)")
        for _ in 0..<40 { template.add(b) }
        XCTAssertGreaterThan(template.score(b), 0.99)
    }

    func testATrackingFrameFillsAModelInputInColour() {
        // A flat frame: one colour everywhere inside the fitted area, grey padding below it.
        let w = 8, h = 4
        let cw = LumaFrame.chromaWidth(w), ch = LumaFrame.chromaHeight(h)
        let frame = LumaFrame(width: w, height: h, pixels: [UInt8](repeating: 120, count: w * h), timeUs: 0,
                              cb: [UInt8](repeating: 128, count: cw * ch), cr: [UInt8](repeating: 200, count: cw * ch),
                              matrix: Letterbox.Matrix(standard: Letterbox.Matrix.bt601, fullRange: true))
        var out = [Float](repeating: 0, count: 3 * 16 * 16)
        Letterbox.fill(frame, width: 16, height: 16, channelsFirst: true, out: &out)
        let plane = 16 * 16
        // Full-range BT.601: red = Y + 1.402 (Cr − 128), blue = Y.
        XCTAssertEqual(out[0], 120, accuracy: 0.5, "blue")
        XCTAssertEqual(out[2 * plane], min(255, 120 + 1.402 * 72), accuracy: 0.5, "red")
        XCTAssertEqual(out[15 * 16], Letterbox.pad, "below the frame is padding")
        XCTAssertEqual(out[7 * 16 + 15], 120, accuracy: 0.5, "the frame fills the width")
    }
}
