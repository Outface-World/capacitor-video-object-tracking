import AVFoundation
import CoreVideo

/// A decoded frame as a model's input: turned upright, fitted to the input with its aspect kept,
/// from the input's top left, the rest grey (114), as blue, green and red values of 0 to 255.
/// YOLOX was trained on images fitted so. `Letterbox.java` on Android. `docs/how-it-works.md` → "Detections".
enum Letterbox {
    static let pad: Float = 114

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
        guard FileManager.default.fileExists(atPath: url.path) else { throw Unreadable("no such file") }
        let asset = AVURLAsset(url: url)
        guard let track = asset.tracks(withMediaType: .video).first else { throw Unreadable("no video track") }
        let natural = track.naturalSize
        guard natural.width > 0, natural.height > 0 else { throw Unreadable("no frame size") }
        let turn = Turn(track.preferredTransform)
        let codedW = Int(natural.width)
        let codedH = Int(natural.height)
        let shown = Letterbox.fit(shownWidth: turn.isQuarter ? codedH : codedW, shownHeight: turn.isQuarter ? codedW : codedH,
                                  width: layout.width, height: layout.height)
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
        Letterbox.fill(Letterbox.Frame(bgra: bytes, width: w, height: h, rowBytes: rowBytes, turn: turn),
                       width: layout.width, height: layout.height, channelsFirst: layout.channelsFirst, out: &out)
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
