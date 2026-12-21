import Foundation

/// What `TrackRun` steps through the frames of one side of a track: the tracker on the frames as
/// decoded (`FlatFollower`), or on flat views cut from an equirectangular frame (`SphereFollower`).
/// `Follower.java` on Android.
protocol Follower: AnyObject {
    /// `SubjectTracker.nothingToFollow()` on the start frame.
    func nothingToFollow() -> SubjectTracker.Nothing?
    /// Move on to `frame`. Returns whether anything is still followed.
    func step(_ frame: LumaFrame) -> Bool
    /// The row for the frame it is on, shown at `timeUs`.
    func row(timeUs: Int64) -> TrackRow
}

/// The tracker on the frames as decoded, its coordinates the frame's.
final class FlatFollower: Follower {
    private let tracker: SubjectTracker

    init(_ seed: LumaFrame, _ subject: TrackSubject) {
        tracker = SubjectTracker(FlowPyramid(seed), subject)
    }

    func nothingToFollow() -> SubjectTracker.Nothing? { tracker.nothingToFollow() }

    func step(_ frame: LumaFrame) -> Bool { tracker.step(FlowPyramid(frame)) }

    func row(timeUs: Int64) -> TrackRow { TrackRow(tracker, timeUs: timeUs) }
}
