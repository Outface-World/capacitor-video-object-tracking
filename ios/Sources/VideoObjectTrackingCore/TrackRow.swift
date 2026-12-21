import Foundation

/// One sampled frame of a track: its time, where the box or each point is, and the tracker's
/// score. A row with nothing tracked is a `lost` row. A `recovered` row is a box found again by
/// the detector, its score the detection's likeness.
public struct TrackRow: Equatable {
    /// Presentation time, microseconds.
    public let timeUs: Int64
    public let isBox: Bool
    /// Normalised to the frame as shown, from the top left: `[x, y, width, height]` for a box,
    /// `[x0, y0, …]` for points. A lost point's values are where it was last followed.
    public let values: [Float]
    /// Per point (a box has one): whether it is followed on this frame.
    public let tracked: [Bool]
    /// 0–1; 0 when nothing is tracked.
    public let confidence: Float
    /// The first row after a gap: a box the detector found again.
    public let recovered: Bool
    /// For an equirectangular track, `[yaw, pitch, fieldOfView]` in degrees: the direction of the
    /// subject's centre and the angle across the circle round it that holds the subject. Nil for a
    /// flat track and on a `lost` row.
    public let sphere: [Double]?

    init(_ tracker: SubjectTracker, timeUs: Int64) {
        self.init(timeUs: timeUs, isBox: tracker.isBox, values: tracker.values, tracked: tracker.tracked,
                  confidence: tracker.anyAlive ? tracker.confidence : 0, sphere: nil)
    }

    /// A row of an equirectangular track, `values` normalised to the equirectangular frame.
    init(timeUs: Int64, isBox: Bool, values: [Float], tracked: [Bool], confidence: Float, sphere: [Double]?,
         recovered: Bool = false) {
        self.timeUs = timeUs
        self.isBox = isBox
        self.values = values
        self.tracked = tracked
        self.confidence = confidence
        self.sphere = sphere
        self.recovered = recovered
    }

    /// A box's `lost` row.
    static func lost(timeUs: Int64) -> TrackRow {
        TrackRow(timeUs: timeUs, isBox: true, values: [0, 0, 0, 0], tracked: [false], confidence: 0, sphere: nil)
    }

    /// A box found again at `box` (`[x, y, width, height]`, normalised), `likeness` its score.
    static func recovered(timeUs: Int64, box: [Float], likeness: Float) -> TrackRow {
        TrackRow(timeUs: timeUs, isBox: true, values: box, tracked: [true], confidence: likeness, sphere: nil, recovered: true)
    }

    /// This row as the first after a gap, `likeness` its score.
    func recovered(likeness: Float) -> TrackRow {
        TrackRow(timeUs: timeUs, isBox: isBox, values: values, tracked: tracked, confidence: likeness, sphere: sphere,
                 recovered: true)
    }

    public var anyTracked: Bool { tracked.contains(true) }

    /// Milliseconds, to the microsecond.
    static func milliseconds(_ timeUs: Int64) -> Double {
        Double(timeUs) / 1000
    }

    private static func rounded(_ value: Float, digits: Int) -> Double {
        rounded(Double(value), digits: digits)
    }

    static func rounded(_ value: Double, digits: Int) -> Double {
        let scale = pow(10, Double(digits))
        return (value * scale).rounded() / scale
    }

    /// The row as the `TrackRow` of the plugin's API: positions to a 100,000th of the frame.
    public var json: [String: Any] {
        var row: [String: Any] = [
            "timeMs": Self.milliseconds(timeUs),
            "state": recovered ? "recovered" : anyTracked ? "tracked" : "lost",
            "confidence": Self.rounded(confidence, digits: 3)
        ]
        if isBox {
            if anyTracked {
                row["box"] = [
                    "x": Self.rounded(values[0], digits: 5), "y": Self.rounded(values[1], digits: 5),
                    "width": Self.rounded(values[2], digits: 5), "height": Self.rounded(values[3], digits: 5)
                ]
            }
        } else {
            row["points"] = tracked.indices.map { i -> [String: Any] in
                guard tracked[i] else { return ["state": "lost"] }
                return ["state": "tracked", "x": Self.rounded(values[2 * i], digits: 5), "y": Self.rounded(values[2 * i + 1], digits: 5)]
            }
        }
        if anyTracked, let sphere = sphere {
            // Directions and angles to a 1,000th of a degree.
            row["yaw"] = Self.rounded(sphere[0], digits: 3)
            row["pitch"] = Self.rounded(sphere[1], digits: 3)
            row["fieldOfView"] = Self.rounded(sphere[2], digits: 3)
        }
        return row
    }
}

/// A track's rows on both sides of the start frame, and the finished path as the plugin's API
/// returns it: every row in time order. Each side is a run from the start frame that ends at the
/// range's end or with a `lost` row; with find-again, a `recovered` row carries it on after a gap.
public struct TrackPath: Equatable {
    /// The start frame's own presentation time, microseconds.
    public let startUs: Int64
    /// The start frame's row first, then later frames in time order.
    public private(set) var forward: [TrackRow] = []
    /// Frames before the start frame, latest first.
    public private(set) var backward: [TrackRow] = []

    init(startUs: Int64) {
        self.startUs = startUs
    }

    mutating func add(forward isForward: Bool, _ row: TrackRow) {
        if isForward {
            forward.append(row)
        } else {
            backward.append(row)
        }
    }

    /// Every row, in time order.
    public var rows: [TrackRow] { backward.reversed() + forward }

    /// The API's `TrackPath`.
    public var json: [String: Any] {
        ["startTimeMs": TrackRow.milliseconds(startUs), "rows": rows.map(\.json)]
    }
}
