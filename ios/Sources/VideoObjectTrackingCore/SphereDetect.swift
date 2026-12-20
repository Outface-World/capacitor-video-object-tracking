import Foundation

/// `detect()` on an equirectangular frame: the model runs on flat views that together cover the
/// sphere, and a subject seen in more than one is returned once. `SphereDetect.java` is the same
/// on Android. `docs/how-it-works.md` → "360° video".
enum SphereDetect {
    /// Each view's angle across the model input's shorter side, degrees.
    static let viewDeg = 110.0
    /// Each view's yaw and pitch: six round the horizon, and four each at 60° above and below,
    /// which see a subject standing upright there upright, and see the points overhead and
    /// underfoot 30° from their middle.
    static let views: [(Double, Double)] = [(0, 0), (60, 0), (120, 0), (180, 0), (-120, 0), (-60, 0),
                                            (0, 60), (90, 60), (180, 60), (-90, 60), (0, -60), (90, -60), (180, -60), (-90, -60)]
    /// A box nearer a view's edge than this, input pixels, is cut by it: another view may hold all of it.
    static let edgePx = 2.0
    /// Two boxes of one label from two views are one subject when this much of the smaller lies in
    /// the larger: a view sees a subject far from its middle turned and stretched, so its box grows.
    static let sameLabelInside = 0.7
    /// Or this much, where a view's edge cuts one of them: the box round a piece near a view's edge,
    /// where the view stretches most, holds background the subject's box does not.
    static let cutInside = 0.4
    /// Two boxes of different labels are one subject by `sameLabelInside` or `cutInside` only if the
    /// smaller is more than this share of the larger: a far smaller one is a subject inside the other.
    static let pieceSize = 0.1
    /// `cannotJoin` uses the region an outline can reach only for outlines within the angle of this cosine (80°) of the middle of the view between them.
    static let boundCos = cos(80 * Sphere.rad)
    /// The height an equirectangular frame is decoded at, at most, for the views to be cut from.
    static let frameHeight = 1024

    /// One subject on the sphere.
    struct Found {
        let label: String
        let confidence: Float
        /// Which of the views it was seen in.
        let view: Int
        /// Whether the view it was seen in holds all of it.
        let whole: Bool
        /// How far its centre is from the middle of the view it was seen in, degrees.
        let offAxis: Double
        let centre: Direction
        /// Directions round its box.
        let outline: [Direction]
        /// `[x, y, width, height]` as fractions of the frame, `Sphere.frameBox`'s.
        let box: [Double]
        let fieldOfView: Double

        /// The API's `Detection` for an equirectangular frame: positions to a 100,000th of the
        /// frame, the far edges rounded and the sizes taken from them, as for a flat frame;
        /// directions and angles to a 1,000th of a degree.
        var json: [String: Any] {
            func units(_ value: Double) -> Double { (value * 1e5).rounded() }
            var left = units(box[0])
            var right = units(box[0] + box[2])
            if left >= 100_000 {
                left -= 100_000
                right -= 100_000
            }
            let top = units(box[1])
            let bottom = units(box[1] + box[3])
            return [
                "label": label,
                "confidence": TrackRow.rounded(Double(confidence), digits: 3),
                "box": ["x": left / 1e5, "y": top / 1e5, "width": (right - left) / 1e5, "height": (bottom - top) / 1e5],
                "yaw": TrackRow.rounded(Sphere.yaw(centre), digits: 3),
                "pitch": TrackRow.rounded(Sphere.pitch(centre), digits: 3),
                "fieldOfView": TrackRow.rounded(fieldOfView, digits: 3)
            ]
        }
    }

    /// The views a model of input `width` × `height` runs on.
    static func views(width: Int, height: Int) -> [Sphere.View] {
        views.map { Sphere.View.look(yaw: $0.0, pitch: $0.1, width: width, height: height, fov: viewDeg) }
    }

    /// Every subject on the sphere: the model's detections in each view, each subject once, the
    /// most confident first and at most `maxResults`. `model` fills its input from a view, runs
    /// and decodes, keeping only the labels and confidence asked for.
    static func detect(_ views: [Sphere.View], maxResults: Int, _ model: (Sphere.View) throws -> [Detection]) rethrows -> [Found] {
        // merge keeps each group's views in the bits of a UInt64.
        precondition(views.count <= 64, "more than 64 views")
        var all: [Found] = []
        for (index, view) in views.enumerated() {
            for d in try model(view) { all.append(found(view, index, d)) }
        }
        return merge(all, maxResults: maxResults)
    }

    /// A detection in `view`, the `index`th, its box in fractions of the view, on the sphere.
    static func found(_ view: Sphere.View, _ index: Int, _ d: Detection) -> Found {
        let x0 = Double(d.x) * Double(view.width)
        let y0 = Double(d.y) * Double(view.height)
        let w = Double(d.width) * Double(view.width)
        let h = Double(d.height) * Double(view.height)
        // Pixel centres sit half a pixel in from the edges the model's boxes count from.
        let cx = x0 + w / 2 - 0.5
        let cy = y0 + h / 2 - 0.5
        let whole = x0 > edgePx && y0 > edgePx && x0 + w < Double(view.width) - edgePx && y0 + h < Double(view.height) - edgePx
        let outline = Sphere.outline(view, cx, cy, w, h)
        let centre = Sphere.middle(outline, from: view.ray(cx, cy))
        return Found(label: d.label, confidence: d.confidence, view: index, whole: whole, offAxis: Sphere.angle(centre, view.forward),
                     centre: centre, outline: outline,
                     box: Sphere.frameBox(view, cx, cy, w, h), fieldOfView: Sphere.boxFieldOfView(centre, view, cx, cy, w, h))
    }

    /// Each subject once: boxes of one label grouped, then groups joined where no view holds both. A
    /// group stands as its first, with its most confident's label and confidence. How-it-works → "Merging".
    static func merge(_ all: [Found], maxResults: Int) -> [Found] {
        let order = all.enumerated().sorted { a, b in
            if a.element.whole != b.element.whole { return a.element.whole }
            if a.element.offAxis != b.element.offAxis { return a.element.offAxis < b.element.offAxis }
            return a.offset < b.offset
        }.map(\.element)
        let edges = edges(order)
        var groupOf = [Int](repeating: 0, count: order.count)
        var views: [UInt64] = []
        var groups: [[Int]] = []
        // The first stage: each detection, in order, joins the group it overlaps best of its own label, the earliest on a tie.
        for i in order.indices {
            let seen = UInt64(1) << UInt64(order[i].view)
            var into = -1
            var bestIoU = -1.0
            for e in edges[i] {
                let g = groupOf[e.other]
                guard e.pair.oneLabel, views[g] & seen == 0 else { continue }
                if e.pair.iou > bestIoU || (e.pair.iou == bestIoU && g < into) {
                    bestIoU = e.pair.iou
                    into = g
                }
            }
            if into < 0 {
                into = groups.count
                groups.append([])
                views.append(0)
            }
            groups[into].append(i)
            views[into] |= seen
            groupOf[i] = into
        }
        let left = joinGroups(&groups, &views, groupOf, edges)
        let out = groups.indices.filter { left[$0] }.map { g -> Found in
            let members = groups[g]
            let f = order[members.reduce(members[0], min)]
            let named = order[members.reduce(members[0]) { order[$1].confidence > order[$0].confidence ? $1 : $0 }]
            return Found(label: named.label, confidence: named.confidence, view: f.view, whole: f.whole, offAxis: f.offAxis,
                         centre: f.centre, outline: f.outline, box: f.box, fieldOfView: f.fieldOfView)
        }
        let sorted = out.enumerated().sorted { a, b in
            a.element.confidence != b.element.confidence ? a.element.confidence > b.element.confidence : a.offset < b.offset
        }.map(\.element)
        return Array(sorted.prefix(maxResults))
    }

    /// An earlier detection, by its place in the order, from another view, and how the two compare.
    private struct Edge {
        let other: Int
        let pair: Pair
    }

    /// For each of `order`, the earlier ones from other views that it may be one subject with.
    private static func edges(_ order: [Found]) -> [[Edge]] {
        let reaches = order.map(reach)
        return order.indices.map { i in
            (0..<i).compactMap { j -> Edge? in
                let a = order[i], b = order[j]
                if a.view == b.view || cannotJoin(a, reaches[i], b, reaches[j]) { return nil }
                let p = pair(a, b)
                return p.oneLabel || p.anyLabel ? Edge(other: j, pair: p) : nil
            }
        }
    }

    /// Two groups that may join, and the best IoU of a pair between them.
    private struct Join {
        let iou: Double
        let a: Int
        let b: Int

        /// The best IoU first, then the earliest groups, as a scan of every two groups in order picks.
        func before(_ o: Join) -> Bool {
            if iou != o.iou { return iou > o.iou }
            return a != o.a ? a < o.a : b < o.b
        }
    }

    /// The joins waiting, the first by `Join.before` on top.
    private struct Joins {
        private var heap: [Join] = []

        var isEmpty: Bool { heap.isEmpty }

        mutating func push(_ join: Join) {
            heap.append(join)
            var child = heap.count - 1
            while child > 0 {
                let parent = (child - 1) / 2
                guard heap[child].before(heap[parent]) else { break }
                heap.swapAt(child, parent)
                child = parent
            }
        }

        mutating func pop() -> Join {
            let top = heap[0]
            let last = heap.removeLast()
            if heap.isEmpty { return top }
            heap[0] = last
            var parent = 0
            while true {
                let left = 2 * parent + 1, right = left + 1
                var first = parent
                if left < heap.count && heap[left].before(heap[first]) { first = left }
                if right < heap.count && heap[right].before(heap[first]) { first = right }
                if first == parent { return top }
                heap.swapAt(first, parent)
                parent = first
            }
        }
    }

    /// The second stage: two groups join, the best pair first, while any pair can; the earlier group
    /// takes the later's members after its own. Returns which groups are left.
    private static func joinGroups(_ groups: inout [[Int]], _ views: inout [UInt64], _ groupOf: [Int], _ edges: [[Edge]]) -> [Bool] {
        var best = [[Int: Double]](repeating: [:], count: groups.count)
        for (i, earlier) in edges.enumerated() {
            for e in earlier {
                let g = groupOf[i], h = groupOf[e.other]
                guard e.pair.anyLabel, g != h else { continue }
                best[g][h] = max(best[g][h] ?? -1, e.pair.iou)
                best[h][g] = max(best[h][g] ?? -1, e.pair.iou)
            }
        }
        var joins = Joins()
        for (g, others) in best.enumerated() {
            for (h, iou) in others where g < h { joins.push(Join(iou: iou, a: g, b: h)) }
        }
        var left = [Bool](repeating: true, count: groups.count)
        while !joins.isEmpty {
            let j = joins.pop()
            guard left[j.a], left[j.b], views[j.a] & views[j.b] == 0 else { continue }
            // A join whose groups have since joined others has a newer entry.
            guard best[j.a][j.b] == j.iou else { continue }
            groups[j.a] += groups[j.b]
            views[j.a] |= views[j.b]
            left[j.b] = false
            best[j.a][j.b] = nil
            for (c, iou) in best[j.b] where c != j.a {
                best[c][j.b] = nil
                let joined = max(best[j.a][c] ?? -1, iou)
                best[j.a][c] = joined
                best[c][j.a] = joined
                joins.push(Join(iou: joined, a: min(j.a, c), b: max(j.a, c)))
            }
            best[j.b] = [:]
        }
        return left
    }

    /// Two detections from two views, their boxes compared in a view pointed between them.
    struct Pair {
        let iou: Double
        /// Whether they are one subject in the first stage: of one label, past `YoloxDecoder.sameLabelIoU` or one inside the other.
        let oneLabel: Bool
        /// Whether they are one subject in the second stage, whatever their labels: past
        /// `YoloxDecoder.sameLabelIoU`, or one inside the other and alike in size.
        let anyLabel: Bool
    }

    /// `a` and `b`, seen by two views, compared.
    static func pair(_ a: Found, _ b: Found) -> Pair {
        guard let o = overlap(a, b) else { return Pair(iou: 0, oneLabel: false, anyLabel: false) }
        let iou = o.both / (o.areaA + o.areaB - o.both)
        let smaller = min(o.areaA, o.areaB)
        let inside = o.both > (a.whole && b.whole ? sameLabelInside : cutInside) * smaller
        let alike = inside && smaller > pieceSize * max(o.areaA, o.areaB)
        let joined = iou > Double(YoloxDecoder.sameLabelIoU) || alike
        return Pair(iou: iou, oneLabel: a.label == b.label && (joined || inside), anyLabel: joined)
    }

    /// The largest angle from `f`'s centre to its outline, radians.
    static func reach(_ f: Found) -> Reach {
        Reach(radians: f.outline.reduce(0.0) { max($0, Sphere.angle(f.centre, $1) * Sphere.rad) })
    }

    /// The largest angle from a detection's centre to its outline, by its cosine, sine and tangent.
    struct Reach {
        let cos: Double
        let sin: Double
        let tan: Double

        init(radians: Double) {
            cos = Foundation.cos(radians)
            sin = Foundation.sin(radians)
            tan = Foundation.tan(radians)
        }
    }

    /// Whether `pair` finds `a` and `b` one subject in neither stage, from their centres, `reachA`
    /// and `reachB`, the angles their outlines lie within, and their corners. How-it-works →
    /// "Merging" has the bounds.
    static func cannotJoin(_ a: Found, _ reachA: Reach, _ b: Found, _ reachB: Reach) -> Bool {
        let cos = Sphere.dot(a.centre, b.centre)
        if cos <= 0 { return true }
        // Half the angle between the centres, by its cosine, sine and tangent.
        let cosHalf = ((1 + cos) / 2).squareRoot(), sinHalf = max(0, (1 - cos) / 2).squareRoot()
        let farCosA = cosHalf * reachA.cos - sinHalf * reachA.sin, farCosB = cosHalf * reachB.cos - sinHalf * reachB.sin
        if farCosA > boundCos && farCosB > boundCos {
            let ra = region(sinHalf / cosHalf, reachA, farCosA), rb = region(sinHalf / cosHalf, reachB, farCosB)
            // Each region's box lies within its half-diagonal of its middle, across and down.
            let apart = (ra.near + ra.far) / 2 + (rb.near + rb.far) / 2
            if apart >= 2.0.squareRoot() * (ra.halfDiagonal + rb.halfDiagonal) { return true }
        }
        guard let between = Sphere.unit(a.centre + b.centre) else { return false }
        let view = Sphere.View.look(between, width: 2, height: 2, fov: 90)
        // A corner behind the view is a point of the outline that overlap finds behind it too.
        guard let p = cornerBox(view, a.outline), let q = cornerBox(view, b.outline) else { return true }
        // overlap's boxes hold these, and pass them by rounding at most.
        let spare = 1e-9 * (1 + max(p[2] - p[0], p[3] - p[1], q[2] - q[0], q[3] - q[1]))
        let w = min(p[2], q[2]) - max(p[0], q[0]) + 2 * spare
        let h = min(p[3], q[3]) - max(p[1], q[1]) + 2 * spare
        if w <= 0 || h <= 0 { return true }
        let both = w * h
        let areaA = (p[2] - p[0]) * (p[3] - p[1]), areaB = (q[2] - q[0]) * (q[3] - q[1])
        let union = max(areaA + areaB - both, areaA, areaB)
        if union <= 0 { return false }
        if both / union > Double(YoloxDecoder.sameLabelIoU) { return false }
        let inside = both > (a.whole && b.whole ? sameLabelInside : cutInside) * min(areaA, areaB)
        if a.label == b.label { return !inside }
        let most = { (box: [Double]) in (box[2] - box[0] + 2 * spare) * (box[3] - box[1] + 2 * spare) }
        return !(inside && min(most(p), most(q)) > pieceSize * max(areaA, areaB))
    }

    /// A box whose centre is `atan(tanHalf)` from the view's middle and whose outline lies within
    /// `reach` of it lies from `near` to `far` from the middle along the line through its centre,
    /// and within `across` of that line. `farCos` is the cosine of the two angles' sum.
    private static func region(_ tanHalf: Double, _ reach: Reach, _ farCos: Double) -> Region {
        let far = (tanHalf + reach.tan) / (1 - tanHalf * reach.tan)
        let spare = 1e-9 * (1 + abs(far))
        return Region(near: (tanHalf - reach.tan) / (1 + tanHalf * reach.tan) - spare, far: far + spare, across: reach.sin / farCos + spare)
    }

    private struct Region {
        let near: Double
        let far: Double
        let across: Double

        var halfDiagonal: Double { ((far - near) * (far - near) / 4 + across * across).squareRoot() }
    }

    /// `[left, top, right, bottom]` round the corners of `outline` in `view`; nil where one is behind it.
    private static func cornerBox(_ view: Sphere.View, _ outline: [Direction]) -> [Double]? {
        var b = [Double.infinity, Double.infinity, -Double.infinity, -Double.infinity]
        for k in Sphere.outlineCorners {
            guard let at = view.project(outline[k]) else { return nil }
            b[0] = min(b[0], at.x)
            b[1] = min(b[1], at.y)
            b[2] = max(b[2], at.x)
            b[3] = max(b[3], at.y)
        }
        return b
    }

    /// Two boxes' areas in one view, and the area they share.
    private struct Overlap {
        let both: Double
        let areaA: Double
        let areaB: Double
    }

    /// Their boxes in a view pointed between them; nil where they do not overlap.
    private static func overlap(_ a: Found, _ b: Found) -> Overlap? {
        if Sphere.dot(a.centre, b.centre) <= 0 { return nil }
        guard let between = Sphere.unit(a.centre + b.centre) else { return nil }
        let view = Sphere.View.look(between, width: 2, height: 2, fov: 90)
        guard let p = bounds(view, a.outline), let q = bounds(view, b.outline) else { return nil }
        let w = min(p[2], q[2]) - max(p[0], q[0])
        let h = min(p[3], q[3]) - max(p[1], q[1])
        if w <= 0 || h <= 0 { return nil }
        return Overlap(both: w * h, areaA: (p[2] - p[0]) * (p[3] - p[1]), areaB: (q[2] - q[0]) * (q[3] - q[1]))
    }

    /// `[left, top, right, bottom]` round `outline` in `view`; nil where part is behind it.
    private static func bounds(_ view: Sphere.View, _ outline: [Direction]) -> [Double]? {
        var b = [Double.infinity, Double.infinity, -Double.infinity, -Double.infinity]
        for d in outline {
            guard let at = view.project(d) else { return nil }
            b[0] = min(b[0], at.x)
            b[1] = min(b[1], at.y)
            b[2] = max(b[2], at.x)
            b[3] = max(b[3], at.y)
        }
        return b
    }
}
