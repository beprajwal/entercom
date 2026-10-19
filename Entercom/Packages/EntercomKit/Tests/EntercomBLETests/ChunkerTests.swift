import Foundation
import Testing
@testable import EntercomBLE

@Suite struct ChunkerTests {
    static let frame = Data((0..<1_000).map { UInt8($0 % 251) })

    @Test func splitSizesAndHeaders() {
        let chunks = Chunker.split(Self.frame, frameKey: 0x0A0B, maxChunkBytes: 186)
        // 180 data bytes per chunk → ceil(1000/180) = 6 chunks
        #expect(chunks.count == 6)
        #expect(chunks.allSatisfy { $0.count <= 186 })
        #expect([UInt8](chunks[2].prefix(6)) == [0x0A, 0x0B, 0x00, 0x02, 0x00, 0x06])
    }

    @Test func emptyFrameIsOneHeaderOnlyChunk() {
        var r = Reassembler()
        let chunks = Chunker.split(Data(), frameKey: 1, maxChunkBytes: 20)
        #expect(chunks.count == 1)
        #expect(r.ingest(chunks[0], now: 0) == Data())
    }

    @Test func inOrderRoundTrip() {
        var r = Reassembler()
        let chunks = Chunker.split(Self.frame, frameKey: 7, maxChunkBytes: 100)
        var out: Data?
        for c in chunks { out = r.ingest(c, now: 0) ?? out }
        #expect(out == Self.frame)
        #expect(r.pendingFrames == 0)
    }

    @Test func outOfOrderRoundTrip() {
        var r = Reassembler()
        let chunks = Chunker.split(Self.frame, frameKey: 7, maxChunkBytes: 100)
        var out: Data?
        for c in chunks.reversed() { out = r.ingest(c, now: 0) ?? out }
        #expect(out == Self.frame)
    }

    @Test func interleavedFramesBothComplete() {
        var r = Reassembler()
        let other = Data(repeating: 0xEE, count: 300)
        let a = Chunker.split(Self.frame, frameKey: 1, maxChunkBytes: 100)
        let b = Chunker.split(other, frameKey: 2, maxChunkBytes: 100)
        var done: [Data] = []
        for i in 0..<max(a.count, b.count) {
            if i < a.count, let f = r.ingest(a[i], now: 0) { done.append(f) }
            if i < b.count, let f = r.ingest(b[i], now: 0) { done.append(f) }
        }
        #expect(done.count == 2)
        #expect(done.contains(Self.frame))
        #expect(done.contains(other))
    }

    @Test func incompleteFrameTimesOut() {
        var r = Reassembler(timeout: 5)
        let chunks = Chunker.split(Self.frame, frameKey: 3, maxChunkBytes: 100)
        for c in chunks.dropLast() { _ = r.ingest(c, now: 0) }
        #expect(r.pendingFrames == 1)
        // Last chunk arrives after the timeout: the stale partial was purged,
        // so this lone chunk starts a new partial and nothing completes.
        #expect(r.ingest(chunks.last!, now: 5.1) == nil)
        #expect(r.pendingFrames == 1)
        r.purge(now: 20)
        #expect(r.pendingFrames == 0)
    }

    @Test func malformedChunksIgnored() {
        var r = Reassembler()
        #expect(r.ingest(Data([1, 2, 3]), now: 0) == nil)                // shorter than header
        #expect(r.ingest(Data([0, 1, 0, 5, 0, 2, 9]), now: 0) == nil)    // index ≥ count
        #expect(r.ingest(Data([0, 1, 0, 0, 0, 0, 9]), now: 0) == nil)    // count 0
        #expect(r.pendingFrames == 0)
    }
}
