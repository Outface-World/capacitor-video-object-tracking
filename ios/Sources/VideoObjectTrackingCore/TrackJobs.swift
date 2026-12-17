import Foundation
import os

/// The tracks the app has asked for, run one at a time off the main thread, and the start-frame
/// check each gets as soon as it is asked for.
///
/// Jobs are held in memory: they end with the process. A track running when the app goes to the
/// background is stopped and put back in the queue, since iOS takes the decoder away there, and
/// starts again from the beginning when the app returns. A stopped or cancelled track never
/// leaves part of a path.
public final class TrackJobs {
    /// Where a job's events go. Called on one serial queue, in the order they happened.
    public struct Events {
        /// `state`: `queued`, `running`, `done`, `failed` or `cancelled`.
        public var progress: (_ id: String, _ state: String, _ progress: Double, _ failure: TrackFailure?) -> Void
        /// `run`: 1 for the job's first run, one more each time it starts again.
        public var rows: (_ id: String, _ run: Int, _ forward: Bool, _ rows: [TrackRow]) -> Void

        public init(progress: @escaping (String, String, Double, TrackFailure?) -> Void,
                    rows: @escaping (String, Int, Bool, [TrackRow]) -> Void) {
            self.progress = progress
            self.rows = rows
        }
    }

    private enum State {
        case queued
        case running
        case done(TrackPath)
        case failed(TrackFailure)
        case cancelled

        var name: String {
            switch self {
            case .queued: return "queued"
            case .running: return "running"
            case .done: return "done"
            case .failed: return "failed"
            case .cancelled: return "cancelled"
            }
        }

        var isWaitingOrRunning: Bool {
            switch self {
            case .queued, .running: return true
            default: return false
            }
        }
    }

    private final class Job {
        let request: TrackRequest
        var state: State = .queued
        var progress = 0.0
        /// Bumped each time it starts or is stopped, so a stopped run's late answer is ignored.
        var generation = 0
        var runs = 0
        var reportedAt = Date.distantPast

        init(_ request: TrackRequest) {
            self.request = request
        }
    }

    /// Seconds between two `running` progress events, at least.
    static let progressEvery = 0.2

    private static let logger = Logger(subsystem: "VideoObjectTracking", category: "jobs")

    private let lock = NSLock()
    private var jobs: [String: Job] = [:]
    private var order: [String] = []
    private var running: String?
    private var inBackground = false
    private let tracks = DispatchQueue(label: "video-object-tracking.tracks", qos: .userInitiated)
    /// The start-frame checks: not behind `tracks`, and one at a time, since each holds a decoder beside the running track's.
    private let checks = DispatchQueue(label: "video-object-tracking.checks", qos: .userInitiated)
    private let delivery = DispatchQueue(label: "video-object-tracking.events", qos: .userInitiated)
    private let open: (TrackRequest) throws -> FrameReader
    private let events: Events

    /// `open`: the frames of a request's video; a file's by default.
    public init(events: Events, open: @escaping (TrackRequest) throws -> FrameReader = { try VideoFrames(url: $0.url) }) {
        self.events = events
        self.open = open
    }

    // MARK: - The API's calls

    /// Queue a track. Returns its job id.
    public func add(_ request: TrackRequest) -> String {
        let id = UUID().uuidString.lowercased()
        lock.lock()
        jobs[id] = Job(request)
        order.append(id)
        lock.unlock()
        send(id, "queued", 0)
        // Before the check is queued: a track that starts at once checks its own start frame.
        pump()
        checks.async { [weak self] in self?.checkStartFrame(id, request) }
        return id
    }

    /// The API's `TrackJob` for `id`.
    public func job(_ id: String) -> [String: Any] {
        lock.lock()
        let job = jobs[id]
        let state = job?.state
        let progress = job?.progress ?? 0
        lock.unlock()
        var result: [String: Any] = ["jobId": id, "state": state?.name ?? "unknown", "progress": 0.0]
        switch state {
        case .running:
            result["progress"] = progress
        case let .done(path):
            result["progress"] = 1.0
            result["path"] = path.json
        case let .failed(failure):
            result["failure"] = failure.json
        default:
            break
        }
        return result
    }

    /// Stop a queued or running track, which leaves it `cancelled`; release one that has ended,
    /// which leaves it `unknown`. Nothing for an id that is not known.
    public func cancel(_ id: String) {
        lock.lock()
        guard let job = jobs[id] else {
            lock.unlock()
            return
        }
        guard job.state.isWaitingOrRunning else {
            jobs[id] = nil
            lock.unlock()
            return
        }
        end(job, id, as: .cancelled)
        lock.unlock()
        send(id, "cancelled", 0)
        pump()
    }

    /// The app went to the background, or came back.
    public func setBackground(_ background: Bool) {
        lock.lock()
        inBackground = background
        var stopped: String?
        if background, let id = running, let job = jobs[id] {
            // Its run sees the generation change and stops; it starts again on return.
            job.state = .queued
            job.progress = 0
            job.generation += 1
            running = nil
            stopped = id
        }
        lock.unlock()
        if let id = stopped { send(id, "queued", 0) }
        if !background { pump() }
    }

    // MARK: - Running

    /// Leave `job` in an end state from outside its run, which sees the generation change and stops. Call with the lock held.
    private func end(_ job: Job, _ id: String, as state: State) {
        job.state = state
        job.progress = 0
        job.generation += 1
        order.removeAll { $0 == id }
        if running == id { running = nil }
    }

    /// Nothing to follow on the start frame is final: the job fails at once, queued or running.
    /// Anything else (the video can't be read, say) is left for the track to find and report. A
    /// job already running checks its own start frame first.
    private func checkStartFrame(_ id: String, _ request: TrackRequest) {
        lock.lock()
        let waiting: Bool
        if case .queued = jobs[id]?.state { waiting = true } else { waiting = false }
        lock.unlock()
        guard waiting else { return }
        let failure: TrackFailure
        do {
            try run(request).check()
            return
        } catch let found as TrackFailure where found.reason == TrackFailure.nothingToFollow {
            failure = found
        } catch {
            return
        }
        lock.lock()
        guard let job = jobs[id], job.state.isWaitingOrRunning else {
            lock.unlock()
            return
        }
        end(job, id, as: .failed(failure))
        lock.unlock()
        Self.log(id, failure)
        send(id, "failed", 0, failure)
        pump()
    }

    private func run(_ request: TrackRequest) -> TrackRun {
        TrackRun(open: { [open] in try open(request) }, subject: request.subject, seedUs: request.startTimeUs,
                 startUs: request.rangeStartUs, endUs: request.rangeEndUs)
    }

    /// Start the next queued track, if none is running and the app is in the foreground.
    private func pump() {
        lock.lock()
        guard running == nil, !inBackground,
              let id = order.first(where: { if case .queued = jobs[$0]?.state { return true } else { return false } }),
              let job = jobs[id] else {
            lock.unlock()
            return
        }
        running = id
        job.state = .running
        job.progress = 0
        job.generation += 1
        job.runs += 1
        job.reportedAt = Date()
        let generation = job.generation
        let runNumber = job.runs
        let request = job.request
        lock.unlock()
        send(id, "running", 0)

        tracks.async { [weak self] in
            guard let self = self else { return }
            var listener = TrackRun.Listener()
            listener.stopped = { [weak self] in self?.isStale(id, generation) ?? true }
            listener.progress = { [weak self] in self?.setProgress(id, generation, $0) }
            if request.stream {
                listener.rows = { [weak self] forward, rows in
                    self?.deliver(id, generation) { $0.rows(id, runNumber, forward, rows) }
                }
            }
            let outcome: State?
            do {
                outcome = .done(try self.run(request).run(listener))
            } catch is TrackStopped {
                outcome = nil
            } catch let failure as TrackFailure {
                outcome = .failed(failure)
            } catch {
                outcome = .failed(TrackFailure(reason: TrackFailure.failed, message: error.localizedDescription))
            }
            self.finish(id, generation, outcome)
        }
    }

    private func isStale(_ id: String, _ generation: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard let job = jobs[id] else { return true }
        return job.generation != generation || inBackground
    }

    private func setProgress(_ id: String, _ generation: Int, _ value: Double) {
        lock.lock()
        guard let job = jobs[id], job.generation == generation else {
            lock.unlock()
            return
        }
        job.progress = max(0, min(1, value))
        let progress = job.progress
        let now = Date()
        let due = now.timeIntervalSince(job.reportedAt) >= Self.progressEvery
        if due { job.reportedAt = now }
        lock.unlock()
        if due { deliver(id, generation) { $0.progress(id, "running", progress, nil) } }
    }

    private func finish(_ id: String, _ generation: Int, _ outcome: State?) {
        lock.lock()
        // A run that was stopped (cancelled, failed by the check, or put back in the queue) leaves the job as it is.
        guard let job = jobs[id], job.generation == generation else {
            lock.unlock()
            return
        }
        let state = outcome ?? .queued
        job.state = state
        job.progress = 0
        if outcome != nil { order.removeAll { $0 == id } }
        if running == id { running = nil }
        lock.unlock()
        switch state {
        case .done:
            send(id, "done", 1)
        case let .failed(failure):
            Self.log(id, failure)
            send(id, "failed", 0, failure)
        default:
            send(id, "queued", 0)
        }
        pump()
    }

    // MARK: - Events

    private func send(_ id: String, _ state: String, _ progress: Double, _ failure: TrackFailure? = nil) {
        delivery.async { [events] in events.progress(id, state, progress, failure) }
    }

    /// An event of one run: dropped if that run has been stopped by the time it is delivered.
    private func deliver(_ id: String, _ generation: Int, _ event: @escaping (Events) -> Void) {
        delivery.async { [weak self] in
            guard let self = self else { return }
            self.lock.lock()
            let current = self.jobs[id]?.generation == generation
            self.lock.unlock()
            if current { event(self.events) }
        }
    }

    private static func log(_ id: String, _ failure: TrackFailure) {
        let point = failure.point.map { " (point \($0))" } ?? ""
        logger.error("track \(id, privacy: .public) failed: \(failure.reason, privacy: .public)\(point, privacy: .public): \(failure.message)")
    }
}
