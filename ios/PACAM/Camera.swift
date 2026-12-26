import AVFoundation
import UIKit

struct Quality: Hashable, Identifiable {
    var height: Int
    var fps: Int
    var id: String { "\(height)-\(fps)" }
    var width: Int { height * 16 / 9 }
    var label: String { (height == 2160 ? "4K" : "\(height)p") + " à \(fps) images/s" }
    var short: String { (height == 2160 ? "4K" : "\(height)p") + "  \(fps) i/s" }
}

/// Caméra, micro et encodage. Tout se passe sur `queue`.
final class Camera: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate, AVCaptureAudioDataOutputSampleBufferDelegate {
    let session = AVCaptureSession()
    let queue = DispatchQueue(label: "pacam.camera", qos: .userInteractive)
    var onError: ((String) -> Void)?

    private let server: Server
    private let video = AVCaptureVideoDataOutput()
    private let audio = AVCaptureAudioDataOutput()
    private var device: AVCaptureDevice?
    private var micInput: AVCaptureDeviceInput?
    private var encoder: Encoder?
    private var streaming = false
    private var quality = Quality(height: 1080, fps: 30)
    private var hevc = false
    private var mbps = 0
    private var rotation = 0
    private var audioRate = 48000
    private var audioChannels = 1

    init(server: Server) {
        self.server = server
        super.init()
        video.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange]
        video.alwaysDiscardsLateVideoFrames = true
        video.setSampleBufferDelegate(self, queue: queue)
        audio.setSampleBufferDelegate(self, queue: queue)
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(resume), name: .AVCaptureSessionInterruptionEnded, object: session)
        center.addObserver(self, selector: #selector(resume), name: .AVCaptureSessionRuntimeError, object: session)
    }

    static func devices() -> [AVCaptureDevice] {
        let back = AVCaptureDevice.DiscoverySession(
            deviceTypes: [.builtInWideAngleCamera, .builtInUltraWideCamera, .builtInTelephotoCamera],
            mediaType: .video, position: .back).devices
        let front = AVCaptureDevice.DiscoverySession(
            deviceTypes: [.builtInWideAngleCamera], mediaType: .video, position: .front).devices
        return back + front
    }

    static func label(_ d: AVCaptureDevice) -> String {
        if d.position == .front { return "Avant" }
        switch d.deviceType {
        case .builtInUltraWideCamera: return "Arrière ultra grand-angle"
        case .builtInTelephotoCamera: return "Arrière téléobjectif"
        default: return "Arrière"
        }
    }

    private static func format(_ d: AVCaptureDevice, _ q: Quality) -> AVCaptureDevice.Format? {
        let ok = d.formats.filter { f in
            let s = CMVideoFormatDescriptionGetDimensions(f.formatDescription)
            return Int(s.width) == q.width && Int(s.height) == q.height
                && CMFormatDescriptionGetMediaSubType(f.formatDescription) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
                && f.videoSupportedFrameRateRanges.contains { $0.maxFrameRate >= Double(q.fps) && $0.minFrameRate <= Double(q.fps) }
        }
        // Le meilleur capteur d'abord : sans regroupement de pixels, et sans mode ralenti inutile.
        return ok.min { a, b in
            if a.isVideoBinned != b.isVideoBinned { return !a.isVideoBinned }
            let m = { (f: AVCaptureDevice.Format) in f.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 0 }
            return m(a) < m(b)
        }
    }

    static func qualities(_ d: AVCaptureDevice) -> [Quality] {
        [720, 1080, 1440, 2160].flatMap { h in [24, 25, 30, 50, 60].map { Quality(height: h, fps: $0) } }
            .filter { format(d, $0) != nil }
    }

    /// La qualité possible la plus proche, sans dépasser la demande si on peut.
    static func nearest(_ d: AVCaptureDevice, _ q: Quality) -> Quality {
        let all = qualities(d)
        let heights = Set(all.map(\.height)).sorted()
        guard let first = heights.first else { return q }
        let h = heights.last { $0 <= q.height } ?? first
        let rates = all.filter { $0.height == h }.map(\.fps).sorted()
        return Quality(height: h, fps: rates.last { $0 <= q.fps } ?? rates[0])
    }

    func configure(device d: AVCaptureDevice, quality q: Quality, hevc: Bool, mbps: Int, mic: Bool) {
        queue.async { [self] in
            self.hevc = hevc
            self.mbps = mbps
            quality = Camera.nearest(d, q)
            session.beginConfiguration()
            session.sessionPreset = .inputPriority
            if device != d {
                session.inputs.compactMap { $0 as? AVCaptureDeviceInput }.filter { $0.device.hasMediaType(.video) }
                    .forEach(session.removeInput)
                guard let input = try? AVCaptureDeviceInput(device: d), session.canAddInput(input) else {
                    session.commitConfiguration()
                    device = nil
                    onError?("Cette caméra ne peut pas être ouverte.")
                    return
                }
                session.addInput(input)
                device = d
            }
            if !session.outputs.contains(video), session.canAddOutput(video) { session.addOutput(video) }
            setMic(mic)
            if let f = Camera.format(d, quality), (try? d.lockForConfiguration()) != nil {
                d.activeFormat = f
                let t = CMTime(value: 1, timescale: CMTimeScale(quality.fps))
                d.activeVideoMinFrameDuration = t
                d.activeVideoMaxFrameDuration = t
                d.unlockForConfiguration()
            }
            if let c = video.connection(with: .video) {
                // L'image reste dans le sens « paysage » ; la rotation est indiquée à OBS.
                if c.isVideoOrientationSupported { c.videoOrientation = .landscapeRight }
                if c.isVideoMirroringSupported {
                    c.automaticallyAdjustsVideoMirroring = false
                    c.isVideoMirrored = false
                }
                if c.isVideoStabilizationSupported { c.preferredVideoStabilizationMode = .off }
            }
            session.commitConfiguration()
            server.setRate(quality.fps)
            rebuildEncoder()
            if !session.isRunning { session.startRunning() }
        }
    }

    private func setMic(_ on: Bool) {
        if on, micInput == nil, AVCaptureDevice.authorizationStatus(for: .audio) == .authorized,
           let d = AVCaptureDevice.default(for: .audio), let i = try? AVCaptureDeviceInput(device: d), session.canAddInput(i) {
            session.addInput(i)
            micInput = i
            if !session.outputs.contains(audio), session.canAddOutput(audio) { session.addOutput(audio) }
        } else if !on, let i = micInput {
            session.removeInput(i)
            session.removeOutput(audio)
            micInput = nil
        }
    }

    func stop() {
        queue.async { [self] in
            encoder?.stop()
            encoder = nil
            if session.isRunning { session.stopRunning() }
        }
    }

    @objc private func resume() {
        queue.asyncAfter(deadline: .now() + 0.3) { [self] in
            if device != nil, !session.isRunning, UIApplicationState.isActive { session.startRunning() }
        }
    }

    // MARK: Flux

    func setStreaming(_ on: Bool) {
        queue.async { [self] in
            streaming = on
            rebuildEncoder()
        }
    }

    private var bitrate: Int {
        if mbps > 0 { return mbps * 1_000_000 }
        var m = quality.height >= 2160 ? 45.0 : quality.height >= 1440 ? 26 : quality.height >= 1080 ? 16 : 8
        if quality.fps > 30 { m *= 1.5 }
        if hevc { m *= 0.65 }
        return Int(m * 1_000_000)
    }

    private func rebuildEncoder() {
        encoder?.stop()
        encoder = nil
        guard streaming else { return }
        encoder = Encoder(width: quality.width, height: quality.height, fps: quality.fps, hevc: hevc, bitrate: bitrate)
        guard encoder != nil else {
            onError?("L'encodeur vidéo refuse ce réglage. Choisis une qualité plus basse.")
            return
        }
        sendFormat()
        encoder?.onFrame = { [server] data, key, pts in server.send(video: data, key: key, pts: pts) }
    }

    private func sendFormat() {
        server.send(format: ["codec": hevc ? "hevc" : "h264", "width": quality.width, "height": quality.height,
                             "fps": quality.fps, "rotation": rotation, "audioRate": audioRate, "audioChannels": audioChannels])
    }

    func requestKeyframe() { queue.async { self.encoder?.requestKeyframe() } }

    func slowDown() {
        queue.async {
            self.encoder?.slowDown()
            self.encoder?.requestKeyframe()
        }
    }

    func setOrientation(_ o: UIInterfaceOrientation) {
        queue.async { [self] in
            let front = device?.position == .front
            let r: Int
            switch o {
            case .landscapeLeft: r = 180
            case .portrait: r = front ? 270 : 90
            case .portraitUpsideDown: r = front ? 90 : 270
            default: r = 0
            }
            if r != rotation {
                rotation = r
                if encoder != nil { sendFormat() }
            }
        }
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sample: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard streaming else { return }
        if output === video {
            guard let image = CMSampleBufferGetImageBuffer(sample) else { return }
            encoder?.encode(image, pts: CMSampleBufferGetPresentationTimeStamp(sample))
        } else {
            sendAudio(sample)
        }
    }

    private func sendAudio(_ sample: CMSampleBuffer) {
        guard let f = CMSampleBufferGetFormatDescription(sample),
              let d = CMAudioFormatDescriptionGetStreamBasicDescription(f)?.pointee,
              d.mFormatID == kAudioFormatLinearPCM, let block = CMSampleBufferGetDataBuffer(sample) else { return }
        let channels = Int(d.mChannelsPerFrame), rate = Int(d.mSampleRate)
        // iOS livre du PCM 16 bits entrelacé ; tout autre format est ignoré plutôt que mal lu.
        guard d.mBitsPerChannel == 16, d.mFormatFlags & kAudioFormatFlagIsFloat == 0, channels == 1 || channels == 2 else { return }
        if rate != audioRate || channels != audioChannels {
            audioRate = rate
            audioChannels = channels
            sendFormat()
        }
        let n = CMBlockBufferGetDataLength(block)
        var data = Data(count: n)
        let r = data.withUnsafeMutableBytes { p -> OSStatus in
            guard let base = p.baseAddress else { return -1 }
            return CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: n, destination: base)
        }
        if r == noErr { server.send(audio: data, pts: microseconds(CMSampleBufferGetPresentationTimeStamp(sample))) }
    }

    // MARK: Réglages à chaud

    func apply(zoom: CGFloat, exposure: Float, lockExposure: Bool, torch: Bool) {
        with { d in
            d.videoZoomFactor = min(max(zoom, d.minAvailableVideoZoomFactor), d.maxAvailableVideoZoomFactor)
            let mode: AVCaptureDevice.ExposureMode = lockExposure ? .locked : .continuousAutoExposure
            if d.exposureMode != mode, d.isExposureModeSupported(mode) { d.exposureMode = mode }
            let wb: AVCaptureDevice.WhiteBalanceMode = lockExposure ? .locked : .continuousAutoWhiteBalance
            if d.whiteBalanceMode != wb, d.isWhiteBalanceModeSupported(wb) { d.whiteBalanceMode = wb }
            if !lockExposure {
                d.setExposureTargetBias(min(max(exposure, d.minExposureTargetBias), d.maxExposureTargetBias), completionHandler: nil)
            }
            if d.hasTorch, d.isTorchAvailable, (d.torchMode == .on) != torch { d.torchMode = torch ? .on : .off }
        }
    }

    /// Fait le point à cet endroit puis y reste.
    func focus(at p: CGPoint) {
        with { d in
            if d.isFocusPointOfInterestSupported { d.focusPointOfInterest = p }
            if d.isFocusModeSupported(.autoFocus) { d.focusMode = .autoFocus }
            if d.isExposurePointOfInterestSupported, d.exposureMode != .locked {
                d.exposurePointOfInterest = p
                d.exposureMode = .continuousAutoExposure
            }
        }
    }

    func autofocus() {
        with { d in
            let c = CGPoint(x: 0.5, y: 0.5)
            if d.isFocusPointOfInterestSupported { d.focusPointOfInterest = c }
            if d.isFocusModeSupported(.continuousAutoFocus) { d.focusMode = .continuousAutoFocus }
            if d.isExposurePointOfInterestSupported, d.exposureMode != .locked {
                d.exposurePointOfInterest = c
                d.exposureMode = .continuousAutoExposure
            }
        }
    }

    private func with(_ change: @escaping (AVCaptureDevice) -> Void) {
        queue.async { [self] in
            guard let d = device, (try? d.lockForConfiguration()) != nil else { return }
            change(d)
            d.unlockForConfiguration()
        }
    }
}

/// État de l'app, lisible depuis n'importe quelle file.
enum UIApplicationState {
    private static let lock = NSLock()
    private static var active = false
    static var isActive: Bool {
        get { lock.lock(); defer { lock.unlock() }; return active }
        set { lock.lock(); active = newValue; lock.unlock() }
    }
}
