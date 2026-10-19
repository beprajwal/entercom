import Foundation

/// BLE-internal framing. One envelope ("frame") is split into GATT-sized
/// chunks, each prefixed with a 6-byte header:
/// `frameKey`(2) · `index`(2) · `count`(2), big-endian.
/// Core never sees chunks — only whole reassembled frames.
enum Chunker {
    static let headerSize = 6

    /// Splits `frame` into chunks no longer than `maxChunkBytes` (header
    /// included). An empty frame still produces one header-only chunk.
    static func split(_ frame: Data, frameKey: UInt16, maxChunkBytes: Int) -> [Data] {
        precondition(maxChunkBytes > headerSize, "chunk must fit header plus data")
        let bodySize = maxChunkBytes - headerSize
        let bytes = [UInt8](frame)
        let count = max(1, (bytes.count + bodySize - 1) / bodySize)
        precondition(count <= Int(UInt16.max), "frame too large for chunk count field")

        return (0..<count).map { index in
            var chunk = Data(capacity: maxChunkBytes)
            for v in [frameKey, UInt16(index), UInt16(count)] {
                chunk.append(UInt8(v >> 8))
                chunk.append(UInt8(v & 0xFF))
            }
            let start = index * bodySize
            chunk.append(contentsOf: bytes[start..<min(start + bodySize, bytes.count)])
            return chunk
        }
    }
}

/// Rebuilds frames from chunks arriving on one link. Chunks may arrive out
/// of order and frames may interleave; a frame not completed within
/// `timeout` seconds is discarded. Time is injected for tests.
struct Reassembler {
    let timeout: TimeInterval

    private struct Partial {
        var count: Int
        var parts: [Int: Data]
        var firstSeen: TimeInterval
    }

    private var partials: [UInt16: Partial] = [:]

    init(timeout: TimeInterval = 5) {
        self.timeout = timeout
    }

    var pendingFrames: Int { partials.count }

    /// Returns the completed frame when `chunk` was its last missing piece.
    mutating func ingest(_ chunk: Data, now: TimeInterval) -> Data? {
        purge(now: now)
        let b = [UInt8](chunk)
        guard b.count >= Chunker.headerSize else { return nil }
        let key = UInt16(b[0]) << 8 | UInt16(b[1])
        let index = Int(UInt16(b[2]) << 8 | UInt16(b[3]))
        let count = Int(UInt16(b[4]) << 8 | UInt16(b[5]))
        guard count > 0, index < count else { return nil }

        var partial = partials[key] ?? Partial(count: count, parts: [:], firstSeen: now)
        // A reused key with a different count means the old frame was abandoned.
        if partial.count != count {
            partial = Partial(count: count, parts: [:], firstSeen: now)
        }
        partial.parts[index] = Data(b[Chunker.headerSize...])

        guard partial.parts.count == partial.count else {
            partials[key] = partial
            return nil
        }
        partials[key] = nil
        return (0..<partial.count).reduce(into: Data()) { $0.append(partial.parts[$1]!) }
    }

    mutating func purge(now: TimeInterval) {
        partials = partials.filter { now - $0.value.firstSeen <= timeout }
    }
}
