import Foundation
@testable import VideoObjectTrackingCore

/// `java.util.Random`'s generator, so the scenes here are the ones the Android tests draw.
struct JavaRandom {
    private var seed: UInt64
    private static let mask: UInt64 = (1 << 48) - 1

    init(_ seed: Int64) {
        self.seed = (UInt64(bitPattern: seed) ^ 0x5DEECE66D) & Self.mask
    }

    private mutating func next(_ bits: UInt64) -> Int32 {
        seed = (seed &* 0x5DEECE66D &+ 0xB) & Self.mask
        return Int32(truncatingIfNeeded: seed >> (48 - bits))
    }

    mutating func nextInt(_ bound: Int32) -> Int32 {
        var bits = next(31)
        let m = bound - 1
        if bound & m == 0 { return Int32((Int64(bound) * Int64(bits)) >> 31) }
        var value = bits % bound
        while bits &- value &+ m < 0 {
            bits = next(31)
            value = bits % bound
        }
        return value
    }
}

enum Texture {
    /// Bilinear sample, clamped at the edges.
    static func sample(_ img: [Float], _ w: Int, _ h: Int, _ xIn: Float, _ yIn: Float) -> Float {
        img.withUnsafeBufferPointer { FlowPyramid.sample($0, w, h, xIn, yIn) }
    }

    /// A smooth random texture: a coarse grid of brightnesses, interpolated.
    static func smooth(seed: Int64, _ w: Int, _ h: Int, cell: Int) -> [Float] {
        var random = JavaRandom(seed)
        let cols = w / cell + 2, rows = h / cell + 2
        let grid = (0..<(cols * rows)).map { _ in Float(30 + random.nextInt(196)) }
        var out = [Float](repeating: 0, count: w * h)
        grid.withUnsafeBufferPointer { grid in
            for y in 0..<h {
                for x in 0..<w {
                    out[y * w + x] = FlowPyramid.sample(grid, cols, rows, Float(x) / Float(cell), Float(y) / Float(cell))
                }
            }
        }
        return out
    }
}

/// Smooth texture sliding right, 160 × 90 at 30 frames a second unless told otherwise; frames
/// before `lostBefore` and from `lostFrom` on are another picture. Keeps what was read, to check
/// how much a track reads.
final class Clip: FrameReader {
    static let w = 160
    static let h = 90
    static let frameUs: Int64 = 33_333
    private static let wide = w + 200

    var frames: [LumaFrame] = []
    private(set) var reads = 0
    /// The time of every frame handed over, in order.
    private(set) var handed: [Int64] = []
    /// Per read: from, to and how many frames it handed over.
    private(set) var calls: [(from: Int64, to: Int64, count: Int)] = []
    /// Called before each frame is handed over.
    var beforeFrame: (() -> Void)?

    static func texture(_ seed: Int64) -> [Float] {
        Texture.smooth(seed: seed, wide, h, cell: 5)
    }

    /// `speed`: pixels a frame; slower for long clips, so the texture lasts.
    init(_ count: Int, lostBefore: Int = -1, lostFrom: Int = Int.max, frameUs: Int64 = Clip.frameUs, speed: Float = 1.5) {
        let a = Self.texture(1), b = Self.texture(2)
        for f in 0..<count {
            let lost = f < lostBefore || f >= lostFrom
            let src = lost ? b : a
            let dx = lost ? 0 : speed * Float(f)
            var data = [UInt8](repeating: 0, count: Self.w * Self.h)
            src.withUnsafeBufferPointer { src in
                for y in 0..<Self.h {
                    for x in 0..<Self.w {
                        data[y * Self.w + x] = UInt8(FlowPyramid.sample(src, Self.wide, Self.h, Float(x) - dx + 100, Float(y)).rounded())
                    }
                }
            }
            frames.append(LumaFrame(width: Self.w, height: Self.h, pixels: data, timeUs: Int64(f) * frameUs))
        }
    }

    /// Rewrite every frame from `from` on: `change` is handed the pixels.
    func repaint(from: Int = 0, _ change: (inout [UInt8]) -> Void) {
        for f in from..<frames.count {
            var pixels = frames[f].pixels
            change(&pixels)
            frames[f] = LumaFrame(width: Self.w, height: Self.h, pixels: pixels, timeUs: frames[f].timeUs)
        }
    }

    /// The most frames one read ending before `us` handed over: what a piece held.
    func mostBefore(_ us: Int64) -> Int {
        calls.filter { $0.to < us }.map(\.count).max() ?? 0
    }

    var durationUs: Int64 { frames.last.map { $0.timeUs + 1 } ?? 0 }
    var width: Int { Self.w }
    var height: Int { Self.h }

    func read(fromUs: Int64, toUs: Int64, minGapUs: Int64, _ body: (LumaFrame) throws -> Bool) throws {
        reads += 1
        calls.append((fromUs, toUs, 0))
        let call = calls.count - 1
        var last: Int64?
        for frame in frames {
            if frame.timeUs < fromUs { continue }
            if frame.timeUs > toUs { return }
            if let last = last, frame.timeUs - last < minGapUs { continue }
            last = frame.timeUs
            beforeFrame?()
            handed.append(frame.timeUs)
            calls[call].count += 1
            if try !body(frame) { return }
        }
    }

    /// Normalised x of a pixel column.
    static func nx(_ px: Float) -> Float {
        (px + 0.5) / Float(w)
    }
}

/// The generated test scene: a textured square moving at known positions over a textured
/// background that moves another way. The same scene as `KnownMotion.java` draws for Android.
struct KnownMotion {
    /// The scene as displayed, pixels.
    let width: Int
    let height: Int
    /// The square's side, pixels.
    let side: Int
    let frames: Int
    let fps: Double

    private let background: [Float]
    private let backgroundWidth: Int
    private let backgroundHeight: Int
    private let subject: [Float]
    /// Pixels a frame.
    private let backgroundDx: Float
    private let backgroundDy: Float
    private let startX: Float
    private let startY: Float
    private let subjectDx: Float
    private let subjectDy: Float

    /// A `width × height` scene of `frames` frames, the square crossing most of it.
    init(_ width: Int, _ height: Int, frames: Int, fps: Double) {
        self.width = width
        self.height = height
        self.frames = frames
        self.fps = fps
        let shortSide = min(width, height)
        side = max(16, shortSide / 4)
        // The background drifts a quarter of the short side over the clip, down and to the left.
        backgroundDx = -0.25 * Float(shortSide) / Float(frames)
        backgroundDy = 0.1 * Float(shortSide) / Float(frames)
        let margin = Int((0.25 * Float(shortSide)).rounded(.up)) + 2
        backgroundWidth = width + 2 * margin
        backgroundHeight = height + 2 * margin
        background = Texture.smooth(seed: 7, backgroundWidth, backgroundHeight, cell: max(4, shortSide / 30))
        subject = Texture.smooth(seed: 11, side, side, cell: max(3, shortSide / 45))
        // The square goes from the left third to the right third, and a little down.
        startX = 0.2 * Float(width)
        startY = 0.35 * Float(height)
        subjectDx = 0.6 * Float(width) / Float(frames) - Float(side) / Float(frames)
        subjectDy = 0.2 * Float(height) / Float(frames)
    }

    private static func bilinear(_ img: UnsafeBufferPointer<Float>, _ w: Int, _ h: Int, _ xIn: Float, _ yIn: Float) -> Float {
        let x = max(0, min(Float(w) - 1.001, xIn))
        let y = max(0, min(Float(h) - 1.001, yIn))
        let x0 = Int(x), y0 = Int(y)
        let fx = x - Float(x0), fy = y - Float(y0)
        let top = img[y0 * w + x0] * (1 - fx) + img[y0 * w + x0 + 1] * fx
        let bottom = img[(y0 + 1) * w + x0] * (1 - fx) + img[(y0 + 1) * w + x0 + 1] * fx
        return top * (1 - fy) + bottom * fy
    }

    /// The square's left edge on `frame`, pixels.
    func left(_ frame: Int) -> Float { startX + subjectDx * Float(frame) }

    func top(_ frame: Int) -> Float { startY + subjectDy * Float(frame) }

    /// The square's centre on `frame`, as a fraction of the frame's width.
    func centreX(_ frame: Int) -> Double { (Double(left(frame)) + Double(side) / 2) / Double(width) }

    func centreY(_ frame: Int) -> Double { (Double(top(frame)) + Double(side) / 2) / Double(height) }

    /// The frame nearest `timeUs`.
    func frame(at timeUs: Int64) -> Int {
        Int(max(0, min(Double(frames - 1), (Double(timeUs) * fps / 1e6).rounded())))
    }

    func timeUs(_ frame: Int) -> Int64 { Int64((Double(frame) * 1e6 / fps).rounded()) }

    /// The brightness of `frame` as displayed, row-major, one byte a pixel.
    func luma(_ frame: Int) -> [UInt8] {
        var out = [UInt8](repeating: 0, count: width * height)
        let margin = (backgroundWidth - width) / 2
        let bx = Float(margin) - backgroundDx * Float(frame)
        let by = Float(margin) - backgroundDy * Float(frame)
        let left = left(frame), top = top(frame)
        background.withUnsafeBufferPointer { background in
            subject.withUnsafeBufferPointer { subject in
                for y in 0..<height {
                    for x in 0..<width {
                        let sx = Float(x) - left, sy = Float(y) - top
                        let value: Float
                        if sx >= 0 && sy >= 0 && sx <= Float(side - 1) && sy <= Float(side - 1) {
                            value = Self.bilinear(subject, side, side, sx, sy)
                        } else {
                            value = Self.bilinear(background, backgroundWidth, backgroundHeight, Float(x) + bx, Float(y) + by)
                        }
                        out[y * width + x] = UInt8(value.rounded())
                    }
                }
            }
        }
        return out
    }
}

/// A scene's frames as a decoder would hand them over.
final class SceneFrames: FrameReader {
    let scene: KnownMotion

    init(_ scene: KnownMotion) {
        self.scene = scene
    }

    var durationUs: Int64 { scene.timeUs(scene.frames - 1) + 1 }
    var width: Int { scene.width }
    var height: Int { scene.height }

    func read(fromUs: Int64, toUs: Int64, minGapUs: Int64, _ body: (LumaFrame) throws -> Bool) throws {
        var last: Int64?
        for f in 0..<scene.frames {
            let time = scene.timeUs(f)
            if time < fromUs { continue }
            if time > toUs { return }
            if let last = last, time - last < minGapUs { continue }
            last = time
            if try !body(LumaFrame(width: scene.width, height: scene.height, pixels: scene.luma(f), timeUs: time)) { return }
        }
    }
}
