import ComposeApp
import CoreGraphics
import Foundation
import Libavutil
import UIKit

/**
 * Fork: seek-bar pictures of HDR10, HLG and Dolby Vision videos made by libplacebo, the same
 * colour engine mpv uses for the video on screen (gpu-next), with the player's default settings
 * (tone mapping auto, gamut mapping perceptual, peak detection, Dolby reshaping and scene
 * brightness). Before, the picture-maker had its own hand-written conversion, which was close
 * but never the same as the video; that conversion stays as the fallback.
 *
 * One small graphics device is shared by all picture-makers, started on the first HDR picture and
 * freed 30 s after the last picture-maker closes. Normal (SDR) videos never use it.
 *
 * Debug Logs tag "Player/SeekPreview/Placebo": start-up and failures always; with detailed seek-bar
 * logs on, also each kind of video's colour tags, per-picture timings and libplacebo's own notes.
 */
final class SeekPreviewPlacebo {
    static let shared = SeekPreviewPlacebo()

    private static let tag = "Player/SeekPreview/Placebo"
    private static let errorSize = 256
    private static let idleShutdownSeconds = 30.0
    private static let failuresBeforeGivingUp = 5

    private let lock = NSLock()
    private var users = 0
    private var shutdownWork: DispatchWorkItem?
    private var configuredVerbose: Bool?
    private var disabledReason: String?
    private var running = false
    private var failuresInARow = 0
    private var startCount = 0

    // Stats for the logs.
    private var pictures = 0
    private var totalMs = 0.0
    private var slowestMs = 0.0
    private var loggedKinds = Set<String>()
    private var loggedNoDolbyData = false

    private static let logLock = NSLock()
    private static var libraryLines = 0

    private init() {}

    // MARK: Users (picture-makers)

    func retain() {
        lock.lock()
        users += 1
        shutdownWork?.cancel()
        shutdownWork = nil
        lock.unlock()
    }

    func release() {
        lock.lock()
        users = max(0, users - 1)
        if users == 0, running {
            shutdownWork?.cancel()
            let work = DispatchWorkItem { [weak self] in self?.shutdownIfIdle() }
            shutdownWork = work
            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + Self.idleShutdownSeconds, execute: work)
        }
        lock.unlock()
    }

    private func shutdownIfIdle() {
        lock.lock()
        guard users == 0, running else {
            lock.unlock()
            return
        }
        running = false
        shutdownWork = nil
        let made = pictures
        let average = pictures > 0 ? totalMs / Double(pictures) : 0
        let slowest = slowestMs
        lock.unlock()
        nuvio_placebo_shutdown()
        InAppLogBridge.shared.info(
            tag: Self.tag,
            message: "colour engine freed after \(Int(Self.idleShutdownSeconds)) s with no seek bar open " +
                "(\(made) pictures so far, \(String(format: "%.1f", average)) ms each on average, slowest \(Int(slowest)) ms)"
        )
    }

    // MARK: Pictures

    private var verbose: Bool { SmoothnessMode.shared.seekPreviewDebug }

    /**
     * A JPEG for this HDR / Dolby Vision frame, or nil (then the caller uses its own conversion).
     * transferHint: the frame's HDR kind, or the one from the file's Dolby settings when the frames
     * don't say. dolbyProfile: from the file (5 = no normal picture underneath), or -1.
     */
    func jpeg(
        from frame: UnsafeMutablePointer<AVFrame>,
        width: Int,
        height: Int,
        dolbyProfile: Int,
        transferHint: AVColorTransferCharacteristic
    ) -> Data? {
        let verbose = self.verbose
        lock.lock()
        if disabledReason != nil {
            lock.unlock()
            return nil
        }
        let needsConfigure = configuredVerbose != verbose
        if needsConfigure { configuredVerbose = verbose }
        lock.unlock()
        if needsConfigure { configure(verbose: verbose) }

        let source = frame.pointee
        let format = source.format
        let layout: Int32
        switch format {
        case AV_PIX_FMT_NV12.rawValue: layout = Int32(NUVIO_PL_LAYOUT_NV12)
        case AV_PIX_FMT_P010LE.rawValue: layout = Int32(NUVIO_PL_LAYOUT_P010)
        case AV_PIX_FMT_YUV420P.rawValue: layout = Int32(NUVIO_PL_LAYOUT_YUV420P)
        case AV_PIX_FMT_YUV420P10LE.rawValue: layout = Int32(NUVIO_PL_LAYOUT_YUV420P10)
        default:
            noteOnce(kind: "layout-\(format)", "not used for pixel layout \(format) (hand-made colours instead)")
            return nil
        }
        let threePlanes = layout == Int32(NUVIO_PL_LAYOUT_YUV420P) || layout == Int32(NUVIO_PL_LAYOUT_YUV420P10)
        guard let plane0 = source.data.0, let plane1 = source.data.1, !threePlanes || source.data.2 != nil else {
            return nil
        }

        var input = NuvioPlaceboInput()
        input.layout = layout
        input.width = source.width
        input.height = source.height
        input.plane0 = UnsafeRawPointer(plane0)
        input.plane1 = UnsafeRawPointer(plane1)
        input.plane2 = source.data.2.map { UnsafeRawPointer($0) }
        input.stride0 = source.linesize.0
        input.stride1 = source.linesize.1
        input.stride2 = source.linesize.2
        input.system = Self.system(source.colorspace)
        input.levels = Self.levels(source.color_range)
        input.primaries = Self.primaries(source.color_primaries)
        var transfer = source.color_trc
        if transfer != AVCOL_TRC_SMPTE2084, transfer != AVCOL_TRC_ARIB_STD_B67,
           transferHint == AVCOL_TRC_SMPTE2084 || transferHint == AVCOL_TRC_ARIB_STD_B67 {
            // Dolby Vision 7/8 files that don't tag their frames: BT.2020 + the HDR kind Dolby says.
            transfer = transferHint
            if source.color_primaries == AVCOL_PRI_UNSPECIFIED { input.primaries = Int32(NUVIO_PL_PRIM_BT2020) }
            if source.colorspace == AVCOL_SPC_UNSPECIFIED { input.system = Int32(NUVIO_PL_SYS_BT2020_NC) }
        }
        input.transfer = Self.transfer(transfer)
        input.chromaLocation = Int32(truncatingIfNeeded: Int(source.chroma_location.rawValue))

        // HDR10 mastering display and light levels, like the player reads them.
        var mastering: [Float] = []
        var masteringNits = 0.0
        if let side = av_frame_get_side_data(frame, AV_FRAME_DATA_MASTERING_DISPLAY_METADATA), let raw = side.pointee.data {
            let metadata = UnsafeRawPointer(raw).assumingMemoryBound(to: AVMasteringDisplayMetadata.self).pointee
            if metadata.has_luminance != 0 {
                input.minLuma = Float(Self.ratio(metadata.min_luminance))
                input.maxLuma = Float(Self.ratio(metadata.max_luminance))
                masteringNits = Double(input.maxLuma)
            }
            if metadata.has_primaries != 0 {
                let p = metadata.display_primaries
                mastering = [p.0.0, p.0.1, p.1.0, p.1.1, p.2.0, p.2.1, metadata.white_point.0, metadata.white_point.1]
                    .map { Float(Self.ratio($0)) }
            }
        }
        if let side = av_frame_get_side_data(frame, AV_FRAME_DATA_CONTENT_LIGHT_LEVEL), let raw = side.pointee.data {
            let light = UnsafeRawPointer(raw).assumingMemoryBound(to: AVContentLightMetadata.self).pointee
            input.maxCll = Float(light.MaxCLL)
            input.maxFall = Float(light.MaxFALL)
        }

        // Dolby Vision reshaping (only when no enhancement layer is needed, same rule as libplacebo).
        var doviFloats: [Float] = []
        var doviInts: [Int32] = []
        var dolbyNote = ""
        if let side = av_frame_get_side_data(frame, AV_FRAME_DATA_DOVI_METADATA), let raw = side.pointee.data {
            let base = UnsafeRawPointer(raw)
            let meta = base.assumingMemoryBound(to: AVDOVIMetadata.self).pointee
            let header = (base + meta.header_offset).assumingMemoryBound(to: AVDOVIRpuDataHeader.self).pointee
            if header.disable_residual_flag != 0 {
                let mapping = (base + meta.mapping_offset).assumingMemoryBound(to: AVDOVIDataMapping.self).pointee
                let colour = (base + meta.color_offset).assumingMemoryBound(to: AVDOVIColorMetadata.self).pointee
                (doviFloats, doviInts) = Self.flattenDolby(header: header, mapping: mapping, colour: colour)
                input.hasDovi = 1
                input.doviSourceMinPq = Float(colour.source_min_pq)
                input.doviSourceMaxPq = Float(colour.source_max_pq)
                dolbyNote = ", Dolby reshaping on (source up to \(Self.pqNits(Int(colour.source_max_pq))) nits)"
            } else {
                dolbyNote = ", Dolby data needs the enhancement layer (not used, HDR10 picture underneath)"
            }
        }
        if dolbyProfile == 5, input.hasDovi == 0 {
            lock.lock()
            let first = !loggedNoDolbyData
            loggedNoDolbyData = true
            lock.unlock()
            if first {
                InAppLogBridge.shared.info(
                    tag: Self.tag,
                    message: "Dolby Vision 5 frame without usable Dolby data: hand-made picture instead"
                )
            }
            return nil
        }
        var rpuPointer: UnsafePointer<UInt8>?
        var rpuSize = 0
        if let side = av_frame_get_side_data(frame, AV_FRAME_DATA_DOVI_RPU_BUFFER), let raw = side.pointee.data, side.pointee.size > 0 {
            rpuPointer = UnsafePointer(raw)
            rpuSize = Int(side.pointee.size)
        }

        let kind: String
        if input.hasDovi != 0 {
            kind = dolbyProfile > 0 ? "Dolby Vision \(dolbyProfile)" : "Dolby Vision"
        } else if transfer == AVCOL_TRC_ARIB_STD_B67 {
            kind = "HLG"
        } else {
            kind = "HDR10"
        }

        var output = [UInt8](repeating: 0, count: width * height * 4)
        var timings = NuvioPlaceboTimings()
        var error = [CChar](repeating: 0, count: Self.errorSize)
        let errorSize = Self.errorSize
        let started = Date()
        input.rpu = rpuPointer
        input.rpuSize = rpuSize
        let result: Int32 = doviFloats.withUnsafeBufferPointer { floats -> Int32 in
            doviInts.withUnsafeBufferPointer { ints -> Int32 in
                mastering.withUnsafeBufferPointer { primaries -> Int32 in
                    output.withUnsafeMutableBufferPointer { out -> Int32 in
                        input.doviFloats = input.hasDovi != 0 ? floats.baseAddress : nil
                        input.doviInts = input.hasDovi != 0 ? ints.baseAddress : nil
                        input.masteringPrimaries = mastering.count == 8 ? primaries.baseAddress : nil
                        return error.withUnsafeMutableBufferPointer { errorBuffer -> Int32 in
                            nuvio_placebo_render(
                                &input, Int32(width), Int32(height), out.baseAddress, &timings,
                                errorBuffer.baseAddress, errorSize
                            )
                        }
                    }
                }
            }
        }
        let totalMs = Date().timeIntervalSince(started) * 1000

        guard result == 1 else {
            let reason = String(cString: error)
            noteFailure(result: result, reason: reason.isEmpty ? "unknown reason" : reason, kind: kind)
            return nil
        }
        guard let jpeg = Self.jpeg(rgba: output, width: width, height: height) else {
            noteFailure(result: 0, reason: "JPEG couldn't be made", kind: kind)
            return nil
        }
        noteSuccess(
            kind: kind,
            totalMs: totalMs,
            timings: timings,
            details: {
                var parts: [String] = []
                parts.append("\(Self.layoutName(layout)) \(source.width)x\(source.height) -> \(width)x\(height)")
                parts.append(Self.describeTags(input: input))
                if masteringNits > 0 { parts.append("mastered at \(Int(masteringNits)) nits") }
                if input.maxCll > 0 { parts.append("MaxCLL \(Int(input.maxCll))") }
                if !dolbyNote.isEmpty { parts.append(String(dolbyNote.dropFirst(2))) }
                if rpuSize > 0 { parts.append("Dolby scene brightness used") }
                parts.append("colourfulness \(Self.colourfulness(output))% (0% = black and white)")
                return parts.joined(separator: ", ")
            }
        )
        return jpeg
    }

    // MARK: Logs and failures

    private func configure(verbose: Bool) {
        let directory = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?
            .appendingPathComponent("SeekPreviewPlacebo", isDirectory: true)
        var path: String?
        if let directory {
            try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            path = directory.path.hasSuffix("/") ? directory.path : directory.path + "/"
        }
        if let path {
            path.withCString { pointer in
                nuvio_placebo_configure(pointer, { level, message in
                    SeekPreviewPlacebo.libraryLog(level: Int(level), message: message)
                }, verbose ? 1 : 0)
            }
        } else {
            nuvio_placebo_configure(nil, { level, message in
                SeekPreviewPlacebo.libraryLog(level: Int(level), message: message)
            }, verbose ? 1 : 0)
        }
    }

    /// libplacebo's own messages: problems always (a few), details only with detailed logs.
    private static func libraryLog(level: Int, message: UnsafePointer<CChar>?) {
        guard let message else { return }
        let text = String(cString: message).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        logLock.lock()
        libraryLines += 1
        let count = libraryLines
        logLock.unlock()
        // 1 fatal, 2 error, 3 warn, 4 info, 5+ debug.
        if level <= 3 {
            guard count <= 40 else { return }
            InAppLogBridge.shared.warn(tag: tag, message: "libplacebo: \(text)")
        } else if level == 4 {
            guard count <= 80, SmoothnessMode.shared.seekPreviewDebug else { return }
            InAppLogBridge.shared.info(tag: tag, message: "libplacebo: \(text)")
        }
    }

    private func noteOnce(kind: String, _ message: String) {
        lock.lock()
        let first = loggedKinds.insert("note-\(kind)").inserted
        lock.unlock()
        if first { InAppLogBridge.shared.info(tag: Self.tag, message: message) }
    }

    private func noteFailure(result: Int32, reason: String, kind: String) {
        lock.lock()
        failuresInARow += 1
        let failures = failuresInARow
        var giveUp: String?
        if result < 0 {
            giveUp = reason
        } else if failures >= Self.failuresBeforeGivingUp {
            giveUp = "\(failures) failures in a row, last: \(reason)"
        }
        if let giveUp { disabledReason = giveUp }
        lock.unlock()
        if let giveUp {
            InAppLogBridge.shared.warn(
                tag: Self.tag,
                message: "colour engine off until the app restarts (\(giveUp)); HDR pictures use the hand-made colours"
            )
        } else if failures <= 3 || verbose {
            InAppLogBridge.shared.warn(tag: Self.tag, message: "\(kind) picture failed (\(reason)); hand-made colours used for it")
        }
    }

    private func noteSuccess(kind: String, totalMs: Double, timings: NuvioPlaceboTimings, details: () -> String) {
        lock.lock()
        failuresInARow = 0
        let started = timings.created != 0
        if started {
            running = true
            startCount += 1
        }
        let starts = startCount
        pictures += 1
        self.totalMs += totalMs
        slowestMs = max(slowestMs, totalMs)
        let count = pictures
        let average = self.totalMs / Double(pictures)
        let slowest = slowestMs
        let firstOfKind = loggedKinds.insert(kind).inserted
        lock.unlock()

        let steps = "send \(String(format: "%.1f", timings.uploadMs)) ms, draw \(String(format: "%.1f", timings.renderMs)) ms, " +
            "read back \(String(format: "%.1f", timings.downloadMs)) ms"
        if started {
            var engine = [CChar](repeating: 0, count: 256)
            engine.withUnsafeMutableBufferPointer { buffer in nuvio_placebo_describe(buffer.baseAddress, 256) }
            let which = starts == 1 ? "first time" : "again, start \(starts)"
            InAppLogBridge.shared.info(
                tag: Self.tag,
                message: "colour engine started (\(which)) in " +
                    "\(Int(timings.setupMs)) ms: \(String(cString: engine)); first picture \(Int(totalMs)) ms (\(steps)), " +
                    "first draws are slower while colour programs are built"
            )
        }
        if firstOfKind {
            InAppLogBridge.shared.info(
                tag: Self.tag,
                message: "\(kind) pictures now made by the player's colour engine in \(Int(totalMs)) ms (\(steps)): \(details())"
            )
        } else if verbose, count <= 5 || count % 50 == 0 {
            InAppLogBridge.shared.info(
                tag: Self.tag,
                message: "\(count) pictures, \(String(format: "%.1f", average)) ms each on average, slowest \(Int(slowest)) ms; " +
                    "this \(kind) picture \(Int(totalMs)) ms (\(steps))"
            )
        }
    }

    // MARK: Helpers

    /// Same order and scaling as libplacebo's pl_map_dovi_metadata (see NuvioPlacebo.h).
    private static func flattenDolby(
        header: AVDOVIRpuDataHeader,
        mapping: AVDOVIDataMapping,
        colour: AVDOVIColorMetadata
    ) -> ([Float], [Int32]) {
        var floats = [Float](repeating: 0, count: Int(NUVIO_PL_DOVI_FLOATS))
        var ints = [Int32](repeating: 0, count: Int(NUVIO_PL_DOVI_INTS))
        let offset = elements(colour.ycc_to_rgb_offset, AVRational.self, 3)
        let nonlinear = elements(colour.ycc_to_rgb_matrix, AVRational.self, 9)
        let linear = elements(colour.rgb_to_lms_matrix, AVRational.self, 9)
        for i in 0..<3 { floats[i] = Float(ratio(offset[i])) }
        for i in 0..<9 {
            floats[3 + i] = Float(ratio(nonlinear[i]))
            floats[12 + i] = Float(ratio(linear[i]))
        }
        let bitDepth = max(1, min(16, Int(header.bl_bit_depth)))
        let pivotScale = 1.0 / Double((1 << bitDepth) - 1)
        let coefficientScale = 1.0 / Double(1 << Int(min(header.coef_log2_denom, 62)))
        let curves = elements(mapping.curves, AVDOVIReshapingCurve.self, 3)
        for c in 0..<3 {
            let curve = curves[c]
            let floatBase = 21 + c * 209
            let intBase = c * 17
            let pivotCount = max(0, min(9, Int(curve.num_pivots)))
            ints[intBase] = Int32(pivotCount)
            let pivots = elements(curve.pivots, UInt16.self, 9)
            for i in 0..<pivotCount { floats[floatBase + i] = Float(Double(pivots[i]) * pivotScale) }
            let methods = elements(curve.mapping_idc, AVDOVIMappingMethod.self, 8)
            let polyOrder = elements(curve.poly_order, UInt8.self, 8)
            let polyCoefficients = elements(curve.poly_coef, Int64.self, 24)
            let mmrOrder = elements(curve.mmr_order, UInt8.self, 8)
            let mmrConstant = elements(curve.mmr_constant, Int64.self, 8)
            let mmrCoefficients = elements(curve.mmr_coef, Int64.self, 168)
            for piece in 0..<max(0, pivotCount - 1) {
                if methods[piece].rawValue == AV_DOVI_MAPPING_MMR.rawValue {
                    ints[intBase + 1 + piece] = 1
                    let order = max(0, min(3, Int(mmrOrder[piece])))
                    ints[intBase + 9 + piece] = Int32(order)
                    floats[floatBase + 33 + piece] = Float(Double(mmrConstant[piece]) * coefficientScale)
                    for j in 0..<order {
                        for k in 0..<7 {
                            floats[floatBase + 41 + piece * 21 + j * 7 + k] =
                                Float(Double(mmrCoefficients[piece * 21 + j * 7 + k]) * coefficientScale)
                        }
                    }
                } else {
                    for k in 0..<3 where k <= Int(polyOrder[piece]) {
                        floats[floatBase + 9 + piece * 3 + k] = Float(Double(polyCoefficients[piece * 3 + k]) * coefficientScale)
                    }
                }
            }
        }
        return (floats, ints)
    }

    private static func elements<Tuple, Element>(_ tuple: Tuple, _ type: Element.Type, _ count: Int) -> [Element] {
        withUnsafeBytes(of: tuple) { raw in
            (0..<count).map { raw.load(fromByteOffset: $0 * MemoryLayout<Element>.stride, as: Element.self) }
        }
    }

    private static func ratio(_ value: AVRational) -> Double {
        value.den == 0 ? 0 : Double(value.num) / Double(value.den)
    }

    private static func pqNits(_ code: Int) -> Int {
        let signal = Double(max(0, min(4095, code))) / 4095
        let m1 = 2610.0 / 16384.0, m2 = 2523.0 / 4096.0 * 128.0
        let c1 = 3424.0 / 4096.0, c2 = 2413.0 / 4096.0 * 32.0, c3 = 2392.0 / 4096.0 * 32.0
        let p = pow(signal, 1 / m2)
        return Int((pow(max(p - c1, 0) / (c2 - c3 * p), 1 / m1) * 10000).rounded())
    }

    private static func system(_ value: AVColorSpace) -> Int32 {
        switch value {
        case AVCOL_SPC_BT709: return Int32(NUVIO_PL_SYS_BT709)
        case AVCOL_SPC_BT470BG, AVCOL_SPC_SMPTE170M: return Int32(NUVIO_PL_SYS_BT601)
        case AVCOL_SPC_BT2020_NCL: return Int32(NUVIO_PL_SYS_BT2020_NC)
        case AVCOL_SPC_BT2020_CL: return Int32(NUVIO_PL_SYS_BT2020_C)
        default: return Int32(NUVIO_PL_SYS_UNKNOWN)
        }
    }

    private static func levels(_ value: AVColorRange) -> Int32 {
        switch value {
        case AVCOL_RANGE_MPEG: return Int32(NUVIO_PL_LEVELS_LIMITED)
        case AVCOL_RANGE_JPEG: return Int32(NUVIO_PL_LEVELS_FULL)
        default: return Int32(NUVIO_PL_LEVELS_UNKNOWN)
        }
    }

    private static func primaries(_ value: AVColorPrimaries) -> Int32 {
        switch value {
        case AVCOL_PRI_BT709: return Int32(NUVIO_PL_PRIM_BT709)
        case AVCOL_PRI_BT2020: return Int32(NUVIO_PL_PRIM_BT2020)
        case AVCOL_PRI_SMPTE432: return Int32(NUVIO_PL_PRIM_P3_D65)
        case AVCOL_PRI_BT470BG: return Int32(NUVIO_PL_PRIM_BT601_625)
        case AVCOL_PRI_SMPTE170M: return Int32(NUVIO_PL_PRIM_BT601_525)
        default: return Int32(NUVIO_PL_PRIM_UNKNOWN)
        }
    }

    private static func transfer(_ value: AVColorTransferCharacteristic) -> Int32 {
        switch value {
        case AVCOL_TRC_SMPTE2084: return Int32(NUVIO_PL_TRC_PQ)
        case AVCOL_TRC_ARIB_STD_B67: return Int32(NUVIO_PL_TRC_HLG)
        case AVCOL_TRC_IEC61966_2_1: return Int32(NUVIO_PL_TRC_SRGB)
        case AVCOL_TRC_BT709, AVCOL_TRC_SMPTE170M, AVCOL_TRC_BT2020_10, AVCOL_TRC_BT2020_12:
            return Int32(NUVIO_PL_TRC_BT1886)
        default: return Int32(NUVIO_PL_TRC_UNKNOWN)
        }
    }

    private static func layoutName(_ layout: Int32) -> String {
        switch layout {
        case Int32(NUVIO_PL_LAYOUT_NV12): return "8-bit (video chip)"
        case Int32(NUVIO_PL_LAYOUT_P010): return "10-bit (video chip)"
        case Int32(NUVIO_PL_LAYOUT_YUV420P): return "8-bit"
        default: return "10-bit"
        }
    }

    private static func describeTags(input: NuvioPlaceboInput) -> String {
        let system = ["system not said", "BT.601", "BT.709", "BT.2020", "BT.2020 CL"]
        let levels = ["range not said", "limited range", "full range"]
        let primaries = ["colours not said", "BT.601 NTSC", "BT.601 PAL", "BT.709", "BT.2020", "P3"]
        let transfers = ["brightness curve not said", "BT.1886", "sRGB", "PQ", "HLG"]
        func pick(_ names: [String], _ value: Int32) -> String {
            let index = Int(value)
            return index >= 0 && index < names.count ? names[index] : "\(value)"
        }
        return [
            input.hasDovi != 0 ? "Dolby colours" : pick(system, input.system),
            pick(levels, input.levels),
            pick(primaries, input.primaries),
            pick(transfers, input.transfer),
        ].joined(separator: " / ")
    }

    /// Sampled max - min channel (0 = black and white), same measure as the hand-made conversions log.
    private static func colourfulness(_ rgba: [UInt8]) -> Int {
        var sum = 0
        var samples = 0
        var index = 0
        while index + 2 < rgba.count {
            let r = Int(rgba[index]), g = Int(rgba[index + 1]), b = Int(rgba[index + 2])
            sum += max(r, g, b) - min(r, g, b)
            samples += 1
            index += 4 * 37
        }
        return samples > 0 ? sum * 100 / (samples * 255) : 0
    }

    private static func jpeg(rgba: [UInt8], width: Int, height: Int) -> Data? {
        guard let provider = CGDataProvider(data: Data(rgba) as CFData),
              let space = CGColorSpace(name: CGColorSpace.sRGB),
              let image = CGImage(
                  width: width, height: height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: width * 4,
                  space: space,
                  bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipLast.rawValue),
                  provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent
              ) else { return nil }
        return UIImage(cgImage: image).jpegData(compressionQuality: 0.82)
    }
}
