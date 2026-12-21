import Foundation

/// What a subject looks like, for finding it again: the colours inside its box, weighted towards
/// the middle, in the top half and the bottom half of the box. `Appearance.java` is the same on
/// Android. `docs/how-it-works.md` → "Finding a subject again".
enum Appearance {
    /// Brightness levels, and levels of each colour difference, in a histogram.
    static let yBins = 8
    static let cBins = 4
    static let bins = yBins * cBins * cBins

    /// The look of what is inside `box` (`[x, y, width, height]`, fractions of the frame): one
    /// histogram for each half, `bins` values each, each half summing to 1, or to 0 where the half
    /// holds no sample.
    /// `wraps`: on an equirectangular frame, where a box that runs on past the right edge takes the
    /// rest of its samples from the left.
    static func of(_ frame: LumaFrame, _ box: [Float], wraps: Bool = false) -> [Float] {
        var look = [Float](repeating: 0, count: 2 * bins)
        let w = frame.width
        let h = frame.height
        let cw = LumaFrame.chromaWidth(w)
        let ch = LumaFrame.chromaHeight(h)
        let full = frame.matrix?.fullRange ?? true
        let cx = box[0] + box[2] / 2
        let cy = box[1] + box[3] / 2
        let rx = box[2] / 2
        let ry = box[3] / 2
        guard rx > 0, ry > 0 else { return look }
        let k0 = max(0, Int((box[0] * Float(w) / 2).rounded(.down)))
        let reach = Int(((box[0] + box[2]) * Float(w) / 2).rounded(.up))
        let k1 = wraps ? min(k0 + cw - 1, reach) : min(cw - 1, reach)
        let j0 = max(0, Int((box[1] * Float(h) / 2).rounded(.down)))
        let j1 = min(ch - 1, Int(((box[1] + box[3]) * Float(h) / 2).rounded(.up)))
        guard k0 <= k1, j0 <= j1 else { return look }
        let luma = frame.pixels
        for j in j0...j1 {
            let ny = ((2 * Float(j) + 1) / Float(h) - cy) / ry
            if ny <= -1 || ny >= 1 { continue }
            let half = ny < 0 ? 0 : bins
            let y0 = min(2 * j, h - 1)
            let y1 = min(2 * j + 1, h - 1)
            for k in k0...k1 {
                let nx = ((2 * Float(k) + 1) / Float(w) - cx) / rx
                let r2 = nx * nx + ny * ny
                if r2 >= 1 { continue }
                let kk = k % cw
                let x0 = min(2 * kk, w - 1)
                let x1 = min(2 * kk + 1, w - 1)
                var y = (Int(luma[y0 * w + x0]) + Int(luma[y0 * w + x1]) + Int(luma[y1 * w + x0]) + Int(luma[y1 * w + x1]) + 2) / 4
                var u = frame.cb.map { Int($0[j * cw + kk]) } ?? 128
                var v = frame.cr.map { Int($0[j * cw + kk]) } ?? 128
                if !full {
                    y = fullLuma(y)
                    u = fullChroma(u)
                    v = fullChroma(v)
                }
                let bin = ((y * yBins) >> 8) * cBins * cBins + ((u * cBins) >> 8) * cBins + ((v * cBins) >> 8)
                look[half + bin] += 1 - r2
            }
        }
        normalise(&look, from: 0)
        normalise(&look, from: bins)
        return look
    }

    /// A limited-range brightness (16 to 235) as full range.
    static func fullLuma(_ value: Int) -> Int {
        clamp(Int((Float(value - 16) * 255 / 219).rounded()))
    }

    /// A limited-range colour difference (16 to 240) as full range.
    static func fullChroma(_ value: Int) -> Int {
        clamp(Int((Float(value - 128) * 255 / 224 + 128).rounded()))
    }

    private static func clamp(_ value: Int) -> Int {
        value < 0 ? 0 : min(255, value)
    }

    private static func normalise(_ look: inout [Float], from: Int) {
        var sum: Float = 0
        for i in from..<(from + bins) { sum += look[i] }
        guard sum > 0 else { return }
        for i in from..<(from + bins) { look[i] /= sum }
    }

    /// How alike two looks are, 0 to 1: the Bhattacharyya coefficient of each half's histograms,
    /// averaged over the two halves. A half empty in either look counts 0.
    static func likeness(_ a: [Float], _ b: [Float]) -> Float {
        var total: Float = 0
        for half in 0..<2 {
            var sum: Float = 0
            for i in (half * bins)..<((half + 1) * bins) { sum += (a[i] * b[i]).squareRoot() }
            total += min(1, sum)
        }
        return total / 2
    }

    /// The subject's look: a running mean of the looks the detector confirmed while it was tracked.
    struct Template {
        /// The weight of the newest look, at least: an old look fades over about ten.
        static let minWeight: Float = 0.1

        private var mean: [Float]?
        private var count = 0

        mutating func add(_ look: [Float]) {
            count += 1
            guard var mean = mean else {
                self.mean = look
                return
            }
            let weight = max(1 / Float(count), Self.minWeight)
            for i in mean.indices { mean[i] += weight * (look[i] - mean[i]) }
            self.mean = mean
        }

        /// The likeness of `look` to the subject; 0 before any look is added.
        func score(_ look: [Float]) -> Float {
            mean.map { Appearance.likeness($0, look) } ?? 0
        }
    }
}
