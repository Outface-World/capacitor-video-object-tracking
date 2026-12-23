import Capacitor
import Foundation
import UIKit
// One module under CocoaPods, two under Swift Package Manager.
#if canImport(VideoObjectTrackingCore)
import VideoObjectTrackingCore
#endif

/// The plugin's iOS side: start a track, read its job, cancel it, and pass its progress and rows
/// on as events; load models, detect on a frame, and report the device. `src/definitions.ts` is
/// the API; `TrackJobs` holds and runs the jobs, `Models` the models.
@objc(VideoObjectTrackingPlugin)
public class VideoObjectTrackingPlugin: CAPPlugin, CAPBridgedPlugin {
    public let identifier = "VideoObjectTrackingPlugin"
    public let jsName = "VideoObjectTracking"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "isAvailable", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "track", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "getJob", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "cancel", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "loadModel", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "unloadModel", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "detect", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "deviceInfo", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "benchmark", returnType: CAPPluginReturnPromise)
    ]

    private lazy var jobs = TrackJobs(events: TrackJobs.Events(
        progress: { [weak self] id, state, progress, failure, findAgain in
            var event: [String: Any] = ["jobId": id, "state": state, "progress": progress]
            if let failure = failure { event["failure"] = failure.json }
            if let findAgain = findAgain { event["findAgain"] = findAgain }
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

    private let models = Models(caches: FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("video-object-tracking/models"))
    /// Loads compile and open models: off the main thread, several at once.
    private let loads = DispatchQueue(label: "video-object-tracking.loads", qos: .userInitiated, attributes: .concurrent)
    private let backgroundLock = NSLock()
    /// Bumped each time the app goes to the background, so a call can tell it was interrupted.
    private var backgroundCount = 0

    private var observers: [NSObjectProtocol] = []

    override public func load() {
        let center = NotificationCenter.default
        observers = [
            center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil) { [weak self] _ in
                self?.jobs.setBackground(true)
                self?.noteBackground()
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

    private func options(_ call: CAPPluginCall) -> [String: Any] {
        var options: [String: Any] = [:]
        for (key, value) in call.options ?? [:] {
            if let key = key as? String { options[key] = value }
        }
        return options
    }

    private func noteBackground() {
        backgroundLock.lock()
        backgroundCount += 1
        backgroundLock.unlock()
    }

    private var backgrounds: Int {
        backgroundLock.lock()
        defer { backgroundLock.unlock() }
        return backgroundCount
    }

    @objc func track(_ call: CAPPluginCall) {
        let options = options(call)
        do {
            let request = try TrackRequest(options, models: { [models] in models.get($0) != nil },
                                           durationMs: { VideoFrames.durationMs(TrackRequest.fileURL($0)) },
                                           shownSize: { VideoFrames.shownSize(TrackRequest.fileURL($0)) })
            var model: Models.Loaded?
            if let id = request.findAgainModelId {
                // Unloaded since the request was checked.
                guard let held = models.get(id) else { throw Refusal(code: "unknown-model", message: "No model \(id) is loaded") }
                model = held
            }
            call.resolve(["jobId": jobs.add(request, model: model)])
        } catch let refusal as Refusal {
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

    @objc func loadModel(_ call: CAPPluginCall) {
        let request: LoadRequest
        do {
            request = try LoadRequest(options(call))
        } catch let refusal as Refusal {
            call.reject(refusal.message, refusal.code)
            return
        } catch {
            call.reject(error.localizedDescription, "invalid-options")
            return
        }
        loads.async { [models] in
            do {
                call.resolve(try models.load(request, bundle: Bundle.main.bundleURL).json)
            } catch let refusal as Refusal {
                call.reject(refusal.message, refusal.code)
            } catch {
                call.reject("The model could not be loaded: \(error.localizedDescription)", "load-failed")
            }
        }
    }

    @objc func unloadModel(_ call: CAPPluginCall) {
        guard let id = call.getString("modelId"), !id.isEmpty else {
            call.reject("modelId is required", "invalid-options")
            return
        }
        guard let model = models.remove(id) else {
            call.reject("No model \(id) is loaded", "unknown-model")
            return
        }
        // Calls already queued on the model finish first. A track that finds again with it holds it until the track ends.
        model.queue.async { call.resolve() }
    }

    @objc func detect(_ call: CAPPluginCall) {
        let request: DetectRequest
        let model: Models.Loaded?
        do {
            let options = options(call)
            let held = (options["modelId"] as? String).flatMap(models.get)
            request = try DetectRequest(options, labels: { _ in held?.description.labels },
                                        durationMs: { VideoFrames.durationMs(TrackRequest.fileURL($0)) },
                                        shownSize: { VideoFrames.shownSize(TrackRequest.fileURL($0)) })
            model = held
        } catch let refusal as Refusal {
            call.reject(refusal.message, refusal.code)
            return
        } catch {
            call.reject(error.localizedDescription, "failed")
            return
        }
        guard let model = model else { return }
        run(call, on: model, "detect()") { [models] in try models.detect(model, request) }
    }

    @objc func deviceInfo(_ call: CAPPluginCall) {
        call.resolve(DeviceInfo.json(osVersion: UIDevice.current.systemVersion))
    }

    @objc func benchmark(_ call: CAPPluginCall) {
        guard let id = call.getString("modelId"), !id.isEmpty else {
            call.reject("modelId is required", "invalid-options")
            return
        }
        guard let model = models.get(id) else {
            call.reject("No model \(id) is loaded", "unknown-model")
            return
        }
        run(call, on: model, "benchmark()") { [models] in try models.benchmark(model) }
    }

    /// Run `body` on the model's queue. A failure while the app went to the background is `interrupted`.
    private func run(_ call: CAPPluginCall, on model: Models.Loaded, _ name: String, _ body: @escaping () throws -> [String: Any]) {
        model.queue.async { [weak self] in
            let before = self?.backgrounds ?? 0
            do {
                call.resolve(try body())
            } catch {
                if (self?.backgrounds ?? 0) != before {
                    call.reject("The app went to the background during \(name): call again", "interrupted")
                } else if let unreadable = error as? Unreadable {
                    call.reject("The device cannot read this file as video: \(unreadable.message)", "unreadable-video")
                } else if let refusal = error as? Refusal {
                    call.reject(refusal.message, refusal.code)
                } else {
                    call.reject("\(name) failed: \(error.localizedDescription)", "failed")
                }
            }
        }
    }
}
