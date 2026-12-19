import Foundation

/// One frame's brightness as shown (rotation applied), row-major, one byte a pixel. A track that
/// finds its subject again also gets the frame's colour, turned the same way: blue and red difference
/// planes of half the width and height, rounded up.
public struct LumaFrame {
    public let width: Int
    public let height: Int
    public let pixels: [UInt8]
    /// Presentation time, microseconds.
    public let timeUs: Int64
    /// Nil for brightness alone.
    public let cb: [UInt8]?
    public let cr: [UInt8]?
    /// How the planes become RGB; nil for brightness alone.
    let matrix: Letterbox.Matrix?

    public init(width: Int, height: Int, pixels: [UInt8], timeUs: Int64) {
        self.init(width: width, height: height, pixels: pixels, timeUs: timeUs, cb: nil, cr: nil, matrix: nil)
    }

    init(width: Int, height: Int, pixels: [UInt8], timeUs: Int64, cb: [UInt8]?, cr: [UInt8]?, matrix: Letterbox.Matrix?) {
        precondition(pixels.count == width * height, "size")
        precondition(cb == nil || (cr?.count == cb?.count && cb?.count == Self.chromaWidth(width) * Self.chromaHeight(height)),
                     "chroma size")
        self.width = width
        self.height = height
        self.pixels = pixels
        self.timeUs = timeUs
        self.cb = cb
        self.cr = cr
        self.matrix = matrix
    }

    static func chromaWidth(_ width: Int) -> Int { (width + 1) / 2 }

    static func chromaHeight(_ height: Int) -> Int { (height + 1) / 2 }

    /// Bytes held: what a backwards piece counts against its memory.
    var bytes: Int { pixels.count + 2 * (cb?.count ?? 0) }
}

/// Pyramidal Lucas–Kanade optical flow over a frame's brightness: the same levels, iterations and
/// thresholds as `OpticalFlow.java` on Android.
struct FlowPyramid {
    static let levels = 3
    static let maxIterations = 20
    static let epsilon: Float = 0.03

    private(set) var widths: [Int] = []
    private(set) var heights: [Int] = []
    private(set) var images: [[Float]] = []

    var width: Int { widths[0] }
    var height: Int { heights[0] }

    init(_ frame: LumaFrame) {
        widths.append(frame.width)
        heights.append(frame.height)
        images.append(frame.pixels.map { Float($0) })
        for level in 1..<Self.levels {
            let pw = widths[level - 1], ph = heights[level - 1]
            let nw = max(1, pw / 2), nh = max(1, ph / 2)
            var next = [Float](repeating: 0, count: nw * nh)
            images[level - 1].withUnsafeBufferPointer { prev in
                for y in 0..<nh {
                    let y0 = min(2 * y, ph - 1), y1 = min(2 * y + 1, ph - 1)
                    for x in 0..<nw {
                        let x0 = min(2 * x, pw - 1), x1 = min(2 * x + 1, pw - 1)
                        next[y * nw + x] = 0.25 * (prev[y0 * pw + x0] + prev[y0 * pw + x1] + prev[y1 * pw + x0] + prev[y1 * pw + x1])
                    }
                }
            }
            widths.append(nw)
            heights.append(nh)
            images.append(next)
        }
    }

    /// Bilinear sample, clamped at the edges.
    @inline(__always)
    static func sample(_ img: UnsafeBufferPointer<Float>, _ w: Int, _ h: Int, _ xIn: Float, _ yIn: Float) -> Float {
        let x = min(max(xIn, 0), Float(w - 1))
        let y = min(max(yIn, 0), Float(h - 1))
        let x0 = Int(x), y0 = Int(y)
        let x1 = min(x0 + 1, w - 1), y1 = min(y0 + 1, h - 1)
        let fx = x - Float(x0), fy = y - Float(y0)
        let a = img[y0 * w + x0], b = img[y0 * w + x1], c = img[y1 * w + x0], d = img[y1 * w + x1]
        return (a + (b - a) * fx) * (1 - fy) + (c + (d - c) * fx) * fy
    }

    /// The smaller eigenvalue of the patch's gradient matrix, per pixel: how much there is to lock on to.
    func minEigen(_ x: Float, _ y: Float, radius: Int) -> Float {
        let w = width, h = height
        return images[0].withUnsafeBufferPointer { img -> Float in
            var gxx = 0.0, gxy = 0.0, gyy = 0.0
            var n = 0.0
            for dy in -radius...radius {
                for dx in -radius...radius {
                    let px = x + Float(dx), py = y + Float(dy)
                    let ix = Double(0.5 * (Self.sample(img, w, h, px + 1, py) - Self.sample(img, w, h, px - 1, py)))
                    let iy = Double(0.5 * (Self.sample(img, w, h, px, py + 1) - Self.sample(img, w, h, px, py - 1)))
                    gxx += ix * ix
                    gxy += ix * iy
                    gyy += iy * iy
                    n += 1
                }
            }
            gxx /= n
            gxy /= n
            gyy /= n
            let trace = gxx + gyy
            let det = gxx * gyy - gxy * gxy
            return Float(trace / 2 - max(0, trace * trace / 4 - det).squareRoot())
        }
    }

    /// Normalised cross-correlation of the patch at `(ax, ay)` in `a` and the one at `(bx, by)` in `b`: 1 for the same picture.
    static func ncc(_ a: FlowPyramid, _ ax: Float, _ ay: Float, _ b: FlowPyramid, _ bx: Float, _ by: Float, radius: Int) -> Float {
        a.images[0].withUnsafeBufferPointer { ia in
            b.images[0].withUnsafeBufferPointer { ib in
                let side = 2 * radius + 1
                var pa = [Float](repeating: 0, count: side * side)
                var pb = [Float](repeating: 0, count: side * side)
                var k = 0
                var sumA = 0.0, sumB = 0.0
                for dy in -radius...radius {
                    for dx in -radius...radius {
                        pa[k] = sample(ia, a.width, a.height, ax + Float(dx), ay + Float(dy))
                        pb[k] = sample(ib, b.width, b.height, bx + Float(dx), by + Float(dy))
                        sumA += Double(pa[k])
                        sumB += Double(pb[k])
                        k += 1
                    }
                }
                let n = Double(side * side)
                let ma = sumA / n, mb = sumB / n
                var sab = 0.0, saa = 0.0, sbb = 0.0
                for i in 0..<(side * side) {
                    let da = Double(pa[i]) - ma, db = Double(pb[i]) - mb
                    sab += da * db
                    saa += da * da
                    sbb += db * db
                }
                if saa < 1e-6 || sbb < 1e-6 { return 0 }
                return Float(sab / (saa * sbb).squareRoot())
            }
        }
    }

    /// Where each point of `from` (`[x0, y0, …]`) is in this frame, and whether it was found.
    func track(from: FlowPyramid, points: [Float], radius: Int) -> (points: [Float], found: [Bool]) {
        let count = points.count / 2
        var out = [Float](repeating: 0, count: points.count)
        var found = [Bool](repeating: false, count: count)
        var patch = FlowPatch(radius: radius)
        for i in 0..<count {
            let px = points[2 * i], py = points[2 * i + 1]
            let moved = move(from: from, px, py, patch: &patch)
            let qx = px + (moved?.0 ?? 0), qy = py + (moved?.1 ?? 0)
            found[i] = moved != nil && qx >= 0 && qy >= 0 && qx <= Float(width - 1) && qy <= Float(height - 1)
                && !qx.isNaN && !qy.isNaN
            out[2 * i] = qx
            out[2 * i + 1] = qy
        }
        return (out, found)
    }

    /// How far the patch at `(px, py)` of `from` moved into this frame, coarsest level first; nil if it can't be followed.
    private func move(from: FlowPyramid, _ px: Float, _ py: Float, patch: inout FlowPatch) -> (Float, Float)? {
        var guessX: Float = 0, guessY: Float = 0
        for level in stride(from: Self.levels - 1, through: 0, by: -1) {
            let scale = 1 / Float(1 << level)
            let w = from.widths[level], h = from.heights[level]
            let lx = px * scale, ly = py * scale
            let det = from.images[level].withUnsafeBufferPointer { patch.take($0, w, h, lx, ly) }
            if det < 1e-3 * Double(patch.count) {
                // Nothing to lock on to at this level; finer levels may still have it.
                if level == 0 { return nil }
                guessX *= 2
                guessY *= 2
                continue
            }
            let step = images[level].withUnsafeBufferPointer {
                patch.solve($0, w, h, lx + guessX, ly + guessY, det: det)
            }
            guard let (vx, vy) = step else { return nil }
            if level > 0 {
                guessX = 2 * (guessX + vx)
                guessY = 2 * (guessY + vy)
            } else {
                guessX += vx
                guessY += vy
            }
        }
        return (guessX, guessY)
    }
}

/// One patch's brightness and gradients, and the Lucas–Kanade iteration that finds it in another frame.
private struct FlowPatch {
    let radius: Int
    let count: Int
    private var values: [Float]
    private var gx: [Float]
    private var gy: [Float]
    private var gxx = 0.0
    private var gxy = 0.0
    private var gyy = 0.0

    init(radius: Int) {
        self.radius = radius
        let side = 2 * radius + 1
        count = side * side
        values = [Float](repeating: 0, count: count)
        gx = [Float](repeating: 0, count: count)
        gy = [Float](repeating: 0, count: count)
    }

    /// Take the patch round `(lx, ly)` of `img`. Returns the determinant of its gradient matrix.
    mutating func take(_ img: UnsafeBufferPointer<Float>, _ w: Int, _ h: Int, _ lx: Float, _ ly: Float) -> Double {
        gxx = 0
        gxy = 0
        gyy = 0
        var k = 0
        for dy in -radius...radius {
            for dx in -radius...radius {
                let sx = lx + Float(dx), sy = ly + Float(dy)
                values[k] = FlowPyramid.sample(img, w, h, sx, sy)
                let ix = 0.5 * (FlowPyramid.sample(img, w, h, sx + 1, sy) - FlowPyramid.sample(img, w, h, sx - 1, sy))
                let iy = 0.5 * (FlowPyramid.sample(img, w, h, sx, sy + 1) - FlowPyramid.sample(img, w, h, sx, sy - 1))
                gx[k] = ix
                gy[k] = iy
                gxx += Double(ix * ix)
                gxy += Double(ix * iy)
                gyy += Double(iy * iy)
                k += 1
            }
        }
        return gxx * gyy - gxy * gxy
    }

    /// Where the patch taken sits in `img`, starting from `(startX, startY)`: the move from there, or nil if it leaves the frame.
    func solve(_ img: UnsafeBufferPointer<Float>, _ w: Int, _ h: Int, _ startX: Float, _ startY: Float, det: Double) -> (Float, Float)? {
        var vx: Float = 0, vy: Float = 0
        for _ in 0..<FlowPyramid.maxIterations {
            let cx = startX + vx, cy = startY + vy
            if cx < 0 || cy < 0 || cx > Float(w - 1) || cy > Float(h - 1) { return nil }
            var bx = 0.0, by = 0.0
            var k = 0
            for dy in -radius...radius {
                for dx in -radius...radius {
                    let diff = values[k] - FlowPyramid.sample(img, w, h, cx + Float(dx), cy + Float(dy))
                    bx += Double(diff * gx[k])
                    by += Double(diff * gy[k])
                    k += 1
                }
            }
            let stepX = Float((gyy * bx - gxy * by) / det)
            let stepY = Float((gxx * by - gxy * bx) / det)
            vx += stepX
            vy += stepY
            if stepX * stepX + stepY * stepY < FlowPyramid.epsilon * FlowPyramid.epsilon { break }
        }
        return (vx, vy)
    }
}
