import XCTest
@testable import VideoObjectTrackingCore

/// Directions, views and boxes on the sphere (the cases of `test-vectors/sphere.json`, which the
/// Android tests run too), detections merged across views, and the equirectangular clips of
/// `test-fixtures/sphere` tracked and detected through the decoder, each within 3° of the card.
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

    // MARK: Detections merged across views

    /// A card 20° square, its centre at `yaw`, `pitch`, upright.
    private static func card(_ yaw: Double, _ pitch: Double) -> [Direction] {
        let c = Sphere.direction(yaw: yaw, pitch: pitch)
        let up = Sphere.direction(yaw: yaw, pitch: pitch + 90)
        let right = Sphere.cross(up, c)
        let half = tan(10 * Sphere.rad)
        return [(-1.0, -1.0), (-1, 1), (1, -1), (1, 1)].map { Sphere.unit(c + right * ($0.0 * half) + up * ($0.1 * half))! }
    }

    /// A model that sees each card whose corners are all ahead of the view and a third of whose box is in it.
    private static func seeing(_ cards: [(corners: [Direction], label: String, confidence: Float)]) -> (Sphere.View) -> [Detection] {
        { view in
            cards.compactMap { card -> Detection? in
                var points: [(x: Double, y: Double)] = []
                for corner in card.corners {
                    guard let at = view.project(corner) else { return nil }
                    points.append((at.x + 0.5, at.y + 0.5))
                }
                let left = points.map(\.x).min()!, right = points.map(\.x).max()!
                let top = points.map(\.y).min()!, bottom = points.map(\.y).max()!
                let l = max(0, left), t = max(0, top), r = min(Double(view.width), right), b = min(Double(view.height), bottom)
                guard r > l, b > t else { return nil }
                let shown = (r - l) * (b - t) / ((right - left) * (bottom - top))
                guard shown >= 1.0 / 3 else { return nil }
                return Detection(label: card.label, confidence: card.confidence * Float(shown), x: Float(l / Double(view.width)),
                                 y: Float(t / Double(view.height)), width: Float((r - l) / Double(view.width)),
                                 height: Float((b - t) / Double(view.height)))
            }
        }
    }

    private static func detect(_ maxResults: Int, _ cards: [(corners: [Direction], label: String, confidence: Float)]) -> [SphereDetect.Found] {
        SphereDetect.detect(SphereDetect.views(width: 416, height: 416), maxResults: maxResults, seeing(cards))
    }

    func testASubjectIsFoundOnceWhereverItIs() {
        for (yaw, pitch) in [(150.0, 0.0), (180, 0), (180, 60), (-170, -60), (0, 90), (90, -90), (30, 45)] {
            let found = Self.detect(100, [(Self.card(yaw, pitch), "chair", 0.9)])
            XCTAssertEqual(found.count, 1, "\(yaw), \(pitch)")
            guard let f = found.first else { continue }
            XCTAssertLessThanOrEqual(Sphere.angle(f.centre, Sphere.direction(yaw: yaw, pitch: pitch)), Self.directionBound, "\(yaw), \(pitch)")
            XCTAssertTrue(f.box[0] >= 0 && f.box[0] < 1)
        }
        let across = Self.detect(100, [(Self.card(180, 0), "chair", 0.9)])[0].box
        XCTAssertTrue(across[0] + across[2] > 1, "\(across)")
        let top = Self.detect(100, [(Self.card(0, 90), "chair", 0.9)])[0].box
        XCTAssertEqual(top, [0, 0, 1, top[3]])
    }

    func testSubjectsApartAreEachFoundTheMostConfidentFirstAndCapped() {
        let found = Self.detect(100, [(Self.card(10, 0), "chair", 0.6), (Self.card(-100, 30), "dog", 0.8), (Self.card(170, -50), "chair", 0.7)])
        XCTAssertEqual(found.map(\.label), ["dog", "chair", "chair"])
        XCTAssertEqual(found[1].confidence, 0.7, accuracy: 1e-6)
        XCTAssertEqual(Self.detect(1, [(Self.card(10, 0), "chair", 0.6), (Self.card(-100, 30), "dog", 0.8)]).map(\.label), ["dog"])
    }

    func testBoxesOverlappingAlmostWhollyAreOneSubjectWhateverTheirLabels() {
        XCTAssertEqual(Self.detect(100, [(Self.card(5, 0), "chair", 0.9), (Self.card(5.5, 0), "couch", 0.5)]).count, 1)
        XCTAssertEqual(Self.detect(100, [(Self.card(5, 0), "chair", 0.9), (Self.card(15, 0), "dog", 0.5)]).count, 2)
    }

    func testABoxWhoseLeftEdgeRoundsToTheRightEdgeStartsAtTheLeft() throws {
        let c = Sphere.direction(yaw: 0, pitch: 0)
        let json = SphereDetect.Found(label: "chair", confidence: 0.5, whole: true, offAxis: 0, centre: c, outline: [c],
                                      box: [0.999999, 0.4, 0.1, 0.2], fieldOfView: 30).json
        let box = try XCTUnwrap(json["box"] as? [String: Double])
        XCTAssertEqual(box["x"], 0)
        XCTAssertEqual(box["width"]!, 0.1, accuracy: 1e-9)
        XCTAssertEqual(json["fieldOfView"] as? Double, 30)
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

    private func follows(_ name: String, from start: Int) throws {
        let (url, frames) = try Self.clip(name)
        let seed = frames[start]
        let request = try TrackRequest(["video": url.path, "startTimeMs": try Self.double(seed, "timeMs"),
                                        "projection": "equirectangular", "box": try XCTUnwrap(seed["box"])],
                                       durationMs: { VideoFrames.durationMs(TrackRequest.fileURL($0)) },
                                       shownSize: { VideoFrames.shownSize(TrackRequest.fileURL($0)) })
        XCTAssertTrue(request.sphere)
        let rows = try TrackRun(open: { try VideoFrames(url: url, shortSide: VideoFrames.sphereShortSide) }, subject: request.subject,
                                seedUs: request.startTimeUs, startUs: 0, endUs: .max, sphere: true).run(TrackRun.Listener()).rows
        XCTAssertEqual(rows.count, frames.count, "\(name): one row a frame")
        var worst = 0.0
        for row in rows {
            let at = "\(name) from frame \(start) at \(row.timeUs) us"
            XCTAssertTrue(row.anyTracked, "lost: \(at)")
            let sphere = try XCTUnwrap(row.sphere, at)
            let truth = try Self.direction(frames[Int((Double(row.timeUs) * 30 / 1e6).rounded())])
            let off = Sphere.angle(truth, Sphere.direction(yaw: sphere[0], pitch: sphere[1]))
            worst = max(worst, off)
            XCTAssertLessThanOrEqual(off, Self.directionBound, at)
        }
        print("SphereTests \(name) box from frame \(start): worst \(worst)°")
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
