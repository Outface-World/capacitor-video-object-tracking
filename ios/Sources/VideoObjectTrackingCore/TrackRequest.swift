import Foundation

/// A call is refused: `code` is one of the API's refusal reasons for that call
/// (`TrackRefusalReason`, `LoadRefusalReason`, `DetectRefusalReason`).
public struct Refusal: Error, Equatable {
    public let code: String
    public let message: String

    public init(code: String, message: String) {
        self.code = code
        self.message = message
    }

    static func invalid(_ message: String) -> Refusal {
        Refusal(code: "invalid-options", message: message)
    }
}

/// A `track()` call's options, checked. A request the plugin cannot run is a `Refusal`,
/// checked in the order `src/definitions.ts` gives. `TrackRequest.java` makes the same checks on
/// Android, and both run the cases in `test-vectors/refusals.json`.
public struct TrackRequest: Equatable {
    static let maxPoints = 3
    /// How far past the video's end a range may run, milliseconds: rounding between a player's duration and the file's.
    static let endSlackMs = 100.0

    /// The path or URL as given.
    public let video: String
    /// Microseconds.
    public let startTimeUs: Int64
    public let rangeStartUs: Int64
    /// `Int64.max` when the range has no end and the video's duration is not known.
    public let rangeEndUs: Int64
    public let subject: TrackSubject
    public let stream: Bool
    /// The detection's label, for a track started from one; else nil.
    public let label: String?
    /// The model that finds the subject again, or nil for a track without find-again.
    public let findAgainModelId: String?
    public let threshold: Float
    /// `Int64.max` for no limit.
    public let maxGapUs: Int64
    /// The video is equirectangular: `projection: 'equirectangular'`.
    public let sphere: Bool

    /// The one value of the `projection` option.
    static let equirectangular = "equirectangular"
    /// How far an equirectangular frame's width may be from twice its height, as a share of it.
    static let shapeSlack = 0.01

    /// Whether `projection` asks for an equirectangular video: absent or null for a flat one,
    /// `equirectangular`, or refused as `invalid-options`.
    static func projection(_ options: [String: Any]) throws -> Bool {
        guard let value = present(options, "projection") else { return false }
        guard let text = value as? String, text == equirectangular else {
            throw Refusal.invalid("projection is not '\(equirectangular)'")
        }
        return true
    }

    /// Whether a frame of `shown` (width, height) is twice as wide as it is high, to within
    /// `shapeSlack`; true when not known.
    static func isEquirectangular(_ shown: (Int, Int)?) -> Bool {
        guard let (width, height) = shown else { return true }
        let twice = 2 * Double(height)
        return twice > 0 && abs(Double(width) - twice) <= shapeSlack * twice
    }

    static let notEquirectangular = Refusal(code: "not-equirectangular",
                                            message: "The video's frame is not twice as wide as it is high")

    /// The file `video` names: a `file://` URL or a path.
    public static func fileURL(_ video: String) -> URL {
        if video.lowercased().hasPrefix("file://"), let url = URL(string: video) { return url }
        return URL(fileURLWithPath: video)
    }

    public var url: URL { Self.fileURL(video) }

    /// A finite number at `key`; nil if the key is absent and `required` is false.
    private static func number(_ from: [String: Any], _ key: String, required: Bool, _ name: String) throws -> Double? {
        guard let value = from[key], !(value is NSNull) else {
            if required { throw Refusal.invalid("\(name) is required") }
            return nil
        }
        // A JSON boolean bridges to NSNumber too.
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else {
            throw Refusal.invalid("\(name) is not a number")
        }
        guard number.doubleValue.isFinite else { throw Refusal.invalid("\(name) is not a finite number") }
        return number.doubleValue
    }

    private static func required(_ from: [String: Any], _ key: String, _ name: String) throws -> Float {
        Float(try number(from, key, required: true, name) ?? 0)
    }

    /// The value at `key`, or nil if it is absent or null.
    static func present(_ from: [String: Any], _ key: String) -> Any? {
        guard let value = from[key], !(value is NSNull) else { return nil }
        return value
    }

    /// Milliseconds as microseconds, held to what an `Int64` can count.
    private static func microseconds(_ ms: Double) -> Int64 {
        let us = (ms * 1e3).rounded()
        return us >= 9e18 ? Int64.max : us <= -9e18 ? Int64.min : Int64(us)
    }

    private static func inside(_ value: Float) -> Bool {
        value >= 0 && value <= 1
    }

    /// `[x, y, width, height]` of the box `value`, named `name` in a refusal.
    private static func box(_ value: Any, _ name: String) throws -> [Float] {
        guard let b = value as? [String: Any] else { throw Refusal.invalid("\(name) is not an object") }
        return [
            try required(b, "x", "\(name).x"), try required(b, "y", "\(name).y"),
            try required(b, "width", "\(name).width"), try required(b, "height", "\(name).height")
        ]
    }

    /// The box, the points and the detection as given, any of them nil.
    private struct Given {
        var box: [Float]?
        var points: [Float]?
        var detected: [Float]?
        var label: String?
    }

    private static func subjects(_ options: [String: Any]) throws -> Given {
        let box = try present(options, "box").map { try Self.box($0, "box") }
        var points: [Float]?
        if let value = present(options, "points") {
            guard let list = value as? [Any] else { throw Refusal.invalid("points is not a list") }
            var coords: [Float] = []
            for (i, item) in list.enumerated() {
                guard let point = item as? [String: Any] else { throw Refusal.invalid("points[\(i)] is not an object") }
                coords.append(try required(point, "x", "points[\(i)].x"))
                coords.append(try required(point, "y", "points[\(i)].y"))
            }
            points = coords
        }
        var detected: [Float]?
        var label: String?
        if let value = present(options, "subject") {
            guard let subject = value as? [String: Any] else { throw Refusal.invalid("subject is not a detection") }
            guard let detectedBox = present(subject, "box") else { throw Refusal.invalid("subject.box is required") }
            detected = try Self.box(detectedBox, "subject.box")
            guard let text = present(subject, "label") as? String else { throw Refusal.invalid("subject.label is required") }
            label = text
        }
        return Given(box: box, points: points, detected: detected, label: label)
    }

    /// `findAgain` as given; nil when it is absent.
    private struct GivenFindAgain {
        let modelId: String
        let threshold: Double?
        let maxGapMs: Double?

        /// The checks that follow the range's, in the order `src/definitions.ts` gives.
        func check(_ subject: TrackSubject, _ models: (String) -> Bool) throws {
            if case .points = subject {
                throw Refusal(code: "find-again-with-points", message: "Points are not found again: give a box or a detection")
            }
            if !models(modelId) { throw Refusal(code: "unknown-model", message: "No model \(modelId) is loaded") }
            if let threshold = threshold, !(threshold >= 0 && threshold <= 1) {
                throw Refusal(code: "threshold-outside-range", message: "findAgain.threshold is not between 0 and 1")
            }
            if let maxGapMs = maxGapMs, !(maxGapMs > 0) {
                throw Refusal(code: "max-gap-not-positive", message: "findAgain.maxGapMs is not above 0")
            }
        }
    }

    private static func findAgain(_ options: [String: Any]) throws -> GivenFindAgain? {
        guard let value = present(options, "findAgain") else { return nil }
        guard let find = value as? [String: Any] else { throw Refusal.invalid("findAgain is not an object") }
        guard let id = present(find, "modelId") as? String, !id.isEmpty else { throw Refusal.invalid("findAgain.modelId is required") }
        return GivenFindAgain(modelId: id, threshold: try number(find, "threshold", required: false, "findAgain.threshold"),
                              maxGapMs: try number(find, "maxGapMs", required: false, "findAgain.maxGapMs"))
    }

    private static func subject(box: [Float]?, points: [Float]?, detected: [Float]?, sphere: Bool) throws -> TrackSubject {
        let hasPoints = !(points ?? []).isEmpty
        let given = (box != nil ? 1 : 0) + (hasPoints ? 1 : 0) + (detected != nil ? 1 : 0)
        if given == 0 { throw Refusal(code: "no-subject", message: "Give a box, one to three points or a detection") }
        if given > 1 { throw Refusal(code: "box-and-points", message: "Give one of a box, points and a detection") }
        if let box = box ?? detected {
            // On an equirectangular frame a box may run on past the right edge onto the left.
            let widest: Float = sphere ? 2 : 1
            if !inside(box[0]) || !inside(box[1]) || !(box[2] > 0) || !(box[3] > 0) || box[2] > 1 + 1e-6
                || box[0] + box[2] > widest + 1e-6 || box[1] + box[3] > 1 + 1e-6 {
                throw Refusal(code: "position-outside-frame", message: "The box is not inside the frame")
            }
            return .box(x: box[0], y: box[1], width: box[2], height: box[3])
        }
        let coords = points ?? []
        if coords.count / 2 > maxPoints { throw Refusal(code: "too-many-points", message: "At most \(maxPoints) points") }
        for i in 0..<(coords.count / 2) where !inside(coords[2 * i]) || !inside(coords[2 * i + 1]) {
            throw Refusal(code: "position-outside-frame", message: "Point \(i + 1) is not inside the frame")
        }
        return .points(coords)
    }

    /// `durationMs`: the video's duration, milliseconds, or nil if it can't be opened. Asked only
    /// once the video is known not to be a network URL. `shownSize`: its frame as displayed,
    /// asked only for an equirectangular track. `models`: whether a model of this id is loaded.
    public init(_ options: [String: Any], models: (String) -> Bool = { _ in false }, durationMs: (String) -> Double?,
                shownSize: (String) -> (Int, Int)? = { _ in nil }) throws {
        guard let video = options["video"] as? String, !video.isEmpty else { throw Refusal.invalid("video is required") }
        let startTimeMs = try Self.number(options, "startTimeMs", required: true, "startTimeMs") ?? 0
        var rangeStart: Double?
        var rangeEnd: Double?
        if let value = Self.present(options, "range") {
            guard let range = value as? [String: Any] else { throw Refusal.invalid("range is not an object") }
            rangeStart = try Self.number(range, "startMs", required: false, "range.startMs")
            rangeEnd = try Self.number(range, "endMs", required: false, "range.endMs")
        }
        let given = try Self.subjects(options)
        let find = try Self.findAgain(options)
        let sphere = try Self.projection(options)

        if let scheme = video.range(of: "://"), scheme.lowerBound > video.startIndex {
            let name = video[..<scheme.lowerBound].lowercased()
            if name != "file" && name != "content" {
                throw Refusal(code: "network-url", message: "video is a URL, not a file on the device")
            }
        }
        subject = try Self.subject(box: given.box, points: given.points, detected: given.detected, sphere: sphere)

        let duration = durationMs(video)
        let start = rangeStart ?? 0
        let end = rangeEnd ?? duration.map { $0 + Self.endSlackMs } ?? Double.infinity
        if end <= start { throw Refusal(code: "empty-range", message: "The range ends at or before its beginning") }
        if startTimeMs < start || startTimeMs > end {
            throw Refusal(code: "start-outside-range", message: "startTimeMs is not inside the range")
        }
        if start < 0 || duration.map({ start >= $0 || end > $0 + Self.endSlackMs }) ?? false {
            throw Refusal(code: "range-outside-video", message: "The range is not inside the video")
        }
        if sphere && !Self.isEquirectangular(shownSize(video)) { throw Self.notEquirectangular }
        try find?.check(subject, models)

        self.video = video
        startTimeUs = Self.microseconds(startTimeMs)
        rangeStartUs = Self.microseconds(start)
        rangeEndUs = end.isFinite ? Self.microseconds(min(end, duration ?? end)) : Int64.max
        stream = (options["stream"] as? Bool) ?? false
        label = given.label
        findAgainModelId = find?.modelId
        threshold = find?.threshold.map { Float($0) } ?? FindAgain.defaultThreshold
        maxGapUs = find?.maxGapMs.map { max(1, Self.microseconds($0)) } ?? Int64.max
        self.sphere = sphere
    }
}
