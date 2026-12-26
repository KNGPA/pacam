import AVFoundation
import SwiftUI

private let ink = Color(red: 0.957, green: 0.945, blue: 0.918)
private let amber = Color(red: 1, green: 0.69, blue: 0)
private let panel = Color(red: 0.063, green: 0.071, blue: 0.078).opacity(0.72)

struct MainView: View {
    @ObservedObject var model: Model

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            Preview(model: model).ignoresSafeArea()
            VStack(spacing: 0) {
                HStack {
                    status
                    Spacer()
                }
                .padding(12)
                Spacer()
                controls
            }
            if let m = model.message {
                Text(m)
                    .foregroundColor(ink)
                    .padding(18)
                    .frame(maxWidth: 420)
                    .background(Color(white: 0.08).opacity(0.95))
                    .cornerRadius(12)
                    .padding(20)
                    .onTapGesture { model.message = nil }
            }
            if model.dark {
                Color.black.ignoresSafeArea()
                    .overlay(Text("PACAM continue de filmer.\nTouche l'écran pour le rallumer.")
                        .multilineTextAlignment(.center)
                        .foregroundColor(Color(white: 0.3)))
                    .onTapGesture { model.wake() }
            }
        }
        .alert("Autoriser cet ordinateur ?", isPresented: Binding(get: { model.approval != nil }, set: { _ in })) {
            Button("Autoriser") { model.answer(true) }
            Button("Refuser", role: .cancel) { model.answer(false) }
        } message: {
            Text("« \(model.approval?.name ?? "") » veut utiliser la caméra et le micro de ce téléphone dans OBS.")
        }
    }

    private var status: some View {
        VStack(alignment: .leading, spacing: 2) {
            if let p = model.peer {
                Text("PACAM  filme pour \(p.name)\(p.cable ? " (câble)" : "")").bold().foregroundColor(amber)
            } else {
                Text("PACAM  en attente d'OBS").bold()
            }
            Text(model.addresses.isEmpty ? "Pas de Wi-Fi : utilise le câble"
                 : "Adresse : " + model.addresses.joined(separator: "  ou  "))
        }
        .font(.subheadline)
        .foregroundColor(ink)
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(panel)
        .cornerRadius(12)
    }

    private var controls: some View {
        VStack(spacing: 4) {
            row("Zoom", String(format: "%.1fx", model.zoom)) {
                // Échelle logarithmique : même geste, même effet à tout niveau de zoom
                Slider(value: Binding(get: { log(Double(model.zoom)) },
                                      set: { model.zoom = CGFloat(exp($0)); model.push() }),
                       in: 0...max(log(Double(model.maxZoom)), 0.01))
            }
            row("Lumière", String(format: "%+.1f", model.exposure)) {
                Slider(value: Binding(get: { model.exposure }, set: { model.exposure = $0; model.push() }), in: -3...3)
                    .disabled(model.lockExposure)
            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    Menu {
                        ForEach(model.devices, id: \.uniqueID) { d in
                            Button(Camera.label(d)) { model.choose(d) }
                        }
                    } label: { pill(model.device.map(Camera.label) ?? "Caméra") }
                    Menu {
                        ForEach(model.qualities) { q in
                            Button(q.label) { model.choose(q) }
                        }
                        Button(model.hevc ? "Passer en H.264" : "Passer en H.265") { model.toggleCodec() }
                    } label: { pill(model.quality.short) }
                    Button { model.autofocus() } label: {
                        pill(model.focusLocked ? "Netteté bloquée" : "Netteté auto", model.focusLocked)
                    }
                    Button { model.lockExposure.toggle(); model.push() } label: {
                        pill("Bloquer la lumière", model.lockExposure)
                    }
                    Button { model.toggleMic() } label: { pill(model.mic ? "Micro activé" : "Micro coupé", model.mic) }
                    if model.device?.hasTorch == true {
                        Button { model.torch.toggle(); model.push() } label: { pill("Lampe", model.torch) }
                    }
                    Button { model.toggleOrientationLock() } label: { pill("Bloquer la rotation", model.orientationLocked) }
                    Button { model.sleep() } label: { pill("Écran noir") }
                    Button { model.forgetPcs() } label: { pill("Oublier les PC") }
                }
            }
        }
        .tint(amber)
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(panel.ignoresSafeArea())
    }

    private func row<S: View>(_ name: String, _ value: String, @ViewBuilder _ slider: () -> S) -> some View {
        HStack {
            Text(name).frame(width: 70, alignment: .leading)
            slider()
            Text(value).monospacedDigit().frame(width: 52, alignment: .trailing)
        }
        .font(.subheadline)
        .foregroundColor(ink)
    }

    private func pill(_ s: String, _ on: Bool = false) -> some View {
        Text(s)
            .font(.subheadline)
            .foregroundColor(on ? Color(red: 0.09, green: 0.075, blue: 0.04) : ink)
            .padding(.horizontal, 16)
            .frame(height: 44)
            .background(on ? amber : Color(red: 0.14, green: 0.157, blue: 0.173))
            .cornerRadius(10)
    }
}
