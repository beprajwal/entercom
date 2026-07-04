import Foundation

/// CTRL characteristic payload: test-run parameters, written by the sender before a run.
public struct RunConfig: Equatable, Sendable {
    public static let encodedSize = 12
    public let chunkSize: Int
    public let count: Int
    public let gapMillis: Int

    public init(chunkSize: Int, count: Int, gapMillis: Int) {
        self.chunkSize = chunkSize; self.count = count; self.gapMillis = gapMillis
    }

    public func encoded() -> Data {
        var d = Data(capacity: Self.encodedSize)
        for v in [chunkSize, count, gapMillis] {
            withUnsafeBytes(of: UInt32(v).bigEndian) { d.append(contentsOf: $0) }
        }
        return d
    }

    public static func decode(_ data: Data) -> RunConfig? {
        guard data.count >= encodedSize else { return nil }
        func u32(_ o: Int) -> Int {
            Int(UInt32(bigEndian: data.withUnsafeBytes { $0.loadUnaligned(fromByteOffset: o, as: UInt32.self) }))
        }
        return RunConfig(chunkSize: u32(0), count: u32(4), gapMillis: u32(8))
    }
}
