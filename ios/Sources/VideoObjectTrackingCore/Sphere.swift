import Foundation

/// A direction: a unit vector, x to the right (yaw 90°), y up, z ahead (yaw 0°).
typealias Direction = SIMD3<Double>

/// Directions on the sphere of an equirectangular video, and flat views cut from it.
/// `Sphere.java` is the same on Android, and both run the cases in `test-vectors/sphere.json`.
/// `docs/how-it-works.md` → "360° video".
///
/// The equirectangular frame runs from yaw -180° at its left edge to 180° at its right, and from
/// pitch 90° at its top to -90° at its bottom.
enum Sphere {
    static let rad = Double.pi / 180
    /// Samples along each edge of a box when it is carried between the frame and a view.
    static let edgeSamples = 32
    /// Samples a side of a box's area is cut into.
    static let areaSamples = 24
    /// A box at least this wide, as a fraction of the frame, goes all the way round.
    static let wholeWidth = 1 - 1e-6
    /// A box's field of view is this many times its corners' circle, so a centre a degree or two off still holds the subject.
    static let boxFovSpare = 1.1
    /// Turns `middle` takes.
    static let middleTurns = 4

    static func direction(yaw: Double, pitch: Double) -> Direction {
        let y = yaw * rad, p = pitch * rad
        return Direction(cos(p) * sin(y), sin(p), cos(p) * cos(y))
    }

    /// Degrees, -180 to 180; 0 straight overhead and underfoot, where yaw has no meaning.
    static func yaw(_ d: Direction) -> Double {
        if d.x * d.x + d.z * d.z < 1e-18 { return 0 }
        return atan2(d.x, d.z) / rad
    }

    /// Degrees, -90 to 90.
    static func pitch(_ d: Direction) -> Double {
        atan2(d.y, (d.x * d.x + d.z * d.z).squareRoot()) / rad
    }

    /// The direction at `(x, y)` of the frame, as fractions from its top left.
    static func atFrame(_ x: Double, _ y: Double) -> Direction {
        direction(yaw: x * 360 - 180, pitch: 90 - y * 180)
    }

    static func dot(_ a: Direction, _ b: Direction) -> Double {
        (a * b).sum()
    }

    static func cross(_ a: Direction, _ b: Direction) -> Direction {
        Direction(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)
    }

    /// `a` scaled to length 1; nil where it has no length.
    static func unit(_ a: Direction) -> Direction? {
        let n = dot(a, a).squareRoot()
        return n < 1e-12 ? nil : a / n
    }

    /// The angle between two directions, degrees.
    static func angle(_ a: Direction, _ b: Direction) -> Double {
        let c = cross(a, b)
        return atan2(dot(c, c).squareRoot(), dot(a, b)) / rad
    }

    /// `v` turned round the unit axis `k` by the angle whose cosine and sine are given.
    private static func turn(_ v: Direction, _ k: Direction, cos: Double, sin: Double) -> Direction {
        v * cos + cross(k, v) * sin + k * (dot(k, v) * (1 - cos))
    }

    /// A flat (perspective) view of the sphere, as a camera at its centre sees it: `width` ×
    /// `height` pixels, its centre pointed along `forward`, its top along `up`. Coordinates are
    /// pixel centres, as the tracker's are: the view's middle is at `((width - 1) / 2, (height - 1) / 2)`.
    struct View {
        let width: Int
        let height: Int
        /// Pixels from the middle to a point one unit off the view's axis, at distance 1.
        let focal: Double
        let right: Direction
        let up: Direction
        let forward: Direction

        /// Pointed at `yaw`, `pitch`, upright: turned to the yaw first, then tilted to the pitch.
        /// Straight overhead its top is towards yaw + 180°, straight underfoot towards the yaw.
        /// `fov` is the angle across its shorter side.
        static func look(yaw: Double, pitch: Double, width: Int, height: Int, fov: Double) -> View {
            let y = yaw * Sphere.rad, p = pitch * Sphere.rad
            return View(width: width, height: height, focal: focalFor(width: width, height: height, fov: fov),
                        right: Direction(Foundation.cos(y), 0, -Foundation.sin(y)),
                        up: Direction(-Foundation.sin(p) * Foundation.sin(y), Foundation.cos(p), -Foundation.sin(p) * Foundation.cos(y)),
                        forward: Sphere.direction(yaw: yaw, pitch: pitch))
        }

        /// Pointed at `d` by the view of `look` at its yaw and pitch.
        static func look(_ d: Direction, width: Int, height: Int, fov: Double) -> View {
            look(yaw: Sphere.yaw(d), pitch: Sphere.pitch(d), width: width, height: height, fov: fov)
        }

        static func focalFor(width: Int, height: Int, fov: Double) -> Double {
            (Double(min(width, height)) / 2) / tan(fov / 2 * Sphere.rad)
        }

        /// The same view pointed at `target` and upright, as `look` points it.
        func uprightAt(_ target: Direction) -> View {
            let upright = View.look(target, width: width, height: height, fov: 90)
            return View(width: width, height: height, focal: focal, right: upright.right, up: upright.up, forward: upright.forward)
        }

        /// The same view turned the shortest way to point at `target`: it keeps its roll along the way.
        func turnedTo(_ target: Direction) -> View {
            let axis = Sphere.cross(forward, target)
            let sin = Sphere.dot(axis, axis).squareRoot()
            let cos = Sphere.dot(forward, target)
            if sin < 1e-12 {
                if cos > 0 { return self }
                // Straight behind: half a turn round the view's up.
                return View(width: width, height: height, focal: focal, right: -right, up: up, forward: -forward)
            }
            let k = axis / sin
            return View(width: width, height: height, focal: focal, right: Sphere.turn(right, k, cos: cos, sin: sin),
                        up: Sphere.turn(up, k, cos: cos, sin: sin), forward: Sphere.unit(target) ?? forward)
        }

        var centreX: Double { Double(width - 1) / 2 }
        var centreY: Double { Double(height - 1) / 2 }

        /// The direction through pixel `(x, y)`.
        func ray(_ x: Double, _ y: Double) -> Direction {
            let a = (x - centreX) / focal
            let b = -(y - centreY) / focal
            return Sphere.unit(forward + right * a + up * b) ?? forward
        }

        /// Where `d` falls in the view; nil for a direction at or behind its side.
        func project(_ d: Direction) -> (x: Double, y: Double)? {
            let z = Sphere.dot(d, forward)
            if z <= 1e-6 { return nil }
            return (centreX + focal * Sphere.dot(d, right) / z, centreY - focal * Sphere.dot(d, up) / z)
        }

        /// The view drawn from the brightness of an equirectangular frame, bilinear, the frame
        /// wrapping round from its right edge to its left.
        func render(_ frame: LumaFrame) -> LumaFrame {
            var out = [UInt8](repeating: 0, count: width * height)
            let fw = frame.width, fh = frame.height
            frame.pixels.withUnsafeBufferPointer { src in
                out.withUnsafeMutableBufferPointer { out in
                    for y in 0..<height {
                        let b = -(Double(y) - centreY) / focal
                        for x in 0..<width {
                            let a = (Double(x) - centreX) / focal
                            let d = forward + right * a + up * b
                            let flat = (d.x * d.x + d.z * d.z).squareRoot()
                            let u = (atan2(d.x, d.z) / Double.pi + 1) / 2 * Double(fw) - 0.5
                            let v = (0.5 - atan2(d.y, flat) / Double.pi) * Double(fh) - 0.5
                            out[y * width + x] = UInt8(View.bilinear(src, fw, fh, u, v).rounded())
                        }
                    }
                }
            }
            return LumaFrame(width: width, height: height, pixels: out, timeUs: frame.timeUs)
        }

        private static func bilinear(_ src: UnsafeBufferPointer<UInt8>, _ w: Int, _ h: Int, _ u: Double, _ v: Double) -> Double {
            let fu = u.rounded(.down)
            let x0 = Int(fu)
            let tx = u - fu
            let vv = max(0, min(Double(h - 1), v))
            let y0 = h == 1 ? 0 : min(h - 2, Int(vv))
            let ty = vv - Double(y0)
            let y1 = min(h - 1, y0 + 1)
            let xa = ((x0 % w) + w) % w
            let xb = ((x0 + 1) % w + w) % w
            let top = Double(src[y0 * w + xa]) * (1 - tx) + Double(src[y0 * w + xb]) * tx
            let bottom = Double(src[y1 * w + xa]) * (1 - tx) + Double(src[y1 * w + xb]) * tx
            return top * (1 - ty) + bottom * ty
        }
    }

    /// The part of the sphere a box of the frame covers: its middle, its outline, its area and its size as an angle.
    struct Region {
        let centre: Direction
        /// Directions round its edge.
        let outline: [Direction]
        /// Directions spread evenly over it, and the share of its area each stands for.
        let area: [Direction]
        let weight: [Double]
        /// Twice the widest angle from its middle to its edge, degrees.
        let sizeDeg: Double

        init(centre: Direction, outline: [Direction], area: [Direction], weight: [Double]) {
            self.centre = centre
            self.outline = outline
            self.area = area
            self.weight = weight
            sizeDeg = 2 * (outline.map { Sphere.angle(centre, $0) }.max() ?? 0)
        }
    }

    /// The part of the sphere covered by the box `(x, y, width, height)` of the frame, as
    /// fractions; `x + width` may pass 1, across the right edge onto the left. Its middle is the
    /// box's own middle, yaw and pitch halfway across: the mean of its area lies nearer the
    /// horizon than the subject drawn round. A box as wide as the frame has no middle yaw: its
    /// middle is the mean of its directions, each weighted by the area it stands for, which is the
    /// point overhead or underfoot for a box that reaches the top or the bottom.
    static func region(x: Double, y: Double, width: Double, height: Double) -> Region {
        let n = areaSamples
        var area: [Direction] = []
        var weight: [Double] = []
        area.reserveCapacity(n * n)
        var sum = Direction(0, 0, 0)
        var total = 0.0
        for j in 0..<n {
            let fy = y + (Double(j) + 0.5) * height / Double(n)
            let w = cos((90 - fy * 180) * rad)
            for i in 0..<n {
                let d = atFrame(x + (Double(i) + 0.5) * width / Double(n), fy)
                area.append(d)
                weight.append(w)
                total += w
                sum += d * w
            }
        }
        weight = weight.map { $0 / total }
        var centre = width < wholeWidth ? nil : unit(sum)
        // A band all the way round with no pole in it has no middle either: its centre line's middle stands in.
        if centre == nil || dot(sum, sum).squareRoot() < 1e-3 * total { centre = atFrame(x + width / 2, y + height / 2) }
        var outline: [Direction] = []
        for i in 0...edgeSamples {
            let t = Double(i) / Double(edgeSamples)
            outline.append(atFrame(x + t * width, y))
            outline.append(atFrame(x + t * width, y + height))
            outline.append(atFrame(x, y + t * height))
            outline.append(atFrame(x + width, y + t * height))
        }
        return Region(centre: centre ?? atFrame(x + width / 2, y + height / 2), outline: outline, area: area, weight: weight)
    }

    /// The part of the sphere round points of the frame, `[x0, y0, …]`: their middle, and the points as its outline.
    static func points(_ xy: [Float]) -> Region {
        let outline = (0..<(xy.count / 2)).map { atFrame(Double(xy[2 * $0]), Double(xy[2 * $0 + 1])) }
        let sum = outline.reduce(Direction(0, 0, 0), +)
        let weight = Array(repeating: 1 / Double(outline.count), count: outline.count)
        return Region(centre: unit(sum) ?? outline[0], outline: outline, area: outline, weight: weight)
    }

    /// The box in `view` that stands for `region`, `(left, top, width, height)` in pixel centres,
    /// held to the view: the box round the region's middle with the same spread as the region's
    /// area seen in the view. A box of the frame near a pole covers far more than the box round its
    /// subject; the box round its outline would be mostly background. Nil where the region
    /// reaches behind the view's side.
    static func viewBox(_ view: View, _ region: Region) -> [Float]? {
        for d in region.outline where view.project(d) == nil { return nil }
        var mx = 0.0, my = 0.0, mxx = 0.0, myy = 0.0
        for (i, d) in region.area.enumerated() {
            guard let at = view.project(d) else { return nil }
            let w = region.weight[i]
            mx += w * at.x
            my += w * at.y
            mxx += w * at.x * at.x
            myy += w * at.y * at.y
        }
        // A box of side 2a is uniform from -a to a: its spread is a / √3.
        let halfW = (3 * max(0, mxx - mx * mx)).squareRoot()
        let halfH = (3 * max(0, myy - my * my)).squareRoot()
        guard let middle = view.project(region.centre) else { return nil }
        (mx, my) = (middle.x, middle.y)
        let left = max(-0.5, mx - halfW)
        let top = max(-0.5, my - halfH)
        let right = min(Double(view.width) - 0.5, mx + halfW)
        let bottom = min(Double(view.height) - 0.5, my + halfH)
        return [Float(left), Float(top), Float(right - left), Float(bottom - top)]
    }

    /// Directions round the box of `view` with centre `(cx, cy)` and size `w × h`, pixels.
    static func outline(_ view: View, _ cx: Double, _ cy: Double, _ w: Double, _ h: Double) -> [Direction] {
        var out: [Direction] = []
        out.reserveCapacity(4 * (edgeSamples + 1))
        for i in 0...edgeSamples {
            let t = Double(i) / Double(edgeSamples) - 0.5
            out.append(view.ray(cx + t * w, cy - h / 2))
            out.append(view.ray(cx + t * w, cy + h / 2))
            out.append(view.ray(cx - w / 2, cy + t * h))
            out.append(view.ray(cx + w / 2, cy + t * h))
        }
        return out
    }

    /// The middle of a box of a view, given its outline: the direction at the middle of the box
    /// round the outline in a view pointed there, found by pointing a view at the middle and
    /// again. Far from a view's axis the view stretches the far side of a subject, so the box's
    /// own middle lies off the subject's; seen straight on it does not.
    static func middle(_ outline: [Direction], from start: Direction) -> Direction {
        var centre = start
        for _ in 0..<middleTurns {
            let view = View.look(centre, width: 2, height: 2, fov: 90)
            var left = Double.infinity, top = Double.infinity, right = -Double.infinity, bottom = -Double.infinity
            for d in outline {
                guard let at = view.project(d) else { return centre }
                left = min(left, at.x)
                right = max(right, at.x)
                top = min(top, at.y)
                bottom = max(bottom, at.y)
            }
            centre = view.ray((left + right) / 2, (top + bottom) / 2)
        }
        return centre
    }

    /// The box of the frame round the box of `view` with centre `(cx, cy)` and size `w × h`:
    /// `[x, y, width, height]` as fractions, `x` from 0 to below 1 and `x + width` past 1 where it
    /// lies across the edges. Where it covers the point straight overhead or underfoot it is as
    /// wide as the frame and reaches the top or the bottom.
    static func frameBox(_ view: View, _ cx: Double, _ cy: Double, _ w: Double, _ h: Double) -> [Double] {
        let outline = outline(view, cx, cy, w, h)
        var low = 90.0, high = -90.0
        for d in outline {
            let p = pitch(d)
            low = min(low, p)
            high = max(high, p)
        }
        func inside(_ at: (x: Double, y: Double)?) -> Bool {
            guard let at = at else { return false }
            return abs(at.x - cx) <= w / 2 && abs(at.y - cy) <= h / 2
        }
        if inside(view.project(Direction(0, 1, 0))) { return [0, 0, 1, (90 - low) / 180] }
        if inside(view.project(Direction(0, -1, 0))) {
            let top = (90 - high) / 180
            return [0, top, 1, 1 - top]
        }
        let centreYaw = yaw(view.ray(cx, cy))
        var left = Double.infinity, right = -Double.infinity
        for d in outline {
            var off = yaw(d) - centreYaw
            off -= 360 * (off / 360).rounded(.toNearestOrEven)
            left = min(left, off)
            right = max(right, off)
        }
        var x = (centreYaw + left + 180) / 360
        x -= x.rounded(.down)
        return [x, (90 - high) / 180, min(1, (right - left) / 360), (high - low) / 180]
    }

    /// The angle across the smallest circle round `centre` that holds every direction of
    /// `around`, degrees. For a box, its corners are enough: the farthest point of a flat box
    /// from a direction is one of its corners.
    static func fieldOfView(_ centre: Direction, _ around: [Direction]) -> Double {
        2 * (around.map { angle(centre, $0) }.max() ?? 0)
    }

    /// The field of view of the box of `view` with centre `(cx, cy)`, seen from `centre`, degrees.
    static func boxFieldOfView(_ centre: Direction, _ view: View, _ cx: Double, _ cy: Double, _ w: Double, _ h: Double) -> Double {
        min(360, boxFovSpare * fieldOfView(centre, corners(view, cx, cy, w, h)))
    }

    /// The four corners of the box of `view` with centre `(cx, cy)` and size `w × h`.
    static func corners(_ view: View, _ cx: Double, _ cy: Double, _ w: Double, _ h: Double) -> [Direction] {
        [view.ray(cx - w / 2, cy - h / 2), view.ray(cx + w / 2, cy - h / 2),
         view.ray(cx - w / 2, cy + h / 2), view.ray(cx + w / 2, cy + h / 2)]
    }
}
