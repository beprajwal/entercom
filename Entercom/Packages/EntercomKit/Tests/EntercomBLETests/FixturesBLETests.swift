import EntercomCore
import FixtureKit
import Foundation
import Testing
@testable import EntercomBLE

/// Golden vectors for the BLE framing (android spec §3): `ble.json` — the
/// CTRL value, `Chunker.split` and `Reassembler`. Every expectation is what
/// this code produces; `check()` writes the file with
/// `ENTERCOM_WRITE_FIXTURES=1` and otherwise fails when the code and the
/// checked-in file disagree. Times are tenths of a second as integers
/// (`"at": 51` is 5.1 s), so the file holds no floats.
@Suite struct FixturesBLETests {
    static func hex<D: Sequence>(_ d: D) -> String where D.Element == UInt8 { Fixture.hex(d) }

    /// `count` bytes `i % 251`, as `ChunkerTests.frame`.
    static func frame(_ count: Int) -> Data { Data((0..<count).map { UInt8($0 % 251) }) }

    static func ctrlEncode(_ id: String, _ node: UInt64, _ tag: UInt32?) -> [String: Any] {
        [
            "id": id, "kind": "ctrl.encode", "node": Fixture.hex64(node), "tag": tag.map { Int($0) } ?? NSNull(),
            "expect": ["value": hex(BLECtrl.encode(node: NodeID(node), tag: tag))],
        ]
    }

    static func ctrlDecode(_ id: String, _ value: Data) -> [String: Any] {
        let expect: [String: Any]
        if let decoded = BLECtrl.decode(value) {
            expect = ["node": Fixture.hex64(decoded.node.raw), "tag": decoded.tag.map { Int($0) } ?? NSNull()]
        } else {
            expect = ["error": "malformed"]
        }
        return ["id": id, "kind": "ctrl.decode", "value": hex(value), "expect": expect]
    }

    /// Feeds `chunks` (time in tenths of a second) to one `Reassembler`.
    static func reassembly(_ id: String, _ chunks: [(at: Int, bytes: Data)]) -> [String: Any] {
        var r = Reassembler()
        var frames: [String] = []
        for c in chunks {
            if let f = r.ingest(c.bytes, now: Double(c.at) / 10) { frames.append(hex(f)) }
        }
        return [
            "id": id, "kind": "reassembler",
            "chunks": chunks.map { ["at": $0.at, "bytes": hex($0.bytes)] as [String: Any] },
            "expect": ["frames": frames, "pending": r.pendingFrames],
        ]
    }

    @Test func ble() throws {
        var cases: [[String: Any]] = []

        // CTRL: nodeId(8) · loopTag(4), big-endian; untagged is 8 bytes.
        cases.append(Self.ctrlEncode("ctrl-tagged", 0x0102_0304_0506_0708, 0xA1B2_C3D4))
        cases.append(Self.ctrlEncode("ctrl-untagged", 5, nil))
        #expect(BLECtrl.encode(node: NodeID(0x0102_0304_0506_0708), tag: 0xA1B2_C3D4)
            == Data([1, 2, 3, 4, 5, 6, 7, 8, 0xA1, 0xB2, 0xC3, 0xD4]))
        cases.append(Self.ctrlDecode("ctrl-decode-tagged", BLECtrl.encode(node: NodeID(0x0102_0304_0506_0708), tag: 0xA1B2_C3D4)))
        cases.append(Self.ctrlDecode("ctrl-decode-untagged", BLECtrl.encode(node: NodeID(5), tag: nil)))
        for count in [0, 7, 9, 11, 13] {
            let junk = Data((0..<count).map { UInt8($0 + 1) })
            #expect(BLECtrl.decode(junk) == nil)
            cases.append(Self.ctrlDecode("ctrl-decode-\(count)-bytes", junk))
        }

        // Chunker: five frame sizes × three chunk sizes.
        var key: UInt16 = 0x0100
        for size in [0, 1, 180, 1_000, 2_000] {
            for maxChunk in [20, 182, 512] {
                let chunks = Chunker.split(Self.frame(size), frameKey: key, maxChunkBytes: maxChunk)
                #expect(chunks.allSatisfy { $0.count <= maxChunk })
                cases.append([
                    "id": "split-\(size)-at-\(maxChunk)", "kind": "chunker.split", "frame": Self.hex(Self.frame(size)),
                    "frameKey": Int(key), "maxChunkBytes": maxChunk, "expect": ["chunks": chunks.map { Self.hex($0) }],
                ])
                key &+= 1
            }
        }

        // Reassembler.
        let a = Chunker.split(Self.frame(1_000), frameKey: 1, maxChunkBytes: 100)
        let b = Chunker.split(Data(repeating: 0xEE, count: 300), frameKey: 2, maxChunkBytes: 100)
        cases.append(Self.reassembly("in-order", a.map { (0, $0) }))
        cases.append(Self.reassembly("reversed", a.reversed().map { (0, $0) }))
        var interleaved: [(at: Int, bytes: Data)] = []
        for i in 0..<max(a.count, b.count) {
            if i < a.count { interleaved.append((0, a[i])) }
            if i < b.count { interleaved.append((0, b[i])) }
        }
        cases.append(Self.reassembly("interleaved", interleaved))
        let six = Chunker.split(Self.frame(1_000), frameKey: 3, maxChunkBytes: 186)
        #expect(six.count == 6)
        let timeout = Self.reassembly("timeout", six.dropLast().map { (0, $0) } + [(51, six[5])])
        #expect((timeout["expect"] as? [String: Any])?["pending"] as? Int == 1)
        cases.append(timeout)
        let first = Chunker.split(Self.frame(300), frameKey: 5, maxChunkBytes: 106)   // 3 chunks
        let second = Chunker.split(Self.frame(150), frameKey: 5, maxChunkBytes: 106)  // 2 chunks, same key
        cases.append(Self.reassembly("reused-key-restarts", [(0, first[0]), (0, first[1]), (1, second[0]), (1, second[1])]))
        cases.append(Self.reassembly("malformed", [
            (0, Data([1, 2, 3])), (0, Data([0, 1, 0, 5, 0, 2, 9])), (0, Data([0, 1, 0, 0, 0, 0, 9])),
        ]))

        try Fixture(name: "ble", cases: cases).check()
    }
}
