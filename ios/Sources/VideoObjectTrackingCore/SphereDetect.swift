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
    /// Two boxes overlapping more than `YoloxDecoder.sameLabelIoU`, or where this much of the
    /// smaller lies in the larger, are one subject: of one label, or seen in different views, where
    /// the model may name one subject differently. Two boxes of different labels in one view are
    /// one only past `YoloxDecoder.anyLabelIoU`, as on flat video.
    static let sameLabelInside = 0.7
    /// Or this much, where a view's edge cuts one of them: the box round a cut piece near a view's
    /// edge, where the view stretches most, holds background the subject's box does not.
    static let cutInside = 0.5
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

    /// Each subject once: whole detections first, then nearest their view's middle, each joining the
    /// first earlier one it matches; the first of a group stands for it, with the label and
    /// confidence of the group's most confident. How-it-works → "Merging".
    static func merge(_ all: [Found], maxResults: Int) -> [Found] {
        let order = all.enumerated().sorted { a, b in
            if a.element.whole != b.element.whole { return a.element.whole }
            if a.element.offAxis != b.element.offAxis { return a.element.offAxis < b.element.offAxis }
            return a.offset < b.offset
        }.map(\.element)
        var group = Array(order.indices)
        var best = Array(order.indices)
        var kept: [Int] = []
        for i in order.indices {
            // Against the ones dropped too: a piece another view cut off a dropped box is that subject.
            if let j = order[..<i].indices.first(where: { same(order[i], order[$0]) }) { group[i] = group[j] }
            if group[i] == i {
                kept.append(i)
            } else if order[i].confidence > order[best[group[i]]].confidence {
                best[group[i]] = i
            }
        }
        let out = kept.map { i -> Found in
            let f = order[i], named = order[best[i]]
            return Found(label: named.label, confidence: named.confidence, view: f.view, whole: f.whole, offAxis: f.offAxis,
                         centre: f.centre, outline: f.outline, box: f.box, fieldOfView: f.fieldOfView)
        }
        let sorted = out.enumerated().sorted { a, b in
            a.element.confidence != b.element.confidence ? a.element.confidence > b.element.confidence : a.offset < b.offset
        }.map(\.element)
        return Array(sorted.prefix(maxResults))
    }

    /// Whether two detections are one subject: their boxes compared in a view pointed between them.
    static func same(_ a: Found, _ b: Found) -> Bool {
        if Sphere.dot(a.centre, b.centre) <= 0 { return false }
        guard let between = Sphere.unit(a.centre + b.centre) else { return false }
        let view = Sphere.View.look(between, width: 2, height: 2, fov: 90)
        guard let p = bounds(view, a.outline), let q = bounds(view, b.outline) else { return false }
        let w = min(p[2], q[2]) - max(p[0], q[0])
        let h = min(p[3], q[3]) - max(p[1], q[1])
        if w <= 0 || h <= 0 { return false }
        let overlap = w * h
        let areaP = (p[2] - p[0]) * (p[3] - p[1])
        let areaQ = (q[2] - q[0]) * (q[3] - q[1])
        let iou = overlap / (areaP + areaQ - overlap)
        if iou > Double(YoloxDecoder.anyLabelIoU) { return true }
        if a.view == b.view && a.label != b.label { return false }
        if iou > Double(YoloxDecoder.sameLabelIoU) { return true }
        return overlap > (a.whole && b.whole ? sameLabelInside : cutInside) * min(areaP, areaQ)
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
