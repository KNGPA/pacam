import AVFoundation
import SwiftUI

/// Relie l'interface, la caméra et OBS. Les propriétés publiées ne changent que sur le fil principal.
final class Model: ObservableObject, ServerDelegate {
    @Published var peer: (name: String, cable: Bool)?
    @Published var approval: Server.Client?
    @Published var message: String?
    @Published var addresses: [String] = []
    @Published var devices: [AVCaptureDevice] = []
    @Published var device: AVCaptureDevice?
    @Published var qualities: [Quality] = []
    @Published var quality = Quality(height: 1080, fps: 30)
    @Published var hevc: Bool
    @Published var mic: Bool
    @Published var zoom: CGFloat = 1
    @Published var exposure: Float = 0
    @Published var lockExposure = false
    @Published var focusLocked = false
    @Published var torch = false
    @Published var orientationLocked = false
    @Published var dark = false

    let server = Server()
    let camera: Camera
    private let store = UserDefaults.standard
    private var mbps: Int
    private var wanted: Quality
    private var brightness: CGFloat = 0.5
    private var running = false
    private var timer: Timer?

    init() {
        camera = Camera(server: server)
        hevc = store.bool(forKey: "hevc")
        mic = store.object(forKey: "mic") as? Bool ?? true
        mbps = store.integer(forKey: "mbps")
        wanted = Quality(height: store.object(forKey: "height") as? Int ?? 1080, fps: store.object(forKey: "fps") as? Int ?? 30)
        server.delegate = self
        camera.onError = { [weak self] m in DispatchQueue.main.async { self?.message = m } }
    }

    var maxZoom: CGFloat { min(device?.maxAvailableVideoZoomFactor ?? 1, 10) }

    func start() {
        guard !running else { return }
        running = true
        UIApplicationState.isActive = true
        UIApplication.shared.isIdleTimerDisabled = true
        AVCaptureDevice.requestAccess(for: .video) { ok in
            AVCaptureDevice.requestAccess(for: .audio) { _ in
                DispatchQueue.main.async { [self] in
                    guard running else { return }
                    guard ok else {
                        message = "PACAM a besoin de la caméra. Autorise-la dans Réglages > PACAM."
                        return
                    }
                    devices = Camera.devices()
                    let saved = store.string(forKey: "camera")
                    device = devices.first { $0.uniqueID == saved } ?? devices.first
                    guard device != nil else {
                        message = "Aucune caméra disponible."
                        return
                    }
                    server.start()
                    reconfigure()
                }
            }
        }
        refreshAddresses()
        timer = Timer.scheduledTimer(withTimeInterval: 3, repeats: true) { [weak self] _ in self?.refreshAddresses() }
    }

    func stop() {
        guard running else { return }
        running = false
        UIApplicationState.isActive = false
        timer?.invalidate()
        wake()
        server.stop()
        camera.stop()
        UIApplication.shared.isIdleTimerDisabled = false
    }

    func reconfigure() {
        guard running, let d = device else { return }
        qualities = Camera.qualities(d)
        quality = Camera.nearest(d, wanted)
        camera.configure(device: d, quality: quality, hevc: hevc, mbps: mbps, mic: mic)
        camera.setOrientation(Orientation.current)
        push()
    }

    private func save() {
        store.set(wanted.height, forKey: "height")
        store.set(wanted.fps, forKey: "fps")
        store.set(mbps, forKey: "mbps")
        store.set(hevc, forKey: "hevc")
        store.set(mic, forKey: "mic")
        store.set(device?.uniqueID, forKey: "camera")
    }

    // MARK: Gestes

    func push() { camera.apply(zoom: zoom, exposure: exposure, lockExposure: lockExposure, torch: torch) }

    func choose(_ d: AVCaptureDevice) {
        device = d
        zoom = 1
        exposure = 0
        lockExposure = false
        focusLocked = false
        if !d.hasTorch { torch = false }
        save()
        reconfigure()
        camera.autofocus()
    }

    func choose(_ q: Quality) {
        wanted = q
        save()
        reconfigure()
    }

    func toggleCodec() {
        hevc.toggle()
        save()
        reconfigure()
    }

    func toggleMic() {
        mic.toggle()
        if mic, AVCaptureDevice.authorizationStatus(for: .audio) == .denied {
            message = "Autorise le micro dans Réglages > PACAM."
        }
        save()
        reconfigure()
    }

    func focus(at p: CGPoint) {
        focusLocked = true
        camera.focus(at: p)
    }

    func autofocus() {
        focusLocked = false
        camera.autofocus()
    }

    func toggleOrientationLock() {
        orientationLocked.toggle()
        Orientation.lock(orientationLocked)
    }

    func sleep() {
        brightness = UIScreen.main.brightness
        UIScreen.main.brightness = 0
        dark = true
    }

    func wake() {
        guard dark else { return }
        UIScreen.main.brightness = brightness
        dark = false
    }

    func forgetPcs() {
        store.removeObject(forKey: "pcs")
        message = "Les ordinateurs autorisés ont été oubliés. PACAM redemandera ton accord."
    }

    func answer(_ ok: Bool) {
        guard let c = approval else { return }
        approval = nil
        if ok {
            if c.id.count >= 16 { store.set((store.stringArray(forKey: "pcs") ?? []) + [c.id], forKey: "pcs") }
            server.approve(c)
        } else {
            server.refuse(c)
        }
    }

    // MARK: Serveur

    func serverIsApproved(_ id: String) -> Bool {
        (UserDefaults.standard.stringArray(forKey: "pcs") ?? []).contains(id)
    }

    func serverAsksApproval(_ client: Server.Client) {
        DispatchQueue.main.async {
            self.wake()
            self.approval = client
        }
    }

    func serverReady(_ client: Server.Client) {
        camera.setStreaming(true)
        let info = (client.name, client.cable)
        DispatchQueue.main.async { self.peer = info }
    }

    func serverGone() {
        camera.setStreaming(false)
        DispatchQueue.main.async {
            self.peer = nil
            self.approval = nil
        }
    }

    func serverCommand(_ json: [String: Any]) {
        DispatchQueue.main.async { [self] in
            let q = Quality(height: json["height"] as? Int ?? wanted.height, fps: json["fps"] as? Int ?? wanted.fps)
            let rate = min(max(json["mbps"] as? Int ?? mbps, 0), 100)
            let h = (json["codec"] as? String).map { $0 == "hevc" } ?? hevc
            if let t = json["torch"] as? Bool, t != torch, device?.hasTorch == true {
                torch = t
                push()
            }
            if q != wanted || rate != mbps || h != hevc {
                wanted = q
                mbps = rate
                hevc = h
                save()
                reconfigure()
            }
        }
    }

    func serverWantsKeyframe() { camera.requestKeyframe() }
    func serverCongested() { camera.slowDown() }
    func serverFailed(_ m: String) { DispatchQueue.main.async { self.message = m } }

    // MARK: Adresses

    private func refreshAddresses() {
        var out: [String] = []
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0 else { return }
        defer { freeifaddrs(list) }
        var p = list
        while let i = p {
            p = i.pointee.ifa_next
            let name = String(cString: i.pointee.ifa_name)
            // en0 : Wi-Fi ; bridge100 : partage de connexion
            guard let a = i.pointee.ifa_addr, a.pointee.sa_family == UInt8(AF_INET),
                  name.hasPrefix("en") || name.hasPrefix("bridge") else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(a, socklen_t(a.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                let ip = String(cString: host)
                if !ip.hasPrefix("169.254.") { out.append(ip) }
            }
        }
        if out != addresses { addresses = out }
    }
}
