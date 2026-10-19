import CryptoKit
import EntercomCore
import Foundation
import Security
import Testing
@testable import EntercomLoop

/// Fixed loop used across the M3 tests.
enum Fixtures {
    static let loopId = LoopID(Data((0..<16).map { UInt8($0) }))!
    static let keyBytes = Data((0..<32).map { UInt8(0xA0 &+ $0) })
    static let key = SymmetricKey(data: keyBytes)
    static let editor = NodeID(0x0102_0304_0506_0708)

    static func config(name: String = "SUNDAY RIDE", template: LoopTemplate = .ride, version: UInt32 = 1,
                       editor: NodeID = editor) -> LoopConfig {
        try! LoopConfig(name: name, template: template, version: version, editor: editor)
    }

    static var loop: Loop { Loop(loopId: loopId, key: key, config: config()) }
}

@Suite struct LoopTemplateTests {
    @Test func builtInsMatchTheSpec() {
        #expect(LoopTemplate.ride.id == .ride)
        #expect(LoopTemplate.ride.keys.map(\.label) == ["STOPPING", "HAZARD", "REGROUP", "PUNCTURE", "LEFT", "RIGHT"])
        #expect(LoopTemplate.ride.keys.filter(\.urgent).map(\.label) == ["HAZARD"])

        #expect(LoopTemplate.trek.id == .trek)
        #expect(LoopTemplate.trek.keys.map(\.label) == ["WAIT UP", "HELP", "WATER", "REST", "WHICH WAY?", "ALL GOOD"])
        #expect(LoopTemplate.trek.keys.filter(\.urgent).map(\.label) == ["HELP"])

        #expect(LoopTemplate.home.id == .home)
        #expect(LoopTemplate.home.keys.map(\.label) == ["DINNER", "HELP", "COME HERE", "ON MY WAY", "CALL ME", "DOOR"])
        #expect(LoopTemplate.home.keys.filter(\.urgent).map(\.label) == ["HELP"])

        #expect(LoopTemplate.builtIns.map(\.id) == [.ride, .trek, .home])
        #expect(TemplateID.allCases.map(\.rawValue) == [1, 2, 3, 4])
    }

    @Test func customNeedsSixKeysWithExactlyOneUrgent() throws {
        let keys = (1...6).map { PresetKey(label: "K\($0)", urgent: $0 == 3) }
        let custom = try LoopTemplate(id: .custom, keys: keys)
        #expect(custom.keys == keys)

        #expect(throws: LoopModelError.wrongKeyCount(5)) {
            try LoopTemplate(id: .custom, keys: Array(keys.prefix(5)))
        }
        let noUrgent = keys.map { PresetKey(label: $0.label, urgent: false) }
        #expect(throws: LoopModelError.urgentCount(0)) { try LoopTemplate(id: .custom, keys: noUrgent) }
        let twoUrgent = keys.enumerated().map { PresetKey(label: $1.label, urgent: $0 < 2) }
        #expect(throws: LoopModelError.urgentCount(2)) { try LoopTemplate(id: .custom, keys: twoUrgent) }
    }

    @Test func labelsAreOneToSixteenUTF8Bytes() throws {
        var keys = LoopTemplate.ride.keys
        keys[0] = PresetKey(label: String(repeating: "A", count: 16), urgent: false)
        _ = try LoopTemplate(id: .custom, keys: keys) // exactly 16 bytes is fine
        keys[0] = PresetKey(label: String(repeating: "é", count: 9), urgent: false) // 18 bytes
        #expect(throws: LoopModelError.labelLength(index: 0)) { try LoopTemplate(id: .custom, keys: keys) }
        keys[0] = PresetKey(label: "", urgent: false)
        #expect(throws: LoopModelError.labelLength(index: 0)) { try LoopTemplate(id: .custom, keys: keys) }
    }
}

@Suite struct LoopConfigTests {
    @Test func nameIsAtMostThirtyTwoBytes() throws {
        _ = try LoopConfig(name: String(repeating: "N", count: 32), template: .ride, version: 1, editor: NodeID(1))
        #expect(throws: LoopModelError.nameTooLong) {
            try LoopConfig(name: String(repeating: "🚲", count: 9), template: .ride, version: 1, editor: NodeID(1))
        }
        // The UI helper trims on a character boundary instead.
        #expect(LoopConfig.fittingName(String(repeating: "🚲", count: 9)) == String(repeating: "🚲", count: 8))
    }

    @Test func lastWriterWinsByVersionThenEditor() {
        let v1 = Fixtures.config(version: 1, editor: NodeID(9))
        let v2 = Fixtures.config(version: 2, editor: NodeID(1))
        #expect(v2.supersedes(v1))
        #expect(!v1.supersedes(v2))

        let lowEditor = Fixtures.config(name: "A", version: 3, editor: NodeID(1))
        let highEditor = Fixtures.config(name: "B", version: 3, editor: NodeID(2))
        #expect(highEditor.supersedes(lowEditor))
        #expect(!lowEditor.supersedes(highEditor))
        #expect(!v1.supersedes(v1))
    }

    @Test func editingBumpsVersionAndRecordsTheEditor() throws {
        let base = Fixtures.config(version: 7, editor: NodeID(1))
        let edited = try base.edited(by: NodeID(42), name: "TREK DAY", template: .trek)
        #expect(edited.version == 8)
        #expect(edited.editor == NodeID(42))
        #expect(edited.name == "TREK DAY")
        #expect(edited.template == .trek)
        #expect(edited.supersedes(base))
    }
}

@Suite struct LoopTests {
    @Test func createMakesRandomIdAndKey() {
        let a = Loop.create(name: "SUNDAY RIDE", template: .ride, editor: NodeID(5))
        let b = Loop.create(name: "SUNDAY RIDE", template: .ride, editor: NodeID(5))
        #expect(a.loopId != b.loopId)
        #expect(a.keyData != b.keyData)
        #expect(a.keyData.count == 32)
        #expect(a.config.version == 1)
        #expect(a.config.editor == NodeID(5))
        #expect(a.name == "SUNDAY RIDE")
    }

    @Test func loopIdIsSixteenBytes() {
        #expect(LoopID(Data(count: 15)) == nil)
        #expect(LoopID(Data(count: 17)) == nil)
        #expect(Fixtures.loopId.hex == "000102030405060708090a0b0c0d0e0f")
    }

    @Test func equalityComparesTheKey() {
        var other = Fixtures.loop
        #expect(other == Fixtures.loop)
        other = Loop(loopId: Fixtures.loopId, key: SymmetricKey(size: .bits256), config: Fixtures.config())
        #expect(other != Fixtures.loop)
    }
}

/// In-memory stand-in for the Keychain so the file half of the store can be
/// tested without touching the user's real keychain. Can be told to fail
/// writes or reads, and logs the calls that change it.
final class MemoryKeyStorage: LoopKeyStorage, @unchecked Sendable {
    struct Failure: Error {}

    private let lock = NSLock()
    private var items: [String: Data] = [:]
    private var _failWrites = false
    private var _readError: Error?
    private var _log: [String] = []

    var accounts: [String] { lock.withLock { Array(items.keys) } }
    var log: [String] { lock.withLock { _log } }
    var failWrites: Bool {
        get { lock.withLock { _failWrites } }
        set { lock.withLock { _failWrites = newValue } }
    }
    var readError: Error? {
        get { lock.withLock { _readError } }
        set { lock.withLock { _readError = newValue } }
    }

    func read(account: String) throws -> Data? {
        try lock.withLock {
            if let _readError { throw _readError }
            return items[account]
        }
    }

    func write(_ data: Data, account: String) throws {
        try lock.withLock {
            guard !_failWrites else { throw Failure() }
            _log.append("write \(account)")
            items[account] = data
        }
    }

    func deleteAll() throws {
        lock.withLock {
            _log.append("deleteAll")
            items.removeAll()
        }
    }

    func deleteAll(except account: String) throws {
        lock.withLock {
            _log.append("deleteAll except \(account)")
            items = items.filter { $0.key == account }
        }
    }
}

@Suite struct LoopStoreTests {
    static func tempDir() -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("entercom-loop-\(UUID().uuidString)")
    }

    @Test func inMemoryStoreRoundTripsAndDeletes() throws {
        let store = InMemoryLoopStore()
        #expect(try store.load() == nil)
        try store.save(Fixtures.loop)
        #expect(try store.load() == Fixtures.loop)
        try store.delete()
        #expect(try store.load() == nil)
    }

    @Test func fileStoreKeepsTheKeyOutOfTheJSON() throws {
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let secrets = MemoryKeyStorage()
        let store = KeychainLoopStore(directory: dir, keys: secrets)

        #expect(try store.load() == nil)
        try store.save(Fixtures.loop)
        #expect(try store.load() == Fixtures.loop)
        #expect(secrets.accounts == [Fixtures.loopId.hex])

        let json = try Data(contentsOf: dir.appendingPathComponent(KeychainLoopStore.fileName))
        let text = String(decoding: json, as: UTF8.self)
        #expect(!text.contains(Fixtures.keyBytes.base64EncodedString()))
        #expect(text.contains("SUNDAY RIDE"))

        // A second store over the same storage sees the same loop (relaunch).
        #expect(try KeychainLoopStore(directory: dir, keys: secrets).load() == Fixtures.loop)
    }

    @Test func savingANewLoopReplacesTheOldOne() throws {
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let secrets = MemoryKeyStorage()
        let store = KeychainLoopStore(directory: dir, keys: secrets)
        try store.save(Fixtures.loop)
        let next = Loop.create(name: "TREK", template: .trek, editor: NodeID(3))
        try store.save(next)
        #expect(try store.load() == next)
        #expect(secrets.accounts == [next.loopId.hex])
    }

    @Test func leavingDeletesKeyAndConfig() throws {
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let secrets = MemoryKeyStorage()
        let store = KeychainLoopStore(directory: dir, keys: secrets)
        try store.save(Fixtures.loop)
        try store.delete()
        #expect(try store.load() == nil)
        #expect(secrets.accounts.isEmpty)
        #expect(!FileManager.default.fileExists(atPath: dir.appendingPathComponent(KeychainLoopStore.fileName).path))
    }

    @Test func configWithoutKeyIsNoLoop() throws {
        // A backup restored onto a new phone brings the JSON but not the
        // this-device-only key: that is "no loop", and the orphan is removed.
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let secrets = MemoryKeyStorage()
        let store = KeychainLoopStore(directory: dir, keys: secrets)
        try store.save(Fixtures.loop)
        try secrets.deleteAll()
        #expect(try store.load() == nil)
        #expect(!FileManager.default.fileExists(atPath: dir.appendingPathComponent(KeychainLoopStore.fileName).path))
    }

    @Test func aFailedKeyWriteKeepsTheOldLoop() throws {
        // Joining a new loop when the Keychain refuses the write must leave
        // the device in its old loop, not in none.
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let secrets = MemoryKeyStorage()
        let store = KeychainLoopStore(directory: dir, keys: secrets)
        try store.save(Fixtures.loop)
        secrets.failWrites = true
        let next = Loop.create(name: "TREK", template: .trek, editor: NodeID(3))
        #expect(throws: MemoryKeyStorage.Failure.self) { try store.save(next) }
        #expect(try store.load() == Fixtures.loop)
        #expect(secrets.accounts == [Fixtures.loopId.hex])
    }

    @Test func savingTheSameLoopDoesNotRewriteTheKey() throws {
        // Config edits rewrite the JSON only; the key is never deleted and
        // re-added (a failure in between would lose it).
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let secrets = MemoryKeyStorage()
        let store = KeychainLoopStore(directory: dir, keys: secrets)
        try store.save(Fixtures.loop)
        secrets.failWrites = true
        var edited = Fixtures.loop
        edited.config = try edited.config.edited(by: NodeID(9), name: "EDITED")
        try store.save(edited)
        #expect(try store.load() == edited)
        #expect(!secrets.log.contains("deleteAll"))
        #expect(secrets.log.filter { $0.hasPrefix("write") } == ["write \(Fixtures.loopId.hex)"])
    }

    @Test func aNewLoopsKeyIsAddedBeforeTheOldOneGoes() throws {
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let secrets = MemoryKeyStorage()
        let store = KeychainLoopStore(directory: dir, keys: secrets)
        try store.save(Fixtures.loop)
        let next = Loop.create(name: "TREK", template: .trek, editor: NodeID(3))
        try store.save(next)
        #expect(secrets.log.suffix(2) == ["write \(next.loopId.hex)", "deleteAll except \(next.loopId.hex)"])
        #expect(!secrets.log.contains("deleteAll"))
    }

    @Test func aTransientKeyReadErrorKeepsTheConfig() throws {
        // e.g. errSecInteractionNotAllowed before first unlock: not "no key".
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let secrets = MemoryKeyStorage()
        let store = KeychainLoopStore(directory: dir, keys: secrets)
        try store.save(Fixtures.loop)
        secrets.readError = LoopStoreError.keychain(errSecInteractionNotAllowed)
        #expect(throws: LoopStoreError.keychain(errSecInteractionNotAllowed)) { try store.load() }
        #expect(FileManager.default.fileExists(atPath: dir.appendingPathComponent(KeychainLoopStore.fileName).path))
        secrets.readError = nil
        #expect(try store.load() == Fixtures.loop)
    }

    @Test func anUnreadableConfigFileIsAnErrorNotNoLoop() throws {
        // Only "file not found" means no loop; anything else is rethrown so
        // the app doesn't show L1 (and start a new loop) over a real one.
        let dir = Self.tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = KeychainLoopStore(directory: dir, keys: MemoryKeyStorage())
        try FileManager.default.createDirectory(
            at: dir.appendingPathComponent(KeychainLoopStore.fileName), withIntermediateDirectories: true)
        #expect(throws: (any Error).self) { try store.load() }
    }

    @Test func configIsWrittenWithFileProtection() {
        #expect(KeychainLoopStore.writingOptions.contains(.atomic))
        #expect(KeychainLoopStore.writingOptions.contains(.completeFileProtectionUntilFirstUserAuthentication))
    }

    @Test func keychainWriteUpdatesAnExistingItem() {
        let update = KeychainKeyStorage.updateAttributes(Data([4, 5]))
        #expect(update[kSecValueData as String] as? Data == Data([4, 5]))
        #expect(update[kSecAttrAccessible as String] as? String == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    }

    @Test func keychainItemIsThisDeviceOnlyAfterFirstUnlock() {
        let query = KeychainKeyStorage.addQuery(Data([1, 2, 3]), account: "abc")
        #expect(query[kSecClass as String] as? String == kSecClassGenericPassword as String)
        #expect(query[kSecAttrService as String] as? String == "com.beprajwal.entercom.loop")
        #expect(query[kSecAttrService as String] as? String == KeychainKeyStorage.service)
        #expect(query[kSecAttrAccount as String] as? String == "abc")
        #expect(query[kSecAttrAccessible as String] as? String == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
        #expect(query[kSecValueData as String] as? Data == Data([1, 2, 3]))
        #expect(query[kSecUseDataProtectionKeychain as String] as? Bool == true)
    }
}
