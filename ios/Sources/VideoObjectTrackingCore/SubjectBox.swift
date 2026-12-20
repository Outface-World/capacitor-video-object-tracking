import Foundation

/// Follows a box drawn loosely round a subject from frame to frame, with the same steps and
/// thresholds as `SubjectBox.java` on Android. `docs/how-it-works.md` → "A box" says how.
final class SubjectBox {
    static let grid = 10
    static let radius = 5
    static let nccRadius = 4
    /// Grid points that must come back each frame.
    static let minPoints = 10
    /// The box is lost when its points' median round trip misses by more than this, pixels.
    static let fbMax: Float = 4
    /// The box is lost when its points' median correlation is under this.
    static let nccMin: Float = 0.3
    static let dropFb: Float = 1.5
    static let dropNcc: Float = 0.5
    static let refill: Float = 0.6
    static let ringGrid = 8
    static let ringMinPoints = 8
    static let moving: Float = 0.3
    static let memory: Float = 0.85
    static let subjectMinPoints = 4
    static let subjectMinShare: Float = 0.1
    static let middleSigma: Float = 0.3
    static let decideSteps = 5
    /// Frames from the start (about 1 s) in which that is settled: if too little moved otherwise by then, the box is its subject.
    static let decideWithin = 30

    /// Its size as drawn.
    private let drawnW: Float
    private let drawnH: Float
    /// Its size along the view's sides: the box round the drawn box turned by `turn`'s angle.
    private(set) var w: Float
    private(set) var h: Float
    private(set) var cx: Float
    private(set) var cy: Float
    /// The grid points' median correlation with the frame before, at the last step; 1 before any.
    private(set) var score: Float = 1
    private let n = SubjectBox.grid * SubjectBox.grid
    private var place: [Float]
    private var on: [Bool]
    private var say: [Float]
    /// A place's running measure of how far its point moves otherwise than the background.
    private var movingOff: [Float]
    private var frames = 0
    /// Set for a box drawn round its subject with background in its corners (a 360° view's box): it follows the subject once one moves.
    private let aroundSubject: Bool
    private(set) var settled = false
    private var mostlyBackground = false
    private var evidence = 0
    private var offBackground: Float = 0
    private var offSubject: Float = 0

    var followsSubject: Bool { settled && mostlyBackground }

    /// A box from its centre and size, pixels at the tracking size.
    init(cx: Float, cy: Float, w: Float, h: Float, aroundSubject: Bool = false) {
        self.aroundSubject = aroundSubject
        self.cx = cx
        self.cy = cy
        drawnW = w
        drawnH = h
        self.w = w
        self.h = h
        place = Array(repeating: 0, count: 2 * n)
        on = Array(repeating: false, count: n)
        say = Array(repeating: 0, count: n)
        movingOff = Array(repeating: 0, count: n)
        for i in 0..<n { placePoint(i) }
    }

    /// Its centre and its points carried into another view; its size and what it has learnt stay.
    func move(_ map: ([Float]) -> [Float]) {
        let centre = map([cx, cy])
        cx = centre[0]
        cy = centre[1]
        place = map(place)
    }

    /// Its subject seen turned by `roll` radians from the way it was drawn: its size becomes the box
    /// round the drawn box turned so, always worked from the drawn size, so it never grows by steps.
    func turn(_ roll: Double) {
        let cos = abs(Foundation.cos(roll)), sin = abs(Foundation.sin(roll))
        w = Float(Double(drawnW) * cos + Double(drawnH) * sin)
        h = Float(Double(drawnW) * sin + Double(drawnH) * cos)
    }

    private func placePoint(_ i: Int) {
        let g = Self.grid
        let x = cx - w / 2 + (Float(i % g) + 0.5) * w / Float(g)
        let y = cy - h / 2 + (Float(i / g) + 0.5) * h / Float(g)
        place[2 * i] = x
        place[2 * i + 1] = y
        let u = (x - cx) / (w / 2), v = (y - cy) / (h / 2)
        say[i] = Float(exp(Double(-(u * u + v * v) / (2 * Self.middleSigma * Self.middleSigma))))
        // A point placed again keeps the running measure of its place in the box, which moves with the subject.
        on[i] = true
    }

    private func cover(_ x: Float, _ y: Float) -> Float {
        let u = (x - cx) / (w / 2), v = (y - cy) / (h / 2)
        return max(0, 1 - u * u - v * v)
    }

    private static func distance(_ x: Float, _ y: Float) -> Float {
        Float(hypot(Double(x), Double(y)))
    }

    /// One step's grid points: where each went and whether it is kept.
    private struct Moves {
        let index: [Int]
        let from: [Float]
        let to: [Float]
        var kept: [Bool]
        var alive = 0
    }

    /// Move on from `current` to `next`. Returns false once the box is lost.
    func step(_ current: FlowPyramid, _ next: FlowPyramid) -> Bool {
        guard let moves = follow(current, next) else { return false }
        frames += 1

        var dx: [Float] = []
        var dy: [Float] = []
        for k in moves.kept.indices where moves.kept[k] {
            dx.append(moves.to[2 * k] - moves.from[2 * k])
            dy.append(moves.to[2 * k + 1] - moves.from[2 * k + 1])
        }
        var shift = (Self.median(dx), Self.median(dy))
        if !settled || mostlyBackground, let background = background(current, next) {
            shift = subjectShift(moves, plain: shift, background: background)
        }
        if !settled && frames >= Self.decideWithin {
            // Out of time: with too little moving otherwise so far, the box is its subject.
            settled = true
            mostlyBackground = evidence > 0 && (aroundSubject || offBackground < offSubject)
        }

        let nx = cx + shift.0, ny = cy + shift.1
        if nx < 0 || ny < 0 || nx > Float(next.width - 1) || ny > Float(next.height - 1) { return false }
        cx = nx
        cy = ny
        for k in moves.index.indices {
            let i = moves.index[k]
            if moves.kept[k] {
                place[2 * i] = moves.to[2 * k]
                place[2 * i + 1] = moves.to[2 * k + 1]
            } else {
                on[i] = false
            }
        }
        if Float(moves.alive) < Self.refill * Float(n) {
            for i in 0..<n where !on[i] { placePoint(i) }
        }
        return true
    }

    /// Follow the grid's points into `next` and back. Nil when too few come back or they disagree too much: the box is lost.
    private func follow(_ current: FlowPyramid, _ next: FlowPyramid) -> Moves? {
        let index = (0..<n).filter { on[$0] }
        let m = index.count
        var from = [Float](repeating: 0, count: 2 * m)
        for k in 0..<m {
            from[2 * k] = place[2 * index[k]]
            from[2 * k + 1] = place[2 * index[k] + 1]
        }
        let there = next.track(from: current, points: from, radius: Self.radius)
        let back = current.track(from: next, points: there.points, radius: Self.radius)

        var moves = Moves(index: index, from: from, to: there.points, kept: [Bool](repeating: false, count: m))
        var fb: [Float] = []
        var ncc: [Float] = []
        for k in 0..<m where there.found[k] && back.found[k] {
            let f = Self.distance(back.points[2 * k] - from[2 * k], back.points[2 * k + 1] - from[2 * k + 1])
            let c = FlowPyramid.ncc(current, from[2 * k], from[2 * k + 1],
                                    next, there.points[2 * k], there.points[2 * k + 1], radius: Self.nccRadius)
            fb.append(f)
            ncc.append(c)
            moves.kept[k] = f <= Self.dropFb && c >= Self.dropNcc
        }
        if fb.count < Self.minPoints || Self.median(fb) > Self.fbMax || Self.median(ncc) < Self.nccMin {
            return nil
        }
        moves.alive = moves.kept.filter { $0 }.count
        if moves.alive < 4 { return nil }
        score = Self.median(ncc)
        return moves
    }

    /// The subject's move: that of what has lately moved otherwise than the background. `plain` (the
    /// median move of every kept point) when too little has, or the box is not mostly background.
    private func subjectShift(_ moves: Moves, plain: (Float, Float), background: (Float, Float)) -> (Float, Float) {
        var sx: [Float] = []
        var sy: [Float] = []
        var sw: [Float] = []
        var subjectCover: Float = 0
        var allCover: Float = 0
        for k in moves.kept.indices where moves.kept[k] {
            let i = moves.index[k]
            let mx = moves.to[2 * k] - moves.from[2 * k]
            let my = moves.to[2 * k + 1] - moves.from[2 * k + 1]
            movingOff[i] = Self.memory * movingOff[i]
                + (1 - Self.memory) * Self.distance(mx - background.0, my - background.1)
            let c = cover(moves.from[2 * k], moves.from[2 * k + 1])
            allCover += c
            if movingOff[i] <= Self.moving { continue }
            subjectCover += c
            sx.append(mx)
            sy.append(my)
            sw.append(say[i])
        }
        guard sx.count >= Self.subjectMinPoints && subjectCover >= Self.subjectMinShare * allCover else { return plain }
        let subject = (Self.weightedMedian(sx, sw), Self.weightedMedian(sy, sw))
        if !settled {
            offBackground += Self.distance(plain.0 - background.0, plain.1 - background.1)
            offSubject += Self.distance(plain.0 - subject.0, plain.1 - subject.1)
            mostlyBackground = aroundSubject || offBackground < offSubject
            evidence += 1
            if evidence >= Self.decideSteps { settled = true }
        }
        return mostlyBackground ? subject : plain
    }

    /// How the ring round the box moved into `next`, or nil if too little of it could be followed.
    private func background(_ current: FlowPyramid, _ next: FlowPyramid) -> (Float, Float)? {
        let g = Self.ringGrid
        var ring: [Float] = []
        for gy in 0..<g {
            for gx in 0..<g {
                let x = cx - w + (Float(gx) + 0.5) * 2 * w / Float(g)
                let y = cy - h + (Float(gy) + 0.5) * 2 * h / Float(g)
                if abs(x - cx) < w / 2 && abs(y - cy) < h / 2 { continue }
                if x < 0 || y < 0 || x > Float(current.width - 1) || y > Float(current.height - 1) { continue }
                ring.append(x)
                ring.append(y)
            }
        }
        if ring.count / 2 < Self.ringMinPoints { return nil }
        let moved = next.track(from: current, points: ring, radius: Self.radius)
        var mx: [Float] = []
        var my: [Float] = []
        for i in 0..<(ring.count / 2) where moved.found[i] {
            mx.append(moved.points[2 * i] - ring[2 * i])
            my.append(moved.points[2 * i + 1] - ring[2 * i + 1])
        }
        if mx.count < Self.ringMinPoints { return nil }
        return (Self.median(mx), Self.median(my))
    }

    static func median(_ values: [Float]) -> Float {
        let sorted = values.sorted()
        let n = sorted.count
        return n % 2 == 1 ? sorted[n / 2] : 0.5 * (sorted[n / 2 - 1] + sorted[n / 2])
    }

    /// The weighted median; the plain median if the weights are all 0.
    static func weightedMedian(_ values: [Float], _ weights: [Float]) -> Float {
        let total = weights.reduce(0.0) { $0 + Double($1) }
        if !(total > 0) { return median(values) }
        let order = values.indices.sorted { values[$0] < values[$1] }
        var sum = 0.0
        for k in order {
            sum += Double(weights[k])
            if sum >= total / 2 { return values[k] }
        }
        return values[order[order.count - 1]]
    }
}
