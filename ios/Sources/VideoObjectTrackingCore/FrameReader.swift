import AVFoundation
import CoreVideo

/// The video can't be opened or decoded.
public struct Unreadable: Error, Equatable {
    public let message: String

    public init(_ message: String) {
        self.message = message
    }
}

/// Where `TrackRun` gets its frames: `VideoFrames` for a file, generated frames in the tests.
public protocol FrameReader: AnyObject {
    /// Microseconds; 0 when it is not known.
    var durationUs: Int64 { get }
    /// Width of a tracking frame as shown, pixels.
    var width: Int { get }
    var height: Int { get }

    /// Hand `body` every frame shown from `fromUs` to `toUs` inclusive, in order, skipping any
    /// less than `minGapUs` after the last one handed over. `body` returns false to stop.
    func read(fromUs: Int64, toUs: Int64, minGapUs: Int64, _ body: (LumaFrame) throws -> Bool) throws
}

/// How a video's coded frames are turned to be shown: a quarter clockwise (`right`), a half, or a
/// quarter anticlockwise (`left`), read from its track's preferred transform.
enum Turn {
    case none
    case right
    case down
    case left

    init(_ t: CGAffineTransform) {
        if t.a == 0 && t.b == 1 && t.c == -1 && t.d == 0 {
            self = .right
        } else if t.a == 0 && t.b == -1 && t.c == 1 && t.d == 0 {
            self = .left
        } else if t.a == -1 && t.d == -1 {
            self = .down
        } else {
            self = .none
        }
    }

    var isQuarter: Bool { self == .right || self == .left }
}

/// A video file's frames through `AVAssetReader`, scaled by the decoder to 360 px on the short
/// side (720 px for an equirectangular video) and turned the way the video is shown.
public final class VideoFrames: FrameReader {
    public static let shortSide = 360
    /// Short side of an equirectangular tracking frame: 4 pixels a degree, which the tracker's views are cut from.
    public static let sphereShortSide = 720
    /// How much earlier than asked a read starts: a frame already showing when the reader's range
    /// begins comes stamped with the range's start, so it must fall before `fromUs` to be skipped.
    static let trimLeadUs: Int64 = 5_000

    private let asset: AVURLAsset
    private let track: AVAssetTrack
    private let turn: Turn
    private let readWidth: Int
    private let readHeight: Int
    public let durationUs: Int64

    public var width: Int { turn == .right || turn == .left ? readHeight : readWidth }
    public var height: Int { turn == .right || turn == .left ? readWidth : readHeight }

    /// Frames `shortSide` pixels on their short side, at most.
    public init(url: URL, shortSide: Int = VideoFrames.shortSide) throws {
        guard FileManager.default.fileExists(atPath: url.path) else { throw Unreadable("no such file") }
        asset = AVURLAsset(url: url)
        guard let video = asset.tracks(withMediaType: .video).first else { throw Unreadable("no video track") }
        track = video
        let natural = video.naturalSize
        guard natural.width > 0, natural.height > 0 else { throw Unreadable("no frame size") }
        turn = Turn(video.preferredTransform)
        let scale = min(1, CGFloat(shortSide) / min(natural.width, natural.height))
        // Even, for 4:2:0.
        readWidth = max(2, Int((natural.width * scale / 2).rounded()) * 2)
        readHeight = max(2, Int((natural.height * scale / 2).rounded()) * 2)
        let seconds = CMTimeGetSeconds(asset.duration)
        durationUs = seconds.isFinite && seconds > 0 ? Int64((seconds * 1e6).rounded()) : 0
    }

    /// The video's frame as displayed, (width, height) after its rotation; nil if `url` can't be
    /// opened as video. Reads the file's header only.
    public static func shownSize(_ url: URL) -> (Int, Int)? {
        guard FileManager.default.fileExists(atPath: url.path),
              let video = AVURLAsset(url: url).tracks(withMediaType: .video).first else { return nil }
        let natural = video.naturalSize
        guard natural.width > 0, natural.height > 0 else { return nil }
        let (w, h) = (Int(natural.width.rounded()), Int(natural.height.rounded()))
        return Turn(video.preferredTransform).isQuarter ? (h, w) : (w, h)
    }

    /// The video's duration, milliseconds; nil if `url` can't be opened as video.
    public static func durationMs(_ url: URL) -> Double? {
        guard let frames = try? VideoFrames(url: url), frames.durationUs > 0 else { return nil }
        return Double(frames.durationUs) / 1000
    }

    public func read(fromUs: Int64, toUs: Int64, minGapUs: Int64, _ body: (LumaFrame) throws -> Bool) throws {
        let reader: AVAssetReader
        do {
            reader = try AVAssetReader(asset: asset)
        } catch {
            throw Unreadable("cannot open: \(error.localizedDescription)")
        }
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
            kCVPixelBufferWidthKey as String: readWidth,
            kCVPixelBufferHeightKey as String: readHeight,
            kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()
        ])
        output.alwaysCopiesSampleData = false
        guard reader.canAdd(output) else { throw Unreadable("cannot read the video") }
        reader.add(output)
        // A range with no end runs to the end of the file.
        let last = durationUs > 0 ? min(toUs, durationUs) : min(toUs, fromUs + 24 * 3600 * 1_000_000)
        reader.timeRange = CMTimeRange(start: CMTime(value: max(0, fromUs - Self.trimLeadUs), timescale: 1_000_000),
                                       end: CMTime(value: last + 100, timescale: 1_000_000))
        guard reader.startReading() else {
            throw Unreadable(reader.error?.localizedDescription ?? "cannot read the video")
        }
        defer { reader.cancelReading() }
        var kept: Int64?
        while let sample = output.copyNextSampleBuffer() {
            let stamp = CMTimeConvertScale(CMSampleBufferGetPresentationTimeStamp(sample), timescale: 1_000_000,
                                           method: .roundHalfAwayFromZero)
            let time = stamp.value
            guard let image = CMSampleBufferGetImageBuffer(sample) else { continue }
            if time < fromUs { continue }
            if time > toUs { return }
            if let kept = kept, time - kept < minGapUs { continue }
            kept = time
            guard try body(luma(image, timeUs: time)) else { return }
        }
        if reader.status == .failed {
            throw Unreadable(reader.error?.localizedDescription ?? "decode failed")
        }
    }

    /// The brightness plane of `buffer`, turned the way the video is shown.
    private func luma(_ buffer: CVPixelBuffer, timeUs: Int64) -> LumaFrame {
        CVPixelBufferLockBaseAddress(buffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        let w = CVPixelBufferGetWidthOfPlane(buffer, 0)
        let h = CVPixelBufferGetHeightOfPlane(buffer, 0)
        let stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0)
        let turned = turn == .right || turn == .left
        var out = [UInt8](repeating: 0, count: w * h)
        if let base = CVPixelBufferGetBaseAddressOfPlane(buffer, 0)?.assumingMemoryBound(to: UInt8.self) {
            out.withUnsafeMutableBufferPointer { out in
                for y in 0..<h {
                    let row = base + y * stride
                    switch turn {
                    case .none:
                        for x in 0..<w { out[y * w + x] = row[x] }
                    case .right:
                        for x in 0..<w { out[x * h + (h - 1 - y)] = row[x] }
                    case .down:
                        for x in 0..<w { out[(h - 1 - y) * w + (w - 1 - x)] = row[x] }
                    case .left:
                        for x in 0..<w { out[(w - 1 - x) * h + y] = row[x] }
                    }
                }
            }
        }
        return LumaFrame(width: turned ? h : w, height: turned ? w : h, pixels: out, timeUs: timeUs)
    }
}
