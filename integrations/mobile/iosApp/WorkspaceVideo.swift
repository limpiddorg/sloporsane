import AVFoundation
import AVKit
import SOSMobile
import UIKit
import UniformTypeIdentifiers

// Only the Kotlin reader knows the workspace path, connection and file identity.
private final class WorkspaceAsset: NSObject, AVAssetResourceLoaderDelegate {
    let asset: AVURLAsset
    let source: IosVideoSource
    private let contentType: String

    init(_ source: IosVideoSource) {
        self.source = source
        contentType = UTType(filenameExtension: source.suffix)?.identifier ?? UTType.movie.identifier
        let url = URL(string: "sos-video://workspace/\(UUID().uuidString).\(source.suffix)")!
        asset = AVURLAsset(url: url, options: [AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue])
        super.init()
        asset.resourceLoader.setDelegate(self, queue: .main)
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader,
                        shouldWaitForLoadingOfRequestedResource request: AVAssetResourceLoadingRequest) -> Bool {
        guard request.request.url == asset.url else { return false }
        if let info = request.contentInformationRequest {
            info.contentLength = source.size
            info.contentType = contentType
            info.isByteRangeAccessSupported = true
        }
        guard let data = request.dataRequest else {
            request.finishLoading()
            return true
        }
        let start = data.requestedOffset
        let offset = max(start, data.currentOffset)
        guard start >= 0, offset <= source.size else { return false }
        let length = data.requestsAllDataToEndOfResource ? source.size - start : min(source.size - start, Int64(data.requestedLength))
        guard length >= offset - start else { return false }
        source.read(offset: offset, length: start + length - offset, sink: request)
        return true
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader, didCancel request: AVAssetResourceLoadingRequest) {
        source.cancel(sink: request)
    }

    func stop() {
        asset.resourceLoader.setDelegate(nil, queue: nil)
        asset.cancelLoading()
        source.close()
    }
}

extension AVAssetResourceLoadingRequest: IosVideoSink {
    public func receiveVideoChunk(data: Data) {
        if !isCancelled && !isFinished { dataRequest?.respond(with: data) }
    }

    public func endVideoRead(success: Bool) {
        guard !isCancelled && !isFinished else { return }
        if success { finishLoading() } else { finishLoading(with: URLError(.cannotLoadFromNetwork)) }
    }
}

// Compose 1.8 cannot embed UIKitViewController in a Dialog. Use the same UIView
// bridge as the document viewer, with proper AVKit containment for fullscreen.
private final class VideoPlayback: UIView, IosVideoPlayer {
    private let resource: WorkspaceAsset
    private let player: AVPlayer
    private let viewController = AVPlayerViewController()
    private var status: NSKeyValueObservation?
    private var rate: NSKeyValueObservation?
    private var speed: Float = 1
    var preview: UIView { self }
    var hasSpeedMenu: Bool {
        if #available(iOS 16, *) { return true }
        return false
    }

    init(_ source: IosVideoSource) {
        resource = WorkspaceAsset(source)
        let item = AVPlayerItem(asset: resource.asset)
        item.preferredForwardBufferDuration = 5
        player = AVPlayer(playerItem: item)
        super.init(frame: .zero)
        player.allowsExternalPlayback = false
        viewController.player = player
        // AVKit owns scrubbing, play/pause, mute, volume and the fullscreen transition.
        viewController.showsPlaybackControls = true
        viewController.allowsPictureInPicturePlayback = false
        if #available(iOS 16, *) {
            viewController.speeds = AVPlaybackSpeed.systemDefaultSpeeds
        } else {
            // Before AVKit's speed menu, tapping Play resets the rate to 1.
            rate = player.observe(\.rate) { [weak self] player, _ in
                DispatchQueue.main.async {
                    if let self, player.rate == 1, self.speed != 1 { player.rate = self.speed }
                }
            }
        }
        status = item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
            DispatchQueue.main.async {
                guard self?.player.currentItem === item else { return }
                if item.status == .failed || (item.status == .readyToPlay && !item.tracks.contains(where: {
                    $0.isEnabled && $0.assetTrack?.mediaType == .video && $0.assetTrack?.isPlayable == true
                })) { source.cannotPlay() }
            }
        }
        NotificationCenter.default.addObserver(self, selector: #selector(failed), name: .AVPlayerItemFailedToPlayToEndTime, object: item)
        NotificationCenter.default.addObserver(self, selector: #selector(inactive), name: UIApplication.willResignActiveNotification, object: nil)
    }

    required init?(coder: NSCoder) { fatalError("No storyboard") }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        guard let parent = window?.rootViewController, viewController.parent == nil, viewController.player != nil else { return }
        parent.addChild(viewController)
        viewController.view.frame = bounds
        viewController.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        addSubview(viewController.view)
        viewController.didMove(toParent: parent)
    }

    @objc private func failed(_ notification: Notification) {
        DispatchQueue.main.async { [weak self] in self?.resource.source.cannotPlay() }
    }

    @objc private func inactive(_ notification: Notification) { player.pause() }

    func setSpeed(value: Float) {
        speed = value
        if player.rate != 0 { player.rate = value }
    }

    func stop() {
        NotificationCenter.default.removeObserver(self)
        rate = nil
        status = nil
        player.pause()
        viewController.presentedViewController?.dismiss(animated: false)
        viewController.player = nil
        if viewController.parent != nil {
            viewController.willMove(toParent: nil)
            viewController.view.removeFromSuperview()
            viewController.removeFromParent()
        }
        player.replaceCurrentItem(with: nil)
        resource.stop()
    }
}

private final class VideoPoster: NSObject, IosVideoTask {
    private let resource: WorkspaceAsset
    private let generator: AVAssetImageGenerator
    private var loading: Task<Void, Never>?

    init(_ source: IosVideoSource, result: IosVideoPosterResult) {
        resource = WorkspaceAsset(source)
        generator = AVAssetImageGenerator(asset: resource.asset)
        super.init()
        generator.maximumSize = CGSize(width: 320, height: 320)
        generator.appliesPreferredTrackTransform = true
        loading = Task { @MainActor [resource, generator] in
            guard let duration = try? await resource.asset.load(.duration), duration.seconds.isFinite,
                  duration.seconds > 0, duration.seconds < Double(Int64.max) / 1000 else {
                result.finish(data: nil, durationMs: 0)
                return
            }
            guard !Task.isCancelled else { return }
            let milliseconds = Int64(duration.seconds * 1000)
            generator.generateCGImagesAsynchronously(forTimes: [NSValue(time: .zero)]) { _, image, _, _, _ in
                let data = image.flatMap { UIImage(cgImage: $0).jpegData(compressionQuality: 0.8) }
                DispatchQueue.main.async { result.finish(data: data, durationMs: milliseconds) }
            }
        }
    }

    func stop() {
        loading?.cancel()
        generator.cancelAllCGImageGeneration()
        resource.stop()
    }
}

extension MobileHost {
    func videoPlayer(source: IosVideoSource) -> IosVideoPlayer { VideoPlayback(source) }
    func videoPoster(source: IosVideoSource, result: IosVideoPosterResult) -> IosVideoTask { VideoPoster(source, result: result) }
}
