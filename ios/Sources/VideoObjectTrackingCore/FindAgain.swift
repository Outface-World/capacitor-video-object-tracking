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
    /// of every label for nil; round `near` where the detector can look closer, else the whole
    /// frame's. On an equirectangular frame a box may run on past the right edge onto the left.
    /// `Models.detector` on a device, scripted in the tests.
    typealias Detector = (_ frame: LumaFrame, _ label: String?, _ near: [Float]?) throws -> [Detection]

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
    /// The frames are equirectangular: a box may run on past the right edge onto the left.
    let wraps: Bool
    var template = Appearance.Template()
    private let listener: Listener
    /// Nil until the start frame gives it, for a drawn box.
    private(set) var label: String?
    private var offReason: String?

    init(detector: @escaping Detector, label: String?, threshold: Float, maxGapUs: Int64, listener: Listener,
         wraps: Bool = false) {
        self.detector = detector
        self.label = label
        self.threshold = threshold
        self.maxGapUs = maxGapUs
        self.wraps = wraps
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
            guard Self.under(found, box, wraps: wraps) != nil else {
                off(Self.offNoDetection, "The model finds no \(label) on the start frame under the detection's box")
                return
            }
        } else {
            guard let found = detect(seed, nil) else { return }
            guard let under = Self.under(found, box, wraps: wraps) else {
                off(Self.offNoDetection, "No detection on the start frame overlaps the box enough to take its label")
                return
            }
            label = under.label
            listener.label(under.label)
            subject = Self.box(of: under)
        }
        template.add(look(seed, subject))
    }

    /// What is inside `box` on `frame` looks like.
    func look(_ frame: LumaFrame, _ box: [Float]) -> [Float] {
        Appearance.of(frame, box, wraps: wraps)
    }

    /// The detection that overlaps `box` most, at `labelIoU` or more; nil if none does. `wraps`:
    /// on an equirectangular frame.
    static func under(_ found: [Detection], _ box: [Float], wraps: Bool = false) -> Detection? {
        var best: Detection?
        var most = labelIoU
        for detection in found {
            let overlap = iou(Self.box(of: detection), box, wraps: wraps)
            if overlap >= most {
                most = overlap
                best = detection
            }
        }
        return best
    }

    /// The detections in `frame`, round `near` where given, or nil where the run failed, which
    /// turns find-again off.
    func detect(_ frame: LumaFrame, _ only: String?, near: [Float]? = nil) -> [Detection]? {
        do {
            return try detector(frame, only, near)
        } catch {
            let detail = (error as? Refusal)?.message ?? error.localizedDescription
            if !listener.stopped() { off(Self.offDetector, "The detector failed: \(detail)") }
            return nil
        }
    }

    static func box(of detection: Detection) -> [Float] {
        [detection.x, detection.y, detection.width, detection.height]
    }

    /// `iou`, and for `wraps` the larger with `a` a turn either way round the sphere.
    static func iou(_ a: [Float], _ b: [Float], wraps: Bool) -> Float {
        var most = iou(a, b)
        if wraps { for turn: Float in [-1, 1] { most = max(most, iou(turned(a, turn), b)) } }
        return most
    }

    /// `box` moved `turns` widths of the frame to the right.
    private static func turned(_ box: [Float], _ turns: Float) -> [Float] {
        [box[0] + turns, box[1], box[2], box[3]]
    }

    static func iou(_ a: [Float], _ b: [Float]) -> Float {
        let w = min(a[0] + a[2], b[0] + b[2]) - max(a[0], b[0])
        let h = min(a[1] + a[3], b[1] + b[3]) - max(a[1], b[1])
        guard w > 0, h > 0 else { return 0 }
        let overlap = w * h
        return overlap / (a[2] * a[3] + b[2] * b[3] - overlap)
    }

    /// `onBox`, and for `wraps` with `a` a turn either way round the sphere.
    static func onBox(_ a: [Float], _ b: [Float], wraps: Bool) -> Bool {
        onBox(a, b) || (wraps && (onBox(turned(a, -1), b) || onBox(turned(a, 1), b)))
    }

    /// Whether the centre of either box lies inside the other.
    static func onBox(_ a: [Float], _ b: [Float]) -> Bool {
        inside(a[0] + a[2] / 2, a[1] + a[3] / 2, b) || inside(b[0] + b[2] / 2, b[1] + b[3] / 2, a)
    }

    private static func inside(_ x: Float, _ y: Float, _ box: [Float]) -> Bool {
        x >= box[0] && x <= box[0] + box[2] && y >= box[1] && y <= box[1] + box[3]
    }
}
