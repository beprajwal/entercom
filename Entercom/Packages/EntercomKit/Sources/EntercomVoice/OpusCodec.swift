@preconcurrency import AVFoundation
import Foundation

/// Opus 16 kHz mono via Apple's built-in AudioToolbox codec (no third-party
/// dependency). Whole-clip encode/decode: PTT audio is collected while the
/// button is held and encoded once on release, so there is no streaming
/// state to carry between calls.
///
/// Packets are 20 ms (320 frames). Each Opus packet is variable-size, which
/// is why `VoiceClip` stores a length per packet.
public enum OpusCodec {
    public static let sampleRate: Double = 16_000
    public static let frameMs: UInt8 = 20
    public static let framesPerPacket: UInt32 = 320
    public static let defaultBitRate = 8_000

    public enum CodecError: Error, Equatable {
        case converterUnavailable
        case conversionFailed(String)
    }

    /// Float32, 16 kHz, mono, non-interleaved — the PCM shape on both sides.
    public static let pcmFormat = AVAudioFormat(
        commonFormat: .pcmFormatFloat32, sampleRate: sampleRate, channels: 1, interleaved: false
    )!

    static func opusFormat() -> AVAudioFormat {
        var desc = AudioStreamBasicDescription(
            mSampleRate: sampleRate, mFormatID: kAudioFormatOpus, mFormatFlags: 0,
            mBytesPerPacket: 0, mFramesPerPacket: framesPerPacket, mBytesPerFrame: 0,
            mChannelsPerFrame: 1, mBitsPerChannel: 0, mReserved: 0
        )
        return AVAudioFormat(streamDescription: &desc)!
    }

    /// Encodes mono 16 kHz samples into Opus packets.
    public static func encode(_ samples: [Float], bitRate: Int = defaultBitRate) throws -> [Data] {
        guard !samples.isEmpty else { return [] }
        let opus = opusFormat()
        guard let converter = AVAudioConverter(from: pcmFormat, to: opus) else {
            throw CodecError.converterUnavailable
        }
        converter.bitRate = bitRate

        let pcm = AVAudioPCMBuffer(pcmFormat: pcmFormat, frameCapacity: AVAudioFrameCount(samples.count))!
        pcm.frameLength = AVAudioFrameCount(samples.count)
        samples.withUnsafeBufferPointer { src in
            pcm.floatChannelData![0].update(from: src.baseAddress!, count: samples.count)
        }

        var packets: [Data] = []
        let feed = InputFeed(buffers: [pcm])
        while true {
            let out = AVAudioCompressedBuffer(
                format: opus, packetCapacity: 32, maximumPacketSize: converter.maximumOutputPacketSize
            )
            var error: NSError?
            let status = converter.convert(to: out, error: &error) { _, inputStatus in
                feed.next(inputStatus)
            }
            if status == .error {
                throw CodecError.conversionFailed(error?.localizedDescription ?? "encode")
            }
            packets.append(contentsOf: split(out))
            if status == .endOfStream { break }
        }
        return packets
    }

    /// Decodes Opus packets back to mono 16 kHz samples.
    public static func decode(_ packets: [Data]) throws -> [Float] {
        guard !packets.isEmpty else { return [] }
        let opus = opusFormat()
        guard let converter = AVAudioConverter(from: opus, to: pcmFormat) else {
            throw CodecError.converterUnavailable
        }

        var samples: [Float] = []
        let feed = InputFeed(buffers: packets.map { compressedBuffer($0, format: opus) })
        while true {
            let out = AVAudioPCMBuffer(pcmFormat: pcmFormat, frameCapacity: 4_096)!
            var error: NSError?
            let status = converter.convert(to: out, error: &error) { _, inputStatus in
                feed.next(inputStatus)
            }
            if status == .error {
                throw CodecError.conversionFailed(error?.localizedDescription ?? "decode")
            }
            if out.frameLength > 0 {
                samples.append(contentsOf: UnsafeBufferPointer(
                    start: out.floatChannelData![0], count: Int(out.frameLength)
                ))
            }
            if status == .endOfStream || (out.frameLength == 0 && feed.isDrained) { break }
        }
        return samples
    }

    /// Splits a multi-packet compressed buffer into one `Data` per packet.
    private static func split(_ buffer: AVAudioCompressedBuffer) -> [Data] {
        guard buffer.packetCount > 0, let descs = buffer.packetDescriptions else { return [] }
        let base = buffer.data.assumingMemoryBound(to: UInt8.self)
        return (0..<Int(buffer.packetCount)).map { i in
            let d = descs[i]
            return Data(bytes: base + Int(d.mStartOffset), count: Int(d.mDataByteSize))
        }
    }

    private static func compressedBuffer(_ packet: Data, format: AVAudioFormat) -> AVAudioCompressedBuffer {
        let buffer = AVAudioCompressedBuffer(format: format, packetCapacity: 1, maximumPacketSize: max(packet.count, 1))
        packet.withUnsafeBytes { raw in
            if let src = raw.baseAddress {
                buffer.data.copyMemory(from: src, byteCount: packet.count)
            }
        }
        buffer.byteLength = UInt32(packet.count)
        buffer.packetCount = 1
        buffer.packetDescriptions![0] = AudioStreamPacketDescription(
            mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(packet.count)
        )
        return buffer
    }
}

/// Hands a fixed list of buffers to `AVAudioConverter`'s input block one at
/// a time, then reports end-of-stream. The converter calls the block
/// synchronously inside `convert(to:error:withInputFrom:)`, on the calling
/// thread, so this is never touched concurrently — `@unchecked Sendable`
/// only satisfies the block's `@Sendable` signature.
private final class InputFeed: @unchecked Sendable {
    private let buffers: [AVAudioBuffer]
    private var index = 0

    init(buffers: [AVAudioBuffer]) { self.buffers = buffers }

    var isDrained: Bool { index >= buffers.count }

    func next(_ status: UnsafeMutablePointer<AVAudioConverterInputStatus>) -> AVAudioBuffer? {
        guard index < buffers.count else {
            status.pointee = .endOfStream
            return nil
        }
        status.pointee = .haveData
        defer { index += 1 }
        return buffers[index]
    }
}
