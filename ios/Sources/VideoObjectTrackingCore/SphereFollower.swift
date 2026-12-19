import Foundation

/// Follows a subject over the sphere of an equirectangular video: the tracker runs on a flat view
/// cut round the subject from each frame, and the view turns after it. `SphereFollower.java` is
/// the same on Android. `docs/how-it-works.md` → "360° video".
final class SphereFollower: Follower {
    /// The view's side, pixels.
    static let viewSize = 480
    /// The view is this many times as wide as the subject, as an angle, within `viewDeg`'s bounds.
    static let viewPerSubject = 2.0
    static let maxViewDeg = 120.0
    /// The view turns once the subject's centre is this far from its middle, pixels.
    static let turnAfter = Double(viewSize) / 8
    /// Within this pitch of the horizon the view turns upright, so a subject standing upright
    /// stays so in it. Nearer the points overhead and underfoot it turns the shortest way.
    static let uprightWithin = 75.0

    private let tracker: SubjectTracker
    private let isBox: Bool
    /// The first point the start view cannot place, which has nothing to follow.
    private var unplaced: Int?
    /// For a box: `uprightRoll` at its centre in the view it was drawn in; nil until one is known.
    private var drawnRoll: Double?
    private(set) var view: Sphere.View
    /// Whether `view` is upright, as `Sphere.View.look` and `uprightAt` point it.
    private var upright = true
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
        view = Sphere.View.look(region.centre, width: Self.viewSize, height: Self.viewSize,
                                fov: Self.viewDeg(region.sizeDeg, frameHeight: seed.height))
        frame = seed
        let pyramid = FlowPyramid(view.render(seed))
        if isBox {
            // A box reaching behind the view's side is held to the view.
            let box = Sphere.viewBox(view, region) ?? [-0.5, -0.5, Float(Self.viewSize), Float(Self.viewSize)]
            tracker = SubjectTracker(pyramid, boxAt: box[0] + box[2] / 2, box[1] + box[3] / 2, width: box[2], height: box[3],
                                     aroundSubject: true)
            let c = tracker.centre(0)
            drawnRoll = Self.uprightRoll(view, Double(c.x), Double(c.y))
        } else {
            var points: [Float] = []
            for (i, d) in region.outline.enumerated() {
                var at = (x: view.centreX, y: view.centreY)
                if let placed = view.project(d) {
                    at = placed
                } else if unplaced == nil {
                    unplaced = i
                }
                points.append(Float(at.x))
                points.append(Float(at.y))
            }
            tracker = SubjectTracker(pyramid, pixelPoints: points)
        }
    }

    /// The view's angle for a subject `sizeDeg` across on a frame `frameHeight` high: never so narrow
    /// that its middle samples the frame finer than the frame's own pixels, which would leave a
    /// point's patch too smooth to follow.
    static func viewDeg(_ sizeDeg: Double, frameHeight: Int) -> Double {
        let coarsest = 2 * atan(Double(viewSize) / 2 * Double.pi / Double(frameHeight)) / Sphere.rad
        return min(maxViewDeg, max(coarsest, viewPerSubject * sizeDeg))
    }

    func nothingToFollow() -> SubjectTracker.Nothing? {
        if let unplaced { return .point(unplaced) }
        return tracker.nothingToFollow()
    }

    func step(_ next: LumaFrame) -> Bool {
        let on = tracker.step(FlowPyramid(view.render(next)))
        frame = next
        // An upright view holds a standing subject upright wherever it is in it; one turned the shortest way does not.
        if on && (turn() || !upright) && isBox { turnBox() }
        return on
    }

    /// Turn the box with the way up where it now is in the view (`uprightRoll`).
    private func turnBox() {
        let c = tracker.centre(0)
        guard let roll = Self.uprightRoll(view, Double(c.x), Double(c.y)) else { return }
        if drawnRoll == nil { drawnRoll = roll }
        tracker.turnBox(roll - (drawnRoll ?? roll))
    }

    /// How far `view` is turned at its pixel `(x, y)` from upright, where up is towards the point
    /// overhead, radians; nil on that point or the one underfoot, where no way is up. The box turns
    /// with it, so a subject that stands upright keeps an upright box after a turn.
    static func uprightRoll(_ view: Sphere.View, _ x: Double, _ y: Double) -> Double? {
        let c = view.ray(x, y)
        guard abs(c.y) <= 1 - 1e-9, let north = Sphere.unit(Direction(-c.y * c.x, 1 - c.y * c.y, -c.y * c.z)),
              let step = Sphere.unit(c + 1e-3 * north),
              let a = view.project(c), let b = view.project(step) else { return nil }
        return atan2(b.x - a.x, a.y - b.y)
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

    /// Point the view at the subject once it has drifted from the middle, carrying the tracker over. Returns whether it turned.
    private func turn() -> Bool {
        let centre = centre()
        guard let at = view.project(centre) else { return false }
        if hypot(at.x - view.centreX, at.y - view.centreY) <= Self.turnAfter { return false }
        let from = view
        upright = abs(Sphere.pitch(centre)) < Self.uprightWithin
        let to = upright ? view.uprightAt(centre) : view.turnedTo(centre)
        let isBox = isBox
        tracker.move({ xy in
            var out = xy
            for i in 0..<(xy.count / 2) {
                if let p = to.project(from.ray(Double(xy[2 * i]), Double(xy[2 * i + 1]))) {
                    out[2 * i] = Float(p.x)
                    out[2 * i + 1] = Float(p.y)
                } else if !isBox {
                    // A point the new view cannot place is lost.
                    out[2 * i] = .nan
                    out[2 * i + 1] = .nan
                }
            }
            return out
        }, redrawn: FlowPyramid(to.render(frame)))
        view = to
        return true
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
