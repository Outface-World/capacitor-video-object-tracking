import XCTest
@testable import VideoObjectTrackingCore

/// Detections merged across the views that cover the sphere, with a model that sees cards where
/// they fall in each view, cut by its edges. Each `testRowM` test is one case of the merge, named by
/// what it holds as in `SphereDetectTest.java`; `ModelRunTests` runs the test model on the clips.
final class SphereDetectTests: XCTestCase {
    /// A card 20° square, its centre at `yaw`, `pitch`, upright.
    private static func card(_ yaw: Double, _ pitch: Double) -> [Direction] {
        let c = Sphere.direction(yaw: yaw, pitch: pitch)
        let up = Sphere.direction(yaw: yaw, pitch: pitch + 90)
        let right = Sphere.cross(up, c)
        let half = tan(10 * Sphere.rad)
        return [(-1.0, -1.0), (-1, 1), (1, -1), (1, 1)].map { Sphere.unit(c + right * ($0.0 * half) + up * ($0.1 * half))! }
    }

    /// A model that sees each card whose corners are all ahead of the view and a third of whose box is in it.
    static func seeing(_ cards: [(corners: [Direction], label: String, confidence: Float)]) -> (Sphere.View) -> [Detection] {
        { view in
            decoded(cards.compactMap { card -> Detection? in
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
            })
        }
    }

    /// `found`, the surest first, less any box the decoder would drop in one view: past 0.7 of a kept one, or 0.45 of one of its label.
    static func decoded(_ found: [Detection]) -> [Detection] {
        var kept: [Detection] = []
        for d in found.sorted(by: { $0.confidence > $1.confidence }) {
            let dropped = kept.contains { k in
                let w = min(d.x + d.width, k.x + k.width) - max(d.x, k.x)
                let h = min(d.y + d.height, k.y + k.height) - max(d.y, k.y)
                let both = w > 0 && h > 0 ? w * h : 0
                let iou = both / (d.width * d.height + k.width * k.height - both)
                return iou > YoloxDecoder.anyLabelIoU || (d.label == k.label && iou > YoloxDecoder.sameLabelIoU)
            }
            if !dropped { kept.append(d) }
        }
        return kept
    }

    private static func detect(_ maxResults: Int, _ cards: [(corners: [Direction], label: String, confidence: Float)]) -> [SphereDetect.Found] {
        SphereDetect.detect(SphereDetect.views(width: 416, height: 416), maxResults: maxResults, seeing(cards))
    }

    func testRowM1ASubjectIsFoundOnceWhereverItIs() {
        for (yaw, pitch) in [(150.0, 0.0), (180, 0), (180, 60), (-170, -60), (0, 90), (90, -90), (30, 45)] {
            let found = Self.detect(100, [(Self.card(yaw, pitch), "chair", 0.9)])
            XCTAssertEqual(found.count, 1, "\(yaw), \(pitch)")
            guard let f = found.first else { continue }
            XCTAssertLessThanOrEqual(Sphere.angle(f.centre, Sphere.direction(yaw: yaw, pitch: pitch)), SphereTests.directionBound, "\(yaw), \(pitch)")
            XCTAssertTrue(f.box[0] >= 0 && f.box[0] < 1)
        }
    }

    func testRowM3ASubjectAcrossTheEdgesHasABoxRunningPastTheRightEdge() {
        let across = Self.detect(100, [(Self.card(180, 0), "chair", 0.9)])
        XCTAssertEqual(across.count, 1)
        XCTAssertTrue(across[0].box[0] + across[0].box[2] > 1, "\(across[0].box)")
    }

    func testRowM4ASubjectOverAPoleHasABoxAsWideAsTheFrame() {
        let top = Self.detect(100, [(Self.card(0, 90), "chair", 0.9)])
        XCTAssertEqual(top.count, 1)
        XCTAssertEqual(top[0].box, [0, 0, 1, top[0].box[3]])
    }

    func testRowM5ASubjectNamedDifferentlyByTwoViewsIsFoundOnceByItsSurerName() {
        // Views above the horizon name the card a bench, more surely; at 45° above, the view at the
        // horizon and the view at 60° above both see all of it.
        for yaw in [0.0, 30, 180] {
            let corners = Self.card(yaw, 45)
            let model: (Sphere.View) -> [Detection] = { view in
                let above = view.forward.y > 0.1
                return Self.seeing([(corners, above ? "bench" : "chair", above ? 0.8 : 0.6)])(view)
            }
            let found = SphereDetect.detect(SphereDetect.views(width: 416, height: 416), maxResults: 100, model)
            XCTAssertEqual(found.count, 1, "yaw \(yaw)")
            XCTAssertEqual(found.first?.label, "bench")
            XCTAssertEqual(found.first?.confidence ?? 0, 0.8, accuracy: 1e-6)
        }
    }

    func testRowM15SubjectsApartAreEachFoundTheMostConfidentFirstAndCapped() {
        let found = Self.detect(100, [(Self.card(10, 0), "chair", 0.6), (Self.card(-100, 30), "dog", 0.8), (Self.card(170, -50), "chair", 0.7)])
        XCTAssertEqual(found.map(\.label), ["dog", "chair", "chair"])
        XCTAssertEqual(found[1].confidence, 0.7, accuracy: 1e-6)
        XCTAssertEqual(Self.detect(1, [(Self.card(10, 0), "chair", 0.6), (Self.card(-100, 30), "dog", 0.8)]).map(\.label), ["dog"])
    }

    func testRowM14BoxesOverlappingAlmostWhollyAreOneSubjectWhateverTheirLabels() {
        XCTAssertEqual(Self.detect(100, [(Self.card(5, 0), "chair", 0.9), (Self.card(5.5, 0), "couch", 0.5)]).count, 1)
        XCTAssertEqual(Self.detect(100, [(Self.card(5, 0), "chair", 0.9), (Self.card(15, 0), "dog", 0.5)]).count, 2)
    }

    /// A card the model sees: seen only by the views `seenBy` (all where nil), and named `other`
    /// by the views it lists and `label` by the rest.
    struct Card {
        let corners: [Direction]
        let label: String
        let confidence: Float
        var seenBy: [Int]?
        var other: (label: String, confidence: Float, views: [Int])?

        /// A card `2 × halfWide` by `2 × halfHigh` degrees across its middle, its centre at `yaw`, `pitch`, upright.
        init(_ yaw: Double, _ pitch: Double, _ halfWide: Double, _ halfHigh: Double, _ label: String, _ confidence: Float) {
            let c = Sphere.direction(yaw: yaw, pitch: pitch)
            let up = Sphere.direction(yaw: yaw, pitch: pitch + 90)
            let right = Sphere.cross(up, c)
            let w = tan(halfWide * Sphere.rad), h = tan(halfHigh * Sphere.rad)
            corners = [(-1.0, -1.0), (-1, 1), (1, -1), (1, 1)].map { Sphere.unit(c + right * ($0.0 * w) + up * ($0.1 * h))! }
            self.label = label
            self.confidence = confidence
        }

        /// A card 20° square.
        init(_ yaw: Double, _ pitch: Double, _ label: String, _ confidence: Float) {
            self.init(yaw, pitch, 10, 10, label, confidence)
        }

        func seenOnly(by views: Int...) -> Card {
            var card = self
            card.seenBy = views
            return card
        }

        func named(_ label: String, _ confidence: Float, by views: Int...) -> Card {
            var card = self
            card.other = (label, confidence, views)
            return card
        }
    }

    /// What `detect()` finds among `cards`, the most confident first.
    private static func found(_ cards: [Card]) -> [SphereDetect.Found] {
        SphereDetect.detect(SphereDetect.views(width: 416, height: 416), maxResults: 100, model(cards))
    }

    /// A model that sees `cards`, each by the views that see it and under the name each gives it.
    static func model(_ cards: [Card]) -> (Sphere.View) -> [Detection] {
        let views = SphereDetect.views(width: 416, height: 416)
        return { view in
            let index = views.firstIndex { $0.forward == view.forward }!
            return decoded(cards.flatMap { card -> [Detection] in
                guard card.seenBy?.contains(index) ?? true else { return [] }
                let named = card.other.map { $0.views.contains(index) } ?? false
                return Self.seeing([(card.corners, named ? card.other!.label : card.label, named ? card.other!.confidence : card.confidence)])(view)
            })
        }
    }

    /// Whether the model returns every one of `cards` in some one view.
    private static func oneViewReturnsAll(_ cards: [Card]) -> Bool {
        let model = seeing(cards.map { ($0.corners, $0.label, $0.confidence) })
        return SphereDetect.views(width: 416, height: 416).contains { model($0).count == cards.count }
    }

    func testRowsM1M2M7M9M12AtEveryFiveDegrees() {
        var bad: [String] = []
        for yaw in stride(from: 0.0, through: 180, by: 5) {
            for pitch in stride(from: -85.0, through: 85, by: 5) {
                let at = "\(yaw),\(pitch)"
                if Self.found([Card(yaw, pitch, 2, 2, "handbag", 0.8)]).count != 1 { bad.append("M1 small \(at)") }
                if Self.found([Card(yaw, pitch, 6, 14, "person", 0.8)]).count != 1 { bad.append("M1 tall \(at)") }
                let named = Card(yaw, pitch, 6, 14, "chair", 0.6).named("bench", 0.8, by: 6, 7, 8, 9)
                if Self.found([named]).count != 1 { bad.append("M7 \(at)") }
                let namedSmall = Card(yaw, pitch, 2, 2, "chair", 0.6).named("bench", 0.8, by: 6, 7, 8, 9)
                if Self.found([namedSmall]).count != 1 { bad.append("M7 small \(at)") }
                let nested = [Card(yaw, pitch, 8, 15, "person", 0.7), Card(yaw, pitch + 4, 2, 2, "handbag", 0.8)]
                if Self.labels(nested) != ["handbag", "person"] { bad.append("M9 \(at)") }
                let rider = [Card(yaw, pitch, 10, 8, "horse", 0.8), Card(yaw, pitch + 3, 8, 9, "person", 0.7)]
                let want = Self.oneViewReturnsAll(rider) ? ["horse", "person"] : ["horse"]
                if Self.labels(rider) != want { bad.append("M12 \(at) want \(want)") }
            }
        }
        XCTAssertEqual(bad, [])
    }

    private static func labels(_ cards: [Card]) -> [String] {
        found(cards).map(\.label)
    }

    func testRowM2APieceOneViewCutsOffIsTheSubjectAnotherViewSeesWhole() {
        // At yaw 178° the view at 120° sees a third of the card, cut by its edge; the view at 180° all of it.
        XCTAssertEqual(Self.labels([Card(178, 0, "chair", 0.9)]), ["chair"])
    }

    func testRowM6ASubjectNamedDifferentlyByViewsTurnedAboutAPoleIsFoundOnce() {
        // Overhead, the four views at 60° above see all of it, each turned a quarter from the next.
        XCTAssertEqual(Self.labels([Card(0, 90, "chair", 0.6).named("bench", 0.8, by: 7, 9)]), ["bench"])
        XCTAssertEqual(Self.labels([Card(45, 80, "chair", 0.6).named("bench", 0.8, by: 7, 9)]), ["bench"])
        XCTAssertEqual(Self.labels([Card(0, -90, "chair", 0.6).named("bench", 0.8, by: 11, 13)]), ["bench"])
    }

    func testRowM7APieceNamedDifferentlyFromTheWholeIsTheSameSubject() {
        // Across the edges: the view at 120° names its third of the card a bench.
        XCTAssertEqual(Self.labels([Card(178, 0, "chair", 0.6).named("bench", 0.8, by: 2)]), ["chair"])
        // The view at -120° sees half of the card at yaw 185°, and is surer of its name.
        XCTAssertEqual(Self.labels([Card(185, 0, "chair", 0.3).named("bench", 1, by: 4)]), ["bench"])
    }

    /// A person and a bag 4° square inside it, both seen whole by the views that see them.
    private func nestedAreApart(_ yaw: Double, _ pitch: Double, bag bagYaw: Double, _ bagPitch: Double, _ halfWide: Double, _ halfHigh: Double) {
        let at = "person at \(yaw), \(pitch)"
        let bag = Card(bagYaw, bagPitch, 2, 2, "handbag", 0.8)
        let found = Self.found([Card(yaw, pitch, halfWide, halfHigh, "person", 0.7), bag])
        XCTAssertEqual(found.map(\.label), ["handbag", "person"], at)
        guard found.count == 2 else { return }
        XCTAssertEqual(found[1].confidence, 0.7, accuracy: 1e-6, at)
        XCTAssertLessThanOrEqual(Sphere.angle(found[1].centre, Sphere.direction(yaw: yaw, pitch: pitch)), SphereTests.directionBound, at)
        // The outer the surer.
        XCTAssertEqual(Self.labels([Card(yaw, pitch, halfWide, halfHigh, "person", 0.9), bag]), ["person", "handbag"], at)
    }

    func testRowM9ASmallerSubjectOfAnotherLabelInsideALargerOneIsFoundApart() {
        // The views at yaw 0° and 60° both see all of each.
        nestedAreApart(30, 0, bag: 30, 4, 8, 15)
    }

    func testRowM10NestedSubjectsOfTwoLabelsAreFoundApartAboveAcrossTheEdgesAndAtThePoles() {
        nestedAreApart(0, 45, bag: 3, 40, 6, 14)
        nestedAreApart(25, 15, bag: 25, 19, 8, 15)
        nestedAreApart(180, 45, bag: 183, 40, 6, 14)
        nestedAreApart(0, 84, bag: 0, 80, 6, 14)
        nestedAreApart(90, -84, bag: 90, -80, 6, 14)
    }

    func testRowM11NestedSubjectsOfTwoLabelsEachSeenByOneViewAreFoundApart() {
        XCTAssertEqual(Self.labels([Card(30, 0, 8, 15, "person", 0.7).seenOnly(by: 1), Card(30, 4, 2, 2, "handbag", 0.8).seenOnly(by: 0)]),
                       ["handbag", "person"])
    }

    func testRowM12TwoSubjectsOfTwoLabelsOverlappingByHalfInTheSameViewsAreFoundApart() {
        // A rider on a horse: their boxes overlap past the same-label threshold, short of the any-label one.
        XCTAssertEqual(Self.labels([Card(30, 0, 10, 8, "horse", 0.8), Card(30, 3, 8, 9, "person", 0.7)]), ["horse", "person"])
        XCTAssertEqual(Self.labels([Card(180, 45, 10, 8, "horse", 0.8), Card(180, 48, 8, 9, "person", 0.7)]), ["horse", "person"])
    }

    func testRowM18TwoSubjectsOfTwoLabelsOverlappingByHalfThatNoViewReturnsAsTwoAreFoundOnce() {
        // The rider and the horse of the row before, each seen by a different view.
        XCTAssertEqual(Self.labels([Card(30, 0, 10, 8, "horse", 0.8).seenOnly(by: 1), Card(30, 3, 8, 9, "person", 0.7).seenOnly(by: 0)]), ["horse"])
    }

    func testRowM19TwoSubjectsOfOneLabelOverlappingByHalfEachSeenByADifferentViewAreFoundOnce() {
        let found = Self.found([Card(30, 0, 10, 8, "person", 0.8).seenOnly(by: 1), Card(30, 3, 8, 9, "person", 0.7).seenOnly(by: 0)])
        XCTAssertEqual(found.map(\.label), ["person"])
        XCTAssertEqual(found.first?.confidence ?? 0, 0.8, accuracy: 1e-6)
    }

    /// One detection, `label`, whose direction is within the bound of `yaw`, `pitch`.
    private func joined(_ found: [SphereDetect.Found], _ label: String, _ yaw: Double, _ pitch: Double, line: UInt = #line) {
        XCTAssertEqual(found.map(\.label), [label], line: line)
        guard let first = found.first else { return }
        XCTAssertLessThanOrEqual(Sphere.angle(first.centre, Sphere.direction(yaw: yaw, pitch: pitch)), SphereTests.directionBound, line: line)
    }

    func testRowM22ASubjectOfAnotherLabelInsideALargerOneAndOverATenthOfItsSizeSeenByAnotherViewIsJoinedToIt() {
        // A backpack 8° square on a person 16° by 30°, 13 % of its size: the surer label, on the box taken first.
        let backpack = Card(30, 4, 4, 4, "backpack", 0.8).seenOnly(by: 0)
        joined(Self.found([Card(30, 0, 8, 15, "person", 0.7).seenOnly(by: 1), backpack]), "backpack", 30, 0)
        joined(Self.found([Card(30, 0, 8, 15, "person", 0.9).seenOnly(by: 1), backpack]), "person", 30, 0)
        // Nearer the middle of its view than the person is to its own, the backpack's box is taken first.
        joined(Self.found([Card(20, 0, 8, 15, "person", 0.9).seenOnly(by: 1), Card(20, 4, 4, 4, "backpack", 0.8).seenOnly(by: 0)]), "person", 20, 4)
        // A backpack 7° square, about a tenth of the person, stays apart.
        XCTAssertEqual(Self.labels([Card(30, 0, 8, 15, "person", 0.7).seenOnly(by: 1), Card(30, 4, 3.5, 3.5, "backpack", 0.8).seenOnly(by: 0)]),
                       ["backpack", "person"])
    }

    func testRowM23ASubjectOfOneLabelInsideAnotherSeenByAnotherViewIsJoinedToIt() {
        let adult = Card(30, 0, 8, 15, "person", 0.8).seenOnly(by: 1)
        // A child 8° by 14° before the adult, and a person 2° square inside it.
        for inner in [Card(30, -6, 4, 7, "person", 0.7).seenOnly(by: 0), Card(30, 4, 1, 1, "person", 0.7).seenOnly(by: 0)] {
            let found = Self.found([adult, inner])
            joined(found, "person", 30, 0)
            XCTAssertEqual(found.first?.confidence ?? 0, 0.8, accuracy: 1e-6)
        }
    }

    func testRowM13TwoSubjectsOfOneLabelOneInFrontOfTheOtherAreFoundApart() {
        let found = Self.found([Card(30, 0, 8, 15, "person", 0.8), Card(30, -6, 4, 7, "person", 0.7)])
        XCTAssertEqual(found.map(\.confidence), [0.8, 0.7])
    }

    func testRowM17ASubjectInsideAPieceOfAnotherCutByItsViewIsFoundApart() {
        // The view at yaw 0° sees the person cut by its edge, and is surer of it; the view at 60° sees only the bag.
        XCTAssertEqual(Self.labels([Card(50, 0, 8, 15, "person", 0.9).seenOnly(by: 0), Card(50, 4, 2, 2, "handbag", 0.6).seenOnly(by: 1)]),
                       ["person", "handbag"])
    }

    func testABoxWhoseLeftEdgeRoundsToTheRightEdgeStartsAtTheLeft() throws {
        let c = Sphere.direction(yaw: 0, pitch: 0)
        let json = SphereDetect.Found(label: "chair", confidence: 0.5, view: 0, whole: true, offAxis: 0, centre: c, outline: [c],
                                      box: [0.999999, 0.4, 0.1, 0.2], fieldOfView: 30).json
        let box = try XCTUnwrap(json["box"] as? [String: Double])
        XCTAssertEqual(box["x"], 0)
        XCTAssertEqual(box["width"]!, 0.1, accuracy: 1e-9)
        XCTAssertEqual(json["fieldOfView"] as? Double, 30)
    }
}
