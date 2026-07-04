import Foundation

/// Wire format: [seq: UInt32 BE][sentAtNanos: UInt64 BE][payload zeros]
public struct Chunk {
    public static let headerSize = 12
    public let seq: UInt32
    public let sentAtNanos: UInt64
    public let payloadSize: Int

    public init(seq: UInt32, sentAtNanos: UInt64, payloadSize: Int) {
        self.seq = seq; self.sentAtNanos = sentAtNanos; self.payloadSize = payloadSize
    }

    public func encoded() -> Data {
        var d = Data(capacity: Self.headerSize + payloadSize)
        withUnsafeBytes(of: seq.bigEndian) { d.append(contentsOf: $0) }
        withUnsafeBytes(of: sentAtNanos.bigEndian) { d.append(contentsOf: $0) }
        d.append(Data(count: payloadSize))
        return d
    }

    public static func decode(_ data: Data) -> Chunk? {
        guard data.count >= headerSize else { return nil }
        let seq = UInt32(bigEndian: data.withUnsafeBytes { $0.loadUnaligned(fromByteOffset: 0, as: UInt32.self) })
        let sent = UInt64(bigEndian: data.withUnsafeBytes { $0.loadUnaligned(fromByteOffset: 4, as: UInt64.self) })
        return Chunk(seq: seq, sentAtNanos: sent, payloadSize: data.count - headerSize)
    }
}
