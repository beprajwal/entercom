import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

@Suite struct TextPresetTests {
    @Test func roundTripsEveryBuiltInKey() throws {
        for template in LoopTemplate.builtIns {
            for key in template.keys {
                let preset = TextPreset(key)
                #expect(preset.label == key.label && preset.urgent == key.urgent)
                #expect(try TextPreset.decode(preset.payload) == preset)
            }
        }
    }

}

@Suite struct LoopConfigMessageTests {
    @Test func isTypeSixAndReliable() {
        #expect(LoopConfigMessage.rawType == 6)
        #expect(MessageType(rawValue: LoopConfigMessage.rawType) == .loopConfig)
        #expect(MessageType.loopConfig.isReliable)
    }

    @Test func roundTripsTheFullConfig() throws {
        let configs = [
            Fixtures.config(),
            Fixtures.config(name: "", template: .trek, version: .max, editor: NodeID(.max)),
            Fixtures.config(name: "Café 🚲", template: try LoopTemplate(
                id: .custom, keys: (1...6).map { PresetKey(label: "KEY \($0)", urgent: $0 == 6) }),
                version: 0, editor: NodeID(0)),
        ]
        for config in configs {
            #expect(try LoopConfigMessage.decode(LoopConfigMessage.payload(config)) == config)
        }
    }

    @Test func payloadIsTheInviteMinusLoopIdAndKey() {
        // Same field encoding as the invite tail, so the two can't drift.
        let invite = LoopInvite.encode(Fixtures.loop)
        #expect(LoopConfigMessage.payload(Fixtures.config()) == invite.suffix(from: 1 + 16 + 32))
    }

    @Test func rejectsMalformedPayloads() {
        let payload = LoopConfigMessage.payload(Fixtures.config())
        for length in 0..<payload.count {
            #expect(throws: LoopDecodeError.truncated) { try LoopConfigMessage.decode(payload.prefix(length)) }
        }
        #expect(throws: LoopDecodeError.trailingBytes) { try LoopConfigMessage.decode(payload + Data([0])) }
    }

    @Test func receiversApplyOnlyNewerConfigs() throws {
        let current = Fixtures.config(name: "OLD", version: 4, editor: NodeID(5))
        let newer = Fixtures.config(name: "NEW", version: 5, editor: NodeID(1))
        let older = Fixtures.config(name: "STALE", version: 3, editor: NodeID(9))
        #expect(try current.applying(newer, sentBy: newer.editor) == newer)
        #expect(try current.applying(older, sentBy: older.editor) == nil)
        #expect(try current.applying(current, sentBy: current.editor) == nil)
        #expect(LoopConfig.merge(current, older) == current)
        #expect(LoopConfig.merge(older, current) == current)
    }

    @Test func aConfigMustComeFromItsEditor() {
        // A member can only publish edits under its own NodeID: the envelope
        // sender (authenticated by the loop key) must be the editor.
        let current = Fixtures.config(version: 4, editor: NodeID(5))
        let forged = Fixtures.config(name: "FORGED", version: 5, editor: NodeID(9))
        #expect(throws: LoopConfigRejection.editorMismatch) { try current.applying(forged, sentBy: NodeID(7)) }
        #expect(throws: LoopConfigRejection.editorMismatch) { try current.applying(current, sentBy: NodeID(7)) }
    }

    @Test func versionJumpsAreCappedAtAThousand() throws {
        // A member can't end editing for everyone by publishing UInt32.max.
        #expect(LoopConfig.maxVersionJump == 1000)
        let current = Fixtures.config(version: 4, editor: NodeID(5))
        let atCap = Fixtures.config(name: "OK", version: 1004, editor: NodeID(1))
        #expect(try current.applying(atCap, sentBy: NodeID(1)) == atCap)
        let tooFar = Fixtures.config(name: "NO", version: 1005, editor: NodeID(1))
        #expect(throws: LoopConfigRejection.versionJump) { try current.applying(tooFar, sentBy: NodeID(1)) }
        let max = Fixtures.config(name: "MAX", version: .max, editor: NodeID(1))
        #expect(throws: LoopConfigRejection.versionJump) { try current.applying(max, sentBy: NodeID(1)) }
        // Near the top no arithmetic overflows.
        let high = Fixtures.config(version: .max - 10, editor: NodeID(5))
        #expect(try high.applying(max, sentBy: NodeID(1)) == max)
    }

    @Test func concurrentEditsConvergeInAnyArrivalOrder() throws {
        // Three members edit version 4 at the same moment (all produce v5),
        // plus a late v5 from the highest NodeID and a stale v4. Every phone
        // must settle on the same config whatever order the floods arrive in.
        let base = Fixtures.config(version: 4, editor: NodeID(1))
        let edits = [
            try base.edited(by: NodeID(10), name: "ALPHA"),
            try base.edited(by: NodeID(30), template: .trek),
            try base.edited(by: NodeID(20), name: "GAMMA", template: .home),
            base,
        ]
        let expected = edits[1] // version 5, highest editor
        for order in permutations(of: edits) {
            var local = base
            for incoming in order { local = LoopConfig.merge(local, incoming) }
            #expect(local == expected)
        }
    }

    @Test func identicalStampsStillConverge() {
        // Should never happen (one editor never reuses a version) but a merge
        // must not depend on arrival order even then.
        let a = Fixtures.config(name: "A", version: 9, editor: NodeID(7))
        let b = Fixtures.config(name: "B", version: 9, editor: NodeID(7))
        #expect(LoopConfig.merge(a, b) == LoopConfig.merge(b, a))
    }

    func permutations<T>(of items: [T]) -> [[T]] {
        guard items.count > 1 else { return [items] }
        return items.indices.flatMap { i -> [[T]] in
            var rest = items
            let head = rest.remove(at: i)
            return permutations(of: rest).map { [head] + $0 }
        }
    }
}
