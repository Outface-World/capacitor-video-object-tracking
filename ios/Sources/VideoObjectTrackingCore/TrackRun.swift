import Foundation

/// Why a track has no path: the API's `TrackFailure`.
public struct TrackFailure: Error, Equatable {
    public static let nothingToFollow = "nothing-to-follow"
    public static let unreadableVideo = "unreadable-video"
    public static let failed = "failed"

    public let reason: String
    public let message: String
    /// The point with nothing to follow, counted from 0; nil for the box, or when no one point is to blame.
    public let point: Int?

    public init(reason: String, message: String, point: Int? = nil) {
        self.reason = reason
        self.message = message
        self.point = point
    }

    static func unreadable(_ detail: String) -> TrackFailure {
        TrackFailure(reason: unreadableVideo, message: "The device cannot read this file as video: \(detail)")
    }

    public var json: [String: Any] {
        var failure: [String: Any] = ["reason": reason, "message": message]
        if let point = point { failure["point"] = point }
        return failure
    }
}

/// A track stopped from outside: cancelled, or the app went to the background.
struct TrackStopped: Error {}

/// One track: from the start frame forwards to the end of the range, then from the start frame
/// backwards to its beginning, each side ending where the last point is lost. Hands its rows to
/// the listener in batches as it goes and returns the whole path. `TrackJobs` runs it.
///
/// The start frame is read on its own first, and whether it has anything to follow is answered
/// before any other footage is read.
///
/// Backwards is read in pieces of at most `pieceUs` of footage: a stretch before the start frame
/// is decoded forwards into memory, tracked in reverse, and the stretch before it read next, so a
/// subject lost going back costs at most one piece past the loss, and a long clip is slower but
/// never fails for its length. A piece also fits `bufferBytes`: footage too dense for it gets
/// shorter pieces. Frames are taken at up to 30 a second, counted from the start frame in both
/// directions. `TrackRun.java` is the same run on Android.
final class TrackRun {
    /// At most 30 tracked frames a second (a 60 fps clip is tracked on every other frame).
    static let minGapUs: Int64 = 30_000
    /// Memory for one backwards piece of tracking frames.
    static let bufferBytes = 64 * 1024 * 1024
    /// Footage in one backwards piece, at most: how far past a loss going back can read.
    static let pieceUs: Int64 = 2_000_000
    /// Where to look for the start frame first: just before the start time.
    static let seedWindowUs: Int64 = 100_000
    /// Then this far before it, for footage with gaps between frames.
    static let seedLookbackUs: Int64 = 1_000_000
    /// Rows handed to the listener at a time: a third of a second of video.
    static let batch = 10

    struct Listener {
        var stopped: () -> Bool = { false }
        /// 0–1.
        var progress: (Double) -> Void = { _ in }
        /// The next rows of one side, in the order they were tracked: forwards (true) in time
        /// order with the start frame's row first, backwards latest first.
        var rows: (Bool, [TrackRow]) -> Void = { _, _ in }
    }

    private let open: () throws -> FrameReader
    private let subject: TrackSubject
    private let seedUs: Int64
    private let requestedStartUs: Int64
    private let requestedEndUs: Int64
    private let bufferBytes: Int

    /// What was tracked, for the log.
    private(set) var width = 0
    private(set) var height = 0
    private(set) var seedPts: Int64 = 0
    private(set) var startUs: Int64 = 0
    private(set) var endUs: Int64 = 0

    /// `seedUs`: the start time. `endUs`: `Int64.max` for a range with no end.
    init(open: @escaping () throws -> FrameReader, subject: TrackSubject, seedUs: Int64, startUs: Int64, endUs: Int64,
         bufferBytes: Int = TrackRun.bufferBytes) {
        self.open = open
        self.subject = subject
        self.seedUs = seedUs
        requestedStartUs = startUs
        requestedEndUs = endUs
        self.bufferBytes = bufferBytes
    }

    /// The path, or throws `TrackFailure` or `TrackStopped`.
    func run(_ listener: Listener) throws -> TrackPath {
        try unreadableAsFailure { try run(open(), listener) }
    }

    /// Only whether the start frame has anything to follow: the start frame is read and checked,
    /// and nothing else. Returns if it has, and throws the `TrackFailure` `run` would.
    func check() throws {
        try unreadableAsFailure { try check(open()) }
    }

    private func unreadableAsFailure<T>(_ body: () throws -> T) throws -> T {
        do {
            return try body()
        } catch let error as Unreadable {
            throw TrackFailure.unreadable(error.message)
        }
    }

    /// The same, from frames already open.
    func check(_ frames: FrameReader) throws {
        range(frames)
        _ = try followable(FlowPyramid(seedFrame(frames)))
    }

    /// The same, from frames already open.
    func run(_ frames: FrameReader, _ listener: Listener) throws -> TrackPath {
        range(frames)
        let seedFrame = try seedFrame(frames)
        if listener.stopped() { throw TrackStopped() }
        let seed = FlowPyramid(seedFrame)
        let forward = try followable(seed)
        var path = TrackPath(startUs: seedPts)
        let total = max(1, Double(seedPts - startUs) + Double(endUs - seedPts))

        // Forwards, streamed, thinned from the start frame.
        var batcher = Batcher(forward: true)
        batcher.add(TrackRow(forward, timeUs: seedPts), to: &path, listener)
        if endUs >= seedPts + Self.minGapUs {
            try frames.read(fromUs: seedPts + Self.minGapUs, toUs: endUs, minGapUs: Self.minGapUs) { frame in
                let on = forward.step(FlowPyramid(frame))
                batcher.add(TrackRow(forward, timeUs: frame.timeUs), to: &path, listener)
                listener.progress(Double(frame.timeUs - seedPts) / total)
                return on && !listener.stopped()
            }
        }
        if listener.stopped() { throw TrackStopped() }
        batcher.flush(listener)
        let forwardShare = Double(endUs - seedPts) / total
        listener.progress(forwardShare)

        try runBackward(frames, seed, into: &path, listener) { forwardShare + Double($0) / total }
        return path
    }

    /// Backwards, a piece at a time, each walked in reverse. Samples are counted from the start
    /// frame: each at least `minGapUs` before the last.
    private func runBackward(_ frames: FrameReader, _ seed: FlowPyramid, into path: inout TrackPath, _ listener: Listener,
                             progress: (Int64) -> Double) throws {
        let back = SubjectTracker(seed, subject)
        var batcher = Batcher(forward: false)
        let fits = max(2, bufferBytes / max(1, width * height))
        // Assuming 30 frames a second until a piece shows otherwise.
        var pieceUs = max(Self.minGapUs, min(Self.pieceUs, Int64(min(fits, 1_000_000)) * Self.minGapUs))
        var kept = seedPts
        var pieceEnd = seedPts - 1
        var following = true
        while following && pieceEnd >= startUs {
            let pieceStart = max(startUs, pieceEnd - pieceUs + 1)
            let (before, full) = try readPiece(frames, from: pieceStart, to: pieceEnd, fits: fits, listener)
            if full {
                // More frames than fit: shorter pieces, from what this one showed of the frame rate.
                let span = before[before.count - 1].timeUs - before[0].timeUs
                let shorter = max(1, span * Int64(fits - 1) / Int64(max(1, before.count - 1)) * 9 / 10)
                pieceUs = min(pieceUs - 1, shorter)
                if pieceUs < 1 { throw Unreadable("frames too dense to read back") }
                continue
            }
            for frame in before.reversed() where following {
                if kept - frame.timeUs < Self.minGapUs { continue }
                kept = frame.timeUs
                following = back.step(FlowPyramid(frame))
                batcher.add(TrackRow(back, timeUs: frame.timeUs), to: &path, listener)
                listener.progress(progress(seedPts - frame.timeUs))
                if listener.stopped() { throw TrackStopped() }
            }
            pieceEnd = pieceStart - 1
        }
        batcher.flush(listener)
    }

    /// Collects one side's rows into the path and hands them on `batch` at a time.
    private struct Batcher {
        let forward: Bool
        private var rows: [TrackRow] = []

        init(forward: Bool) {
            self.forward = forward
        }

        mutating func add(_ row: TrackRow, to path: inout TrackPath, _ listener: Listener) {
            path.add(forward: forward, row)
            rows.append(row)
            if rows.count >= TrackRun.batch { flush(listener) }
        }

        mutating func flush(_ listener: Listener) {
            if rows.isEmpty { return }
            listener.rows(forward, rows)
            rows = []
        }
    }

    private func range(_ frames: FrameReader) {
        endUs = requestedEndUs
        if frames.durationUs > 0 { endUs = min(endUs, frames.durationUs) }
        startUs = max(0, min(requestedStartUs, seedUs))
        endUs = max(endUs, seedUs)
        width = frames.width
        height = frames.height
    }

    /// The frame shown at the start time: the last at or before it, looked for just before it,
    /// then up to `seedLookbackUs` before it, then as far back as fits the memory budget at 30
    /// frames a second (for sparse or variable-frame-rate footage), and only then (a start time
    /// before the first frame) the first one after.
    private func seedFrame(_ frames: FrameReader) throws -> LumaFrame {
        var found: LumaFrame?
        let budgetUs = max(Self.seedLookbackUs, Int64(min(bufferBytes / max(1, width * height), 1_000_000)) * Self.minGapUs)
        for window in [Self.seedWindowUs, Self.seedLookbackUs, budgetUs] {
            try frames.read(fromUs: max(0, seedUs - window), toUs: seedUs, minGapUs: 0) { frame in
                found = frame
                return true
            }
            if found != nil || seedUs - window <= 0 { break }
        }
        if found == nil {
            try frames.read(fromUs: seedUs, toUs: seedUs + Self.seedLookbackUs, minGapUs: 0) { frame in
                found = frame
                return false
            }
        }
        guard let frame = found else { throw TrackFailure.unreadable("no frame at the start time") }
        seedPts = frame.timeUs
        return frame
    }

    /// A tracker on the start frame, if there is anything there to follow.
    private func followable(_ seed: FlowPyramid) throws -> SubjectTracker {
        let tracker = SubjectTracker(seed, subject)
        switch tracker.nothingToFollow() {
        case nil:
            return tracker
        case .box:
            throw TrackFailure(reason: TrackFailure.nothingToFollow, message: "Nothing to follow in the box")
        case let .point(index):
            throw TrackFailure(reason: TrackFailure.nothingToFollow, message: "Nothing to follow under point \(index + 1)",
                               point: index)
        }
    }

    /// Every frame from `from` to `to`, unthinned (thinning is counted from the start frame, so it
    /// is done walking back), and whether more than `fits` came (then only what was read so far).
    private func readPiece(_ frames: FrameReader, from: Int64, to: Int64, fits: Int, _ listener: Listener) throws
        -> ([LumaFrame], Bool) {
        var piece: [LumaFrame] = []
        var full = false
        try frames.read(fromUs: from, toUs: to, minGapUs: 0) { frame in
            if piece.count >= fits {
                full = true
                return false
            }
            piece.append(frame)
            return !listener.stopped()
        }
        if listener.stopped() { throw TrackStopped() }
        return (piece, full)
    }
}
