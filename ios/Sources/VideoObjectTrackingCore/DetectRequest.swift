import Foundation

/// A `detect()` call's options, checked in the order `src/definitions.ts` gives.
/// `DetectRequest.java` makes the same checks on Android; both run `test-vectors/detect-refusals.json`.
public struct DetectRequest {
    public let modelId: String
    public let video: String
    /// Microseconds, held to the video's duration.
    public let timeUs: Int64
    /// Which of the model's labels to return, by index; nil for all.
    public let keep: [Bool]?
    public let minConfidence: Float
    public let maxResults: Int
    /// The video is equirectangular: `projection: 'equirectangular'`.
    public let sphere: Bool

    public var url: URL { TrackRequest.fileURL(video) }

    private static func number(_ from: [String: Any], _ key: String, required: Bool) throws -> Double? {
        guard let value = from[key], !(value is NSNull) else {
            if required { throw Refusal.invalid("\(key) is required") }
            return nil
        }
        // A JSON boolean bridges to NSNumber too.
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else {
            throw Refusal.invalid("\(key) is not a number")
        }
        guard number.doubleValue.isFinite else { throw Refusal.invalid("\(key) is not a finite number") }
        return number.doubleValue
    }

    private static func string(_ from: [String: Any], _ key: String) throws -> String {
        guard let value = from[key] as? String, !value.isEmpty else { throw Refusal.invalid("\(key) is required") }
        return value
    }

    /// The `labels` option: nil when absent, else a list of at least one string.
    private static func wanted(_ value: Any?) throws -> [String]? {
        guard let value = value, !(value is NSNull) else { return nil }
        guard let list = value as? [Any] else { throw Refusal.invalid("labels is not a list") }
        guard !list.isEmpty else { throw Refusal.invalid("labels is empty: leave it out to keep every label") }
        return try list.enumerated().map { i, item in
            guard let label = item as? String else { throw Refusal.invalid("labels[\(i)] is not a string") }
            return label
        }
    }

    /// Which of `names` are `wanted`, by index; `unknown-label` for a label the model does not name.
    private static func keep(_ wanted: [String], of names: [String]) throws -> [Bool] {
        var chosen = [Bool](repeating: false, count: names.count)
        for label in wanted {
            guard let index = names.firstIndex(of: label) else {
                throw Refusal(code: "unknown-label", message: "The model has no label \(label)")
            }
            chosen[index] = true
        }
        return chosen
    }

    /// `labels`: a loaded model's labels, or nil when no model of the id is loaded. `durationMs`:
    /// the video's duration, or nil when the device cannot read it as video. `shownSize`: its
    /// frame as displayed, asked only for an equirectangular video.
    public init(_ options: [String: Any], labels: (String) -> [String]?, durationMs: (String) -> Double?,
                shownSize: (String) -> (Int, Int)? = { _ in nil }) throws {
        let modelId = try Self.string(options, "modelId")
        let video = try Self.string(options, "video")
        let timeMs = try Self.number(options, "timeMs", required: true) ?? 0
        let wanted = try Self.wanted(options["labels"])
        let minConfidence = try Self.number(options, "minConfidence", required: false)
        let maxResults = try Self.number(options, "maxResults", required: false)
        if let max = maxResults, max != max.rounded() { throw Refusal.invalid("maxResults is not a whole number") }
        let sphere = try TrackRequest.projection(options)

        if let scheme = video.range(of: "://"), scheme.lowerBound > video.startIndex {
            let name = video[..<scheme.lowerBound].lowercased()
            if name != "file" && name != "content" {
                throw Refusal(code: "network-url", message: "video is a URL, not a file on the device")
            }
        }

        guard let names = labels(modelId) else { throw Refusal(code: "unknown-model", message: "No model \(modelId) is loaded") }
        let keep = try wanted.map { try Self.keep($0, of: names) }
        let confidence = minConfidence ?? Double(YoloxDecoder.defaultMinConfidence)
        guard confidence >= 0, confidence <= 1 else {
            throw Refusal(code: "confidence-outside-range", message: "minConfidence is not between 0 and 1")
        }
        if let max = maxResults, max < 1 { throw Refusal(code: "max-results-below-one", message: "maxResults is under 1") }

        guard let duration = durationMs(video) else {
            throw Refusal(code: "unreadable-video", message: "The device cannot read this file as video")
        }
        guard timeMs >= 0, timeMs <= duration + TrackRequest.endSlackMs else {
            throw Refusal(code: "time-outside-video", message: "timeMs is not inside the video")
        }
        if sphere && !TrackRequest.isEquirectangular(shownSize(video)) { throw TrackRequest.notEquirectangular }

        self.modelId = modelId
        self.video = video
        timeUs = Int64((min(timeMs, duration) * 1e3).rounded())
        self.keep = keep
        self.minConfidence = Float(confidence)
        self.maxResults = maxResults.map { $0 >= Double(Int32.max) ? Int(Int32.max) : Int($0) } ?? YoloxDecoder.defaultMaxResults
        self.sphere = sphere
    }
}
