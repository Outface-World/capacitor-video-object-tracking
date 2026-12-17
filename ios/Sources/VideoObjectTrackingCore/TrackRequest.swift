import Foundation

/// `track()` refuses the request: `code` is one of the API's `TrackRefusalReason`s.
public struct TrackRefusal: Error, Equatable {
    public let code: String
    public let message: String

    static func invalid(_ message: String) -> TrackRefusal {
        TrackRefusal(code: "invalid-options", message: message)
    }
}

/// A `track()` call's options, checked. A request the plugin cannot run is a `TrackRefusal`,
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

    /// The file `video` names: a `file://` URL or a path.
    public static func fileURL(_ video: String) -> URL {
        if video.lowercased().hasPrefix("file://"), let url = URL(string: video) { return url }
        return URL(fileURLWithPath: video)
    }

    public var url: URL { Self.fileURL(video) }

    /// A finite number at `key`; nil if the key is absent and `required` is false.
    private static func number(_ from: [String: Any], _ key: String, required: Bool, _ name: String) throws -> Double? {
        guard let value = from[key], !(value is NSNull) else {
            if required { throw TrackRefusal.invalid("\(name) is required") }
            return nil
        }
        // A JSON boolean bridges to NSNumber too.
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else {
            throw TrackRefusal.invalid("\(name) is not a number")
        }
        guard number.doubleValue.isFinite else { throw TrackRefusal.invalid("\(name) is not a finite number") }
        return number.doubleValue
    }

    private static func required(_ from: [String: Any], _ key: String, _ name: String) throws -> Float {
        Float(try number(from, key, required: true, name) ?? 0)
    }

    /// The value at `key`, or nil if it is absent or null.
    private static func present(_ from: [String: Any], _ key: String) -> Any? {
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

    /// The box and the points as given, either or both nil.
    private static func subjects(_ options: [String: Any]) throws -> (box: [Float]?, points: [Float]?) {
        var box: [Float]?
        if let value = present(options, "box") {
            guard let b = value as? [String: Any] else { throw TrackRefusal.invalid("box is not an object") }
            box = [
                try required(b, "x", "box.x"), try required(b, "y", "box.y"),
                try required(b, "width", "box.width"), try required(b, "height", "box.height")
            ]
        }
        var points: [Float]?
        if let value = present(options, "points") {
            guard let list = value as? [Any] else { throw TrackRefusal.invalid("points is not a list") }
            var coords: [Float] = []
            for (i, item) in list.enumerated() {
                guard let point = item as? [String: Any] else { throw TrackRefusal.invalid("points[\(i)] is not an object") }
                coords.append(try required(point, "x", "points[\(i)].x"))
                coords.append(try required(point, "y", "points[\(i)].y"))
            }
            points = coords
        }
        return (box, points)
    }

    private static func subject(box: [Float]?, points: [Float]?) throws -> TrackSubject {
        let hasPoints = !(points ?? []).isEmpty
        if box == nil && !hasPoints { throw TrackRefusal(code: "no-subject", message: "Give a box or one to three points") }
        if box != nil && hasPoints { throw TrackRefusal(code: "box-and-points", message: "Give a box or points, not both") }
        if let box = box {
            if !inside(box[0]) || !inside(box[1]) || !(box[2] > 0) || !(box[3] > 0)
                || box[0] + box[2] > 1 + 1e-6 || box[1] + box[3] > 1 + 1e-6 {
                throw TrackRefusal(code: "position-outside-frame", message: "The box is not inside the frame")
            }
            return .box(x: box[0], y: box[1], width: box[2], height: box[3])
        }
        let coords = points ?? []
        if coords.count / 2 > maxPoints { throw TrackRefusal(code: "too-many-points", message: "At most \(maxPoints) points") }
        for i in 0..<(coords.count / 2) where !inside(coords[2 * i]) || !inside(coords[2 * i + 1]) {
            throw TrackRefusal(code: "position-outside-frame", message: "Point \(i + 1) is not inside the frame")
        }
        return .points(coords)
    }

    /// `durationMs`: the video's duration, milliseconds, or nil if it can't be opened. Asked only
    /// once the video is known not to be a network URL.
    public init(_ options: [String: Any], durationMs: (String) -> Double?) throws {
        guard let video = options["video"] as? String, !video.isEmpty else { throw TrackRefusal.invalid("video is required") }
        let startTimeMs = try Self.number(options, "startTimeMs", required: true, "startTimeMs") ?? 0
        var rangeStart: Double?
        var rangeEnd: Double?
        if let value = Self.present(options, "range") {
            guard let range = value as? [String: Any] else { throw TrackRefusal.invalid("range is not an object") }
            rangeStart = try Self.number(range, "startMs", required: false, "range.startMs")
            rangeEnd = try Self.number(range, "endMs", required: false, "range.endMs")
        }
        let given = try Self.subjects(options)

        if let scheme = video.range(of: "://"), scheme.lowerBound > video.startIndex {
            let name = video[..<scheme.lowerBound].lowercased()
            if name != "file" && name != "content" {
                throw TrackRefusal(code: "network-url", message: "video is a URL, not a file on the device")
            }
        }
        subject = try Self.subject(box: given.box, points: given.points)

        let duration = durationMs(video)
        let start = rangeStart ?? 0
        let end = rangeEnd ?? duration.map { $0 + Self.endSlackMs } ?? Double.infinity
        if end <= start { throw TrackRefusal(code: "empty-range", message: "The range ends at or before its beginning") }
        if startTimeMs < start || startTimeMs > end {
            throw TrackRefusal(code: "start-outside-range", message: "startTimeMs is not inside the range")
        }
        if start < 0 || duration.map({ start >= $0 || end > $0 + Self.endSlackMs }) ?? false {
            throw TrackRefusal(code: "range-outside-video", message: "The range is not inside the video")
        }

        self.video = video
        startTimeUs = Self.microseconds(startTimeMs)
        rangeStartUs = Self.microseconds(start)
        rangeEndUs = end.isFinite ? Self.microseconds(min(end, duration ?? end)) : Int64.max
        stream = (options["stream"] as? Bool) ?? false
    }
}
