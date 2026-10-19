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

    static func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
    static func bytes<K: ContiguousBytes>(_ key: K) -> Data { key.withUnsafeBytes { Data($0) } }

    @Test func pbkdf2MatchesRFC7914Vector() throws {
        let out = try PairingSecret.pbkdf2(password: Data("passwd".utf8), salt: Data("salt".utf8), iterations: 1, length: 64)
        #expect(Self.hex(out) == "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"
            + "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783")
    }

    @Test func derivesKcAndPairingTag() {
        // Expected values from Python's hashlib/hmac.
        let fast = PairingSecret(code: Self.code, iterations: 1000)
        #expect(Self.hex(Self.bytes(fast.kc)) == "5b309d664e9f1faf90091239a64770333ea139dbebb53128628b52f956e45a81")
        #expect(Self.hex(fast.pairingTag) == "fd265cb0")
        #expect(PairingSecret(code: PairingCode("k7qm4xrdp2ab")!, iterations: 1000).pairingTag == fast.pairingTag)
        #expect(PairingSecret(code: PairingCode("K7QM4XRDP2AC")!, iterations: 1000).pairingTag != fast.pairingTag)
    }

    @Test func defaultIsSixHundredThousandIterations() {
        #expect(PairingSecret.defaultIterations == 600_000)
        let clock = ContinuousClock()
        var secret: PairingSecret?
        let elapsed = clock.measure { secret = PairingSecret(code: Self.code) }
        print("PBKDF2-HMAC-SHA256 × 600 000: \(elapsed)")
        #expect(Self.hex(Self.bytes(secret!.kc)) == "22ab0a19939b80b81b77bc374efd89e232c9e53c5ea0f9f94c7a9c8529625fca")
        #expect(Self.hex(secret!.pairingTag) == "60696d61")
    }
}

@Suite struct PairingHandshakeTests {
    static let code = PairingCode("K7QM-4XRD-P2AB")!
    static let secret = PairingSecret(code: code, iterations: 1000)
    static let wrongSecret = PairingSecret(code: PairingCode("K7QM-4XRD-P2AC")!, iterations: 1000)
    static let t0 = Date(timeIntervalSince1970: 1_760_000_000)

    static func inviter() -> PairingInviter {
        PairingInviter(loop: Fixtures.loop, secret: secret, issuedAt: t0)
    }

    @Test func happyPathDeliversTheIdenticalLoop() throws {
        var inviter = Self.inviter()
        #expect(inviter.pairingTag == Self.secret.pairingTag)
        let joiner = PairingJoiner(secret: Self.secret)

        let pair1 = joiner.pair1
        #expect(pair1.count == 32)
        let (pair2, session) = try inviter.receivePair1(pair1, now: Self.t0.addingTimeInterval(30))
        #expect(pair2.count == 32 + 12 + LoopInvite.encode(Fixtures.loop).count + 16)
        let (loop, pair3) = try joiner.receivePair2(pair2)
        #expect(loop == Fixtures.loop)
        #expect(loop.keyData == Fixtures.keyBytes)
        #expect(pair3.count == 32)
        try inviter.receivePair3(pair3, session: session, now: Self.t0.addingTimeInterval(31))
        #expect(inviter.status(now: Self.t0.addingTimeInterval(31)) == .used)
    }

    @Test func wrongCodeFailsAndCountsAnAttempt() throws {
        var inviter = Self.inviter()
        let impostor = PairingJoiner(secret: Self.wrongSecret)
        let (pair2, _) = try inviter.receivePair1(impostor.pair1, now: Self.t0)
        #expect(throws: PairingError.authFailed) { try impostor.receivePair2(pair2) }
        #expect(inviter.failedAttempts == 1)
        #expect(inviter.status(now: Self.t0) == .open)

        // The right person still gets in afterwards.
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2b, session) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        let (loop, pair3) = try joiner.receivePair2(pair2b)
        try inviter.receivePair3(pair3, session: session, now: Self.t0)
        #expect(loop == Fixtures.loop)
    }

    @Test func wrongPair3IsRejected() throws {
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let (_, session) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        #expect(throws: PairingError.authFailed) {
            try inviter.receivePair3(Data(count: 32), session: session, now: Self.t0)
        }
        #expect(inviter.status(now: Self.t0) == .open)
        #expect(inviter.failedAttempts == 1)
    }

    @Test func fiveFailuresLockTheCode() throws {
        var inviter = Self.inviter()
        for attempt in 1...5 {
            let impostor = PairingJoiner(secret: Self.wrongSecret)
            let (pair2, _) = try inviter.receivePair1(impostor.pair1, now: Self.t0)
            #expect(throws: PairingError.authFailed) { try impostor.receivePair2(pair2) }
            #expect(inviter.failedAttempts == attempt)
        }
        #expect(inviter.status(now: Self.t0) == .locked)
        let joiner = PairingJoiner(secret: Self.secret)
        #expect(throws: PairingError.locked) { try inviter.receivePair1(joiner.pair1, now: Self.t0) }
    }

    @Test func pendingSessionsDieWithALockedCode() throws {
        // A session opened before the lock can't finish after it.
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        let (pair2, session) = try inviter.receivePair1(joiner.pair1, now: Self.t0)
        for _ in 1...4 { _ = try inviter.receivePair1(PairingJoiner(secret: Self.wrongSecret).pair1, now: Self.t0) }
        #expect(inviter.status(now: Self.t0) == .locked)
        let (_, pair3) = try joiner.receivePair2(pair2)
        #expect(throws: PairingError.locked) { try inviter.receivePair3(pair3, session: session, now: Self.t0) }
    }

    @Test func codeExpiresAfterTenMinutes() throws {
        var inviter = Self.inviter()
        let joiner = PairingJoiner(secret: Self.secret)
        #expect(PairingInviter.validity == 600)
        let (pair2, session) = try inviter.receivePair1(joiner.pair1, now: Self.t0.addingTimeInterval(599))
        #expect(inviter.status(now: Self.t0.addingTimeInterval(600)) == .expired)
        let (_, pair3) = try joiner.receivePair2(pair2)
        #expect(throws: PairingError.expired) {
            try inviter.receivePair3(pair3, session: session, now: Self.t0.addingTimeInterval(601))
        }
        #expect(throws: PairingError.expired) {
            try inviter.receivePair1(joiner.pair1, now: Self.t0.addingTimeInterval(601))
        }
    }

    @Test func codeIsSingleUse() throws {
        var inviter = Self.inviter()
        let first = PairingJoiner(secret: Self.secret)
        let second = PairingJoiner(secret: Self.secret)
        let (pair2a, sessionA) = try inviter.receivePair1(first.pair1, now: Self.t0)
        let (pair2b, sessionB) = try inviter.receivePair1(second.pair1, now: Self.t0)
        try inviter.receivePair3(try first.receivePair2(pair2a).pair3, session: sessionA, now: Self.t0)

        // A concurrent session can't complete, and no new one can start.
        let (_, pair3b) = try second.receivePair2(pair2b)
        #expect(throws: PairingError.used) { try inviter.receivePair3(pair3b, session: sessionB, now: Self.t0) }
        #expect(throws: PairingError.used) { try inviter.receivePair1(second.pair1, now: Self.t0) }
        // Replaying the winning PAIR3 changes nothing either.
        #expect(throws: PairingError.used) {
            try inviter.receivePair3(try first.receivePair2(pair2a).pair3, session: sessionA, now: Self.t0)
        }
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
        var inviter = Self.inviter()
        let a = PairingJoiner(secret: Self.secret)
        let b = PairingJoiner(secret: Self.secret)
        let (pair2a, _) = try inviter.receivePair1(a.pair1, now: Self.t0)
        let (_, sessionB) = try inviter.receivePair1(b.pair1, now: Self.t0)
        let (_, pair3a) = try a.receivePair2(pair2a)
        #expect(throws: PairingError.authFailed) { try inviter.receivePair3(pair3a, session: sessionB, now: Self.t0) }
    }
}
