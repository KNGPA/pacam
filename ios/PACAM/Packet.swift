import Foundation

/// Paquets du protocole PACAM (voir docs/PROTOCOLE.md).
enum PacketType: UInt8 {
    case hello = 1, format = 2, video = 3, audio = 4, pong = 6
    case clientHello = 16, command = 17, keyframe = 18, ping = 19
}

func makePacket(_ type: PacketType, key: Bool = false, pts: Int64 = 0, body: Data = Data()) -> Data {
    var d = Data(capacity: 16 + body.count)
    d.append(contentsOf: [0x50, 0x43, type.rawValue, key ? 1 : 0])
    withUnsafeBytes(of: UInt32(body.count).bigEndian) { d.append(contentsOf: $0) }
    withUnsafeBytes(of: UInt64(bitPattern: pts).bigEndian) { d.append(contentsOf: $0) }
    d.append(body)
    return d
}

func makePacket(_ type: PacketType, json: [String: Any]) -> Data {
    makePacket(type, body: (try? JSONSerialization.data(withJSONObject: json)) ?? Data())
}
