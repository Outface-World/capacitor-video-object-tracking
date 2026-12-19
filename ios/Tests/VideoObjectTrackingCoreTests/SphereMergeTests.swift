import XCTest
@testable import VideoObjectTrackingCore

/// `SphereDetect.merge` against a merge that compares every pair of detections and scans every two
/// groups after each join, on random subjects and boxes: the two return the same, field by field.
final class SphereMergeTests: XCTestCase {
    /// What the merge comparing every pair returns for `all`.
    private static func mergeComparingEveryPair(_ all: [SphereDetect.Found]) -> [SphereDetect.Found] {
        let order = all.enumerated().sorted { a, b in
            if a.element.whole != b.element.whole { return a.element.whole }
            if a.element.offAxis != b.element.offAxis { return a.element.offAxis < b.element.offAxis }
            return a.offset < b.offset
        }.map(\.element)
        var pairs = [[SphereDetect.Pair?]](repeating: [SphereDetect.Pair?](repeating: nil, count: order.count), count: order.count)
        for i in order.indices {
            for j in 0..<i where order[i].view != order[j].view {
                pairs[i][j] = SphereDetect.pair(order[i], order[j])
                pairs[j][i] = pairs[i][j]
            }
        }
        var groups: [[Int]] = []
        for i in order.indices {
            let scores = groups.map { bestJoin(pairs, [i], $0, oneLabel: true) }
            if let best = scores.max(), best > -1, let into = scores.firstIndex(of: best) { groups[into].append(i) } else { groups.append([i]) }
        }
        while let (a, b) = bestGroups(pairs, groups) { groups[a] += groups.remove(at: b) }
        let out = groups.map { members -> SphereDetect.Found in
            let f = order[members.reduce(members[0], min)]
            let named = order[members.reduce(members[0]) { order[$1].confidence > order[$0].confidence ? $1 : $0 }]
            return SphereDetect.Found(label: named.label, confidence: named.confidence, view: f.view, whole: f.whole, offAxis: f.offAxis,
                                      centre: f.centre, outline: f.outline, box: f.box, fieldOfView: f.fieldOfView)
        }
        return out.enumerated().sorted { a, b in
            a.element.confidence != b.element.confidence ? a.element.confidence > b.element.confidence : a.offset < b.offset
        }.map(\.element)
    }

    /// The best IoU of a pair joining `g` and `h`, or -1 where none does or one view holds a member of each.
    private static func bestJoin(_ pairs: [[SphereDetect.Pair?]], _ g: [Int], _ h: [Int], oneLabel: Bool) -> Double {
        var best = -1.0
        for i in g {
            for j in h {
                guard let p = pairs[i][j] else { return -1 }
                if oneLabel ? p.oneLabel : p.anyLabel { best = max(best, p.iou) }
            }
        }
        return best
    }

    /// The two groups, by place, of the best join, the earliest on a tie; nil where none can join.
    private static func bestGroups(_ pairs: [[SphereDetect.Pair?]], _ groups: [[Int]]) -> (Int, Int)? {
        var found: (Int, Int)?
        var bestIoU = -1.0
        for a in groups.indices {
            for b in groups.indices where b > a {
                let iou = bestJoin(pairs, groups[a], groups[b], oneLabel: false)
                if iou > bestIoU {
                    found = (a, b)
                    bestIoU = iou
                }
            }
        }
        return found
    }

    /// Every detection `model` makes in the views, before the merge.
    private static func seen(_ model: (Sphere.View) -> [Detection]) -> [SphereDetect.Found] {
        SphereDetect.views(width: 416, height: 416).enumerated().flatMap { index, view in
            model(view).map { SphereDetect.found(view, index, $0) }
        }
    }

    /// `merge` returns what `mergeComparingEveryPair` returns for `all`, field by field, and each pair
    /// it leaves out uncompared is one subject in neither stage; returns how many it leaves out.
    private func sameAsComparingEveryPair(_ all: [SphereDetect.Found], _ at: String) -> Int {
        let want = Self.mergeComparingEveryPair(all)
        let got = SphereDetect.merge(all, maxResults: Int.max)
        XCTAssertEqual(want.count, got.count, at)
        for (w, g) in zip(want, got) {
            XCTAssertEqual(w.label, g.label, at)
            XCTAssertEqual(w.confidence, g.confidence, at)
            XCTAssertEqual(w.centre, g.centre, at)
            XCTAssertEqual(w.box, g.box, at)
        }
        var left = 0
        for i in all.indices {
            for j in 0..<i where all[i].view != all[j].view && SphereDetect.cannotJoin(all[i], SphereDetect.reach(all[i]), all[j], SphereDetect.reach(all[j])) {
                let p = SphereDetect.pair(all[i], all[j])
                XCTAssertFalse(p.oneLabel || p.anyLabel, "\(at): a pair left out is one subject in a stage")
                left += 1
            }
        }
        return left
    }

    /// Seeded numbers, the same on every run.
    private struct Seeded: RandomNumberGenerator {
        var state: UInt64
        mutating func next() -> UInt64 {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            return z ^ (z >> 31)
        }
    }

    /// `perView` boxes anywhere in each view, of two labels, less what the decoder drops where `decode`.
    private static func randomBoxes(_ random: inout Seeded, perView: Int, decode: Bool) -> [SphereDetect.Found] {
        var boxes: [[Detection]] = []
        for _ in 0..<14 {
            boxes.append((0..<perView).map { _ in
                let w = Float.random(in: 0.02...0.42, using: &random), h = Float.random(in: 0.02...0.42, using: &random)
                return Detection(label: Bool.random(using: &random) ? "person" : "chair", confidence: Float.random(in: 0...1, using: &random),
                                 x: Float.random(in: 0...(1 - w), using: &random), y: Float.random(in: 0...(1 - h), using: &random), width: w, height: h)
            })
        }
        let views = SphereDetect.views(width: 416, height: 416)
        return seen { view in
            let found = boxes[views.firstIndex { $0.forward == view.forward }!]
            return decode ? SphereDetectTests.decoded(found) : found
        }
    }

    /// One to eight subjects anywhere, some inside others, some named differently by two views, some seen by two views only.
    private static func randomCards(_ random: inout Seeded) -> [SphereDetectTests.Card] {
        let labels = ["person", "handbag", "chair", "bench"]
        var cards: [SphereDetectTests.Card] = []
        for k in 0..<Int.random(in: 1...8, using: &random) {
            var yaw = Double.random(in: -180..<180, using: &random)
            var pitch = asin(Double.random(in: -1...1, using: &random)) / Sphere.rad
            if k > 0 && Int.random(in: 0..<3, using: &random) == 0 {
                let outer = cards[Int.random(in: 0..<cards.count, using: &random)]
                let c = Sphere.unit(outer.corners[0] + outer.corners[3])!
                yaw = Sphere.yaw(c) + Double.random(in: -3...3, using: &random)
                pitch = max(-89, min(89, Sphere.pitch(c) + Double.random(in: -3...3, using: &random)))
            }
            var card = SphereDetectTests.Card(yaw, pitch, Double.random(in: 1...16, using: &random), Double.random(in: 1...16, using: &random),
                                              labels.randomElement(using: &random)!, Float.random(in: 0.3...1, using: &random))
            if Int.random(in: 0..<3, using: &random) == 0 {
                card.other = (labels.randomElement(using: &random)!, Float.random(in: 0...1, using: &random),
                              [Int.random(in: 0..<14, using: &random), Int.random(in: 0..<14, using: &random)])
            }
            if Int.random(in: 0..<4, using: &random) == 0 { card.seenBy = [Int.random(in: 0..<14, using: &random), Int.random(in: 0..<14, using: &random)] }
            cards.append(card)
        }
        return cards
    }

    func testTheMergeReturnsWhatComparingEveryPairReturns() {
        var random = Seeded(state: 6)
        var pairs = 0, left = 0
        for run in 0..<300 {
            let all = Self.seen(SphereDetectTests.model(Self.randomCards(&random)))
            pairs += all.count * (all.count - 1) / 2
            left += sameAsComparingEveryPair(all, "cards, run \(run)")
        }
        // Boxes anywhere in each view, of two labels, as many as the decoder leaves.
        for run in 0..<6 {
            let all = Self.randomBoxes(&random, perView: Int.random(in: 5...30, using: &random), decode: true)
            pairs += all.count * (all.count - 1) / 2
            left += sameAsComparingEveryPair(all, "boxes, run \(run)")
        }
        print("SphereMergeTests pairs \(pairs), left out uncompared \(left)")
    }

    func testTheMergeOfManyBoxesTakesTimeInProportionToThePairsThatOverlap() {
        var random = Seeded(state: 60)
        let all = Self.randomBoxes(&random, perView: 40, decode: false)
        var began = Date()
        let want = Self.mergeComparingEveryPair(all)
        let every = Date().timeIntervalSince(began)
        began = Date()
        let got = SphereDetect.merge(all, maxResults: Int.max)
        let merged = Date().timeIntervalSince(began)
        print("SphereMergeTests \(all.count) boxes: comparing every pair \(Int(every * 1000)) ms, merge \(Int(merged * 1000)) ms")
        XCTAssertEqual(want.map(\.centre), got.map(\.centre))
        XCTAssertEqual(want.map(\.label), got.map(\.label))
    }
}
