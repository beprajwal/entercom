// Generate with the checked-in EntercomLoop module, linking EntercomCore/EntercomLoop objects.
// Uses only /tmp and MemoryKeys; no developer Keychain access.
import Foundation
import CryptoKit
import EntercomCore
import EntercomLoop

final class MemoryKeys: LoopKeyStorage, @unchecked Sendable {
    var items: [String: Data] = [:]
    func read(account: String) throws -> Data? { items[account] }
    func write(_ data: Data, account: String, accessibility: KeyAccessibility) throws { items[account] = data }
    func delete(account: String) throws { items[account] = nil }
    func accounts() throws -> [String] { Array(items.keys) }
}
let seed = Data((0..<32).map { UInt8(0x40 + $0) })
let signing = try Curve25519.Signing.PrivateKey(rawRepresentation: seed)
let starter = try LoopStarter(publicKey: signing.publicKey.rawRepresentation, nodeId: NodeID(UInt64.max), name: "ANA", startedAtMillis: 1_792_396_800_123)
func loop(_ offset: Int, _ name: String, starterHere: Bool = false) throws -> Loop {
    Loop(loopId: LoopID(Data((0..<16).map { UInt8(offset + $0) }))!,
         key: SymmetricKey(data: Data((0..<32).map { UInt8(0xa0 + $0) })),
         config: try LoopConfig(name: name, template: .ride, version: UInt32.max, editor: NodeID(UInt64.max)),
         starter: offset == 32 ? nil : starter, signingKey: starterHere ? signing : nil)
}
let t0 = Date(timeIntervalSince1970: 1_760_000_000.123)
let a = try loop(0, "SUNDAY RIDE", starterHere: true)
let b = try loop(32, "V1 MEMBER")
let ended = try loop(64, "ENDED")
let left = try loop(96, "LEFT")
var library = LoopLibrary()
try library.add(a, at: t0)
_ = library.noteMembers(["ANA", "BO"], in: a.loopId)
_ = library.noteNodes([NodeID(UInt64.max), NodeID(11)], in: a.loopId)
try library.add(b, at: t0.addingTimeInterval(60))
try library.add(ended, at: t0.addingTimeInterval(120))
library.retire(ended.loopId, reason: .endedBy("ANA"), at: t0.addingTimeInterval(180))
try library.add(left, at: t0.addingTimeInterval(240))
library.retire(left.loopId, reason: .left, at: t0.addingTimeInterval(300))
_ = library.activate(a.loopId, at: t0.addingTimeInterval(360))
let directory = URL(fileURLWithPath: "/tmp/a4-source-loop-index")
try KeychainLoopStore(directory: directory, keys: MemoryKeys()).save(library)
FileHandle.standardOutput.write(try Data(contentsOf: directory.appendingPathComponent("loops.json")))
