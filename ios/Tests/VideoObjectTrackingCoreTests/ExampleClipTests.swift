import XCTest
@testable import VideoObjectTrackingCore

/// The example app's generated clip (`example-app/src/assets/clip.mp4`, made by
/// `example-app/scripts/make-clip.mjs`): 30 s of 1920 × 1080 in which a 240 × 360 card moves once
/// round an ellipse. A box on the card and three points on it are followed through all 900 frames,
/// within 2 % of the frame's width of where the script put the card.
final class ExampleClipTests: XCTestCase {
    private static let bound = 0.02
    private static let width = 1920.0, height = 1080.0

    private func clip() throws -> URL {
        let path = "example-app/src/assets/clip.mp4"
        var directory = URL(fileURLWithPath: #filePath).resolvingSymlinksInPath().deletingLastPathComponent()
        while !FileManager.default.fileExists(atPath: directory.appendingPathComponent(path).path) {
            guard directory.path != "/" else { throw XCTSkip("\(path) is not on this machine") }
            directory.deleteLastPathComponent()
        }
        return directory.appendingPathComponent(path)
    }

    /// The card's centre at a time, as fractions of the frame: the overlay expression in make-clip.mjs.
    private func centre(_ timeUs: Int64) -> (x: Double, y: Double) {
        let angle = 2 * Double.pi * Double(timeUs) / 30_000_000
        return ((960 + 520 * sin(angle)) / Self.width, (540 - 260 * cos(angle)) / Self.height)
    }

    private func rows(_ subject: (Double, Double) -> TrackSubject) throws -> [TrackRow] {
        let url = try clip()
        let seedUs: Int64 = 10_000_000
        let at = centre(seedUs)
        let rows = try TrackRun(open: { try VideoFrames(url: url) }, subject: subject(at.x, at.y), seedUs: seedUs, startUs: 0, endUs: .max)
            .run(TrackRun.Listener()).rows
        XCTAssertEqual(rows.count, 900, "one row per frame, both ways from the start frame")
        XCTAssertEqual(rows.first?.timeUs, 0)
        return rows
    }

    func testABoxIsFollowedThroughTheWholeClip() throws {
        let w = Float(240 / Self.width), h = Float(360 / Self.height)
        for row in try rows({ .box(x: Float($0) - w / 2, y: Float($1) - h / 2, width: w, height: h) }) {
            XCTAssertTrue(row.anyTracked, "lost at \(row.timeUs)")
            guard row.anyTracked else { return }
            let expected = centre(row.timeUs)
            XCTAssertEqual(Double(row.values[0] + row.values[2] / 2), expected.x, accuracy: Self.bound, "centre x at \(row.timeUs)")
            XCTAssertEqual(Double(row.values[1] + row.values[3] / 2), expected.y, accuracy: Self.bound * Self.width / Self.height,
                           "centre y at \(row.timeUs)")
        }
    }

    func testThreePointsAreFollowedThroughTheWholeClip() throws {
        // Corners of the card's squares, as offsets from its centre in pixels.
        let offsets: [(Double, Double)] = [(-60, -90), (60, 0), (0, 90)]
        let found = try rows { x, y in
            .points(offsets.flatMap { [Float(x + $0.0 / Self.width), Float(y + $0.1 / Self.height)] })
        }
        for row in found {
            XCTAssertEqual(row.tracked, [true, true, true], "lost at \(row.timeUs)")
            guard row.tracked == [true, true, true] else { return }
            let expected = centre(row.timeUs)
            for (i, offset) in offsets.enumerated() {
                XCTAssertEqual(Double(row.values[2 * i]), expected.x + offset.0 / Self.width, accuracy: Self.bound,
                               "point \(i) x at \(row.timeUs)")
                XCTAssertEqual(Double(row.values[2 * i + 1]), expected.y + offset.1 / Self.height,
                               accuracy: Self.bound * Self.width / Self.height, "point \(i) y at \(row.timeUs)")
            }
        }
    }
}
