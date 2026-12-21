import AVFoundation
import CoreVideo

/// A decoded frame as a model's input: turned upright, fitted to the input with its aspect kept,
/// from the input's top left, the rest grey (114), as blue, green and red values of 0 to 255.
/// YOLOX was trained on images fitted so. `Letterbox.java` on Android. `docs/how-it-works.md` → "Detections".
enum Letterbox {
    static let pad: Float = 114
    /// Samples averaged across, at most, per output pixel along each side.
    static let maxSamples = 4

    /// How a frame's brightness and colour differences become RGB. `Letterbox.Matrix` in `Letterbox.java`.
    struct Matrix: Equatable {
        static let bt601 = 601
        static let bt709 = 709
        static let bt2020 = 2020

        let standard: Int
        let fullRange: Bool
        let yOffset: Float
        let yScale: Float
        let rCr: Float
        let gCb: Float
        let gCr: Float
        let bCb: Float

        init(standard: Int, fullRange: Bool) {
            self.standard = standard
            self.fullRange = fullRange
            let kr = standard == Self.bt709 ? 0.2126 : standard == Self.bt2020 ? 0.2627 : 0.299
            let kb = standard == Self.bt709 ? 0.0722 : standard == Self.bt2020 ? 0.0593 : 0.114
            let kg = 1 - kr - kb
            let c = fullRange ? 1 : 255.0 / 224
            yOffset = fullRange ? 0 : 16
            yScale = Float(fullRange ? 1 : 255.0 / 219)
            rCr = Float(2 * (1 - kr) * c)
            gCb = Float(2 * kb * (1 - kb) / kg * c)
            gCr = Float(2 * kr * (1 - kr) / kg * c)
            bCb = Float(2 * (1 - kb) * c)
        }

        /// The matrix for a frame of `width` × `height`, `standard` nil where the file does not
        /// say: BT.709 above 576 lines, else BT.601.
        static func of(_ standard: Int?, fullRange: Bool, width: Int, height: Int) -> Matrix {
            Matrix(standard: standard ?? (min(width, height) > 576 ? bt709 : bt601), fullRange: fullRange)
        }
    }

    /// Fill `out`, `3 × width × height` floats, from a tracking frame with colour.
    static func fill(_ frame: LumaFrame, width: Int, height: Int, channelsFirst: Bool, out: inout [Float]) {
        let shownW = frame.width
        let shownH = frame.height
        let fitted = fit(shownWidth: shownW, shownHeight: shownH, width: width, height: height)
        let stepX = Float(shownW) / Float(fitted.width)
        let stepY = Float(shownH) / Float(fitted.height)
        let nx = max(1, min(maxSamples, Int(stepX.rounded(.up))))
        let ny = max(1, min(maxSamples, Int(stepY.rounded(.up))))
        let plane = width * height
        let cw = LumaFrame.chromaWidth(frame.width)
        let m = frame.matrix ?? Matrix(standard: Matrix.bt601, fullRange: true)
        let luma = frame.pixels
        let cb = frame.cb ?? []
        let cr = frame.cr ?? []
        let colour = !cb.isEmpty
        func clamp(_ value: Float) -> Float { value < 0 ? 0 : min(255, value) }
        for oy in 0..<height {
            for ox in 0..<width {
                var b = pad
                var g = pad
                var r = pad
                if ox < fitted.width && oy < fitted.height {
                    var sy = 0
                    var su = 0
                    var sv = 0
                    for j in 0..<ny {
                        let y = min(shownH - 1, Int((Float(oy) + (Float(j) + 0.5) / Float(ny)) * stepY))
                        for i in 0..<nx {
                            let x = min(shownW - 1, Int((Float(ox) + (Float(i) + 0.5) / Float(nx)) * stepX))
                            sy += Int(luma[y * shownW + x])
                            let c = (y >> 1) * cw + (x >> 1)
                            su += colour ? Int(cb[c]) : 128
                            sv += colour ? Int(cr[c]) : 128
                        }
                    }
                    let n = Float(nx * ny)
                    let y = m.yScale * (Float(sy) / n - m.yOffset)
                    let u = Float(su) / n - 128
                    let v = Float(sv) / n - 128
                    r = clamp(y + m.rCr * v)
                    g = clamp(y - m.gCb * u - m.gCr * v)
                    b = clamp(y + m.bCb * u)
                }
                store(b, g, r, at: oy * width + ox, plane: plane, channelsFirst: channelsFirst, out: &out)
            }
        }
    }

    @inline(__always)
    private static func store(_ b: Float, _ g: Float, _ r: Float, at: Int, plane: Int, channelsFirst: Bool, out: inout [Float]) {
        if channelsFirst {
            out[at] = b
            out[plane + at] = g
            out[2 * plane + at] = r
        } else {
            out[3 * at] = b
            out[3 * at + 1] = g
            out[3 * at + 2] = r
        }
    }

    /// The size a frame shown at `shownWidth` × `shownHeight` takes inside an input of `width` × `height`.
    static func fit(shownWidth: Int, shownHeight: Int, width: Int, height: Int) -> (width: Int, height: Int) {
        let scale = min(Double(width) / Double(shownWidth), Double(height) / Double(shownHeight))
        return (max(1, min(width, Int((Double(shownWidth) * scale).rounded()))),
                max(1, min(height, Int((Double(shownHeight) * scale).rounded()))))
    }

    /// The coded pixel shown at `(x, y)` of the upright frame, for a coded frame of `width` × `height`.
    static func coded(_ turn: Turn, width: Int, height: Int, x: Int, y: Int) -> (x: Int, y: Int) {
        switch turn {
        case .none: return (x, y)
        case .right: return (y, height - 1 - x)
        case .down: return (width - 1 - x, height - 1 - y)
        case .left: return (width - 1 - y, x)
        }
    }

    /// Fill `out`, `3 × width × height` floats for the view's size, with a flat view cut from an
    /// equirectangular frame. Each input pixel averages up to `maxSamples` × `maxSamples` samples
    /// spread over the part of the frame it covers. `Letterbox.fillView` on Android.
    static func fillView(_ frame: Frame, view: Sphere.View, channelsFirst: Bool, out: inout [Float]) {
        let width = view.width, height = view.height
        let shownW = frame.turn.isQuarter ? frame.height : frame.width
        let shownH = frame.turn.isQuarter ? frame.width : frame.height
        let columns = width + 1
        let (cu, cv) = corners(view, shownWidth: shownW, shownHeight: shownH)
        let half = Double(shownW) / 2
        // The corners unwrapped next to the first, across the frame's left and right edges.
        func near(_ u: Double, _ to: Double) -> Double {
            u - to > half ? u - Double(shownW) : to - u > half ? u + Double(shownW) : u
        }
        let plane = width * height
        let bgra = frame.bgra
        for oy in 0..<height {
            for ox in 0..<width {
                let k = oy * columns + ox
                let u00 = cu[k], u10 = near(cu[k + 1], u00), u01 = near(cu[k + columns], u00), u11 = near(cu[k + columns + 1], u00)
                let v00 = cv[k], v10 = cv[k + 1], v01 = cv[k + columns], v11 = cv[k + columns + 1]
                let spanU = max(u00, u10, u01, u11) - min(u00, u10, u01, u11)
                let spanV = max(v00, v10, v01, v11) - min(v00, v10, v01, v11)
                let n = max(1, min(maxSamples, Int(max(spanU, spanV).rounded(.up))))
                var sb = 0, sg = 0, sr = 0
                for q in 0..<n {
                    let t = (Double(q) + 0.5) / Double(n)
                    for p in 0..<n {
                        let s = (Double(p) + 0.5) / Double(n)
                        let u = (u00 * (1 - s) + u10 * s) * (1 - t) + (u01 * (1 - s) + u11 * s) * t
                        let v = (v00 * (1 - s) + v10 * s) * (1 - t) + (v01 * (1 - s) + v11 * s) * t
                        let x = ((Int(u.rounded(.down)) % shownW) + shownW) % shownW
                        let y = max(0, min(shownH - 1, Int(v.rounded(.down))))
                        let (cx, cy) = coded(frame.turn, width: frame.width, height: frame.height, x: x, y: y)
                        let at = cy * frame.rowBytes + 4 * cx
                        sb += Int(bgra[at])
                        sg += Int(bgra[at + 1])
                        sr += Int(bgra[at + 2])
                    }
                }
                let count = Float(n * n)
                let at = oy * width + ox
                if channelsFirst {
                    out[at] = Float(sb) / count
                    out[plane + at] = Float(sg) / count
                    out[2 * plane + at] = Float(sr) / count
                } else {
                    out[3 * at] = Float(sb) / count
                    out[3 * at + 1] = Float(sg) / count
                    out[3 * at + 2] = Float(sr) / count
                }
            }
        }
    }

    /// The same, from an equirectangular tracking frame with colour: each input pixel averages the
    /// brightness and colour of its samples, then turns them into RGB.
    static func fillView(_ frame: LumaFrame, view: Sphere.View, channelsFirst: Bool, out: inout [Float]) {
        let width = view.width, height = view.height
        let shownW = frame.width, shownH = frame.height
        let columns = width + 1
        let (cu, cv) = corners(view, shownWidth: shownW, shownHeight: shownH)
        let half = Double(shownW) / 2
        func near(_ u: Double, _ to: Double) -> Double {
            u - to > half ? u - Double(shownW) : to - u > half ? u + Double(shownW) : u
        }
        let plane = width * height, cw = LumaFrame.chromaWidth(shownW)
        let m = frame.matrix ?? Matrix(standard: Matrix.bt601, fullRange: true)
        let luma = frame.pixels, cb = frame.cb ?? [], cr = frame.cr ?? []
        let colour = !cb.isEmpty
        func clamp(_ value: Float) -> Float { value < 0 ? 0 : min(255, value) }
        for oy in 0..<height {
            for ox in 0..<width {
                let k = oy * columns + ox
                let u00 = cu[k], u10 = near(cu[k + 1], u00), u01 = near(cu[k + columns], u00), u11 = near(cu[k + columns + 1], u00)
                let v00 = cv[k], v10 = cv[k + 1], v01 = cv[k + columns], v11 = cv[k + columns + 1]
                let spanU = max(u00, u10, u01, u11) - min(u00, u10, u01, u11)
                let spanV = max(v00, v10, v01, v11) - min(v00, v10, v01, v11)
                let n = max(1, min(maxSamples, Int(max(spanU, spanV).rounded(.up))))
                var sy = 0, su = 0, sv = 0
                for q in 0..<n {
                    let t = (Double(q) + 0.5) / Double(n)
                    for p in 0..<n {
                        let s = (Double(p) + 0.5) / Double(n)
                        let u = (u00 * (1 - s) + u10 * s) * (1 - t) + (u01 * (1 - s) + u11 * s) * t
                        let v = (v00 * (1 - s) + v10 * s) * (1 - t) + (v01 * (1 - s) + v11 * s) * t
                        let x = ((Int(u.rounded(.down)) % shownW) + shownW) % shownW
                        let y = max(0, min(shownH - 1, Int(v.rounded(.down))))
                        sy += Int(luma[y * shownW + x])
                        let c = (y >> 1) * cw + (x >> 1)
                        su += colour ? Int(cb[c]) : 128
                        sv += colour ? Int(cr[c]) : 128
                    }
                }
                let count = Float(n * n)
                let y = m.yScale * (Float(sy) / count - m.yOffset)
                let u = Float(su) / count - 128
                let v = Float(sv) / count - 128
                store(clamp(y + m.bCb * u), clamp(y - m.gCb * u - m.gCr * v), clamp(y + m.rCr * v), at: oy * width + ox,
                      plane: plane, channelsFirst: channelsFirst, out: &out)
            }
        }
    }

    /// Where each pixel corner of `view` falls in the frame as shown, in pixels from its top-left
    /// edge: `(width + 1) × (height + 1)` points, row by row.
    private static func corners(_ view: Sphere.View, shownWidth: Int, shownHeight: Int) -> ([Double], [Double]) {
        let columns = view.width + 1
        var cu = [Double](repeating: 0, count: columns * (view.height + 1))
        var cv = cu
        for j in 0...view.height {
            let b = -(Double(j) - 0.5 - view.centreY) / view.focal
            for i in 0...view.width {
                let a = (Double(i) - 0.5 - view.centreX) / view.focal
                let d = view.forward + view.right * a + view.up * b
                cu[j * columns + i] = (atan2(d.x, d.z) / Double.pi + 1) / 2 * Double(shownWidth)
                cv[j * columns + i] = (0.5 - atan2(d.y, (d.x * d.x + d.z * d.z).squareRoot()) / Double.pi) * Double(shownHeight)
            }
        }
        return (cu, cv)
    }

    /// A BGRA frame already scaled to its fitted size, coded `width` × `height` and shown turned by `turn`.
    struct Frame {
        let bgra: UnsafeBufferPointer<UInt8>
        let width: Int
        let height: Int
        let rowBytes: Int
        let turn: Turn
    }

    /// Fill `out`, `3 × width × height` floats, from `frame`.
    static func fill(_ frame: Frame, width: Int, height: Int, channelsFirst: Bool, out: inout [Float]) {
        let bgra = frame.bgra
        let shownW = frame.turn.isQuarter ? frame.height : frame.width
        let shownH = frame.turn.isQuarter ? frame.width : frame.height
        let plane = width * height
        for oy in 0..<height {
            for ox in 0..<width {
                var b = pad
                var g = pad
                var r = pad
                if ox < shownW && oy < shownH {
                    let (x, y) = coded(frame.turn, width: frame.width, height: frame.height, x: ox, y: oy)
                    let at = y * frame.rowBytes + 4 * x
                    b = Float(bgra[at])
                    g = Float(bgra[at + 1])
                    r = Float(bgra[at + 2])
                }
                let at = oy * width + ox
                if channelsFirst {
                    out[at] = b
                    out[plane + at] = g
                    out[2 * plane + at] = r
                } else {
                    out[3 * at] = b
                    out[3 * at + 1] = g
                    out[3 * at + 2] = r
                }
            }
        }
    }
}

/// One frame of a video file in colour, for `detect()`: the last frame shown at or before a
/// time, scaled by the decoder to fit a model's input. `ColorFrames.java` on Android.
public enum ColorFrames {
    /// How far before the time the reader starts: a frame already showing when the range begins
    /// is stamped with the range's start, so only a frame longer than this is reported early.
    static let leadUs: Int64 = 1_000_000

    /// The frame used: its time, microseconds, and its size as shown inside the input.
    public struct Used {
        public let timeUs: Int64
        public let width: Int
        public let height: Int
    }

    /// Fill `out` from the frame shown at `timeUs`.
    public static func fill(url: URL, timeUs: Int64, layout: YoloxLayout, out: inout [Float]) throws -> Used {
        try shown(url: url, timeUs: timeUs, size: { shownW, shownH in
            Letterbox.fit(shownWidth: shownW, shownHeight: shownH, width: layout.width, height: layout.height)
        }, body: { frame in
            Letterbox.fill(frame, width: layout.width, height: layout.height, channelsFirst: layout.channelsFirst, out: &out)
        })
    }

    /// Hands `body` the frame shown at `timeUs`, decoded at the size `size` gives for its size as
    /// shown, while the decoder's buffer is held.
    static func shown(url: URL, timeUs: Int64, size: (Int, Int) -> (width: Int, height: Int),
                      body: (Letterbox.Frame) throws -> Void) throws -> Used {
        guard FileManager.default.fileExists(atPath: url.path) else { throw Unreadable("no such file") }
        let asset = AVURLAsset(url: url)
        guard let track = asset.tracks(withMediaType: .video).first else { throw Unreadable("no video track") }
        let natural = track.naturalSize
        guard natural.width > 0, natural.height > 0 else { throw Unreadable("no frame size") }
        let turn = Turn(track.preferredTransform)
        let codedW = Int(natural.width)
        let codedH = Int(natural.height)
        let shown = size(turn.isQuarter ? codedH : codedW, turn.isQuarter ? codedW : codedH)
        let scaledW = turn.isQuarter ? shown.height : shown.width
        let scaledH = turn.isQuarter ? shown.width : shown.height

        var found = try last(asset, track, from: max(0, timeUs - leadUs), to: timeUs, width: scaledW, height: scaledH)
        if found == nil {
            // Nothing shown yet at the time: the video's first frame.
            found = try first(asset, track, from: timeUs, width: scaledW, height: scaledH)
        }
        guard let (time, buffer) = found else { throw Unreadable("no frame at this time") }
        CVPixelBufferLockBaseAddress(buffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(buffer) else { throw Unreadable("cannot read the frame") }
        let rowBytes = CVPixelBufferGetBytesPerRow(buffer)
        let w = CVPixelBufferGetWidth(buffer)
        let h = CVPixelBufferGetHeight(buffer)
        let bytes = UnsafeBufferPointer(start: base.assumingMemoryBound(to: UInt8.self), count: rowBytes * h)
        try body(Letterbox.Frame(bgra: bytes, width: w, height: h, rowBytes: rowBytes, turn: turn))
        return Used(timeUs: time, width: turn.isQuarter ? h : w, height: turn.isQuarter ? w : h)
    }

    private static func reader(_ asset: AVAsset, _ track: AVAssetTrack, fromUs: Int64, toUs: Int64, width: Int, height: Int)
    throws -> (AVAssetReader, AVAssetReaderTrackOutput) {
        let reader: AVAssetReader
        do {
            reader = try AVAssetReader(asset: asset)
        } catch {
            throw Unreadable("cannot open: \(error.localizedDescription)")
        }
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height
        ])
        output.alwaysCopiesSampleData = false
        guard reader.canAdd(output) else { throw Unreadable("cannot read the video") }
        reader.add(output)
        reader.timeRange = CMTimeRange(start: CMTime(value: fromUs, timescale: 1_000_000),
                                       end: CMTime(value: toUs + 1, timescale: 1_000_000))
        guard reader.startReading() else { throw Unreadable(reader.error?.localizedDescription ?? "cannot read the video") }
        return (reader, output)
    }

    private static func stamp(_ sample: CMSampleBuffer) -> Int64 {
        CMTimeConvertScale(CMSampleBufferGetPresentationTimeStamp(sample), timescale: 1_000_000,
                           method: .roundHalfAwayFromZero).value
    }

    private static func last(_ asset: AVAsset, _ track: AVAssetTrack, from: Int64, to: Int64, width: Int, height: Int)
    throws -> (Int64, CVPixelBuffer)? {
        let (reader, output) = try reader(asset, track, fromUs: from, toUs: to, width: width, height: height)
        defer { reader.cancelReading() }
        var kept: (Int64, CVPixelBuffer)?
        while let sample = output.copyNextSampleBuffer() {
            let time = stamp(sample)
            guard time <= to, let image = CMSampleBufferGetImageBuffer(sample) else { continue }
            if time >= kept?.0 ?? Int64.min { kept = (time, image) }
        }
        if reader.status == .failed { throw Unreadable(reader.error?.localizedDescription ?? "decode failed") }
        return kept
    }

    private static func first(_ asset: AVAsset, _ track: AVAssetTrack, from: Int64, width: Int, height: Int)
    throws -> (Int64, CVPixelBuffer)? {
        let (reader, output) = try reader(asset, track, fromUs: from, toUs: from + leadUs, width: width, height: height)
        defer { reader.cancelReading() }
        while let sample = output.copyNextSampleBuffer() {
            if let image = CMSampleBufferGetImageBuffer(sample) { return (stamp(sample), image) }
        }
        if reader.status == .failed { throw Unreadable(reader.error?.localizedDescription ?? "decode failed") }
        return nil
    }
}
