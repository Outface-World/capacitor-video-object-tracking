import Foundation

/// Follows a subject over the sphere of an equirectangular video: the tracker runs on a flat view
/// cut round the subject from each frame, and the view turns after it. `SphereFollower.java` is
/// the same on Android. `docs/how-it-works.md` → "360° video".
final class SphereFollower: Follower {
    /// The view's side, pixels.
    static let viewSize = 480
    /// The view is this many times as wide as the subject, as an angle, within the bounds below.
    static let viewPerSubject = 2.0
    static let minViewDeg = 60.0
    static let maxViewDeg = 120.0
    /// The view turns once the subject's centre is this far from its middle, pixels.
    static let turnAfter = Double(viewSize) / 8
    /// Within this pitch of the horizon the view turns upright, so a subject standing upright
    /// stays so in it. Nearer the points overhead and underfoot it turns the shortest way.
    static let uprightWithin = 75.0

    private let tracker: SubjectTracker
    private let isBox: Bool
    private(set) var view: Sphere.View
    /// The equirectangular frame it is on, drawn again when the view turns.
    private var frame: LumaFrame

    /// `subject` normalised to the equirectangular frame.
    init(_ seed: LumaFrame, _ subject: TrackSubject) {
        let region: Sphere.Region
        switch subject {
        case let .box(x, y, width, height):
            isBox = true
            region = Sphere.region(x: Double(x), y: Double(y), width: Double(width), height: Double(height))
        case let .points(points):
            isBox = false
            region = Sphere.points(points)
        }
        let fov = max(Self.minViewDeg, min(Self.maxViewDeg, Self.viewPerSubject * region.sizeDeg))
        view = Sphere.View.look(region.centre, width: Self.viewSize, height: Self.viewSize, fov: fov)
        frame = seed
        let pyramid = FlowPyramid(view.render(seed))
        if isBox {
            // A box reaching behind the view's side is held to the view.
            let box = Sphere.viewBox(view, region) ?? [-0.5, -0.5, Float(Self.viewSize), Float(Self.viewSize)]
            tracker = SubjectTracker(pyramid, boxAt: box[0] + box[2] / 2, box[1] + box[3] / 2, width: box[2], height: box[3],
                                     aroundSubject: true)
        } else {
            var points: [Float] = []
            for d in region.outline {
                let at = view.project(d) ?? (x: view.centreX, y: view.centreY)
                points.append(Float(at.x))
                points.append(Float(at.y))
            }
            tracker = SubjectTracker(pyramid, pixelPoints: points)
        }
    }

    func nothingToFollow() -> SubjectTracker.Nothing? { tracker.nothingToFollow() }

    func step(_ next: LumaFrame) -> Bool {
        let on = tracker.step(FlowPyramid(view.render(next)))
        frame = next
        if on { turn() }
        return on
    }

    /// The direction of the subject's centre: the box's, or the mean of the points still followed.
    private func centre() -> Direction {
        if isBox {
            let c = tracker.centre(0)
            return view.ray(Double(c.x), Double(c.y))
        }
        var sum = Direction(0, 0, 0)
        for i in 0..<tracker.count where tracker.isAlive(i) {
            let c = tracker.centre(i)
            sum += view.ray(Double(c.x), Double(c.y))
        }
        return Sphere.unit(sum) ?? view.forward
    }

    /// Point the view at the subject once it has drifted from the middle, carrying the tracker over.
    private func turn() {
        let centre = centre()
        guard let at = view.project(centre) else { return }
        if hypot(at.x - view.centreX, at.y - view.centreY) <= Self.turnAfter { return }
        let from = view
        let to = abs(Sphere.pitch(centre)) < Self.uprightWithin ? view.uprightAt(centre) : view.turnedTo(centre)
        tracker.move({ xy in
            var out = xy
            for i in 0..<(xy.count / 2) {
                if let p = to.project(from.ray(Double(xy[2 * i]), Double(xy[2 * i + 1]))) {
                    out[2 * i] = Float(p.x)
                    out[2 * i + 1] = Float(p.y)
                }
            }
            return out
        }, redrawn: FlowPyramid(to.render(frame)))
        view = to
    }

    func row(timeUs: Int64) -> TrackRow {
        let tracked = tracker.tracked
        guard tracker.anyAlive else {
            return TrackRow(timeUs: timeUs, isBox: isBox, values: Array(repeating: 0, count: isBox ? 4 : 2 * tracker.count),
                            tracked: tracked, confidence: 0, sphere: nil)
        }
        let centre = centre()
        let fov: Double
        var values: [Float]
        if isBox {
            let c = tracker.centre(0)
            let size = tracker.boxSize
            let (cx, cy, w, h) = (Double(c.x), Double(c.y), Double(size.width), Double(size.height))
            let box = Sphere.frameBox(view, cx, cy, w, h)
            values = [Float(Self.wrapped(box[0])), Float(box[1]), Float(box[2]), Float(box[3])]
            fov = Sphere.boxFieldOfView(centre, view, cx, cy, w, h)
        } else {
            values = Array(repeating: 0, count: 2 * tracker.count)
            var followed: [Direction] = []
            for i in 0..<tracker.count where tracked[i] {
                let c = tracker.centre(i)
                let d = view.ray(Double(c.x), Double(c.y))
                followed.append(d)
                values[2 * i] = Float(Self.wrapped((Sphere.yaw(d) + 180) / 360))
                values[2 * i + 1] = Float((90 - Sphere.pitch(d)) / 180)
            }
            fov = Sphere.fieldOfView(centre, followed)
        }
        return TrackRow(timeUs: timeUs, isBox: isBox, values: values, tracked: tracked, confidence: tracker.confidence,
                        sphere: [Sphere.yaw(centre), Sphere.pitch(centre), fov])
    }

    /// A left edge held below 1 once rounded to a 100,000th: 1 is the frame's left edge again.
    private static func wrapped(_ x: Double) -> Double {
        x >= 1 - 5e-6 ? 0 : x
    }
}
