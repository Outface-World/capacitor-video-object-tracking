import Foundation
@testable import VideoObjectTrackingCore

/// A generated equirectangular scene: a textured card 30° high, as a camera at the centre of the
/// sphere sees it, moving along a great circle whose highest point is 80° up, upright, over a
/// textured background that stands still. The clips have no path this near a pole, so this draws
/// one without a decoder. Android's `SphereScene.java` draws the same path.
final class SphereScene: FrameReader {
    static let cardHeightDeg = 30.0
    static let cardAspect = 740.0 / 1220
    static let fps = 30.0

    let width: Int
    let height: Int
    let frames: Int
    private let halfW: Double
    private let halfH: Double
    private let textureW = 120
    private let textureH: Int
    private let texture: [Float]
    private let directions: [Direction]
    private let ground: [UInt8]

    init(width: Int = 1280, height: Int = 640, frames: Int = 91) {
        self.width = width
        self.height = height
        self.frames = frames
        halfH = tan(Self.cardHeightDeg / 2 * Sphere.rad)
        halfW = halfH * Self.cardAspect
        textureH = Int((Double(textureW) / Self.cardAspect).rounded())
        texture = Texture.smooth(seed: 11, textureW, textureH, cell: 6)
        var directions: [Direction] = []
        directions.reserveCapacity(width * height)
        for y in 0..<height {
            for x in 0..<width {
                directions.append(Sphere.atFrame((Double(x) + 0.5) / Double(width), (Double(y) + 0.5) / Double(height)))
            }
        }
        self.directions = directions
        ground = directions.map { UInt8(Self.background($0).rounded()) }
    }

    func timeUs(_ frame: Int) -> Int64 {
        Int64((Double(frame) * 1e6 / Self.fps).rounded())
    }

    /// The card's centre, up and right on `frame`.
    private func axes(_ frame: Int) -> (c: Direction, up: Direction, right: Direction) {
        let a = (-45 + 90 * Double(frame) / Double(frames - 1)) * Sphere.rad
        let peak = Sphere.direction(yaw: 0, pitch: 80)
        let c = Sphere.unit(Direction(sin(a), cos(a) * peak.y, cos(a) * peak.z))!
        let up = Sphere.unit(Direction(0, 1, 0) - c * c.y)!
        return (c, up, Sphere.cross(up, c))
    }

    func centre(_ frame: Int) -> Direction { axes(frame).c }

    /// The angle across the smallest circle round the card's centre that holds it.
    var sizeDeg: Double { 2 * atan((halfW * halfW + halfH * halfH).squareRoot()) / Sphere.rad }

    func corners(_ frame: Int) -> [Direction] {
        let k = axes(frame)
        return [(-1.0, -1.0), (-1, 1), (1, -1), (1, 1)].map { Sphere.unit(k.c + k.right * ($0.0 * halfW) + k.up * ($0.1 * halfH))! }
    }

    /// A box drawn close round the card on `frame`, as fractions of the frame: its edges sampled,
    /// as wide as the frame where it holds the point overhead.
    func box(_ frame: Int) -> [Float] {
        let k = axes(frame)
        let centreYaw = Sphere.yaw(k.c)
        var low = 90.0, high = -90.0, left = Double.infinity, right = -Double.infinity
        for i in 0...64 {
            let a = -1 + 2 * Double(i) / 64
            for (s, t) in [(a, -1.0), (a, 1), (-1, a), (1, a)] {
                let d = Sphere.unit(k.c + k.right * (s * halfW) + k.up * (t * halfH))!
                low = min(low, Sphere.pitch(d))
                high = max(high, Sphere.pitch(d))
                var off = Sphere.yaw(d) - centreYaw
                off -= 360 * (off / 360).rounded()
                left = min(left, off)
                right = max(right, off)
            }
        }
        let pole = Direction(0, 1, 0)
        let along = Sphere.dot(pole, k.c)
        if along > 0, abs(Sphere.dot(pole, k.right) / along / halfW) <= 1, abs(Sphere.dot(pole, k.up) / along / halfH) <= 1 {
            return [0, 0, 1, Float((90 - low) / 180)]
        }
        var x = (centreYaw + left + 180) / 360
        x -= x.rounded(.down)
        return [Float(x), Float((90 - high) / 180), Float((right - left) / 360), Float((high - low) / 180)]
    }

    private func luma(_ frame: Int) -> [UInt8] {
        var out = ground
        let k = axes(frame)
        let reach = cos((sizeDeg / 2 + 2) * Sphere.rad)
        let top = max(0, Int((90 - min(90, Sphere.pitch(k.c) + sizeDeg / 2 + 2)) / 180 * Double(height)) - 1)
        let bottom = min(height, Int((90 - (Sphere.pitch(k.c) - sizeDeg / 2 - 2)) / 180 * Double(height)) + 2)
        for y in top..<bottom {
            for x in 0..<width where Sphere.dot(directions[y * width + x], k.c) >= reach {
                var sum = 0.0
                for j in 0..<2 {
                    for i in 0..<2 {
                        let d = Sphere.atFrame((Double(x) + (Double(i) + 0.5) / 2) / Double(width), (Double(y) + (Double(j) + 0.5) / 2) / Double(height))
                        let v = card(k, d)
                        sum += v < 0 ? Self.background(d) : v
                    }
                }
                out[y * width + x] = UInt8((sum / 4).rounded())
            }
        }
        return out
    }

    private func card(_ k: (c: Direction, up: Direction, right: Direction), _ d: Direction) -> Double {
        let along = Sphere.dot(d, k.c)
        if along <= 0 { return -1 }
        let s = Sphere.dot(d, k.right) / along / halfW
        let t = Sphere.dot(d, k.up) / along / halfH
        if s < -1 || s > 1 || t < -1 || t > 1 { return -1 }
        let tx = min(Double(textureW - 1), max(0, (s + 1) / 2 * Double(textureW) - 0.5))
        let ty = min(Double(textureH - 1), max(0, (1 - t) / 2 * Double(textureH) - 0.5))
        return Double(texture[Int(ty) * textureW + Int(tx)])
    }

    /// Smooth noise over the sphere, at a few degrees and at about one.
    private static func background(_ d: Direction) -> Double {
        let coarse = noise(d.x * 22 + 31, d.y * 22 + 57, d.z * 22 + 11)
        let fine = noise(d.x * 64 + 5, d.y * 64 + 91, d.z * 64 + 43)
        return max(0, min(255, 66 + 80 * (coarse - 0.5) + 50 * (fine - 0.5)))
    }

    private static func lattice(_ i: Int, _ j: Int, _ k: Int) -> Double {
        var h = UInt32(truncatingIfNeeded: i &* 374_761_393) ^ UInt32(truncatingIfNeeded: j &* 668_265_263) ^ UInt32(truncatingIfNeeded: k &* 1_440_662_683)
        h = (h ^ (h >> 13)) &* 1_274_126_177
        return Double(h ^ (h >> 16)) / 4_294_967_296
    }

    private static func noise(_ x: Double, _ y: Double, _ z: Double) -> Double {
        let i = Int(x.rounded(.down)), j = Int(y.rounded(.down)), k = Int(z.rounded(.down))
        func smooth(_ t: Double) -> Double { t * t * (3 - 2 * t) }
        func lerp(_ a: Double, _ b: Double, _ t: Double) -> Double { a + (b - a) * t }
        let u = smooth(x - Double(i)), v = smooth(y - Double(j)), w = smooth(z - Double(k))
        let p0 = lerp(lerp(lattice(i, j, k), lattice(i + 1, j, k), u), lerp(lattice(i, j + 1, k), lattice(i + 1, j + 1, k), u), v)
        let p1 = lerp(lerp(lattice(i, j, k + 1), lattice(i + 1, j, k + 1), u), lerp(lattice(i, j + 1, k + 1), lattice(i + 1, j + 1, k + 1), u), v)
        return lerp(p0, p1, w)
    }

    // MARK: FrameReader

    var durationUs: Int64 { timeUs(frames - 1) + 1 }

    func read(fromUs: Int64, toUs: Int64, minGapUs: Int64, _ body: (LumaFrame) throws -> Bool) throws {
        var last: Int64?
        for f in 0..<frames {
            let time = timeUs(f)
            if time < fromUs || time > toUs { continue }
            if let last = last, time - last < minGapUs { continue }
            last = time
            if try !body(LumaFrame(width: width, height: height, pixels: luma(f), timeUs: time)) { return }
        }
    }
}
