import AVFoundation
import CoreVideo
import XCTest
@testable import VideoObjectTrackingCore

/// Writes a `KnownMotion` scene to an H.264 file, as the plugin's callers hand it one.
enum SceneVideo {
    /// `turned`: encode the scene on its side with a quarter-turn transform, as a phone held
    /// upright records, so the file is shown as the scene.
    static func write(_ scene: KnownMotion, turned: Bool = false, name: String = UUID().uuidString) throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("\(name).mp4")
        try? FileManager.default.removeItem(at: url)
        let width = turned ? scene.height : scene.width
        let height = turned ? scene.width : scene.height
        let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: width,
            AVVideoHeightKey: height,
            AVVideoCompressionPropertiesKey: [AVVideoAverageBitRateKey: 4_000_000, AVVideoMaxKeyFrameIntervalKey: 30]
        ])
        input.expectsMediaDataInRealTime = false
        if turned { input.transform = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: CGFloat(height), ty: 0) }
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height
        ])
        writer.add(input)
        guard writer.startWriting() else { throw try XCTUnwrap(writer.error) }
        writer.startSession(atSourceTime: .zero)
        for frame in 0..<scene.frames {
            let buffer = try pixelBuffer(scene.luma(frame), scene.width, scene.height, turned: turned)
            while !input.isReadyForMoreMediaData { usleep(1_000) }
            guard adaptor.append(buffer, withPresentationTime: CMTime(value: scene.timeUs(frame), timescale: 1_000_000)) else {
                throw try XCTUnwrap(writer.error)
            }
        }
        input.markAsFinished()
        let done = DispatchSemaphore(value: 0)
        writer.finishWriting { done.signal() }
        done.wait()
        guard writer.status == .completed else { throw try XCTUnwrap(writer.error) }
        return url
    }

    /// `luma` (`width × height`, as shown) as a 4:2:0 buffer with no colour, on its side if `turned`.
    private static func pixelBuffer(_ luma: [UInt8], _ width: Int, _ height: Int, turned: Bool) throws -> CVPixelBuffer {
        let w = turned ? height : width, h = turned ? width : height
        var made: CVPixelBuffer?
        CVPixelBufferCreate(nil, w, h, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                            [kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()] as CFDictionary, &made)
        let buffer = try XCTUnwrap(made)
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        let y = try XCTUnwrap(CVPixelBufferGetBaseAddressOfPlane(buffer, 0)).assumingMemoryBound(to: UInt8.self)
        let yStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0)
        for row in 0..<h {
            for column in 0..<w {
                // Turned: the stored frame is the shown one a quarter turn anticlockwise.
                y[row * yStride + column] = turned ? luma[column * width + (width - 1 - row)] : luma[row * width + column]
            }
        }
        let chroma = try XCTUnwrap(CVPixelBufferGetBaseAddressOfPlane(buffer, 1))
        memset(chroma, 128, CVPixelBufferGetBytesPerRowOfPlane(buffer, 1) * CVPixelBufferGetHeightOfPlane(buffer, 1))
        return buffer
    }
}
