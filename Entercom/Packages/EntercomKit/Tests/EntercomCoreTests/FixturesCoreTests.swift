import FixtureKit
import Foundation
import Testing
@testable import EntercomCore

/// Golden vectors for Core's wire formats (android spec §3): `crc16.json`,
/// `envelope.json`, `payloads.json`. Every expectation is what this code
/// produces; `check()` writes the files with `ENTERCOM_WRITE_FIXTURES=1` and
/// otherwise fails when the code and the checked-in files disagree.
@Suite struct FixturesCoreTests {
    static func hex<D: Sequence>(_ d: D) -> String where D.Element == UInt8 { Fixture.hex(d) }
    static func h64(_ v: UInt64) -> String { Fixture.hex64(v) }

    // MARK: crc16.json

    @Test func crc16() throws {
        var cases: [[String: Any]] = []
        func add(_ id: String, _ input: Data) {
            cases.append(["id": id, "input": Self.hex(input), "expect": ["crc": String(format: "%04x", CRC16.ccittFalse(input))]])
        }
        add("check-123456789", Data("123456789".utf8))
        add("empty", Data())
        add("golden-header", Data(EnvelopeTests.golden.prefix(30)))
        for seed in 1...30 { add("seeded-\(seed)", Fixture.seededBytes(seed: UInt64(seed), count: 30)) }
        #expect(CRC16.ccittFalse(Data("123456789".utf8)) == 0x29B1)
        try Fixture(name: "crc16", cases: cases).check()
    }

    // MARK: envelope.json

    static func fields(_ raw: RawEnvelope) -> [String: Any] {
        [
            "rawType": Int(raw.rawType), "ttl": Int(raw.ttl), "flags": Int(raw.flags),
            "msgId": h64(raw.msgId), "senderId": h64(raw.senderId.raw), "timestampMillis": h64(raw.timestampMillis),
            "payload": hex(raw.payload), "replayed": raw.isReplayed,
        ]
    }

    static func decodeError(_ error: Envelope.DecodeError) -> [String: Any] {
        switch error {
        case .tooShort: ["error": "tooShort"]
        case .badCRC: ["error": "badCRC"]
        case .unsupportedVersion(let v): ["error": "unsupportedVersion", "value": Int(v)]
        case .unknownType(let t): ["error": "unknownType", "value": Int(t)]
        case .lengthMismatch: ["error": "lengthMismatch"]
        }
    }

    /// What `decodeHeader` and `decode` make of `bytes`: `{"expect": fields}`
    /// or `{"error": name, "value"?: n}` each.
    static func decoding(_ bytes: Data) -> [String: Any] {
        var out: [String: Any] = [:]
        do {
            out["decodeHeader"] = ["expect": fields(try Envelope.decodeHeader(bytes))]
        } catch let error as Envelope.DecodeError {
            out["decodeHeader"] = decodeError(error)
        } catch { Issue.record(error) }
        do {
            out["decode"] = ["expect": fields(RawEnvelope(try Envelope.decode(bytes)))]
        } catch let error as Envelope.DecodeError {
            out["decode"] = decodeError(error)
        } catch { Issue.record(error) }
        return out
    }

    static func fixCRC(_ bytes: Data) -> Data {
        var b = [UInt8](bytes)
        EnvelopeTests.fixCRC(&b)
        return Data(b)
    }

    @Test func envelope() throws {
        var cases: [[String: Any]] = []
        func encodeCase(_ id: String, _ e: Envelope) throws {
            // The encoding is `header · payload`: only the header is stored,
            // and both decoders must give back exactly `fields`.
            let bytes = try e.encoded()
            #expect(try Envelope.decode(bytes) == e)
            #expect(try Envelope.decodeHeader(bytes) == RawEnvelope(e))
            #expect(bytes.dropFirst(Envelope.headerSize) == e.payload)
            cases.append([
                "id": id, "kind": "encode", "fields": Self.fields(RawEnvelope(e)),
                "header": Self.hex(bytes.prefix(Envelope.headerSize)),
            ])
        }
        func decodeCase(_ id: String, _ bytes: Data) {
            var c: [String: Any] = ["id": id, "kind": "decode", "bytes": Self.hex(bytes)]
            c.merge(Self.decoding(bytes)) { a, _ in a }
            cases.append(c)
        }

        try encodeCase("golden-sample", EnvelopeTests.sample)
        #expect(try EnvelopeTests.sample.encoded() == Data(EnvelopeTests.golden))

        var seed: UInt64 = 1000
        func next64() -> UInt64 {
            seed += 1
            return Fixture.seededBytes(seed: seed, count: 8).reduce(0) { $0 << 8 | UInt64($1) }
        }
        for rawType in UInt8(1)...7 {
            let type = try #require(MessageType(rawValue: rawType))
            for flags: UInt8 in [0, Envelope.replayedFlag] {
                for length in [0, 1, 1000] {
                    let e = Envelope(
                        type: type, ttl: 8, flags: flags, msgId: next64(), senderId: NodeID(next64()),
                        timestampMillis: 1_760_000_000_000 + UInt64(rawType) * 1000 + UInt64(length),
                        payload: Fixture.seededBytes(seed: UInt64(rawType) * 10_000 + UInt64(length), count: length)
                    )
                    try encodeCase("type\(rawType)-flags\(flags)-len\(length)", e)
                }
            }
        }
        // The largest payload, once (131 KB of hex is enough for one case).
        try encodeCase("type1-max-payload", Envelope(
            type: .voiceClip, ttl: 8, flags: 0, msgId: .max, senderId: NodeID(.max), timestampMillis: .max,
            payload: Fixture.seededBytes(seed: 65_535, count: Envelope.maxPayload)
        ))
        // Unknown flag bits are carried as-is.
        try encodeCase("reserved-flags", Envelope(
            type: .preset, ttl: 0, flags: 0xFE, msgId: 0, senderId: NodeID(1), timestampMillis: 0, payload: Data([0x01])
        ))

        let golden = Data(EnvelopeTests.golden)
        var t200 = golden
        t200[1] = 200
        decodeCase("unknown-type-200", Self.fixCRC(t200))
        var t9 = golden
        t9[1] = 9
        decodeCase("unknown-type-9", Self.fixCRC(t9))
        var t0 = golden
        t0[1] = 0
        decodeCase("unknown-type-0", Self.fixCRC(t0))
        decodeCase("too-short-31", golden.prefix(31))
        decodeCase("too-short-empty", Data())
        var corrupt = golden
        corrupt[5] ^= 0xFF
        decodeCase("bad-crc-field-byte", corrupt)
        var crcByte = golden
        crcByte[31] ^= 0x01
        decodeCase("bad-crc-crc-byte", crcByte)
        var v2 = golden
        v2[0] = 2
        decodeCase("unsupported-version-2", Self.fixCRC(v2))
        var v0 = golden
        v0[0] = 0
        decodeCase("unsupported-version-0", Self.fixCRC(v0))
        decodeCase("length-mismatch-long", golden + Data([0xAA]))
        decodeCase("length-mismatch-short", golden.dropLast())

        // Encode refuses a payload the 2-byte length can't describe.
        let oversize = Envelope.maxPayload + 1
        var big = EnvelopeTests.sample
        big.payload = Data(count: oversize)
        var encodeError: [String: Any] = [:]
        do { _ = try big.encoded() } catch Envelope.EncodeError.payloadTooLarge(let n) {
            encodeError = ["error": "payloadTooLarge", "value": n]
        }
        #expect(!encodeError.isEmpty)
        cases.append([
            "id": "payload-too-large", "kind": "encodeError", "fields": Self.fields(RawEnvelope(EnvelopeTests.sample)),
            "payloadLength": oversize, "encode": encodeError,
        ])
        // `header(payloadLength:)` is the first 32 bytes of the encoding.
        let raw = RawEnvelope(EnvelopeTests.sample)
        cases.append([
            "id": "header-for-sealer", "kind": "header", "fields": Self.fields(raw), "payloadLength": 33,
            "header": Self.hex(try raw.header(payloadLength: 33)),
        ])
        try Fixture(name: "envelope", cases: cases).check()
    }

    // MARK: payloads.json

    static func payloadError(_ error: any Error) -> String {
        switch error as? PayloadError {
        case .malformed: "malformed"
        case .tooLong: "tooLong"
        case nil: "unexpected \(error)"
        }
    }

    @Test func payloads() throws {
        var cases: [[String: Any]] = []

        // TextPreset
        let labels: [(String, Bool)] = [
            ("HAZARD", true), ("LEFT", false), ("SIXTEEN BYTES!!!", false), ("ABCDEFGHIJKLMNOé", false),
            (String(repeating: "🚨", count: 5), true), ("日本語日本語", false), ("WHICH WAY?", false),
            ("ON MY WAY", false), ("ÜBER", false), ("🚨 SOS", true), ("", false), ("x", false),
            // Grapheme clusters: trimming drops whole user-perceived characters.
            ("ABCDEFGHIJKLMN👍🏽", false), ("ABCDEFGHIJKLM🇳🇵", false), ("ABCDEFGHIJKLMNOe\u{301}", false),
            ("ABCDEFGH👨\u{200D}👩\u{200D}👧", false), ("ABCDEFGHIJKLMNO\r\n", false), ("straße", false),
            ("ßTRASSE", false), ("İSTANBUL", false), ("ǆEMAL", false), ("e\u{301}TAPE", false),
            // Word-final sigma: Swift lowercases character by character (σ, not ς).
            ("ΟΔΟΣ", false), ("ΣΟΣ ΣΟΣ", false),
            // Recent (Unicode 15.1) ZWJ sequences at the trim boundary.
            ("ABCDEFGHIJKL🐦\u{200D}🔥", false), ("ABCD🙂\u{200D}↕\u{FE0F}", false), ("ABC🙂\u{200D}↕\u{FE0F}", false),
        ]
        for (i, (label, urgent)) in labels.enumerated() {
            let preset = TextPreset(label: label, urgent: urgent)
            cases.append([
                "id": "textPreset-encode-\(i)", "kind": "textPreset.encode", "label": label, "urgent": urgent,
                "expect": ["label": preset.label, "payload": Self.hex(preset.payload), "spokenText": preset.spokenText],
            ])
        }
        let presetPayloads: [(String, Data)] = [
            ("urgent-help", Data([1]) + Data("HELP".utf8)),
            ("reserved-bits-fe", Data([0xFE]) + Data("REST".utf8)),
            ("reserved-bits-ff", Data([0xFF]) + Data("REST".utf8)),
            ("sixteen-bytes", Data([0]) + Data("SIXTEEN BYTES!!!".utf8)),
            ("empty", Data()),
            ("flags-only", Data([1])),
            ("m1-preset-id", Data([2])),
            ("seventeen-bytes", Data([0]) + Data(repeating: 0x41, count: 17)),
            ("invalid-utf8", Data([0, 0xFF, 0xFE])),
            ("half-a-character", Data([0]) + Data("é".utf8).prefix(1)),
            // Foundation drops one leading byte-order mark when decoding UTF-8.
            ("utf8-bom", Data([0, 0xEF, 0xBB, 0xBF, 0x41])),
            ("utf8-bom-twice", Data([0, 0xEF, 0xBB, 0xBF, 0xEF, 0xBB, 0xBF, 0x41])),
            ("utf8-bom-inside", Data([0, 0x41, 0xEF, 0xBB, 0xBF, 0x42])),
            ("utf8-bom-only", Data([0, 0xEF, 0xBB, 0xBF])),
            ("utf8-surrogate", Data([0, 0xED, 0xA0, 0x80])),
            ("utf8-overlong-nul", Data([0, 0xC0, 0x80])),
            ("nul-byte", Data([0, 0x41, 0x00, 0x42])),
            ("multibyte", Data([0]) + Data("日本語日本".utf8)),
        ]
        for (id, payload) in presetPayloads {
            var c: [String: Any] = ["id": "textPreset-decode-\(id)", "kind": "textPreset.decode", "payload": Self.hex(payload)]
            do {
                let p = try TextPreset.decode(payload)
                // As bytes: JSONSerialization drops a U+FEFF from a string
                // value it reads back, so the label itself can't round-trip.
                c["expect"] = ["labelUtf8": Self.hex(Data(p.label.utf8)), "urgent": p.urgent]
            } catch { c["error"] = Self.payloadError(error) }
            cases.append(c)
        }

        // Hello
        let names = ["Prajwal", String(repeating: "🚲", count: 11), String(repeating: "x", count: 33), "", "Zoë 🚲",
                     String(repeating: "x", count: 31) + "é"]
        for (i, name) in names.enumerated() {
            cases.append([
                "id": "hello-encode-\(i)", "kind": "hello.encode", "name": name,
                "expect": ["payload": Self.hex(Hello.payload(displayName: name))],
            ])
            cases.append([
                "id": "hello-encodeBound-\(i)", "kind": "hello.encodeBound", "name": name,
                "recipient": Self.h64(0x0102_0304_0506_0708 &+ UInt64(i)),
                "expect": ["payload": Self.hex(Hello.payload(displayName: name, recipient: NodeID(0x0102_0304_0506_0708 &+ UInt64(i))))],
            ])
        }
        let helloPayloads: [(String, Data)] = [
            ("ascii", Data("Prajwal".utf8)), ("empty", Data()), ("thirty-two", Data(repeating: 0x78, count: 32)),
            ("thirty-three", Data(count: 33)), ("invalid-utf8", Data([0xFF, 0xFE])),
            ("bom", Data([0xEF, 0xBB, 0xBF]) + Data("Ana".utf8)),
        ]
        for (id, payload) in helloPayloads {
            var c: [String: Any] = ["id": "hello-decode-\(id)", "kind": "hello.decode", "payload": Self.hex(payload)]
            do { c["expect"] = ["name": try Hello.decode(payload)] } catch { c["error"] = Self.payloadError(error) }
            cases.append(c)
        }
        let boundPayloads: [(String, Data)] = [
            ("named", Hello.payload(displayName: "Ana", recipient: NodeID(9))),
            ("no-name", Hello.payload(displayName: "", recipient: NodeID(.max))),
            ("seven-bytes", Data(count: 7)),
            ("name-too-long", Data(count: 8) + Data(repeating: 0x41, count: 33)),
            ("invalid-utf8", Data(count: 8) + Data([0xFF])),
        ]
        for (id, payload) in boundPayloads {
            var c: [String: Any] = ["id": "hello-decodeBound-\(id)", "kind": "hello.decodeBound", "payload": Self.hex(payload)]
            do {
                let (recipient, name) = try Hello.decode(bound: payload)
                c["expect"] = ["recipient": Self.h64(recipient.raw), "name": name]
            } catch { c["error"] = Self.payloadError(error) }
            cases.append(c)
        }

        // Presence
        for count in [0, 3, 16, 20] {
            let ids = (0..<count).map { NodeID(0x0A00_0000_0000_0000 | UInt64($0 + 1)) }
            let payload = Presence.payload(displayName: "Al", neighbours: ids)
            cases.append([
                "id": "presence-encode-\(count)", "kind": "presence.encode", "name": "Al", "neighbours": ids.map { Self.h64($0.raw) },
                "expect": ["payload": Self.hex(payload)],
            ])
        }
        cases.append([
            "id": "presence-encode-long-name", "kind": "presence.encode", "name": String(repeating: "🚲", count: 11),
            "neighbours": [Self.h64(1)],
            "expect": ["payload": Self.hex(Presence.payload(displayName: String(repeating: "🚲", count: 11), neighbours: [NodeID(1)]))],
        ])
        var twenty: [UInt8] = [2, 0x41, 0x6C, 20]
        for i in 1...20 as ClosedRange<UInt64> { twenty += withUnsafeBytes(of: i.bigEndian) { Array($0) } }
        let presencePayloads: [(String, Data)] = [
            ("three", Presence.payload(displayName: "Al", neighbours: [NodeID(1), NodeID(2), NodeID(.max)])),
            ("none", Data([2, 0x41, 0x6C, 0])),
            ("twenty-reads-sixteen", Data(twenty)),
            ("count-mismatch", Data(twenty.dropLast())),
            ("bare-name", Data("Prajwal".utf8)),
            ("bare-empty", Data()),
            ("bare-thirty-two", Data(repeating: 0x78, count: 32)),
            ("too-long", Data(count: 60)),
            ("seventeen-claimed", Data([1, 0x41, 17] + [UInt8](repeating: 0, count: 16 * 8))),
            ("invalid-utf8", Data([0xFF, 0xFE])),
        ]
        for (id, payload) in presencePayloads {
            var c: [String: Any] = ["id": "presence-decode-\(id)", "kind": "presence.decode", "payload": Self.hex(payload)]
            do {
                let content = try Presence.decode(payload)
                var expect: [String: Any] = ["name": content.name]
                expect["neighbours"] = content.neighbours.map { $0.map { Self.h64($0.raw) } } ?? NSNull()
                c["expect"] = expect
            } catch { c["error"] = Self.payloadError(error) }
            cases.append(c)
        }

        // Ack
        let ackLists: [(String, [UInt64])] = [
            ("one", [7]), ("two", [0x0102_0304_0506_0708, 9]), ("thirty-two", (1...32).map { UInt64($0) }),
            ("max-id", [.max]),
        ]
        for (id, ids) in ackLists {
            cases.append([
                "id": "ack-encode-\(id)", "kind": "ack.encode", "msgIds": ids.map(Self.h64),
                "expect": ["payload": Self.hex(Ack.payload(acking: ids))],
            ])
        }
        let ackPayloads: [(String, Data)] = [
            ("two", Ack.payload(acking: [0x0102_0304_0506_0708, 9])),
            ("thirty-two", Ack.payload(acking: (1...32).map { UInt64($0) })),
            ("empty", Data()), ("count-zero", Data([0])), ("short", Data([1, 2, 3])),
            ("long", Data([1] + [UInt8](repeating: 0, count: 9))),
            ("count-33", Data([33] + [UInt8](repeating: 0, count: 33 * 8))),
            ("old-single-id", Data([1, 2, 3, 4, 5, 6, 7, 8])),
        ]
        for (id, payload) in ackPayloads {
            var c: [String: Any] = ["id": "ack-decode-\(id)", "kind": "ack.decode", "payload": Self.hex(payload)]
            do { c["expect"] = ["msgIds": try Ack.decode(payload).map(Self.h64)] } catch { c["error"] = Self.payloadError(error) }
            cases.append(c)
        }

        // VoiceClip
        let clips: [(String, VoiceClip)] = [
            ("three-packets", VoiceClip(packets: [Data([1, 2, 3]), Data(), Data(repeating: 9, count: 40)])),
            ("no-packets", VoiceClip(packets: [])),
            ("other-codec", VoiceClip(codec: 7, frameMs: 60, packets: [Fixture.seededBytes(seed: 3, count: 300)])),
        ]
        for (id, clip) in clips {
            cases.append([
                "id": "voiceClip-encode-\(id)", "kind": "voiceClip.encode", "codec": Int(clip.codec), "frameMs": Int(clip.frameMs),
                "packets": clip.packets.map { Self.hex($0) },
                "expect": ["payload": Self.hex(try clip.encoded()), "durationMillis": clip.packets.count * Int(clip.frameMs)],
            ])
        }
        let one = try VoiceClip(packets: [Data([1, 2, 3])]).encoded()
        let clipPayloads: [(String, Data)] = [
            ("three-packets", try clips[0].1.encoded()), ("no-packets", try clips[1].1.encoded()),
            ("truncated", one.dropLast()), ("trailing-byte", one + Data([0])), ("one-byte", Data([1])),
            ("empty", Data()), ("count-without-packets", Data([1, 20, 0xFF, 0xFF])),
        ]
        for (id, payload) in clipPayloads {
            var c: [String: Any] = ["id": "voiceClip-decode-\(id)", "kind": "voiceClip.decode", "payload": Self.hex(payload)]
            do {
                let clip = try VoiceClip.decode(payload)
                c["expect"] = ["codec": Int(clip.codec), "frameMs": Int(clip.frameMs), "packets": clip.packets.map { Self.hex($0) }]
            } catch { c["error"] = Self.payloadError(error) }
            cases.append(c)
        }

        try Fixture(name: "payloads", cases: cases).check()
    }
}
