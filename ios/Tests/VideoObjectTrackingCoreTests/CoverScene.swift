import Foundation
@testable import VideoObjectTrackingCore

/// Generated frames for find-again: a textured square moving right over a textured background,
/// behind one or more striped covers the height of the frame, and a dark textured square of
/// another look standing still where it is never covered. A scripted detector names both
/// `thing` where at least half of each is in view. `CoverScene.java` is the same.
final class CoverScene: FrameReader {
    static let w = 160
    static let h = 90
    static let side = 24
    static let frameUs: Int64 = 33_333
    static let label = "thing"

    let frames: Int
    let speed: Float
    let startX: Float
    let top: Float = 12
    /// Left and right edges of each cover, pixels.
    let covers: [(Float, Float)]
    /// The second square's top-left corner, or nil for none.
    let second: (x: Float, y: Float)?
    private let background = Texture.smooth(seed: 7, CoverScene.w, CoverScene.h, cell: 5)
    private let subject = Texture.smooth(seed: 11, CoverScene.side, CoverScene.side, cell: 3)
    private let other = CoverScene.dark(CoverScene.side)
    private var cache: [LumaFrame] = []

    init(_ frames: Int, startX: Float, speed: Float, covers: [(Float, Float)], second: (x: Float, y: Float)?) {
        self.frames = frames
        self.startX = startX
        self.speed = speed
        self.covers = covers
        self.second = second
        cache = (0..<frames).map { LumaFrame(width: Self.w, height: Self.h, pixels: luma($0), timeUs: Self.timeUs($0)) }
    }

    /// One cover from 70 to 130 px, the square from 10 px at 1.5 px a frame for `frames` frames.
    static func one(_ frames: Int, withSecond: Bool) -> CoverScene {
        CoverScene(frames, startX: 10, speed: 1.5, covers: [(70, 130)], second: withSecond ? (128, 60) : nil)
    }

    private static func dark(_ side: Int) -> [Float] {
        var random = JavaRandom(3)
        return (0..<(side * side)).map { _ in Float(4 + random.nextInt(36)) }
    }

    static func timeUs(_ frame: Int) -> Int64 {
        Int64(frame) * frameUs
    }

    static func frameAt(_ timeUs: Int64) -> Int {
        Int((Double(timeUs) / Double(frameUs)).rounded())
    }

    /// The square's left edge on `frame`: it stops at the right edge.
    func left(_ frame: Int) -> Float {
        min(startX + speed * Float(frame), Float(Self.w - Self.side - 1))
    }

    /// The square's true box, fractions of the frame.
    func box(_ frame: Int) -> [Float] {
        [left(frame) / Float(Self.w), top / Float(Self.h), Float(Self.side) / Float(Self.w), Float(Self.side) / Float(Self.h)]
    }

    /// How much of the square's width no cover hides, 0 to 1.
    func visible(_ frame: Int) -> Float {
        let l = left(frame)
        let r = l + Float(Self.side)
        let hidden = covers.reduce(Float(0)) { $0 + max(0, min(r, $1.1) - max(l, $1.0)) }
        return 1 - hidden / Float(Self.side)
    }

    private func covered(_ x: Int) -> Bool {
        covers.contains { Float(x) >= $0.0 && Float(x) < $0.1 }
    }

    private func luma(_ frame: Int) -> [UInt8] {
        var out = [UInt8](repeating: 0, count: Self.w * Self.h)
        let left = left(frame)
        let side = Float(Self.side)
        for y in 0..<Self.h {
            for x in 0..<Self.w {
                let fx = Float(x), fy = Float(y)
                let value: Float
                if covered(x) {
                    value = ((x + y) / 4) % 2 == 0 ? 150 : 110
                } else if fx >= left && fx <= left + side - 1 && fy >= top && fy <= top + side - 1 {
                    value = Texture.sample(subject, Self.side, Self.side, fx - left, fy - top)
                } else if let second = second, fx >= second.x && fx < second.x + side && fy >= second.y && fy < second.y + side {
                    value = other[Int(fy - second.y) * Self.side + Int(fx - second.x)]
                } else {
                    value = background[y * Self.w + x]
                }
                out[y * Self.w + x] = UInt8(value.rounded())
            }
        }
        return out
    }

    /// What the scripted detector finds on `frame`: the square at least half in view, and the second square.
    func detections(_ frame: Int, _ label: String?) -> [Detection] {
        var found: [Detection] = []
        if let label = label, label != Self.label { return found }
        if visible(frame) >= 0.5 {
            let b = box(frame)
            found.append(Detection(label: Self.label, confidence: 0.9, x: b[0], y: b[1], width: b[2], height: b[3]))
        }
        if let second = second {
            found.append(Detection(label: Self.label, confidence: 0.8, x: second.x / Float(Self.w), y: second.y / Float(Self.h),
                                   width: Float(Self.side) / Float(Self.w), height: Float(Self.side) / Float(Self.h)))
        }
        return found
    }

    /// The first frame at or after `from` where the square is entirely hidden, or -1.
    func firstHidden(_ from: Int) -> Int {
        (from..<frames).first { visible($0) <= 0 } ?? -1
    }

    /// The first frame after `from` where the square is entirely in view again, or -1.
    func firstBack(_ from: Int) -> Int {
        (from..<frames).first { visible($0) >= 1 } ?? -1
    }

    var durationUs: Int64 { Self.timeUs(frames - 1) + 1 }
    var width: Int { Self.w }
    var height: Int { Self.h }

    func read(fromUs: Int64, toUs: Int64, minGapUs: Int64, _ body: (LumaFrame) throws -> Bool) throws {
        var last: Int64?
        for frame in cache {
            if frame.timeUs < fromUs { continue }
            if frame.timeUs > toUs { return }
            if let last = last, frame.timeUs - last < minGapUs { continue }
            last = frame.timeUs
            if try !body(frame) { return }
        }
    }
}
