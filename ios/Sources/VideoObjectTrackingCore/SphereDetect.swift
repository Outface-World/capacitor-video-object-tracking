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
    /// A box cut by its view's edge and a box from another view are one subject when this much of
    /// the smaller lies in the larger: the box round a piece near a view's edge, where the view
    /// stretches most, holds background the subject's box does not, so either may be the larger.
    static let cutInside = 0.4
    /// Where one of two boxes from two views is cut by its view's edge, they are one subject only if
    /// the smaller is more than this share of the larger: a box far smaller is a subject inside the
    /// other (a bag on a person), while a piece's box, stretched near its view's edge, is within a
    /// few times the subject's.
    static let pieceSize = 0.1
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

    /// Each subject once, in two stages: boxes of one label grouped, then groups of different
    /// labels joined where no view holds both. The first of a group, whole and nearest its view's
    /// middle, stands for it with the label and confidence of its most confident. How-it-works →
    /// "Merging".
    static func merge(_ all: [Found], maxResults: Int) -> [Found] {
        let order = all.enumerated().sorted { a, b in
            if a.element.whole != b.element.whole { return a.element.whole }
            if a.element.offAxis != b.element.offAxis { return a.element.offAxis < b.element.offAxis }
            return a.offset < b.offset
        }.map(\.element)
        let pairs = pairs(order)
        var groups = oneLabelGroups(pairs)
        joinGroups(&groups, pairs)
        let out = groups.map { members -> Found in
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

    /// Every two of `order` compared; nil on the diagonal.
    private static func pairs(_ order: [Found]) -> [[Pair?]] {
        var pairs = [[Pair?]](repeating: [Pair?](repeating: nil, count: order.count), count: order.count)
        for i in order.indices {
            for j in 0..<i {
                pairs[i][j] = pair(order[i], order[j])
                pairs[j][i] = pairs[i][j]
            }
        }
        return pairs
    }

    /// The first stage: each detection, in order, joins the group it overlaps best by the decoder's rule or as a piece of one label.
    private static func oneLabelGroups(_ pairs: [[Pair?]]) -> [[Int]] {
        var groups: [[Int]] = []
        for i in pairs.indices {
            var into: Int?
            var bestIoU = -1.0
            for (g, members) in groups.enumerated() {
                let iou = joins(pairs, [i], members, oneLabel: true)
                if iou > bestIoU {
                    bestIoU = iou
                    into = g
                }
            }
            if let into = into { groups[into].append(i) } else { groups.append([i]) }
        }
        return groups
    }

    /// The second stage: two groups join, the best pair first, while any pair can.
    private static func joinGroups(_ groups: inout [[Int]], _ pairs: [[Pair?]]) {
        while true {
            var bestA = -1, bestB = -1, bestIoU = -1.0
            for a in groups.indices {
                for b in groups.indices where b > a {
                    let iou = joins(pairs, groups[a], groups[b], oneLabel: false)
                    if iou > bestIoU {
                        bestA = a
                        bestB = b
                        bestIoU = iou
                    }
                }
            }
            if bestA < 0 { return }
            groups[bestA] += groups.remove(at: bestB)
        }
    }

    /// Two detections' boxes compared in a view pointed between them.
    private struct Pair {
        let iou: Double
        /// Whether they are one subject by the decoder's rule.
        let decoded: Bool
        /// Whether one view holds both as two subjects: they are never one.
        let apart: Bool
        /// Whether, from two views, one is cut by its view's edge and they are one subject by `cutInside` and `pieceSize`.
        let piece: Bool
        let sameLabel: Bool
    }

    private static func pair(_ a: Found, _ b: Found) -> Pair {
        let sameLabel = a.label == b.label
        let oneView = a.view == b.view
        guard let o = overlap(a, b) else { return Pair(iou: 0, decoded: false, apart: oneView, piece: false, sameLabel: sameLabel) }
        let iou = o.both / (o.areaA + o.areaB - o.both)
        let decoded = iou > Double(YoloxDecoder.anyLabelIoU) || (sameLabel && iou > Double(YoloxDecoder.sameLabelIoU))
        let smaller = min(o.areaA, o.areaB)
        let piece = !oneView && !(a.whole && b.whole) && o.both > cutInside * smaller && smaller > pieceSize * max(o.areaA, o.areaB)
        return Pair(iou: iou, decoded: decoded, apart: oneView && !decoded, piece: piece, sameLabel: sameLabel)
    }

    /// The best IoU of a pair that joins groups `g` and `h`, or -1 where none does or one view holds
    /// a member of each as two subjects. With `oneLabel` a pair joins by the decoder's rule or as a
    /// piece of one label; without, past `YoloxDecoder.sameLabelIoU` or as a piece.
    private static func joins(_ pairs: [[Pair?]], _ g: [Int], _ h: [Int], oneLabel: Bool) -> Double {
        var best = -1.0
        for i in g {
            for j in h {
                guard let p = pairs[i][j] else { continue }
                if p.apart { return -1 }
                let join = oneLabel ? p.decoded || (p.sameLabel && p.piece) : p.iou > Double(YoloxDecoder.sameLabelIoU) || p.piece
                if join { best = max(best, p.iou) }
            }
        }
        return best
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
