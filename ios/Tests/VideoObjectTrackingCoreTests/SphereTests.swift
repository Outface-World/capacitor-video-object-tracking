import XCTest
@testable import VideoObjectTrackingCore

/// Directions, views and boxes on the sphere (the cases of `test-vectors/sphere.json`, which the
/// Android tests run too), and the equirectangular clips of `test-fixtures/sphere` tracked through
/// the decoder, each within 3° of the card. `SphereDetectTests` holds detections merged across views.
final class SphereTests: XCTestCase {
    static let directionBound = 3.0
    static let deg = 1e-3
    static let fraction = 1e-5

    private static func cases(_ key: String) throws -> [[String: Any]] {
        try XCTUnwrap(try ModelTests.vectors("sphere.json")[key] as? [[String: Any]])
    }

    private static func double(_ item: [String: Any], _ key: String) throws -> Double {
        try XCTUnwrap((item[key] as? NSNumber)?.doubleValue, key)
    }

    func testDirectionsHaveTheirYawAndPitch() throws {
        for item in try Self.cases("directions") {
            let name = try XCTUnwrap(item["name"] as? String)
            let v = try XCTUnwrap(item["direction"] as? [Double])
            let d = Direction(v[0], v[1], v[2])
            let yaw = try Self.double(item, "yaw"), pitch = try Self.double(item, "pitch")
            XCTAssertEqual(Sphere.angle(d, Sphere.direction(yaw: yaw, pitch: pitch)), 0, accuracy: Self.deg, name)
            // 180 and -180 are one yaw.
            XCTAssertEqual(remainder(Sphere.yaw(d) - yaw, 360), 0, accuracy: Self.deg, name)
            XCTAssertEqual(Sphere.pitch(d), pitch, accuracy: Self.deg, name)
        }
    }

    func testFramePositionsHaveTheirDirection() throws {
        for item in try Self.cases("frame") {
            let d = Sphere.atFrame(try Self.double(item, "x"), try Self.double(item, "y"))
            let want = Sphere.direction(yaw: try Self.double(item, "yaw"), pitch: try Self.double(item, "pitch"))
            XCTAssertEqual(Sphere.angle(d, want), 0, accuracy: Self.deg, item["name"] as? String ?? "")
        }
    }

    func testABoxOfTheFrameCoversItsPartOfTheSphere() throws {
        for item in try Self.cases("regions") {
            let name = try XCTUnwrap(item["name"] as? String)
            let box = try XCTUnwrap(item["box"] as? [String: Double])
            let region = Sphere.region(x: box["x"]!, y: box["y"]!, width: box["width"]!, height: box["height"]!)
            let want = Sphere.direction(yaw: try Self.double(item, "yaw"), pitch: try Self.double(item, "pitch"))
            XCTAssertEqual(Sphere.angle(region.centre, want), 0, accuracy: Self.deg, name)
            XCTAssertEqual(region.sizeDeg, try Self.double(item, "sizeDeg"), accuracy: Self.deg, name)
        }
    }

    func testABoxOfAViewIsCarriedToTheFrame() throws {
        for item in try Self.cases("views") {
            let name = try XCTUnwrap(item["name"] as? String)
            let v = try XCTUnwrap(item["view"] as? [String: Double])
            let view = Sphere.View.look(yaw: v["yaw"]!, pitch: v["pitch"]!, width: Int(v["width"]!), height: Int(v["height"]!),
                                        fov: v["fieldOfView"]!)
            let b = try XCTUnwrap(item["box"] as? [String: Double])
            let (cx, cy, w, h) = (b["centreX"]!, b["centreY"]!, b["width"]!, b["height"]!)
            let got = Sphere.frameBox(view, cx, cy, w, h)
            let want = try XCTUnwrap(item["frameBox"] as? [String: Double])
            XCTAssertEqual(got[0], want["x"]!, accuracy: Self.fraction, name)
            XCTAssertEqual(got[1], want["y"]!, accuracy: Self.fraction, name)
            XCTAssertEqual(got[2], want["width"]!, accuracy: Self.fraction, name)
            XCTAssertEqual(got[3], want["height"]!, accuracy: Self.fraction, name)
            XCTAssertEqual(Sphere.boxFieldOfView(view.ray(cx, cy), view, cx, cy, w, h), try Self.double(item, "fieldOfView"),
                           accuracy: Self.deg, name)
        }
    }

    func testAViewStraightOverheadOrUnderfootHasItsTopAlongItsYaw() {
        // Looking straight overhead the top edge points to yaw + 180°; straight underfoot, to the yaw.
        XCTAssertEqual(abs(Sphere.yaw(Sphere.View.look(yaw: 0, pitch: 90, width: 101, height: 101, fov: 90).ray(50, 0))), 180,
                       accuracy: Self.deg)
        XCTAssertEqual(Sphere.yaw(Sphere.View.look(yaw: 0, pitch: -90, width: 101, height: 101, fov: 90).ray(50, 0)), 0,
                       accuracy: Self.deg)
        XCTAssertEqual(Sphere.yaw(Sphere.View.look(yaw: 30, pitch: 90, width: 101, height: 101, fov: 90).ray(50, 0)), -150,
                       accuracy: Self.deg)
    }

    func testAViewTurnsUprightOrTheShortestWay() {
        let view = Sphere.View.look(yaw: 0, pitch: 0, width: 100, height: 100, fov: 90)
        let target = Sphere.direction(yaw: 40, pitch: 10)
        let upright = view.uprightAt(target)
        XCTAssertEqual(Sphere.angle(upright.forward, target), 0, accuracy: Self.deg)
        XCTAssertEqual(upright.right.y, 0, accuracy: 1e-9, "upright: its right is level")
        XCTAssertEqual(upright.focal, view.focal)
        let tilted = Sphere.View.look(yaw: 0, pitch: 80, width: 100, height: 100, fov: 90)
        let over = tilted.turnedTo(Sphere.direction(yaw: 180, pitch: 80))
        XCTAssertEqual(Sphere.angle(over.forward, Sphere.direction(yaw: 180, pitch: 80)), 0, accuracy: Self.deg)
        // Over the pole the shortest way keeps the view's right as it was, so the subject does not spin.
        XCTAssertEqual(Sphere.angle(over.right, tilted.right), 0, accuracy: Self.deg)
    }

    func testAViewDrawnBehindTakesTheRightEdgeOnItsLeftAndTheLeftEdgeOnItsRight() {
        let w = 64, h = 32
        let pixels = (0..<(w * h)).map { UInt8($0 % w < w / 2 ? 20 : 220) }
        let view = Sphere.View.look(yaw: 180, pitch: 0, width: 40, height: 40, fov: 60)
            .render(LumaFrame(width: w, height: h, pixels: pixels, timeUs: 0))
        XCTAssertEqual(Int(view.pixels[20 * 40 + 5]), 220, accuracy: 1)
        XCTAssertEqual(Int(view.pixels[20 * 40 + 34]), 20, accuracy: 1)
    }

    // MARK: The clips

    private static func clip(_ name: String) throws -> (URL, [[String: Any]]) {
        let root = try ModelRunTests.root()
        let data = try Data(contentsOf: root.appendingPathComponent("test-fixtures/sphere/\(name).json"))
        let truth = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        return (root.appendingPathComponent("test-fixtures/sphere/\(name).mp4"), try XCTUnwrap(truth["frames"] as? [[String: Any]]))
    }

    private static func direction(_ frame: [String: Any]) throws -> Direction {
        Sphere.direction(yaw: try double(frame, "yaw"), pitch: try double(frame, "pitch"))
    }

    /// A row's field of view is at most this many times the card's size.
    static let fovBound = 2.0
    /// How far the circle round the card may reach outside a row's field of view, degrees: the field
    /// of view has no margin, and the tracker carries the start box at its size as the card turns in the view.
    static let holdSlack = 1.0

    private static func rows(_ url: URL, _ subject: [String: Any], startMs: Double, endUs: Int64 = .max) throws -> [TrackRow] {
        var options = subject
        options["video"] = url.path
        options["startTimeMs"] = startMs
        options["projection"] = "equirectangular"
        let request = try TrackRequest(options, durationMs: { VideoFrames.durationMs(TrackRequest.fileURL($0)) },
                                       shownSize: { VideoFrames.shownSize(TrackRequest.fileURL($0)) })
        XCTAssertTrue(request.sphere)
        return try TrackRun(open: { try VideoFrames(url: url, shortSide: VideoFrames.sphereShortSide) }, subject: request.subject,
                            seedUs: request.startTimeUs, startUs: 0, endUs: endUs, sphere: true).run(TrackRun.Listener()).rows
    }

    /// Tracks `name` from `subject` on frame `start`, and checks every row's direction against the
    /// card's; for a box, also that its field of view holds the card and is at most twice its size.
    private func follows(_ name: String, from start: Int, _ subject: [String: Any], _ what: String) throws {
        let (url, frames) = try Self.clip(name)
        let rows = try Self.rows(url, subject, startMs: try Self.double(frames[start], "timeMs"))
        XCTAssertEqual(rows.count, frames.count, "\(name): one row a frame")
        var worst = 0.0
        var widest = 0.0
        for row in rows {
            let at = "\(name) \(what) from frame \(start) at \(row.timeUs) us"
            XCTAssertTrue(row.anyTracked, "lost: \(at)")
            let sphere = try XCTUnwrap(row.sphere, at)
            let frame = frames[Int((Double(row.timeUs) * 30 / 1e6).rounded())]
            let off = Sphere.angle(try Self.direction(frame), Sphere.direction(yaw: sphere[0], pitch: sphere[1]))
            worst = max(worst, off)
            XCTAssertLessThanOrEqual(off, Self.directionBound, at)
            guard subject["box"] != nil else { continue }
            // The card's corners lie on the circle of its size round its true direction.
            let size = try Self.double(frame, "sizeDeg")
            XCTAssertLessThanOrEqual(off + size / 2, sphere[2] / 2 + Self.holdSlack, "the card outside the field of view: \(at)")
            XCTAssertLessThanOrEqual(sphere[2], Self.fovBound * size, "field of view \(sphere[2])°: \(at)")
            widest = max(widest, sphere[2] / size)
        }
        print("SphereTests \(name) \(what) from frame \(start): worst \(worst)°, widest \(widest) × the card")
    }

    private func follows(_ name: String, from start: Int) throws {
        let (_, frames) = try Self.clip(name)
        try follows(name, from: start, ["box": try XCTUnwrap(frames[start]["box"])], "box")
    }

    /// `count` points on the card on frame `start`: its centre, and for three, 6° above and below it along the card.
    private func followsPoints(_ name: String, from start: Int, count: Int) throws {
        let (_, frames) = try Self.clip(name)
        let yaw = try Self.double(frames[start], "yaw"), pitch = try Self.double(frames[start], "pitch")
        let points = (count == 1 ? [0.0] : [0, 6, -6]).map { off -> [String: Double] in
            let d = Sphere.direction(yaw: yaw, pitch: pitch + off)
            let x = (Sphere.yaw(d) + 180) / 360
            return ["x": min(x - x.rounded(.down), 0.99999), "y": (90 - Sphere.pitch(d)) / 180]
        }
        try follows(name, from: start, ["points": points], "\(count) points")
    }

    func testPointsAreFollowedAcrossTheEdgesAndOverThePoles() throws {
        for name in ["edge", "above", "below", "overhead", "underfoot"] { try followsPoints(name, from: 0, count: 1) }
        try followsPoints("edge", from: 0, count: 3)
        try followsPoints("overhead", from: 0, count: 3)
        // On the edges, and over the pole.
        try followsPoints("edge", from: 45, count: 1)
        try followsPoints("overhead", from: 45, count: 3)
    }

    func testAPointOnTheExampleClipHasSomethingToFollowAndIsFollowed() throws {
        let url = try ModelRunTests.root().appendingPathComponent("example-app/src/assets/sphere.mp4")
        // On the card, and on the background above it, which the card reaches at about 1 s.
        for (x, y) in [(0.5, 0.5), (0.5, 0.25), (0.505, 0.26), (0.45, 0.25)] {
            let rows = try Self.rows(url, ["points": [["x": x, "y": y]]], startMs: 0, endUs: 500_000)
            XCTAssertEqual(rows.count, 16, "\(x), \(y)")
            XCTAssertTrue(rows.allSatisfy(\.anyTracked), "\(x), \(y)")
        }
    }

    func testAViewIsNeverNarrowerThanTheFrameIsFine() {
        // A 720-row frame has 4 rows a degree: the view's middle has no more.
        let fov = SphereFollower.viewDeg(0, frameHeight: 720)
        let focal = Double(SphereFollower.viewSize) / 2 / tan(fov / 2 * Sphere.rad)
        XCTAssertEqual(focal * Sphere.rad, 4, accuracy: 1e-9)
        XCTAssertEqual(SphereFollower.viewDeg(80, frameHeight: 720), 120)
        XCTAssertEqual(SphereFollower.viewDeg(50, frameHeight: 720), 100)
    }

    func testABoxTurnedWithTheViewTakesTheBoxRoundItAndReturnsToItsDrawnSize() {
        let box = SubjectBox(cx: 100, cy: 100, w: 20, h: 40)
        box.turn(Double.pi / 2)
        XCTAssertEqual(box.w, 40, accuracy: 1e-4)
        XCTAssertEqual(box.h, 20, accuracy: 1e-4)
        box.turn(Double.pi / 6)
        XCTAssertEqual(box.w, Float(20 * cos(Double.pi / 6) + 40 * 0.5), accuracy: 1e-4)
        box.turn(0)
        XCTAssertEqual(box.w, 20, accuracy: 1e-4)
        XCTAssertEqual(box.h, 40, accuracy: 1e-4)
    }

    func testAnUprightViewIsNotTurnedAtItsMiddle() throws {
        let view = Sphere.View.look(yaw: 40, pitch: 30, width: 480, height: 480, fov: 90)
        XCTAssertEqual(try XCTUnwrap(SphereFollower.uprightRoll(view, view.centreX, view.centreY)), 0, accuracy: 1e-6)
        XCTAssertNil(SphereFollower.uprightRoll(Sphere.View.look(yaw: 0, pitch: 90, width: 480, height: 480, fov: 90), 239.5, 239.5))
    }

    func testABoxIsFollowedAcrossTheEdgesAndOverThePoles() throws {
        for name in ["edge", "above", "below", "overhead", "underfoot"] {
            try follows(name, from: 0)
            try follows(name, from: 90)
        }
        // The middle frame's box lies across the edges, or as wide as the frame over a pole.
        try follows("edge", from: 45)
        try follows("overhead", from: 45)
        try follows("underfoot", from: 45)
    }

    /// How far outside a row's box of the frame a corner of the card may lie on the path near the
    /// point overhead, degrees: the box keeps its drawn shape while the view is upright, and the card
    /// leans in an upright view away from its middle, most near the poles.
    static let nearPoleBoxSlack = 4.5

    /// Whether `d` lies in `box` of the frame, `x + width` perhaps past 1, to within `slackDeg`.
    private static func inside(_ box: [Float], _ d: Direction, _ slackDeg: Double) -> Bool {
        let pitch = Sphere.pitch(d)
        let top = 90 - 180 * Double(box[1]), bottom = 90 - 180 * Double(box[1] + box[3])
        if pitch > top + slackDeg || pitch < bottom - slackDeg { return false }
        var from = (Sphere.yaw(d) + 180) / 360 - Double(box[0])
        from -= from.rounded(.down)
        let slack = slackDeg / 360 / max(1e-6, cos(pitch * Sphere.rad))
        return from <= Double(box[2]) + slack || from >= 1 - slack
    }

    func testATallBoxTurnsWithTheViewOnAPathThatPassesNearThePointOverhead() throws {
        // Where the view turns the shortest way the card turns in it, and the box with it.
        let scene = SphereScene()
        for start in [0, scene.frames - 1] {
            let box = scene.box(start)
            let rows = try TrackRun(open: { scene }, subject: .box(x: box[0], y: box[1], width: box[2], height: box[3]),
                                    seedUs: scene.timeUs(start), startUs: 0, endUs: .max, sphere: true).run(TrackRun.Listener()).rows
            XCTAssertEqual(rows.count, scene.frames, "one row a frame, both ways from frame \(start)")
            var worst = 0.0
            for row in rows {
                let at = "near the pole from frame \(start) at \(row.timeUs) us"
                XCTAssertTrue(row.anyTracked, "lost: \(at)")
                let sphere = try XCTUnwrap(row.sphere, at)
                let frame = Int((Double(row.timeUs) * SphereScene.fps / 1e6).rounded())
                let found = Sphere.direction(yaw: sphere[0], pitch: sphere[1])
                let off = Sphere.angle(scene.centre(frame), found)
                worst = max(worst, off)
                XCTAssertLessThanOrEqual(off, Self.directionBound, at)
                for corner in scene.corners(frame) {
                    XCTAssertLessThanOrEqual(Sphere.angle(found, corner) - sphere[2] / 2, Self.holdSlack, "a corner outside the field of view: \(at)")
                    XCTAssertTrue(Self.inside(row.values, corner, Self.nearPoleBoxSlack), "a corner outside the row's box: \(at)")
                }
                XCTAssertLessThanOrEqual(sphere[2], Self.fovBound * scene.sizeDeg, "field of view \(sphere[2])°: \(at)")
            }
            print("SphereTests near the pole from frame \(start): worst \(worst)°")
        }
    }

    func testRowsCarryTheDirectionAndALostRowNone() throws {
        let lost = TrackRow(timeUs: 0, isBox: true, values: [0, 0, 0, 0], tracked: [false], confidence: 0, sphere: nil).json
        XCTAssertEqual(lost["state"] as? String, "lost")
        XCTAssertNil(lost["yaw"])
        XCTAssertNil(lost["fieldOfView"])
        let row = TrackRow(timeUs: 0, isBox: true, values: [0.95, 0.4, 0.1, 0.2], tracked: [true], confidence: 1,
                           sphere: [179.99951, -0.0004, 30.12345]).json
        XCTAssertEqual(row["yaw"] as? Double, 180)
        XCTAssertEqual(row["fieldOfView"] as? Double, 30.123)
        XCTAssertEqual((row["box"] as? [String: Double])?["width"], 0.1)
    }

    func testAFlatVideoIsRefusedAsNotEquirectangular() throws {
        let video = try ModelRunTests.root().appendingPathComponent("test-fixtures/object/object.mp4").path
        XCTAssertThrowsError(try TrackRequest(["video": video, "startTimeMs": 0, "projection": "equirectangular",
                                               "points": [["x": 0.5, "y": 0.5]]],
                                              durationMs: { VideoFrames.durationMs(TrackRequest.fileURL($0)) },
                                              shownSize: { VideoFrames.shownSize(TrackRequest.fileURL($0)) })) { error in
            XCTAssertEqual((error as? Refusal)?.code, "not-equirectangular")
        }
    }
}
