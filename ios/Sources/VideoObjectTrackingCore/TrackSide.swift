import Foundation

/// One side of a track, frame by frame: the `Follower` and, with find-again, the detector's checks
/// while the subject is followed and its search once the subject is lost. Without find-again a
/// side ends at its first `lost` row. `TrackSide.java` is the same on Android.
/// `docs/how-it-works.md` → "Finding a subject again".
final class TrackSide {
    /// A follower on a frame for a box, normalised to the frame.
    typealias Seeder = (LumaFrame, [Float]) -> Follower

    /// Nil for a track without find-again.
    private let find: FindAgain?
    private let seeder: Seeder
    /// Nil while the subject is lost.
    private var follower: Follower?
    private var ended = false
    private var lostUs: Int64 = 0
    /// When the detector last ran on this side, or the start frame's time.
    private var ranUs: Int64
    private var misses = 0

    init(_ follower: Follower, seedUs: Int64, find: FindAgain?, seeder: @escaping Seeder) {
        self.follower = follower
        self.find = find
        self.seeder = seeder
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
        if let follower = follower { return follow(follower, frame) }
        return look(frame)
    }

    private func follow(_ follower: Follower, _ frame: LumaFrame) -> TrackRow {
        let on = follower.step(frame)
        let row = follower.row(timeUs: frame.timeUs)
        if !on { return lose(row) }
        if finding, let find = find, let label = find.label, due(frame.timeUs),
           let found = find.detect(frame, label, near: row.values) {
            if let there = found.first(where: { FindAgain.onBox(FindAgain.box(of: $0), row.values, wraps: find.wraps) }) {
                misses = 0
                let look = find.look(frame, FindAgain.box(of: there))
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
        follower = nil
        if finding {
            lostUs = row.timeUs
            ranUs = row.timeUs
        } else {
            ended = true
        }
        return row
    }

    private func look(_ frame: LumaFrame) -> TrackRow? {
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
            let look = find.look(frame, FindAgain.box(of: detection))
            let score = find.template.score(look)
            if score >= bestScore {
                bestScore = score
                best = (detection, look)
            }
        }
        guard let (detection, look) = best else { return nil }
        let next = seeder(frame, FindAgain.box(of: detection))
        if next.nothingToFollow() != nil { return nil }
        follower = next
        misses = 0
        find.template.add(look)
        // On the sphere the follower gives the row its direction and field of view.
        if find.wraps { return next.row(timeUs: frame.timeUs).recovered(likeness: bestScore) }
        return TrackRow.recovered(timeUs: frame.timeUs, box: FindAgain.box(of: detection), likeness: bestScore)
    }

    /// Whether the detector is due on a frame at `timeUs`, either side of the start frame. Marks it run.
    private func due(_ timeUs: Int64) -> Bool {
        if abs(timeUs - ranUs) < FindAgain.checkUs - FindAgain.checkSlackUs { return false }
        ranUs = timeUs
        return true
    }
}
