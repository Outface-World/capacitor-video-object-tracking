import Foundation

/// A tensor's element type (`float32`, `int8`, …) and shape.
public struct Tensor: Equatable, CustomStringConvertible {
    public let type: String
    public let shape: [Int]

    public init(type: String, shape: [Int]) {
        self.type = type
        self.shape = shape
    }

    public var description: String { "\(type) \(YoloxLayout.text(shape))" }
}

/// YOLOX's tensors: one float input of `[1, H, W, 3]` or `[1, 3, H, W]`, and one float output of
/// `[1, N, 5 + C]`, a row per anchor of strides 8, 16 and 32. `YoloxLayout.java` on Android.
public struct YoloxLayout: Equatable {
    public static let type = "yolox"
    static let strides = [8, 16, 32]
    /// The box (4 values) and the objectness come before the label scores in each row.
    static let head = 5

    /// The input's axes: `[1, 3, H, W]` when true, `[1, H, W, 3]` when false.
    public let channelsFirst: Bool
    public let width: Int
    public let height: Int
    /// Rows of the output: one per anchor of every stride.
    public let anchors: Int
    public let labels: Int

    static func anchors(width: Int, height: Int) -> Int {
        strides.reduce(0) { $0 + (width / $1) * (height / $1) }
    }

    static func text(_ shape: [Int]) -> String {
        "[" + shape.map(String.init).joined(separator: ", ") + "]"
    }

    /// The layout the tensors have, or `model-mismatch` saying what was expected and found.
    public static func check(_ description: ModelDescription, inputs: [Tensor], outputs: [Tensor]) throws -> YoloxLayout {
        let w = description.inputWidth
        let h = description.inputHeight
        func mismatch(_ message: String) -> Refusal { Refusal(code: "model-mismatch", message: message) }
        guard w % 32 == 0, h % 32 == 0 else {
            throw mismatch("yolox needs an input size that is a multiple of 32, not \(w) × \(h)")
        }
        guard inputs.count == 1 else { throw mismatch("Expected one input, found \(inputs.count)") }
        guard outputs.count == 1 else { throw mismatch("Expected one output, found \(outputs.count)") }
        let input = inputs[0]
        let last = [1, h, w, 3]
        let first = [1, 3, h, w]
        guard input.type == "float32", input.shape == last || input.shape == first else {
            throw mismatch("Expected one float32 input of \(text(last)) or \(text(first)) for \(w) × \(h), found \(input)")
        }
        let layout = YoloxLayout(channelsFirst: input.shape == first, width: w, height: h,
                                 anchors: anchors(width: w, height: h), labels: description.labels.count)
        let output = outputs[0]
        let rows = [1, layout.anchors, head + layout.labels]
        guard output.type == "float32", output.shape == rows else {
            throw mismatch("Expected one float32 output of \(text(rows)) for \(layout.labels) labels at \(w) × \(h), found \(output)")
        }
        return layout
    }
}

/// One subject a model found: a box as fractions of the frame as displayed, a label and a confidence.
public struct Detection: Equatable {
    public let label: String
    public let confidence: Float
    public let x: Float
    public let y: Float
    public let width: Float
    public let height: Float

    /// The API's `Detection`: positions to 5 places, the confidence to 3.
    public var json: [String: Any] {
        // The far edges are rounded and the sizes taken from them: rounding a size on its own can
        // put x + width past 1, which track() refuses.
        func units(_ value: Float) -> Double { (Double(value) * 1e5).rounded() }
        let left = units(x)
        let top = units(y)
        return [
            "label": label,
            "confidence": (Double(confidence) * 1e3).rounded() / 1e3,
            "box": ["x": left / 1e5, "y": top / 1e5,
                    "width": (units(x + width) - left) / 1e5, "height": (units(y + height) - top) / 1e5]
        ]
    }
}

/// Decodes YOLOX's output: boxes from the grid, confidence as objectness × the best label's
/// score, overlapping boxes suppressed. `YoloxDecoder.java` on Android; both run `test-vectors/yolox.json`.
public enum YoloxDecoder {
    public static let defaultMinConfidence: Float = 0.25
    public static let defaultMaxResults = 100
    /// Two boxes of one label overlapping more than this are one subject.
    static let sameLabelIoU: Float = 0.45
    /// Two boxes of any labels overlapping more than this are one subject.
    static let anyLabelIoU: Float = 0.7

    private struct Candidate {
        let label: Int
        let score: Float
        let x0: Float
        let y0: Float
        let x1: Float
        let y1: Float

        var area: Float { (x1 - x0) * (y1 - y0) }

        func iou(_ other: Candidate) -> Float {
            let w = min(x1, other.x1) - max(x0, other.x0)
            let h = min(y1, other.y1) - max(y0, other.y0)
            guard w > 0, h > 0 else { return 0 }
            let inter = w * h
            return inter / (area + other.area - inter)
        }
    }

    /// What to return: `keep`, the label indexes, or nil for all.
    public struct Options {
        let keep: [Bool]?
        let minConfidence: Float
        let maxResults: Int

        public init(keep: [Bool]?, minConfidence: Float, maxResults: Int) {
            self.keep = keep
            self.minConfidence = minConfidence
            self.maxResults = maxResults
        }
    }

    /// `output`: one row of `5 + labels` values per anchor. `frameWidth` × `frameHeight`: the frame
    /// as displayed, fitted into the input from its top left.
    public static func decode(_ output: [Float], layout: YoloxLayout, labels: [String], frameWidth: Int, frameHeight: Int,
                              _ options: Options) -> [Detection] {
        let keep = options.keep
        let minConfidence = options.minConfidence
        let maxResults = options.maxResults
        let stride = YoloxLayout.head + labels.count
        let fw = Float(frameWidth)
        let fh = Float(frameHeight)
        let scale = min(Float(layout.width) / fw, Float(layout.height) / fh)
        func clamp(_ value: Float, _ limit: Float) -> Float { value < 0 ? 0 : value > limit ? limit : value }
        var candidates: [Candidate] = []
        var row = 0
        output.withUnsafeBufferPointer { out in
            for step in YoloxLayout.strides {
                let columns = layout.width / step
                let lines = layout.height / step
                for gy in 0..<lines {
                    for gx in 0..<columns {
                        defer { row += 1 }
                        let at = row * stride
                        let objectness = out[at + 4]
                        // A label's score is at most 1, so a row under the confidence here stays under it.
                        guard objectness >= minConfidence, objectness > 0 else { continue }
                        var best = 0
                        for c in 1..<max(1, labels.count) where out[at + 5 + c] > out[at + 5 + best] { best = c }
                        let score = objectness * out[at + 5 + best]
                        guard score >= minConfidence, keep?[best] ?? true else { continue }
                        let s = Float(step)
                        let cx = (out[at] + Float(gx)) * s
                        let cy = (out[at + 1] + Float(gy)) * s
                        let w = exp(out[at + 2]) * s
                        let h = exp(out[at + 3]) * s
                        let x0 = clamp((cx - w / 2) / scale, fw)
                        let y0 = clamp((cy - h / 2) / scale, fh)
                        let x1 = clamp((cx + w / 2) / scale, fw)
                        let y1 = clamp((cy + h / 2) / scale, fh)
                        guard x1 > x0, y1 > y0 else { continue }
                        candidates.append(Candidate(label: best, score: min(1, score), x0: x0, y0: y0, x1: x1, y1: y1))
                    }
                }
            }
        }
        let kept = suppress(candidates, maxResults: maxResults)
        return kept.map {
            Detection(label: labels[$0.label], confidence: $0.score, x: $0.x0 / fw, y: $0.y0 / fh,
                      width: ($0.x1 - $0.x0) / fw, height: ($0.y1 - $0.y0) / fh)
        }
    }

    /// The most confident first, each box overlapping a kept one too much dropped, at most `maxResults`.
    private static func suppress(_ candidates: [Candidate], maxResults: Int) -> [Candidate] {
        // Stable, as Java's List.sort is, so equal scores keep the output's order on both platforms.
        let sorted = candidates.enumerated().sorted {
            $0.element.score != $1.element.score ? $0.element.score > $1.element.score : $0.offset < $1.offset
        }
        var kept: [Candidate] = []
        for (_, candidate) in sorted {
            if kept.count >= maxResults { break }
            let same = kept.contains { other in
                let iou = candidate.iou(other)
                return iou > anyLabelIoU || (other.label == candidate.label && iou > sameLabelIoU)
            }
            if !same { kept.append(candidate) }
        }
        return kept
    }
}
