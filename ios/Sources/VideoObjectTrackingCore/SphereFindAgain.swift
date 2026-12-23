import Foundation

// Find-again on an equirectangular video: the model run round a followed subject, or on every
// view while it is lost. `Models.java` and `SphereDetect.java` hold the same on Android.

extension SphereDetect {
    /// The narrowest view round a followed subject, degrees: a smaller subject is not enlarged further.
    static let nearMinDeg = 40.0

    /// The view round a followed subject in `box` of the frame (`x + width` perhaps past 1): pointed
    /// at its middle and twice its size, from `nearMinDeg` to `viewDeg`. A subject in the middle of
    /// a view of `viewDeg` is drawn at its smallest.
    static func near(_ box: [Float], width: Int, height: Int) -> Sphere.View {
        let region = Sphere.region(x: Double(box[0]), y: Double(box[1]), width: Double(box[2]), height: Double(box[3]))
        return Sphere.View.look(region.centre, width: width, height: height, fov: min(viewDeg, max(nearMinDeg, 2 * region.sizeDeg)))
    }
}

extension Models {
    /// One equirectangular tracking frame through `model` on `views`: each subject once, its box as
    /// fractions of the frame, running on past the right edge where it lies across it. Run it on
    /// the model's queue.
    static func detectOnSphere(_ model: Loaded, _ frame: LumaFrame, label: String?, views: [Sphere.View]) throws -> [Detection] {
        let layout = model.layout
        let labels = model.description.labels
        let options = YoloxDecoder.Options(keep: label.map { only in labels.map { $0 == only } },
                                           minConfidence: FindAgain.minConfidence, maxResults: Int(Int32.max))
        let found = try SphereDetect.detect(views, maxResults: YoloxDecoder.defaultMaxResults) { view in
            Letterbox.fillView(frame, view: view, channelsFirst: layout.channelsFirst, out: &model.input)
            try model.runner.run(model.input, &model.output)
            return YoloxDecoder.decode(model.output, layout: layout, labels: labels, frameWidth: view.width,
                                       frameHeight: view.height, options)
        }
        return found.map { f in
            Detection(label: f.label, confidence: f.confidence, x: Float(f.box[0] - f.box[0].rounded(.down)),
                      y: Float(f.box[1]), width: Float(f.box[2]), height: Float(f.box[3]))
        }
    }
}
