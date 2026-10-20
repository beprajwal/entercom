import EntercomCore
import Foundation
import Testing
@testable import EntercomLoop

/// Key labels must differ (ignoring case): a lock-screen tap names its key
/// by label. Loops saved or received before that rule still load, with
/// ` 2`, ` 3` … added to the repeats.
@Suite struct UniqueLabelTests {
    static func keys(_ labels: [String], urgent: Int = 1) -> [PresetKey] {
        labels.enumerated().map { PresetKey(label: $1, urgent: $0 == urgent) }
    }

    @Test func aNewTemplateRejectsRepeatedLabelsIgnoringCase() {
        #expect(throws: LoopModelError.duplicateLabel(index: 3)) {
            try LoopTemplate(id: .custom, keys: Self.keys(["OK", "HELP", "WAIT", "ok", "DONE", "GO"]))
        }
        #expect(LoopTemplate.firstDuplicate(["A", "B", "b"]) == 2)
        #expect(LoopTemplate.firstDuplicate(["A", "B", "C"]) == nil)
        for builtIn in LoopTemplate.builtIns { #expect(LoopTemplate.firstDuplicate(builtIn.keys.map(\.label)) == nil) }
    }

    @Test func decodingAddsANumberToRepeats() throws {
        let t = try LoopTemplate(decoding: .custom, keys: Self.keys(["OK", "OK", "WAIT", "ok", "OK 2", "GO"], urgent: 0))
        // First come, first kept: a later key that happens to read "OK 2" gets its own number.
        #expect(t.keys.map(\.label) == ["OK", "OK 2", "WAIT", "ok 3", "OK 2 2", "GO"])
        #expect(LoopTemplate.firstDuplicate(t.keys.map(\.label)) == nil)
        // The urgent key stays where it was.
        #expect(t.keys.map(\.urgent) == [true, false, false, false, false, false])
    }

    @Test func aSuffixStaysWithinTheLabelLimit() throws {
        let long = String(repeating: "W", count: PresetKey.maxLabelBytes)
        let t = try LoopTemplate(decoding: .custom, keys: Self.keys([long, long, "A", "B", "C", "D"]))
        #expect(t.keys[1].label == String(repeating: "W", count: PresetKey.maxLabelBytes - 2) + " 2")
        #expect(t.keys[1].label.utf8.count <= PresetKey.maxLabelBytes)
    }

    @Test func aReceivedConfigWithRepeatedLabelsStillDecodes() throws {
        let config = LoopStoreTests.trek.config
        var payload = LoopConfigMessage.payload(config)
        // As an older build might send it: REST renamed to HELP (the urgent key's label).
        let rest = Data("REST".utf8)
        let range = try #require(payload.range(of: rest))
        payload.replaceSubrange(range, with: Data("HELP".utf8))
        let decoded = try LoopConfigMessage.decode(payload)
        #expect(decoded.template.keys.map(\.label) == ["WAIT UP", "HELP", "WATER", "HELP 2", "WHICH WAY?", "ALL GOOD"])
        #expect(decoded.template.keys.filter(\.urgent).map(\.label) == ["HELP"])
    }

    @Test func aSavedLoopWithRepeatedLabelsStillLoads() throws {
        let env = LoopStoreTests.Env()
        defer { env.cleanUp() }
        var library = LoopLibrary()
        try library.add(LoopStoreTests.trek, at: LoopStoreTests.t0)
        try env.store.save(library)
        // As an older build might have saved it.
        var json = try String(contentsOf: env.indexURL, encoding: .utf8)
        #expect(json.components(separatedBy: "\"REST\"").count == 2)
        json = json.replacingOccurrences(of: "\"REST\"", with: "\"help\"")
        try json.write(to: env.indexURL, atomically: true, encoding: .utf8)

        let loaded = try env.store.load()
        let loop = try #require(loaded.saved(LoopStoreTests.trek.loopId)?.loop)
        #expect(loop.template.keys.map(\.label) == ["WAIT UP", "HELP", "WATER", "help 2", "WHICH WAY?", "ALL GOOD"])
    }
}
