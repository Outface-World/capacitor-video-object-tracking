import AVFoundation
import XCTest
@testable import VideoObjectTrackingCore

/// The tracker's bound on the generated scene, landscape and upright: the centre of every tracked
/// box, and every tracked point, is within 2 % of the frame's width of where the scene put it.
/// Checked on the scene's frames as they are, and on video files encoded from them.
final class KnownMotionTests: XCTestCase {
    private static let bound = 0.02

    private func box(_ scene: KnownMotion, start: Int) -> TrackSubject {
        let w = Float(scene.side) / Float(scene.width), h = Float(scene.side) / Float(scene.height)
        return .box(x: Float(scene.centreX(start)) - w / 2, y: Float(scene.centreY(start)) - h / 2, width: w, height: h)
    }

    /// Three points on the square, as offsets from its centre in pixels.
    private func offsets(_ scene: KnownMotion) -> [(Float, Float)] {
        let q = Float(scene.side) / 4
        return [(-q, -q), (q, 0), (0, q)]
    }

    private func points(_ scene: KnownMotion, start: Int) -> TrackSubject {
        .points(offsets(scene).flatMap {
            [Float(scene.centreX(start)) + $0.0 / Float(scene.width), Float(scene.centreY(start)) + $0.1 / Float(scene.height)]
        })
    }

    private func track(_ scene: KnownMotion, _ subject: TrackSubject, start: Int, open: @escaping () throws -> FrameReader) throws
        -> [TrackRow] {
        let rows = try TrackRun(open: open, subject: subject, seedUs: scene.timeUs(start), startUs: 0, endUs: .max)
            .run(TrackRun.Listener()).rows
        XCTAssertEqual(rows.count, scene.frames, "one row per frame, both ways from the start frame")
        XCTAssertEqual(rows.map(\.timeUs), rows.map(\.timeUs).sorted())
        return rows
    }

    private func boxStaysOnTheSquare(_ scene: KnownMotion, open: @escaping () throws -> FrameReader) throws {
        let start = scene.frames / 3
        for row in try track(scene, box(scene, start: start), start: start, open: open) {
            XCTAssertTrue(row.anyTracked, "followed to both ends of the range")
            let frame = scene.frame(at: row.timeUs)
            XCTAssertEqual(Double(row.values[0] + row.values[2] / 2), scene.centreX(frame), accuracy: Self.bound, "centre x on frame \(frame)")
            XCTAssertEqual(Double(row.values[1] + row.values[3] / 2), scene.centreY(frame),
                           accuracy: Self.bound * Double(scene.width) / Double(scene.height), "centre y on frame \(frame)")
            XCTAssertTrue(row.confidence >= 0 && row.confidence <= 1)
        }
    }

    private func pointsStayOnTheSquare(_ scene: KnownMotion, open: @escaping () throws -> FrameReader) throws {
        let start = scene.frames / 3
        let offsets = offsets(scene)
        for row in try track(scene, points(scene, start: start), start: start, open: open) {
            let frame = scene.frame(at: row.timeUs)
            XCTAssertEqual(row.tracked, [true, true, true], "frame \(frame)")
            for (i, offset) in offsets.enumerated() {
                XCTAssertEqual(Double(row.values[2 * i]), scene.centreX(frame) + Double(offset.0) / Double(scene.width),
                               accuracy: Self.bound, "point \(i) x on frame \(frame)")
                XCTAssertEqual(Double(row.values[2 * i + 1]), scene.centreY(frame) + Double(offset.1) / Double(scene.height),
                               accuracy: Self.bound * Double(scene.width) / Double(scene.height), "point \(i) y on frame \(frame)")
            }
        }
    }

    private let landscape = KnownMotion(320, 180, frames: 90, fps: 30)
    private let upright = KnownMotion(180, 320, frames: 90, fps: 30)

    func testABoxOnALandscapeScene() throws {
        try boxStaysOnTheSquare(landscape) { SceneFrames(self.landscape) }
    }

    func testABoxOnAnUprightScene() throws {
        try boxStaysOnTheSquare(upright) { SceneFrames(self.upright) }
    }

    func testThreePointsOnALandscapeScene() throws {
        try pointsStayOnTheSquare(landscape) { SceneFrames(self.landscape) }
    }

    func testThreePointsOnAnUprightScene() throws {
        try pointsStayOnTheSquare(upright) { SceneFrames(self.upright) }
    }

    func testABoxAndThreePointsInALandscapeVideoFile() throws {
        let url = try SceneVideo.write(landscape)
        defer { try? FileManager.default.removeItem(at: url) }
        try boxStaysOnTheSquare(landscape) { try VideoFrames(url: url) }
        try pointsStayOnTheSquare(landscape) { try VideoFrames(url: url) }
    }

    func testABoxAndThreePointsInAVideoFileShownTurned() throws {
        // Stored 320 × 180 with a quarter-turn transform: positions are fractions of the frame as shown, 180 × 320.
        let url = try SceneVideo.write(upright, turned: true)
        defer { try? FileManager.default.removeItem(at: url) }
        let frames = try VideoFrames(url: url)
        XCTAssertEqual([frames.width, frames.height], [180, 320])
        try boxStaysOnTheSquare(upright) { try VideoFrames(url: url) }
        try pointsStayOnTheSquare(upright) { try VideoFrames(url: url) }
    }

    func testAVideoFileIsReadAsThePlayerShowsIt() throws {
        let url = try SceneVideo.write(upright, turned: true)
        defer { try? FileManager.default.removeItem(at: url) }
        let frames = try VideoFrames(url: url)
        XCTAssertEqual(Double(frames.durationUs), 3_000_000, accuracy: 40_000)
        XCTAssertEqual(try XCTUnwrap(VideoFrames.durationMs(url)), 3000, accuracy: 40)

        // Every frame, with its own time; thinned to 30 a second, every frame of a 30 fps file still.
        var times: [Int64] = []
        var read: LumaFrame?
        try frames.read(fromUs: 0, toUs: .max, minGapUs: TrackRun.minGapUs) { frame in
            times.append(frame.timeUs)
            if times.count == 31 { read = frame }
            return true
        }
        XCTAssertEqual(times, (0..<90).map(upright.timeUs))
        var some: [Int64] = []
        try frames.read(fromUs: upright.timeUs(30), toUs: upright.timeUs(33), minGapUs: 0) { some.append($0.timeUs); return true }
        XCTAssertEqual(some, (30...33).map(upright.timeUs), "from and to are inclusive")

        // Frame 30 as read is the scene's frame 30 the way up the scene has it.
        let frame = try XCTUnwrap(read)
        XCTAssertGreaterThan(correlation(frame.pixels, upright.luma(30)), 0.97)
        XCTAssertLessThan(correlation(frame.pixels, upright.luma(30).reversed()), 0.5, "not upside down")

        // And the way up a player shows it.
        let generator = AVAssetImageGenerator(asset: AVURLAsset(url: url))
        generator.appliesPreferredTrackTransform = true
        generator.requestedTimeToleranceBefore = .zero
        generator.requestedTimeToleranceAfter = .zero
        let shown = try generator.copyCGImage(at: CMTime(value: upright.timeUs(30), timescale: 1_000_000), actualTime: nil)
        XCTAssertEqual([shown.width, shown.height], [180, 320])
        XCTAssertGreaterThan(correlation(frame.pixels, try grey(shown)), 0.97)
    }

    func testAFileThatIsNotVideoIsUnreadable() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID().uuidString).mp4")
        try Data("not a video".utf8).write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        XCTAssertThrowsError(try VideoFrames(url: url)) { XCTAssertTrue($0 is Unreadable) }
        XCTAssertNil(VideoFrames.durationMs(url))
        XCTAssertThrowsError(try VideoFrames(url: URL(fileURLWithPath: "/nowhere/clip.mp4"))) {
            XCTAssertEqual($0 as? Unreadable, Unreadable("no such file"))
        }
    }

    private func grey(_ image: CGImage) throws -> [UInt8] {
        var pixels = [UInt8](repeating: 0, count: image.width * image.height)
        try pixels.withUnsafeMutableBytes { bytes in
            let context = try XCTUnwrap(CGContext(data: bytes.baseAddress, width: image.width, height: image.height, bitsPerComponent: 8,
                                                  bytesPerRow: image.width, space: CGColorSpaceCreateDeviceGray(),
                                                  bitmapInfo: CGImageAlphaInfo.none.rawValue))
            context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        }
        return pixels
    }

    private func correlation(_ a: [UInt8], _ b: [UInt8]) -> Double {
        let n = Double(a.count)
        let ma = a.reduce(0.0) { $0 + Double($1) } / n, mb = b.reduce(0.0) { $0 + Double($1) } / n
        var sab = 0.0, saa = 0.0, sbb = 0.0
        for i in a.indices {
            let da = Double(a[i]) - ma, db = Double(b[i]) - mb
            sab += da * db
            saa += da * da
            sbb += db * db
        }
        return sab / (saa * sbb).squareRoot()
    }
}
