import Capacitor
import Foundation
import UIKit
// One module under CocoaPods, two under Swift Package Manager.
#if canImport(VideoObjectTrackingCore)
import VideoObjectTrackingCore
#endif

/// The plugin's iOS side: start a track, read its job, cancel it, and pass its progress and rows
/// on as events. `src/definitions.ts` is the API; `TrackJobs` holds and runs the jobs.
@objc(VideoObjectTrackingPlugin)
public class VideoObjectTrackingPlugin: CAPPlugin, CAPBridgedPlugin {
    public let identifier = "VideoObjectTrackingPlugin"
    public let jsName = "VideoObjectTracking"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "isAvailable", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "track", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "getJob", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "cancel", returnType: CAPPluginReturnPromise)
    ]

    private lazy var jobs = TrackJobs(events: TrackJobs.Events(
        progress: { [weak self] id, state, progress, failure in
            var event: [String: Any] = ["jobId": id, "state": state, "progress": progress]
            if let failure = failure { event["failure"] = failure.json }
            self?.notifyListeners("trackProgress", data: event)
        },
        rows: { [weak self] id, run, forward, rows in
            self?.notifyListeners("trackRows", data: [
                "jobId": id,
                "run": run,
                "direction": forward ? "forward" : "backward",
                "rows": rows.map(\.json),
                "reachedMs": Double(rows.last?.timeUs ?? 0) / 1000
            ])
        }))

    private var observers: [NSObjectProtocol] = []

    override public func load() {
        let center = NotificationCenter.default
        observers = [
            center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil) { [weak self] _ in
                self?.jobs.setBackground(true)
            },
            center.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: nil) { [weak self] _ in
                self?.jobs.setBackground(false)
            }
        ]
    }

    deinit {
        observers.forEach(NotificationCenter.default.removeObserver)
    }

    @objc func isAvailable(_ call: CAPPluginCall) {
        call.resolve(["available": true])
    }

    @objc func track(_ call: CAPPluginCall) {
        var options: [String: Any] = [:]
        for (key, value) in call.options ?? [:] {
            if let key = key as? String { options[key] = value }
        }
        do {
            let request = try TrackRequest(options) { VideoFrames.durationMs(TrackRequest.fileURL($0)) }
            call.resolve(["jobId": jobs.add(request)])
        } catch let refusal as TrackRefusal {
            call.reject(refusal.message, refusal.code)
        } catch {
            call.reject("The track could not be started: \(error.localizedDescription)")
        }
    }

    @objc func getJob(_ call: CAPPluginCall) {
        guard let id = call.getString("jobId") else {
            call.reject("jobId is required", "invalid-options")
            return
        }
        call.resolve(jobs.job(id))
    }

    @objc func cancel(_ call: CAPPluginCall) {
        guard let id = call.getString("jobId") else {
            call.reject("jobId is required", "invalid-options")
            return
        }
        jobs.cancel(id)
        call.resolve()
    }
}
