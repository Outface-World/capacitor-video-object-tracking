import CoreML
import CryptoKit
import Foundation
#if canImport(Metal)
import Metal
#endif

/// A Core ML model, run on one float input and one float output.
final class CoreMLRunner: ModelRunner {
    let model: MLModel
    let inputs: [Tensor]
    let outputs: [Tensor]
    private let inputName: String
    private let outputName: String
    private let inputArray: MLMultiArray?

    init(_ model: MLModel) {
        self.model = model
        let description = model.modelDescription
        let inputNames = description.inputDescriptionsByName.keys.sorted()
        let outputNames = description.outputDescriptionsByName.keys.sorted()
        inputs = inputNames.compactMap { description.inputDescriptionsByName[$0].map(Self.tensor) }
        outputs = outputNames.compactMap { description.outputDescriptionsByName[$0].map(Self.tensor) }
        inputName = inputNames.first ?? ""
        outputName = outputNames.first ?? ""
        if let constraint = description.inputDescriptionsByName[inputName]?.multiArrayConstraint,
           constraint.dataType == .float32 {
            inputArray = try? MLMultiArray(shape: constraint.shape, dataType: .float32)
        } else {
            inputArray = nil
        }
    }

    /// A feature as a tensor. An output whose shape the model does not declare reads as `[]`, and
    /// is read from a run instead.
    static func tensor(_ feature: MLFeatureDescription) -> Tensor {
        if let array = feature.multiArrayConstraint {
            return Tensor(type: name(array.dataType), shape: array.shape.map(\.intValue))
        }
        if let image = feature.imageConstraint {
            return Tensor(type: "image", shape: [1, image.pixelsHigh, image.pixelsWide])
        }
        return Tensor(type: "\(feature.type)", shape: [])
    }

    static func name(_ type: MLMultiArrayDataType) -> String {
        switch type {
        case .float32: return "float32"
        case .double: return "float64"
        case .int32: return "int32"
        default:
            if #available(iOS 16, macOS 13, *), type == .float16 { return "float16" }
            return "other"
        }
    }

    func run(_ input: [Float], _ output: inout [Float]) throws {
        guard let array = inputArray else { throw Refusal(code: "failed", message: "The model's input is not float32") }
        // Made by `init` with no padding, so its floats are contiguous.
        let count = min(input.count, array.count)
        input.withUnsafeBufferPointer { source in
            if let base = source.baseAddress { memcpy(array.dataPointer, base, count * 4) }
        }
        let features = try MLDictionaryFeatureProvider(dictionary: [inputName: MLFeatureValue(multiArray: array)])
        let result = try model.prediction(from: features)
        guard let out = result.featureValue(for: outputName)?.multiArrayValue else {
            throw Refusal(code: "failed", message: "The model gave no output \(outputName)")
        }
        try Self.copy(out, into: &output)
    }

    /// The output as it came from a run, for a model that does not declare its output's shape.
    func ranOutput() throws -> Tensor {
        guard let array = inputArray else { return outputs.first ?? Tensor(type: "none", shape: []) }
        let features = try MLDictionaryFeatureProvider(dictionary: [inputName: MLFeatureValue(multiArray: array)])
        guard let out = try model.prediction(from: features).featureValue(for: outputName)?.multiArrayValue else {
            return Tensor(type: "none", shape: [])
        }
        return Tensor(type: Self.name(out.dataType), shape: out.shape.map(\.intValue))
    }

    /// Copies a float32 array row by row, following its strides, which Core ML may pad.
    static func copy(_ array: MLMultiArray, into output: inout [Float]) throws {
        guard array.dataType == .float32 else { throw Refusal(code: "failed", message: "The model's output is not float32") }
        let shape = array.shape.map(\.intValue)
        let strides = array.strides.map(\.intValue)
        guard shape.count == 3, shape[0] * shape[1] * shape[2] == output.count else {
            throw Refusal(code: "failed", message: "The model's output has the shape \(shape)")
        }
        let source = array.dataPointer.assumingMemoryBound(to: Float.self)
        output.withUnsafeMutableBufferPointer { target in
            guard let start = target.baseAddress else { return }
            var at = 0
            for row in 0..<shape[1] {
                let base = row * strides[1]
                if strides[2] == 1 {
                    memcpy(start + at, source + base, shape[2] * 4)
                    at += shape[2]
                } else {
                    for column in 0..<shape[2] {
                        target[at] = source[base + column * strides[2]]
                        at += 1
                    }
                }
            }
        }
    }
}

/// The models the app has loaded, each with a queue its calls run on one at a time.
/// `Models.java` on Android. `docs/how-it-works.md` → "Models".
public final class Models {
    public final class Loaded {
        public let id: String
        public let description: ModelDescription
        let layout: YoloxLayout
        let runner: ModelRunner
        public let runsOn: [String]
        /// Calls on the model run here, one at a time, in the order made.
        public let queue: DispatchQueue
        var input: [Float]
        var output: [Float]

        init(id: String, description: ModelDescription, layout: YoloxLayout, runner: ModelRunner, runsOn: [String]) {
            self.id = id
            self.description = description
            self.layout = layout
            self.runner = runner
            self.runsOn = runsOn
            queue = DispatchQueue(label: "video-object-tracking.model.\(id)", qos: .userInitiated)
            input = [Float](repeating: 0, count: 3 * layout.width * layout.height)
            output = [Float](repeating: 0, count: layout.anchors * (YoloxLayout.head + layout.labels))
        }

        /// The API's `LoadedModel`.
        public var json: [String: Any] {
            ["modelId": id, "description": description.json, "runsOn": runsOn]
        }
    }

    /// The metadata entry the plugin reads its description from.
    public static let entry = "detector"
    static let allowed = ["neural-engine", "gpu", "cpu"]

    private let lock = NSLock()
    private var loaded: [String: Loaded] = [:]
    private let caches: URL

    /// `caches`: where compiled `.mlpackage` folders are kept between launches.
    public init(caches: URL) {
        self.caches = caches
    }

    public func get(_ id: String) -> Loaded? {
        lock.lock()
        defer { lock.unlock() }
        return loaded[id]
    }

    @discardableResult
    public func remove(_ id: String) -> Loaded? {
        lock.lock()
        defer { lock.unlock() }
        return loaded.removeValue(forKey: id)
    }

    /// Load the model `request` names. Slow: run it off the main thread.
    public func load(_ request: LoadRequest, bundle: URL) throws -> Loaded {
        let url: URL
        switch request.location {
        case let .file(path): url = URL(fileURLWithPath: path)
        case let .bundle(path): url = bundle.appendingPathComponent(path)
        }
        var folder: ObjCBool = false
        guard FileManager.default.fileExists(atPath: url.path, isDirectory: &folder) else {
            throw Refusal(code: "no-file", message: "No file at \(url.path)")
        }
        let kind = url.pathExtension.lowercased()
        guard folder.boolValue, kind == "mlpackage" || kind == "mlmodelc" else {
            throw Refusal(code: "not-a-model", message: "A Core ML model is a .mlpackage or .mlmodelc folder")
        }
        let compiled = kind == "mlmodelc" ? url : try compile(url)
        let configuration = MLModelConfiguration()
        configuration.computeUnits = .all
        let model: MLModel
        do {
            model = try MLModel(contentsOf: compiled, configuration: configuration)
        } catch {
            throw Refusal(code: kind == "mlmodelc" ? "not-a-model" : "load-failed",
                          message: "Core ML could not load the model: \(error.localizedDescription)")
        }
        let metadata = (model.modelDescription.metadata[.creatorDefinedKey] as? [String: String])?[Self.entry]
        let description = try ModelDescription.resolve(metadata: ModelDescription.metadata(metadata), given: request.given)
        let runner = CoreMLRunner(model)
        var outputs = runner.outputs
        if outputs.count == 1, outputs[0].shape.isEmpty || outputs[0].shape.contains(where: { $0 <= 0 }) {
            outputs = [(try? runner.ranOutput()) ?? outputs[0]]
        }
        let layout = try YoloxLayout.check(description, inputs: runner.inputs, outputs: outputs)
        let entry = Loaded(id: UUID().uuidString.lowercased(), description: description, layout: layout, runner: runner,
                           runsOn: Self.runsOn(compiled, configuration))
        do {
            try runner.run(entry.input, &entry.output)
        } catch {
            throw Refusal(code: "load-failed", message: "The model does not run: \(error.localizedDescription)")
        }
        lock.lock()
        loaded[entry.id] = entry
        lock.unlock()
        return entry
    }

    /// A `.mlpackage` compiled once and kept, by its path and the time it last changed. The copy
    /// kept for an earlier version at the same path is removed.
    private func compile(_ url: URL) throws -> URL {
        let manifest = url.appendingPathComponent("Manifest.json")
        let changed = (try? FileManager.default.attributesOfItem(atPath: manifest.path)[.modificationDate] as? Date)?
            .timeIntervalSince1970 ?? 0
        let path = SHA256.hash(data: Data(url.standardizedFileURL.path.utf8)).map { String(format: "%02x", $0) }.joined()
        let kept = caches.appendingPathComponent("\(path)-\(Int64((changed * 1000).rounded())).mlmodelc")
        if FileManager.default.fileExists(atPath: kept.path) { return kept }
        let made: URL
        do {
            made = try MLModel.compileModel(at: url)
        } catch {
            throw Refusal(code: "not-a-model", message: "Core ML could not compile the model: \(error.localizedDescription)")
        }
        try? FileManager.default.createDirectory(at: caches, withIntermediateDirectories: true)
        do {
            try FileManager.default.moveItem(at: made, to: kept)
        } catch {
            // Another load of the same package kept its copy first, or the cache cannot be written.
            return FileManager.default.fileExists(atPath: kept.path) ? kept : made
        }
        // A model still loaded from an earlier copy keeps running: Core ML has read it already.
        let copies = (try? FileManager.default.contentsOfDirectory(atPath: caches.path)) ?? []
        for name in copies where name.hasPrefix("\(path)-") && name != kept.lastPathComponent {
            try? FileManager.default.removeItem(at: caches.appendingPathComponent(name))
        }
        return kept
    }

    /// What runs the model: the accelerators the compute plan prefers for its operations, where
    /// the system reports them, else the ones the plugin allows.
    static func runsOn(_ compiled: URL, _ configuration: MLModelConfiguration) -> [String] {
        if #available(iOS 17.4, macOS 14.4, *) {
            let done = DispatchSemaphore(value: 0)
            var found: Set<String> = []
            Task.detached {
                defer { done.signal() }
                if let plan = try? await MLComputePlan.load(contentsOf: compiled, configuration: configuration) {
                    found = preferred(plan)
                }
            }
            done.wait()
            if !found.isEmpty { return allowed.filter(found.contains) }
        }
        return allowed
    }

    /// The accelerators the plan prefers for any of the model's operations or layers.
    @available(iOS 17.4, macOS 14.4, *)
    private static func preferred(_ plan: MLComputePlan) -> Set<String> {
        var found: Set<String> = []
        switch plan.modelStructure {
        case let .program(program):
            for operation in program.functions.values.flatMap(\.block.operations) {
                if let device = plan.deviceUsage(for: operation)?.preferred { found.insert(name(device)) }
            }
        case let .neuralNetwork(network):
            for layer in network.layers {
                if let device = plan.deviceUsage(for: layer)?.preferred { found.insert(name(device)) }
            }
        default:
            break
        }
        return found
    }

    @available(iOS 17, macOS 14, *)
    static func name(_ device: MLComputeDevice) -> String {
        switch device {
        case .neuralEngine: return "neural-engine"
        case .gpu: return "gpu"
        case .cpu: return "cpu"
        @unknown default: return "cpu"
        }
    }

    /// One frame of `request`'s video through the model. Run it on the model's queue.
    public func detect(_ model: Loaded, _ request: DetectRequest) throws -> [String: Any] {
        if request.sphere { return try detectOnSphere(model, request) }
        let frame = try ColorFrames.fill(url: request.url, timeUs: request.timeUs, layout: model.layout, out: &model.input)
        try model.runner.run(model.input, &model.output)
        let found = YoloxDecoder.decode(model.output, layout: model.layout, labels: model.description.labels,
                                        frameWidth: frame.width, frameHeight: frame.height,
                                        YoloxDecoder.Options(keep: request.keep, minConfidence: request.minConfidence,
                                                             maxResults: request.maxResults))
        return ["timeMs": Double(frame.timeUs) / 1000, "detections": found.map(\.json)]
    }

    /// The model as a track's detector: each run takes its turn on the model's queue with
    /// `detect()`'s. The detector holds the model, so a track keeps it after `remove`.
    /// For `sphere`, an equirectangular video, the model runs on each of `SphereDetect.views`, or on
    /// `SphereDetect.near` round the box it is asked to look round.
    static func detector(_ model: Loaded, sphere: Bool = false) -> FindAgain.Detector {
        if !sphere { return { frame, label, _ in try model.queue.sync { try detect(model, frame, label: label) } } }
        return { frame, label, near in
            let layout = model.layout
            let views = near.map { [SphereDetect.near($0, width: layout.width, height: layout.height)] }
                ?? SphereDetect.views(width: layout.width, height: layout.height)
            return try model.queue.sync { try detectOnSphere(model, frame, label: label, views: views) }
        }
    }

    /// One tracking frame through `model`: the detections of `label`, or of every label for nil.
    /// Run it on the model's queue.
    static func detect(_ model: Loaded, _ frame: LumaFrame, label: String?) throws -> [Detection] {
        Letterbox.fill(frame, width: model.layout.width, height: model.layout.height,
                       channelsFirst: model.layout.channelsFirst, out: &model.input)
        try model.runner.run(model.input, &model.output)
        let labels = model.description.labels
        return YoloxDecoder.decode(model.output, layout: model.layout, labels: labels, frameWidth: frame.width,
                                   frameHeight: frame.height,
                                   YoloxDecoder.Options(keep: label.map { only in labels.map { $0 == only } },
                                                        minConfidence: FindAgain.minConfidence,
                                                        maxResults: YoloxDecoder.defaultMaxResults))
    }

    /// `detect()` on an equirectangular frame: the model runs on each of `SphereDetect.views`.
    private func detectOnSphere(_ model: Loaded, _ request: DetectRequest) throws -> [String: Any] {
        let layout = model.layout
        let options = YoloxDecoder.Options(keep: request.keep, minConfidence: request.minConfidence, maxResults: Int(Int32.max))
        var found: [SphereDetect.Found] = []
        let used = try ColorFrames.shown(url: request.url, timeUs: request.timeUs, size: { shownW, shownH in
            let height = min(shownH, SphereDetect.frameHeight)
            // Even, for the decoder.
            return (max(2, Int((Double(shownW) * Double(height) / Double(shownH) / 2).rounded()) * 2), height)
        }, body: { frame in
            found = try SphereDetect.detect(SphereDetect.views(width: layout.width, height: layout.height),
                                            maxResults: request.maxResults) { view in
                Letterbox.fillView(frame, view: view, channelsFirst: layout.channelsFirst, out: &model.input)
                try model.runner.run(model.input, &model.output)
                return YoloxDecoder.decode(model.output, layout: layout, labels: model.description.labels,
                                           frameWidth: view.width, frameHeight: view.height, options)
            }
        })
        return ["timeMs": Double(used.timeUs) / 1000, "detections": found.map(\.json)]
    }

    /// The model alone on generated input. Run it on the model's queue.
    public func benchmark(_ model: Loaded) throws -> [String: Any] {
        let result = try Benchmark.run(model.runner, input: &model.input, output: &model.output)
        return ["medianMs": (result.medianMs * 100).rounded() / 100, "runs": result.runs, "warmUpRuns": result.warmUpRuns,
                "runsOn": model.runsOn]
    }
}

/// What the device is and which accelerators it has. `DeviceInfo.java` on Android.
public enum DeviceInfo {
    public static func json(osVersion: String) -> [String: Any] {
        ["platform": "ios", "model": modelIdentifier(), "memoryBytes": Double(ProcessInfo.processInfo.physicalMemory),
         "osVersion": osVersion, "accelerators": accelerators().map { ["accelerator": $0.0, "state": $0.1] }]
    }

    /// The model identifier (`iPhone16,2`); on a simulator, the one it stands in for.
    static func modelIdentifier() -> String {
        if let simulated = ProcessInfo.processInfo.environment["SIMULATOR_MODEL_IDENTIFIER"] { return simulated }
        var system = utsname()
        uname(&system)
        return withUnsafeBytes(of: &system.machine) { bytes in
            String(bytes: bytes.prefix { $0 != 0 }, encoding: .utf8) ?? ""
        }
    }

    static func accelerators() -> [(String, String)] {
        if #available(iOS 17, macOS 14, *) {
            let devices = Set(MLComputeDevice.allComputeDevices.map(Models.name))
            return Models.allowed.map { ($0, devices.contains($0) ? "available" : "not-available") }
        }
        #if canImport(Metal)
        let gpu = MTLCreateSystemDefaultDevice() != nil ? "available" : "not-available"
        #else
        let gpu = "unknown"
        #endif
        return [("neural-engine", "unknown"), ("gpu", gpu), ("cpu", "available")]
    }
}
