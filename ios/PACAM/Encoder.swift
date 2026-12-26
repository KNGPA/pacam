import CoreMedia
import Foundation
import VideoToolbox

/// Encodeur matériel H.264 / HEVC, sortie Annex B. À utiliser depuis une seule file.
final class Encoder {
    let width: Int, height: Int, fps: Int, hevc: Bool
    var onFrame: ((Data, Bool, Int64) -> Void)?
    private var session: VTCompressionSession?
    private let full: Int
    private var current: Int
    private var forceKey = true
    private var lastSlow = Date.distantPast

    init?(width: Int, height: Int, fps: Int, hevc: Bool, bitrate: Int) {
        self.width = width
        self.height = height
        self.fps = fps
        self.hevc = hevc
        full = bitrate
        current = bitrate
        var s: VTCompressionSession?
        let r = VTCompressionSessionCreate(
            allocator: nil, width: Int32(width), height: Int32(height),
            codecType: hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264,
            encoderSpecification: nil, imageBufferAttributes: nil, compressedDataAllocator: nil,
            outputCallback: nil, refcon: nil, compressionSessionOut: &s)
        guard r == noErr, let s = s else { return nil }
        session = s
        set(kVTCompressionPropertyKey_RealTime, kCFBooleanTrue)
        set(kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse)
        set(kVTCompressionPropertyKey_ProfileLevel, hevc ? kVTProfileLevel_HEVC_Main_AutoLevel
            : kVTProfileLevel_H264_High_AutoLevel)
        set(kVTCompressionPropertyKey_ExpectedFrameRate, fps as CFNumber)
        set(kVTCompressionPropertyKey_MaxKeyFrameInterval, (fps * 2) as CFNumber)
        set(kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, 2 as CFNumber)
        set(kVTCompressionPropertyKey_ColorPrimaries, kCMFormatDescriptionColorPrimaries_ITU_R_709_2)
        set(kVTCompressionPropertyKey_TransferFunction, kCMFormatDescriptionTransferFunction_ITU_R_709_2)
        set(kVTCompressionPropertyKey_YCbCrMatrix, kCMFormatDescriptionYCbCrMatrix_ITU_R_709_2)
        applyBitrate()
        VTCompressionSessionPrepareToEncodeFrames(s)
    }

    deinit { stop() }

    func stop() {
        guard let s = session else { return }
        session = nil
        VTCompressionSessionInvalidate(s)
    }

    private func set(_ key: CFString, _ value: CFTypeRef?) {
        if let s = session { VTSessionSetProperty(s, key: key, value: value) }
    }

    private func applyBitrate() {
        set(kVTCompressionPropertyKey_AverageBitRate, current as CFNumber)
        // Pas plus d'une fois et demie le débit moyen sur une seconde
        set(kVTCompressionPropertyKey_DataRateLimits, [current * 3 / 16, 1] as CFArray)
    }

    func requestKeyframe() { forceKey = true }

    /// Baisse le débit quand la liaison ne suit pas.
    func slowDown() {
        current = max(full / 5, current * 7 / 10)
        lastSlow = Date()
        applyBitrate()
    }

    func encode(_ image: CVImageBuffer, pts: CMTime) {
        guard let s = session else { return }
        if current < full, Date().timeIntervalSince(lastSlow) > 6 {
            current = min(full, current + full / 8)
            lastSlow = Date()
            applyBitrate()
        }
        var props: CFDictionary?
        if forceKey {
            forceKey = false
            props = [kVTEncodeFrameOptionKey_ForceKeyFrame: kCFBooleanTrue!] as CFDictionary
        }
        let hevc = self.hevc
        let deliver = onFrame
        VTCompressionSessionEncodeFrame(s, imageBuffer: image, presentationTimeStamp: pts,
                                        duration: .invalid, frameProperties: props, infoFlagsOut: nil) { status, _, sample in
            guard status == noErr, let sample = sample, CMSampleBufferDataIsReady(sample),
                  let (data, key) = Encoder.annexB(sample, hevc: hevc) else { return }
            deliver?(data, key, microseconds(CMSampleBufferGetPresentationTimeStamp(sample)))
        }
    }

    private static let startCode = Data([0, 0, 0, 1])

    private static func annexB(_ sample: CMSampleBuffer, hevc: Bool) -> (Data, Bool)? {
        guard let block = CMSampleBufferGetDataBuffer(sample) else { return nil }
        let length = CMBlockBufferGetDataLength(block)
        var raw = Data(count: length)
        let status = raw.withUnsafeMutableBytes { p -> OSStatus in
            guard let base = p.baseAddress else { return -1 }
            return CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: length, destination: base)
        }
        guard status == noErr else { return nil }

        let info = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]]
        let key = !(info?.first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false)

        var out = Data(capacity: length + 256)
        if key, let format = CMSampleBufferGetFormatDescription(sample) {
            var count = 0
            parameterSet(format, 0, hevc, count: &count)
            for i in 0..<count {
                if let set = parameterSet(format, i, hevc, count: &count) {
                    out.append(startCode)
                    out.append(set)
                }
            }
        }
        // Chaque unité est précédée de sa taille sur 4 octets : on la remplace par le code de départ.
        var at = 0
        while at + 4 <= length {
            let n = Int(raw[at]) << 24 | Int(raw[at + 1]) << 16 | Int(raw[at + 2]) << 8 | Int(raw[at + 3])
            at += 4
            guard n > 0, at + n <= length else { break }
            out.append(startCode)
            out.append(raw.subdata(in: at..<(at + n)))
            at += n
        }
        return (out, key)
    }

    @discardableResult
    private static func parameterSet(_ f: CMFormatDescription, _ i: Int, _ hevc: Bool, count: inout Int) -> Data? {
        var p: UnsafePointer<UInt8>?
        var size = 0
        let r = hevc
            ? CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(f, parameterSetIndex: i, parameterSetPointerOut: &p,
                                                                 parameterSetSizeOut: &size, parameterSetCountOut: &count,
                                                                 nalUnitHeaderLengthOut: nil)
            : CMVideoFormatDescriptionGetH264ParameterSetAtIndex(f, parameterSetIndex: i, parameterSetPointerOut: &p,
                                                                 parameterSetSizeOut: &size, parameterSetCountOut: &count,
                                                                 nalUnitHeaderLengthOut: nil)
        guard r == noErr, let base = p else { return nil }
        return Data(bytes: base, count: size)
    }
}

func microseconds(_ t: CMTime) -> Int64 {
    CMTimeConvertScale(t, timescale: 1_000_000, method: .default).value
}
