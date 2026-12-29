// Encode a silent moving test pattern locally so the benchmark needs no network or media library.
import AVFoundation
import CoreVideo
import Foundation

let args = CommandLine.arguments
let width = Int(args[1])!, height = Int(args[2])!, fps = Int(args[3])!
let url = URL(fileURLWithPath: args[4])
let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
let codec: AVVideoCodecType = width >= 3840 ? .hevc : .h264
let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
    AVVideoCodecKey: codec, AVVideoWidthKey: width, AVVideoHeightKey: height,
    AVVideoCompressionPropertiesKey: [
        AVVideoAverageBitRateKey: width * height * 3, AVVideoMaxKeyFrameIntervalKey: fps
    ]
])
let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
    kCVPixelBufferWidthKey as String: width, kCVPixelBufferHeightKey as String: height,
    kCVPixelBufferIOSurfacePropertiesKey as String: [:]
])
writer.add(input)
guard writer.startWriting() else { fatalError(String(describing: writer.error)) }
writer.startSession(atSourceTime: .zero)
for i in 0..<(11 * fps) {
    while !input.isReadyForMoreMediaData {
        guard writer.status == .writing else { fatalError(String(describing: writer.error)) }
        usleep(1000)
    }
    autoreleasepool {
        var buffer: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(nil, adaptor.pixelBufferPool!, &buffer) == kCVReturnSuccess,
              let frame = buffer else { fatalError("Cannot allocate video buffer") }
        CVPixelBufferLockBaseAddress(frame, [])
        let luma = CVPixelBufferGetBaseAddressOfPlane(frame, 0)!
        let stride = CVPixelBufferGetBytesPerRowOfPlane(frame, 0)
        let uv = CVPixelBufferGetBaseAddressOfPlane(frame, 1)!
        let uvStride = CVPixelBufferGetBytesPerRowOfPlane(frame, 1)
        for y in 0..<height {
            let row = luma.advanced(by: y * stride)
            memset(row, Int32(20 + ((y / 6 + i * 3) % 200)), width)
            memset(row.advanced(by: (i * 13 + y / 5) % (width - 64)), 230, 64)
            memset(row.advanced(by: width / 3), Int32(20 + (i % 10) * 20), width / 3)
        }
        for y in 0..<(height / 2) {
            let row = uv.advanced(by: y * uvStride).assumingMemoryBound(to: UInt8.self)
            memset(row, 128, width)
            for x in 0..<(width / 8) { row[2 * x] = 90; row[2 * x + 1] = 240 }
        }
        CVPixelBufferUnlockBaseAddress(frame, [])
        let pts = CMTime(value: CMTimeValue(i), timescale: CMTimeScale(fps))
        guard adaptor.append(frame, withPresentationTime: pts) else { fatalError(String(describing: writer.error)) }
    }
}
input.markAsFinished()
let done = DispatchSemaphore(value: 0)
writer.finishWriting { done.signal() }
done.wait()
guard writer.status == .completed else { fatalError(String(describing: writer.error)) }
