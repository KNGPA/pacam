import Foundation
import Network
import UIKit

protocol ServerDelegate: AnyObject {
    // Tous appelés sur la file du serveur
    func serverIsApproved(_ id: String) -> Bool
    func serverAsksApproval(_ client: Server.Client)
    func serverReady(_ client: Server.Client)
    func serverGone()
    func serverCommand(_ json: [String: Any])
    func serverWantsKeyframe()
    func serverCongested()
    func serverFailed(_ message: String)
}

/// Attend OBS sur le port 5757. Un seul OBS à la fois.
final class Server {
    static let port: NWEndpoint.Port = 5757
    static let proto = 1

    let queue = DispatchQueue(label: "pacam.serveur", qos: .userInteractive)
    weak var delegate: ServerDelegate?
    private var listener: NWListener?
    private var active: Client?
    private var clients: [ObjectIdentifier: Client] = [:]
    private var maxQueued = 12

    final class Client {
        let connection: NWConnection
        fileprivate(set) var id = ""
        fileprivate(set) var source = ""
        fileprivate(set) var name = "OBS"
        fileprivate(set) var cable = false
        fileprivate var greeted = false
        fileprivate var ready = false
        fileprivate var closed = false
        fileprivate var waitKey = true
        fileprivate var videoQueued = 0
        fileprivate var audioQueued = 0
        fileprivate var lastRx = DispatchTime.now()
        init(_ c: NWConnection) { connection = c }
    }

    func start() {
        queue.async { [self] in
            guard listener == nil else { return }
            let tcp = NWProtocolTCP.Options()
            tcp.noDelay = true
            let params = NWParameters(tls: nil, tcp: tcp)
            params.allowLocalEndpointReuse = true
            guard let l = try? NWListener(using: params, on: Server.port) else {
                delegate?.serverFailed("Le port \(Server.port) est occupé. Ferme PACAM et rouvre-le.")
                return
            }
            listener = l
            l.newConnectionHandler = { [weak self] c in self?.accept(c) }
            l.stateUpdateHandler = { [weak self, weak l] state in
                guard let self = self, case .failed = state, self.listener === l else { return }
                self.listener?.cancel()
                self.listener = nil
                self.queue.asyncAfter(deadline: .now() + 1) { self.start() }
            }
            l.start(queue: queue)
        }
    }

    func stop() {
        queue.async { [self] in
            listener?.cancel()
            listener = nil
            clients.values.forEach(close)
        }
    }

    func setRate(_ fps: Int) {
        queue.async { [self] in maxQueued = max(8, fps * 2 / 5) } // 0,4 s de retard au plus
    }

    private func accept(_ connection: NWConnection) {
        let c = Client(connection)
        clients[ObjectIdentifier(c)] = c
        connection.stateUpdateHandler = { [weak self, weak c] state in
            guard let self = self, let c = c else { return }
            switch state {
            case .failed, .cancelled: self.close(c)
            default: break
            }
        }
        connection.start(queue: queue)
        receive(c)
        watch(c)
    }

    /// OBS envoie un signe de vie par seconde ; sans nouvelles pendant 5 s, on libère la place.
    private func watch(_ c: Client) {
        queue.asyncAfter(deadline: .now() + 1) { [weak self, weak c] in
            guard let self = self, let c = c, !c.closed else { return }
            if DispatchTime.now().uptimeNanoseconds &- c.lastRx.uptimeNanoseconds > 5_000_000_000 {
                self.close(c)
            } else {
                self.watch(c)
            }
        }
    }

    private func receive(_ c: Client) {
        c.connection.receive(minimumIncompleteLength: 16, maximumLength: 16) { [weak self] head, _, _, error in
            guard let self = self, !c.closed else { return }
            guard error == nil, let head = head, head.count == 16 else { return self.close(c) }
            let h = [UInt8](head)
            let n = Int(h[4]) << 24 | Int(h[5]) << 16 | Int(h[6]) << 8 | Int(h[7])
            guard h[0] == 0x50, h[1] == 0x43, n <= 65536 else { return self.close(c) }
            c.lastRx = .now()
            if n == 0 { return self.handle(c, h[2], Data()) }
            c.connection.receive(minimumIncompleteLength: n, maximumLength: n) { [weak self] body, _, _, error in
                guard let self = self, !c.closed else { return }
                guard error == nil, let body = body, body.count == n else { return self.close(c) }
                self.handle(c, h[2], body)
            }
        }
    }

    private func handle(_ c: Client, _ type: UInt8, _ body: Data) {
        let json = { (try? JSONSerialization.jsonObject(with: body)) as? [String: Any] ?? [:] }
        if !c.greeted {
            let o = json()
            guard type == PacketType.clientHello.rawValue, o["app"] as? String == "PACAM" else { return close(c) }
            c.greeted = true
            greet(c, o)
        } else {
            switch PacketType(rawValue: type) {
            case .ping: raw(c, makePacket(.pong))
            case .keyframe: if c.ready { delegate?.serverWantsKeyframe() }
            case .command: if c.ready { delegate?.serverCommand(json()) }
            default: break
            }
        }
        if !c.closed { receive(c) }
    }

    private func greet(_ c: Client, _ o: [String: Any]) {
        c.id = o["id"] as? String ?? ""
        c.source = o["source"] as? String ?? ""
        c.name = String((o["name"] as? String ?? "OBS").prefix(40))
        if case let .hostPort(host, _) = c.connection.currentPath?.remoteEndpoint ?? c.connection.endpoint {
            switch host {
            case .ipv4(let a): c.cable = a.isLoopback
            case .ipv6(let a): c.cable = a.isLoopback || (a.asIPv4?.isLoopback ?? false)
            default: break
            }
        }
        if let old = active {
            guard old.source == c.source else {
                hello(c, "busy")
                return closeSoon(c)
            }
            active = nil
            close(old)
        }
        active = c
        if c.cable || delegate?.serverIsApproved(c.id) == true {
            approve(c)
        } else {
            hello(c, "waiting")
            delegate?.serverAsksApproval(c)
        }
    }

    func approve(_ c: Client) {
        queue.async { [self] in
            guard !c.closed, active === c, !c.ready else { return }
            c.ready = true
            hello(c, "ok")
            delegate?.serverReady(c)
        }
    }

    func refuse(_ c: Client) {
        queue.async { [self] in
            hello(c, "refused")
            closeSoon(c)
        }
    }

    private func hello(_ c: Client, _ state: String) {
        raw(c, makePacket(.hello, json: ["app": "PACAM", "proto": Server.proto, "platform": "ios",
                                         "name": UIDevice.current.name, "state": state]))
    }

    private func closeSoon(_ c: Client) {
        queue.asyncAfter(deadline: .now() + 0.5) { [weak self] in self?.close(c) }
    }

    private func close(_ c: Client) {
        guard !c.closed else { return }
        c.closed = true
        c.connection.cancel()
        clients[ObjectIdentifier(c)] = nil
        if active === c {
            active = nil
            delegate?.serverGone()
        }
    }

    private func raw(_ c: Client, _ d: Data, done: (() -> Void)? = nil) {
        c.connection.send(content: d, completion: .contentProcessed { [weak self] error in
            done?()
            if error != nil { self?.close(c) }
        })
    }

    // MARK: Envoi du flux

    func send(format: [String: Any]) {
        queue.async { [self] in
            if let c = active, c.ready { raw(c, makePacket(.format, json: format)) }
        }
    }

    func send(video: Data, key: Bool, pts: Int64) {
        queue.async { [self] in
            guard let c = active, c.ready else { return }
            if c.videoQueued >= maxQueued && !c.waitKey {
                // La liaison ne suit pas : on saute jusqu'à la prochaine image clé.
                c.waitKey = true
                delegate?.serverCongested()
            }
            if c.waitKey {
                guard key, c.videoQueued < maxQueued / 2 else {
                    if key { delegate?.serverWantsKeyframe() }
                    return
                }
                c.waitKey = false
            }
            c.videoQueued += 1
            raw(c, makePacket(.video, key: key, pts: pts, body: video)) { c.videoQueued -= 1 }
        }
    }

    func send(audio: Data, pts: Int64) {
        queue.async { [self] in
            guard let c = active, c.ready, c.audioQueued < 200 else { return }
            c.audioQueued += 1
            raw(c, makePacket(.audio, pts: pts, body: audio)) { c.audioQueued -= 1 }
        }
    }
}
