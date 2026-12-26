import AVFoundation
import SwiftUI

final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication,
                     supportedInterfaceOrientationsFor window: UIWindow?) -> UIInterfaceOrientationMask { Orientation.mask }
}

/// Orientation de l'écran, et son blocage.
enum Orientation {
    static var mask: UIInterfaceOrientationMask = .all

    static var scene: UIWindowScene? { UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first }
    static var current: UIInterfaceOrientation { scene?.interfaceOrientation ?? .portrait }

    static func lock(_ on: Bool) {
        if on {
            switch current {
            case .landscapeLeft: mask = .landscapeLeft
            case .landscapeRight: mask = .landscapeRight
            case .portraitUpsideDown: mask = .portraitUpsideDown
            default: mask = .portrait
            }
        } else {
            mask = .all
        }
        if #available(iOS 16.0, *) {
            scene?.windows.first?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
        }
    }
}

@main
struct PacamApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = Model()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            MainView(model: model)
                .statusBar(hidden: true)
                .preferredColorScheme(.dark)
        }
        .onChange(of: phase) { p in
            if p == .active { model.start() }
            if p == .background { model.stop() }
        }
    }
}

final class PreviewView: UIView {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
    var preview: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
    var onTap: ((CGPoint) -> Void)?
    var onOrientation: ((UIInterfaceOrientation) -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        preview.videoGravity = .resizeAspect
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tap)))
        UIDevice.current.beginGeneratingDeviceOrientationNotifications()
        NotificationCenter.default.addObserver(self, selector: #selector(turned),
                                               name: UIDevice.orientationDidChangeNotification, object: nil)
    }

    required init?(coder: NSCoder) { fatalError() }

    @objc private func tap(_ g: UITapGestureRecognizer) {
        onTap?(preview.captureDevicePointConverted(fromLayerPoint: g.location(in: self)))
    }

    // L'interface tourne juste après le téléphone ; un demi-tour ne change pas la taille de la vue.
    @objc private func turned() {
        for t in [0.1, 0.5] { DispatchQueue.main.asyncAfter(deadline: .now() + t) { [weak self] in self?.align() } }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        align()
    }

    func align() {
        guard let o = window?.windowScene?.interfaceOrientation else { return }
        if let c = preview.connection, c.isVideoOrientationSupported {
            switch o {
            case .landscapeLeft: c.videoOrientation = .landscapeLeft
            case .landscapeRight: c.videoOrientation = .landscapeRight
            case .portraitUpsideDown: c.videoOrientation = .portraitUpsideDown
            default: c.videoOrientation = .portrait
            }
        }
        onOrientation?(o)
    }
}

struct Preview: UIViewRepresentable {
    @ObservedObject var model: Model

    func makeUIView(context: Context) -> PreviewView {
        let v = PreviewView()
        v.preview.session = model.camera.session
        v.onTap = { [weak model] in model?.focus(at: $0) }
        v.onOrientation = { [weak model] in model?.camera.setOrientation($0) }
        return v
    }

    func updateUIView(_ v: PreviewView, context: Context) { v.align() }
}
