import Foundation
import os
import UIKit
import AVFoundation
import Metal
import Libmpv
import Libavfilter
import ComposeApp

// MARK: - Player Bridge Implementation (Kotlin protocol conformance)

final class MPVPlayerBridgeImpl: NSObject, NuvioPlayerBridge {

    private var playerVC: MPVPlayerViewController?
    private var animeShaderPaths: [String] = []
    private var motionInterpolation = false
    private var hostVC: PlayerHostViewController?
    private var experimentalSinglePrimaryPictureInPictureEnabled = false
    private var keyboardShortcutsEnabled = true
    private var keyboardShortcutHandler: ((String) -> Void)?

    func createPlayerViewController() -> UIViewController {
        if let hostVC { return hostVC }
        let host = PlayerHostViewController(player: ensurePlayerViewController())
        hostVC = host
        return host
    }

    private func ensurePlayerViewController() -> MPVPlayerViewController {
        if let playerVC { return playerVC }
        let vc = MPVPlayerViewController()
        vc.setKeyboardShortcutsEnabled(keyboardShortcutsEnabled)
        vc.setKeyboardShortcutHandler(keyboardShortcutHandler)
        vc.setAnimeShaderPaths(animeShaderPaths)
        vc.setMotionInterpolation(motionInterpolation)
        self.playerVC = vc
        return vc
    }

    func loadFile(url: String) { ensurePlayerViewController().loadFile(url) }
    func setDemuxerLavfOptions(options: String) { ensurePlayerViewController().demuxerLavfOptions = options }
    func loadFileWithAudio(videoUrl: String, audioUrl: String?, headersJson: String?, subtitlesJson: String?, lavfOptions: String?) {
        ensurePlayerViewController().loadFile(
            videoUrl,
            audioUrl: audioUrl,
            requestHeaders: parseRequestHeaders(headersJson),
            subtitles: parseSubtitles(subtitlesJson),
            lavfOptions: lavfOptions ?? ""
        )
    }

    private func parseSubtitles(_ json: String?) -> [PluginSubtitle] {
        guard
            let json,
            let data = json.data(using: .utf8),
            let raw = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]]
        else {
            return []
        }
        return raw.compactMap { dict in
            guard let url = dict["url"] as? String else { return nil }
            return PluginSubtitle(
                url: url,
                language: dict["language"] as? String ?? "Unknown",
                name: dict["name"] as? String,
                headers: dict["headers"] as? [String: String]
            )
        }
    }

    func play() { playerVC?.playPlayback() }
    func pause() { playerVC?.pausePlayback() }
    func seekTo(positionMs: Int64) { playerVC?.seekToMs(positionMs) }
    func seekToKeyframe(positionMs: Int64) { playerVC?.seekToKeyframeMs(positionMs) }
    func seekBy(offsetMs: Int64) { playerVC?.seekByMs(offsetMs) }
    func setSystemControlHandler(handler: PlayerSystemControlHandler?) {
        if let handler {
            ensurePlayerViewController().systemControlHandler = handler
        } else {
            playerVC?.systemControlHandler = nil
        }
    }
    func getKeepsPlaybackInBackground() -> Bool {
        playerVC?.keepsPlaybackInBackground ?? false
    }
    func retry() { playerVC?.retryPlayback() }
    func isPictureInPictureSupported() -> Bool { playerVC?.isPictureInPictureSupported() ?? false }
    func startPictureInPicture() { playerVC?.startPictureInPicture() }
    func setVideoZoom(scale: Double) { playerVC?.setVideoZoom(scale) }
    func setExperimentalSinglePrimaryPictureInPictureEnabled(enabled: Bool) {
        experimentalSinglePrimaryPictureInPictureEnabled = enabled
    }
    func updateNowPlayingMetadata(
        title: String,
        subtitle: String?,
        artworkUrl: String?
    ) {
        ensurePlayerViewController().updateNowPlayingMetadata(
            title: title,
            subtitle: subtitle,
            artworkUrl: artworkUrl
        )
    }
    func clearNowPlayingInfo() { playerVC?.clearNowPlayingInfo() }
    func setKeyboardShortcutsEnabled(enabled: Bool) {
        keyboardShortcutsEnabled = enabled
        playerVC?.setKeyboardShortcutsEnabled(enabled)
    }
    func setKeyboardShortcutHandler(handler: ((String) -> Void)?) {
        keyboardShortcutHandler = handler
        playerVC?.setKeyboardShortcutHandler(handler)
    }
    func configureVideoOutput(
        hardwareDecoder: String,
        targetColorspaceHint: Bool,
        toneMapping: String,
        hdrComputePeak: Bool,
        targetPrimaries: String,
        targetTransfer: String,
        extendedDynamicRange: Bool,
        deband: Bool,
        interpolation: Bool,
        brightness: Int32,
        contrast: Int32,
        saturation: Int32,
        gamma: Int32
    ) {
        ensurePlayerViewController().configureVideoOutput(
            hardwareDecoder: hardwareDecoder,
            targetColorspaceHint: targetColorspaceHint,
            toneMapping: toneMapping,
            hdrComputePeak: hdrComputePeak,
            targetPrimaries: targetPrimaries,
            targetTransfer: targetTransfer,
            extendedDynamicRange: extendedDynamicRange,
            deband: deband,
            interpolation: interpolation,
            brightness: Int(brightness),
            contrast: Int(contrast),
            saturation: Int(saturation),
            gamma: Int(gamma)
        )
    }
    func configureAudioOutput(audioOutput: String) {
        ensurePlayerViewController().configureAudioOutput(audioOutput: audioOutput)
    }
    func isNightModeSupported() -> Bool { MPVPlayerViewController.nightModeSupported }
    func setAnimeShaderPaths(paths: [String]) {
        animeShaderPaths = paths
        playerVC?.setAnimeShaderPaths(paths)
    }

    func setMotionInterpolation(enabled: Bool) {
        motionInterpolation = enabled
        playerVC?.setMotionInterpolation(enabled)
    }

    func setNightMode(enabled: Bool, filter: String, label: String) {
        ensurePlayerViewController().setNightMode(enabled, filter: (filter: filter, label: label))
    }

    func applyAudioLanguagePreferences(languages: [String]) {
        ensurePlayerViewController().applyAudioLanguagePreferences(languages)
    }
    func setPlaybackSpeed(speed: Float) { playerVC?.setSpeed(speed) }
    func getVolume() -> Float { playerVC?.getVolume() ?? 1.0 }
    func setVolume(volume: Float) { playerVC?.setVolume(volume) }
    func setMuted(muted: Bool) { playerVC?.setMuted(muted) }
    func setEmbeddedPreviewMode(enabled: Bool) { ensurePlayerViewController().setEmbeddedPreviewMode(enabled) }
    func setResizeMode(mode: Int32) { playerVC?.setResize(Int(mode)) }
    func syncVideoSurfaceLayout(width: Double, height: Double) {
        playerVC?.syncVideoSurfaceLayout(size: CGSize(width: width, height: height))
    }

    // Audio tracks
    func getTracksGeneration() -> Int64 { playerVC?.tracksGeneration ?? -1 }
    func getAudioTrackCount() -> Int32 { Int32(playerVC?.audioTracks.count ?? 0) }
    func getAudioTrackIndex(at: Int32) -> Int32 {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return 0 }
        return Int32(t[Int(at)].index)
    }
    func getAudioTrackId(at: Int32) -> String {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return "0" }
        return "\(t[Int(at)].id)"
    }
    func getAudioTrackLabel(at: Int32) -> String {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].title
    }
    func getAudioTrackLang(at: Int32) -> String {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].lang
    }
    func isAudioTrackSelected(at: Int32) -> Bool {
        guard let t = playerVC?.audioTracks, Int(at) < t.count else { return false }
        return t[Int(at)].selected
    }

    // Subtitle tracks
    func getSubtitleTrackCount() -> Int32 { Int32(playerVC?.subtitleTracks.count ?? 0) }
    func getSubtitleTrackIndex(at: Int32) -> Int32 {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return 0 }
        return Int32(t[Int(at)].index)
    }
    func getSubtitleTrackId(at: Int32) -> String {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return "0" }
        return "\(t[Int(at)].id)"
    }
    func getSubtitleTrackLabel(at: Int32) -> String {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].title
    }
    func getSubtitleTrackLang(at: Int32) -> String {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].lang
    }
    func isSubtitleTrackSelected(at: Int32) -> Bool {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return false }
        return t[Int(at)].selected
    }
    func getSubtitleTrackCodec(at: Int32) -> String {
        guard let t = playerVC?.subtitleTracks, Int(at) < t.count else { return "" }
        return t[Int(at)].codec
    }

    func selectAudioTrack(trackId: Int32) { playerVC?.selectAudio(Int(trackId)) }
    func selectSubtitleTrack(trackId: Int32) { playerVC?.selectSubtitle(Int(trackId)) }
    func setSubtitleUrl(url: String) { playerVC?.addSubtitleUrl(url) }
    func replaceExternalSubtitle(replacedUrl: String, path: String) {
        playerVC?.replaceExternalSubtitle(replacedUrl, path: path)
    }
    func clearExternalSubtitle() { playerVC?.removeExternalSubtitles() }
    func clearExternalSubtitleAndSelect(trackId: Int32) { playerVC?.removeExternalSubtitlesAndSelect(Int(trackId)) }
    func setSubtitleDelayMs(delayMs: Int32) { playerVC?.setSubtitleDelayMs(Int(delayMs)) }
    func setSubtitleTextHandler(handler: SubtitleTextHandler?) {
        ensurePlayerViewController().subtitleTextHandler = handler
    }

    func applySubtitleStyle(
        textColor: String,
        backgroundColor: String,
        outlineColor: String,
        outlineSize: Float,
        bold: Bool,
        fontSize: Float,
        subPos: Int32,
        stripSdh: Bool,
        styledOverlay: Bool,
        outlineBlur: Int32,
        customizeAss: Bool,
        assScale: Double
    ) {
        playerVC?.applySubtitleStyle(
            textColor: textColor,
            backgroundColor: backgroundColor,
            outlineColor: outlineColor,
            outlineSize: outlineSize,
            bold: bold,
            fontSize: fontSize,
            subPos: Int(subPos),
            stripSdh: stripSdh,
            styledOverlay: styledOverlay,
            outlineBlur: Int(outlineBlur),
            customizeAss: customizeAss,
            assScale: assScale
        )
    }

    // State - refreshes position from mpv on each call (polled from Kotlin every 250ms)
    func getIsLoading() -> Bool { playerVC?.refreshPlaybackState(); return playerVC?.isPlayerLoading ?? true }
    func getIsOpening() -> Bool { !(playerVC?.isFileLoaded ?? false) }
    func getIsPlaying() -> Bool { return playerVC?.isPlayerPlaying ?? false }
    func getIsEnded() -> Bool { return playerVC?.isPlayerEnded ?? false }
    func getDurationMs() -> Int64 { return playerVC?.durationMs ?? 0 }
    func getPositionMs() -> Int64 { return playerVC?.positionMs ?? 0 }
    func networkSpeedBytesPerSecond() -> Int64 { return playerVC?.networkSpeedBytesPerSecond ?? -1 }
    func bufferedAheadMs() -> Int64 { return playerVC?.bufferedAheadMs ?? -1 }
    func setStartPositionMs(positionMs: Int64) { ensurePlayerViewController().pendingStartMs = positionMs }

    // Fork: for the energy log (always on, every 30 s): what uses power right now, so a log alone
    // can say why the phone got warm. Cheap: a few property reads, every 30 s or on a heat change.
    // Fork fix (9 Dec): start counting when the player is made, so the first line already has the
    // processor use (before, short tests never got a second line, so it never showed).
    private var lastCpuSeconds: Double = MPVPlayerBridgeImpl.processCpuSeconds()
    private var lastCpuUptime: TimeInterval = ProcessInfo.processInfo.systemUptime
    private var lastSeekBarCpuNanos: UInt64 = FFmpegSeekPreviewGenerator.seekBarCpuNanos()
    // Fork (11 Dec): processor time per thread (by name), to see which part of the player heats the phone.
    private var lastThreadCpu: [String: Double] = MPVPlayerBridgeImpl.threadCpuByName()
    private static var mainThreadPort: mach_port_t = 0

    /// Fork (11 Dec): processor seconds used so far, added up per thread name ("mpv/vo", "main (screen)", ...).
    fileprivate static func threadCpuByName() -> [String: Double] {
        if Thread.isMainThread { mainThreadPort = pthread_mach_thread_np(pthread_self()) }
        var result: [String: Double] = [:]
        var threadList: thread_act_array_t?
        var count: mach_msg_type_number_t = 0
        guard task_threads(mach_task_self_, &threadList, &count) == KERN_SUCCESS, let list = threadList else { return result }
        defer {
            for index in 0..<Int(count) { mach_port_deallocate(mach_task_self_, list[index]) }
            vm_deallocate(
                mach_task_self_,
                vm_address_t(UInt(bitPattern: list)),
                vm_size_t(Int(count) * MemoryLayout<thread_t>.stride)
            )
        }
        for index in 0..<Int(count) {
            let thread = list[index]
            var info = thread_basic_info()
            var infoCount = mach_msg_type_number_t(MemoryLayout<thread_basic_info_data_t>.size / MemoryLayout<integer_t>.size)
            let status = withUnsafeMutablePointer(to: &info) { pointer -> kern_return_t in
                pointer.withMemoryRebound(to: integer_t.self, capacity: Int(infoCount)) { raw in
                    thread_info(thread, thread_flavor_t(THREAD_BASIC_INFO), raw, &infoCount)
                }
            }
            guard status == KERN_SUCCESS else { continue }
            let seconds = Double(info.user_time.seconds) + Double(info.user_time.microseconds) / 1_000_000 +
                Double(info.system_time.seconds) + Double(info.system_time.microseconds) / 1_000_000
            var name = ""
            if let pthread = pthread_from_mach_thread_np(thread) {
                var buffer = [CChar](repeating: 0, count: 64)
                if pthread_getname_np(pthread, &buffer, buffer.count) == 0 { name = String(cString: buffer) }
            }
            if thread == mainThreadPort && mainThreadPort != 0 {
                name = "main (screen and controls)"
            } else if name.isEmpty {
                name = "unnamed"
            } else {
                // "DefaultDispatcher-worker-12" and "...-worker-3" count as one group.
                while let last = name.last, last.isNumber || last == "-" || last == " " || last == "#" { name.removeLast() }
            }
            result[name, default: 0] += seconds
        }
        return result
    }

    /// Fork: the phone's own state for the energy lines: heat, battery, brightness, screen recording.
    fileprivate static func phoneState() -> [String] {
        var parts: [String] = []
        let heat: String
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: heat = "normal"
        case .fair: heat = "warm"
        case .serious: heat = "hot"
        case .critical: heat = "very hot"
        @unknown default: heat = "unknown"
        }
        parts.append("iOS heat level: \(heat)")
        if ProcessInfo.processInfo.isLowPowerModeEnabled { parts.append("Low Power Mode on") }
        if Thread.isMainThread {
            let device = UIDevice.current
            if !device.isBatteryMonitoringEnabled { device.isBatteryMonitoringEnabled = true }
            let level = device.batteryLevel >= 0 ? "\(Int(device.batteryLevel * 100))%" : "?"
            let state: String
            switch device.batteryState {
            case .charging: state = "charging (adds heat)"
            case .full: state = "plugged in, full"
            default: state = "on battery"
            }
            parts.append("battery \(level), \(state)")
            parts.append("screen brightness \(Int(UIScreen.main.brightness * 100))%")
            // Fork (11 Dec): HDR makes the screen itself brighter than normal (more power, more heat).
            let boost = UIScreen.main.currentEDRHeadroom
            parts.append(boost > 1.05
                ? String(format: "HDR headroom available %.1fx (how much brighter HDR highlights could go, not what this video uses)", Double(boost))
                : "no HDR headroom (screen at its brightest)")
            if UIScreen.main.isCaptured { parts.append("screen recording or mirroring ON (adds heat)") }
        }
        return parts
    }

    fileprivate static func processCpuSeconds() -> Double {
        var usage = rusage()
        getrusage(RUSAGE_SELF, &usage)
        return Double(usage.ru_utime.tv_sec) + Double(usage.ru_utime.tv_usec) / 1_000_000 +
            Double(usage.ru_stime.tv_sec) + Double(usage.ru_stime.tv_usec) / 1_000_000
    }

    /// Fork (22 Dec): reads the player's part of the energy line in the background; ready a moment later.
    func refreshDiagnostics() { playerVC?.refreshPlayerDiagnostics() }

    /// Fork (24 Dec): the info window is open: read the video's details every second, not every 15 s.
    func wantVideoDetails(wanted: Bool) { playerVC?.videoDetailsWanted(wanted) }

    func diagnosticsLine() -> String {
        var parts: [String] = []
        let cpuSeconds = Self.processCpuSeconds()
        let seekBarNanos = FFmpegSeekPreviewGenerator.seekBarCpuNanos()
        let uptime = ProcessInfo.processInfo.systemUptime
        let span = uptime - lastCpuUptime
        if span > 1 {
            // Fork: split into seek-bar pictures and the rest (video player, screen, app).
            let total = max(0, (cpuSeconds - lastCpuSeconds) / span * 100)
            let seekBar = min(total, Double(seekBarNanos &- lastSeekBarCpuNanos) / 1_000_000_000 / span * 100)
            parts.append(
                "processor \(Int(total))% over the last \(Int(span)) s (100% = one core fully busy): " +
                    "seek-bar pictures \(Int(seekBar))%, video player and rest of the app \(Int(total - seekBar))%; " +
                    "video chip and graphics chip not included"
            )
            // Fork (11 Dec): which threads used it (top 5), so the log says what's heating the phone.
            let threads = Self.threadCpuByName()
            let busiest = threads
                .map { (name, seconds) in (name, max(0, seconds - (lastThreadCpu[name] ?? 0)) / span * 100) }
                .filter { $0.1 >= 1 }
                .sorted { $0.1 > $1.1 }
                .prefix(5)
                .map { "\($0.0) \(Int($0.1))%" }
            if !busiest.isEmpty { parts.append("by thread: " + busiest.joined(separator: ", ")) }
            lastThreadCpu = threads
        }
        lastCpuSeconds = cpuSeconds
        lastCpuUptime = uptime
        lastSeekBarCpuNanos = seekBarNanos
        if let vc = playerVC {
            // Fork (22 Dec): read beforehand on the player's own queue (refreshDiagnostics), so writing this
            // line never makes the screen wait for the player.
            parts.append(vc.lastPlayerDiagnostics)
        }
        parts.append(contentsOf: Self.phoneState())
        return parts.joined(separator: ", ")
    }
    func getBufferedMs() -> Int64 { return playerVC?.bufferedMs ?? 0 }
    func getPlaybackSpeed() -> Float { playerVC?.currentSpeed ?? 1.0 }
    func getVideoWidth() -> Int32 { Int32(playerVC?.currentVideoWidth ?? 0) }
    func getVideoHeight() -> Int32 { Int32(playerVC?.currentVideoHeight ?? 0) }
    func getErrorMessage() -> String { playerVC?.currentErrorMessage ?? "" }
    func getMediaInfoJson() -> String { playerVC?.getMediaInfoJson() ?? "{}" }
    func getProperty(name: String) -> String { playerVC?.getString(name) ?? "" }

    func releaseForExit() {
        guard let playerVC, !playerVC.isPictureInPictureActive() else { return }
        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Releasing the player before leaving it")
        playerVC.systemControlHandler = nil
        playerVC.destroyPlayer()
    }

    func destroy() {
        playerVC?.systemControlHandler = nil
        playerVC?.destroyPlayer()
        hostVC?.detachPlayer()
        hostVC = nil
        playerVC = nil
    }

    private func parseRequestHeaders(_ headersJson: String?) -> [String: String] {
        guard
            let headersJson,
            !headersJson.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
            let data = headersJson.data(using: .utf8),
            let raw = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else {
            return [:]
        }

        var headers: [String: String] = [:]
        headers.reserveCapacity(raw.count)
        raw.forEach { key, value in
            guard let headerValue = value as? String else { return }
            headers[key] = headerValue
        }
        return headers
    }
}

struct PluginSubtitle {
    let url: String
    let language: String
    let name: String?
    let headers: [String: String]?
}

// MARK: - Track Info

struct TrackInfo: Equatable {
    let index: Int
    let id: Int
    let type: String
    let title: String
    let lang: String
    let codec: String
    let selected: Bool
}

private struct PendingLoadRequest {
    let urlString: String
    let audioUrl: String?
    let requestHeaders: [String: String]
    let subtitles: [PluginSubtitle]
    let lavfOptions: String
    let queuedAtUptime: TimeInterval
}

// MARK: - MPV Player View Controller

final class MPVPlayerViewController: UIViewController {

    static let defaultAudioOutput = "audiounit"

    private struct CachedNowPlayingMetadata {
        let title: String
        let subtitle: String?
        let artworkUrl: String?
    }

    private let errorStateLock = NSLock()
    let metalLayer = MetalLayer()
    var subtitleTextHandler: SubtitleTextHandler?
    private var usesStyledSubtitles = false
    private var styledSubtitleVisible = false
    private var lastSubtitleText = ""
    private var currentCustomizeAss = false
    private var currentAssScale = 1.0
    private var currentSubtitleBold = false
    private var currentSubtitlePos = 100
    private var appliedAssOverride: String?
    private var appliedAssScale = 1.0
    private var appliedAssBold: Bool?
    private var appliedSubPos: Int?
    private var pictureInPictureController: PlayerPictureInPictureController?
    var systemControlHandler: PlayerSystemControlHandler?
    var keepsPlaybackInBackground: Bool { pictureInPictureController?.keepsPlaybackAlive == true }

    private var isDolbyVisionColorspace = false

    private func setVideoColorMatrix(_ matrix: String?) {
        let dolbyVision = matrix?.lowercased() == "dolbyvision"
        guard dolbyVision != isDolbyVisionColorspace else { return }
        isDolbyVisionColorspace = dolbyVision
        pictureInPictureController?.setDolbyVisionColorspace(dolbyVision)
    }
    private var lastAppliedDrawableSize: CGSize = .zero
    private var externallyManagedViewSize: CGSize?
    private var pendingSurfaceLayoutWorkItems: [DispatchWorkItem] = []
    private var pendingLoadRequest: PendingLoadRequest?
    private var startupSubtitles: [PluginSubtitle] = []
    /// mpv's sub-add needs a loaded file. An add-on subtitle selected before that (Nuvio restores
    /// the remembered one as soon as add-ons answer, often while the stream still opens) waits here.
    private var pendingSubtitleUrl: String?
    private(set) var isFileLoaded = false
    private var pendingLoadRetryWorkItem: DispatchWorkItem?
    var mpv: OpaquePointer?
    private var cachedNowPlayingMetadata: CachedNowPlayingMetadata?
    private lazy var nowPlayingController = PlayerNowPlayingController(owner: self)
    private lazy var audioSessionController: PlayerAudioSessionController = {
        let controller = PlayerAudioSessionController()
        controller.onConfigurationChanged = { [weak self] in
            guard let self, self.mpv != nil else { return }
            self.publishCachedNowPlayingInfoIfNeeded()
            self.syncNowPlayingPlaybackState(isPlaying: self.isPlayerPlaying)
        }
        controller.onRouteChanged = { [weak self] lostHeadphones in
            guard let self, self.mpv != nil else { return }
            if lostHeadphones {
                if self.isPlayerPlaying { self.pausePlayback() }
            }
            self.audioHardwareChanged()
        }
        return controller
    }()
    private let eventQueue = DispatchQueue(label: "mpv-events", qos: .userInitiated)
    private let mpvQueue: DispatchQueue = {
        let queue = DispatchQueue(label: "mpv-properties", qos: .userInitiated)
        queue.setSpecific(key: MPVPlayerViewController.mpvQueueKey, value: ())
        return queue
    }()
    private static let mpvQueueKey = DispatchSpecificKey<Void>()

    private func onMpvQueue(_ work: @escaping () -> Void) {
        if DispatchQueue.getSpecific(key: Self.mpvQueueKey) != nil {
            work()
        } else {
            mpvQueue.async(execute: work)
        }
    }

    private let mpvLifecycleLock = NSLock()
    private var storedMpvGeneration: UInt64 = 0
    private var mpvGeneration: UInt64 {
        mpvLifecycleLock.lock()
        defer { mpvLifecycleLock.unlock() }
        return storedMpvGeneration
    }
    private func bumpMpvGeneration() {
        mpvLifecycleLock.lock()
        storedMpvGeneration &+= 1
        mpvLifecycleLock.unlock()
    }

    private func withMpvOnQueue(_ work: @escaping (OpaquePointer) -> Void) {
        guard mpv != nil else { return }
        let generation = mpvGeneration
        onMpvQueue { [weak self] in
            guard let self, self.mpvGeneration == generation, let ctx = self.mpv else { return }
            work(ctx)
        }
    }
    private let stateRefreshLock = NSLock()
    private var isPlaybackStateRefreshInFlight = false
    private var isTrackRefreshInFlight = false
    private var playbackStateGeneration: UInt64 = 0

    private let positionSampleLock = NSLock()
    private var positionSampleMs: Int64 = 0
    private var positionSampleTime: CFTimeInterval = 0
    private var positionSampleRate: Double = 0

    // Fork (24 Dec): only the info window shows these details (codec, bitrate): every second while it's open and in
    // a video's first 20 s, else every 15 s (some 30 questions to the player each time, for the whole film).
    private static let mediaInfoRefreshInterval: CFTimeInterval = 1.0
    private static let mediaInfoIdleInterval: CFTimeInterval = 15.0
    private static let mediaInfoQuickStart: CFTimeInterval = 20.0
    private var mediaInfoQuickUntil: CFTimeInterval = 0
    private var mediaInfoWanted = false
    private var mediaInfoReads = 0
    private let mediaInfoLock = NSLock()
    private var cachedMediaInfoJson = "{}"
    private var cachedVideoWidth = 0
    private var cachedVideoHeight = 0
    private var cachedFrameRate: Double = 30.0
    private var isMediaInfoRefreshInFlight = false
    private var lastMediaInfoRefreshTime: CFTimeInterval = 0
    private var mediaInfoGeneration: UInt64 = 0
    private var recentPlaybackLogs: [String] = []
    private var activeRequestHeaders: [String: String] = [:]
    private var keyboardShortcutsEnabled: Bool = true
    private var keyboardShortcutHandler: ((String) -> Void)?

    struct VideoOutputSettings {
        let hardwareDecoder: String
        let targetColorspaceHint: Bool
        let toneMapping: String
        let hdrComputePeak: Bool
        let targetPrimaries: String
        let targetTransfer: String
        let extendedDynamicRange: Bool
        let deband: Bool
        let interpolation: Bool
        let brightness: Int
        let contrast: Int
        let saturation: Int
        let gamma: Int
    }

    struct SubtitleStyleSettings {
        let textColor: String
        let backgroundColor: String
        let outlineColor: String
        let outlineSize: Float
        let bold: Bool
        let fontSize: Float
        let subPos: Int
        let stripSdh: Bool
        let styledOverlay: Bool
        let outlineBlur: Int
        let customizeAss: Bool
        let assScale: Double
    }

    private var lastLoadRequest: PendingLoadRequest?
    private var lastVideoOutputSettings: VideoOutputSettings?
    private var lastSubtitleStyle: SubtitleStyleSettings?
    private var lastAudioOutput: String?
    private var nightModeEnabled = false
    private var nightModeFilter: (filter: String, label: String)?
    private var animeShaderPaths: [String] = []
    private var motionInterpolation = false
    private var videoSyncBeforeMotionInterpolation: String?
    private var isNightModeFilterAttached = false
    private var lastResizeMode: Int?
    private var lastVideoZoom: Double?
    private var lastSubtitleDelayMs: Int?
    private var lastVolume: Float?
    private var lastMuted: Bool?
    private var lastSelectedAudioTrackId: Int?
    private var lastSelectedSubtitleTrackId: Int?
    private var isRecoveringFromDeviceLoss = false
    private var isDeviceLossRecoveryPending = false
    private var hasGivenUpOnDeviceLossRecovery = false
    private var isPlayerDestroyed = false
    private var softwareDecodeMemoryLimitsApplied = false
    private var highResolutionMemoryGuardApplied = false
    private var deviceLossRecoveryAttempts = 0
    private var lastDeviceLossRecoveryTime: CFTimeInterval = 0
    private var deviceLossDetectedAt: CFTimeInterval = 0
    private var deviceLossResumeSeconds: Double = 0
    private var deviceLossResumePlayback = false
    private var deviceLossRecoveryProbeWorkItem: DispatchWorkItem?
    private var isDeviceLossResumePending = false
    private var deviceLossResumeGeneration: UInt64 = 0
    private var deviceLossDetectedPositionSeconds: Double = 0
    private var deviceLossResumeTimeoutWorkItem: DispatchWorkItem?
    private var gpuProbeCommandQueue: MTLCommandQueue?
    private var gpuProbeBuffer: MTLBuffer?
    private var sawDeviceLossInLog = false

    private struct ThrottledLogEntry {
        let prefix: String
        let level: String
        let text: String
        var count: Int
        var lastEmitTime: CFTimeInterval
    }

    private static let logCoalesceInterval: CFTimeInterval = 2.0
    private let logCoalesceLock = NSLock()
    private var throttledLogEntries: [String: ThrottledLogEntry] = [:]

    var audioTracks: [TrackInfo] = []
    static let baseDemuxerLavfOptions = "protocol_whitelist=[file,crypto,data,http,https,tcp,tls]"
    var demuxerLavfOptions = MPVPlayerViewController.baseDemuxerLavfOptions
    private(set) var tracksGeneration: Int64 = 0
    var subtitleTracks: [TrackInfo] = []
    var isPlayerLoading: Bool = true
    var isPlayerPlaying: Bool = false
    var isPlayerEnded: Bool = false
    var durationMs: Int64 = 0
    var positionMs: Int64 = 0
    var networkSpeedBytesPerSecond: Int64 = -1
    var bufferedMs: Int64 = 0
    /// Fork: video downloaded ahead of the playing position (demuxer-cache-duration), or -1.
    var bufferedAheadMs: Int64 = -1
    /// Fork: where the next file should start (resume), so mpv opens it there instead of at 0:00 and jumping.
    var pendingStartMs: Int64 = 0

    /// Fork (22 Dec): the player's part of the energy line, last read by refreshPlayerDiagnostics (main thread).
    private(set) var lastPlayerDiagnostics = "player details not read yet"

    func refreshPlayerDiagnostics() {
        let pictureInPicture = pictureInPictureController?.takeJobCounts() ?? (told: 0, frames: 0)
        withMpvOnQueue { [weak self] _ in
            guard let self else { return }
            let line = self.decodingDiagnostics() + ", " + self.gpuPassesNote() + ", " +
                self.forkJobsNote(told: pictureInPicture.told, frames: pictureInPicture.frames)
            DispatchQueue.main.async { [weak self] in self?.lastPlayerDiagnostics = line }
        }
    }

    /// Fork: how the video is being decoded and shown, for the energy log.
    func decodingDiagnostics() -> String {
        guard mpv != nil else { return "player not running" }
        let decoder = getString("hwdec-current") ?? ""
        let codec = getString("video-codec") ?? "?"
        let width = getString("video-params/w") ?? "?"
        let height = getString("video-params/h") ?? "?"
        let transfer = getString("video-params/gamma") ?? ""
        let fps = Double(getString("estimated-vf-fps") ?? "").map { String(format: "%.1f", $0) } ?? "?"
        let dropped = getString("frame-drop-count") ?? "0"
        let decoderDropped = getString("decoder-frame-drop-count") ?? "0"
        let decodedOn = decoder.isEmpty || decoder == "no"
            ? "the main processor (software decoding: heavy)"
            : "the video chip (\(decoder))"
        return "video \(width)x\(height) \(codec)" + (transfer.isEmpty ? "" : " \(transfer)") +
            " decoded on \(decodedOn), \(fps) fps shown, \(dropped) frames dropped (\(decoderDropped) by the decoder), " +
            forkRenderSettingsNote()
    }
    /**
     * Fork (11 Dec): how long the graphics chip spends drawing each new frame, from mpv's own timing
     * of each drawing step (vo-passes), and the 3 biggest steps (e.g. scaling, HDR conversion), so a
     * log says what in the picture work heats the phone. Says so when the phone can't time it.
     */
    /// Fork (12 Dec): when jumping back, says whether the spot is still kept in memory (instant) or has
    /// to load again, so "going back feels like loading" can be checked in the log.
    ///
    /// Fork (22 Dec): read on the player's own queue, before the jump itself (same queue), so the screen
    /// doesn't wait for it.
    func logJumpBack(toSeconds target: Double) {
        guard target < Double(positionMs) / 1000.0 - 1 else { return }
        withMpvOnQueue { [weak self] ctx in self?.logJumpBackOnQueue(ctx, target: target) }
    }

    private func logJumpBackOnQueue(_ ctx: OpaquePointer, target: Double) {
        let now = getDouble("time-pos")
        guard target < now - 1 else { return }
        var node = mpv_node()
        guard mpv_get_property(ctx, "demuxer-cache-state", MPV_FORMAT_NODE, &node) >= 0 else { return }
        defer { mpv_free_node_contents(&node) }
        func child(_ parent: mpv_node, _ key: String) -> mpv_node? {
            guard parent.format == MPV_FORMAT_NODE_MAP,
                  let list = parent.u.list?.pointee,
                  let keys = list.keys,
                  let values = list.values else { return nil }
            for index in 0..<Int(list.num) {
                if let name = keys[index], String(cString: name) == key { return values[index] }
            }
            return nil
        }
        func number(_ value: mpv_node?) -> Double? {
            guard let value else { return nil }
            if value.format == MPV_FORMAT_DOUBLE { return value.u.double_ }
            if value.format == MPV_FORMAT_INT64 { return Double(value.u.int64) }
            return nil
        }
        var keptFrom = now
        var kept = false
        if let ranges = child(node, "seekable-ranges"), ranges.format == MPV_FORMAT_NODE_ARRAY,
           let array = ranges.u.list?.pointee, let values = array.values {
            for index in 0..<Int(array.num) {
                guard let start = number(child(values[index], "start")),
                      let end = number(child(values[index], "end")) else { continue }
                if start <= now + 0.5 && end >= now - 0.5 { keptFrom = min(keptFrom, start) }
                if target >= start && target <= end { kept = true }
            }
        }
        let totalMb = (number(child(node, "total-bytes")) ?? 0) / 1_048_576
        let limitMb = Double(getInt("demuxer-max-back-bytes")) / 1_048_576
        InAppLogBridge.shared.info(
            tag: "MPV/iOS",
            message: String(format: "jump back %.0f s (to %.0f s): ", now - target, target) +
                (kept ? "still kept in memory, plays at once" : "older than what's kept, has to load again") +
                String(format: " (kept: the last %.0f s behind, %.0f MB in memory; limit behind %.0f MB)", max(0, now - keptFrom), totalMb, limitMb)
        )
    }

    func gpuPassesNote() -> String {
        guard let ctx = mpv else { return "graphics chip time: player not running" }
        var node = mpv_node()
        guard mpv_get_property(ctx, "vo-passes", MPV_FORMAT_NODE, &node) >= 0 else {
            return "graphics chip time: not reported by the player"
        }
        defer { mpv_free_node_contents(&node) }
        func child(_ parent: mpv_node, _ key: String) -> mpv_node? {
            guard parent.format == MPV_FORMAT_NODE_MAP,
                  let list = parent.u.list?.pointee,
                  let keys = list.keys,
                  let values = list.values else { return nil }
            for index in 0..<Int(list.num) {
                if let name = keys[index], String(cString: name) == key { return values[index] }
            }
            return nil
        }
        guard let fresh = child(node, "fresh"),
              fresh.format == MPV_FORMAT_NODE_ARRAY,
              let array = fresh.u.list?.pointee,
              let values = array.values else {
            return "graphics chip time: not reported by the player"
        }
        var totalNanos: Int64 = 0
        var steps: [(String, Int64)] = []
        for index in 0..<Int(array.num) {
            let step = values[index]
            var description = "?"
            if let desc = child(step, "desc"), desc.format == MPV_FORMAT_STRING, let text = desc.u.string {
                description = String(cString: text)
            }
            var average: Int64 = 0
            if let avg = child(step, "avg"), avg.format == MPV_FORMAT_INT64 { average = avg.u.int64 }
            totalNanos += average
            steps.append((description, average))
        }
        guard totalNanos > 0 else { return "graphics chip time: not measurable on this phone (\(steps.count) drawing steps)" }
        let fps = Double(getString("estimated-vf-fps") ?? "") ?? 24
        let busy = Double(totalNanos) * fps / 1_000_000_000 * 100
        let biggest = steps.sorted { $0.1 > $1.1 }.prefix(3)
            .map { "\($0.0.prefix(40)) \(String(format: "%.1f", Double($0.1) / 1_000_000)) ms" }
            .joined(separator: ", ")
        // Fork (11 Dec): a hot phone slows its chips down, so the same work takes longer per frame.
        let heat = ProcessInfo.processInfo.thermalState
        let slowed = (heat == .serious || heat == .critical) ? "; phone hot: chip slowed down, so the same work takes longer" : ""
        return "graphics chip \(String(format: "%.1f", Double(totalNanos) / 1_000_000)) ms per frame " +
            "(about \(Int(busy))% busy at \(Int(fps.rounded())) fps; biggest steps: \(biggest)\(slowed))"
    }

    var currentSpeed: Float = 1.0
    var currentErrorMessage: String {
        errorStateLock.lock()
        defer { errorStateLock.unlock() }
        return _currentErrorMessage ?? ""
    }
    private var _currentErrorMessage: String?
    private var isEmbeddedPreviewMode = false

    init() {
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
    }

    override var canBecomeFirstResponder: Bool {
        !isEmbeddedPreviewMode
    }

    override var prefersHomeIndicatorAutoHidden: Bool {
        !isEmbeddedPreviewMode
    }

    override var preferredScreenEdgesDeferringSystemGestures: UIRectEdge {
        isEmbeddedPreviewMode ? [] : [.bottom, .left, .right]
    }

    override var prefersStatusBarHidden: Bool {
        !isEmbeddedPreviewMode
    }

    override var preferredStatusBarUpdateAnimation: UIStatusBarAnimation {
        .fade
    }

    // MARK: - Lifecycle

    private final class WeakPlayer {
        weak var value: MPVPlayerViewController?
        init(_ value: MPVPlayerViewController) { self.value = value }
    }

    private static var livePlayers: [WeakPlayer] = []

    private func retireOtherPlayers() {
        guard !isEmbeddedPreviewMode else { return }
        let others = Self.livePlayers.compactMap(\.value).filter { other in
            other !== self &&
                !other.isEmbeddedPreviewMode &&
                !other.isPlayerDestroyed &&
                !PlayerPictureInPictureParking.shared.isParked(player: other)
        }
        Self.livePlayers.removeAll { $0.value == nil }
        Self.livePlayers.append(WeakPlayer(self))
        for other in others {
            other.destroyPlayer()
        }
        if PlayerPictureInPictureParking.shared.hasParkedPlayer {
            PlayerPictureInPictureParking.shared.closeParked()
        }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        view.layer.masksToBounds = true

        metalLayer.contentsGravity = .resize
        if metalLayer.device == nil { metalLayer.device = MTLCreateSystemDefaultDevice() }
        metalLayer.contentsScale = renderScale()
        metalLayer.pixelFormat = .rgba16Float
        metalLayer.framebufferOnly = false
        metalLayer.backgroundColor = UIColor.black.cgColor
        metalLayer.wantsExtendedDynamicRangeContent = lastVideoOutputSettings?.extendedDynamicRange ?? true
        metalLayer.anchorPoint = CGPoint(x: 0, y: 0)
        metalLayer.position = .zero
        metalLayer.onPreferredDrawableSizeRestored = { requested, preferred in
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "Drawable size \(Int(requested.width))x\(Int(requested.height)) below the view's " +
                    "\(Int(preferred.width))x\(Int(preferred.height)); keeping the native size"
            )
        }
        metalLayer.onRenderingSuspensionChanged = { suspended, reason in
            if suspended {
                InAppLogBridge.shared.warn(
                    tag: "MPV/iOS",
                    message: "Drawable acquisition suspended (\(reason)); iOS is likely denying " +
                        "background GPU work. Rendering will resume when the app is visible again."
                )
            } else {
                InAppLogBridge.shared.info(
                    tag: "MPV/iOS",
                    message: "Drawable acquisition resumed (\(reason))"
                )
            }
        }
        let pip = PlayerPictureInPictureController(owner: self, metalLayer: metalLayer)
        pictureInPictureController = pip
        pip.setDolbyVisionColorspace(isDolbyVisionColorspace)
        if mpv != nil {
            pip.setSubtitleText(getString("sub-text") ?? "", bold: lastSubtitleStyle?.bold ?? false)
        }
        view.layer.addSublayer(pip.displayLayer)
        view.layer.addSublayer(metalLayer)
        layoutPlayerSurfaces()

        retireOtherPlayers()
        setupMpv()
        if let settings = lastVideoOutputSettings {
            configureVideoOutput(
                hardwareDecoder: settings.hardwareDecoder,
                targetColorspaceHint: settings.targetColorspaceHint,
                toneMapping: settings.toneMapping,
                hdrComputePeak: settings.hdrComputePeak,
                targetPrimaries: settings.targetPrimaries,
                targetTransfer: settings.targetTransfer,
                extendedDynamicRange: settings.extendedDynamicRange,
                deband: settings.deband,
                interpolation: settings.interpolation,
                brightness: settings.brightness,
                contrast: settings.contrast,
                saturation: settings.saturation,
                gamma: settings.gamma
            )
        }
        if let audioOutput = lastAudioOutput { setStringProperty("ao", audioOutput) }
        if !isEmbeddedPreviewMode {
            activateAudioSessionForPlayback()
        }
        setupNotifications()
        refreshImmersiveSystemUI()
    }

    func setPictureInPicturePlaceholderVisible(_ visible: Bool) {
        SystemUI.shared.setPictureInPicturePlaceholder(self, visible: visible)
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        refreshImmersiveSystemUI()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        layoutPlayerSurfaces()
        attemptStartPendingLoad()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if !isEmbeddedPreviewMode {
            publishImmersiveSystemUIVisibility(isVisible: true)
            refreshImmersiveSystemUI()
            becomeFirstResponder()
            UIApplication.shared.beginReceivingRemoteControlEvents()
            publishCachedNowPlayingInfoIfNeeded()
        }
        syncVideoSurfaceLayout()
        attemptStartPendingLoad()
    }

    override func viewWillDisappear(_ animated: Bool) {
        if !isEmbeddedPreviewMode {
            publishImmersiveSystemUIVisibility(isVisible: false)
        }
        super.viewWillDisappear(animated)
    }

    override func didMove(toParent parent: UIViewController?) {
        super.didMove(toParent: parent)
        if parent == nil {
            publishImmersiveSystemUIVisibility(isVisible: false)
        }
    }

    func hostDidLeaveParent() {
        publishImmersiveSystemUIVisibility(isVisible: false)
    }

    override func viewSafeAreaInsetsDidChange() {
        super.viewSafeAreaInsetsDidChange()
        syncVideoSurfaceLayout()
        refreshImmersiveSystemUI()
        attemptStartPendingLoad()
    }

    override func viewWillTransition(to size: CGSize, with coordinator: UIViewControllerTransitionCoordinator) {
        super.viewWillTransition(to: size, with: coordinator)

        syncVideoSurfaceLayoutNow(scheduleDeferredPasses: false)
        coordinator.animate(alongsideTransition: { [weak self] _ in
            self?.syncVideoSurfaceLayoutNow(scheduleDeferredPasses: false)
        }, completion: { [weak self] _ in
            self?.syncVideoSurfaceLayout()
            self?.attemptStartPendingLoad()
        })
    }

    func syncVideoSurfaceLayout(size: CGSize) {
        if Thread.isMainThread {
            syncVideoSurfaceLayoutNow(size: size, scheduleDeferredPasses: true)
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.syncVideoSurfaceLayoutNow(size: size, scheduleDeferredPasses: true)
            }
        }
    }

    private func syncVideoSurfaceLayout() {
        if Thread.isMainThread {
            syncVideoSurfaceLayoutNow(size: nil, scheduleDeferredPasses: true)
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.syncVideoSurfaceLayoutNow(size: nil, scheduleDeferredPasses: true)
            }
        }
    }

    private func syncVideoSurfaceLayoutNow(size: CGSize? = nil, scheduleDeferredPasses: Bool) {
        guard isViewLoaded else { return }
        if let size, size.width > 1, size.height > 1 {
            externallyManagedViewSize = size
            applyExternallyManagedViewSize(size)
        }
        view.setNeedsLayout()
        view.layoutIfNeeded()
        layoutPlayerSurfaces()

        if scheduleDeferredPasses {
            scheduleDeferredSurfaceLayoutPasses()
        }
    }

    private func scheduleDeferredSurfaceLayoutPasses() {
        pendingSurfaceLayoutWorkItems.forEach { $0.cancel() }
        pendingSurfaceLayoutWorkItems.removeAll(keepingCapacity: true)

        [0.0, 0.05, 0.15, 0.35].forEach { delay in
            let workItem = DispatchWorkItem { [weak self] in
                self?.syncVideoSurfaceLayoutNow(scheduleDeferredPasses: false)
            }
            pendingSurfaceLayoutWorkItems.append(workItem)
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: workItem)
        }
    }

    private func applyExternallyManagedViewSize(_ size: CGSize) {
        let targetBounds = CGRect(origin: .zero, size: size)
        if view.bounds != targetBounds {
            view.bounds = targetBounds
        }

        var targetFrame = view.frame
        if targetFrame.size != size {
            targetFrame.size = size
            view.frame = targetFrame
        }
    }

    private var audioReloadWorkItem: DispatchWorkItem?
    private var lastAudioReloadLatency: TimeInterval = 0

    private func audioHardwareChanged() {
        audioReloadWorkItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.mpv != nil, !self.isPlayerDestroyed else { return }
            self.reopenAudioOutput()
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in
                guard let self, self.mpv != nil, !self.isPlayerDestroyed,
                      abs(AVAudioSession.sharedInstance().outputLatency - self.lastAudioReloadLatency) > 0.03 else { return }
                self.reopenAudioOutput()
            }
        }
        audioReloadWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6, execute: item)
    }

    private func reopenAudioOutput() {
        let session = AVAudioSession.sharedInstance()
        lastAudioReloadLatency = session.outputLatency
        InAppLogBridge.shared.info(
            tag: "MPV/iOS",
            message: "Audio output reopened: \(session.currentRoute.outputs.map(\.portType.rawValue).joined(separator: ",")) latency=\(Int(session.outputLatency * 1000))ms"
        )
        command("ao-reload", checkForErrors: false)
        let generation = mpvGeneration
        mpvQueue.asyncAfter(deadline: .now() + 0.8) { [weak self] in
            guard let self, self.mpvGeneration == generation, self.mpv != nil, !self.getFlag("pause") else { return }
            let before = self.getDouble("time-pos")
            self.mpvQueue.asyncAfter(deadline: .now() + 1.2) { [weak self] in
                guard let self, self.mpvGeneration == generation, self.mpv != nil,
                      !self.getFlag("pause"), !self.getFlag("seeking"),
                      !self.getFlag("paused-for-cache"), !self.getFlag("eof-reached"),
                      self.getDouble("time-pos") <= before + 0.05 else { return }
                InAppLogBridge.shared.warn(tag: "MPV/iOS", message: "Playback stood still after a sound change; restarting it")
                self.setFlag("pause", true)
                self.setFlag("pause", false)
            }
        }
    }

    private func renderScale() -> CGFloat {
        let screen = view.window?.screen ?? UIScreen.main
        return max(screen.scale, screen.nativeScale)
    }

    private func layoutPlayerSurfaces() {
        let bounds = CGRect(origin: .zero, size: externallyManagedViewSize ?? view.bounds.size)
        guard bounds.width > 1, bounds.height > 1 else { return }

        let scale = renderScale()
        let drawableSize = CGSize(
            width: (bounds.width * scale).rounded(.toNearestOrAwayFromZero),
            height: (bounds.height * scale).rounded(.toNearestOrAwayFromZero)
        )

        CATransaction.begin()
        CATransaction.setDisableActions(true)
        metalLayer.contentsScale = scale
        metalLayer.position = .zero
        metalLayer.bounds = CGRect(origin: .zero, size: bounds.size)
        pictureInPictureController?.displayLayer.frame = bounds
        metalLayer.preferredDrawableSize = drawableSize
        let drawableSizeChanged = drawableSize != lastAppliedDrawableSize || metalLayer.drawableSize != drawableSize
        if drawableSizeChanged {
            // mpv's moltenvk context polls drawableSize and resizes its swapchain.
            metalLayer.drawableSize = drawableSize
            lastAppliedDrawableSize = drawableSize
        }
        CATransaction.commit()
        if drawableSizeChanged {
            command("osd-overlay", args: ["1", "ass-events", ""], checkForErrors: false)
        }
    }

    // MARK: - MPV Setup

    private func setupMpv() {
        mpv = mpv_create()
        guard mpv != nil else {
            print("[MPV] Failed to create mpv instance")
            InAppLogBridge.shared.error(tag: "MPV/iOS", message: "Failed to create mpv instance")
            return
        }

        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Initializing mpv vo=gpu-next gpu-api=vulkan gpu-context=moltenvk hwdec=videotoolbox")
        checkError(mpv_request_log_messages(mpv, "warn"))

        var layerPointer = Int64(Int(bitPattern: Unmanaged.passUnretained(metalLayer).toOpaque()))
        checkError(mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &layerPointer))
        setSetupOption("vo", "gpu-next")
        setSetupOption("gpu-api", "vulkan")
        setSetupOption("gpu-context", "moltenvk")
        setSetupOption("hwdec", "videotoolbox")
        setSetupOption("hwdec-software-fallback", "300")
        setSetupOption("hwdec-extra-frames", Self.isMemoryConstrained ? "1" : "3")
        setSetupOption("ao", Self.defaultAudioOutput)
        setSetupOption("audio-exclusive", "yes")
        setSetupOption("audio-channels", "auto")
        setSetupOption("audio-fallback-to-null", "yes")
        setSetupOption("volume-max", "200")
        setSetupOption("volume", "100")
        setSetupOption("volume-gain-max", "12")
        setSetupOption("volume-gain", "0")
        setSetupOption("vulkan-swap-mode", "fifo")
        setSetupOption("vulkan-queue-count", "1")
        setSetupOption("vulkan-async-compute", "no")
        setSetupOption("vulkan-async-transfer", "no")
        setSetupOption("video-rotate", "no")
        setSetupOption("subs-match-os-language", "yes")
        setSetupOption("subs-fallback", "yes")
        setSetupOption("sub-ass-override", "no")
        if !animeShaderPaths.isEmpty {
            setSetupOption("glsl-shaders", animeShaderPaths.joined(separator: ":"))
        }
        if motionInterpolation {
            videoSyncBeforeMotionInterpolation = "audio"
            setSetupOption("interpolation", "yes")
            setSetupOption("video-sync", "display-resample")
            setSetupOption("tscale", "oversample")
        }
        configureBundledSubtitleFont()
        setSetupOption("keep-open", "yes")
        setSetupOption("target-colorspace-hint", "yes")
        setSetupOption("tone-mapping", "auto")
        setSetupOption("hdr-compute-peak", "yes")
        // Fork (11 Dec): colour detail is stored at quarter size in nearly every video; mpv's default
        // enlarges it with lanczos (two extra drawing steps, ~7 of ~10 ms per 4K frame on the graphics
        // chip). Bilinear is done by the chip's own hardware, nearly free, and looks the same on a phone.
        setSetupOption("cscale", "bilinear")
        // Fork (12 Dec): enlarging 1080p to the screen with mpv's default lanczos took ~6 of ~7 ms per
        // frame on the graphics chip; catmull_rom (a sharp 4x4 filter instead of 6x6) costs about half
        // and looks nearly the same at the small 1080p -> phone-screen step. 4K uses dscale, not this.
        setSetupOption("scale", "catmull_rom")
        setSetupOption("demuxer-max-bytes", "\(Self.isMemoryConstrained ? Self.constrainedDemuxerMaxBytes : Self.demuxerMaxBytes)")
        setSetupOption("demuxer-max-back-bytes", "\(Self.isMemoryConstrained ? Self.constrainedDemuxerMaxBackBytes : Self.demuxerMaxBackBytes)")
        // Fork: after a jump, carry on once half a second of video is ready (mpv's default waits 1 s).
        setSetupOption("cache-pause-wait", "0.5")
        if Self.isMemoryConstrained {
            setSetupOption("linear-downscaling", "no")
            setSetupOption("correct-downscaling", "no")
            setSetupOption("dscale", "bilinear")
        }
        setSetupOption("demuxer-lavf-o", Self.baseDemuxerLavfOptions)

        checkError(mpv_initialize(mpv))
        isNightModeFilterAttached = false
        applyNightModeFilter()
        // Fork: start in cooler video if the phone is already warm.
        forkApplyCoolerVideo()

        mpv_observe_property(mpv, 0, "pause", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "paused-for-cache", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "core-idle", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "eof-reached", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "seeking", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 0, "track-list/count", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, 0, "current-tracks/sub/id", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, 0, "sub-text", MPV_FORMAT_STRING)
        mpv_observe_property(mpv, 0, "video-params/colormatrix", MPV_FORMAT_STRING)

        mpv_set_wakeup_callback(mpv, { ctx in
            let vc = unsafeBitCast(ctx, to: MPVPlayerViewController.self)
            vc.readEvents()
        }, UnsafeMutableRawPointer(Unmanaged.passUnretained(self).toOpaque()))
    }

    private static let demuxerMaxBytes = 64 * 1024 * 1024

    // Fork (9 Dec): 96 MB (was 32 MB, about 7-10 s of 4K) so jumping back up to ~30 s is instant.
    // Fork (12 Dec): 160 MB (owner: going back after watching a while felt like loading). About 30-80 s
    // of 4K, several minutes of 1080p. The low-memory guards below still cut it when memory is short.
    private static let demuxerMaxBackBytes = 160 * 1024 * 1024

    private static let constrainedDemuxerMaxBytes = 32 * 1024 * 1024

    private static let constrainedDemuxerMaxBackBytes = 8 * 1024 * 1024

    private static var isMemoryConstrained: Bool {
        os_proc_available_memory() < 2 * 1024 * 1024 * 1024
    }

    private func setSetupOption(_ name: String, _ value: String) {
        guard let ctx = mpv else { return }
        let status = mpv_set_option_string(ctx, name, value)
        if status < 0 {
            let reason = String(cString: mpv_error_string(status))
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "Ignoring mpv option \(name)=\(value): \(reason)"
            )
        }
    }

    private func configureBundledSubtitleFont() {
        guard let fontURL = Bundle.main.url(
            forResource: "NotoSans-Regular",
            withExtension: "ttf"
        ) else {
            print("[MPV] Bundled subtitle font is missing")
            return
        }

        let configDirectory = fontURL.deletingLastPathComponent().path
        let fontsDirectory = Self.dedicatedSubtitleFontsDirectory(copying: fontURL) ?? configDirectory
        checkError(mpv_set_option_string(mpv, "config", "yes"))
        configDirectory.withCString { path in
            checkError(mpv_set_option_string(mpv, "config-dir", path))
        }
        fontsDirectory.withCString { path in
            checkError(mpv_set_option_string(mpv, "sub-fonts-dir", path))
        }
        checkError(mpv_set_option_string(mpv, "sub-font", "Noto Sans"))
        print("[MPV] Using bundled subtitle font: \(fontURL.lastPathComponent)")
    }

    private static func dedicatedSubtitleFontsDirectory(copying fontURL: URL) -> String? {
        let manager = FileManager.default
        guard let caches = manager.urls(for: .cachesDirectory, in: .userDomainMask).first else { return nil }
        let directory = caches.appendingPathComponent("mpv-subtitle-fonts", isDirectory: true)
        let target = directory.appendingPathComponent(fontURL.lastPathComponent)
        do {
            try manager.createDirectory(at: directory, withIntermediateDirectories: true)
            let sourceSize = (try? manager.attributesOfItem(atPath: fontURL.path)[.size] as? NSNumber)?.int64Value
            let targetSize = (try? manager.attributesOfItem(atPath: target.path)[.size] as? NSNumber)?.int64Value
            if sourceSize == nil || sourceSize != targetSize {
                if manager.fileExists(atPath: target.path) {
                    try manager.removeItem(at: target)
                }
                try manager.copyItem(at: fontURL, to: target)
            }
            return directory.path
        } catch {
            InAppLogBridge.shared.info(tag: "MPV/Fonts", message: "dedicated subtitle font folder unavailable: \(error.localizedDescription)")
            return nil
        }
    }

    private func setupNotifications() {
        NotificationCenter.default.addObserver(self, selector: #selector(enterBackground),
                                               name: UIApplication.didEnterBackgroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(enterForeground),
                                               name: UIApplication.willEnterForegroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(didBecomeActive),
                                               name: UIApplication.didBecomeActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(willResignActive),
                                               name: UIApplication.willResignActiveNotification, object: nil)
        // Fork: cooler video while the phone is warm.
        NotificationCenter.default.addObserver(self, selector: #selector(forkThermalStateChanged),
                                               name: ProcessInfo.thermalStateDidChangeNotification, object: nil)
        // Fork (22 Dec): give back the video kept for jumping back when iOS says memory is low.
        NotificationCenter.default.addObserver(self, selector: #selector(forkMemoryWarning),
                                               name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
    }

    // MARK: Fork: low memory

    @objc private func forkMemoryWarning() {
        guard mpv != nil, !isPlayerDestroyed else { return }
        let freeMb = Int(os_proc_available_memory()) / (1024 * 1024)
        setStringProperty("demuxer-max-back-bytes", "\(Self.constrainedDemuxerMaxBackBytes)")
        InAppLogBridge.shared.warn(
            tag: "MPV/iOS",
            message: "iOS says memory is low (\(freeMb) MB left for the app): keeping only " +
                "\(Self.constrainedDemuxerMaxBackBytes / 1_048_576) MB of watched video for this film, so jumping back may load again"
        )
    }

    // MARK: Fork: cooler video when warm

    // While iOS says the phone is warm or hotter: HDR peak detection off (HDR10 and Dolby Vision files
    // carry their own brightness data), the light way of shrinking 4K to the screen (what phones with
    // little memory already use) and deband off. HDR itself stays on. Back to full quality when normal.
    private var coolerVideoOn = false
    private var coolerSaved: [String: String] = [:]

    @objc private func forkThermalStateChanged() {
        DispatchQueue.main.async { [weak self] in self?.forkApplyCoolerVideo() }
    }

    /// Fork (22 Dec): a rebuilt player core starts with the normal settings; put "cooler video" back on it
    /// if the phone is still warm (before, only part of it came back).
    private func forkReapplyCoolerVideo() {
        guard coolerVideoOn else { return }
        coolerVideoOn = false
        coolerSaved.removeAll()
        forkApplyCoolerVideo()
    }

    private func forkApplyCoolerVideo() {
        guard mpv != nil else { return }
        let state = ProcessInfo.processInfo.thermalState
        let warm = state == .fair || state == .serious || state == .critical
        guard warm != coolerVideoOn else { return }
        coolerVideoOn = warm
        let shrinkOptions = ["dscale", "linear-downscaling", "correct-downscaling"]
        if warm {
            if !MPVPlayerViewController.isMemoryConstrained {
                for name in shrinkOptions {
                    if let value = getString(name) { coolerSaved[name] = value }
                }
                setStringProperty("dscale", "bilinear")
                setStringProperty("linear-downscaling", "no")
                setStringProperty("correct-downscaling", "no")
            }
            setStringProperty("hdr-compute-peak", "no")
            setStringProperty("deband", "no")
            InAppLogBridge.shared.info(
                tag: "Player/Energy",
                message: "phone is warm: cooler video on (HDR peak detection off, lighter 4K shrinking, deband off; HDR stays on)"
            )
        } else {
            for (name, value) in coolerSaved { setStringProperty(name, value) }
            coolerSaved.removeAll()
            let settings = lastVideoOutputSettings
            setStringProperty("hdr-compute-peak", (settings?.hdrComputePeak ?? true) ? "yes" : "no")
            setStringProperty("deband", (settings?.deband ?? false) ? "yes" : "no")
            InAppLogBridge.shared.info(tag: "Player/Energy", message: "phone back to normal: full-quality video again")
        }
    }

    /// Fork: the player settings that cost the most while playing, for the energy log.
    func forkRenderSettingsNote() -> String {
        guard mpv != nil else { return "" }
        let peak = getString("hdr-compute-peak") ?? "?"
        let deband = getString("deband") ?? "?"
        let interpolation = getString("interpolation") ?? "?"
        let shrink = getString("dscale") ?? "?"
        let correct = getString("correct-downscaling") ?? "?"
        let colourScale = getString("cscale") ?? "?"
        let enlarge = getString("scale") ?? "?"
        return "player settings: HDR peak detection \(peak), deband \(deband), smooth motion \(interpolation), " +
            "4K shrinking \(shrink) (correct \(correct)), colour detail scaling \(colourScale), enlarging \(enlarge)" + (coolerVideoOn ? ", cooler video ON (phone warm)" : "")
    }

    @objc private func willResignActive() {
        guard mpv != nil else { return }
        pictureInPictureController?.takeSpareFrameNow()
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            if self.hwdecBeforeBackground == nil {
                self.hwdecBeforeBackground = self.getString("hwdec-current")
            }
        }
    }

    private var hwdecBeforeBackground: String?

    @objc private func enterBackground() {
        metalLayer.releasePendingDrawable()
        guard mpv != nil else { return }
        forkVideoHeld = false
        forkVideoKept = false
        forkWatchesReturn = false
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            self.hwdecBeforeBackground = self.getString("hwdec-current")
        }
        if pictureInPictureController?.enteredBackground() == true { return }
        beginBackgroundGracePeriod()
    }

    private static let backgroundGraceInterval: TimeInterval = 10
    private var backgroundGraceWorkItem: DispatchWorkItem?

    func beginBackgroundGracePeriod() {
        cancelBackgroundGracePeriod()
        forkHoldVideo()
        guard isPlayerPlaying else { return }
        let item = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.backgroundGraceWorkItem = nil
            guard self.mpv != nil,
                  UIApplication.shared.applicationState == .background,
                  self.pictureInPictureController?.keepsPlaybackAlive != true else { return }
            InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Background grace period ended; pausing playback")
            self.forkPauseWhileAway()
        }
        backgroundGraceWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.backgroundGraceInterval, execute: item)
    }

    private func cancelBackgroundGracePeriod() {
        backgroundGraceWorkItem?.cancel()
        backgroundGraceWorkItem = nil
    }

    func pauseBackgroundPlayback() {
        pausePlayback()
        forkHoldVideo()
    }

    func restoreBackgroundVideo() {
        forkBringVideoBack()
    }

    // MARK: Fork: leaving the app and coming back

    // Fork (26 Dec): leaving the app switched the picture off (vid=no), and the player then throws away all the
    // video it has loaded, so the film had to load again after every look at another app or the notifications. Now
    // the video stays: while the app is away the player draws nothing (the switch picture-in-picture uses), and it
    // makes a new video chip session by itself afterwards. Away 5 minutes or longer: loads fresh, as before.
    private static let forkKeepVideoSeconds: TimeInterval = 5 * 60
    private static let comingBackTag = "Player/ComingBack"
    // A wall clock on purpose: the other clocks stand still while the phone sleeps.
    private var forkLeftAt = Date()
    private var forkVideoHeld = false
    private var forkVideoKept = false
    private var forkWatchesReturn = false
    /// What you (or the player's screen) asked for last, not whether the film happens to be moving.
    private var forkWantsPlaying = true
    private var forkPlayAfterReturn = false
    private var forkRestOnWhenLeft = false

    private func forkHoldVideo() {
        // Once per time away: a video that was switched off can't be kept any more.
        guard !forkVideoHeld else { return }
        forkVideoHeld = true
        forkLeftAt = Date()
        let nothingDrawn = pictureInPictureController != nil && metalLayer.nuvioPiPConsumesVideo
        forkVideoKept = isFileLoaded && !isEmbeddedPreviewMode && nothingDrawn
        if !forkVideoKept { setStringProperty("vid", "no") }
        guard !isEmbeddedPreviewMode else { return }
        let state = forkWantsPlaying ? "playing" : "paused"
        let video = forkVideoKept ? "loaded video kept" : "video switched off (nothing to keep yet)"
        InAppLogBridge.shared.info(tag: Self.comingBackTag, message: "app left while \(state): \(video)")
        mpvQueue.async { [weak self] in
            guard let self else { return }
            self.forkRestOnWhenLeft = self.downloadRestOn
        }
    }

    /// Paused by the app because it's away: the film goes on by itself when you're back.
    func forkPauseWhileAway() {
        let wanted = forkWantsPlaying
        forkHoldVideo()
        pausePlayback()
        forkWantsPlaying = wanted
    }

    private func forkBringVideoBack() {
        guard forkVideoHeld else {
            setStringProperty("vid", "auto")
            return
        }
        forkVideoHeld = false
        let away = max(0, Date().timeIntervalSince(forkLeftAt))
        let kept = forkVideoKept
        forkVideoKept = false
        let fresh = away >= Self.forkKeepVideoSeconds
        if !kept {
            setStringProperty("vid", "auto")
        } else if fresh {
            setStringProperty("vid", "no")
            setStringProperty("vid", "auto")
        } else {
            forkDrawAgain()
        }
        forkWatchesReturn = kept && !fresh && forkWantsPlaying
        guard isFileLoaded, !isEmbeddedPreviewMode else { return }
        forkPlayAfterReturn = !forkWantsPlaying
        let video = fresh ? "loaded fresh" : (kept ? "video kept" : "video dropped")
        forkWatchReturn(
            what: "back after \(Int(away)) s: \(video)",
            playing: forkWantsPlaying,
            canRepair: forkWatchesReturn
        )
    }

    /// A paused film shows its picture again without loading anything.
    private func forkDrawAgain() {
        command("osd-overlay", args: ["1", "ass-events", ""], checkForErrors: false)
    }

    private func forkDrawAgainIfPaused() {
        guard mpv != nil, isFileLoaded, !forkWantsPlaying else { return }
        forkDrawAgain()
    }

    /// Says in the log how coming back went. [canRepair]: the video was kept while the film went on for a few
    /// seconds; if picture and sound don't fit any more, the picture starts again where the sound is, from memory.
    private func forkWatchReturn(what: String, playing: Bool, canRepair: Bool) {
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            let now = CACurrentMediaTime()
            self.downloadCameBackAt = now
            let decoder = self.hwdecBeforeBackground ?? ""
            if canRepair { self.hwdecBeforeBackground = nil }
            let watch = ForkReturnWatch(
                what: what,
                playing: playing,
                canRepair: canRepair,
                videoChip: !decoder.isEmpty && decoder != "no",
                startedAt: now,
                position: self.getDouble("time-pos")
            )
            self.forkLookAtReturn(watch, generation: coreGeneration)
        }
    }

    private final class ForkReturnWatch {
        let what: String
        let playing: Bool
        let canRepair: Bool
        let videoChip: Bool
        let startedAt: CFTimeInterval
        let position: Double
        var loaded = false
        var repaired = false

        init(what: String, playing: Bool, canRepair: Bool, videoChip: Bool, startedAt: CFTimeInterval, position: Double) {
            self.what = what
            self.playing = playing
            self.canRepair = canRepair
            self.videoChip = videoChip
            self.startedAt = startedAt
            self.position = position
        }
    }

    /// On the player's own queue, 10 times a second, until the film moves (or 15 s).
    private func forkLookAtReturn(_ watch: ForkReturnWatch, generation: UInt64) {
        guard mpvGeneration == generation, mpv != nil else { return }
        let seconds = CACurrentMediaTime() - watch.startedAt
        let paused = getFlag("pause")
        let seeking = getFlag("seeking")
        let waiting = getFlag("paused-for-cache")
        if waiting { watch.loaded = true }
        let position = getDouble("time-pos")
        // The position follows the picture, not the sound, so a stuck picture doesn't count as moving.
        let moves = !paused && !seeking && !waiting && abs(position - watch.position) > 0.05
        let sound = getDouble("audio-pts")
        let apart = sound > 0 && abs(sound - position) > 0.7
        let decoder = watch.canRepair && watch.videoChip ? (getString("hwdec-current") ?? "") : "same"
        let chipLost = decoder.isEmpty || decoder == "no"
        let stuck = seconds >= 1 && (!moves || apart)

        if watch.canRepair, !watch.repaired, !paused, !seeking, !waiting, stuck || chipLost {
            watch.repaired = true
            let target = sound > 0 ? sound : position
            InAppLogBridge.shared.info(
                tag: Self.comingBackTag,
                message: String(format: "picture at %.1f s, sound at %.1f s: the picture starts again there, from memory", position, sound) +
                    (chipLost ? " (the video chip was lost)" : "")
            )
            reinitialiseHardwareDecoding(lastVideoOutputSettings?.hardwareDecoder ?? "videotoolbox", reason: "picture and sound apart after coming back")
            command("seek", args: [String(format: "%.3f", target), "absolute+exact"], checkForErrors: false)
        }

        let done: Bool
        if watch.playing {
            done = (moves && !apart) || seconds >= 15 || (paused && seconds >= 1)
        } else {
            done = seconds >= 0.6
        }
        guard done else {
            mpvQueue.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                self?.forkLookAtReturn(watch, generation: generation)
            }
            return
        }
        // Play was pressed in the meantime: that has a line of its own.
        if !watch.playing && !paused && forkWantsPlaying { return }
        let wanted = watch.playing ? "playing" : "paused"
        let after = paused ? "paused" : (moves ? "playing" : "standing still")
        let loading = watch.loaded ? "yes" : "no"
        let rest = forkRestOnWhenLeft ? (downloadRestOn ? "still on" : "went off") : "not used"
        InAppLogBridge.shared.info(
            tag: Self.comingBackTag,
            message: "\(watch.what), should be \(wanted), is \(after), " +
                String(format: "%.1f s", seconds) + ", loading \(loading), download rest \(rest)"
        )
    }

    @objc private func enterForeground() {
        cancelBackgroundGracePeriod()
        resumeRenderingAfterDeviceLossIfPossible(reason: "enter-foreground")
        guard mpv != nil else { return }
        let wasInPictureInPicture = pictureInPictureController?.enteredForeground() == true
        if wasInPictureInPicture { return }
        restoreBackgroundVideo()
        // Fork (26 Dec): a paused film stays paused (before, coming back always pressed play).
        if forkWantsPlaying { playPlayback() }
    }

    @objc private func didBecomeActive() {
        layoutPlayerSurfaces()
        resumeRenderingAfterDeviceLossIfPossible(reason: "did-become-active")
        forkDrawAgainIfPaused()
        if forkWatchesReturn {
            // Fork: the kept video is watched (and repaired) by forkLookAtReturn.
            forkWatchesReturn = false
            return
        }
        restoreHardwareDecodingIfLost()
    }

    private func restoreHardwareDecodingIfLost() {
        guard mpv != nil else { return }
        let configured = lastVideoOutputSettings?.hardwareDecoder ?? "videotoolbox"
        guard configured != "no" else { return }
        if pictureInPictureController?.isPictureInPictureActive == true {
            mpvQueue.async { [weak self] in self?.hwdecBeforeBackground = nil }
            return
        }
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            let before = self.hwdecBeforeBackground ?? ""
            self.hwdecBeforeBackground = nil
            guard !before.isEmpty, before != "no" else { return }
            let current = self.getString("hwdec-current") ?? ""
            if current.isEmpty || current == "no" {
                self.reinitialiseHardwareDecoding(configured, reason: "lost (was \(before), now none)")
                return
            }
            self.pendingDecoderStallCheck = configured
            self.checkDecoderStallIfPending(generation: coreGeneration)
        }
    }

    private var pendingDecoderStallCheck: String?

    private func checkDecoderStallIfPending(generation: UInt64) {
        guard mpvGeneration == generation, mpv != nil, let configured = pendingDecoderStallCheck else { return }
        guard !getFlag("pause") else { return }
        let startFrame = getInt("estimated-frame-number")
        mpvQueue.asyncAfter(deadline: .now() + 1.2) { [weak self] in
            guard let self, self.mpvGeneration == generation, self.mpv != nil,
                  self.pendingDecoderStallCheck != nil else { return }
            if self.getFlag("pause") { return }
            if self.getFlag("seeking") || self.getFlag("paused-for-cache") || self.getFlag("eof-reached") {
                self.pendingDecoderStallCheck = nil
                return
            }
            self.pendingDecoderStallCheck = nil
            let endFrame = self.getInt("estimated-frame-number")
            guard endFrame <= startFrame else { return }
            self.reinitialiseHardwareDecoding(configured, reason: "frames stalled at \(endFrame) after interruption")
        }
    }

    private func reinitialiseHardwareDecoding(_ configured: String, reason: String) {
        InAppLogBridge.shared.warn(tag: "MPV/iOS", message: "Reinitialising hwdec=\(configured): \(reason)")
        setStringProperty("hwdec", "no")
        setStringProperty("hwdec", configured)
    }

    private func resumeRenderingAfterDeviceLossIfPossible(reason: String) {
        retryDeviceLossRecoveryNow()
        if !isAwaitingDeviceLossRecovery {
            metalLayer.setRenderingSuspended(false, reason: reason)
        }
    }

    // MARK: - Picture in Picture

    func isPictureInPictureSupported() -> Bool {
        pictureInPictureController?.isSupported ?? false
    }

    func startPictureInPicture() {
        pictureInPictureController?.start()
    }

    func isPictureInPictureActive() -> Bool {
        pictureInPictureController?.isActive ?? false
    }

    func setParkedInPictureInPicture(_ parked: Bool) {
        guard !isEmbeddedPreviewMode else { return }
        publishImmersiveSystemUIVisibility(isVisible: !parked)
        if parked {
            resignFirstResponder()
        } else {
            becomeFirstResponder()
        }
    }

    func endPictureInPictureSession() {
        pictureInPictureController?.invalidate()
        pictureInPictureController = nil
    }

    // MARK: - Playback API

    func loadFile(_ urlString: String, audioUrl: String? = nil, requestHeaders: [String: String] = [:], subtitles: [PluginSubtitle] = [], lavfOptions: String = "") {
        let request = PendingLoadRequest(
            urlString: urlString,
            audioUrl: audioUrl,
            requestHeaders: requestHeaders,
            subtitles: subtitles,
            lavfOptions: lavfOptions,
            queuedAtUptime: ProcessInfo.processInfo.systemUptime
        )

        if Thread.isMainThread {
            queueLoad(request)
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.queueLoad(request)
            }
        }
    }

    private func queueLoad(_ request: PendingLoadRequest) {
        pendingLoadRequest = request
        attemptStartPendingLoad()
    }

    private func attemptStartPendingLoad() {
        guard let request = pendingLoadRequest else { return }
        guard mpv != nil else { return }
        layoutPlayerSurfaces()
        guard isViewportReadyForPlayback(queuedAtUptime: request.queuedAtUptime) else {
            schedulePendingLoadRetry()
            return
        }

        pendingLoadRequest = nil
        pendingLoadRetryWorkItem?.cancel()
        pendingLoadRetryWorkItem = nil
        lastLoadRequest = request
        cancelPendingDeviceLossResume()
        hasGivenUpOnDeviceLossRecovery = false
        deviceLossRecoveryAttempts = 0
        startLoad(request)
    }

    private func startLoad(_ request: PendingLoadRequest) {
        guard mpv != nil else { return }
        layoutPlayerSurfaces()
        clearPlaybackError()
        let sanitizedHeaders = sanitizeRequestHeaders(request.requestHeaders)
        InAppLogBridge.shared.info(
            tag: "MPV/iOS",
            message: "loadfile url=\(redactedPlaybackUrlForLogs(request.urlString)) audio=\(!(request.audioUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) subtitles=\(request.subtitles.count) headers=\(sanitizedHeaders.keys.sorted().joined(separator: ","))"
        )
        activeRequestHeaders = sanitizedHeaders
        applyRequestHeaders(sanitizedHeaders)
        setStringProperty(
            "demuxer-lavf-o",
            request.lavfOptions.isEmpty ? MPVPlayerViewController.baseDemuxerLavfOptions : request.lavfOptions
        )
        isPlayerLoading = true
        isPlayerEnded = false
        playbackStateGeneration &+= 1
        invalidateMediaInfoCache()
        isFileLoaded = false
        forkPlayAfterReturn = false
        startupSubtitles = request.subtitles
        // Fork: open straight at the resume spot (before, it opened at 0:00, read the start, then jumped).
        let startMs = pendingStartMs
        pendingStartMs = 0
        setStringProperty("start", startMs > 0 ? String(format: "%.3f", Double(startMs) / 1000) : "none")
        if startMs > 0 {
            InAppLogBridge.shared.info(tag: "MPV/iOS", message: "opening at \(startMs / 1000) s (where you left off) instead of 0:00")
        }
        command("loadfile", args: [request.urlString, "replace"])
        scheduleStartupWatchdog()
        if let audioUrl = request.audioUrl, !audioUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { [weak self] in
                self?.command("audio-add", args: [audioUrl, "select"], checkForErrors: false)
            }
        }
    }

    private func isViewportReadyForPlayback(queuedAtUptime: TimeInterval) -> Bool {
        guard isViewLoaded, view.window != nil else { return false }
        let bounds = view.bounds
        guard bounds.width > 1, bounds.height > 1 else { return false }
        if bounds.width >= bounds.height { return true }

        let age = ProcessInfo.processInfo.systemUptime - queuedAtUptime
        return age >= 0.9
    }

    private func schedulePendingLoadRetry() {
        guard pendingLoadRetryWorkItem == nil else { return }

        let workItem = DispatchWorkItem { [weak self] in
            self?.pendingLoadRetryWorkItem = nil
            self?.attemptStartPendingLoad()
        }
        pendingLoadRetryWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05, execute: workItem)
    }

    // Requests from PiP and Now Playing go to the session controller when one handles them.
    func requestSystemPlaying(_ playing: Bool) {
        if systemControlHandler?.handleSetPlaying(playing: playing) == true { return }
        if playing { playPlayback() } else { pausePlayback() }
    }

    func requestSystemSeekTo(_ positionMs: Int64) {
        if systemControlHandler?.handleSeekTo(positionMs: positionMs) == true { return }
        seekToMs(positionMs)
    }

    func requestSystemSeekBy(_ offsetMs: Int64, exact: Bool = false) {
        if systemControlHandler?.handleSeekBy(offsetMs: offsetMs) == true { return }
        seekByMs(offsetMs, exact: exact)
    }

    func playPlayback() {
        guard mpv != nil else { return }
        if !isEmbeddedPreviewMode {
            publishNowPlayingForPlaybackSession()
        }
        setFlag("pause", false)
        isPlayerPlaying = true
        forkWantsPlaying = true
        if forkPlayAfterReturn {
            forkPlayAfterReturn = false
            forkWatchReturn(what: "play after coming back", playing: true, canRepair: false)
        }
        playbackStateGeneration &+= 1
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in self?.checkDecoderStallIfPending(generation: coreGeneration) }
        if !isEmbeddedPreviewMode {
            syncNowPlayingPlaybackState(isPlaying: true)
        }
    }

    func pausePlayback() {
        guard mpv != nil else { return }
        setFlag("pause", true)
        isPlayerPlaying = false
        forkWantsPlaying = false
        playbackStateGeneration &+= 1
        if !isEmbeddedPreviewMode {
            syncNowPlayingPlaybackState(isPlaying: false)
        }
    }

    func seekToMs(_ ms: Int64) {
        guard mpv != nil else { return }
        let seconds = Double(ms) / 1000.0
        logJumpBack(toSeconds: seconds)
        if isRecoveringFromDeviceLoss { deviceLossResumeSeconds = max(0, seconds) }
        command("seek", args: [String(format: "%.3f", seconds), "absolute"])
    }

    /// Fork: jump to the key frame at [ms] (no decoding forward to an exact frame), used when letting
    /// go of the seek bar lands on the picture that was shown.
    func seekToKeyframeMs(_ ms: Int64) {
        guard mpv != nil else { return }
        let seconds = Double(ms) / 1000.0
        logJumpBack(toSeconds: seconds)
        if isRecoveringFromDeviceLoss { deviceLossResumeSeconds = max(0, seconds) }
        command("seek", args: [String(format: "%.3f", seconds), "absolute+keyframes"])
    }

    func seekByMs(_ ms: Int64, exact: Bool = false) {
        guard mpv != nil else { return }
        let seconds = Double(ms) / 1000.0
        if seconds < 0 { logJumpBack(toSeconds: max(0, Double(positionMs) / 1000.0 + seconds)) }
        if isRecoveringFromDeviceLoss {
            deviceLossResumeSeconds = max(0, deviceLossResumeSeconds + seconds)
        }
        let seekMode = exact ? "relative+exact" : "relative"
        command("seek", args: [String(format: "%.3f", seconds), seekMode])
    }

    // MARK: - GPU device-loss recovery

    private static let deviceLossRecoveryCooldown: CFTimeInterval = 10.0
    private static let maxDeviceLossRecoveryAttempts = 3
    private static let deviceLossProbeInterval: CFTimeInterval = 0.75
    private static let deviceLossRecoveryDeadline: CFTimeInterval = 60.0
    private static let deviceLossResumeTimeout: CFTimeInterval = 15.0

    func handleVideoOutputDeviceLost() {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            guard self.mpv != nil,
                  !self.hasGivenUpOnDeviceLossRecovery,
                  !self.isRecoveringFromDeviceLoss,
                  !self.isDeviceLossRecoveryPending
            else {
                self.clearDeviceLossLogLatch()
                return
            }

            self.isDeviceLossRecoveryPending = true
            self.deviceLossDetectedAt = CACurrentMediaTime()
            self.deviceLossDetectedPositionSeconds = max(0, Double(self.positionMs) / 1000.0)
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "GPU device lost; waiting for GPU access to rebuild mpv core " +
                    "positionMs=\(self.positionMs)"
            )
            self.metalLayer.setRenderingSuspended(true, reason: "device-lost")
            self.scheduleDeviceLossRecoveryProbe(delay: 0)
        }
    }

    var isAwaitingDeviceLossRecovery: Bool {
        isDeviceLossRecoveryPending || isRecoveringFromDeviceLoss
    }

    private func clearDeviceLossLogLatch() {
        eventQueue.async { [weak self] in self?.sawDeviceLossInLog = false }
    }

    func retryDeviceLossRecoveryNow() {
        guard isDeviceLossRecoveryPending else { return }
        scheduleDeviceLossRecoveryProbe(delay: 0)
    }

    private func scheduleDeviceLossRecoveryProbe(delay: CFTimeInterval) {
        deviceLossRecoveryProbeWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            self?.deviceLossRecoveryProbeWorkItem = nil
            self?.attemptDeviceLossRecovery()
        }
        deviceLossRecoveryProbeWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + max(0, delay), execute: workItem)
    }

    private func attemptDeviceLossRecovery() {
        guard isDeviceLossRecoveryPending, !isRecoveringFromDeviceLoss, mpv != nil else { return }

        if CACurrentMediaTime() - deviceLossDetectedAt > Self.deviceLossRecoveryDeadline {
            giveUpOnDeviceLossRecovery(reason: "GPU never became available again")
            return
        }

        scheduleDeviceLossRecoveryProbe(delay: Self.deviceLossProbeInterval)

        probeGpuAvailability { [weak self] permitted in
            guard let self, permitted else { return }
            guard self.isDeviceLossRecoveryPending, !self.isRecoveringFromDeviceLoss else { return }
            self.deviceLossRecoveryProbeWorkItem?.cancel()
            self.deviceLossRecoveryProbeWorkItem = nil
            self.beginDeviceLossRebuild()
        }
    }

    private func beginDeviceLossRebuild() {
        let now = CACurrentMediaTime()
        if now - lastDeviceLossRecoveryTime > Self.deviceLossRecoveryCooldown {
            deviceLossRecoveryAttempts = 0
        }
        guard deviceLossRecoveryAttempts < Self.maxDeviceLossRecoveryAttempts else {
            giveUpOnDeviceLossRecovery(
                reason: "rebuilt \(deviceLossRecoveryAttempts) times without recovering"
            )
            return
        }

        deviceLossRecoveryAttempts += 1
        lastDeviceLossRecoveryTime = now
        isDeviceLossRecoveryPending = false
        isRecoveringFromDeviceLoss = true
        let polledPosition = max(0, Double(positionMs) / 1000.0)
        deviceLossResumeSeconds = polledPosition > 0 ? polledPosition : deviceLossDetectedPositionSeconds
        deviceLossResumePlayback = isPlayerPlaying

        InAppLogBridge.shared.warn(
            tag: "MPV/iOS",
            message: "GPU available again; rebuilding mpv core " +
                "attempt=\(deviceLossRecoveryAttempts) resumeAt=\(deviceLossResumeSeconds)s"
        )
        rebuildMpvCoreAfterDeviceLoss()
    }

    private func giveUpOnDeviceLossRecovery(reason: String) {
        deviceLossRecoveryProbeWorkItem?.cancel()
        deviceLossRecoveryProbeWorkItem = nil
        deviceLossResumeTimeoutWorkItem?.cancel()
        deviceLossResumeTimeoutWorkItem = nil
        isDeviceLossResumePending = false
        isDeviceLossRecoveryPending = false
        isRecoveringFromDeviceLoss = false
        hasGivenUpOnDeviceLossRecovery = true
        metalLayer.setRenderingSuspended(false, reason: "device-loss-gave-up")
        InAppLogBridge.shared.error(
            tag: "MPV/iOS",
            message: "GPU device-loss recovery abandoned — \(reason)"
        )
        setPlaybackError("Video output was lost and could not be restarted.")
    }

    private func probeGpuAvailability(completion: @escaping (Bool) -> Void) {
        guard
            let queue = makeGpuProbeQueueIfNeeded(),
            let buffer = gpuProbeBuffer,
            let commandBuffer = queue.makeCommandBuffer(),
            let blit = commandBuffer.makeBlitCommandEncoder()
        else {
            completion(false)
            return
        }

        blit.fill(buffer: buffer, range: 0..<4, value: 0)
        blit.endEncoding()
        commandBuffer.addCompletedHandler { finished in
            let permitted = finished.status == .completed && finished.error == nil
            DispatchQueue.main.async { completion(permitted) }
        }
        commandBuffer.commit()
    }

    private func makeGpuProbeQueueIfNeeded() -> MTLCommandQueue? {
        if let existing = gpuProbeCommandQueue { return existing }
        guard let device = metalLayer.device ?? MTLCreateSystemDefaultDevice() else { return nil }
        guard let queue = device.makeCommandQueue() else { return nil }
        guard let buffer = device.makeBuffer(length: 4, options: .storageModePrivate) else { return nil }
        gpuProbeCommandQueue = queue
        gpuProbeBuffer = buffer
        return queue
    }

    private func releaseGpuProbeResources() {
        gpuProbeCommandQueue = nil
        gpuProbeBuffer = nil
    }

    private func rebuildMpvCoreAfterDeviceLoss() {
        teardownMpvCore { [weak self] in
            guard let self, !self.isPlayerDestroyed else { return }

            self.metalLayer.setRenderingSuspended(false, reason: "device-loss-recovery")
            self.metalLayer.releasePendingDrawable()
            self.reattachMetalLayerIfNeeded()

            self.setupMpv()
            guard self.mpv != nil else {
                self.giveUpOnDeviceLossRecovery(reason: "could not create a new mpv core")
                return
            }

            self.resetAppliedSubtitleOverrides()
            self.reapplyRememberedSettings()
            self.forkReapplyCoolerVideo()

            guard let request = self.lastLoadRequest else {
                self.isRecoveringFromDeviceLoss = false
                return
            }

            self.startLoad(request)
            self.scheduleDeviceLossResume()
        }
    }

    private func scheduleDeviceLossResume() {
        isDeviceLossResumePending = true
        deviceLossResumeGeneration = mpvGeneration
        deviceLossResumeTimeoutWorkItem?.cancel()
        let timeout = DispatchWorkItem { [weak self] in
            guard let self, self.isDeviceLossResumePending else { return }
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "File did not load within \(Int(Self.deviceLossResumeTimeout))s after rebuild; " +
                    "resuming anyway"
            )
            self.performDeviceLossResume()
        }
        deviceLossResumeTimeoutWorkItem = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.deviceLossResumeTimeout, execute: timeout)
    }

    private func cancelPendingDeviceLossResume() {
        isDeviceLossResumePending = false
        deviceLossResumeTimeoutWorkItem?.cancel()
        deviceLossResumeTimeoutWorkItem = nil
        deviceLossRecoveryProbeWorkItem?.cancel()
        deviceLossRecoveryProbeWorkItem = nil
        isDeviceLossRecoveryPending = false
        isRecoveringFromDeviceLoss = false
    }

    private func performDeviceLossResume() {
        guard isDeviceLossResumePending else { return }
        guard mpvGeneration == deviceLossResumeGeneration else {
            cancelPendingDeviceLossResume()
            return
        }
        isDeviceLossResumePending = false
        deviceLossResumeTimeoutWorkItem?.cancel()
        deviceLossResumeTimeoutWorkItem = nil
        defer { isRecoveringFromDeviceLoss = false }
        guard mpv != nil else { return }

        command("seek", args: [String(format: "%.3f", deviceLossResumeSeconds), "absolute"])
        if deviceLossResumePlayback {
            playPlayback()
        } else {
            pausePlayback()
        }
        clearDeviceLossLogLatch()
        InAppLogBridge.shared.info(
            tag: "MPV/iOS",
            message: "mpv core rebuilt after device loss; resumed at \(deviceLossResumeSeconds)s"
        )
    }

    private func teardownMpvCore(completion: (() -> Void)? = nil) {
        guard let ctx = mpv else {
            completion?()
            return
        }
        mpv = nil
        bumpMpvGeneration()
        mpv_set_wakeup_callback(ctx, nil, nil)
        pendingLoadRetryWorkItem?.cancel()
        pendingLoadRetryWorkItem = nil
        pendingLoadRequest = nil
        detachMetalLayerBeforeTeardown()

        mpvQueue.async { [weak self, eventQueue, metalLayer] in
            eventQueue.sync {}
            mpv_terminate_destroy(ctx)
            withExtendedLifetime(metalLayer) {}
            eventQueue.async { self?.sawDeviceLossInLog = false }
            if let completion {
                DispatchQueue.main.async(execute: completion)
            }
        }
    }

    private func detachMetalLayerBeforeTeardown() {
        let detach = { [metalLayer] in
            guard metalLayer.superlayer != nil else { return }
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            metalLayer.removeFromSuperlayer()
            CATransaction.commit()
        }
        guard Thread.isMainThread else { return }
        detach()
    }

    private func reattachMetalLayerIfNeeded() {
        guard metalLayer.superlayer == nil, isViewLoaded else { return }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if let displayLayer = pictureInPictureController?.displayLayer, displayLayer.superlayer === view.layer {
            view.layer.insertSublayer(metalLayer, above: displayLayer)
        } else {
            view.layer.addSublayer(metalLayer)
        }
        CATransaction.commit()
        layoutPlayerSurfaces()
    }

    private func reapplyRememberedSettings() {
        if let settings = lastVideoOutputSettings {
            configureVideoOutput(
                hardwareDecoder: settings.hardwareDecoder,
                targetColorspaceHint: settings.targetColorspaceHint,
                toneMapping: settings.toneMapping,
                hdrComputePeak: settings.hdrComputePeak,
                targetPrimaries: settings.targetPrimaries,
                targetTransfer: settings.targetTransfer,
                extendedDynamicRange: settings.extendedDynamicRange,
                deband: settings.deband,
                interpolation: settings.interpolation,
                brightness: settings.brightness,
                contrast: settings.contrast,
                saturation: settings.saturation,
                gamma: settings.gamma
            )
        }
        if let audioOutput = lastAudioOutput { setStringProperty("ao", audioOutput) }
        if let mode = lastResizeMode { setResize(mode) }
        if let zoom = lastVideoZoom { setVideoZoom(zoom) }
        if let delay = lastSubtitleDelayMs { setSubtitleDelayMs(delay) }
        if let style = lastSubtitleStyle {
            applySubtitleStyle(
                textColor: style.textColor,
                backgroundColor: style.backgroundColor,
                outlineColor: style.outlineColor,
                outlineSize: style.outlineSize,
                bold: style.bold,
                fontSize: style.fontSize,
                subPos: style.subPos,
                stripSdh: style.stripSdh,
                styledOverlay: style.styledOverlay,
                outlineBlur: style.outlineBlur,
                customizeAss: style.customizeAss,
                assScale: style.assScale
            )
        }
        setSpeed(currentSpeed)
        if let volume = lastVolume { setVolume(volume) }
        if let muted = lastMuted { setMuted(muted) }
        if let audioTrack = lastSelectedAudioTrackId { selectAudio(audioTrack) }
        if let subtitleTrack = lastSelectedSubtitleTrackId { selectSubtitle(subtitleTrack) }
    }

    func retryPlayback() {
        guard mpv != nil else { return }
        clearPlaybackError()
        applyRequestHeaders(activeRequestHeaders)
        playbackStateGeneration &+= 1
        invalidateMediaInfoCache()
        isFileLoaded = false
        scheduleStartupWatchdog()
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            guard self.mpv != nil, let path = self.getString("path") else { return }
            let pos = self.getDouble("time-pos")
            // Fork: reopen at the same spot directly.
            self.setStringProperty("start", pos > 1 ? String(format: "%.3f", pos) : "none")
            self.command("loadfile", args: [path, "replace"])
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                self?.command("seek", args: [String(format: "%.3f", pos), "absolute"])
            }
        }
    }

    func configureVideoOutput(
        hardwareDecoder: String,
        targetColorspaceHint: Bool,
        toneMapping: String,
        hdrComputePeak: Bool,
        targetPrimaries: String,
        targetTransfer: String,
        extendedDynamicRange: Bool,
        deband: Bool,
        interpolation: Bool,
        brightness: Int,
        contrast: Int,
        saturation: Int,
        gamma: Int
    ) {
        lastVideoOutputSettings = VideoOutputSettings(
            hardwareDecoder: hardwareDecoder,
            targetColorspaceHint: targetColorspaceHint,
            toneMapping: toneMapping,
            hdrComputePeak: hdrComputePeak,
            targetPrimaries: targetPrimaries,
            targetTransfer: targetTransfer,
            extendedDynamicRange: extendedDynamicRange,
            deband: deband,
            interpolation: interpolation,
            brightness: brightness,
            contrast: contrast,
            saturation: saturation,
            gamma: gamma
        )
        metalLayer.wantsExtendedDynamicRangeContent = extendedDynamicRange
        guard mpv != nil else { return }

        setStringProperty("hwdec", hardwareDecoder)
        setStringProperty("target-colorspace-hint", targetColorspaceHint ? "yes" : "no")
        setStringProperty("tone-mapping", toneMapping)
        // Fork: "cooler video when warm" keeps these off while the phone is warm.
        setStringProperty("hdr-compute-peak", (hdrComputePeak && !coolerVideoOn) ? "yes" : "no")
        setStringProperty("target-prim", targetPrimaries)
        setStringProperty("target-trc", targetTransfer)
        setStringProperty("deband", (deband && !coolerVideoOn) ? "yes" : "no")
        setStringProperty("interpolation", interpolation ? "yes" : "no")
        setVideoEqualizer("brightness", brightness)
        setVideoEqualizer("contrast", contrast)
        setVideoEqualizer("saturation", saturation)
        setVideoEqualizer("gamma", gamma)
    }

    func setNightMode(_ enabled: Bool, filter: (filter: String, label: String)) {
        nightModeEnabled = enabled
        nightModeFilter = filter
        applyNightModeFilter()
    }

    func setAnimeShaderPaths(_ paths: [String]) {
        animeShaderPaths = paths
        applyAnimeShaders()
    }

    private func applyAnimeShaders() {
        guard let mpv else { return }
        checkError(mpv_set_property_string(mpv, "glsl-shaders", animeShaderPaths.joined(separator: ":")))
    }

    func setMotionInterpolation(_ enabled: Bool) {
        motionInterpolation = enabled
        applyMotionInterpolation()
    }

    private func applyMotionInterpolation() {
        guard let mpv else { return }
        if motionInterpolation {
            if videoSyncBeforeMotionInterpolation == nil {
                videoSyncBeforeMotionInterpolation = getString("video-sync") ?? "audio"
            }
            checkError(mpv_set_property_string(mpv, "interpolation", "yes"))
            checkError(mpv_set_property_string(mpv, "video-sync", "display-resample"))
            checkError(mpv_set_property_string(mpv, "tscale", "oversample"))
        } else {
            checkError(mpv_set_property_string(mpv, "interpolation", "no"))
            if let previous = videoSyncBeforeMotionInterpolation {
                checkError(mpv_set_property_string(mpv, "video-sync", previous))
                videoSyncBeforeMotionInterpolation = nil
            }
        }
    }

    static let nightModeSupported: Bool = {
        let supported = avfilter_get_by_name("acompressor") != nil && avfilter_get_by_name("alimiter") != nil
        if !supported {
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "night mode unavailable: FFmpeg build lacks acompressor/alimiter"
            )
        }
        return supported
    }()

    private func applyNightModeFilter() {
        guard mpv != nil, let nightModeFilter, Self.nightModeSupported else { return }
        if isNightModeFilterAttached {
            command("af", args: ["remove", nightModeFilter.label], checkForErrors: false)
            isNightModeFilterAttached = false
        }
        if nightModeEnabled {
            command("af", args: ["add", nightModeFilter.filter])
            isNightModeFilterAttached = true
        }
        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "night mode \(nightModeEnabled ? "on" : "off")")
    }

    func configureAudioOutput(audioOutput: String) {
        guard mpv != nil else { return }
        let resolvedAudioOutput: String
        if audioOutput.contains("avfoundation") {
            resolvedAudioOutput = Self.defaultAudioOutput
        } else {
            resolvedAudioOutput = audioOutput
        }
        lastAudioOutput = resolvedAudioOutput
        setStringProperty("ao", resolvedAudioOutput)
    }

    func setSpeed(_ speed: Float) {
        guard mpv != nil else { return }
        setDoubleProperty("speed", Double(speed))
    }

    func getVolume() -> Float {
        guard mpv != nil else { return 1.0 }
        let baseVolume = getDouble("volume") / 100.0
        let gainDb = getDouble("volume-gain")
        let gainMultiplier = pow(10.0, gainDb / 20.0)
        return Float(max(0.0, min(2.0, baseVolume * gainMultiplier)))
    }

    func setVolume(_ volume: Float) {
        lastVolume = volume
        guard mpv != nil else { return }
        let clamped = max(0.0, min(2.0, Double(volume)))

        if clamped <= 0.001 {
            setDoubleProperty("volume", 0.0)
            setDoubleProperty("volume-gain", 0.0)
            return
        }

        setDoubleProperty("volume", 100.0)
        setDoubleProperty("volume-gain", 20.0 * log10(clamped))
    }


    func setEmbeddedPreviewMode(_ enabled: Bool) {
        guard isEmbeddedPreviewMode != enabled else { return }
        isEmbeddedPreviewMode = enabled
        if isViewLoaded {
            setNeedsStatusBarAppearanceUpdate()
            setNeedsUpdateOfHomeIndicatorAutoHidden()
            setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
        }
    }

    func setMuted(_ muted: Bool) {
        lastMuted = muted
        guard mpv != nil else { return }
        setFlag("mute", muted)
    }

    func setVideoZoom(_ scale: Double) {
        let clamped = min(max(scale, 0.25), 4.0)
        lastVideoZoom = clamped
        guard mpv != nil else { return }
        setDoubleProperty("video-zoom", log2(clamped))
    }

    func setResize(_ mode: Int) {
        lastResizeMode = mode
        guard mpv != nil else { return }
        setStringProperty("video-unscaled", "no")
        switch mode {
        case 1: // Fill: stretch to the screen without cropping (ignores the aspect ratio)
            setStringProperty("keepaspect", "no")
            setStringProperty("panscan", "0.0")
        case 2: // Zoom: enlarge with the aspect ratio kept until the black bars are gone
            setStringProperty("keepaspect", "yes")
            setStringProperty("panscan", "1.0")
        default: // Fit
            setStringProperty("keepaspect", "yes")
            setStringProperty("panscan", "0.0")
        }
    }

    // MARK: - Track selection

    func selectAudio(_ trackId: Int) {
        lastSelectedAudioTrackId = trackId
        guard mpv != nil else { return }
        forkNoteTrackChange()
        setIntProperty("aid", Int64(trackId))
    }

    func applyAudioLanguagePreferences(_ languages: [String]) {
        let normalized = languages
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        setStringProperty("alang", normalized.joined(separator: ","))
        setStringProperty("aid", "auto")
    }

    func selectSubtitle(_ trackId: Int) {
        lastSelectedSubtitleTrackId = trackId
        guard mpv != nil else { return }
        forkNoteTrackChange()
        if trackId < 0 {
            setStringProperty("sid", "no")
        } else {
            setIntProperty("sid", Int64(trackId))
        }
    }

    func addSubtitleUrl(_ url: String) {
        guard mpv != nil, isFileLoaded else {
            // Upstream: an add-on subtitle picked before mpv has loaded the file is queued and
            // added on MPV_EVENT_FILE_LOADED.
            pendingSubtitleUrl = url
            return
        }
        let coreGeneration = mpvGeneration
        let headers = activeRequestHeaders
        // Hebrew SRTs are often authored with sentence-final punctuation at the start
        // of the line (for legacy LTR renderers). mpv lays Hebrew out RTL, so that
        // punctuation shows at the start of the sentence. Fix the file off the main
        // thread before handing it to mpv; fall back to the original URL otherwise.
        MPVSubtitleRtlFix.prepare(url: url, headers: headers) { [weak self] localPath, title in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            if let localPath {
                InAppLogBridge.shared.info(tag: "MPV/SubRtl", message: "using RTL-fixed subtitle copy")
                self.command("sub-add", args: [localPath, "select", title])
            } else {
                self.command("sub-add", args: [url, "select"])
            }
        }
    }

    /// Loads the local file at `path` in place of the external track loaded from `replacedUrl`,
    /// under that track's title and language, then drops the replaced track and earlier AutoSync
    /// copies (files named `autosync_*` next to `path`).
    func replaceExternalSubtitle(_ replacedUrl: String, path: String) {
        guard mpv != nil, isFileLoaded else {
            pendingSubtitleUrl = path
            return
        }
        var title: String?
        var language: String?
        let count = getInt("track-list/count")
        for i in stride(from: count - 1, through: 0, by: -1) {
            guard (getString("track-list/\(i)/type") ?? "") == "sub",
                  getFlag("track-list/\(i)/external"),
                  getString("track-list/\(i)/external-filename") == replacedUrl else { continue }
            title = getString("track-list/\(i)/title") ?? (replacedUrl as NSString).lastPathComponent
            language = getString("track-list/\(i)/lang")
            break
        }
        var args: [String?] = [path, "cached"]
        if let title {
            args.append(title)
            if let language { args.append(language) }
        }
        command("sub-add", args: args, checkForErrors: false)

        let earlierCopyPrefix = (path as NSString).deletingLastPathComponent + "/autosync_"
        let updatedCount = getInt("track-list/count")
        for i in stride(from: updatedCount - 1, through: 0, by: -1) {
            guard (getString("track-list/\(i)/type") ?? "") == "sub",
                  getFlag("track-list/\(i)/external"),
                  let filename = getString("track-list/\(i)/external-filename"),
                  filename != path,
                  filename == replacedUrl || filename.hasPrefix(earlierCopyPrefix) else { continue }
            let id = getInt("track-list/\(i)/id")
            command("sub-remove", args: ["\(id)"], checkForErrors: false)
        }
    }

    private func addSubtitle(_ subtitle: PluginSubtitle, mode: String) {
        guard mpv != nil else { return }
        let subtitleHeaders = sanitizeRequestHeaders(subtitle.headers ?? [:])
        let previousHeaders = activeRequestHeaders

        let coreGeneration = mpvGeneration
        onMpvQueue { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            if !subtitleHeaders.isEmpty {
                self.applyRequestHeaders(
                    previousHeaders.merging(subtitleHeaders) { _, subtitleValue in subtitleValue }
                )
            }

            self.command(
                "sub-add",
                args: [subtitle.url, mode, subtitle.name ?? subtitle.language, subtitle.language],
                checkForErrors: false
            )

            if !subtitleHeaders.isEmpty {
                self.applyRequestHeaders(previousHeaders)
            }
        }
    }

    func removeExternalSubtitles() {
        pendingSubtitleUrl = nil
        guard mpv != nil else { return }
        let coreGeneration = mpvGeneration
        onMpvQueue { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            self.removeExternalSubtitleTracksOnMpvQueue()
            self.setStringProperty("sid", "no")
        }
    }

    func removeExternalSubtitlesAndSelect(_ trackId: Int) {
        pendingSubtitleUrl = nil
        guard mpv != nil else { return }
        let coreGeneration = mpvGeneration
        onMpvQueue { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            self.removeExternalSubtitleTracksOnMpvQueue()
            if trackId >= 0 {
                self.selectSubtitle(trackId)
            } else {
                self.setStringProperty("sid", "no")
            }
        }
    }

    private func removeExternalSubtitleTracksOnMpvQueue() {
        let count = getInt("track-list/count")
        for i in stride(from: count - 1, through: 0, by: -1) {
            let type = getString("track-list/\(i)/type") ?? ""
            let external = getFlag("track-list/\(i)/external")
            if type == "sub" && external {
                let id = getInt("track-list/\(i)/id")
                command("sub-remove", args: ["\(id)"], checkForErrors: false)
            }
        }
    }

    func setSubtitleDelayMs(_ delayMs: Int) {
        lastSubtitleDelayMs = delayMs
        guard mpv != nil else { return }
        setDoubleProperty("sub-delay", Double(max(-60_000, min(60_000, delayMs))) / 1000.0)
    }

    func applySubtitleStyle(
        textColor: String,
        backgroundColor: String,
        outlineColor: String,
        outlineSize: Float,
        bold: Bool,
        fontSize: Float,
        subPos: Int,
        stripSdh: Bool,
        styledOverlay: Bool,
        outlineBlur: Int,
        customizeAss: Bool,
        assScale: Double
    ) {
        lastSubtitleStyle = SubtitleStyleSettings(
            textColor: textColor,
            backgroundColor: backgroundColor,
            outlineColor: outlineColor,
            outlineSize: outlineSize,
            bold: bold,
            fontSize: fontSize,
            subPos: subPos,
            stripSdh: stripSdh,
            styledOverlay: styledOverlay,
            outlineBlur: outlineBlur,
            customizeAss: customizeAss,
            assScale: assScale
        )
        guard mpv != nil else { return }

        let hasBackground = !backgroundColor.hasPrefix("#00")

        let effectiveOutlineColor = hasBackground ? backgroundColor : outlineColor
        let effectiveOutlineSize = hasBackground
            ? max(Double(outlineSize), 1.0)
            : Double(outlineSize)

        setStringProperty("sub-color", textColor)
        setStringProperty("sub-back-color", backgroundColor)
        setStringProperty("sub-outline-color", effectiveOutlineColor)
        setStringProperty("sub-border-style", hasBackground ? "opaque-box" : "outline-and-shadow")
        setStringProperty("sub-bold", bold ? "yes" : "no")
        setDoubleProperty("sub-outline-size", effectiveOutlineSize)
        setDoubleProperty("sub-blur", Double(outlineBlur))
        setDoubleProperty("sub-font-size", Double(fontSize))
        setStringProperty("sub-filter-sdh", stripSdh ? "yes" : "no")
        setStringProperty("sub-filter-sdh-harder", stripSdh ? "yes" : "no")
        usesStyledSubtitles = styledOverlay
        currentCustomizeAss = customizeAss
        currentAssScale = assScale
        currentSubtitleBold = bold
        currentSubtitlePos = subPos
        updateStyledSubtitle()
    }

    private func resetAppliedSubtitleOverrides() {
        appliedAssOverride = nil
        appliedAssScale = 1.0
        appliedAssBold = nil
        appliedSubPos = nil
    }

    private func updateStyledSubtitle() {
        guard mpv != nil else { return }
        let codec = getString("current-tracks/sub/codec") ?? ""
        let assOverride = SubtitleRendering.shared.assOverride(
            codec: codec,
            customizeAss: currentCustomizeAss,
            assScale: currentAssScale
        )
        if appliedAssOverride != assOverride {
            checkError(mpv_set_property_string(mpv, "sub-ass-override", assOverride))
            appliedAssOverride = assOverride
        }
        var scale = assOverride == "scale" ? currentAssScale : 1.0
        if appliedAssScale != scale {
            checkError(mpv_set_property(mpv, "sub-scale", MPV_FORMAT_DOUBLE, &scale))
            appliedAssScale = scale
        }
        let targetSubPos = assOverride == "scale" ? 100 : currentSubtitlePos
        if appliedSubPos != targetSubPos {
            var position = Int64(targetSubPos)
            checkError(mpv_set_property(mpv, "sub-pos", MPV_FORMAT_INT64, &position))
            appliedSubPos = targetSubPos
        }
        let assBold: Bool? = assOverride == "force" ? currentSubtitleBold : nil
        if appliedAssBold != assBold {
            if let assBold {
                command("change-list", args: ["sub-ass-style-overrides", "set", assBold ? "Bold=1" : "Bold=0"])
            } else {
                command("change-list", args: ["sub-ass-style-overrides", "clr", ""])
            }
            appliedAssBold = assBold
        }
        let styled = usesStyledSubtitles && SubtitleRendering.shared.supportsTextOverlay(codec: codec)
        if styled != styledSubtitleVisible {
            setStringProperty("sub-visibility", styled ? "no" : "yes")
            styledSubtitleVisible = styled
        }
        let cueText = getString("sub-text") ?? ""
        pictureInPictureController?.setSubtitleText(cueText, bold: lastSubtitleStyle?.bold ?? false)
        let text = styled ? (getString("sub-text/ass") ?? cueText) : ""
        if text != lastSubtitleText {
            lastSubtitleText = text
            subtitleTextHandler?.onTextChanged(text: text)
        }
    }

    func destroyPlayer() {
        guard !isPlayerDestroyed else { return }
        Self.livePlayers.removeAll { $0.value == nil || $0.value === self }
        pictureInPictureController?.invalidate()
        pictureInPictureController = nil
        NotificationCenter.default.removeObserver(self)
        if !isEmbeddedPreviewMode {
            UIApplication.shared.endReceivingRemoteControlEvents()
            resignFirstResponder()
        }
        pendingLoadRetryWorkItem?.cancel()
        pendingLoadRetryWorkItem = nil
        deviceLossRecoveryProbeWorkItem?.cancel()
        deviceLossRecoveryProbeWorkItem = nil
        deviceLossResumeTimeoutWorkItem?.cancel()
        deviceLossResumeTimeoutWorkItem = nil
        isDeviceLossResumePending = false
        isDeviceLossRecoveryPending = false
        pendingSurfaceLayoutWorkItems.forEach { $0.cancel() }
        pendingSurfaceLayoutWorkItems.removeAll(keepingCapacity: false)
        pendingLoadRequest = nil
        startupSubtitles = []
        pendingSubtitleUrl = nil
        isFileLoaded = false
        if !isEmbeddedPreviewMode {
            nowPlayingController.invalidate()
        }
        clearPlaybackError()
        if !isEmbeddedPreviewMode {
            deactivateAudioSession()
        }
        isPlayerDestroyed = true
        isRecoveringFromDeviceLoss = false
        releaseGpuProbeResources()
        flushPendingCoalescedLog()
        teardownMpvCore()
    }

    private func activateAudioSessionForPlayback() {
        audioSessionController.activate()
    }

    private func deactivateAudioSession() {
        audioSessionController.deactivate()
    }

    // MARK: - Media Info

    func getMediaInfoJson() -> String {
        guard mpv != nil else { return "{}" }
        scheduleMediaInfoRefreshIfNeeded()
        mediaInfoLock.lock()
        defer { mediaInfoLock.unlock() }
        return cachedMediaInfoJson
    }

    private func invalidateMediaInfoCache() {
        mediaInfoLock.lock()
        cachedMediaInfoJson = "{}"
        cachedVideoWidth = 0
        cachedVideoHeight = 0
        cachedFrameRate = 30.0
        lastMediaInfoRefreshTime = 0
        mediaInfoQuickUntil = CACurrentMediaTime() + Self.mediaInfoQuickStart
        mediaInfoGeneration &+= 1
        mediaInfoLock.unlock()
    }

    /// Fork (24 Dec): the info window opened or closed.
    func videoDetailsWanted(_ wanted: Bool) {
        mediaInfoLock.lock()
        mediaInfoWanted = wanted
        if wanted { lastMediaInfoRefreshTime = 0 }
        mediaInfoLock.unlock()
    }

    private func scheduleMediaInfoRefreshIfNeeded() {
        let now = CACurrentMediaTime()
        mediaInfoLock.lock()
        let interval = mediaInfoWanted || now < mediaInfoQuickUntil || cachedVideoWidth == 0
            ? Self.mediaInfoRefreshInterval
            : Self.mediaInfoIdleInterval
        let shouldRefresh = !isMediaInfoRefreshInFlight &&
            (now - lastMediaInfoRefreshTime) >= interval
        if shouldRefresh {
            mediaInfoReads += 1
            isMediaInfoRefreshInFlight = true
            lastMediaInfoRefreshTime = now
        }
        let generation = mediaInfoGeneration
        mediaInfoLock.unlock()
        guard shouldRefresh else { return }

        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            let json = self.computeMediaInfoJson()
            let width = self.readCurrentVideoWidth()
            let height = self.readCurrentVideoHeight()
            let frameRate = self.readCurrentFrameRate()
            self.mediaInfoLock.lock()
            self.isMediaInfoRefreshInFlight = false
            if generation == self.mediaInfoGeneration {
                self.cachedMediaInfoJson = json
                self.cachedVideoWidth = width
                self.cachedVideoHeight = height
                self.cachedFrameRate = frameRate
            }
            self.mediaInfoLock.unlock()
        }
    }

    private func computeMediaInfoJson() -> String {
        guard mpv != nil else { return "{}" }
        let count = getInt("track-list/count")

        var videoCodec = getString("video-codec") ?? ""
        var videoDecoder = ""
        var dvProfile = ""
        var codecProfile = ""
        let filename = getString("filename") ?? ""
        let gamma = getString("video-params/gamma") ?? ""
        let primaries = getString("video-params/primaries") ?? ""
        let colorLevels = getString("video-params/colorlevels") ?? ""
        let pixelFormat = getString("video-out-params/pixelformat") ?? ""
        let videoWidth = getInt("video-params/w")
        let videoHeight = getInt("video-params/h")
        let fps = getDouble("container-fps")
        let hwdecCurrent = getString("hwdec-current") ?? ""
        var hdrFormat = ""

        for index in 0..<count {
            let type = getString("track-list/\(index)/type") ?? ""
            if type == "video" {
                videoCodec = getString("track-list/\(index)/codec") ?? videoCodec
                videoDecoder = getString("track-list/\(index)/decoder-desc") ?? ""
                dvProfile = getString("track-list/\(index)/dolby-vision-profile") ?? ""
                if dvProfile.isEmpty {
                    dvProfile = getString("track-list/\(index)/dv_profile") ?? ""
                }
                codecProfile = getString("track-list/\(index)/codec-profile") ?? ""
                let dvLower = dvProfile.lowercased()
                let isDolbyVision = !dvProfile.isEmpty &&
                    dvLower != "none" &&
                    dvLower != "unknown" &&
                    dvLower != "0" &&
                    dvLower != "false"
                if isDolbyVision ||
                    videoCodec.localizedCaseInsensitiveContains("dvhe") ||
                    videoCodec.localizedCaseInsensitiveContains("dvh1") ||
                    videoDecoder.localizedCaseInsensitiveContains("dovi") ||
                    codecProfile.localizedCaseInsensitiveContains("dovi") {
                    hdrFormat = "dolby_vision"
                }
                break
            }
        }

        if hdrFormat.isEmpty {
            if gamma.caseInsensitiveCompare("hlg") == .orderedSame {
                hdrFormat = "hlg"
            } else if gamma.caseInsensitiveCompare("pq") == .orderedSame {
                hdrFormat = "hdr"
            } else if primaries.caseInsensitiveCompare("bt.2020") == .orderedSame ||
                        primaries.caseInsensitiveCompare("bt.2020nc") == .orderedSame {
                hdrFormat = "hdr"
            } else if gamma.caseInsensitiveCompare("sdr") == .orderedSame {
                hdrFormat = "sdr"
            }
        }

        var audioCodec = getString("audio-codec") ?? ""
        var audioDecoder = ""
        var audioChannels = ""
        var audioSampleRate = ""
        var audioLang = ""
        for index in 0..<count {
            let type = getString("track-list/\(index)/type") ?? ""
            let selected = getFlag("track-list/\(index)/selected")
            if type == "audio" && selected {
                audioCodec = getString("track-list/\(index)/codec") ?? audioCodec
                audioDecoder = getString("track-list/\(index)/decoder-desc") ?? ""
                let channelCount = getInt("track-list/\(index)/demux-channel-count")
                audioChannels = channelCount > 0 ? "\(channelCount)" : ""
                let sampleRate = getInt("track-list/\(index)/demux-samplerate")
                audioSampleRate = sampleRate > 0 ? "\(sampleRate)" : ""
                audioLang = getString("track-list/\(index)/lang") ?? ""
                break
            }
        }

        let videoBitrate = getDouble("video-bitrate")
        let audioBitrate = getDouble("audio-bitrate")
        let videoBitrateKbps = videoBitrate.isFinite && videoBitrate > 0 ? Int(videoBitrate / 1000.0) : 0
        let audioBitrateKbps = audioBitrate.isFinite && audioBitrate > 0 ? Int(audioBitrate / 1000.0) : 0

        let payload: [String: Any] = [
            "engine": "libmpv",
            "filename": filename,
            "videoCodec": videoCodec,
            "videoDecoder": videoDecoder,
            "dvProfile": dvProfile,
            "codecProfile": codecProfile,
            "hdrFormat": hdrFormat,
            "gamma": gamma,
            "primaries": primaries,
            "colorLevels": colorLevels,
            "pixelFormat": pixelFormat,
            "videoWidth": videoWidth,
            "videoHeight": videoHeight,
            "fps": fps.isFinite ? fps : 0.0,
            "hwdecCurrent": hwdecCurrent,
            "audioCodec": audioCodec,
            "audioDecoder": audioDecoder,
            "audioChannels": audioChannels,
            "audioSampleRate": audioSampleRate,
            "audioLang": audioLang,
            "videoBitrateKbps": videoBitrateKbps,
            "audioBitrateKbps": audioBitrateKbps,
        ]

        guard let data = try? JSONSerialization.data(withJSONObject: payload, options: []),
              let jsonString = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return jsonString
    }

    private struct PlaybackStateSnapshot {
        let isLoading: Bool
        let isPlaying: Bool
        let isEnded: Bool
        let durationMs: Int64
        let positionMs: Int64
        let bufferedMs: Int64
        let speed: Float
        let networkSpeedBytesPerSecond: Int64
        let bufferedAheadMs: Int64
    }

    func refreshPlaybackState() {
        guard mpv != nil else { return }

        stateRefreshLock.lock()
        if isPlaybackStateRefreshInFlight {
            stateRefreshLock.unlock()
            return
        }
        isPlaybackStateRefreshInFlight = true
        stateRefreshLock.unlock()

        let generation = playbackStateGeneration
        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            let snapshot = self.readPlaybackStateSnapshot()

            self.stateRefreshLock.lock()
            self.isPlaybackStateRefreshInFlight = false
            self.stateRefreshLock.unlock()

            guard let snapshot else { return }
            DispatchQueue.main.async {
                guard generation == self.playbackStateGeneration else { return }
                self.applyPlaybackStateSnapshot(snapshot)
            }
        }
    }

    private func readPlaybackStateSnapshot() -> PlaybackStateSnapshot? {
        guard mpv != nil else { return nil }
        let duration = getDouble("duration")
        let position = getDouble("time-pos")
        let cached = getDouble("demuxer-cache-time")
        let speed = getDouble("speed")
        let paused = getFlag("pause")
        let eofReached = getFlag("eof-reached")
        let idle = getFlag("core-idle")
        let seeking = getFlag("seeking")
        let bufferingCache = getFlag("paused-for-cache")
        let cacheSpeed = getCacheSpeedBytesPerSecond()
        let cacheAhead = getDouble("demuxer-cache-duration")
        forkNoteDownload(
            playing: !paused && !idle && !eofReached,
            seeking: seeking,
            loading: bufferingCache,
            speed: cacheSpeed,
            ahead: cacheAhead
        )

        return PlaybackStateSnapshot(
            isLoading: (idle && !paused && !eofReached) || seeking || bufferingCache,
            isPlaying: !paused && !idle && !eofReached,
            isEnded: eofReached,
            durationMs: Int64(duration * 1000),
            positionMs: Int64(max(position, 0) * 1000),
            // Fork (22 Dec): demuxer-cache-time is already a time in the video; adding the position to it
            // put the "loaded" part of the seek bar far too long after the start.
            bufferedMs: Int64(max(position, cached, 0) * 1000),
            speed: Float(speed > 0 ? speed : 1.0),
            networkSpeedBytesPerSecond: cacheSpeed,
            bufferedAheadMs: cacheAhead.isFinite && cacheAhead >= 0 ? Int64(cacheAhead * 1000) : -1
        )
    }

    var interpolatedPositionSeconds: Double {
        positionSampleLock.lock()
        let base = Double(positionSampleMs) / 1000.0
        let sampledAt = positionSampleTime
        let rate = positionSampleRate
        positionSampleLock.unlock()
        guard sampledAt > 0 else { return base }
        return base + max(0, CACurrentMediaTime() - sampledAt) * rate
    }

    private func applyPlaybackStateSnapshot(_ snapshot: PlaybackStateSnapshot) {
        isPlayerLoading = snapshot.isLoading
        isPlayerPlaying = snapshot.isPlaying
        isPlayerEnded = snapshot.isEnded
        durationMs = snapshot.durationMs
        positionMs = snapshot.positionMs
        bufferedMs = snapshot.bufferedMs
        currentSpeed = snapshot.speed
        networkSpeedBytesPerSecond = snapshot.networkSpeedBytesPerSecond
        bufferedAheadMs = snapshot.bufferedAheadMs

        positionSampleLock.lock()
        positionSampleMs = snapshot.positionMs
        positionSampleTime = CACurrentMediaTime()
        positionSampleRate = snapshot.isPlaying ? Double(snapshot.speed) : 0.0
        positionSampleLock.unlock()

        let shouldPublishNowPlayingState = !isEmbeddedPreviewMode &&
            (!isPlayerLoading || isPlayerPlaying || durationMs > 0 || positionMs > 0)
        if shouldPublishNowPlayingState {
            syncNowPlayingPlaybackState(isPlaying: isPlayerPlaying)
        }
    }

    private func syncNowPlayingPlaybackState(isPlaying: Bool, force: Bool = false) {
        let start = CACurrentMediaTime()
        pictureInPictureController?.updatePlaybackState(onlyChanges: !force)
        nowPlayingController.syncPlayback(
            positionMs: positionMs,
            durationMs: durationMs,
            isPlaying: isPlaying,
            playbackSpeed: currentSpeed,
            force: force
        )
        let elapsedMs = (CACurrentMediaTime() - start) * 1000
        if elapsedMs >= 100 {
            InAppLogBridge.shared.warn(
                tag: "Audio/iOS",
                message: "Now Playing sync (isPlaying=\(isPlaying)) took \(Int(elapsedMs))ms on main thread"
            )
        }
    }

    func updateState() {
        refreshPlaybackState()
        refreshTracks()
        updateStyledSubtitle()
    }

    private func refreshTracks() {
        guard mpv != nil else { return }

        stateRefreshLock.lock()
        if isTrackRefreshInFlight {
            stateRefreshLock.unlock()
            return
        }
        isTrackRefreshInFlight = true
        stateRefreshLock.unlock()

        let coreGeneration = mpvGeneration
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration else { return }
            let tracks = self.readTracks()

            self.stateRefreshLock.lock()
            self.isTrackRefreshInFlight = false
            self.stateRefreshLock.unlock()

            guard let tracks else { return }
            DispatchQueue.main.async {
                guard tracks.audio != self.audioTracks || tracks.subtitles != self.subtitleTracks else { return }
                self.audioTracks = tracks.audio
                self.tracksGeneration &+= 1
                self.subtitleTracks = tracks.subtitles
            }
        }
    }

    private func readTracks() -> (audio: [TrackInfo], subtitles: [TrackInfo])? {
        guard mpv != nil else { return nil }
        var audio = [TrackInfo]()
        var subs = [TrackInfo]()
        let count = getInt("track-list/count")
        var audioIdx = 0
        var subIdx = 0

        for i in 0..<count {
            let type = getString("track-list/\(i)/type") ?? ""
            let id = getInt("track-list/\(i)/id")
            let title = getTrackString(i, "title")
            let lang = getTrackString(i, "lang")
            let codec = getTrackString(i, "codec")
            let decoderDescription = getTrackString(i, "decoder-desc")
            let channels = getTrackString(i, "demux-channels")
            let channelCount = getInt("track-list/\(i)/demux-channel-count")
            let selected = getFlag("track-list/\(i)/selected")
            let displayTitle = formatTrackTitle(
                type: type,
                index: type == "audio" ? audioIdx : subIdx,
                title: title,
                lang: lang,
                codec: codec,
                decoderDescription: decoderDescription,
                channels: channels,
                channelCount: channelCount
            )

            if type == "audio" {
                audio.append(TrackInfo(index: audioIdx, id: id, type: type, title: displayTitle, lang: lang, codec: codec, selected: selected))
                audioIdx += 1
            } else if type == "sub" {
                subs.append(TrackInfo(index: subIdx, id: id, type: type, title: displayTitle, lang: lang, codec: codec, selected: selected))
                subIdx += 1
            }
        }
        return (audio, subs)
    }

    func updateNowPlayingMetadata(
        title: String,
        subtitle: String?,
        artworkUrl: String?
    ) {
        cachedNowPlayingMetadata = CachedNowPlayingMetadata(
            title: title,
            subtitle: subtitle,
            artworkUrl: artworkUrl
        )
        nowPlayingController.updateMetadata(
            title: title,
            subtitle: subtitle,
            artworkUrl: artworkUrl
        )
        publishNowPlayingForPlaybackSession()
    }

    func clearNowPlayingInfo() {
        cachedNowPlayingMetadata = nil
        nowPlayingController.clear()
    }

    private func publishCachedNowPlayingInfoIfNeeded() {
        guard let metadata = cachedNowPlayingMetadata else { return }
        nowPlayingController.updateMetadata(
            title: metadata.title,
            subtitle: metadata.subtitle,
            artworkUrl: metadata.artworkUrl
        )
    }

    private func publishNowPlayingForPlaybackSession() {
        guard !isEmbeddedPreviewMode else { return }
        activateAudioSessionForPlayback()
        if isViewLoaded, view.window != nil {
            becomeFirstResponder()
        }
        UIApplication.shared.beginReceivingRemoteControlEvents()
        publishCachedNowPlayingInfoIfNeeded()
        syncNowPlayingPlaybackState(isPlaying: isPlayerPlaying)
    }

    private func getTrackString(_ index: Int, _ field: String) -> String {
        (getString("track-list/\(index)/\(field)") ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func formatTrackTitle(
        type: String,
        index: Int,
        title: String,
        lang: String,
        codec: String,
        decoderDescription: String,
        channels: String,
        channelCount: Int
    ) -> String {
        let base = ifNotBlank(title)
            ?? localizedLanguageName(lang)
            ?? (type == "sub" ? "Subtitle \(index + 1)" : "Track \(index + 1)")
        let codecName = type == "sub" ? nil : (codecDisplayName(codec) ?? codecDisplayName(decoderDescription))
        let channelName = type == "audio" ? channelLayoutName(channels: channels, channelCount: channelCount) : nil
        let details = [channelName, codecName]
            .compactMap { $0 }
            .filter { detail in !base.localizedCaseInsensitiveContains(detail) }
        return details.isEmpty ? base : "\(base) (\(details.joined(separator: ", ")))"
    }

    private func ifNotBlank(_ value: String) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }

    private func localizedLanguageName(_ languageCode: String) -> String? {
        guard let code = ifNotBlank(languageCode) else { return nil }
        return Locale.current.localizedString(forLanguageCode: code) ?? code
    }

    private func channelLayoutName(channels: String, channelCount: Int) -> String? {
        if let normalized = ifNotBlank(channels), normalized != "unknown" {
            let lower = normalized.lowercased()
            if lower == "mono" { return "Mono" }
            if lower == "stereo" { return "Stereo" }
            return normalized
        }
        switch channelCount {
        case 1:
            return "Mono"
        case 2:
            return "Stereo"
        case 6:
            return "5.1"
        case 8:
            return "7.1"
        case let count where count > 0:
            return "\(count)ch"
        default:
            return nil
        }
    }

    private func codecDisplayName(_ value: String) -> String? {
        guard let raw = ifNotBlank(value) else { return nil }
        let codec = raw.lowercased()
        if codec.contains("eac3") || codec.contains("e-ac-3") || codec.contains("e ac-3") {
            return codec.contains("joc") || codec.contains("atmos") ? "E-AC-3-JOC" : "E-AC-3"
        }
        if codec.contains("truehd") || codec.contains("true hd") { return "TrueHD" }
        if codec.contains("ac3") || codec.contains("ac-3") { return "AC-3" }
        if codec.contains("dts-hd") || codec.contains("dtshd") || codec.contains("dts hd") { return "DTS-HD" }
        if codec.contains("dts") || codec == "dca" { return "DTS" }
        if codec.contains("aac") { return "AAC" }
        if codec.contains("mp3") || codec.contains("mpeg audio") { return "MP3" }
        if codec.contains("mp2") { return "MP2" }
        if codec.contains("opus") { return "Opus" }
        if codec.contains("vorbis") { return "Vorbis" }
        if codec.contains("flac") { return "FLAC" }
        if codec.contains("alac") { return "ALAC" }
        if codec.contains("pcm") || codec.contains("wav") { return "WAV" }
        if codec.contains("amr_wb") || codec.contains("amr-wb") { return "AMR-WB" }
        if codec.contains("amr_nb") || codec.contains("amr-nb") { return "AMR-NB" }
        if codec.contains("amr") { return "AMR" }
        if codec.contains("iamf") { return "IAMF" }
        if codec.contains("mpegh") || codec.contains("mpeg-h") { return "MPEG-H" }
        if codec.contains("pgs") || codec.contains("hdmv") { return "PGS" }
        if codec.contains("subrip") || codec == "srt" { return "SRT" }
        if codec.contains("ass") || codec.contains("ssa") { return "SSA" }
        if codec.contains("webvtt") || codec == "vtt" { return "VTT" }
        if codec.contains("ttml") { return "TTML" }
        if codec.contains("mov_text") || codec.contains("tx3g") { return "TX3G" }
        if codec.contains("dvb") { return "DVB" }
        return raw
    }

    private func clearPlaybackError() {
        errorStateLock.lock()
        recentPlaybackLogs.removeAll(keepingCapacity: true)
        _currentErrorMessage = nil
        errorStateLock.unlock()
    }

    private func appendPlaybackLog(prefix: String, level: String, text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        guard level == "warn" || level == "error" || level == "fatal" else { return }

        if !sawDeviceLossInLog, trimmed.contains("VK_ERROR_DEVICE_LOST") {
            sawDeviceLossInLog = true
            handleVideoOutputDeviceLost()
        }

        if let reconnect = Self.keepAliveReconnectLog(prefix: prefix, text: trimmed) {
            if reconnect == .summary,
               emitCoalescedLog(prefix: prefix, level: "debug", text: Self.keepAliveReconnectSummary) {
                InAppLogBridge.shared.mpv(
                    platform: "iOS", prefix: prefix, level: "debug", message: Self.keepAliveReconnectSummary
                )
            }
        } else if emitCoalescedLog(prefix: prefix, level: level, text: trimmed) {
            InAppLogBridge.shared.mpv(platform: "iOS", prefix: prefix, level: level, message: trimmed)
        }

        let formatted = "[\(prefix)] \(trimmed)"
        errorStateLock.lock()
        recentPlaybackLogs.append(formatted)
        if recentPlaybackLogs.count > 4 {
            recentPlaybackLogs.removeFirst(recentPlaybackLogs.count - 4)
        }
        errorStateLock.unlock()
    }

    private enum KeepAliveReconnectLog {
        case summary
        case folded
    }

    private static func keepAliveReconnectLog(prefix: String, text: String) -> KeepAliveReconnectLog? {
        guard prefix == "ffmpeg" || prefix.hasPrefix("ffmpeg/") else { return nil }
        switch text {
        case "tls: Error in the pull function.", "tls: IO error: End of file":
            return .folded
        case "https: Error reading HTTP response: End of file":
            return .summary
        default:
            return text.contains("keepalive request failed") ? .summary : nil
        }
    }

    // Fork: decoder messages that are normal on iPhone (see the log-message handler).
    private static let harmlessDecoderNoise = [
        "VK_KHR_video_decode_queue",
        "Could not find ref with POC",
        "Error constructing the frame RPS",
        "First slice in a frame missing",
        "Skipping invalid undecodable NALU",
        "Multiple Dolby Vision RPUs found",
        "Error parsing NAL unit",
        "no frame!",
        "UDTA parsing failed",
        "timescale not set",
    ]

    private static func isHarmlessDecoderNoise(prefix: String, text: String) -> Bool {
        guard prefix.hasPrefix("ffmpeg/") else { return false }
        return harmlessDecoderNoise.contains { text.contains($0) }
    }

    private static let keepAliveReconnectSummary =
        "HTTP keep-alive connection closed by the server; reconnecting"

    private func emitCoalescedLog(prefix: String, level: String, text: String) -> Bool {
        let key = "\(prefix)|\(level)|\(text)"
        let now = CACurrentMediaTime()

        var summary: String?
        logCoalesceLock.lock()
        if var entry = throttledLogEntries[key] {
            entry.count += 1
            if now - entry.lastEmitTime >= Self.logCoalesceInterval {
                summary = "\(text) (repeated ×\(entry.count))"
                entry.count = 0
                entry.lastEmitTime = now
            }
            throttledLogEntries[key] = entry
            logCoalesceLock.unlock()

            if let summary {
                InAppLogBridge.shared.mpv(platform: "iOS", prefix: prefix, level: level, message: summary)
            }
            return false
        }

        if throttledLogEntries.count > 64 { throttledLogEntries.removeAll(keepingCapacity: true) }
        throttledLogEntries[key] = ThrottledLogEntry(
            prefix: prefix,
            level: level,
            text: text,
            count: 0,
            lastEmitTime: now
        )
        logCoalesceLock.unlock()
        return true
    }

    private func flushPendingCoalescedLog() {
        logCoalesceLock.lock()
        let pending = throttledLogEntries.values.filter { $0.count > 0 }
        throttledLogEntries.removeAll(keepingCapacity: false)
        logCoalesceLock.unlock()

        for entry in pending {
            InAppLogBridge.shared.mpv(
                platform: "iOS",
                prefix: entry.prefix,
                level: entry.level,
                message: "\(entry.text) (repeated ×\(entry.count))"
            )
        }
    }

    private var startupWatchdogGeneration = 0

    private static let startupTimeout: TimeInterval = 30

    private static let lowMemoryStartupTimeout: TimeInterval = 15

    private static let startupLowMemoryBytes = 500 * 1024 * 1024

    private func scheduleStartupWatchdog() {
        guard !isEmbeddedPreviewMode else { return }
        startupWatchdogGeneration &+= 1
        let generation = startupWatchdogGeneration
        for delay in [Self.lowMemoryStartupTimeout, Self.startupTimeout] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
                self?.checkStartupWatchdog(generation: generation, timeout: delay)
            }
        }
    }

    private func checkStartupWatchdog(generation: Int, timeout: TimeInterval) {
        guard generation == startupWatchdogGeneration, mpv != nil, !isPlayerDestroyed, !isPlayerEnded else { return }
        if getInt("width") > 0 || getDouble("demuxer-cache-duration") >= 1 {
            startupWatchdogGeneration &+= 1
            return
        }
        let lowMemory = Int(os_proc_available_memory()) < Self.startupLowMemoryBytes
        guard timeout >= Self.startupTimeout || lowMemory else { return }
        startupWatchdogGeneration &+= 1
        InAppLogBridge.shared.warn(
            tag: "MPV/iOS",
            message: "Stream produced no video after \(Int(timeout)) s (lowMemory=\(lowMemory)), stopping"
        )
        setPlaybackError("Stream did not start within \(Int(timeout)) seconds.")
        isPlayerLoading = false
        command("stop", checkForErrors: false)
        updateState()
    }

    private func setPlaybackError(_ fallback: String) {
        let trimmedFallback = fallback.trimmingCharacters(in: .whitespacesAndNewlines)
        errorStateLock.lock()
        var parts = recentPlaybackLogs.suffix(3)
        if !trimmedFallback.isEmpty && !parts.contains(trimmedFallback) {
            parts.append(trimmedFallback)
        }
        _currentErrorMessage = parts.isEmpty ? "Unable to play this stream." : parts.joined(separator: "\n")
        errorStateLock.unlock()
    }

    // MARK: - Event Loop

    private func readEvents() {
        let coreGeneration = mpvGeneration
        eventQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, let mpv = self.mpv else { return }

            while true {
                let event = mpv_wait_event(mpv, 0)
                guard let eventPtr = event else { break }
                if eventPtr.pointee.event_id == MPV_EVENT_NONE { break }

                switch eventPtr.pointee.event_id {
                case MPV_EVENT_PROPERTY_CHANGE:
                    let property = eventPtr.pointee.data?.assumingMemoryBound(to: mpv_event_property.self)
                    let name = property?.pointee.name.map { String(cString: $0) }
                    if name == "sub-text" {
                        DispatchQueue.main.async { self.updateStyledSubtitle() }
                    } else if name == "video-params/colormatrix" {
                        let matrix = property?.pointee.format == MPV_FORMAT_STRING
                            ? property?.pointee.data?.assumingMemoryBound(to: UnsafePointer<CChar>?.self).pointee
                                .map { String(cString: $0) }
                            : nil
                        DispatchQueue.main.async { self.setVideoColorMatrix(matrix) }
                    } else {
                        DispatchQueue.main.async { self.updateState() }
                    }
                case MPV_EVENT_FILE_LOADED:
                    DispatchQueue.main.async {
                        self.clearPlaybackError()
                        self.isPlayerLoading = false
                        self.playbackStateGeneration &+= 1
                        self.invalidateMediaInfoCache()
                        self.isFileLoaded = true
                        let subtitles = self.startupSubtitles
                        self.startupSubtitles = []
                        subtitles.forEach { self.addSubtitle($0, mode: "auto") }
                        if let url = self.pendingSubtitleUrl {
                            self.pendingSubtitleUrl = nil
                            self.addSubtitleUrl(url)
                        }
                        self.updateState()
                        if !self.isEmbeddedPreviewMode {
                            self.publishNowPlayingForPlaybackSession()
                        }
                        self.logCurrentAudioOutput()
                        self.performDeviceLossResume()
                        self.applyHighResolutionMemoryGuardIfNeeded()
                        self.forkStartDownloadRest()
                    }
                case MPV_EVENT_PLAYBACK_RESTART:
                    DispatchQueue.main.async {
                        self.applySoftwareDecodeMemoryLimitsIfNeeded()
                        self.updateState()
                        if !self.isEmbeddedPreviewMode {
                            self.publishNowPlayingForPlaybackSession()
                            self.syncNowPlayingPlaybackState(isPlaying: self.isPlayerPlaying, force: true)
                        }
                    }
                case MPV_EVENT_END_FILE:
                    if let data = eventPtr.pointee.data {
                        let endFile = UnsafePointer<mpv_event_end_file>(OpaquePointer(data)).pointee
                        if endFile.reason == MPV_END_FILE_REASON_ERROR {
                            let errorText = String(cString: mpv_error_string(endFile.error))
                            DispatchQueue.main.async { self.cancelPendingDeviceLossResume() }
                            self.setPlaybackError("[mpv] \(errorText)")
                            InAppLogBridge.shared.error(tag: "MPV/iOS", message: "End file error: \(errorText)")
                            print("[MPV] End file error: \(errorText)")
                        }
                    }
                case MPV_EVENT_SHUTDOWN:
                    return
                case MPV_EVENT_LOG_MESSAGE:
                    if let msg = UnsafeMutablePointer<mpv_event_log_message>(OpaquePointer(eventPtr.pointee.data)) {
                        let prefix = String(cString: msg.pointee.prefix!)
                        let level = String(cString: msg.pointee.level!)
                        let text = String(cString: msg.pointee.text!)
                        // Fork: skip the decoder's normal chatter after opening or a jump (no Vulkan
                        // decoding on iPhone, so it uses the video chip; missing reference frames until
                        // the next full picture). It filled a third of Debug Logs and isn't a problem.
                        if !MPVPlayerViewController.isHarmlessDecoderNoise(prefix: prefix, text: text) {
                            self.appendPlaybackLog(prefix: prefix, level: level, text: text)
                        }
                        print("[MPV][\(prefix)] \(level): \(text)", terminator: "")
                    }
                default:
                    break
                }
            }
        }
    }

    var currentVideoWidth: Int {
        scheduleMediaInfoRefreshIfNeeded()
        mediaInfoLock.lock()
        defer { mediaInfoLock.unlock() }
        return cachedVideoWidth
    }

    var currentVideoHeight: Int {
        scheduleMediaInfoRefreshIfNeeded()
        mediaInfoLock.lock()
        defer { mediaInfoLock.unlock() }
        return cachedVideoHeight
    }

    var currentRenderFrameRate: Double {
        scheduleMediaInfoRefreshIfNeeded()
        mediaInfoLock.lock()
        defer { mediaInfoLock.unlock() }
        return cachedFrameRate
    }

    private func readCurrentFrameRate() -> Double {
        let container = getDouble("container-fps")
        if container.isFinite, container >= 12 { return container }
        let estimated = getDouble("estimated-vf-fps")
        return estimated.isFinite && estimated >= 12 ? estimated : 30.0
    }

    private func readCurrentVideoWidth() -> Int {
        let width = getInt("video-out-params/w")
        return width > 0 ? width : getInt("video-params/w")
    }

    private func readCurrentVideoHeight() -> Int {
        let height = getInt("video-out-params/h")
        return height > 0 ? height : getInt("video-params/h")
    }

    // MARK: - MPV Helpers

    func command(_ command: String, args: [String?] = [], checkForErrors: Bool = true) {
        guard mpv != nil else { return }
        let argv = makeCArgs(command, args)
        withMpvOnQueue { [weak self] ctx in
            var cargs = argv.map { $0.flatMap { UnsafePointer<CChar>(strdup($0)) } }
            defer { for ptr in cargs where ptr != nil { free(UnsafeMutablePointer(mutating: ptr!)) } }
            let ret = mpv_command(ctx, &cargs)
            if checkForErrors { self?.checkError(ret) }
        }
    }

    private func makeCArgs(_ command: String, _ args: [String?]) -> [String?] {
        var strArgs = args
        strArgs.insert(command, at: 0)
        strArgs.append(nil)
        return strArgs
    }

    func getDouble(_ name: String) -> Double {
        guard let ctx = mpv else { return 0.0 }
        var data = Double()
        mpv_get_property(ctx, name, MPV_FORMAT_DOUBLE, &data)
        return data
    }

    fileprivate func getString(_ name: String) -> String? {
        guard mpv != nil else { return nil }
        let cstr = mpv_get_property_string(mpv, name)
        let str: String? = cstr == nil ? nil : String(cString: cstr!)
        mpv_free(cstr)
        return str
    }

    func getFlag(_ name: String) -> Bool {
        guard let ctx = mpv else { return false }
        var data = CInt(0)
        mpv_get_property(ctx, name, MPV_FORMAT_FLAG, &data)
        return data > 0
    }

    func setFlag(_ name: String, _ flag: Bool) {
        withMpvOnQueue { ctx in
            var data = CInt(flag ? 1 : 0)  // MPV_FORMAT_FLAG is a C int
            mpv_set_property(ctx, name, MPV_FORMAT_FLAG, &data)
        }
    }

    private func applyHighResolutionMemoryGuardIfNeeded() {
        guard mpv != nil, !isPlayerDestroyed, !isEmbeddedPreviewMode, !highResolutionMemoryGuardApplied else { return }
        let width = getInt("current-tracks/video/demux-w")
        let height = getInt("current-tracks/video/demux-h")
        guard width * height >= Self.highResolutionPixelThreshold else { return }
        let availableBytes = Int(os_proc_available_memory())
        guard availableBytes < Self.highResolutionMinimumAvailableBytes else { return }
        highResolutionMemoryGuardApplied = true
        setStringProperty("demuxer-max-bytes", "\(Self.lowMemoryDemuxerMaxBytes)")
        setStringProperty("demuxer-max-back-bytes", "0")
        PlaybackMemoryGuard.shared.onLowMemoryHighResolutionPlayback(availableMb: Int32(availableBytes / (1024 * 1024)))
        guard availableBytes < Self.highResolutionCriticalAvailableBytes else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { [weak self] in
            guard let self, self.mpv != nil, !self.isPlayerDestroyed else { return }
            let remaining = Int(os_proc_available_memory())
            guard remaining < Self.highResolutionCriticalAvailableBytes else { return }
            InAppLogBridge.shared.warn(
                tag: "MPV/iOS",
                message: "High-resolution playback with only \(remaining / (1024 * 1024)) MB available after relief"
            )
            PlaybackMemoryGuard.shared.onHighResolutionPlaybackCritical()
        }
    }

    private static let highResolutionCriticalAvailableBytes = 450 * 1024 * 1024

    private static let highResolutionPixelThreshold = 3200 * 1600

    private static let highResolutionMinimumAvailableBytes = 700 * 1024 * 1024

    private static let lowMemoryDemuxerMaxBytes = 16 * 1024 * 1024

    private func applySoftwareDecodeMemoryLimitsIfNeeded() {
        guard mpv != nil, !isPlayerDestroyed, !softwareDecodeMemoryLimitsApplied, !Self.isMemoryConstrained else { return }
        let codec = getString("current-tracks/video/codec") ?? ""
        guard !codec.isEmpty, !getFlag("current-tracks/video/image") else { return }
        let hwdec = getString("hwdec-current") ?? ""
        guard hwdec.isEmpty || hwdec == "no" else { return }
        softwareDecodeMemoryLimitsApplied = true
        setStringProperty("demuxer-max-bytes", "\(Self.constrainedDemuxerMaxBytes)")
        setStringProperty("demuxer-max-back-bytes", "\(Self.constrainedDemuxerMaxBackBytes)")
        InAppLogBridge.shared.info(tag: "MPV/iOS", message: "Software decoding \(codec), using the smaller demuxer cache")
        forkStartDownloadRest()
    }

    func setStringProperty(_ name: String, _ value: String) {
        withMpvOnQueue { [weak self] ctx in
            self?.checkError(mpv_set_property_string(ctx, name, value))
        }
    }

    private func setDoubleProperty(_ name: String, _ value: Double) {
        withMpvOnQueue { [weak self] ctx in
            var data = value
            self?.checkError(mpv_set_property(ctx, name, MPV_FORMAT_DOUBLE, &data))
        }
    }

    private func setIntProperty(_ name: String, _ value: Int64) {
        withMpvOnQueue { [weak self] ctx in
            var data = value
            self?.checkError(mpv_set_property(ctx, name, MPV_FORMAT_INT64, &data))
        }
    }

    // MARK: Fork: the download fills up, then rests

    // Fork (24 Dec): with a full buffer mpv kept topping it up, packet by packet, so the Wi-Fi never slept. Now it
    // fills up, then waits until some seconds of video are left (demuxer-hysteresis-secs, made for saving power).
    // A rest is at most 15 s, so the server doesn't hang up, and at least 10 s of video always stay. The first time
    // a film has to stop to load, it's off for the rest of that film. All on the player's own queue.
    private static let downloadRestKeepsSeconds = 10.0
    private static let downloadRestLongestSeconds = 15.0
    private var downloadRestOn = false
    private var downloadSampleAt: CFTimeInterval = 0
    private var downloadPlayedSeconds = 0.0
    private var downloadRestedSeconds = 0.0
    private var downloadPlayedInAll = 0.0
    private var downloadRests = 0
    private var downloadStops = 0
    private var downloadResting = false
    private var downloadWasLoading = false
    private var downloadLastSeekAt: CFTimeInterval = 0
    private var downloadTrackChangeAt: CFTimeInterval = 0
    private var downloadTrackChanges = 0
    private var downloadTrackStops = 0
    private var downloadCameBackAt: CFTimeInterval = 0
    private var downloadBackStops = 0
    private var forkJobsSince: CFTimeInterval = CACurrentMediaTime()

    private func forkStartDownloadRest() {
        let coreGeneration = mpvGeneration
        let url = lastLoadRequest?.urlString ?? ""
        mpvQueue.async { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            self.downloadRestOn = false
            self.downloadPlayedInAll = 0
            self.downloadWasLoading = false
            self.downloadLastSeekAt = CACurrentMediaTime()
            let host = URL(string: url)?.host ?? ""
            let own = host.isEmpty || host == "localhost" || host.hasPrefix("127.")
            let length = self.getDouble("duration")
            let bytes = Double(self.getInt("file-size"))
            var keep = 0.0
            var why = "off for this video"
            if own {
                why += " (it's on the phone or made here)"
            } else if self.isEmbeddedPreviewMode {
                why += " (a preview)"
            } else if length <= 60 || bytes < 20 * 1024 * 1024 {
                why += " (live, a playlist or very short)"
            } else {
                let fits = Double(self.getInt("demuxer-max-bytes")) / (bytes / length)
                if fits >= Self.downloadRestKeepsSeconds + 4 {
                    keep = max(Self.downloadRestKeepsSeconds, fits - Self.downloadRestLongestSeconds)
                    why = String(format: "fills up to about %.0f s of video, then waits until %.0f s are left", fits, keep)
                } else {
                    why += String(format: " (only about %.0f s of it fit in the buffer)", fits)
                }
            }
            self.checkError(mpv_set_property_string(self.mpv, "demuxer-hysteresis-secs", String(format: "%.1f", keep)))
            let now = Double(self.getString("demuxer-hysteresis-secs") ?? "") ?? -1
            self.downloadRestOn = keep > 0 && now > 0
            if keep > 0 && now <= 0 { why = "this player version doesn't know it: nothing changed" }
            InAppLogBridge.shared.info(tag: "Player/Energy", message: "download rests: \(why)")
        }
    }

    /// Fork (24 Dec): another subtitle or sound makes the player read back a bit, so the film can wait a moment. That
    /// isn't a slow connection: the download goes on resting.
    private func forkNoteTrackChange() {
        mpvQueue.async { [weak self] in
            guard let self else { return }
            self.downloadTrackChangeAt = CACurrentMediaTime()
            if self.downloadPlayedInAll > 10 { self.downloadTrackChanges += 1 }
        }
    }

    /// Fork: on the player's queue, 4 times a second.
    private func forkNoteDownload(playing: Bool, seeking: Bool, loading: Bool, speed: Int64, ahead: Double) {
        let now = CACurrentMediaTime()
        // Fork (26 Dec): no reading for over 5 s = the app was away; what loads right after isn't a slow connection.
        if downloadSampleAt > 0 && now - downloadSampleAt > 5 { downloadCameBackAt = now }
        let seconds = min(1, max(0, now - downloadSampleAt))
        downloadSampleAt = now
        if seeking { downloadLastSeekAt = now }
        if playing {
            downloadPlayedSeconds += seconds
            downloadPlayedInAll += seconds
            let resting = speed == 0 && ahead > 5
            if resting {
                downloadRestedSeconds += seconds
                if !downloadResting { downloadRests += 1 }
            }
            downloadResting = resting
        }
        if loading && !downloadWasLoading && downloadPlayedInAll > 10 && now - downloadLastSeekAt > 10 {
            let trackChange = now - downloadTrackChangeAt <= 10
            let cameBack = downloadCameBackAt > 0 && now - downloadCameBackAt <= 20
            if cameBack {
                downloadBackStops += 1
            } else if trackChange {
                downloadTrackStops += 1
                if downloadRestOn {
                    InAppLogBridge.shared.info(
                        tag: "Player/Energy",
                        message: "the film waits for the new subtitle or sound: the download goes on resting afterwards"
                    )
                }
            } else {
                downloadStops += 1
            }
            if downloadRestOn && !trackChange && !cameBack {
                downloadRestOn = false
                checkError(mpv_set_property_string(mpv, "demuxer-hysteresis-secs", "0"))
                InAppLogBridge.shared.warn(
                    tag: "Player/Energy",
                    message: "download rests: off for the rest of this film, because it had to stop to load"
                )
            }
        }
        downloadWasLoading = loading
    }

    /// Fork (24 Dec): how often the small jobs ran since the last line, and how long the download rested.
    private func forkJobsNote(told: Int, frames: Int) -> String {
        let now = CACurrentMediaTime()
        let seconds = Int(max(1, now - forkJobsSince))
        forkJobsSince = now
        mediaInfoLock.lock()
        let reads = mediaInfoReads
        mediaInfoReads = 0
        mediaInfoLock.unlock()
        let played = downloadPlayedSeconds
        let percent = played > 0 ? Int(min(100, downloadRestedSeconds / played * 100)) : 0
        let note = "small jobs in \(seconds) s: picture-in-picture told \(told)x, spare frames \(frames), video details read \(reads)x, " +
            "download rested \(percent)% of \(Int(played)) s, \(downloadRests) rests, \(downloadStops) stops to load"
        let restNow = downloadRestOn ? "on" : "off"
        let tracksNote = ", subtitles or sound changed \(downloadTrackChanges)x (stopped for it \(downloadTrackStops)x), download rest \(restNow)" +
            (downloadBackStops > 0 ? ", waited \(downloadBackStops)x after coming back to the app" : "")
        downloadPlayedSeconds = 0
        downloadRestedSeconds = 0
        downloadRests = 0
        downloadStops = 0
        downloadTrackChanges = 0
        downloadTrackStops = 0
        downloadBackStops = 0
        return note + tracksNote
    }

    private func setVideoEqualizer(_ name: String, _ value: Int) {
        setIntProperty(name, Int64(max(-100, min(100, value))))
    }

    private func getCacheSpeedBytesPerSecond() -> Int64 {
        guard let ctx = mpv else { return -1 }
        var data = Int64()
        let status = mpv_get_property(ctx, "cache-speed", MPV_FORMAT_INT64, &data)
        return status >= 0 && data >= 0 ? data : -1
    }

    private func getInt(_ name: String) -> Int {
        guard let ctx = mpv else { return 0 }
        var data = Int64()
        mpv_get_property(ctx, name, MPV_FORMAT_INT64, &data)
        return Int(data)
    }

    private func logCurrentAudioOutput() {
        let coreGeneration = mpvGeneration
        mpvQueue.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            guard let self, self.mpvGeneration == coreGeneration, self.mpv != nil else { return }
            let currentAo = self.getString("current-ao") ?? "unknown"
            let channels = self.getString("audio-out-params/hr-channels")
                ?? self.getString("audio-params/hr-channels")
                ?? "unknown"
            let channelCount = self.getInt("audio-out-params/channel-count")
            let codec = self.getString("audio-codec-name") ?? "unknown"
            let message = "Audio output: ao=\(currentAo), channels=\(channels), channelCount=\(channelCount), codec=\(codec)"
            InAppLogBridge.shared.info(tag: "MPV/iOS", message: message)
            print("[MPV] \(message)")
        }
    }

    func checkError(_ status: CInt) {
        if status < 0 {
            let message = "API error: \(String(cString: mpv_error_string(status)))"
            InAppLogBridge.shared.warn(tag: "MPV/iOS", message: message)
            print("[MPV] \(message)")
        }
    }

    private func redactedPlaybackUrlForLogs(_ urlString: String, maxLength: Int = 180) -> String {
        let withoutQuery = urlString.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? urlString
        if withoutQuery.count <= maxLength {
            return withoutQuery
        }
        return String(withoutQuery.prefix(maxLength)) + "…"
    }

    private func sanitizeRequestHeaders(_ headers: [String: String]) -> [String: String] {
        guard !headers.isEmpty else { return [:] }

        var sanitized: [String: String] = [:]
        sanitized.reserveCapacity(headers.count)
        headers.forEach { rawKey, rawValue in
            let key = rawKey.trimmingCharacters(in: .whitespacesAndNewlines)
            let value = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !key.isEmpty, !value.isEmpty else { return }
            guard key.caseInsensitiveCompare("Range") != .orderedSame else { return }
            sanitized[key] = value
        }
        return sanitized
    }

    private func applyRequestHeaders(_ headers: [String: String]) {
        guard mpv != nil else { return }
        if headers.isEmpty {
            setStringProperty("http-header-fields", "")
            return
        }

        let serialized = headers
            .sorted { $0.key.localizedCaseInsensitiveCompare($1.key) == .orderedAscending }
            .map { key, value in
                let escapedValue = value
                    .replacingOccurrences(of: "\\", with: "\\\\")
                    .replacingOccurrences(of: ",", with: "\\,")
                return "\(key): \(escapedValue)"
            }
            .joined(separator: ",")
        setStringProperty("http-header-fields", serialized)
    }

    private func refreshImmersiveSystemUI() {
        guard !isEmbeddedPreviewMode else { return }
        setNeedsUpdateOfHomeIndicatorAutoHidden()
        setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
        setNeedsStatusBarAppearanceUpdate()

        var currentParent = parent
        while let controller = currentParent {
            controller.setNeedsUpdateOfHomeIndicatorAutoHidden()
            controller.setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
            controller.setNeedsStatusBarAppearanceUpdate()
            if let rootController = controller as? RootComposeViewController {
                rootController.refreshImmersiveSystemUI()
            }
            currentParent = controller.parent
        }
    }

    private func publishImmersiveSystemUIVisibility(isVisible: Bool) {
        guard !isEmbeddedPreviewMode else { return }
        if isVisible {
            SystemUI.shared.playerDidBecomeVisible(self)
        } else {
            SystemUI.shared.playerDidBecomeHidden(self)
        }
        NotificationCenter.default.post(
            name: nuvioPlayerImmersiveSystemUIVisibilityDidChange,
            object: self,
            userInfo: [nuvioPlayerImmersiveSystemUIVisibleKey: isVisible]
        )
    }

    // MARK: - Hardware keyboard shortcuts

    // mpv's view controller sees hardware key presses that never reach Compose, so it recognises
    // them here — but it deliberately does NOT act on the player itself. It reports the shortcut
    // to Kotlin, which runs the same action a tap or gesture would, so seek feedback, control
    // reveal and watch-progress syncing behave identically whichever layer caught the key.
    private enum KeyboardShortcut: String {
        case togglePlayback = "toggle_playback"
        case seekBackward = "seek_backward"
        case seekForward = "seek_forward"
        case volumeUp = "volume_up"
        case volumeDown = "volume_down"
        case exit

        init?(key: UIKey) {
            switch key.charactersIgnoringModifiers {
            case UIKeyCommand.inputEscape: self = .exit
            case UIKeyCommand.inputLeftArrow: self = .seekBackward
            case UIKeyCommand.inputRightArrow: self = .seekForward
            case UIKeyCommand.inputUpArrow: self = .volumeUp
            case UIKeyCommand.inputDownArrow: self = .volumeDown
            case " ": self = .togglePlayback
            default: return nil
            }
        }
    }

    func setKeyboardShortcutsEnabled(_ enabled: Bool) {
        keyboardShortcutsEnabled = enabled
    }

    func setKeyboardShortcutHandler(_ handler: ((String) -> Void)?) {
        keyboardShortcutHandler = handler
    }

    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        guard keyboardShortcutsEnabled, let handler = keyboardShortcutHandler else {
            super.pressesBegan(presses, with: event)
            return
        }

        var unhandled: Set<UIPress> = []
        for press in presses {
            guard let key = press.key, let shortcut = KeyboardShortcut(key: key) else {
                unhandled.insert(press)
                continue
            }
            handler(shortcut.rawValue)
        }

        if !unhandled.isEmpty {
            super.pressesBegan(unhandled, with: event)
        }
    }
}

// MARK: - Host (what Compose holds)

final class PlayerHostViewController: UIViewController {
    private var player: MPVPlayerViewController?

    init(player: MPVPlayerViewController) {
        self.player = player
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        guard let player else { return }
        addChild(player)
        player.view.autoresizingMask = []
        player.view.frame = view.bounds
        view.addSubview(player.view)
        player.didMove(toParent: self)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        guard let playerView = player?.viewIfLoaded, playerView.superview === view else { return }
        if playerView.frame != view.bounds {
            playerView.frame = view.bounds
        }
    }

    func detachPlayer() {
        guard let player else { return }
        player.willMove(toParent: nil)
        player.view.removeFromSuperview()
        player.removeFromParent()
        self.player = nil
        setNeedsStatusBarAppearanceUpdate()
        setNeedsUpdateOfHomeIndicatorAutoHidden()
        setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
    }

    override func didMove(toParent parent: UIViewController?) {
        super.didMove(toParent: parent)
        if parent == nil { player?.hostDidLeaveParent() }
    }

    override var childForStatusBarHidden: UIViewController? { player }
    override var childForStatusBarStyle: UIViewController? { player }
    override var childForHomeIndicatorAutoHidden: UIViewController? { player }
    override var childForScreenEdgesDeferringSystemGestures: UIViewController? { player }
}

// MARK: - Bridge Creator (implements Kotlin protocol)

final class MPVPlayerBridgeCreator: NSObject, NuvioPlayerBridgeCreator {
    func createBridge() -> any NuvioPlayerBridge {
        return MPVPlayerBridgeImpl()
    }

    // Fork (24 Dec): the power line for browsing (no film open): the same reading as in the player's line.
    private var lastCpuSeconds: Double = 0
    private var lastUptime: TimeInterval = 0
    private var lastThreadCpu: [String: Double] = [:]

    func phoneReading() -> String {
        let cpuSeconds = MPVPlayerBridgeImpl.processCpuSeconds()
        let uptime = ProcessInfo.processInfo.systemUptime
        let threads = MPVPlayerBridgeImpl.threadCpuByName()
        let span = uptime - lastUptime
        var parts: [String] = []
        if lastUptime > 0 && span > 1 {
            parts.append(
                "processor \(Int(max(0, (cpuSeconds - lastCpuSeconds) / span * 100)))% over the last \(Int(span)) s " +
                    "(100% = one core fully busy)"
            )
            let earlier = lastThreadCpu
            let busiest = threads
                .map { (name, seconds) in (name, max(0, seconds - (earlier[name] ?? 0)) / span * 100) }
                .filter { $0.1 >= 1 }
                .sorted { $0.1 > $1.1 }
                .prefix(5)
                .map { "\($0.0) \(Int($0.1))%" }
            if !busiest.isEmpty { parts.append("by thread: " + busiest.joined(separator: ", ")) }
        }
        lastCpuSeconds = cpuSeconds
        lastUptime = uptime
        lastThreadCpu = threads
        parts.append(contentsOf: MPVPlayerBridgeImpl.phoneState())
        return parts.joined(separator: ", ")
    }

    func closeParkedPictureInPicture() {
        DispatchQueue.main.async {
            guard PlayerPictureInPictureParking.shared.hasParkedPlayer else { return }
            PlayerPictureInPictureParking.shared.closeParked()
        }
    }
}

// MARK: - Registration (called from Swift app startup)

enum NuvioPlayerRegistration {
    static func register() {
        NuvioPlayerBridgeFactory.shared.registerFactory(creator: MPVPlayerBridgeCreator())
        NuvioSeekPreviewRegistry.shared.registerCreator(creator: FFmpegSeekPreviewGeneratorCreator())
    }
}
