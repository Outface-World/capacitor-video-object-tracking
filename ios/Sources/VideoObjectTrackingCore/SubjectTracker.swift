import Foundation

/// What a track follows, normalised to the frame as shown, from the top left.
public enum TrackSubject: Equatable {
    case box(x: Float, y: Float, width: Float, height: Float)
    /// One to three points, `[x0, y0, …]`.
    case points([Float])
}

/// Follows a boxed subject, or up to three points, from frame to frame in one direction.
/// `TrackRun` runs one forwards and one backwards from the start frame.
///
/// A point follows the picture under it: a 15 px patch (at the 360 px tracking size) tracked by
/// `FlowPyramid`, then tracked back again. It is lost, for good, the first frame the round trip
/// misses by more than `pointFbMax` or the patch no longer looks like the one it came from
/// (`pointNccMin`), or it leaves the frame. A box is followed by `SubjectBox`. The same checks
/// and thresholds as `SubjectTracker.java` on Android.
final class SubjectTracker {
    static let pointRadius = 7
    static let pointMinEigen: Float = 6
    static let pointFbMax: Float = 1.0
    static let pointNccMin: Float = 0.75
    static let boxMinEigen: Float = 6
    /// Grid points that must have texture on the start frame.
    static let boxMinPoints = 10
    /// Smallest box side worth following, pixels at the tracking size.
    static let boxMinSide: Float = 6

    /// What on the start frame has nothing to follow.
    enum Nothing: Equatable {
        case box
        case point(Int)
    }

    let isBox: Bool
    private var current: FlowPyramid
    /// Point centres, pixels: `[x0, y0, …]`. Unused for a box.
    private var position: [Float]
    private var alive: [Bool]
    /// Each point's patch correlation with the frame before, at its last step; 1 on the start frame.
    private var score: [Float]
    /// The box's follower; nil for points.
    private let box: SubjectBox?

    /// A tracker on the start frame `seed` for `subject`.
    init(_ seed: FlowPyramid, _ subject: TrackSubject) {
        current = seed
        let w = Float(seed.width), h = Float(seed.height)
        // Pixel centres sit half a pixel in from the edges normalised coordinates count from.
        switch subject {
        case let .box(x, y, width, height):
            isBox = true
            position = []
            alive = [true]
            box = SubjectBox(cx: x * w - 0.5 + width * w / 2, cy: y * h - 0.5 + height * h / 2, w: width * w, h: height * h)
        case let .points(points):
            isBox = false
            position = points.enumerated().map { $0.offset % 2 == 0 ? $0.element * w - 0.5 : $0.element * h - 0.5 }
            alive = Array(repeating: true, count: points.count / 2)
            box = nil
        }
        score = Array(repeating: 1, count: alive.count)
    }

    var count: Int { alive.count }

    var anyAlive: Bool { alive.contains(true) }

    func isAlive(_ i: Int) -> Bool { alive[i] }

    /// Whether there is anything to follow on the start frame: nil if there is, else what has nothing.
    func nothingToFollow() -> Nothing? {
        if let box = box {
            if box.w < Self.boxMinSide || box.h < Self.boxMinSide { return .box }
            let g = SubjectBox.grid
            var textured = 0
            for gy in 0..<g {
                for gx in 0..<g {
                    let x = box.cx - box.w / 2 + (Float(gx) + 0.5) * box.w / Float(g)
                    let y = box.cy - box.h / 2 + (Float(gy) + 0.5) * box.h / Float(g)
                    if current.minEigen(x, y, radius: SubjectBox.radius) >= Self.boxMinEigen { textured += 1 }
                }
            }
            return textured >= Self.boxMinPoints ? nil : .box
        }
        for i in alive.indices
        where current.minEigen(position[2 * i], position[2 * i + 1], radius: Self.pointRadius) < Self.pointMinEigen {
            return .point(i)
        }
        return nil
    }

    /// Where the subject is on the frame it is on, normalised to the frame as shown, from the top
    /// left: `[x, y, width, height]` for a box, `[x0, y0, …]` for points.
    var values: [Float] {
        let w = Float(current.width), h = Float(current.height)
        if let box = box {
            return [(box.cx - box.w / 2 + 0.5) / w, (box.cy - box.h / 2 + 0.5) / h, box.w / w, box.h / h]
        }
        return position.enumerated().map { ($0.element + 0.5) / ($0.offset % 2 == 0 ? w : h) }
    }

    var tracked: [Bool] { alive }

    /// The tracker's score for the frame it is on, 0–1: the box's median patch correlation with
    /// the frame before, or the lowest correlation among the points still followed. 1 on the start frame.
    var confidence: Float {
        var lowest: Float = 1
        if let box = box {
            lowest = box.score
        } else {
            for i in alive.indices where alive[i] { lowest = min(lowest, score[i]) }
        }
        return max(0, min(1, lowest))
    }

    /// For a box: whether it was found to be mostly background and follows its subject alone.
    var followsSubject: Bool { box?.followsSubject ?? false }

    /// Move on to `next`. Returns whether anything is still followed.
    func step(_ next: FlowPyramid) -> Bool {
        if let box = box {
            if alive[0] && !box.step(current, next) { alive[0] = false }
        } else {
            stepPoints(next)
        }
        current = next
        return anyAlive
    }

    private func stepPoints(_ next: FlowPyramid) {
        let there = next.track(from: current, points: position, radius: Self.pointRadius)
        let back = current.track(from: next, points: there.points, radius: Self.pointRadius)
        for i in alive.indices where alive[i] {
            let fb = hypotf(back.points[2 * i] - position[2 * i], back.points[2 * i + 1] - position[2 * i + 1])
            let ncc: Float = there.found[i] && back.found[i] && fb <= Self.pointFbMax
                ? FlowPyramid.ncc(current, position[2 * i], position[2 * i + 1],
                                  next, there.points[2 * i], there.points[2 * i + 1], radius: Self.pointRadius)
                : -1
            if ncc >= Self.pointNccMin {
                score[i] = ncc
                position[2 * i] = there.points[2 * i]
                position[2 * i + 1] = there.points[2 * i + 1]
            } else {
                alive[i] = false
            }
        }
    }
}
