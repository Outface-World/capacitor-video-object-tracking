import Foundation

/// One side of a track, frame by frame: the tracker and, with find-again, the detector's checks
/// while the subject is followed and its search once the subject is lost. Without find-again a
/// side ends at its first `lost` row. `Follower.java` is the same on Android.
/// `docs/how-it-works.md` → "Finding a subject again".
final class Follower {
    /// Nil for a track without find-again.
    private let find: FindAgain?
    /// Nil while the subject is lost.
    private var tracker: SubjectTracker?
    private var ended = false
    private var lostUs: Int64 = 0
    /// When the detector last ran on this side, or the start frame's time.
    private var ranUs: Int64
    private var misses = 0

    init(_ tracker: SubjectTracker, seedUs: Int64, find: FindAgain?) {
        self.tracker = tracker
        self.find = find
        ranUs = seedUs
    }

    /// Whether frames further on this side are still wanted.
    var goesOn: Bool { !ended }

    private var finding: Bool {
        guard let find = find else { return false }
        return find.on && find.label != nil
    }

    /// The row for `frame`, or nil for a frame inside a gap or past the side's end.
    func step(_ frame: LumaFrame) -> TrackRow? {
        if ended { return nil }
        let pyramid = FlowPyramid(frame)
        if let tracker = tracker { return follow(tracker, frame, pyramid) }
        return look(frame, pyramid)
    }

    private func follow(_ tracker: SubjectTracker, _ frame: LumaFrame, _ pyramid: FlowPyramid) -> TrackRow {
        let on = tracker.step(pyramid)
        let row = TrackRow(tracker, timeUs: frame.timeUs)
        if !on { return lose(row) }
        if finding, let find = find, let label = find.label, due(frame.timeUs), let found = find.detect(frame, label) {
            if let there = found.first(where: { FindAgain.onBox(FindAgain.box(of: $0), row.values) }) {
                misses = 0
                let look = Appearance.of(frame, FindAgain.box(of: there))
                if find.template.score(look) >= find.threshold { find.template.add(look) }
            } else {
                misses += 1
                if misses >= FindAgain.misses { return lose(TrackRow.lost(timeUs: frame.timeUs)) }
            }
        }
        return row
    }

    /// The subject is lost on `row`'s frame: look for it from here, or end the side.
    private func lose(_ row: TrackRow) -> TrackRow {
        tracker = nil
        if finding {
            lostUs = row.timeUs
            ranUs = row.timeUs
        } else {
            ended = true
        }
        return row
    }

    private func look(_ frame: LumaFrame, _ pyramid: FlowPyramid) -> TrackRow? {
        guard finding, let find = find, let label = find.label, abs(frame.timeUs - lostUs) <= find.maxGapUs else {
            ended = true
            return nil
        }
        if !due(frame.timeUs) { return nil }
        guard let found = find.detect(frame, label) else {
            if !finding { ended = true }
            return nil
        }
        var best: (detection: Detection, look: [Float])?
        var bestScore = find.threshold
        for detection in found where detection.label == label {
            let look = Appearance.of(frame, FindAgain.box(of: detection))
            let score = find.template.score(look)
            if score >= bestScore {
                bestScore = score
                best = (detection, look)
            }
        }
        guard let (detection, look) = best else { return nil }
        let next = SubjectTracker(pyramid, .box(x: detection.x, y: detection.y, width: detection.width, height: detection.height))
        if next.nothingToFollow() != nil { return nil }
        tracker = next
        misses = 0
        find.template.add(look)
        return TrackRow.recovered(timeUs: frame.timeUs, box: FindAgain.box(of: detection), likeness: bestScore)
    }

    /// Whether the detector is due on a frame at `timeUs`, either side of the start frame. Marks it run.
    private func due(_ timeUs: Int64) -> Bool {
        if abs(timeUs - ranUs) < FindAgain.checkUs - FindAgain.checkSlackUs { return false }
        ranUs = timeUs
        return true
    }
}
