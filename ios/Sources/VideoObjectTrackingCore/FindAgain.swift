import Foundation

/// Finding a lost subject again with a detector, for one track: the settings, the subject's label
/// and look, which both sides share, and whether it is still on. `TrackSide` uses it on each side.
/// `FindAgain.java` is the same on Android. `docs/how-it-works.md` → "Finding a subject again".
final class FindAgain {
    static let defaultThreshold: Float = 0.7
    /// Video between two runs of the detector on one side, while the subject is followed and while it is lost.
    static let checkUs: Int64 = 200_000
    /// A sampled frame this close to being due counts as due: frames land a little either side of 30 a second.
    static let checkSlackUs: Int64 = 10_000
    /// Runs in a row that find no detection of the label on the box, after which the subject is lost.
    static let misses = 2
    /// A drawn box takes the label of the detection that overlaps it most, by at least this intersection over union.
    static let labelIoU: Float = 0.3
    /// Detections less confident than this are not looked at.
    static let minConfidence = YoloxDecoder.defaultMinConfidence

    static let offNoDetection = "no-detection-under-box"
    static let offModel = "model-unavailable"
    static let offDetector = "detector-failed"

    /// Runs the model on a frame: the detections, boxes as fractions of it, of the label only, or
    /// of every label for nil. `Models.detector` on a device, scripted in the tests.
    typealias Detector = (_ frame: LumaFrame, _ label: String?) throws -> [Detection]

    struct Listener {
        var stopped: () -> Bool = { false }
        /// The label of a drawn box, once the start frame's detections give it.
        var label: (String) -> Void = { _ in }
        /// Find-again is off for the rest of the track.
        var off: (_ reason: String, _ message: String) -> Void = { _, _ in }
    }

    let detector: Detector
    let threshold: Float
    /// `Int64.max` for no limit.
    let maxGapUs: Int64
    var template = Appearance.Template()
    private let listener: Listener
    /// Nil until the start frame gives it, for a drawn box.
    private(set) var label: String?
    private var offReason: String?

    init(detector: @escaping Detector, label: String?, threshold: Float, maxGapUs: Int64, listener: Listener) {
        self.detector = detector
        self.label = label
        self.threshold = threshold
        self.maxGapUs = maxGapUs
        self.listener = listener
    }

    var on: Bool { offReason == nil }

    /// Off for the rest of the track.
    func off(_ reason: String, _ message: String) {
        guard offReason == nil else { return }
        offReason = reason
        listener.off(reason, message)
    }

    /// On the start frame: the label, for a drawn box, and the subject's first look, from the
    /// detection under the box or from the detection the track started with. A detection whose
    /// label this model does not find there, such as one from another model, turns find-again off.
    func start(_ seed: LumaFrame, _ box: [Float]) {
        var subject = box
        if let label {
            guard let found = detect(seed, label) else { return }
            guard Self.under(found, box) != nil else {
                off(Self.offNoDetection, "The model finds no \(label) on the start frame under the detection's box")
                return
            }
        } else {
            guard let found = detect(seed, nil) else { return }
            guard let under = Self.under(found, box) else {
                off(Self.offNoDetection, "No detection on the start frame overlaps the box enough to take its label")
                return
            }
            label = under.label
            listener.label(under.label)
            subject = Self.box(of: under)
        }
        template.add(Appearance.of(seed, subject))
    }

    /// The detection that overlaps `box` most, at `labelIoU` or more; nil if none does.
    static func under(_ found: [Detection], _ box: [Float]) -> Detection? {
        var best: Detection?
        var most = labelIoU
        for detection in found {
            let overlap = iou(Self.box(of: detection), box)
            if overlap >= most {
                most = overlap
                best = detection
            }
        }
        return best
    }

    /// The detections in `frame`, or nil where the run failed, which turns find-again off.
    func detect(_ frame: LumaFrame, _ only: String?) -> [Detection]? {
        do {
            return try detector(frame, only)
        } catch {
            let detail = (error as? Refusal)?.message ?? error.localizedDescription
            if !listener.stopped() { off(Self.offDetector, "The detector failed: \(detail)") }
            return nil
        }
    }

    static func box(of detection: Detection) -> [Float] {
        [detection.x, detection.y, detection.width, detection.height]
    }

    static func iou(_ a: [Float], _ b: [Float]) -> Float {
        let w = min(a[0] + a[2], b[0] + b[2]) - max(a[0], b[0])
        let h = min(a[1] + a[3], b[1] + b[3]) - max(a[1], b[1])
        guard w > 0, h > 0 else { return 0 }
        let overlap = w * h
        return overlap / (a[2] * a[3] + b[2] * b[3] - overlap)
    }

    /// Whether the centre of either box lies inside the other.
    static func onBox(_ a: [Float], _ b: [Float]) -> Bool {
        inside(a[0] + a[2] / 2, a[1] + a[3] / 2, b) || inside(b[0] + b[2] / 2, b[1] + b[3] / 2, a)
    }

    private static func inside(_ x: Float, _ y: Float, _ box: [Float]) -> Bool {
        x >= box[0] && x <= box[0] + box[2] && y >= box[1] && y <= box[1] + box[3]
    }
}
