import CryptoKit
import EntercomCore
import FixtureKit
import Foundation
import Testing
@testable import EntercomLoop

/// Golden vectors for the loop layer (android spec §3): `loop-tags.json`,
/// `loop-cipher.json`, `invite.json`, `loop-config.json`, `loop-end.json`,
/// `pairing.json`. Every expectation is what this code produces;
/// `check()` writes the files with `ENTERCOM_WRITE_FIXTURES=1` and otherwise
/// fails when the code and the checked-in files disagree.
@Suite struct FixturesLoopTests {
    static func hex<D: Sequence>(_ d: D) -> String where D.Element == UInt8 { Fixture.hex(d) }
    static func h64(_ v: UInt64) -> String { Fixture.hex64(v) }
    static func bytes<K: ContiguousBytes>(_ key: K) -> Data { key.withUnsafeBytes { Data($0) } }
    static func ms(_ date: Date) -> String { h64(LoopStarter.millis(date)) }

    // MARK: JSON forms of the model

    static func json(_ config: LoopConfig) -> [String: Any] {
        [
            "name": config.name, "template": Int(config.template.id.rawValue), "version": Int(config.version),
            "editor": h64(config.editor.raw),
            "keys": config.template.keys.map { ["label": $0.label, "urgent": $0.urgent] as [String: Any] },
        ]
    }

    static func json(_ starter: LoopStarter?) -> Any {
        guard let starter else { return NSNull() }
        return [
            "publicKey": hex(starter.publicKey), "nodeId": h64(starter.nodeId.raw), "name": starter.name,
            "startedAtMillis": h64(starter.startedAtMillis),
        ] as [String: Any]
    }

    static func json(_ loop: Loop) -> [String: Any] {
        ["loopId": hex(loop.loopId.bytes), "key": hex(loop.keyData), "config": json(loop.config), "starter": json(loop.starter)]
    }

    static func modelError(_ e: LoopModelError) -> [String: Any] {
        switch e {
        case .wrongKeyCount(let n): ["error": "invalidConfig.wrongKeyCount", "value": n]
        case .urgentCount(let n): ["error": "invalidConfig.urgentCount", "value": n]
        case .labelLength(let i): ["error": "invalidConfig.labelLength", "value": i]
        case .duplicateLabel(let i): ["error": "invalidConfig.duplicateLabel", "value": i]
        case .nameTooLong: ["error": "invalidConfig.nameTooLong"]
        case .badStarterKey: ["error": "invalidConfig.badStarterKey"]
        }
    }

    static func decodeError(_ e: LoopDecodeError) -> [String: Any] {
        switch e {
        case .unsupportedVersion(let v): ["error": "unsupportedVersion", "value": Int(v)]
        case .truncated: ["error": "truncated"]
        case .trailingBytes: ["error": "trailingBytes"]
        case .invalidUTF8: ["error": "invalidUTF8"]
        case .unknownTemplate(let t): ["error": "unknownTemplate", "value": Int(t)]
        case .invalidConfig(let m): modelError(m)
        case .notAnInvite: ["error": "notAnInvite"]
        }
    }

    /// `{"expect": loop}` or `{"error": …}` for `LoopInvite.decode`.
    static func inviteOutcome(_ body: () throws(LoopDecodeError) -> Loop) -> [String: Any] {
        do { return ["expect": json(try body())] } catch { return decodeError(error) }
    }

    static func seeded(_ seed: UInt64, _ count: Int) -> Data { Fixture.seededBytes(seed: seed, count: count) }

    // MARK: loop-tags.json

    @Test func loopTags() throws {
        var cases: [[String: Any]] = []
        let cipher = LoopCipher(key: Fixtures.key)
        for (id, root) in [("fixtures-key", Fixtures.keyBytes), ("seeded-key", Self.seeded(11, 32)), ("zero-key", Data(count: 32))] {
            let key = SymmetricKey(data: root)
            cases.append([
                "id": "keys-\(id)", "kind": "keys", "rootKey": Self.hex(root),
                "expect": [
                    "encKey": Self.hex(Self.bytes(LoopCipher.encryptionKey(for: key))),
                    "tagKey": Self.hex(Self.bytes(LoopCipher.tagKey(for: key))),
                ],
            ])
        }
        #expect(Self.hex(Self.bytes(LoopCipher.encryptionKey(for: Fixtures.key)))
            == "a0577a4e4d6345fcaaf37be30883d4fb4eab81a8b29bacaef436609b9f4c3921")
        for day: UInt32 in [0, 1, 20_369, 20_370, 20_371, 20_741, .max - 1, .max] {
            cases.append([
                "id": "tag-day-\(day)", "kind": "tag", "rootKey": Self.hex(Fixtures.keyBytes), "epochDay": Int(day),
                "expect": ["tag": Self.hex(cipher.tag(epochDay: day))],
            ])
        }
        let instants: [(String, Int64)] = [
            ("2026-10-20T23:59:59Z", 1_792_540_799_000), ("2026-10-21T00:00:00Z", 1_792_540_800_000),
            ("1970-01-01T00:00:00Z", 0), ("1969-12-31T23:59:59Z", -1000), ("2025-10-09T08:53:20Z", 1_760_000_000_000),
            ("2026-10-20T23:59:59.999Z", 1_792_540_799_999),
        ]
        for (label, millis) in instants {
            let now = Date(timeIntervalSince1970: TimeInterval(millis) / 1000)
            cases.append([
                "id": "current-\(label)", "kind": "current", "rootKey": Self.hex(Fixtures.keyBytes), "nowMillis": millis,
                "expect": [
                    "epochDay": Int(LoopCipher.epochDay(now)),
                    "currentTags": cipher.currentTags(now: now).map { Self.hex($0) },
                    "tags": cipher.tags(now: now).map { Int($0) },
                ],
            ])
        }
        try Fixture(name: "loop-tags", cases: cases).check()
    }

    // MARK: loop-cipher.json

    /// 2025-10-09T08:53:20Z, the instant `LoopCipherTests` stamps its frames.
    static let t0Millis: UInt64 = 1_760_000_000_000

    static func header(ttl: UInt8 = 6, flags: UInt8 = 0, type: UInt8 = 2, msgId: UInt64 = 0xDEAD_BEEF, sender: UInt64 = 77,
                       millis: UInt64 = t0Millis, plaintextCount: Int) throws -> Data {
        try RawEnvelope(
            rawType: type, ttl: ttl, flags: flags, msgId: msgId, senderId: NodeID(sender), timestampMillis: millis,
            payload: Data()
        ).header(payloadLength: plaintextCount + LoopCipher.overhead)
    }

    static func openOutcome(_ cipher: LoopCipher, _ sealed: Data, _ header: Data, nowMillis: Int64) -> [String: Any] {
        let now = Date(timeIntervalSince1970: TimeInterval(nowMillis) / 1000)
        do {
            return ["expect": ["plaintext": hex(try cipher.open(sealed, header32: header, now: now))]]
        } catch {
            let name = switch error {
            case .foreignLoop: "foreignLoop"
            case .authFailed: "authFailed"
            case .malformed: "malformed"
            case .stale: "stale"
            }
            return ["error": name]
        }
    }

    @Test func loopCipher() throws {
        var cases: [[String: Any]] = []
        let cipher = LoopCipher(key: Fixtures.key)
        let keyHex = Self.hex(Fixtures.keyBytes)

        // Seal with fixed nonces.
        let plaintexts: [(String, Data)] = [
            ("hazard", Data("HAZARD".utf8)), ("empty", Data()), ("preset", TextPreset(label: "HELP", urgent: true).payload),
            ("seeded-300", Self.seeded(21, 300)),
        ]
        var sealedHazard = Data()
        for (i, (id, plaintext)) in plaintexts.enumerated() {
            let header = try Self.header(plaintextCount: plaintext.count)
            let nonce = Self.seeded(UInt64(100 + i), 12)
            let sealed = try cipher.seal(payload: plaintext, header32: header, nonce: AES.GCM.Nonce(data: nonce))
            if id == "hazard" { sealedHazard = sealed }
            #expect(try cipher.open(sealed, header32: header, now: Date(timeIntervalSince1970: 1_760_000_000)) == plaintext)
            cases.append([
                "id": "seal-\(id)", "kind": "seal", "key": keyHex, "header32": Self.hex(header), "nonce": Self.hex(nonce),
                "plaintext": Self.hex(plaintext),
                "expect": ["sealed": Self.hex(sealed), "aad": Self.hex(LoopCipher.associatedData(header))],
            ])
        }
        // A frame stamped just before midnight carries that day's tag.
        let lateHeader = try Self.header(millis: 1_792_540_799_000, plaintextCount: 6)
        let lateNonce = Self.seeded(200, 12)
        let late = try cipher.seal(payload: Data("HAZARD".utf8), header32: lateHeader, nonce: AES.GCM.Nonce(data: lateNonce))
        cases.append([
            "id": "seal-before-midnight", "kind": "seal", "key": keyHex, "header32": Self.hex(lateHeader),
            "nonce": Self.hex(lateNonce), "plaintext": Self.hex(Data("HAZARD".utf8)),
            "expect": ["sealed": Self.hex(late), "aad": Self.hex(LoopCipher.associatedData(lateHeader))],
        ])
        // A header that isn't 32 bytes can't be sealed against.
        let anyNonce = try AES.GCM.Nonce(data: Self.seeded(1, 12))
        do {
            _ = try cipher.seal(payload: Data([1]), header32: Data(count: 33), nonce: anyNonce)
            Issue.record("sealed against a 33-byte header")
        } catch { #expect(error == .malformed) }
        cases.append([
            "id": "seal-header-33", "kind": "sealError", "key": keyHex, "header32": Self.hex(Data(count: 33)),
            "nonce": Self.hex(Self.seeded(1, 12)), "plaintext": "01", "error": "malformed",
        ])

        // Open: the receiver's view of the hazard frame.
        let header = try Self.header(plaintextCount: 6)
        let t0 = Int64(Self.t0Millis)
        func open(_ id: String, sealed: Data = sealedHazard, header: Data = header, now: Int64 = t0, key: Data = Fixtures.keyBytes) {
            var c: [String: Any] = [
                "id": "open-\(id)", "kind": "open", "key": Self.hex(key), "sealed": Self.hex(sealed),
                "header32": Self.hex(header), "nowMillis": now,
            ]
            c.merge(Self.openOutcome(LoopCipher(key: SymmetricKey(data: key)), sealed, header, nowMillis: now)) { a, _ in a }
            cases.append(c)
        }
        func flipped(_ data: Data, _ index: Int, _ mask: UInt8 = 0x01) -> Data {
            var d = data
            d[index] ^= mask
            return d
        }
        open("ok")
        // Relay-mutable fields are masked out of the AAD.
        open("ttl-changed", header: try Self.header(ttl: 5, plaintextCount: 6))
        open("ttl-zero", header: try Self.header(ttl: 0, plaintextCount: 6))
        open("replayed-bit-set", header: try Self.header(ttl: 2, flags: Envelope.replayedFlag, plaintextCount: 6))
        var crcChanged = header
        crcChanged[30] ^= 0xFF
        crcChanged[31] ^= 0x0F
        open("crc-changed", header: crcChanged)
        // Every other header bit is authenticated.
        open("flags-bit1-set", header: flipped(header, 3, 0x02))
        open("type-changed", header: flipped(header, 1))
        open("version-changed", header: flipped(header, 0))
        open("msgid-byte4-changed", header: flipped(header, 4))
        open("sender-changed", header: flipped(header, 19))
        open("timestamp-changed", header: flipped(header, 27))
        open("payload-length-changed", header: flipped(header, 29))
        // The sealed bytes.
        open("nonce-tampered", sealed: flipped(sealedHazard, 4))
        open("ciphertext-tampered", sealed: flipped(sealedHazard, 16))
        open("gcm-tag-tampered", sealed: flipped(sealedHazard, sealedHazard.count - 1))
        var foreign = sealedHazard
        foreign.replaceSubrange(0..<4, with: Data([0xDE, 0xAD, 0xBE, 0xEF]))
        open("foreign-loop-tag", sealed: foreign)
        var dayAfterTomorrow = sealedHazard
        dayAfterTomorrow.replaceSubrange(0..<4, with: cipher.tag(epochDay: 20_372))
        open("tag-two-days-ahead", sealed: dayAfterTomorrow)
        var yesterday = sealedHazard
        yesterday.replaceSubrange(0..<4, with: cipher.tag(epochDay: 20_369))
        open("yesterdays-tag-on-todays-frame", sealed: yesterday)
        open("other-loop-key", key: Self.seeded(31, 32))
        // Freshness, checked after authentication.
        open("age-exactly-14-min", now: t0 + 14 * 60_000)
        open("stale-15-min-later", now: t0 + 15 * 60_000)
        open("stale-14-min-and-1-ms", now: t0 + 14 * 60_000 + 1)
        open("future-exactly-2-min", now: t0 - 2 * 60_000)
        open("stale-3-min-earlier", now: t0 - 3 * 60_000)
        open("stale-2-min-and-1-ms-early", now: t0 - 2 * 60_000 - 1)
        // Midnight: heard just after the day it was stamped.
        open("yesterdays-frame-after-midnight", sealed: late, header: lateHeader, now: 1_792_540_830_000)
        // Malformed.
        open("sealed-31-bytes", sealed: sealedHazard.prefix(31))
        open("sealed-empty", sealed: Data())
        open("header-31-bytes", header: header.prefix(31))
        open("sealed-32-bytes-tag-only", sealed: sealedHazard.prefix(4) + Data(count: 28))

        try Fixture(name: "loop-cipher", cases: cases).check()
    }

    // MARK: invite.json

    static let startedAtMillis: UInt64 = 1_792_396_800_123

    /// A deterministic loop (no randomness) for round trips.
    static func loop(seed: UInt64, name: String, template: LoopTemplate, version: UInt32 = 1, editor: NodeID = NodeID(.max),
                     starterName: String?) throws -> Loop {
        let starter = try starterName.map {
            try LoopStarter(
                publicKey: StarterFixtures.publicKey, nodeId: NodeID(seed), name: $0,
                startedAt: Date(timeIntervalSince1970: TimeInterval(startedAtMillis) / 1000)
            )
        }
        return Loop(
            loopId: LoopID(seeded(seed, 16))!, key: SymmetricKey(data: seeded(seed + 1, 32)),
            config: try LoopConfig(name: name, template: template, version: version, editor: editor), starter: starter
        )
    }

    static var customTemplate: LoopTemplate {
        get throws {
            try LoopTemplate(id: .custom, keys: ["ÜBER", "ß", "🚨 SOS", "x", "SIXTEEN BYTES!!!", "日本"].enumerated()
                .map { PresetKey(label: $1, urgent: $0 == 2) })
        }
    }

    @Test func invite() throws {
        var cases: [[String: Any]] = []
        func encodeCase(_ id: String, _ loop: Loop) throws {
            let bytes = LoopInvite.encode(loop)
            let decoded = try LoopInvite.decode(bytes)
            #expect(decoded == loop.withoutSigningKey)
            cases.append([
                "id": id, "kind": "encode", "loop": Self.json(loop), "bytes": Self.hex(bytes),
                "url": LoopInvite.url(for: loop).absoluteString, "base64url": Base64URL.encode(bytes),
            ])
        }
        let v1 = InviteTests.golden, v2 = InviteV2Tests.golden
        #expect(LoopInvite.encode(Fixtures.loop) == v1)
        #expect(LoopInvite.encode(StarterFixtures.starterLoop) == v2)
        try encodeCase("v1-golden", Fixtures.loop)
        try encodeCase("v2-golden", StarterFixtures.memberLoop)
        for (i, template) in LoopTemplate.builtIns.enumerated() {
            try encodeCase("v1-\(template.id.displayName.lowercased())",
                           Self.loop(seed: UInt64(40 + i * 2), name: "Café 🚲", template: template, starterName: nil))
            try encodeCase("v2-\(template.id.displayName.lowercased())",
                           Self.loop(seed: UInt64(50 + i * 2), name: "Café 🚲", template: template, starterName: "Zoë 🚲"))
        }
        try encodeCase("v1-custom-multibyte", Self.loop(
            seed: 60, name: String(repeating: "N", count: 32), template: Self.customTemplate, version: .max,
            editor: NodeID(1), starterName: nil))
        try encodeCase("v2-custom-multibyte", Self.loop(
            seed: 62, name: "日本語", template: Self.customTemplate, version: 0, editor: NodeID(0),
            starterName: String(repeating: "🚲", count: 8)))
        try encodeCase("v2-empty-names", Self.loop(seed: 64, name: "", template: .home, starterName: ""))
        // startedAt is carried as raw u64 milliseconds, whatever its size.
        for (id, millis) in [("2^53+1", UInt64(1) << 53 + 1), ("u64-max", UInt64.max), ("zero", UInt64(0))] {
            let starter = try LoopStarter(publicKey: StarterFixtures.publicKey, nodeId: NodeID(9), name: "ANA", startedAtMillis: millis)
            try encodeCase("v2-started-at-\(id)", Loop(loopId: Fixtures.loopId, key: Fixtures.key, config: Fixtures.config(), starter: starter))
        }

        func decodeCase(_ id: String, _ bytes: Data) {
            var c: [String: Any] = ["id": id, "kind": "decode", "bytes": Self.hex(bytes)]
            c.merge(Self.inviteOutcome { () throws(LoopDecodeError) in try LoopInvite.decode(bytes) }) { a, _ in a }
            cases.append(c)
        }
        func with(_ base: Data, _ index: Int, _ value: UInt8) -> Data {
            var d = base
            d[index] = value
            return d
        }
        decodeCase("v1-version-3", with(v1, 0, 3))
        decodeCase("v2-version-3", with(v2, 0, 3))
        decodeCase("version-0", with(v1, 0, 0))
        decodeCase("v1-trailing-byte", v1 + Data([0]))
        decodeCase("v2-trailing-byte", v2 + Data([0]))
        decodeCase("empty", Data())
        // Every truncation, by reference to the golden bytes.
        for (of, base) in [("v1-golden", v1), ("v2-golden", v2)] {
            for length in 0..<base.count {
                var c: [String: Any] = ["id": "\(of)-truncated-\(length)", "kind": "decode", "of": of, "truncateTo": length]
                c.merge(Self.inviteOutcome { () throws(LoopDecodeError) in try LoopInvite.decode(base.prefix(length)) }) { a, _ in a }
                cases.append(c)
            }
        }
        // Offsets into the v1 golden bytes (see `InviteTests`).
        let nameLen = 1 + 16 + 32 + 4 + 8
        let templateByte = nameLen + 1 + 11
        let firstFlags = templateByte + 1
        let secondFlags = firstFlags + 2 + 8
        decodeCase("template-9", with(v1, templateByte, 9))
        decodeCase("template-0", with(v1, templateByte, 0))
        decodeCase("template-custom", with(v1, templateByte, 4))
        decodeCase("two-urgent", with(v1, firstFlags, 1))
        decodeCase("no-urgent", with(v1, secondFlags, 0))
        decodeCase("reserved-key-flag-bits", with(v1, firstFlags, 0xFE))
        decodeCase("label-17-bytes", v1.prefix(firstFlags) + Data([0, 17]) + Data(repeating: 0x41, count: 17) + v1.suffix(from: secondFlags))
        decodeCase("label-empty", v1.prefix(firstFlags) + Data([0, 0]) + v1.suffix(from: secondFlags))
        decodeCase("name-33-bytes", v1.prefix(nameLen) + Data([33]) + Data(repeating: 0x41, count: 33) + v1.suffix(from: nameLen + 1 + 11))
        decodeCase("name-invalid-utf8", with(v1, nameLen + 1, 0xFF))
        decodeCase("name-with-bom", v1.prefix(nameLen) + Data([14, 0xEF, 0xBB, 0xBF]) + v1.suffix(from: nameLen + 1))
        // A repeated label (as an older build might send) is renamed, not rejected.
        let puncture = Data("PUNCTURE".utf8), stopping = Data("STOPPING".utf8)
        var repeated = v1
        repeated.replaceSubrange(try #require(repeated.range(of: puncture)), with: stopping)
        decodeCase("repeated-label-renamed", repeated)
        // v2 starter fields.
        let starterNameAt = 1 + 16 + 32 + 32 + 8 + 8
        decodeCase("starter-name-33-bytes", v2.prefix(starterNameAt) + Data([33]) + Data(repeating: 0x41, count: 33)
            + v2.suffix(from: starterNameAt + 1 + 3))
        decodeCase("starter-name-invalid-utf8", with(v2, starterNameAt + 1, 0xFF))
        let keyAt = 1 + 16 + 32
        for (id, key) in [("all-ff", Data(repeating: 0xFF, count: 32)), ("all-zero", Data(count: 32)),
                          ("seeded", Self.seeded(77, 32))] {
            decodeCase("starter-key-\(id)", v2.prefix(keyAt) + key + v2.suffix(from: keyAt + 32))
        }

        // Pasted text and URLs.
        let url = LoopInvite.url(for: Fixtures.loop).absoluteString
        let b64 = Base64URL.encode(v1)
        for (id, text) in [("url", url), ("url-whitespace", "  \(url)\n"), ("bare", b64), ("bare-tab", "\t\(b64) "),
                           ("not-base64", "not base64 !!"), ("https", "https://example.com/join/AQ"),
                           ("leave", "entercom://leave/AQ"), ("empty", ""), ("v2-url", LoopInvite.url(for: StarterFixtures.memberLoop).absoluteString),
                           ("url-upper-scheme", "ENTERCOM://join/" + b64), ("valid-base64-not-invite", "AQID")] {
            var c: [String: Any] = ["id": "text-\(id)", "kind": "decodeText", "text": text]
            c.merge(Self.inviteOutcome { () throws(LoopDecodeError) in try LoopInvite.decode(text: text) }) { a, _ in a }
            cases.append(c)
        }
        for (id, text) in [("ok", url), ("https", "https://example.com/join/" + b64), ("leave", "entercom://leave/" + b64),
                           ("query", url + "?x=1"), ("upper-host", "entercom://JOIN/" + b64)] {
            guard let parsed = URL(string: text) else { Issue.record("not a URL: \(text)"); continue }
            var c: [String: Any] = ["id": "url-\(id)", "kind": "decodeUrl", "url": text]
            c.merge(Self.inviteOutcome { () throws(LoopDecodeError) in try LoopInvite.decode(url: parsed) }) { a, _ in a }
            cases.append(c)
        }

        // Base64URL both ways.
        for count in 0..<8 {
            let data = Data((0..<count).map { UInt8(0xF8 &+ $0) })
            cases.append(["id": "base64url-encode-\(count)", "kind": "base64url.encode", "data": Self.hex(data),
                          "expect": ["text": Base64URL.encode(data)]])
        }
        for (id, text) in [("a", "a"), ("ab$d", "ab$d"), ("AQ", "AQ"), ("padded", "AQ=="), ("one-pad", "AQ="),
                           ("standard-alphabet", "+/8"), ("url-alphabet", "-_8"), ("nonzero-trailing-bits", "AR"),
                           ("all-padding", "A==="), ("space", "AQ ID"), ("empty", ""), ("v1", b64)] {
            var c: [String: Any] = ["id": "base64url-decode-\(id)", "kind": "base64url.decode", "text": text]
            c["expect"] = ["data": Base64URL.decode(text).map { Self.hex($0) as Any } ?? NSNull()]
            cases.append(c)
        }
        try Fixture(name: "invite", cases: cases).check()
    }

    // MARK: loop-config.json

    @Test func loopConfig() throws {
        var cases: [[String: Any]] = []
        let configs: [(String, LoopConfig)] = [
            ("fixtures", Fixtures.config()),
            ("trek-max", Fixtures.config(name: "", template: .trek, version: .max, editor: NodeID(.max))),
            ("custom-multibyte", Fixtures.config(name: "Café 🚲", template: try Self.customTemplate, version: 0, editor: NodeID(0))),
        ]
        for (id, config) in configs {
            let payload = LoopConfigMessage.payload(config)
            #expect(try LoopConfigMessage.decode(payload) == config)
            cases.append(["id": "payload-\(id)", "kind": "payload", "config": Self.json(config), "payload": Self.hex(payload)])
        }
        #expect(LoopConfigMessage.payload(Fixtures.config()) == InviteTests.golden.suffix(from: 1 + 16 + 32))
        let fixturesPayload = LoopConfigMessage.payload(Fixtures.config())
        func decodeCase(_ id: String, _ payload: Data) {
            var c: [String: Any] = ["id": id, "kind": "decode", "payload": Self.hex(payload)]
            do { c["expect"] = Self.json(try LoopConfigMessage.decode(payload)) } catch { c.merge(Self.decodeError(error)) { a, _ in a } }
            cases.append(c)
        }
        for length in [0, 1, 4, 12, 13, 24, 25, fixturesPayload.count - 1] {
            decodeCase("truncated-\(length)", fixturesPayload.prefix(length))
        }
        decodeCase("trailing-byte", fixturesPayload + Data([0]))
        var trek = LoopConfigMessage.payload(Fixtures.config(template: .trek))
        trek.replaceSubrange(try #require(trek.range(of: Data("REST".utf8))), with: Data("HELP".utf8))
        decodeCase("repeated-label-renamed", trek)

        // Last-writer-wins: every pair, both orders.
        let a = Fixtures.config(name: "A", version: 5, editor: NodeID(1))
        let b = Fixtures.config(name: "B", version: 4, editor: NodeID(9))
        let c = Fixtures.config(name: "C", version: 5, editor: NodeID(1)) // a's stamp: settled by bytes
        let d = Fixtures.config(name: "D", version: 5, editor: NodeID(2)) // a's version: settled by editor
        let e = Fixtures.config(name: "E", version: 5, editor: NodeID(.max)) // editor compared unsigned
        let named: [(String, LoopConfig)] = [("a", a), ("b", b), ("c", c), ("d", d), ("e", e)]
        for (xn, x) in named {
            for (yn, y) in named {
                let merged = LoopConfig.merge(x, y)
                #expect(merged == LoopConfig.merge(y, x))
                cases.append([
                    "id": "merge-\(xn)-\(yn)", "kind": "merge", "a": Self.json(x), "b": Self.json(y),
                    "expect": ["merged": Self.json(merged), "aSupersedesB": x.supersedes(y)],
                ])
            }
        }

        // Applying a received config.
        let current = Fixtures.config(name: "OLD", version: 4, editor: NodeID(5))
        let high = Fixtures.config(version: .max - 10, editor: NodeID(5))
        let applying: [(String, LoopConfig, LoopConfig, NodeID)] = [
            ("accept-next", current, Fixtures.config(name: "NEW", version: 5, editor: NodeID(1)), NodeID(1)),
            ("ignore-older", current, Fixtures.config(name: "STALE", version: 3, editor: NodeID(9)), NodeID(9)),
            ("ignore-same", current, current, NodeID(5)),
            ("editor-mismatch", current, Fixtures.config(name: "FORGED", version: 5, editor: NodeID(9)), NodeID(7)),
            ("accept-jump-1000", current, Fixtures.config(name: "OK", version: 1004, editor: NodeID(1)), NodeID(1)),
            ("version-jump-1001", current, Fixtures.config(name: "NO", version: 1005, editor: NodeID(1)), NodeID(1)),
            ("version-jump-max", current, Fixtures.config(name: "MAX", version: .max, editor: NodeID(1)), NodeID(1)),
            ("accept-max-near-top", high, Fixtures.config(name: "MAX", version: .max, editor: NodeID(1)), NodeID(1)),
            // Same stamp, names canonically equal (NFC vs NFD): Swift's == sees no change.
            ("same-stamp-nfd-name", Fixtures.config(name: "CAF\u{C9}", version: 4, editor: NodeID(5)),
             Fixtures.config(name: "CAFE\u{301}", version: 4, editor: NodeID(5)), NodeID(5)),
            ("same-stamp-nfc-name", Fixtures.config(name: "CAFE\u{301}", version: 4, editor: NodeID(5)),
             Fixtures.config(name: "CAF\u{C9}", version: 4, editor: NodeID(5)), NodeID(5)),
        ]
        for (id, cur, incoming, sender) in applying {
            var cs: [String: Any] = [
                "id": "applying-\(id)", "kind": "applying", "current": Self.json(cur), "incoming": Self.json(incoming),
                "sentBy": Self.h64(sender.raw),
            ]
            do {
                let result = try cur.applying(incoming, sentBy: sender)
                cs["expect"] = ["result": result.map { Self.json($0) as Any } ?? NSNull()]
            } catch {
                cs["error"] = switch error {
                case .editorMismatch: "editorMismatch"
                case .versionJump: "versionJump"
                }
            }
            cases.append(cs)
        }
        try Fixture(name: "loop-config", cases: cases).check()
    }

    // MARK: loop-end.json

    static let endedAtMillis: UInt64 = 1_792_400_000_500
    static let forgerSeed = Data((0..<32).map { UInt8(0x60 &+ $0) })

    /// `s + L` (little-endian): the same signature with a non-canonical S.
    static func malleated(_ signature: Data) -> Data {
        let l: [UInt8] = [
            0xED, 0xD3, 0xF5, 0x5C, 0x1A, 0x63, 0x12, 0x58, 0xD6, 0x9C, 0xF7, 0xA2, 0xDE, 0xF9, 0xDE, 0x14,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10,
        ]
        var out = [UInt8](signature)
        var carry = 0
        for i in 0..<32 {
            let sum = Int(out[32 + i]) + Int(l[i]) + carry
            out[32 + i] = UInt8(sum & 0xFF)
            carry = sum >> 8
        }
        return Data(out)
    }

    /// RFC 8032 (deterministic) Ed25519 signatures, computed with OpenSSL
    /// (`openssl pkeyutl -sign -rawin`) because CryptoKit's signatures are
    /// randomised: they can't be regenerated byte for byte. Each is checked
    /// with CryptoKit below. Tink signs deterministically, so the Kotlin
    /// suite must produce exactly these.
    enum RFC8032 {
        /// RFC 8032 §7.1 TEST 1: the empty message.
        static let test1Seed = InviteTests.hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        static let test1Signature = InviteTests.hex("""
            e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b
            """)
        /// `StarterFixtures.seed` over `signedBytes(Fixtures.loopId, endedAtMillis)`.
        static let starterEnd = InviteTests.hex("""
            e27e8898bd1ba7168d3c8dc340d14ce944312c0142dceb3c82984f10c8249eabf935ccd56b5952f8827bc37fdad2684a572e4508b0b9b1195658577a9838380e
            """)
        /// `forgerSeed` over the same bytes.
        static let forgedEnd = InviteTests.hex("""
            44f47f1f9428a2faa410dcbd6a4141b360684b89acb8b985ac4a1a4453f92815a8f6122dc1dc572ba5c88fef13797576fb957c39a86ac5409ad8d59a2046cd08
            """)
        /// `StarterFixtures.seed` over `signedBytes(otherLoopId, endedAtMillis)`.
        static let otherLoopEnd = InviteTests.hex("""
            661b83f5d3e55d59828ff05864626a29e3534fb195ce7ee37b1d19b4f409fca9486d7746e9b554a41449798b8357df465f892f87c9e6329ed189d585b1e25c0b
            """)
    }

    static let otherLoopId = LoopID(Data((0x10..<0x20).map { UInt8($0) }))!

    @Test func loopEnd() throws {
        var cases: [[String: Any]] = []
        let endedAt = Date(timeIntervalSince1970: TimeInterval(Self.endedAtMillis) / 1000)
        let starterKey = StarterFixtures.signingKey
        let forger = try Curve25519.Signing.PrivateKey(rawRepresentation: Self.forgerSeed)
        for (id, seed) in [("starter", StarterFixtures.seed), ("forger", Self.forgerSeed), ("zero", Data(count: 32)),
                           ("rfc8032-test1", RFC8032.test1Seed)] {
            let key = try Curve25519.Signing.PrivateKey(rawRepresentation: seed)
            cases.append(["id": "public-key-\(id)", "kind": "publicKey", "seed": Self.hex(seed),
                          "expect": ["publicKey": Self.hex(key.publicKey.rawRepresentation)]])
        }
        let test1 = try Curve25519.Signing.PrivateKey(rawRepresentation: RFC8032.test1Seed)
        #expect(test1.publicKey.isValidSignature(RFC8032.test1Signature, for: Data()))
        cases.append(["id": "sign-rfc8032-test1", "kind": "sign", "seed": Self.hex(RFC8032.test1Seed), "message": "",
                      "expect": ["signature": Self.hex(RFC8032.test1Signature)]])

        let signed = LoopEndMessage.signedBytes(loopId: Fixtures.loopId, endedAtMillis: Self.endedAtMillis)
        let otherSigned = LoopEndMessage.signedBytes(loopId: Self.otherLoopId, endedAtMillis: Self.endedAtMillis)
        #expect(starterKey.publicKey.isValidSignature(RFC8032.starterEnd, for: signed))
        #expect(forger.publicKey.isValidSignature(RFC8032.forgedEnd, for: signed))
        #expect(starterKey.publicKey.isValidSignature(RFC8032.otherLoopEnd, for: otherSigned))
        cases.append(["id": "signed-bytes", "kind": "signedBytes", "loopId": Self.hex(Fixtures.loopId.bytes),
                      "endedAtMillis": Self.h64(Self.endedAtMillis), "expect": ["bytes": Self.hex(signed)]])

        // The real payload: CryptoKit signs with fresh randomness each time,
        // so only its layout is pinned; the deterministic payload must verify.
        let live = try LoopEndMessage.payload(ending: StarterFixtures.starterLoop, at: endedAt)
        let payload = live.prefix(24) + RFC8032.starterEnd
        #expect(live.count == LoopEndMessage.payloadSize)
        #expect(try StarterFixtures.memberLoop.verifyEnd(live).loopId == Fixtures.loopId)
        cases.append([
            "id": "payload", "kind": "payload", "seed": Self.hex(StarterFixtures.seed),
            "loop": Self.json(StarterFixtures.memberLoop), "endedAtMillis": Self.h64(Self.endedAtMillis),
            "expect": ["payload": Self.hex(payload)],
        ])

        func verify(_ id: String, _ payload: Data, loop: Loop = StarterFixtures.memberLoop) {
            var c: [String: Any] = ["id": "verify-\(id)", "kind": "verify", "loop": Self.json(loop), "payload": Self.hex(payload)]
            do {
                let end = try loop.verifyEnd(payload)
                c["expect"] = ["loopId": Self.hex(end.loopId.bytes), "endedAtMillis": Self.ms(end.endedAt), "endedBy": end.endedBy]
            } catch {
                c["error"] = switch error {
                case .malformed: "malformed"
                case .noStarter: "noStarter"
                case .wrongLoop: "wrongLoop"
                case .badSignature: "badSignature"
                }
            }
            cases.append(c)
        }
        verify("ok", payload)
        verify("ok-on-the-starters-phone", payload, loop: StarterFixtures.starterLoop)
        verify("forged-by-a-member-key", payload.prefix(24) + RFC8032.forgedEnd)
        func flipped(_ i: Int) -> Data {
            var d = payload
            d[i] ^= 0x01
            return d
        }
        verify("tampered-loop-id", flipped(0))
        verify("tampered-ended-at", flipped(20))
        verify("tampered-signature-r", flipped(30))
        verify("tampered-signature-s", flipped(payload.count - 1))
        verify("non-canonical-s", payload.prefix(24) + Self.malleated(RFC8032.starterEnd))
        verify("wrong-loop", Self.otherLoopId.bytes + payload.dropFirst(16).prefix(8) + RFC8032.otherLoopEnd)
        verify("signature-for-another-loop", payload.prefix(24) + RFC8032.otherLoopEnd)
        verify("length-87", payload.dropLast())
        verify("length-89", payload + Data([0]))
        verify("empty", Data())
        verify("unsigned", payload.prefix(24) + Data(count: 64))
        verify("no-starter", payload, loop: Fixtures.loop)
        verify("no-starter-and-malformed", Data([1]), loop: Fixtures.loop)
        // Starter keys CryptoKit accepts at decode time but that aren't curve points.
        for (id, key) in [("all-ff", Data(repeating: 0xFF, count: 32)), ("all-zero", Data(count: 32))] {
            let junk = try LoopStarter(publicKey: key, nodeId: StarterFixtures.node, name: "ANA", startedAtMillis: 0)
            verify("starter-key-\(id)", payload, loop: Loop(loopId: Fixtures.loopId, key: Fixtures.key, config: Fixtures.config(), starter: junk))
        }
        try Fixture(name: "loop-end", cases: cases).check()
    }

    // MARK: pairing.json

    static let codeText = "K7QM-4XRD-P2AB"
    static let nonce = Data([1, 2, 3, 4, 5, 6, 7, 8])
    static let joinerSeed = Data((0..<32).map { UInt8(0x70 &+ $0) })
    static let inviterSeed = Data((0..<32).map { UInt8(0x90 &+ $0) })

    static func pairingError(_ e: PairingError) -> String {
        switch e {
        case .expired: "expired"
        case .locked: "locked"
        case .used: "used"
        case .busy: "busy"
        case .malformed: "malformed"
        case .authFailed: "authFailed"
        }
    }

    @Test func pairing() throws {
        var cases: [[String: Any]] = []

        // PairingCode
        for typed in ["K7QM-4XRD-P2AB", "K7QM4XRDP2AB", "k7qm 4xrd p2ab", " K7QM 4XRD P2AB\n", "K7QM–4XRD—P2AB",
                      "OILo-il00-0000", "K7QM4XRDP2A", "K7QM4XRDP2ABC", "K7QM4XRDP2AU", "K7QM4XRDP2A*", "", "k7qm_4xrd_p2ab",
                      "ZZZZ-ZZZZ-ZZZZ", "0000-0000-0000", "K7QM\t4XRD\u{00A0}P2AB", "K7QM-4XRD-P2Aß",
                      // Unicode White_Space (Swift's isWhitespace), not Java's.
                      "K7QM\u{0085}4XRD\u{3000}P2AB", "K7QM\u{001F}4XRDP2AB", "K7QM\u{200B}4XRDP2AB", "ı7QM4XRDP2AB",
                      "K7QM\u{2028}4XRD\u{202F}P2AB"] {
            var c: [String: Any] = ["id": "code-parse-\(cases.count)", "kind": "code.parse", "typed": typed]
            if let code = PairingCode(typed) {
                c["expect"] = ["value": code.value, "bits": Self.h64(code.bits), "grouped": code.grouped]
            } else {
                c["expect"] = NSNull()
            }
            cases.append(c)
        }
        for bits: UInt64 in [0, 1, 31, 10 << 55, 12345, 1 << 59, 1 << 60 - 1, .max, 0x0123_4567_89AB_CDEF] {
            let code = PairingCode(bits: bits)
            cases.append(["id": "code-bits-\(Self.h64(bits))", "kind": "code.fromBits", "bits": Self.h64(bits),
                          "expect": ["value": code.value, "bits": Self.h64(code.bits), "grouped": code.grouped]])
        }
        var rng = SeededRNG(state: 42)
        let generated = (0..<5).map { _ in PairingCode.generate(using: &rng).value }
        cases.append(["id": "code-generate-splitmix-42", "kind": "code.generate", "splitMixState": Self.h64(42),
                      "expect": ["values": generated]])

        // PBKDF2 and the secret
        let rfc = try PairingSecret.pbkdf2(password: Data("passwd".utf8), salt: Data("salt".utf8), iterations: 1, length: 64)
        cases.append(["id": "pbkdf2-rfc7914", "kind": "pbkdf2", "password": "passwd", "salt": Self.hex(Data("salt".utf8)),
                      "iterations": 1, "length": 64, "expect": ["output": Self.hex(rfc)]])
        let code = try #require(PairingCode(Self.codeText))
        for (iterations, slow) in [(1000, false), (600_000, true)] {
            let salt = PairingSecret.saltPrefix + Self.nonce
            let kc = try PairingSecret.pbkdf2(password: Data(code.value.utf8), salt: salt, iterations: UInt32(iterations), length: 32)
            cases.append(["id": "pbkdf2-code-\(iterations)", "kind": "pbkdf2", "password": code.value, "salt": Self.hex(salt),
                          "iterations": iterations, "length": 32, "slow": slow, "expect": ["output": Self.hex(kc)]])
        }
        let secrets: [(String, String, Data, UInt32, Bool)] = [
            ("fast", Self.codeText, Self.nonce, 1000, false),
            ("fast-other-code", "K7QM-4XRD-P2AC", Self.nonce, 1000, false),
            ("fast-other-nonce", Self.codeText, Data(repeating: 9, count: 8), 1000, false),
            ("production", Self.codeText, Self.nonce, PairingSecret.defaultIterations, true),
        ]
        for (id, text, nonce, iterations, slow) in secrets {
            let secret = PairingSecret(code: try #require(PairingCode(text)), nonce: nonce, iterations: iterations)
            cases.append([
                "id": "secret-\(id)", "kind": "secret", "code": text, "nonce": Self.hex(nonce), "iterations": Int(iterations),
                "slow": slow,
                "expect": ["kc": Self.hex(Self.bytes(secret.kc)), "pairingTag": Self.hex(secret.pairingTag),
                           "advertisement": Self.hex(secret.advertisement)],
            ])
        }
        let secret = PairingSecret(code: code, nonce: Self.nonce, iterations: 1000)
        #expect(Self.hex(secret.pairingTag) == "739a07e2")
        for (id, data) in [("twelve", secret.advertisement), ("eleven", secret.advertisement.prefix(11)),
                           ("thirteen", secret.advertisement + Data([0])), ("empty", Data())] {
            var c: [String: Any] = ["id": "advertisement-\(id)", "kind": "advertisement.parse", "data": Self.hex(data)]
            if let parsed = PairingSecret.parseAdvertisement(data) {
                c["expect"] = ["nonce": Self.hex(parsed.nonce), "pairingTag": Self.hex(parsed.pairingTag)]
            } else {
                c["expect"] = NSNull()
            }
            cases.append(c)
        }

        // The handshake with fixed ephemeral keys and a fixed GCM nonce.
        for (id, loop) in [("v1", Fixtures.loop), ("v2", StarterFixtures.memberLoop)] {
            let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Self.joinerSeed)
            let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Self.inviterSeed)
            let pubA = a.publicKey.rawRepresentation, pubB = b.publicKey.rawRepresentation
            let shared = try b.sharedSecretFromKeyAgreement(with: a.publicKey)
            #expect(Self.bytes(shared) == Self.bytes(try a.sharedSecretFromKeyAgreement(with: b.publicKey)))
            let kp = PairingCrypto.sessionKey(shared: shared, kc: secret.kc, a: pubA, b: pubB)
            let invite = LoopInvite.encode(loop)
            let gcmNonce = Self.seeded(300, 12)
            let sealed = try AES.GCM.seal(invite, using: kp, nonce: AES.GCM.Nonce(data: gcmNonce))
            let pair2 = pubB + (try #require(sealed.combined))
            let joiner = PairingJoiner(secret: secret, ephemeral: a)
            #expect(joiner.pair1 == pubA)
            let (joined, pair3) = try joiner.receivePair2(pair2)
            #expect(joined == loop)
            #expect(pair3 == PairingCrypto.confirmation(kp))
            // The inviter's PAIR2 (random GCM nonce) opens the same way.
            var inviter = PairingInviter(loop: loop, secret: secret, issuedAt: Date(timeIntervalSince1970: 0))
            let (realPair2, session) = try inviter.receivePair1(pubA, now: Date(timeIntervalSince1970: 1), ephemeral: b)
            #expect(realPair2.prefix(32) == pubB)
            try inviter.receivePair3(try joiner.receivePair2(realPair2).pair3, session: session, now: Date(timeIntervalSince1970: 2))
            cases.append([
                "id": "handshake-\(id)", "kind": "handshake", "code": Self.codeText, "nonce": Self.hex(Self.nonce),
                "iterations": 1000, "joinerPrivate": Self.hex(Self.joinerSeed), "inviterPrivate": Self.hex(Self.inviterSeed),
                "invite": Self.hex(invite), "gcmNonce": Self.hex(gcmNonce), "loop": Self.json(loop),
                "expect": [
                    "kc": Self.hex(Self.bytes(secret.kc)), "a": Self.hex(pubA), "b": Self.hex(pubB),
                    "shared": Self.hex(Self.bytes(shared)), "kp": Self.hex(Self.bytes(kp)),
                    "pair1": Self.hex(pubA), "pair2": Self.hex(pair2), "pair3": Self.hex(pair3),
                ],
            ])
        }

        // The joiner's view of bad PAIR2s (joiner = fixed key, right code).
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Self.joinerSeed)
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Self.inviterSeed)
        let shared = try b.sharedSecretFromKeyAgreement(with: a.publicKey)
        let kp = PairingCrypto.sessionKey(shared: shared, kc: secret.kc, a: a.publicKey.rawRepresentation, b: b.publicKey.rawRepresentation)
        let goodPair2 = b.publicKey.rawRepresentation
            + (try #require(try AES.GCM.seal(InviteTests.golden, using: kp, nonce: AES.GCM.Nonce(data: Self.seeded(300, 12))).combined))
        let swappedKp = PairingCrypto.sessionKey(shared: shared, kc: secret.kc, a: b.publicKey.rawRepresentation, b: a.publicKey.rawRepresentation)
        let swappedPair2 = b.publicKey.rawRepresentation
            + (try #require(try AES.GCM.seal(InviteTests.golden, using: swappedKp, nonce: AES.GCM.Nonce(data: Self.seeded(300, 12))).combined))
        let garbageInvite = b.publicKey.rawRepresentation
            + (try #require(try AES.GCM.seal(Data([9, 9, 9]), using: kp, nonce: AES.GCM.Nonce(data: Self.seeded(301, 12))).combined))
        func joinerCase(_ id: String, _ pair2: Data, code: String = Self.codeText, joinerNonce: Data = Self.nonce) throws {
            let joinerSecret = PairingSecret(code: try #require(PairingCode(code)), nonce: joinerNonce, iterations: 1000)
            let joiner = PairingJoiner(secret: joinerSecret, ephemeral: a)
            var c: [String: Any] = [
                "id": "joiner-\(id)", "kind": "joiner.receivePair2", "code": code, "nonce": Self.hex(joinerNonce),
                "iterations": 1000, "joinerPrivate": Self.hex(Self.joinerSeed), "pair2": Self.hex(pair2),
            ]
            do {
                let (loop, pair3) = try joiner.receivePair2(pair2)
                c["expect"] = ["loop": Self.json(loop), "pair3": Self.hex(pair3)]
            } catch { c["error"] = Self.pairingError(error) }
            cases.append(c)
        }
        try joinerCase("ok", goodPair2)
        for index in [0, 31, 32, 43, 44, goodPair2.count / 2, goodPair2.count - 1] {
            var tampered = goodPair2
            tampered[index] ^= 0x01
            try joinerCase("tampered-\(index)", tampered)
        }
        try joinerCase("length-59", goodPair2.prefix(59))
        try joinerCase("length-60", goodPair2.prefix(60))
        try joinerCase("wrong-code", goodPair2, code: "K7QM-4XRD-P2AC")
        try joinerCase("wrong-nonce", goodPair2, joinerNonce: Data(count: 8))
        try joinerCase("transcript-order-swapped", swappedPair2)
        try joinerCase("not-an-invite", garbageInvite)
        try joinerCase("zero-inviter-key", Data(count: 32) + goodPair2.dropFirst(32))
        try joinerCase("low-order-inviter-key", Data([1] + [UInt8](repeating: 0, count: 31)) + goodPair2.dropFirst(32))
        for (id, key) in Self.nonCanonicalKeys {
            try joinerCase("inviter-key-\(id)", key + goodPair2.dropFirst(32))
        }

        // The inviter's view of PAIR1s (inviter = fixed key).
        let pair1s: [(String, Data)] = [("ok", a.publicKey.rawRepresentation), ("length-31", Data(count: 31)), ("length-33", Data(count: 33)),
                            ("zero-key", Data(count: 32)), ("low-order-key", Data([1] + [UInt8](repeating: 0, count: 31)))]
            + Self.nonCanonicalKeys.map { ("key-\($0.0)", $0.1) }
        for (id, pair1) in pair1s {
            var inviter = PairingInviter(loop: Fixtures.loop, secret: secret, issuedAt: Date(timeIntervalSince1970: 0))
            var c: [String: Any] = [
                "id": "inviter-\(id)", "kind": "inviter.receivePair1", "code": Self.codeText, "nonce": Self.hex(Self.nonce),
                "iterations": 1000, "inviterPrivate": Self.hex(Self.inviterSeed), "pair1": Self.hex(pair1),
                "loop": Self.json(Fixtures.loop),
            ]
            do {
                let (pair2, _) = try inviter.receivePair1(pair1, now: Date(timeIntervalSince1970: 1), ephemeral: b)
                c["expect"] = ["b": Self.hex(pair2.prefix(32)), "pair2Length": pair2.count, "failedAttempts": inviter.failedAttempts]
            } catch {
                c["error"] = Self.pairingError(error)
                c["failedAttempts"] = inviter.failedAttempts
            }
            cases.append(c)
        }

        // Frames
        let reasons: [PairingError] = [.busy, .expired, .locked, .used, .malformed, .authFailed]
        var frames: [(String, PairingFrame)] = [
            ("pair1", .pair1(a.publicKey.rawRepresentation)), ("pair2", .pair2(goodPair2)),
            ("pair3", .pair3(Data(repeating: 0x33, count: 32))), ("pair1-one-byte", .pair1(Data([7]))),
        ]
        frames += reasons.map { ("refused-\(Self.pairingError($0))", PairingFrame.refused($0)) }
        for (id, frame) in frames {
            cases.append(["id": "frame-encode-\(id)", "kind": "frame.encode", "frame": Self.frameJSON(frame),
                          "expect": ["bytes": Self.hex(frame.encoded)]])
        }
        let rawFrames: [(String, Data)] = [
            ("pair1", Data([1, 0xAA, 0xBB])), ("pair2", Data([2, 1])), ("pair3", Data([3]) + Data(count: 32)),
            ("refused-busy", Data([4, 1])), ("refused-auth-failed", Data([4, 6])),
            ("empty", Data()), ("pair1-empty", Data([1])), ("pair2-empty", Data([2])), ("pair3-empty", Data([3])),
            ("refused-no-reason", Data([4])), ("refused-reason-0", Data([4, 0])), ("refused-reason-7", Data([4, 7])),
            ("refused-two-bytes", Data([4, 1, 1])), ("kind-0", Data([0, 1])), ("kind-5", Data([5, 1])), ("kind-255", Data([255])),
        ]
        for (id, data) in rawFrames {
            var c: [String: Any] = ["id": "frame-decode-\(id)", "kind": "frame.decode", "bytes": Self.hex(data)]
            do { c["expect"] = Self.frameJSON(try PairingFrame.decode(data)) } catch { c["error"] = Self.pairingError(error) }
            cases.append(c)
        }
        try Fixture(name: "pairing", cases: cases).check()
    }

    /// X25519 u-coordinates that are non-canonical or low order: the top
    /// bit set, u = p and u = p + 1 (both platforms must agree on each).
    static let nonCanonicalKeys: [(String, Data)] = [
        ("zero-top-bit", Data(count: 31) + Data([0x80])),
        ("one-top-bit", Data([1]) + Data(count: 30) + Data([0x80])),
        ("u-equals-p", Data([0xED]) + Data(repeating: 0xFF, count: 30) + Data([0x7F])),
        ("u-equals-p-plus-1", Data([0xEE]) + Data(repeating: 0xFF, count: 30) + Data([0x7F])),
        ("seeded-top-bit", { var d = Fixture.seededBytes(seed: 500, count: 32); d[31] |= 0x80; return d }()),
    ]

    static func frameJSON(_ frame: PairingFrame) -> [String: Any] {
        switch frame {
        case .pair1(let body): ["type": "pair1", "body": hex(body)]
        case .pair2(let body): ["type": "pair2", "body": hex(body)]
        case .pair3(let body): ["type": "pair3", "body": hex(body)]
        case .refused(let reason): ["type": "refused", "reason": pairingError(reason)]
        }
    }
}
