import CryptoKit
import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// Deterministic RNG for code generation tests (SplitMix64).
struct SeededRNG: RandomNumberGenerator {
    var state: UInt64
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

@Suite struct PairingCodeTests {
    @Test func generatesTwelveCrockfordCharacters() {
        var rng = SeededRNG(state: 1)
        var seen = Set<String>()
        for _ in 0..<200 {
            let code = PairingCode.generate(using: &rng)
            #expect(code.value.count == 12)
            #expect(code.value.allSatisfy { "0123456789ABCDEFGHJKMNPQRSTVWXYZ".contains($0) })
            #expect(code.bits < 1 << 60)
            seen.insert(code.value)
        }
        #expect(seen.count == 200)
        var a = SeededRNG(state: 42), b = SeededRNG(state: 42)
        #expect(PairingCode.generate(using: &a) == PairingCode.generate(using: &b))
    }

    @Test func bitsMapToBase32MostSignificantFirst() {
        #expect(PairingCode(bits: 0).value == "000000000000")
        #expect(PairingCode(bits: 1 << 60 - 1).value == "ZZZZZZZZZZZZ")
        #expect(PairingCode(bits: 31).value == "00000000000Z")
        #expect(PairingCode(bits: 10 << 55).value == "A00000000000")
        for bits: UInt64 in [0, 1, 12345, 1 << 59, 1 << 60 - 1] {
            #expect(PairingCode(PairingCode(bits: bits).value)?.bits == bits)
        }
    }

    @Test func groupsForDisplay() {
        #expect(PairingCode("K7QM4XRDP2AB")?.grouped == "K7QM-4XRD-P2AB")
        #expect(PairingCode("K7QM4XRDP2AB")?.description == "K7QM-4XRD-P2AB")
    }

    @Test func normalisesWhatPeopleType() {
        let canonical = PairingCode("K7QM4XRDP2AB")
        #expect(canonical != nil)
        #expect(PairingCode("k7qm-4xrd-p2ab") == canonical)
        #expect(PairingCode(" K7QM 4XRD P2AB\n") == canonical)
        #expect(PairingCode("K7QM–4XRD—P2AB") == canonical) // en/em dashes from autocorrect
        // Crockford look-alikes: O→0, I/L→1.
        #expect(PairingCode("OILo-il00-0000")?.value == "011011000000")
    }

    @Test func rejectsOtherInput() {
        #expect(PairingCode("K7QM4XRDP2A") == nil) // 11
        #expect(PairingCode("K7QM4XRDP2ABC") == nil) // 13
        #expect(PairingCode("K7QM4XRDP2AU") == nil) // U is not Crockford
        #expect(PairingCode("K7QM4XRDP2A*") == nil)
        #expect(PairingCode("") == nil)
    }
}

@Suite struct PairingSecretTests {
    static let code = PairingCode("K7QM-4XRD-P2AB")!
    static let nonce = Data([1, 2, 3, 4, 5, 6, 7, 8])

    static func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
    static func bytes<K: ContiguousBytes>(_ key: K) -> Data { key.withUnsafeBytes { Data($0) } }

    @Test func pbkdf2MatchesRFC7914Vector() throws {
        let out = try PairingSecret.pbkdf2(password: Data("passwd".utf8), salt: Data("salt".utf8), iterations: 1, length: 64)
        #expect(Self.hex(out) == "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"
            + "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783")
    }

    @Test func derivesKcAndPairingTagWithThePerCodeNonce() {
        // Expected values from Python's hashlib/hmac, salt "entercom-pair-v1" · nonce.
        let fast = PairingSecret(code: Self.code, nonce: Self.nonce, iterations: 1000)
        #expect(fast.nonce == Self.nonce)
        #expect(Self.hex(Self.bytes(fast.kc)) == "abe43fcc9349249d05fb6504648928e638a4709d631bec6cf8ea1108d6e4e1c8")
        #expect(Self.hex(fast.pairingTag) == "739a07e2")
        #expect(PairingSecret(code: PairingCode("k7qm4xrdp2ab")!, nonce: Self.nonce, iterations: 1000).pairingTag == fast.pairingTag)
        #expect(PairingSecret(code: PairingCode("K7QM4XRDP2AC")!, nonce: Self.nonce, iterations: 1000).pairingTag != fast.pairingTag)
        // Same code, another nonce: unrelated Kc and tag (no table reuse across codes).
        let other = PairingSecret(code: Self.code, nonce: Data(repeating: 9, count: 8), iterations: 1000)
        #expect(other.pairingTag != fast.pairingTag)
        #expect(Self.bytes(other.kc) != Self.bytes(fast.kc))
    }

    @Test func advertisementIsNonceThenTag() throws {
        let secret = PairingSecret(code: Self.code, nonce: Self.nonce, iterations: 1000)
        #expect(PairingSecret.nonceSize == 8)
        #expect(secret.advertisement == Self.nonce + secret.pairingTag)
        let parsed = try #require(PairingSecret.parseAdvertisement(secret.advertisement))
        #expect(parsed.nonce == Self.nonce)
        #expect(parsed.pairingTag == secret.pairingTag)
        #expect(secret.matches(advertisement: secret.advertisement))
        #expect(!PairingSecret(code: PairingCode("K7QM4XRDP2AC")!, nonce: Self.nonce, iterations: 1000)
            .matches(advertisement: secret.advertisement))
        #expect(PairingSecret.parseAdvertisement(secret.advertisement.prefix(11)) == nil)
        #expect(PairingSecret.parseAdvertisement(secret.advertisement + Data([0])) == nil)
    }

    @Test func noncesAreRandomPerCode() {
        let a = PairingSecret.randomNonce(), b = PairingSecret.randomNonce()
        #expect(a.count == 8 && b.count == 8)
        #expect(a != b)
    }

    @Test func defaultIsSixHundredThousandIterations() {
        #expect(PairingSecret.defaultIterations == 600_000)
        let clock = ContinuousClock()
        var secret: PairingSecret?
        let elapsed = clock.measure { secret = PairingSecret(code: Self.code, nonce: Self.nonce) }
        print("PBKDF2-HMAC-SHA256 × 600 000: \(elapsed)")
        #expect(Self.hex(Self.bytes(secret!.kc)) == "d35ae0bee7dc99c787eb21e9e3bf462d77cc87097c1eebea0baa3844fe595699")
        #expect(Self.hex(secret!.pairingTag) == "7e503080")
    }
}

@Suite struct PairingHandshakeTests {
    static let code = PairingCode("K7QM-4XRD-P2AB")!
    static let nonce = Data([1, 2, 3, 4, 5, 6, 7, 8])
    static let secret = PairingSecret(code: code, nonce: nonce, iterations: 1000)
    static let wrongSecret = PairingSecret(code: PairingCode("K7QM-4XRD-P2AC")!, nonce: nonce, iterations: 1000)
    static let t0 = Date(timeIntervalSince1970: 1_760_000_000)
    static let timeout = PairingInviter.defaultPendingTimeout

    static func inviter() -> PairingInviter {
        PairingInviter(loop: Fixtures.loop, secret: secret, issuedAt: t0)
    }

    static func at(_ seconds: TimeInterval) -> Date { t0.addingTimeInterval(seconds) }

    @Test func happyPathDeliversTheIdenticalLoop() throws {
        var inviter = Self.inviter()
        #expect(inviter.pairingTag == Self.secret.pairingTag)
        #expect(inviter.advertisement == Self.secret.advertisement)
        #expect(inviter.joinedCount == 0)
        let joiner = PairingJoiner(secret: Self.secret)

        let pair1 = joiner.pair1
        #expect(pair1.count == 32)
        let (pair2, session) = try inviter.receivePair1(pair1, now: Self.at(30))
        #expect(pair2.count == 32 + 12 + LoopInvite.encode(Fixtures.loop).count + 16)
        let (loop, pair3) = try joiner.receivePair2(pair2)
        #expect(loop == Fixtures.loop)
        #expect(loop.keyData == Fixtures.keyBytes)
        #expect(pair3.count == 32)
        try inviter.receivePair3(pair3, session: session, now: Self.at(31))
        #expect(inviter.status(now: Self.at(31)) == .used)
        #expect(inviter.joinedCount == 1)
    }

    @Test func pendingTimeoutIsFifteenSecondsAndInjectable() throws {
        #expect(PairingInviter.defaultPendingTimeout == 15)
        var inviter = PairingInviter(loop: Fixtures.loop, secret: Self.secret, issuedAt: Self.t0, pendingTimeout: 2)
        _ = try inviter.receivePair1(PairingJoiner(secret: Self.secret).pair1, now: Self.t0)
        #expect(throws: PairingError.busy) {
            try inviter.receivePair1(PairingJoiner(secret: Self.secret).pair1, now: Self.at(1.9))
        }
        _ = try inviter.receivePair1(PairingJoiner(secret: Self.secret).pair1, now: Self.at(2))
    }

    @Test func wrongCodeFailsAndCountsAnAttempt() throws {
        var inviter = Self.inviter()
        let impostor = PairingJoiner(secret: Self.wrongSecret)
        let (pair2, _) = try inviter.receivePair1(impostor.pair1, now: Self.t0)
        #expect(throws: PairingError.authFailed) { try impostor.receivePair2(pair2) }
        #expect(inviter.failedAttempts == 1)
        #expect(inviter.status(now: Self.t0) == .open)

        // The impostor never answers; its handshake holds the code until it
        // times out, then the right person gets in.
        let joiner = PairingJoiner(secret: Self.secret)
        #expect(throws: PairingError.busy) { try inviter.receivePair1(joiner.pair1, now: Self.at(1)) }
        let (pair2b, session) = try inviter.receivePair1(joiner.pair1, now: Self.at(Self.timeout))
        let (loop, pair3) = try joiner.receivePair2(pair2b)
        try inviter.receivePair3(pair3, session: session, now: Self.at(Self.timeout))
        #expect(loop == Fixtures.loop)
        #expect(inviter.joinedCount == 1)
    }

    @Test func wrongPair3EndsTheSession() throws {
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2, session) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        #expect(throws: PairingError.authFailed) {
            try inviter.receivePair3(Data(count: 32), session: session, now: Self.t0)
        }
        #expect(inviter.status(now: Self.t0) == .open)
        #expect(inviter.failedAttempts == 1)
        // One PAIR3 per session: the right one no longer counts…
        let (_, pair3) = try joiner.receivePair2(pair2)
        #expect(throws: PairingError.authFailed) { try inviter.receivePair3(pair3, session: session, now: Self.t0) }
        // …and the code is free for a new handshake straight away.
        _ = try inviter.receivePair1(PairingJoiner(secret: Self.secret).pair1, now: Self.t0)
    }

    @Test func fiveFailuresLockTheCode() throws {
        var inviter = Self.inviter()
        for attempt in 1...5 {
            let impostor = PairingJoiner(secret: Self.wrongSecret)
            let now = Self.at(Double(attempt - 1) * Self.timeout)
            let (pair2, _) = try inviter.receivePair1(impostor.pair1, now: now)
            #expect(throws: PairingError.authFailed) { try impostor.receivePair2(pair2) }
            #expect(inviter.failedAttempts == attempt)
        }
        let later = Self.at(5 * Self.timeout)
        #expect(inviter.status(now: later) == .locked)
        let joiner = PairingJoiner(secret: Self.secret)
        #expect(throws: PairingError.locked) { try inviter.receivePair1(joiner.pair1, now: later) }
    }

    @Test func anHonestFifthAttemptSucceeds() throws {
        var inviter = Self.inviter()
        for attempt in 0..<4 {
            _ = try inviter.receivePair1(PairingJoiner(secret: Self.wrongSecret).pair1, now: Self.at(Double(attempt) * Self.timeout))
        }
        let now = Self.at(4 * Self.timeout)
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2, session) = try inviter.receivePair1(joiner.pair1, now: now)
        // The fifth charge locks the code for new handshakes, but this one
        // already has the invite, so its PAIR3 must land.
        #expect(inviter.status(now: now) == .locked)
        let (loop, pair3) = try joiner.receivePair2(pair2)
        try inviter.receivePair3(pair3, session: session, now: now.addingTimeInterval(1))
        #expect(loop == Fixtures.loop)
        #expect(inviter.status(now: now.addingTimeInterval(1)) == .used)
        #expect(inviter.joinedCount == 1)
    }

    @Test func codeExpiresAfterTenMinutes() throws {
        var inviter = Self.inviter()
        #expect(PairingInviter.validity == 600)
        #expect(inviter.status(now: Self.at(600)) == .expired)
        #expect(throws: PairingError.expired) {
            try inviter.receivePair1(PairingJoiner(secret: Self.secret).pair1, now: Self.at(601))
        }
    }

    @Test func pair3AfterExpiryForAnInTimeSessionSucceeds() throws {
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2, session) = try inviter.receivePair1(joiner.pair1, now: Self.at(599))
        #expect(inviter.status(now: Self.at(600)) == .expired)
        let (_, pair3) = try joiner.receivePair2(pair2)
        try inviter.receivePair3(pair3, session: session, now: Self.at(601))
        #expect(inviter.status(now: Self.at(601)) == .used)
        #expect(inviter.joinedCount == 1)
    }

    @Test func aReplayedPair1CannotKillAnHonestSession() throws {
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2, session) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        // A bystander re-sends the honest A it overheard.
        #expect(throws: PairingError.busy) { try inviter.receivePair1(joiner.pair1, now: Self.at(1)) }
        #expect(inviter.failedAttempts == 1) // busy isn't charged
        let (_, pair3) = try joiner.receivePair2(pair2)
        try inviter.receivePair3(pair3, session: session, now: Self.at(2))
        #expect(inviter.joinedCount == 1)
    }

    @Test func concurrentPair1IsRejectedWhileOneIsPending() throws {
        var inviter = Self.inviter()
        let first = PairingJoiner(secret: Self.secret)
        let second = PairingJoiner(secret: Self.secret)
        let (pair2a, sessionA) = try inviter.receivePair1(first.pair1, now: Self.t0)
        #expect(throws: PairingError.busy) { try inviter.receivePair1(second.pair1, now: Self.at(Self.timeout - 0.1)) }

        // Once the first times out, the second takes the slot; the first
        // session is gone.
        let (pair2b, sessionB) = try inviter.receivePair1(second.pair1, now: Self.at(Self.timeout))
        #expect(throws: PairingError.authFailed) {
            try inviter.receivePair3(try first.receivePair2(pair2a).pair3, session: sessionA, now: Self.at(Self.timeout))
        }
        try inviter.receivePair3(try second.receivePair2(pair2b).pair3, session: sessionB, now: Self.at(Self.timeout + 1))
        #expect(inviter.joinedCount == 1)
    }

    @Test func aLateButUnreplacedPair3StillLands() throws {
        // The joiner confirms on screen before sending PAIR3 and may take
        // longer than the timeout. Nothing replaced its session, and it
        // already holds the invite, so the code is used up.
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2, session) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        let (_, pair3) = try joiner.receivePair2(pair2)
        try inviter.receivePair3(pair3, session: session, now: Self.at(5 * Self.timeout))
        #expect(inviter.status(now: Self.at(5 * Self.timeout)) == .used)
    }

    @Test func codeIsSingleUse() throws {
        var inviter = Self.inviter()
        let first = PairingJoiner(secret: Self.secret)
        let second = PairingJoiner(secret: Self.secret)
        let (pair2a, sessionA) = try inviter.receivePair1(first.pair1, now: Self.t0)
        try inviter.receivePair3(try first.receivePair2(pair2a).pair3, session: sessionA, now: Self.t0)

        // No new handshake can start…
        #expect(throws: PairingError.used) { try inviter.receivePair1(second.pair1, now: Self.at(Self.timeout)) }
        // …and replaying the winning PAIR3 changes nothing.
        #expect(throws: PairingError.used) {
            try inviter.receivePair3(try first.receivePair2(pair2a).pair3, session: sessionA, now: Self.t0)
        }
        #expect(inviter.joinedCount == 1)
    }

    @Test func tamperedPair2Fails() throws {
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2, _) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        for index in [0, 31, 32, 43, 44, pair2.count / 2, pair2.count - 1] {
            var tampered = pair2
            tampered[index] ^= 0x01
            #expect(throws: PairingError.authFailed, "byte \(index)") { try joiner.receivePair2(tampered) }
        }
        #expect(throws: PairingError.malformed) { try joiner.receivePair2(pair2.prefix(59)) }
    }

    @Test func malformedPair1IsRejectedWithoutCharge() {
        var inviter = Self.inviter()
        #expect(throws: PairingError.malformed) { try inviter.receivePair1(Data(count: 31), now: Self.t0) }
        #expect(throws: PairingError.malformed) { try inviter.receivePair1(Data(count: 33), now: Self.t0) }
        #expect(inviter.failedAttempts == 0)
    }

    @Test func pair2IsBoundToTheJoinersKey() throws {
        // An active relay that swaps in its own PAIR1 gets a PAIR2 the real
        // joiner can't open.
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let other = PairingJoiner(secret: Self.secret)
        let (pair2ForOther, _) = try inviter.receivePair1(other.pair1, now: Self.t0)
        #expect(throws: PairingError.authFailed) { try joiner.receivePair2(pair2ForOther) }
    }

    @Test func transcriptOrderIsBound() throws {
        // Kp's info is "entercom-pair" · A · B: a PAIR2 sealed with B · A fails.
        let joinerKey = Curve25519.KeyAgreement.PrivateKey()
        let joiner = PairingJoiner(secret: Self.secret, ephemeral: joinerKey)
        let inviterKey = Curve25519.KeyAgreement.PrivateKey()
        let a = joinerKey.publicKey.rawRepresentation
        let b = inviterKey.publicKey.rawRepresentation
        let shared = try inviterKey.sharedSecretFromKeyAgreement(with: joinerKey.publicKey)

        let swapped = PairingCrypto.sessionKey(shared: shared, kc: Self.secret.kc, a: b, b: a)
        let box = try AES.GCM.seal(LoopInvite.encode(Fixtures.loop), using: swapped)
        #expect(throws: PairingError.authFailed) { try joiner.receivePair2(b + box.combined!) }

        let right = PairingCrypto.sessionKey(shared: shared, kc: Self.secret.kc, a: a, b: b)
        let good = try AES.GCM.seal(LoopInvite.encode(Fixtures.loop), using: right)
        #expect(try joiner.receivePair2(b + good.combined!).loop == Fixtures.loop)
    }


    @Test func pair3FromAnotherSessionIsRejected() throws {
        // Same code, another inviter (or an older run): its session isn't ours.
        var inviter = Self.inviter()
        var other = Self.inviter()
        let a = PairingJoiner(secret: Self.secret)
        let b = PairingJoiner(secret: Self.secret)
        let (pair2a, _) = try inviter.receivePair1(a.pair1, now: Self.t0)
        let (pair2b, sessionB) = try other.receivePair1(b.pair1, now: Self.t0)
        #expect(throws: PairingError.authFailed) {
            try inviter.receivePair3(try b.receivePair2(pair2b).pair3, session: sessionB, now: Self.t0)
        }
        _ = pair2a
    }

    @Test func joinerGetsAPreviewToConfirmBeforeSaving() throws {
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2, _) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        let preview = try joiner.receivePair2(pair2).loop.preview
        #expect(preview == LoopPreview(Fixtures.loop))
        #expect(preview.name == "SUNDAY RIDE")
        #expect(preview.templateId == .ride)
        #expect(preview.keyLabels == ["STOPPING", "HAZARD", "REGROUP", "PUNCTURE", "LEFT", "RIGHT"])
        #expect(preview.urgentLabel == "HAZARD")
        #expect(preview.confirmPrompt == "JOIN SUNDAY RIDE (RIDE)?")
    }

    @Test func rightCodeWrongNonceFails() throws {
        // The nonce is part of Kc: a joiner that read another inviter's
        // advertisement can't open this one's PAIR2.
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: PairingSecret(code: Self.code, nonce: Data(count: 8), iterations: 1000))
        let (pair2, _) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        #expect(throws: PairingError.authFailed) { try joiner.receivePair2(pair2) }
    }
}
