import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// `LoopCipher` as Core's `PayloadSealer`, and the time windows the two
/// layers must agree on (M3 spec §3, freshness).
@Suite struct SealerConformanceTests {
    static let cipher = LoopCipher(key: Fixtures.key)

    @Test func loopCipherIsAPayloadSealer() throws {
        let sealer: any PayloadSealer = Self.cipher
        #expect(sealer.overhead == LoopCipher.overhead)
        let raw = RawEnvelope(
            rawType: MessageType.preset.rawValue, ttl: 8, flags: 0, msgId: 1, senderId: NodeID(2),
            timestampMillis: UInt64(Date().timeIntervalSince1970 * 1000), payload: Data(count: 5 + sealer.overhead)
        )
        let header = try raw.encoded().prefix(Envelope.headerSize)
        let sealed = try sealer.seal(payload: Data("HELLO".utf8), header32: header)
        #expect(try sealer.open(sealed, header32: header, now: Date()) == Data("HELLO".utf8))
        var otherMsgId = Data(header)
        otherMsgId[5] ^= 1
        #expect(throws: PayloadSealError.authFailed) { try sealer.open(sealed, header32: otherMsgId, now: Date()) }
    }

    @Test func tagsAreTheCurrentTagsAsBigEndianWords() {
        let now = Date(timeIntervalSince1970: 1_760_000_000)
        let words = Self.cipher.currentTags(now: now).map { $0.reduce(UInt32(0)) { $0 << 8 | UInt32($1) } }
        #expect(Self.cipher.tags(now: now) == words)
        #expect(Self.cipher.tags(now: now).count == 3)
        #expect(LoopCipher(key: .init(size: .bits256)).tags(now: now) != words)
    }

    @Test func storeAndForwardFitsInsideTheCipherWindow() {
        // A replayed reliable frame is at most reliableMaxOriginAge old by
        // the sender's clock; the receiver's clock may be off by the skew
        // allowance. It must still open.
        #expect(Messenger.reliableMaxOriginAge + Messenger.clockSkewAllowance <= LoopCipher.defaultMaxAge)
    }

    @Test func dedupOutlivesEveryFrameTheCipherStillOpens() {
        // An authentic frame opens until maxAge past its stamp, and its stamp
        // may be up to maxFutureSkew ahead of the receiver: dedup must
        // remember it for at least that long after first sight.
        let window = LoopCipher.defaultMaxAge + LoopCipher.maxFutureSkew
        #expect(Messenger.dedupRetention >= window)
        #expect(Messenger.reliableDedupRetention >= window)
        // ...and hold that many minutes of a busy mesh (≈ 18 msg/s).
        #expect(Double(Messenger.dedupCapacity) / Messenger.dedupRetention >= 16)
    }
}
