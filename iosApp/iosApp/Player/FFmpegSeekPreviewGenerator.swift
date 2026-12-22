import ComposeApp
import CoreGraphics
import Foundation
import Libavcodec
import Libavformat
import Libavutil
import Libswscale
import UIKit
import VideoToolbox

// MARK: - Seek-bar preview frames (FFmpeg)

final class FFmpegSeekPreviewGenerator: NSObject, NuvioSeekPreviewGenerator {
    private let url: String
    private let headers: [String: String]
    private let abortFlag = SeekPreviewAbortFlag()
    private let lock = NSLock()

    private var formatContext: UnsafeMutablePointer<AVFormatContext>?
    private var codecContext: UnsafeMutablePointer<AVCodecContext>?
    private var videoStreamIndex: Int32 = -1
    private var didAttemptOpen = false
    private var openErrorMessage: String?
    private var lastErrorMessage: String?

    private static let maxVideoPacketsPerFrame = 120
    private static let packetsBeforeIgnoringKeyFlag = 8
    private static let ioTimeoutMicroseconds = "10000000"
    private static let swsBilinear: Int32 = 2
    private static let swsColorspaceItu709: Int32 = 1
    private static let swsColorspaceItu601: Int32 = 5
    private static let swsColorspaceBt2020: Int32 = 9
    private var videoDescription: String?
    /** Fork (12 Dec): the first frame's colour type has been checked against the header. */
    private var colourTypeFromFrames = false
    /// Fork: the Dolby Vision profile from the file (-1 when none or not said). Profile 5 has no
    /// normal picture underneath (IPT colours that need Dolby's processing), so its pictures are made
    /// in black and white instead of green and pink.
    private var dolbyVisionProfile = -1
    /// Fork: Dolby's "compatible picture underneath" id (1/6 = HDR10, 2 = SDR, 4 = HLG), or -1.
    private var dolbyCompatibility = -1
    private var dolbyColourLogged = false
    private var dolbyColourOff = false
    private var hdrColourLogged = false
    /// Fork: "video chip" when frames come out of VideoToolbox, "software" otherwise (set on the first picture).
    private var decoderKind: String?
    private var usingHardware = false
    private var hardwareStartError: String?
    /// Fork: this picture-maker is using the shared libplacebo colour engine (released on close).
    private var placeboRetained = false
    private static let noPtsValue = Int64.min

    init(url: String, headers: [String: String]) {
        self.url = url
        self.headers = headers
        super.init()
    }

    deinit {
        releaseResources()
        releasePlacebo()
    }

    private func releasePlacebo() {
        guard placeboRetained else { return }
        placeboRetained = false
        SeekPreviewPlacebo.shared.release()
    }

    func frameJpeg(positionMs: Int64, maxWidth: Int32) -> Data? {
        Self.measuringCpu { picture(positionMs: positionMs, maxWidth: maxWidth, exact: false) }
    }

    // Fork: processor time used making seek-bar pictures (all picture-makers together), for the energy
    // log: each picture is made on the calling thread, so its thread CPU time is the picture's cost
    // (connecting, reading, decoding set-up, shrinking, colours, JPEG). The video chip and graphics
    // chip work itself isn't processor time and isn't counted.
    private static let statsLock = NSLock()
    private static var cpuNanosTotal: UInt64 = 0
    private static var chipNotesLogged = Set<String>()

    /// Fork: total processor time (ns) used for seek-bar pictures since the app started.
    static func seekBarCpuNanos() -> UInt64 {
        statsLock.lock()
        defer { statsLock.unlock() }
        return cpuNanosTotal
    }

    private static func measuringCpu(_ body: () -> Data?) -> Data? {
        let start = clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID)
        defer {
            let used = clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID) &- start
            statsLock.lock()
            cpuNanosTotal &+= used
            statsLock.unlock()
        }
        return body()
    }

    /// Fork: the picture at exactly [positionMs] (decodes forward from the full picture before it),
    /// used to compare a 1080p copy with the playing file at the very same moment.
    func exactFrameJpeg(positionMs: Int64, maxWidth: Int32) -> Data? {
        Self.measuringCpu { picture(positionMs: positionMs, maxWidth: maxWidth, exact: true) }
    }

    /// Fork: the time (ms) of the frame the last picture was made from, or -1.
    func lastFrameMs() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        return lastFrameMsValue
    }

    private func picture(positionMs: Int64, maxWidth: Int32, exact: Bool) -> Data? {
        lock.lock()
        defer { lock.unlock() }
        lastFrameMsValue = -1
        lastErrorMessage = nil
        lastTimingNote = nil
        guard !abortFlag.isSet else {
            lastErrorMessage = "cancelled"
            return nil
        }
        let callStart = Date()
        let opensNow = formatContext == nil
        guard openIfNeeded(), let formatContext, let codecContext else {
            lastErrorMessage = openErrorMessage ?? "stream could not be opened"
            return nil
        }
        let afterOpen = Date()
        let bytesBefore = formatContext.pointee.pb?.pointee.bytes_read ?? 0
        let result = makeJpeg(
            formatContext: formatContext,
            codecContext: codecContext,
            positionMs: positionMs,
            maxWidth: maxWidth,
            exact: exact
        )
        // Fork: per-picture timings for the debug log (connect only when it happened in this call).
        let bytesAfter = self.formatContext?.pointee.pb?.pointee.bytes_read ?? bytesBefore
        var parts: [String] = []
        if opensNow { parts.append("connect \(Self.ms(callStart, afterOpen)) ms") }
        parts.append(contentsOf: stepTimings)
        let downloaded = max(0, bytesAfter - bytesBefore)
        parts.append("\(downloaded / 1024) KB downloaded")
        if result != nil, !exact, downloaded > 0 {
            // Fork: remember how big a full picture is here, to ask for the right amount next time.
            recentPictureBytes.append(Int64(downloaded))
            if recentPictureBytes.count > 8 { recentPictureBytes.removeFirst() }
        }
        if let requestNote { parts.append(requestNote) }
        requestNote = nil
        parts.append(usingDirectLink ? "TorBox direct" : "normal link")
        lastTimingNote = parts.joined(separator: ", ")
        stepTimings = []
        // Fork: a direct link can expire (signed CDN address); forget it so the next picture
        // reopens and looks it up again instead of failing over and over.
        if result == nil, usingDirectLink, let error = lastErrorMessage,
           error.contains("403") || error.contains("404") || error.contains("410") {
            InAppLogBridge.shared.warn(
                tag: "Player/SeekPreview/Link",
                message: "direct link stopped working (\(error)); will look it up again"
            )
            SeekPreviewLinkResolver.shared.forget(url)
            releaseResources()
            didAttemptOpen = false
        }
        return result
    }

    private var stepTimings: [String] = []
    private var lastTimingNote: String?
    private var lastFrameMsValue: Int64 = -1
    /// Fork: the time of the frame the exact decoder stopped at, so the next exact picture a little
    /// later carries on from there instead of jumping back and downloading the same part again.
    private var exactDecoderAtMs: Int64 = Int64.min
    private static let exactCarryOnMs: Int64 = 6_000
    private static let maxPacketsForExactFrame = 1_500

    // Fork: shrink pictures on the graphics chip (no full-size 4K copy to the main processor).
    private var transferSession: VTPixelTransferSession?
    private var chipShrinkOff = false
    private var chipShrinkLogged = false

    // Fork: ask the server for about one full picture per request (sized from the file's index or the
    // last pictures) instead of fixed 1 MB pieces, so a 4K picture usually arrives in one go.
    private var recentPictureBytes: [Int64] = []
    private var currentRequestBytes: Int64 = 1_048_576
    private var requestTuningOff = false
    private var requestNote: String?
    private static let minRequestBytes: Int64 = 256 * 1024
    private static let maxRequestBytes: Int64 = 6 * 1024 * 1024
    /// Fork: the address actually opened (the direct TorBox one when the link redirects there).
    private var inputURL: String?
    private var usingDirectLink = false
    /// Fork: at most this much per request (instead of "the rest of the file").
    private static let requestSizeBytes = "1048576"

    private static func ms(_ from: Date, _ to: Date) -> Int {
        Int((to.timeIntervalSince(from) * 1000).rounded())
    }

    func lastTimings() -> String? {
        lock.lock()
        defer { lock.unlock() }
        return lastTimingNote
    }

    private func makeJpeg(
        formatContext: UnsafeMutablePointer<AVFormatContext>,
        codecContext: UnsafeMutablePointer<AVCodecContext>,
        positionMs: Int64,
        maxWidth: Int32,
        exact: Bool
    ) -> Data? {
        let decodeStart = Date()
        func decode(_ context: UnsafeMutablePointer<AVCodecContext>) -> UnsafeMutablePointer<AVFrame>? {
            exact
                ? decodeExactFrame(formatContext: formatContext, codecContext: context, positionMs: max(0, positionMs))
                : decodeKeyframe(formatContext: formatContext, codecContext: context, positionMs: max(0, positionMs))
        }
        var decoded = decode(codecContext)
        // Fork: if the video chip can't decode this file, switch this picture-maker to software once.
        if decoded == nil, decoderKind == nil, usingHardware, !abortFlag.isSet {
            let reason = lastErrorMessage ?? "no frame"
            if openDecoder(hardware: false), let softwareContext = self.codecContext {
                decoderKind = "software (video chip failed: \(reason))"
                exactDecoderAtMs = Int64.min
                decoded = decode(softwareContext)
            }
        }
        let afterDecode = Date()
        stepTimings.append("\(exact ? "exact frame" : "jump+read+decode") \(Self.ms(decodeStart, afterDecode)) ms")
        guard let decodedFrame = decoded else { return nil }
        noteDecoderKind(isHardware: decodedFrame.pointee.format == AV_PIX_FMT_VIDEOTOOLBOX.rawValue)
        // Fork: shrink on the graphics chip first; only the small picture reaches the main processor.
        if let shrunk = chipShrunkFrame(of: decodedFrame, maxWidth: Int(max(16, maxWidth))) {
            let afterShrink = Date()
            stepTimings.append("chip shrink \(Self.ms(afterDecode, afterShrink)) ms")
            var small: UnsafeMutablePointer<AVFrame>? = shrunk.frame
            var original: UnsafeMutablePointer<AVFrame>? = decodedFrame
            let encoded = autoreleasepool { jpegData(from: shrunk.frame, maxWidth: Int(shrunk.frame.pointee.width)) }
            CVPixelBufferUnlockBaseAddress(shrunk.buffer, .readOnly)
            av_frame_free(&small)
            av_frame_free(&original)
            stepTimings.append("jpeg \(Self.ms(afterShrink, Date())) ms")
            guard let data = encoded else {
                lastErrorMessage = lastErrorMessage ?? "frame conversion failed"
                return nil
            }
            return data
        }
        // Video-chip frames live in GPU memory; copy them out before shrinking (the old way, heavier).
        guard let frame = softwareCopy(of: decodedFrame) else {
            var failed: UnsafeMutablePointer<AVFrame>? = decodedFrame
            av_frame_free(&failed)
            lastErrorMessage = lastErrorMessage ?? "video chip frame could not be copied"
            return nil
        }
        let afterCopy = Date()
        if usingHardware { stepTimings.append("copy \(Self.ms(afterDecode, afterCopy)) ms") }
        var framePointer: UnsafeMutablePointer<AVFrame>? = frame
        defer { av_frame_free(&framePointer) }
        let encoded = autoreleasepool { jpegData(from: frame, maxWidth: max(16, Int(maxWidth))) }
        stepTimings.append("shrink+jpeg \(Self.ms(afterCopy, Date())) ms")
        guard let data = encoded else {
            lastErrorMessage = lastErrorMessage ?? "frame conversion failed"
            return nil
        }
        return data
    }

    func describe() -> String? {
        lock.lock()
        defer { lock.unlock() }
        guard let videoDescription else { return nil }
        return videoDescription + "; decoding on " + (decoderKind ?? "unknown")
    }

    /// Fork: the video's length in ms once opened, or -1 (used to check a lighter copy is the same cut).
    func durationMs() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        guard let context = formatContext else { return -1 }
        let duration = context.pointee.duration
        guard duration > 0, duration != Self.noPtsValue else { return -1 }
        return duration / 1000
    }

    func lastError() -> String? {
        lock.lock()
        defer { lock.unlock() }
        return lastErrorMessage
    }

    func cancel() {
        abortFlag.set()
    }

    func close() {
        abortFlag.set()
        lock.lock()
        defer { lock.unlock() }
        releaseResources()
        releasePlacebo()
    }

    // MARK: Opening

    private func openIfNeeded() -> Bool {
        if formatContext != nil, codecContext != nil { return true }
        if didAttemptOpen { return false }
        didAttemptOpen = true

        // Fork: FFmpeg goes back to the original link (Torrentio/Comet) on every jump and gets
        // forwarded to TorBox again. Ask once where the file lives and open that directly.
        let direct = SeekPreviewLinkResolver.shared.directURL(for: url, headers: headers)
        inputURL = direct ?? url
        usingDirectLink = direct != nil

        var openResult: Int32 = 0
        var openedContext = openInput(format: nil, result: &openResult)
        if openedContext == nil, usingDirectLink, !abortFlag.isSet {
            InAppLogBridge.shared.warn(
                tag: "Player/SeekPreview/Link",
                message: "direct link didn't open (\(Self.describe(openResult))); using the normal link"
            )
            SeekPreviewLinkResolver.shared.forget(url)
            inputURL = url
            usingDirectLink = false
            openedContext = openInput(format: nil, result: &openResult)
        }
        if openedContext == nil, !abortFlag.isSet, let hls = av_find_input_format("hls") {
            openedContext = openInput(format: hls, result: &openResult)
        }
        guard let context = openedContext else {
            openErrorMessage = "open failed: \(Self.describe(openResult))"
            return false
        }
        var contextPointer: UnsafeMutablePointer<AVFormatContext>? = context

        var streamIndex = av_find_best_stream(context, AVMEDIA_TYPE_VIDEO, -1, -1, nil, 0)
        if streamIndex < 0 || !hasDecodableParameters(context, streamIndex) {
            _ = avformat_find_stream_info(context, nil)
            streamIndex = av_find_best_stream(context, AVMEDIA_TYPE_VIDEO, -1, -1, nil, 0)
        }
        guard streamIndex >= 0, let stream = context.pointee.streams[Int(streamIndex)],
              let parameters = stream.pointee.codecpar else {
            openErrorMessage = "no decodable video stream"
            contextPointer = context
            avformat_close_input(&contextPointer)
            return false
        }

        for index in 0..<Int(context.pointee.nb_streams) where index != Int(streamIndex) {
            context.pointee.streams[index]?.pointee.discard = AVDISCARD_ALL
        }

        formatContext = context
        videoStreamIndex = streamIndex
        // Fork: decode on the phone's video chip (VideoToolbox) — far less heat than the main
        // processor, especially for 4K HEVC. Falls back to software if that can't be set up.
        guard openDecoder(hardware: true) || openDecoder(hardware: false) else {
            formatContext = nil
            videoStreamIndex = -1
            contextPointer = context
            avformat_close_input(&contextPointer)
            return false
        }
        let codecName = String(cString: avcodec_get_name(parameters.pointee.codec_id))
        let transfer = parameters.pointee.color_trc
        let hdrFromDolby = Self.dolbyTransfer(profile: Self.dolbyVisionProfile(of: parameters),
                                              compatibility: Self.dolbyCompatibility(of: parameters))
        let hdr = transfer == AVCOL_TRC_SMPTE2084 ? "HDR10/PQ (tone-mapped)"
            : transfer == AVCOL_TRC_ARIB_STD_B67 ? "HLG (tone-mapped)"
            : hdrFromDolby == AVCOL_TRC_SMPTE2084 ? "HDR10/PQ from its Dolby Vision settings (the file doesn't say; tone-mapped)"
            : hdrFromDolby == AVCOL_TRC_ARIB_STD_B67 ? "HLG from its Dolby Vision settings (the file doesn't say; tone-mapped)"
            // Fork (12 Dec): no colour type in the file's header (Dexter said "SDR" but its frames are
            // HDR10): each picture says it, and the first one corrects this line.
            : transfer == AVCOL_TRC_UNSPECIFIED ? "colour type not in the file header (read from the pictures)"
            : "SDR"
        dolbyVisionProfile = Self.dolbyVisionProfile(of: parameters)
        dolbyCompatibility = Self.dolbyCompatibility(of: parameters)
        let dolbyVision = dolbyVisionProfile >= 0 ||
            parameters.pointee.codec_tag == Self.fourCC("dvh1") || parameters.pointee.codec_tag == Self.fourCC("dvhe")
        let dolbyNote: String
        if dolbyVisionProfile == 5 {
            dolbyNote = ", Dolby Vision profile 5 (colours worked out from Dolby's own data in each frame)"
        } else if dolbyVision {
            dolbyNote = ", Dolby Vision" + (dolbyVisionProfile >= 0 ? " profile \(dolbyVisionProfile)" : "") +
                (dolbyCompatibility >= 0 ? ".\(dolbyCompatibility)" : "") + " (pictures from its HDR10/HLG/SDR picture underneath)"
        } else {
            dolbyNote = ""
        }
        videoDescription = "\(parameters.pointee.width)x\(parameters.pointee.height) \(codecName), \(hdr)" +
            dolbyNote +
            ", colour space \(parameters.pointee.color_space.rawValue)"
        return true
    }

    /// Fork: (re)creates the video decoder, on the video chip when [hardware] is true.
    private func openDecoder(hardware: Bool) -> Bool {
        if codecContext != nil {
            avcodec_free_context(&codecContext)
            codecContext = nil
        }
        guard let context = formatContext,
              let parameters = context.pointee.streams[Int(videoStreamIndex)]?.pointee.codecpar,
              let decoder = avcodec_find_decoder(parameters.pointee.codec_id),
              let decoderContext = avcodec_alloc_context3(decoder) else {
            openErrorMessage = "no decodable video stream"
            return false
        }
        var decoderPointer: UnsafeMutablePointer<AVCodecContext>? = decoderContext
        guard avcodec_parameters_to_context(decoderContext, parameters) >= 0 else {
            openErrorMessage = "decoder parameters rejected"
            avcodec_free_context(&decoderPointer)
            return false
        }
        if hardware {
            var device: UnsafeMutablePointer<AVBufferRef>?
            let created = av_hwdevice_ctx_create(&device, AV_HWDEVICE_TYPE_VIDEOTOOLBOX, nil, nil, 0)
            guard created >= 0, device != nil else {
                openErrorMessage = "video chip not available: \(Self.describe(created))"
                hardwareStartError = openErrorMessage
                avcodec_free_context(&decoderPointer)
                return false
            }
            decoderContext.pointee.hw_device_ctx = av_buffer_ref(device)
            av_buffer_unref(&device)
            decoderContext.pointee.thread_count = 1
        } else {
            decoderContext.pointee.thread_count = 2
            decoderContext.pointee.thread_type = FF_THREAD_SLICE
        }
        let codecOpenResult = avcodec_open2(decoderContext, decoder, nil)
        guard codecOpenResult >= 0 else {
            openErrorMessage = "decoder could not be opened: \(Self.describe(codecOpenResult))"
            avcodec_free_context(&decoderPointer)
            return false
        }
        codecContext = decoderContext
        usingHardware = hardware
        return true
    }

    /// Fork: a CPU-memory copy of [frame] when it came from the video chip (the original is freed),
    /// otherwise [frame] itself. Also records which decoder produced the first picture.
    private func softwareCopy(of frame: UnsafeMutablePointer<AVFrame>) -> UnsafeMutablePointer<AVFrame>? {
        let isHardware = frame.pointee.format == AV_PIX_FMT_VIDEOTOOLBOX.rawValue
        noteDecoderKind(isHardware: isHardware)
        guard isHardware else { return frame }
        guard let copy = av_frame_alloc() else { return nil }
        var copyPointer: UnsafeMutablePointer<AVFrame>? = copy
        let result = av_hwframe_transfer_data(copy, frame, 0)
        guard result >= 0 else {
            lastErrorMessage = "video chip copy failed: \(Self.describe(result))"
            av_frame_free(&copyPointer)
            return nil
        }
        _ = av_frame_copy_props(copy, frame)
        var original: UnsafeMutablePointer<AVFrame>? = frame
        av_frame_free(&original)
        return copy
    }

    /// Fork: records which decoder produced the first picture (for the log).
    private func noteDecoderKind(isHardware: Bool) {
        guard decoderKind == nil else { return }
        if isHardware {
            decoderKind = "video chip"
        } else if usingHardware {
            decoderKind = "software (video chip passed it back)"
        } else if let hardwareStartError {
            decoderKind = "software (\(hardwareStartError))"
        } else {
            decoderKind = "software"
        }
    }

    /// Fork: a small copy of a video-chip frame, scaled on the graphics chip (VTPixelTransferSession)
    /// and wrapped as an FFmpeg frame that points into it (no copying). The buffer stays locked until
    /// the caller unlocks it. Nil (use the old way) for software frames or unusual pixel layouts.
    private func chipShrunkFrame(
        of frame: UnsafeMutablePointer<AVFrame>,
        maxWidth: Int
    ) -> (frame: UnsafeMutablePointer<AVFrame>, buffer: CVPixelBuffer)? {
        guard !chipShrinkOff, frame.pointee.format == AV_PIX_FMT_VIDEOTOOLBOX.rawValue,
              let raw = frame.pointee.data.3 else { return nil }
        let source = Unmanaged<CVPixelBuffer>.fromOpaque(UnsafeRawPointer(raw)).takeUnretainedValue()
        let pixelFormat = CVPixelBufferGetPixelFormatType(source)
        let ffmpegFormat: AVPixelFormat
        switch pixelFormat {
        case kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange:
            ffmpegFormat = AV_PIX_FMT_NV12
        case kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange, kCVPixelFormatType_420YpCbCr10BiPlanarFullRange:
            ffmpegFormat = AV_PIX_FMT_P010LE
        default:
            chipShrinkOff = true
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/Chip",
                message: "graphics-chip shrinking not used: unusual pixel layout \(pixelFormat); shrinking on the main processor"
            )
            return nil
        }
        let sourceWidth = Int(frame.pointee.width)
        let sourceHeight = Int(frame.pointee.height)
        guard sourceWidth > 0, sourceHeight > 0 else { return nil }
        var displayWidth = Double(sourceWidth)
        let sampleAspect = frame.pointee.sample_aspect_ratio
        if sampleAspect.num > 0, sampleAspect.den > 0 {
            displayWidth *= Double(sampleAspect.num) / Double(sampleAspect.den)
        }
        let scale = min(1.0, Double(maxWidth) / displayWidth)
        let targetWidth = max(2, Int((displayWidth * scale).rounded()) & ~1)
        let targetHeight = max(2, Int((Double(sourceHeight) * scale).rounded()) & ~1)

        if transferSession == nil {
            var created: VTPixelTransferSession?
            let status = VTPixelTransferSessionCreate(allocator: kCFAllocatorDefault, pixelTransferSessionOut: &created)
            guard status == noErr, let created else {
                chipShrinkOff = true
                InAppLogBridge.shared.warn(
                    tag: "Player/SeekPreview/Chip",
                    message: "graphics chip not available for shrinking (\(status)); shrinking on the main processor"
                )
                return nil
            }
            transferSession = created
        }
        guard let session = transferSession else { return nil }
        var destination: CVPixelBuffer?
        let attributes = [kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()] as CFDictionary
        let createStatus = CVPixelBufferCreate(
            kCFAllocatorDefault, targetWidth, targetHeight, pixelFormat, attributes, &destination
        )
        guard createStatus == kCVReturnSuccess, let destination else { return nil }
        // Same layout and colour tags as the source: the chip only scales, colours stay as they were.
        CVBufferPropagateAttachments(source, destination)
        let transferStatus = VTPixelTransferSessionTransferImage(session, from: source, to: destination)
        guard transferStatus == noErr else {
            chipShrinkOff = true
            InAppLogBridge.shared.warn(
                tag: "Player/SeekPreview/Chip",
                message: "graphics-chip shrinking failed (\(transferStatus)); shrinking on the main processor from now on"
            )
            return nil
        }
        guard CVPixelBufferLockBaseAddress(destination, .readOnly) == kCVReturnSuccess else { return nil }
        guard let luma = CVPixelBufferGetBaseAddressOfPlane(destination, 0),
              let chroma = CVPixelBufferGetBaseAddressOfPlane(destination, 1),
              let wrapper = av_frame_alloc() else {
            CVPixelBufferUnlockBaseAddress(destination, .readOnly)
            return nil
        }
        wrapper.pointee.width = Int32(targetWidth)
        wrapper.pointee.height = Int32(targetHeight)
        wrapper.pointee.format = ffmpegFormat.rawValue
        wrapper.pointee.data.0 = luma.assumingMemoryBound(to: UInt8.self)
        wrapper.pointee.data.1 = chroma.assumingMemoryBound(to: UInt8.self)
        wrapper.pointee.linesize.0 = Int32(CVPixelBufferGetBytesPerRowOfPlane(destination, 0))
        wrapper.pointee.linesize.1 = Int32(CVPixelBufferGetBytesPerRowOfPlane(destination, 1))
        // Colour range, transfer (HDR), colour space and Dolby side data, as on the big frame.
        _ = av_frame_copy_props(wrapper, frame)
        wrapper.pointee.sample_aspect_ratio = AVRational(num: 1, den: 1)
        // Fork: once per video size for the whole app run (each picture-maker logged it before).
        let chipNote = "\(sourceWidth)x\(sourceHeight)->\(targetWidth)x\(targetHeight)"
        Self.statsLock.lock()
        let firstForSize = Self.chipNotesLogged.insert(chipNote).inserted
        Self.statsLock.unlock()
        if !chipShrinkLogged, firstForSize {
            chipShrinkLogged = true
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/Chip",
                message: "pictures shrunk on the graphics chip: \(sourceWidth)x\(sourceHeight) -> \(targetWidth)x\(targetHeight), " +
                    "no full-size copy to the main processor (less heat)"
            )
        }
        return (wrapper, destination)
    }

    private func openInput(
        format: UnsafePointer<AVInputFormat>?,
        result: inout Int32
    ) -> UnsafeMutablePointer<AVFormatContext>? {
        guard let context = avformat_alloc_context() else {
            result = -12
            return nil
        }
        context.pointee.interrupt_callback.callback = { opaque in
            guard let opaque else { return 0 }
            return Unmanaged<SeekPreviewAbortFlag>.fromOpaque(opaque).takeUnretainedValue().isSet ? 1 : 0
        }
        context.pointee.interrupt_callback.opaque = Unmanaged.passUnretained(abortFlag).toOpaque()

        var options: OpaquePointer?
        defer { av_dict_free(&options) }
        _ = av_dict_set(&options, "rw_timeout", Self.ioTimeoutMicroseconds, 0)
        // Fork: ask for 1 MB at a time instead of "the rest of the file" (a picture needs a few
        // hundred KB; the rest used to be streamed and thrown away), on one kept-open connection.
        _ = av_dict_set(&options, "request_size", Self.requestSizeBytes, 0)
        _ = av_dict_set(&options, "multiple_requests", "1", 0)
        _ = av_dict_set(&options, "extension_picky", "0", 0)
        _ = av_dict_set(&options, "allowed_extensions", "ALL", 0)
        _ = av_dict_set(&options, "allowed_segment_extensions", "ALL", 0)
        var headerLines = ""
        for (name, value) in headers {
            if name.caseInsensitiveCompare("User-Agent") == .orderedSame {
                _ = av_dict_set(&options, "user_agent", value, 0)
            } else {
                headerLines += "\(name): \(value)\r\n"
            }
        }
        if !headerLines.isEmpty {
            _ = av_dict_set(&options, "headers", headerLines, 0)
        }

        var contextPointer: UnsafeMutablePointer<AVFormatContext>? = context
        result = avformat_open_input(&contextPointer, inputPath(), format, &options)
        return result >= 0 ? contextPointer : nil
    }

    private func inputPath() -> String {
        let address = inputURL ?? url
        if let parsed = URL(string: address), parsed.isFileURL {
            return parsed.path
        }
        return address
    }

    private func hasDecodableParameters(
        _ context: UnsafeMutablePointer<AVFormatContext>,
        _ streamIndex: Int32
    ) -> Bool {
        guard let parameters = context.pointee.streams[Int(streamIndex)]?.pointee.codecpar else { return false }
        return parameters.pointee.codec_id != AV_CODEC_ID_NONE && parameters.pointee.width > 0
    }

    // MARK: Decoding

    private func decodeKeyframe(
        formatContext: UnsafeMutablePointer<AVFormatContext>,
        codecContext: UnsafeMutablePointer<AVCodecContext>,
        positionMs: Int64
    ) -> UnsafeMutablePointer<AVFrame>? {
        guard let stream = formatContext.pointee.streams[Int(videoStreamIndex)] else { return nil }

        exactDecoderAtMs = Int64.min
        guard seek(formatContext: formatContext, stream: stream, positionMs: positionMs) else { return nil }
        avcodec_flush_buffers(codecContext)

        guard let packet = av_packet_alloc() else { return nil }
        var packetPointer: UnsafeMutablePointer<AVPacket>? = packet
        defer { av_packet_free(&packetPointer) }
        guard let frame = av_frame_alloc() else { return nil }
        var framePointer: UnsafeMutablePointer<AVFrame>? = frame

        var videoPackets = 0
        while videoPackets < Self.maxVideoPacketsPerFrame, !abortFlag.isSet {
            let readResult = av_read_frame(formatContext, packet)
            if readResult < 0 {
                lastErrorMessage = "read failed: \(Self.describe(readResult))"
                break
            }
            defer { av_packet_unref(packet) }
            guard packet.pointee.stream_index == videoStreamIndex else { continue }
            videoPackets += 1
            let isKeyframe = packet.pointee.flags & AV_PKT_FLAG_KEY != 0
            if !isKeyframe, videoPackets < Self.packetsBeforeIgnoringKeyFlag { continue }

            _ = avcodec_send_packet(codecContext, packet)
            if avcodec_receive_frame(codecContext, frame) >= 0 {
                lastFrameMsValue = frameMs(frame, stream: stream)
                return frame
            }
            _ = avcodec_send_packet(codecContext, nil)
            let drainResult = avcodec_receive_frame(codecContext, frame)
            if drainResult >= 0 {
                lastFrameMsValue = frameMs(frame, stream: stream)
                return frame
            }
            lastErrorMessage = "decoder produced no frame: \(Self.describe(drainResult))"
            break
        }
        if abortFlag.isSet {
            lastErrorMessage = "cancelled"
        } else if videoPackets >= Self.maxVideoPacketsPerFrame {
            lastErrorMessage = "no keyframe within \(videoPackets) packets"
        }
        av_frame_free(&framePointer)
        return nil
    }

    /// Fork: the frame's time in ms from the start of the video, or -1.
    private func frameMs(_ frame: UnsafeMutablePointer<AVFrame>, stream: UnsafeMutablePointer<AVStream>) -> Int64 {
        var pts = frame.pointee.best_effort_timestamp
        if pts == Self.noPtsValue { pts = frame.pointee.pts }
        guard pts != Self.noPtsValue else { return -1 }
        if stream.pointee.start_time != Self.noPtsValue { pts -= stream.pointee.start_time }
        return av_rescale_q(pts, stream.pointee.time_base, AVRational(num: 1, den: 1000))
    }

    /// Fork: jumps to the full picture at or before [positionMs], asking the server for about one
    /// full picture's worth of data first.
    private func seek(
        formatContext: UnsafeMutablePointer<AVFormatContext>,
        stream: UnsafeMutablePointer<AVStream>,
        positionMs: Int64
    ) -> Bool {
        let timeBase = stream.pointee.time_base
        var target = av_rescale_q(positionMs, AVRational(num: 1, den: 1000), timeBase)
        if stream.pointee.start_time != Self.noPtsValue {
            target += stream.pointee.start_time
        }
        tuneRequestSize(formatContext: formatContext, stream: stream, target: target)
        if av_seek_frame(formatContext, videoStreamIndex, target, AVSEEK_FLAG_BACKWARD) < 0 {
            var globalTarget = positionMs * 1000
            if formatContext.pointee.start_time != Self.noPtsValue {
                globalTarget += formatContext.pointee.start_time
            }
            let globalResult = av_seek_frame(formatContext, -1, globalTarget, AVSEEK_FLAG_BACKWARD)
            guard globalResult >= 0 else {
                lastErrorMessage = "seek failed: \(Self.describe(globalResult))"
                return false
            }
        }
        return true
    }

    /// Fork: sets how much each server request asks for: the exact size of the full picture when the
    /// file's index lists it (MP4), otherwise a little more than the last pictures needed (MKV), so a
    /// picture comes in one request instead of several 1 MB pieces one after another.
    private func tuneRequestSize(
        formatContext: UnsafeMutablePointer<AVFormatContext>,
        stream: UnsafeMutablePointer<AVStream>,
        target: Int64
    ) {
        let address = inputURL ?? url
        guard !requestTuningOff, address.hasPrefix("http"),
              let io = formatContext.pointee.pb, let opaque = io.pointee.opaque else { return }
        var wanted: Int64
        var why: String
        if let entry = avformat_index_get_entry_from_timestamp(stream, target, AVSEEK_FLAG_BACKWARD),
           entry.pointee.size > 0 {
            wanted = Int64(entry.pointee.size) + 64 * 1024
            why = "size from the file's index"
        } else if !recentPictureBytes.isEmpty {
            let average = recentPictureBytes.reduce(0, +) / Int64(recentPictureBytes.count)
            wanted = average + average / 4
            why = "average of the last \(recentPictureBytes.count) pictures"
        } else {
            let width = stream.pointee.codecpar?.pointee.width ?? 0
            wanted = width > 2000 ? 3 * 1024 * 1024 : 1024 * 1024
            why = "first guess for \(width > 2000 ? "4K" : "this size")"
        }
        wanted = min(Self.maxRequestBytes, max(Self.minRequestBytes, wanted))
        guard abs(wanted - currentRequestBytes) > currentRequestBytes / 8 else { return }
        // 1 = AV_OPT_SEARCH_CHILDREN: the option lives on the HTTP connection inside the reader.
        let result = av_opt_set(opaque, "request_size", "\(wanted)", 1)
        if result >= 0 {
            requestNote = "asks \(currentRequestBytes / 1024) -> \(wanted / 1024) KB per request (\(why))"
            currentRequestBytes = wanted
        } else {
            requestTuningOff = true
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/Request",
                message: "request size can't be changed here (\(Self.describe(result))); staying at \(currentRequestBytes / 1024) KB"
            )
        }
    }

    /// Fork: the frame at exactly [positionMs]: from the full picture before it, decoding forward
    /// (or carrying on from the last exact frame when it's up to 6 s earlier).
    private func decodeExactFrame(
        formatContext: UnsafeMutablePointer<AVFormatContext>,
        codecContext: UnsafeMutablePointer<AVCodecContext>,
        positionMs: Int64
    ) -> UnsafeMutablePointer<AVFrame>? {
        guard let stream = formatContext.pointee.streams[Int(videoStreamIndex)] else { return nil }
        let carryOn = exactDecoderAtMs != Int64.min && positionMs > exactDecoderAtMs &&
            positionMs - exactDecoderAtMs <= Self.exactCarryOnMs
        exactDecoderAtMs = Int64.min
        if !carryOn {
            guard seek(formatContext: formatContext, stream: stream, positionMs: positionMs) else { return nil }
            avcodec_flush_buffers(codecContext)
        }
        guard let packet = av_packet_alloc() else { return nil }
        var packetPointer: UnsafeMutablePointer<AVPacket>? = packet
        defer { av_packet_free(&packetPointer) }
        guard let frame = av_frame_alloc() else { return nil }
        var framePointer: UnsafeMutablePointer<AVFrame>? = frame
        var videoPackets = 0
        var flushed = false
        while !abortFlag.isSet {
            // Frames already decoded first (the decoder can hold a few after the last exact picture).
            while avcodec_receive_frame(codecContext, frame) >= 0 {
                let at = frameMs(frame, stream: stream)
                if at >= 0, at + 20 >= positionMs {
                    lastFrameMsValue = at
                    exactDecoderAtMs = flushed ? Int64.min : at
                    return frame
                }
                av_frame_unref(frame)
            }
            if flushed || videoPackets >= Self.maxPacketsForExactFrame { break }
            let readResult = av_read_frame(formatContext, packet)
            if readResult < 0 {
                // End of file or a read error: let the decoder hand over what it still has.
                lastErrorMessage = "read failed: \(Self.describe(readResult))"
                _ = avcodec_send_packet(codecContext, nil)
                flushed = true
                continue
            }
            if packet.pointee.stream_index == videoStreamIndex {
                videoPackets += 1
                _ = avcodec_send_packet(codecContext, packet)
            }
            av_packet_unref(packet)
        }
        if abortFlag.isSet {
            lastErrorMessage = "cancelled"
        } else if videoPackets >= Self.maxPacketsForExactFrame {
            lastErrorMessage = "exact frame not reached within \(videoPackets) packets"
        }
        av_frame_free(&framePointer)
        return nil
    }

    private static func describe(_ code: Int32) -> String {
        var buffer = [CChar](repeating: 0, count: 128)
        _ = av_strerror(code, &buffer, buffer.count)
        return "\(String(cString: buffer)) (\(code))"
    }

    // MARK: Conversion

    private func jpegData(from frame: UnsafeMutablePointer<AVFrame>, maxWidth: Int) -> Data? {
        let sourceWidth = frame.pointee.width
        let sourceHeight = frame.pointee.height
        guard sourceWidth > 0, sourceHeight > 0 else { return nil }

        var displayWidth = Double(sourceWidth)
        let sampleAspect = frame.pointee.sample_aspect_ratio
        if sampleAspect.num > 0, sampleAspect.den > 0 {
            displayWidth *= Double(sampleAspect.num) / Double(sampleAspect.den)
        }
        let scale = min(1.0, Double(maxWidth) / displayWidth)
        let targetWidth = max(2, Int32((displayWidth * scale).rounded()) & ~1)
        let targetHeight = max(2, Int32((Double(sourceHeight) * scale).rounded()) & ~1)
        // Fork (12 Dec): the header didn't say the colour type, or said SDR while the frames are HDR
        // (Dexter): the frames decide what the log says.
        if let description = videoDescription, !colourTypeFromFrames {
            colourTypeFromFrames = true
            let frameType: String? = frame.pointee.color_trc == AVCOL_TRC_SMPTE2084 ? "HDR10/PQ"
                : frame.pointee.color_trc == AVCOL_TRC_ARIB_STD_B67 ? "HLG" : nil
            let unknown = "colour type not in the file header (read from the pictures)"
            if description.contains(unknown) {
                videoDescription = description.replacingOccurrences(of: unknown, with: (frameType.map { "\($0) (from the pictures; tone-mapped)" } ?? "SDR"))
            } else if let frameType, description.contains(", SDR") {
                videoDescription = description.replacingOccurrences(of: ", SDR", with: ", \(frameType) (the file header said SDR; the pictures are \(frameType); tone-mapped)")
            }
        }
        // Fork: no Dolby configuration in the file, but the frames carry Dolby data and there's no
        // HDR10/HLG picture underneath: that's profile 5 too.
        if dolbyVisionProfile < 0,
           frame.pointee.color_trc != AVCOL_TRC_SMPTE2084,
           frame.pointee.color_trc != AVCOL_TRC_ARIB_STD_B67,
           av_frame_get_side_data(frame, AV_FRAME_DATA_DOVI_RPU_BUFFER) != nil ||
           av_frame_get_side_data(frame, AV_FRAME_DATA_DOVI_METADATA) != nil {
            dolbyVisionProfile = 5
            videoDescription = (videoDescription ?? "") +
                ", Dolby Vision found in the frames with no normal picture underneath (profile 5: colours from Dolby's data)"
        }
        // Fork: HDR10 / HLG / Dolby Vision pictures from the player's own colour engine (libplacebo), so
        // they get the same colours as the video. The hand-made conversions below are the fallback.
        let placeboDolbyTransfer = Self.dolbyTransfer(profile: dolbyVisionProfile, compatibility: dolbyCompatibility)
        var placeboTransfer = frame.pointee.color_trc
        if placeboTransfer != AVCOL_TRC_SMPTE2084, placeboTransfer != AVCOL_TRC_ARIB_STD_B67 {
            placeboTransfer = placeboDolbyTransfer
        }
        if dolbyVisionProfile == 5 || placeboTransfer == AVCOL_TRC_SMPTE2084 || placeboTransfer == AVCOL_TRC_ARIB_STD_B67 {
            if !placeboRetained {
                placeboRetained = true
                SeekPreviewPlacebo.shared.retain()
            }
            if let picture = SeekPreviewPlacebo.shared.jpeg(
                from: frame,
                width: Int(targetWidth),
                height: Int(targetHeight),
                dolbyProfile: dolbyVisionProfile,
                transferHint: placeboTransfer
            ) {
                return picture
            }
        }
        if dolbyVisionProfile == 5 {
            // Fork: real colours using Dolby's per-frame instructions; black and white if they're missing.
            if !dolbyColourOff, let colour = dolbyColourJpegData(from: frame, width: Int(targetWidth), height: Int(targetHeight)) {
                return colour
            }
            return greyJpegData(from: frame, width: targetWidth, height: targetHeight)
        }
        // Fork: Dolby Vision 7/8 files often don't say they're HDR; their Dolby settings do.
        let dolbyTransfer = Self.dolbyTransfer(profile: dolbyVisionProfile, compatibility: dolbyCompatibility)
        // Fork: HDR pictures straight from the 10-bit picture, with the wide HDR colours turned into
        // normal colours and only the bright parts toned down (before they came out grey and dull).
        var hdrTransfer = frame.pointee.color_trc
        if hdrTransfer != AVCOL_TRC_SMPTE2084, hdrTransfer != AVCOL_TRC_ARIB_STD_B67 { hdrTransfer = dolbyTransfer }
        if hdrTransfer == AVCOL_TRC_SMPTE2084 || hdrTransfer == AVCOL_TRC_ARIB_STD_B67,
           let colour = hdrColourJpegData(
               from: frame, width: Int(targetWidth), height: Int(targetHeight), hlg: hdrTransfer == AVCOL_TRC_ARIB_STD_B67
           ) {
            return colour
        }

        guard let scaler = sws_getContext(
            sourceWidth,
            sourceHeight,
            AVPixelFormat(rawValue: frame.pointee.format),
            targetWidth,
            targetHeight,
            AV_PIX_FMT_BGRA,
            Self.swsBilinear,
            nil,
            nil,
            nil
        ) else {
            lastErrorMessage = "unsupported pixel format \(frame.pointee.format)"
            return nil
        }
        defer { sws_freeContext(scaler) }

        let wideGamut = frame.pointee.colorspace == AVCOL_SPC_BT2020_NCL || frame.pointee.colorspace == AVCOL_SPC_BT2020_CL ||
            (dolbyTransfer != AVCOL_TRC_UNSPECIFIED && frame.pointee.colorspace == AVCOL_SPC_UNSPECIFIED)
        let colorspace = wideGamut ? Self.swsColorspaceBt2020
            : (sourceHeight >= 720 ? Self.swsColorspaceItu709 : Self.swsColorspaceItu601)
        if let coefficients = sws_getCoefficients(colorspace) {
            let fullRange: Int32 = frame.pointee.color_range == AVCOL_RANGE_JPEG ? 1 : 0
            _ = sws_setColorspaceDetails(scaler, coefficients, fullRange, coefficients, 1, 0, 1 << 16, 1 << 16)
        }

        guard let output = av_frame_alloc() else { return nil }
        var outputPointer: UnsafeMutablePointer<AVFrame>? = output
        defer { av_frame_free(&outputPointer) }
        output.pointee.width = targetWidth
        output.pointee.height = targetHeight
        output.pointee.format = AV_PIX_FMT_BGRA.rawValue
        guard av_frame_get_buffer(output, 0) >= 0 else { return nil }
        let scaleResult = sws_scale_frame(scaler, output, frame)
        guard scaleResult >= 0, let pixels = output.pointee.data.0 else {
            lastErrorMessage = "scaling failed: \(Self.describe(scaleResult))"
            return nil
        }

        // Fork: HDR (PQ / HLG) frames look grey and washed out as plain 8-bit; map them to normal
        // brightness and contrast, like the picture on screen.
        var transfer = frame.pointee.color_trc
        if transfer != AVCOL_TRC_SMPTE2084, transfer != AVCOL_TRC_ARIB_STD_B67, dolbyTransfer != AVCOL_TRC_UNSPECIFIED {
            transfer = dolbyTransfer
        }
        if transfer == AVCOL_TRC_SMPTE2084 || transfer == AVCOL_TRC_ARIB_STD_B67 {
            Self.applyTable(
                pixels,
                width: Int(targetWidth),
                height: Int(targetHeight),
                stride: Int(output.pointee.linesize.0),
                table: transfer == AVCOL_TRC_SMPTE2084 ? Self.pqTable : Self.hlgTable
            )
        }

        let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.noneSkipFirst.rawValue
        guard let bitmapContext = CGContext(
            data: pixels,
            width: Int(targetWidth),
            height: Int(targetHeight),
            bitsPerComponent: 8,
            bytesPerRow: Int(output.pointee.linesize.0),
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: bitmapInfo
        ), let image = bitmapContext.makeImage() else { return nil }
        return UIImage(cgImage: image).jpegData(compressionQuality: 0.82)
    }

    // MARK: HDR to normal (fork)

    /// Fork: the Dolby Vision profile in the file's Dolby configuration (its third byte), or -1.
    private static func dolbyVisionProfile(of parameters: UnsafeMutablePointer<AVCodecParameters>) -> Int {
        let count = Int(parameters.pointee.nb_coded_side_data)
        guard count > 0, let entries = parameters.pointee.coded_side_data else { return -1 }
        for index in 0..<count {
            let entry = entries[index]
            if entry.type == AV_PKT_DATA_DOVI_CONF, entry.size >= 3, let data = entry.data {
                return Int(data[2])
            }
        }
        return -1
    }

    /// Fork: BT.2020 -> BT.709 colours (linear light).
    private static let wideToNormalMatrix: [Double] = [1.6605, -0.5876, -0.0728,
                                                       -0.1246, 1.1329, -0.0083,
                                                       -0.0182, -0.1006, 1.1187]

    /// Fork: SDR-white-relative light (0-1) -> gamma byte, indexed by square root for dark detail.
    private static let normalToGamma: [UInt8] = (0..<4096).map { index in
        let root = Double(index) / 4095
        return UInt8(min(255, max(0, (pow(root * root, 1 / 2.2) * 255).rounded())))
    }

    /// HLG signal (0-1) -> light (0-1 = 0-10000 nits, for a 1000-nit display), 4096 steps.
    private static let hlgToLight: [Double] = (0..<4096).map { index in
        let signal = Double(index) / 4095
        let a = 0.17883277, b = 0.28466892, c = 0.55991073
        let scene = signal <= 0.5 ? signal * signal / 3 : (exp((signal - c) / a) + b) / 12
        return pow(scene, 1.2) * 0.1
    }

    /**
     * Fork: how bright parts are toned down, per pixel by its brightest channel (so colours keep their
     * saturation): unchanged up to 75% of normal white, then rolled off smoothly to white at the
     * film's peak. Table over 0...peak (in units of normal white), giving the factor to multiply by.
     */
    private static func toneFactors(peak: Double) -> [Double] {
        let knee = 0.75
        return (0..<4096).map { index in
            let x = max(1e-6, Double(index) / 4095 * peak)
            if x <= knee { return 1 }
            let y = knee + (1 - knee) * tanh((x - knee) / (1 - knee))
            return y / x
        }
    }

    /// Fork: one pixel of linear BT.709 light (units of normal white) -> BGRA bytes at [target].
    @inline(__always)
    private static func writeNormalPixel(
        _ red: Double, _ green: Double, _ blue: Double,
        tone: UnsafeBufferPointer<Double>, peak: Double,
        gamma: UnsafeBufferPointer<UInt8>, out: UnsafeMutableBufferPointer<UInt8>, target: Int
    ) -> (UInt8, UInt8, UInt8) {
        let r = max(0, red), g = max(0, green), b = max(0, blue)
        let brightest = max(r, g, b)
        let factor = brightest <= 0.75 ? 1 : tone[min(4095, Int(brightest / peak * 4095))]
        let rr = gamma[Int(min(1, r * factor).squareRoot() * 4095)]
        let gg = gamma[Int(min(1, g * factor).squareRoot() * 4095)]
        let bb = gamma[Int(min(1, b * factor).squareRoot() * 4095)]
        out[target] = bb
        out[target + 1] = gg
        out[target + 2] = rr
        return (rr, gg, bb)
    }

    /**
     * Fork: a picture of an HDR10 / HLG frame in normal colours: Y'CbCr -> R'G'B' (BT.2020 or BT.709
     * weights), PQ or HLG -> light, BT.2020 -> BT.709 colours, bright parts rolled off. Nil for
     * pixel layouts other than NV12 / P010 (then the old way is used).
     */
    private func hdrColourJpegData(
        from frame: UnsafeMutablePointer<AVFrame>, width: Int, height: Int, hlg: Bool
    ) -> Data? {
        let format = frame.pointee.format
        let tenBit = format == AV_PIX_FMT_P010LE.rawValue
        guard tenBit || format == AV_PIX_FMT_NV12.rawValue,
              let lumaPlane = frame.pointee.data.0, let chromaPlane = frame.pointee.data.1 else { return nil }
        let start = Date()
        let narrowWeights = frame.pointee.colorspace == AVCOL_SPC_BT709
        // BT.2020 (or BT.709) Y'CbCr -> R'G'B'.
        let kr = narrowWeights ? 1.5748 : 1.4746
        let kgb = narrowWeights ? 0.1873 : 0.16455
        let kgr = narrowWeights ? 0.4681 : 0.57135
        let kb = narrowWeights ? 1.8556 : 1.8814
        let fullRange = frame.pointee.color_range == AVCOL_RANGE_JPEG
        let maxCode = tenBit ? 1023.0 : 255.0
        let lumaBlack = fullRange ? 0 : (tenBit ? 64.0 : 16.0)
        let lumaRange = fullRange ? maxCode : (tenBit ? 876.0 : 219.0)
        let chromaMid = tenBit ? 512.0 : 128.0
        let chromaRange = fullRange ? maxCode : (tenBit ? 896.0 : 224.0)
        let m = narrowWeights ? [1.0, 0, 0, 0, 1, 0, 0, 0, 1] : Self.wideToNormalMatrix
        let peak = (hlg ? 1000.0 : 1000.0) / 203
        let tone = Self.toneFactors(peak: peak)
        let sourceWidth = Int(frame.pointee.width)
        let sourceHeight = Int(frame.pointee.height)
        let lumaStride = Int(frame.pointee.linesize.0)
        let chromaStride = Int(frame.pointee.linesize.1)
        let bytesPerRow = width * 4
        var pixels = [UInt8](repeating: 255, count: bytesPerRow * height)
        var colourSum = 0
        var colourSamples = 0
        let toLight = hlg ? Self.hlgToLight : Self.pqToLight
        toLight.withUnsafeBufferPointer { curve in
            tone.withUnsafeBufferPointer { toneTable in
                Self.normalToGamma.withUnsafeBufferPointer { gamma in
                    pixels.withUnsafeMutableBufferPointer { out in
                        for row in 0..<height {
                            let sy = min(sourceHeight - 1, row * sourceHeight / height)
                            let lumaRow = UnsafeRawPointer(lumaPlane + sy * lumaStride)
                            let chromaRow = UnsafeRawPointer(chromaPlane + (sy / 2) * chromaStride)
                            for column in 0..<width {
                                let sx = min(sourceWidth - 1, column * sourceWidth / width)
                                let yv: Double, uv: Double, vv: Double
                                if tenBit {
                                    yv = Double(lumaRow.load(fromByteOffset: sx * 2, as: UInt16.self) >> 6)
                                    uv = Double(chromaRow.load(fromByteOffset: (sx / 2) * 4, as: UInt16.self) >> 6)
                                    vv = Double(chromaRow.load(fromByteOffset: (sx / 2) * 4 + 2, as: UInt16.self) >> 6)
                                } else {
                                    yv = Double(lumaRow.load(fromByteOffset: sx, as: UInt8.self))
                                    uv = Double(chromaRow.load(fromByteOffset: (sx / 2) * 2, as: UInt8.self))
                                    vv = Double(chromaRow.load(fromByteOffset: (sx / 2) * 2 + 1, as: UInt8.self))
                                }
                                let y = (yv - lumaBlack) / lumaRange
                                let cb = (uv - chromaMid) / chromaRange
                                let cr = (vv - chromaMid) / chromaRange
                                let rs = min(1, max(0, y + kr * cr))
                                let gs = min(1, max(0, y - kgb * cb - kgr * cr))
                                let bs = min(1, max(0, y + kb * cb))
                                let l0 = curve[Int(rs * 4095)] * 10000 / 203
                                let l1 = curve[Int(gs * 4095)] * 10000 / 203
                                let l2 = curve[Int(bs * 4095)] * 10000 / 203
                                let target = (row * width + column) * 4
                                let written = Self.writeNormalPixel(
                                    m[0] * l0 + m[1] * l1 + m[2] * l2,
                                    m[3] * l0 + m[4] * l1 + m[5] * l2,
                                    m[6] * l0 + m[7] * l1 + m[8] * l2,
                                    tone: toneTable, peak: peak, gamma: gamma, out: out, target: target
                                )
                                if row % 8 == 0, column % 8 == 0 {
                                    colourSum += Int(max(written.0, written.1, written.2)) - Int(min(written.0, written.1, written.2))
                                    colourSamples += 1
                                }
                            }
                        }
                    }
                }
            }
        }
        guard let data = Self.bgraJpeg(pixels, width: width, height: height) else { return nil }
        if !hdrColourLogged {
            hdrColourLogged = true
            let colourfulness = colourSamples > 0 ? colourSum * 100 / (colourSamples * 255) : 0
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/HDR",
                message: "\(hlg ? "HLG" : "HDR10/PQ") picture in normal colours in \(Int(Date().timeIntervalSince(start) * 1000)) ms " +
                    "(\(tenBit ? 10 : 8)-bit, \(narrowWeights ? "BT.709" : "BT.2020 -> BT.709") colours, " +
                    "colourfulness \(colourfulness)% (0% = black and white))"
            )
        }
        return data
    }

    /// Fork: BGRA bytes -> JPEG.
    private static func bgraJpeg(_ pixels: [UInt8], width: Int, height: Int) -> Data? {
        guard let provider = CGDataProvider(data: Data(pixels) as CFData),
              let image = CGImage(
                  width: width, height: height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: width * 4,
                  space: CGColorSpaceCreateDeviceRGB(),
                  bitmapInfo: CGBitmapInfo(rawValue: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.noneSkipFirst.rawValue),
                  provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent
              ) else { return nil }
        return UIImage(cgImage: image).jpegData(compressionQuality: 0.82)
    }

    /// Fork: Dolby's compatibility id (8th byte of the Dolby configuration), or -1.
    private static func dolbyCompatibility(of parameters: UnsafeMutablePointer<AVCodecParameters>) -> Int {
        let count = Int(parameters.pointee.nb_coded_side_data)
        guard count > 0, let entries = parameters.pointee.coded_side_data else { return -1 }
        for index in 0..<count {
            let entry = entries[index]
            if entry.type == AV_PKT_DATA_DOVI_CONF, entry.size >= 8, let data = entry.data {
                return Int(data[7])
            }
        }
        return -1
    }

    /// Fork: the HDR kind of a Dolby Vision 7/8 file's picture underneath (when the file itself doesn't
    /// say): 7, 8.1 and 8.6 are HDR10 (PQ), 8.4 is HLG. Unspecified otherwise.
    private static func dolbyTransfer(profile: Int, compatibility: Int) -> AVColorTransferCharacteristic {
        switch (profile, compatibility) {
        case (7, _), (8, 1), (8, 6): return AVCOL_TRC_SMPTE2084
        case (8, 4): return AVCOL_TRC_ARIB_STD_B67
        default: return AVCOL_TRC_UNSPECIFIED
        }
    }

    /// Reads [count] elements of a C array (imported as a tuple).
    private static func elements<Tuple, Element>(_ tuple: Tuple, _ type: Element.Type, _ count: Int) -> [Element] {
        withUnsafeBytes(of: tuple) { raw in
            (0..<count).map { raw.load(fromByteOffset: $0 * MemoryLayout<Element>.stride, as: Element.self) }
        }
    }

    private static func ratio(_ value: AVRational) -> Double {
        value.den == 0 ? 0 : Double(value.num) / Double(value.den)
    }

    /// One component's reshaping curve from Dolby's data, in plain numbers.
    private struct DolbyCurve {
        var pivots: [Double] = []
        var isMMR: [Bool] = []
        var poly: [Double] = []      // piece * 3 + power
        var mmrOrder: [Int] = []
        var mmrConstant: [Double] = []
        var mmr: [Double] = []       // piece * 21 + (order - 1) * 7 + term
    }

    /// PQ signal (0-1) -> light (0-1 = 0-10000 nits), 4096 steps.
    private static let pqToLight: [Double] = (0..<4096).map { index in
        let signal = Double(index) / 4095
        let m1 = 2610.0 / 16384.0, m2 = 2523.0 / 4096.0 * 128.0
        let c1 = 3424.0 / 4096.0, c2 = 2413.0 / 4096.0 * 32.0, c3 = 2392.0 / 4096.0 * 32.0
        let p = pow(signal, 1 / m2)
        return pow(max(p - c1, 0) / (c2 - c3 * p), 1 / m1)
    }

    /**
     * Fork: a colour picture for Dolby Vision profile 5. Its picture is stored in Dolby's IPT colours,
     * which look green and pink if shown as normal video. Like the player does, this uses Dolby's
     * instructions carried in each frame: reshape each channel (curves), turn IPT into LMS light,
     * then into normal RGB colours and brightness. Nil if the frame has no Dolby data or an unusual
     * pixel layout (then the picture is black and white).
     */
    private func dolbyColourJpegData(from frame: UnsafeMutablePointer<AVFrame>, width: Int, height: Int) -> Data? {
        let format = frame.pointee.format
        let tenBit = format == AV_PIX_FMT_P010LE.rawValue
        guard tenBit || format == AV_PIX_FMT_NV12.rawValue else {
            noteDolbyColour("not used: unusual pixel layout \(format)", off: true)
            return nil
        }
        guard let side = av_frame_get_side_data(frame, AV_FRAME_DATA_DOVI_METADATA), let rawData = side.pointee.data else {
            noteDolbyColour("not used: this frame carries no Dolby colour data (black and white instead)", off: false)
            return nil
        }
        guard let lumaPlane = frame.pointee.data.0, let chromaPlane = frame.pointee.data.1 else { return nil }
        let start = Date()
        let base = UnsafeRawPointer(rawData)
        let meta = base.assumingMemoryBound(to: AVDOVIMetadata.self).pointee
        let header = (base + meta.header_offset).assumingMemoryBound(to: AVDOVIRpuDataHeader.self).pointee
        let mapping = (base + meta.mapping_offset).assumingMemoryBound(to: AVDOVIDataMapping.self).pointee
        let colour = (base + meta.color_offset).assumingMemoryBound(to: AVDOVIColorMetadata.self).pointee

        let bitDepth = max(8, min(16, Int(header.bl_bit_depth)))
        let pivotScale = 1.0 / Double((1 << bitDepth) - 1)
        let coefScale = 1.0 / Double(1 << Int(min(header.coef_log2_denom, 62)))
        let rawCurves = Self.elements(mapping.curves, AVDOVIReshapingCurve.self, 3)
        var curves: [DolbyCurve] = []
        for raw in rawCurves {
            var curve = DolbyCurve()
            let pieces = max(1, min(Int(raw.num_pivots), 9) - 1)
            curve.pivots = Self.elements(raw.pivots, UInt16.self, 9).prefix(pieces + 1).map { Double($0) * pivotScale }
            let methods = Self.elements(raw.mapping_idc, AVDOVIMappingMethod.self, 8)
            let polyOrder = Self.elements(raw.poly_order, UInt8.self, 8)
            let polyCoef = Self.elements(raw.poly_coef, Int64.self, 24)
            let mmrOrder = Self.elements(raw.mmr_order, UInt8.self, 8)
            let mmrConstant = Self.elements(raw.mmr_constant, Int64.self, 8)
            let mmrCoef = Self.elements(raw.mmr_coef, Int64.self, 168)
            for piece in 0..<pieces {
                let isMMR = methods[piece].rawValue == AV_DOVI_MAPPING_MMR.rawValue
                curve.isMMR.append(isMMR)
                for power in 0..<3 {
                    curve.poly.append(power <= Int(polyOrder[piece]) ? Double(polyCoef[piece * 3 + power]) * coefScale : 0)
                }
                curve.mmrOrder.append(max(1, min(3, Int(mmrOrder[piece]))))
                curve.mmrConstant.append(Double(mmrConstant[piece]) * coefScale)
                for index in 0..<21 { curve.mmr.append(Double(mmrCoef[piece * 21 + index]) * coefScale) }
            }
            curves.append(curve)
        }
        guard curves.count == 3 else { return nil }
        let nonlinear = Self.elements(colour.ycc_to_rgb_matrix, AVRational.self, 9).map(Self.ratio)
        let offset = Self.elements(colour.ycc_to_rgb_offset, AVRational.self, 3).map(Self.ratio)
        let toLms = Self.elements(colour.rgb_to_lms_matrix, AVRational.self, 9).map(Self.ratio)
        // BT.2020 LMS -> RGB (Hunt-Pointer-Estevez, no crosstalk), as the player uses; then BT.2020 -> BT.709.
        let lmsToRgb: [Double] = [3.06441879, -2.16597676, 0.10155818,
                                  -0.65612108, 1.78554118, -0.12943749,
                                  0.01736321, -0.04725154, 1.03004253]
        let wideToNormal: [Double] = [1.6605, -0.5876, -0.0728,
                                      -0.1246, 1.1329, -0.0083,
                                      -0.0182, -0.1006, 1.1187]
        func multiply(_ a: [Double], _ b: [Double]) -> [Double] {
            var out = [Double](repeating: 0, count: 9)
            for row in 0..<3 { for col in 0..<3 { for k in 0..<3 { out[row * 3 + col] += a[row * 3 + k] * b[k * 3 + col] } } }
            return out
        }
        let toRgb = multiply(wideToNormal, multiply(lmsToRgb, toLms))
        let maxPq = Int(colour.source_max_pq)
        let peakNits = maxPq > 0 ? Self.pqToLight[min(4095, maxPq)] * 10000 : 1000
        let peak = max(400, min(4000, peakNits)) / 203

        func reshape(_ curve: DolbyCurve, _ component: Int, _ s: (Double, Double, Double)) -> Double {
            let own = component == 0 ? s.0 : (component == 1 ? s.1 : s.2)
            let pivots = curve.pivots
            let low = pivots.first ?? 0
            let high = pivots.last ?? 1
            let x = min(max(own, low), high)
            var piece = 0
            var index = curve.isMMR.count - 1
            while index > 0 {
                if x >= pivots[index] { piece = index; break }
                index -= 1
            }
            let result: Double
            if curve.isMMR[piece] {
                let y = s.0, u = s.1, v = s.2
                let t0 = y, t1 = u, t2 = v, t3 = y * u, t4 = y * v, t5 = u * v, t6 = y * u * v
                var p0 = t0, p1 = t1, p2 = t2, p3 = t3, p4 = t4, p5 = t5, p6 = t6
                var value = curve.mmrConstant[piece]
                let coefficients = curve.mmr
                for order in 0..<curve.mmrOrder[piece] {
                    let base = piece * 21 + order * 7
                    value += coefficients[base] * p0 + coefficients[base + 1] * p1 + coefficients[base + 2] * p2 +
                        coefficients[base + 3] * p3 + coefficients[base + 4] * p4 + coefficients[base + 5] * p5 +
                        coefficients[base + 6] * p6
                    p0 *= t0; p1 *= t1; p2 *= t2; p3 *= t3; p4 *= t4; p5 *= t5; p6 *= t6
                }
                result = value
            } else {
                let base = piece * 3
                result = curve.poly[base] + curve.poly[base + 1] * x + curve.poly[base + 2] * x * x
            }
            return min(1, max(0, result))
        }

        let sourceWidth = Int(frame.pointee.width)
        let sourceHeight = Int(frame.pointee.height)
        let lumaStride = Int(frame.pointee.linesize.0)
        let chromaStride = Int(frame.pointee.linesize.1)
        let codes = tenBit ? 1024 : 256
        let maxCode = Double(codes - 1)
        // Fork: a channel whose curve only depends on itself (the usual case) becomes a table with one
        // value per code, worked out once per picture; each pixel is then a lookup, not polynomial maths.
        var tables: [[Double]] = []
        var direct: [Bool] = []
        for component in 0..<3 {
            if curves[component].isMMR.contains(true) {
                tables.append([])
                direct.append(true)
            } else {
                tables.append((0..<codes).map { code in
                    let value = Double(code) / maxCode
                    return reshape(curves[component], component, (value, value, value))
                })
                direct.append(false)
            }
        }
        let table0 = tables[0], table1 = tables[1], table2 = tables[2]
        let direct0 = direct[0], direct1 = direct[1], direct2 = direct[2]
        let n = nonlinear
        let m = toRgb
        let o0 = offset[0], o1 = offset[1], o2 = offset[2]
        // Fork: bright parts rolled off by each pixel's brightest channel (keeps colours saturated;
        // before, each channel was squeezed on its own and everything came out grey and dark).
        let toneTable = Self.toneFactors(peak: peak)
        let bytesPerRow = width * 4
        var pixels = [UInt8](repeating: 255, count: bytesPerRow * height)
        var colourSum = 0
        var colourSamples = 0
        Self.pqToLight.withUnsafeBufferPointer { pq in
            toneTable.withUnsafeBufferPointer { tone in
                Self.normalToGamma.withUnsafeBufferPointer { gamma in
                pixels.withUnsafeMutableBufferPointer { out in
                    for row in 0..<height {
                        let sy = min(sourceHeight - 1, row * sourceHeight / height)
                        let lumaRow = UnsafeRawPointer(lumaPlane + sy * lumaStride)
                        let chromaRow = UnsafeRawPointer(chromaPlane + (sy / 2) * chromaStride)
                        for column in 0..<width {
                            let sx = min(sourceWidth - 1, column * sourceWidth / width)
                            let yCode: Int, uCode: Int, vCode: Int
                            if tenBit {
                                yCode = Int(lumaRow.load(fromByteOffset: sx * 2, as: UInt16.self) >> 6)
                                uCode = Int(chromaRow.load(fromByteOffset: (sx / 2) * 4, as: UInt16.self) >> 6)
                                vCode = Int(chromaRow.load(fromByteOffset: (sx / 2) * 4 + 2, as: UInt16.self) >> 6)
                            } else {
                                yCode = Int(lumaRow.load(fromByteOffset: sx, as: UInt8.self))
                                uCode = Int(chromaRow.load(fromByteOffset: (sx / 2) * 2, as: UInt8.self))
                                vCode = Int(chromaRow.load(fromByteOffset: (sx / 2) * 2 + 1, as: UInt8.self))
                            }
                            let i: Double, p: Double, t: Double
                            if direct0 || direct1 || direct2 {
                                let s = (Double(yCode) / maxCode, Double(uCode) / maxCode, Double(vCode) / maxCode)
                                i = (direct0 ? reshape(curves[0], 0, s) : table0[yCode]) - o0
                                p = (direct1 ? reshape(curves[1], 1, s) : table1[uCode]) - o1
                                t = (direct2 ? reshape(curves[2], 2, s) : table2[vCode]) - o2
                            } else {
                                i = table0[yCode] - o0
                                p = table1[uCode] - o1
                                t = table2[vCode] - o2
                            }
                            let l0 = pq[Int(min(1, max(0, n[0] * i + n[1] * p + n[2] * t)) * 4095)]
                            let l1 = pq[Int(min(1, max(0, n[3] * i + n[4] * p + n[5] * t)) * 4095)]
                            let l2 = pq[Int(min(1, max(0, n[6] * i + n[7] * p + n[8] * t)) * 4095)]
                            let target = (row * width + column) * 4
                            let white = 10000.0 / 203
                            let (red, green, blue) = Self.writeNormalPixel(
                                (m[0] * l0 + m[1] * l1 + m[2] * l2) * white,
                                (m[3] * l0 + m[4] * l1 + m[5] * l2) * white,
                                (m[6] * l0 + m[7] * l1 + m[8] * l2) * white,
                                tone: tone, peak: peak, gamma: gamma, out: out, target: target
                            )
                            if row % 8 == 0, column % 8 == 0 {
                                colourSum += Int(max(red, green, blue)) - Int(min(red, green, blue))
                                colourSamples += 1
                            }
                        }
                    }
                }
                }
            }
        }
        guard let provider = CGDataProvider(data: Data(pixels) as CFData),
              let image = CGImage(
                  width: width, height: height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: bytesPerRow,
                  space: CGColorSpaceCreateDeviceRGB(),
                  bitmapInfo: CGBitmapInfo(rawValue: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.noneSkipFirst.rawValue),
                  provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent
              ) else { return nil }
        let data = UIImage(cgImage: image).jpegData(compressionQuality: 0.82)
        if !dolbyColourLogged {
            dolbyColourLogged = true
            let kinds = curves.map { curve in curve.isMMR.contains(true) ? "MMR" : "curve" }.joined(separator: "/")
            let colourfulness = colourSamples > 0 ? colourSum * 100 / (colourSamples * 255) : 0
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/Dolby",
                message: "Dolby Vision 5 picture in colour from the frame's own data in \(Int(Date().timeIntervalSince(start) * 1000)) ms " +
                    "(\(tenBit ? 10 : 8)-bit, reshaping \(kinds), \(curves[0].isMMR.count) pieces, peak \(Int(peakNits)) nits, " +
                    "colourfulness \(colourfulness)% (0% = black and white))"
            )
        }
        return data
    }

    private func noteDolbyColour(_ message: String, off: Bool) {
        if off { dolbyColourOff = true }
        guard !dolbyColourLogged else { return }
        dolbyColourLogged = true
        InAppLogBridge.shared.info(tag: "Player/SeekPreview/Dolby", message: "Dolby Vision 5 colour pictures \(message)")
    }

    /// Fork: a black-and-white picture from the brightness channel (Dolby Vision profile 5), with the
    /// same HDR-to-normal brightness as colour pictures.
    private func greyJpegData(from frame: UnsafeMutablePointer<AVFrame>, width: Int32, height: Int32) -> Data? {
        guard let scaler = sws_getContext(
            frame.pointee.width,
            frame.pointee.height,
            AVPixelFormat(rawValue: frame.pointee.format),
            width,
            height,
            AV_PIX_FMT_GRAY8,
            Self.swsBilinear,
            nil,
            nil,
            nil
        ) else {
            lastErrorMessage = "unsupported pixel format \(frame.pointee.format)"
            return nil
        }
        defer { sws_freeContext(scaler) }
        if let coefficients = sws_getCoefficients(Self.swsColorspaceBt2020) {
            _ = sws_setColorspaceDetails(scaler, coefficients, 1, coefficients, 1, 0, 1 << 16, 1 << 16)
        }
        guard let output = av_frame_alloc() else { return nil }
        var outputPointer: UnsafeMutablePointer<AVFrame>? = output
        defer { av_frame_free(&outputPointer) }
        output.pointee.width = width
        output.pointee.height = height
        output.pointee.format = AV_PIX_FMT_GRAY8.rawValue
        guard av_frame_get_buffer(output, 0) >= 0 else { return nil }
        let scaleResult = sws_scale_frame(scaler, output, frame)
        guard scaleResult >= 0, let pixels = output.pointee.data.0 else {
            lastErrorMessage = "scaling failed: \(Self.describe(scaleResult))"
            return nil
        }
        let stride = Int(output.pointee.linesize.0)
        Self.pqTable.withUnsafeBufferPointer { lookup in
            for row in 0..<Int(height) {
                let line = pixels + row * stride
                for column in 0..<Int(width) {
                    line[column] = lookup[Int(line[column])]
                }
            }
        }
        guard let bitmapContext = CGContext(
            data: pixels,
            width: Int(width),
            height: Int(height),
            bitsPerComponent: 8,
            bytesPerRow: stride,
            space: CGColorSpaceCreateDeviceGray(),
            bitmapInfo: CGImageAlphaInfo.none.rawValue
        ), let image = bitmapContext.makeImage() else { return nil }
        return UIImage(cgImage: image).jpegData(compressionQuality: 0.82)
    }

    private static func fourCC(_ code: String) -> UInt32 {
        var value: UInt32 = 0
        for (index, byte) in code.utf8.prefix(4).enumerated() {
            value |= UInt32(byte) << (8 * UInt32(index))
        }
        return value
    }

    /// Per-channel table: HDR signal (0-255) -> light -> tone-mapped -> normal gamma (0-255).
    private static func makeTable(_ toLight: (Double) -> Double) -> [UInt8] {
        let peak = 1000.0 / 203.0 // 1000-nit highlights, 203-nit reference white
        return (0..<256).map { level in
            let light = max(0, toLight(Double(level) / 255.0))
            let mapped = light * (1 + light / (peak * peak)) / (1 + light) // extended Reinhard
            let encoded = pow(min(1, max(0, mapped)), 1 / 2.2)
            return UInt8(min(255, max(0, (encoded * 255).rounded())))
        }
    }

    private static let pqTable: [UInt8] = makeTable { signal in
        let m1 = 2610.0 / 16384.0, m2 = 2523.0 / 4096.0 * 128.0
        let c1 = 3424.0 / 4096.0, c2 = 2413.0 / 4096.0 * 32.0, c3 = 2392.0 / 4096.0 * 32.0
        let p = pow(signal, 1 / m2)
        let nits = pow(max(p - c1, 0) / (c2 - c3 * p), 1 / m1) * 10000
        return nits / 203
    }

    private static let hlgTable: [UInt8] = makeTable { signal in
        let a = 0.17883277, b = 0.28466892, c = 0.55991073
        let scene = signal <= 0.5 ? signal * signal / 3 : (exp((signal - c) / a) + b) / 12
        return pow(scene, 1.2) * 1000 / 203
    }

    private static func applyTable(
        _ base: UnsafeMutablePointer<UInt8>,
        width: Int,
        height: Int,
        stride: Int,
        table: [UInt8]
    ) {
        table.withUnsafeBufferPointer { lookup in
            for row in 0..<height {
                let line = base + row * stride
                for column in 0..<width {
                    let pixel = line + column * 4
                    pixel[0] = lookup[Int(pixel[0])]
                    pixel[1] = lookup[Int(pixel[1])]
                    pixel[2] = lookup[Int(pixel[2])]
                }
            }
        }
    }

    // MARK: Teardown

    private func releaseResources() {
        if let session = transferSession {
            VTPixelTransferSessionInvalidate(session)
            transferSession = nil
        }
        exactDecoderAtMs = Int64.min
        if codecContext != nil {
            avcodec_free_context(&codecContext)
        }
        if formatContext != nil {
            avformat_close_input(&formatContext)
        }
        videoStreamIndex = -1
    }
}

private final class SeekPreviewAbortFlag {
    private let lock = NSLock()
    private var value = false

    var isSet: Bool {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func set() {
        lock.lock()
        value = true
        lock.unlock()
    }
}

// MARK: - Fork: resolve the addon link once

/// Torrentio/Comet links forward ("302") to TorBox's server. FFmpeg goes back to the original link on
/// every jump, so each seek-bar picture paid for two connections. This asks once where the file
/// really is (headers only, the body is cancelled) and shares the answer between picture-makers for
/// 30 minutes. Only server names are logged: the links contain the TorBox key.
final class SeekPreviewLinkResolver {
    static let shared = SeekPreviewLinkResolver()
    private static let lifetime: TimeInterval = 30 * 60
    /// Fork: a failed check is asked again after this long (Comet can be slow at first, then fast).
    private static let failedLifetime: TimeInterval = 30
    private let lock = NSLock()
    private var cache: [String: (direct: String?, at: Date, failed: Bool)] = [:]
    /// Fork (22 Dec): one lock per link. Before, one lock covered them all, so a slow light copy (up to 21 s)
    /// held up every picture-maker, also for links already known.
    private var linkLocks: [String: NSLock] = [:]

    private func saved(_ original: String) -> (found: Bool, direct: String?) {
        lock.lock()
        defer { lock.unlock() }
        guard let hit = cache[original],
              Date().timeIntervalSince(hit.at) < (hit.failed ? Self.failedLifetime : Self.lifetime) else {
            return (false, nil)
        }
        return (true, hit.direct)
    }

    private func linkLock(for original: String) -> NSLock {
        lock.lock()
        defer { lock.unlock() }
        if let known = linkLocks[original] { return known }
        let fresh = NSLock()
        linkLocks[original] = fresh
        return fresh
    }

    /// The direct address [original] forwards to, or nil when it doesn't forward (or the check failed).
    func directURL(for original: String, headers: [String: String]) -> String? {
        guard let originalURL = URL(string: original),
              let scheme = originalURL.scheme?.lowercased(), scheme == "http" || scheme == "https" else {
            return nil
        }
        let known = saved(original)
        if known.found { return known.direct }
        // One check at a time for each link: picture-makers of the same link wait here and reuse the answer.
        let own = linkLock(for: original)
        own.lock()
        defer { own.unlock() }
        let checkedMeanwhile = saved(original)
        if checkedMeanwhile.found { return checkedMeanwhile.direct }
        let started = Date()
        let (finalURL, status) = Self.lookUp(originalURL, headers: headers)
        let took = Int((Date().timeIntervalSince(started) * 1000).rounded())
        let from = originalURL.host ?? "?"
        var direct: String?
        if let finalURL, finalURL.absoluteString != original, finalURL.host != nil {
            direct = finalURL.absoluteString
        }
        lock.lock()
        cache[original] = (direct, Date(), finalURL == nil)
        lock.unlock()
        if let direct, let to = URL(string: direct)?.host {
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/Link",
                message: "link resolved once in \(took) ms: \(from) -> \(to) direct (every picture skips \(from))"
            )
        } else if finalURL != nil {
            InAppLogBridge.shared.info(
                tag: "Player/SeekPreview/Link",
                message: "link checked in \(took) ms: \(from) serves the file itself (nothing to skip)"
            )
        } else {
            InAppLogBridge.shared.warn(
                tag: "Player/SeekPreview/Link",
                message: "link check failed after \(took) ms (\(status)); using the normal link for now, asking again in \(Int(Self.failedLifetime)) s"
            )
        }
        return direct
    }

    func forget(_ original: String) {
        lock.lock()
        cache[original] = nil
        lock.unlock()
    }

    private static func lookUp(_ url: URL, headers: [String: String]) -> (URL?, String) {
        // Fork: 20 s (was 8): Comet takes longer than 8 s the first time it looks a file up.
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        request.httpMethod = "GET"
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        request.setValue("bytes=0-0", forHTTPHeaderField: "Range")
        let catcher = SeekPreviewResponseCatcher()
        let session = URLSession(configuration: .ephemeral, delegate: catcher, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        session.dataTask(with: request).resume()
        guard catcher.done.wait(timeout: .now() + 21) == .success else { return (nil, "timed out") }
        guard let response = catcher.response as? HTTPURLResponse else {
            return (nil, catcher.errorText ?? "no answer")
        }
        guard (200..<300).contains(response.statusCode) else { return (nil, "HTTP \(response.statusCode)") }
        return (response.url, "HTTP \(response.statusCode)")
    }
}

/// Takes the first response's headers (after any forwarding) and cancels the body.
private final class SeekPreviewResponseCatcher: NSObject, URLSessionDataDelegate {
    let done = DispatchSemaphore(value: 0)
    private let stateLock = NSLock()
    private var signalled = false
    private var caughtResponse: URLResponse?
    private var caughtError: String?

    var response: URLResponse? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return caughtResponse
    }

    var errorText: String? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return caughtError
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        stateLock.lock()
        caughtResponse = response
        stateLock.unlock()
        completionHandler(.cancel)
        finish()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error {
            stateLock.lock()
            if caughtResponse == nil { caughtError = error.localizedDescription }
            stateLock.unlock()
        }
        finish()
    }

    private func finish() {
        stateLock.lock()
        defer { stateLock.unlock() }
        guard !signalled else { return }
        signalled = true
        done.signal()
    }
}

final class FFmpegSeekPreviewGeneratorCreator: NSObject, NuvioSeekPreviewGeneratorCreator {
    func createGenerator(url: String, headers: [String: String]) -> (any NuvioSeekPreviewGenerator)? {
        FFmpegSeekPreviewGenerator(url: url, headers: headers)
    }
}
