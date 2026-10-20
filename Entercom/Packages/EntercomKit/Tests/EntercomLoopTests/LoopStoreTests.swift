import CryptoKit
import EntercomCore
import Foundation
import Security
import Testing
@testable import EntercomLoop

/// In-memory stand-in for the Keychain so the file half of the store can be
/// tested without touching the user's real keychain. Can be told to fail
/// writes, deletes or reads, and logs the calls that change it.
final class MemoryKeyStorage: LoopKeyStorage, @unchecked Sendable {
    struct Failure: Error {}

    private let lock = NSLock()
    private var items: [String: Data] = [:]
    private var _failWrites = false
    private var _failDeletes = false
    private var _readError: Error?
    private var _locked: Set<String> = []
    private var _lockedReadsFindNothing = false
    var lockedReadsFindNothing: Bool {
        get { lock.withLock { _lockedReadsFindNothing } }
        set { lock.withLock { _lockedReadsFindNothing = newValue } }
    }
    private var _accessibility: [String: KeyAccessibility] = [:]
    private var _log: [String] = []

    /// Accounts that behave like when-unlocked items on a locked phone:
    /// reads and writes fail with errSecInteractionNotAllowed.
    var locked: Set<String> {
        get { lock.withLock { _locked } }
        set { lock.withLock { _locked = newValue } }
    }
    func accessibility(_ account: String) -> KeyAccessibility? { lock.withLock { _accessibility[account] } }

    var accountList: [String] { lock.withLock { items.keys.sorted() } }
    var log: [String] { lock.withLock { _log } }
    func item(_ account: String) -> Data? { lock.withLock { items[account] } }
    func put(_ data: Data, _ account: String) { lock.withLock { items[account] = data } }
    var failWrites: Bool {
        get { lock.withLock { _failWrites } }
        set { lock.withLock { _failWrites = newValue } }
    }
    var failDeletes: Bool {
        get { lock.withLock { _failDeletes } }
        set { lock.withLock { _failDeletes = newValue } }
    }
    var readError: Error? {
        get { lock.withLock { _readError } }
        set { lock.withLock { _readError = newValue } }
    }

    func read(account: String) throws -> Data? {
        try lock.withLock {
            if let _readError { throw _readError }
            if _locked.contains(account) {
                // A locked when-unlocked item can't be read; with nothing
                // stored the keychain may just say "not found".
                if _lockedReadsFindNothing, items[account] == nil { return nil }
                throw LoopStoreError.keychain(errSecInteractionNotAllowed)
            }
            return items[account]
        }
    }

    func write(_ data: Data, account: String, accessibility: KeyAccessibility) throws {
        try lock.withLock {
            guard !_failWrites else { throw Failure() }
            if _locked.contains(account) {
                // Add fails while locked; an existing item can't be updated.
                throw items[account] == nil
                    ? LoopStoreError.keychain(errSecInteractionNotAllowed)
                    : LoopStoreError.existingItemNotWritable(errSecInteractionNotAllowed)
            }
            _log.append("write \(account)")
            items[account] = data
            _accessibility[account] = accessibility
        }
    }

    func delete(account: String) throws {
        try lock.withLock {
            guard !_failDeletes else { throw Failure() }
            _log.append("delete \(account)")
            items[account] = nil
        }
    }

    func accounts() throws -> [String] {
        try lock.withLock {
            if let _readError { throw _readError }
            return items.keys.sorted()
        }
    }
}

@Suite struct LoopStoreTests {
    static func tempDir() -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("entercom-loop-\(UUID().uuidString)")
    }

    static let t0 = LoopLibraryTests.t0
    static let trek = LoopLibraryTests.trek
    static let home = Loop.create(name: "HOME", template: .home, editor: NodeID(4), starterName: "CY")

    /// Three saved loops (one started here), one on air, one in PAST.
    static func threeLoops() throws -> LoopLibrary {
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: t0)
        _ = library.noteMembers(["ANA", "BO"], in: Fixtures.loopId)
        _ = library.noteNodes([NodeID(11), NodeID(12)], in: Fixtures.loopId)
        try library.add(trek, at: t0.addingTimeInterval(60))
        try library.add(home, at: t0.addingTimeInterval(120))
        _ = library.activate(trek.loopId, at: t0.addingTimeInterval(180))
        let gone = Loop.create(name: "OLD", template: .ride, editor: NodeID(5), starterName: "DI")
        try library.add(gone, at: t0.addingTimeInterval(200))
        library.retire(gone.loopId, reason: .endedBy("DI"), at: t0.addingTimeInterval(240))
        _ = library.activate(trek.loopId, at: t0.addingTimeInterval(250))
        return library
    }

    struct Env {
        let dir: URL
        let secrets = MemoryKeyStorage()
        var store: KeychainLoopStore { KeychainLoopStore(directory: dir, keys: secrets) }
        var indexURL: URL { dir.appendingPathComponent(KeychainLoopStore.fileName) }
        var legacyURL: URL { dir.appendingPathComponent(KeychainLoopStore.legacyFileName) }
        init() { dir = LoopStoreTests.tempDir() }
        func cleanUp() { try? FileManager.default.removeItem(at: dir) }
    }

    @Test func inMemoryStoreRoundTrips() throws {
        let store = InMemoryLoopStore()
        #expect(try store.load() == LoopLibrary())
        let library = try Self.threeLoops()
        try store.save(library)
        #expect(try store.load() == library)
    }

    @Test func severalLoopsRoundTripWithTheirKeysAndSigningKeys() throws {
        let env = Env()
        defer { env.cleanUp() }
        #expect(try env.store.load() == LoopLibrary())
        let library = try Self.threeLoops()
        try env.store.save(library)
        // A second store over the same storage (relaunch) sees the same.
        let loaded = try env.store.load()
        #expect(loaded == library)
        #expect(loaded.activeId == Self.trek.loopId)
        #expect(loaded.saved(Self.trek.loopId)?.loop.isStarter == true)
        #expect(loaded.saved(Fixtures.loopId)?.loop.isStarter == false)
        #expect(loaded.past.map(\.name) == ["OLD"])
        #expect(env.secrets.accountList == [
            Fixtures.loopId.hex, Self.trek.loopId.hex, Self.trek.loopId.hex + ".starter",
            Self.home.loopId.hex, Self.home.loopId.hex + ".starter",
        ].sorted())
    }

    @Test func theJSONHoldsNoKeyAndNoSigningKey() throws {
        let env = Env()
        defer { env.cleanUp() }
        try env.store.save(try Self.threeLoops())
        let text = String(decoding: try Data(contentsOf: env.indexURL), as: UTF8.self)
        #expect(text.contains("SUNDAY RIDE") && text.contains("TREK DAY") && text.contains("OLD"))
        for loop in [StarterFixtures.memberLoop, Self.trek, Self.home] {
            #expect(!text.contains(loop.keyData.base64EncodedString()))
            if let signing = loop.signingKey {
                #expect(!text.contains(signing.rawRepresentation.base64EncodedString()))
            }
        }
        // The signing key has its own when-unlocked item; the loop key's
        // stays readable after first unlock.
        let trek = Self.trek.loopId.hex
        #expect(env.secrets.item(trek) == Self.trek.keyData)
        #expect(env.secrets.item(trek + ".starter") == Self.trek.signingKey!.rawRepresentation)
        #expect(env.secrets.accessibility(trek) == .afterFirstUnlock)
        #expect(env.secrets.accessibility(trek + ".starter") == .whenUnlocked)
        #expect(env.secrets.item(Fixtures.loopId.hex) == Fixtures.keyBytes)
        #expect(env.secrets.item(Fixtures.loopId.hex + ".starter") == nil)
    }

    @Test func retiringALoopDeletesOnlyItsKey() throws {
        let env = Env()
        defer { env.cleanUp() }
        var library = try Self.threeLoops()
        try env.store.save(library)
        library.retire(Fixtures.loopId, reason: .left, at: Self.t0.addingTimeInterval(600))
        try env.store.save(library)
        #expect(env.secrets.log.filter { $0.hasPrefix("delete") } == ["delete \(Fixtures.loopId.hex)"])
        #expect(env.secrets.accountList == Self.starterAccounts)
        #expect(try env.store.load() == library)
    }

    /// trek and home, both started here: loop item + signing item each.
    static var starterAccounts: [String] {
        [trek.loopId.hex, trek.loopId.hex + ".starter", home.loopId.hex, home.loopId.hex + ".starter"].sorted()
    }

    @Test func addingALoopWritesItsKeyFirstAndDeletesNothing() throws {
        let env = Env()
        defer { env.cleanUp() }
        var library = LoopLibrary()
        try library.add(StarterFixtures.memberLoop, at: Self.t0)
        try env.store.save(library)
        try library.add(Self.trek, at: Self.t0.addingTimeInterval(1))
        try env.store.save(library)
        #expect(env.secrets.log == [
            "write \(Fixtures.loopId.hex)", "write \(Self.trek.loopId.hex).starter", "write \(Self.trek.loopId.hex)",
        ])
        #expect(try env.store.load() == library)
    }

    @Test func aFailedKeyWriteLeavesEverythingAsItWas() throws {
        // Joining a new loop when the Keychain refuses the write must leave
        // the device with its loops as they were, not with a loop sans key.
        let env = Env()
        defer { env.cleanUp() }
        let library = try Self.threeLoops()
        try env.store.save(library)
        env.secrets.failWrites = true
        var next = library
        try next.add(Loop.create(name: "NEW", template: .trek, editor: NodeID(8)), at: Self.t0.addingTimeInterval(900))
        #expect(throws: MemoryKeyStorage.Failure.self) { try env.store.save(next) }
        #expect(try env.store.load() == library)
        #expect(env.secrets.accountList.count == 5)
    }

    @Test func aFailedKeyDeleteStillLeavesAndIsCleanedUpLater() throws {
        let env = Env()
        defer { env.cleanUp() }
        var library = try Self.threeLoops()
        try env.store.save(library)
        env.secrets.failDeletes = true
        library.retire(Fixtures.loopId, reason: .left, at: Self.t0.addingTimeInterval(600))
        try env.store.save(library) // the JSON already says it's gone
        #expect(try env.store.load() == library)
        #expect(env.secrets.accountList.contains(Fixtures.loopId.hex)) // orphan, unused
        env.secrets.failDeletes = false
        try env.store.save(library)
        #expect(!env.secrets.accountList.contains(Fixtures.loopId.hex))
        #expect(env.secrets.accountList == Self.starterAccounts)
    }

    @Test func savingTheSameLoopsDoesNotRewriteTheirKeys() throws {
        // Config edits and members seen rewrite the JSON only.
        let env = Env()
        defer { env.cleanUp() }
        var library = try Self.threeLoops()
        try env.store.save(library)
        let writes = env.secrets.log.count
        env.secrets.failWrites = true
        var edited = Self.trek
        edited.config = try edited.config.edited(by: NodeID(9), name: "EDITED")
        let updated = library.update(edited)
        #expect(updated)
        _ = library.noteMembers(["EVE"], in: Self.trek.loopId)
        try env.store.save(library)
        #expect(env.secrets.log.count == writes)
        #expect(try env.store.load() == library)
    }

    @Test func aLoopWhoseKeyIsGoneIsDroppedAndTheOthersKept() throws {
        // A backup restored onto a new phone brings the JSON but not the
        // this-device-only keys.
        let env = Env()
        defer { env.cleanUp() }
        let library = try Self.threeLoops()
        try env.store.save(library)
        try env.secrets.delete(account: Self.trek.loopId.hex)
        let loaded = try env.store.load()
        #expect(loaded.saved.map(\.loop.loopId) == [Fixtures.loopId, Self.home.loopId])
        #expect(loaded.activeId == nil) // trek was on air
        #expect(loaded.past == library.past)
        #expect(try env.store.load() == loaded)
    }

    @Test func aTransientKeyReadErrorIsAnErrorAndDeletesNothing() throws {
        // e.g. errSecInteractionNotAllowed before first unlock: not "no key".
        let env = Env()
        defer { env.cleanUp() }
        let library = try Self.threeLoops()
        try env.store.save(library)
        env.secrets.readError = LoopStoreError.keychain(errSecInteractionNotAllowed)
        #expect(throws: LoopStoreError.keychain(errSecInteractionNotAllowed)) { try env.store.load() }
        env.secrets.readError = nil
        #expect(try env.store.load() == library)
        #expect(!env.secrets.log.contains { $0.hasPrefix("delete") })
    }

    @Test func anUnreadableIndexIsAnErrorNotNoLoops() throws {
        let env = Env()
        defer { env.cleanUp() }
        try FileManager.default.createDirectory(at: env.indexURL, withIntermediateDirectories: true)
        #expect(throws: (any Error).self) { try env.store.load() }
        let garbage = Env()
        defer { garbage.cleanUp() }
        try FileManager.default.createDirectory(at: garbage.dir, withIntermediateDirectories: true)
        try Data("{".utf8).write(to: garbage.indexURL)
        #expect(throws: (any Error).self) { try garbage.store.load() }
    }

    @Test func peekNeverWrites() throws {
        let env = Env()
        defer { env.cleanUp() }
        let library = try Self.threeLoops()
        try env.store.save(library)
        try env.secrets.delete(account: Self.trek.loopId.hex) // its loop will be dropped on load
        let before = try Data(contentsOf: env.indexURL)
        let peeked = try env.store.peek()
        #expect(peeked.saved(Self.trek.loopId) == nil)
        #expect(try Data(contentsOf: env.indexURL) == before) // load() would rewrite it
        _ = try env.store.load()
        #expect(try Data(contentsOf: env.indexURL) != before)
    }

    @Test func peekDoesNotMigrateAnM3File() throws {
        let env = Env()
        defer { env.cleanUp() }
        try FileManager.default.createDirectory(at: env.dir, withIntermediateDirectories: true)
        try Data(Self.legacyJSON.utf8).write(to: env.legacyURL)
        env.secrets.put(Fixtures.keyBytes, Fixtures.loopId.hex)
        #expect(try env.store.peek().saved.map(\.loop) == [Fixtures.loop])
        #expect(FileManager.default.fileExists(atPath: env.legacyURL.path))
        #expect(!FileManager.default.fileExists(atPath: env.indexURL.path))
    }

    // MARK: - Ended loops

    @Test func endedLoopsSurviveRemoveFromHistoryAndRelaunch() throws {
        let env = Env()
        defer { env.cleanUp() }
        var library = try Self.threeLoops()
        let old = try #require(library.past.first).loopId
        library.removePast(old)
        try env.store.save(library)
        let loaded = try env.store.load()
        #expect(loaded.past.isEmpty)
        #expect(loaded.hasEnded(old))
        #expect(loaded == library)
    }

    @Test func anIndexWithoutEndedIdsTakesThemFromPast() throws {
        let env = Env()
        defer { env.cleanUp() }
        let library = try Self.threeLoops()
        try env.store.save(library)
        // An index written before the set existed.
        var json = try JSONSerialization.jsonObject(with: Data(contentsOf: env.indexURL)) as! [String: Any]
        #expect(json["endedLoopIds"] != nil)
        json["endedLoopIds"] = nil
        try JSONSerialization.data(withJSONObject: json).write(to: env.indexURL)
        let loaded = try env.store.load()
        #expect(loaded.endedLoopIds == Set(library.past.map(\.loopId)))
    }

    // MARK: - Signing keys

    @Test func aCombinedItemFromAnEarlierBuildMovesItsSigningKeyOnSave() throws {
        let env = Env()
        defer { env.cleanUp() }
        var library = LoopLibrary()
        try library.add(Self.trek, at: Self.t0)
        try env.store.save(library)
        let account = Self.trek.loopId.hex
        let signing = Self.trek.signingKey!.rawRepresentation
        // As the first M3.1 builds stored it.
        try env.secrets.delete(account: account + ".starter")
        env.secrets.put(Self.trek.keyData + signing, account)

        let loaded = try env.store.load()
        #expect(loaded.saved(Self.trek.loopId)?.loop.isStarter == true)
        try env.store.save(loaded)
        #expect(env.secrets.item(account + ".starter") == signing)
        #expect(env.secrets.accessibility(account + ".starter") == .whenUnlocked)
        #expect(env.secrets.item(account) == Self.trek.keyData)
        #expect(try env.store.load() == library)
    }

    @Test func aLockedPhoneKeepsTheCombinedItemUntilTheSigningKeyCanMove() throws {
        let env = Env()
        defer { env.cleanUp() }
        let account = Self.trek.loopId.hex
        let combined = Self.trek.keyData + Self.trek.signingKey!.rawRepresentation
        var library = LoopLibrary()
        try library.add(Self.trek, at: Self.t0)
        try env.store.save(library)
        try env.secrets.delete(account: account + ".starter")
        env.secrets.put(combined, account)
        env.secrets.locked = [account + ".starter"]

        let loaded = try env.store.load()
        #expect(loaded.saved(Self.trek.loopId)?.loop.isStarter == true) // from the combined item
        try env.store.save(loaded) // e.g. members seen, in a pocket
        #expect(env.secrets.item(account) == combined)

        env.secrets.locked = []
        try env.store.save(loaded)
        #expect(env.secrets.item(account) == Self.trek.keyData)
        #expect(env.secrets.item(account + ".starter") == Self.trek.signingKey!.rawRepresentation)
    }

    @Test func aSigningKeyLockedAwayLoadsTheLoopWithoutItAndKeepsIt() throws {
        let env = Env()
        defer { env.cleanUp() }
        let library = try Self.threeLoops()
        try env.store.save(library)
        let account = Self.trek.loopId.hex
        env.secrets.locked = [account + ".starter"]

        let loaded = try env.store.load()
        #expect(loaded.saved.count == library.saved.count) // nothing dropped
        #expect(loaded.saved(Self.trek.loopId)?.loop.isStarter == false)
        #expect(loaded.saved(Self.home.loopId)?.loop.isStarter == true)
        try env.store.save(loaded)
        #expect(!env.secrets.log.contains { $0.hasPrefix("delete") })

        env.secrets.locked = []
        #expect(try env.store.load() == library) // unlocked: endable again
    }

    @Test func aSaveWhileLockedLeavesAnUnreadableSigningItemAndTheLoopKeyAlone() throws {
        // Loaded unlocked (endable), then the phone locks and a save runs
        // (members seen, in a pocket): the signing key must not fall back
        // into the after-first-unlock loop item.
        let env = Env()
        defer { env.cleanUp() }
        var library = try Self.threeLoops()
        try env.store.save(library)
        let account = Self.trek.loopId.hex
        let writes = env.secrets.log.count
        env.secrets.locked = [account + ".starter", Self.home.loopId.hex + ".starter"]
        _ = library.noteMembers(["EVE"], in: Self.trek.loopId)
        try env.store.save(library)
        #expect(env.secrets.item(account) == Self.trek.keyData)
        #expect(env.secrets.accessibility(account) == .afterFirstUnlock)
        #expect(env.secrets.item(account + ".starter") == Self.trek.signingKey!.rawRepresentation)
        #expect(env.secrets.log.count == writes) // nothing rewritten
        env.secrets.locked = []
        #expect(try env.store.load() == library)
    }

    @Test func aSigningItemThatCantBeAddedWhileLockedFallsBackToTheCombinedItem() throws {
        // A loop started on this phone whose signing item doesn't exist yet
        // and can't be added now: kept with the loop key rather than lost.
        let env = Env()
        defer { env.cleanUp() }
        var library = LoopLibrary()
        try library.add(Self.trek, at: Self.t0)
        let account = Self.trek.loopId.hex
        env.secrets.locked = [account + ".starter"]
        env.secrets.lockedReadsFindNothing = true
        try env.store.save(library)
        #expect(env.secrets.item(account) == Self.trek.keyData + Self.trek.signingKey!.rawRepresentation)
        #expect(env.secrets.item(account + ".starter") == nil)
    }

    @Test func signingKeyItemIsThisDeviceOnlyWhenUnlocked() {
        let query = KeychainKeyStorage.addQuery(Data([1]), account: "abc.starter", accessibility: .whenUnlocked)
        #expect(query[kSecAttrAccessible as String] as? String == kSecAttrAccessibleWhenUnlockedThisDeviceOnly as String)
        let update = KeychainKeyStorage.updateAttributes(Data([1]), accessibility: .whenUnlocked)
        #expect(update[kSecAttrAccessible as String] as? String == kSecAttrAccessibleWhenUnlockedThisDeviceOnly as String)
    }

    // MARK: - Migration from the M3 single-loop file

    /// `loop.json` exactly as the M3 store wrote it for `Fixtures.loop`.
    static let legacyJSON = """
        {"loopId":"AAECAwQFBgcICQoLDA0ODw==","name":"SUNDAY RIDE","templateId":1,\
        "keys":[{"label":"STOPPING","urgent":false},{"label":"HAZARD","urgent":true},\
        {"label":"REGROUP","urgent":false},{"label":"PUNCTURE","urgent":false},\
        {"label":"LEFT","urgent":false},{"label":"RIGHT","urgent":false}],\
        "version":1,"editor":72623859790382856}
        """

    @Test func anM3InstallBecomesOneSavedActiveLoop() throws {
        let env = Env()
        defer { env.cleanUp() }
        try FileManager.default.createDirectory(at: env.dir, withIntermediateDirectories: true)
        try Data(Self.legacyJSON.utf8).write(to: env.legacyURL)
        env.secrets.put(Fixtures.keyBytes, Fixtures.loopId.hex)

        let library = try env.store.load()
        #expect(library.saved.map(\.loop) == [Fixtures.loop])
        #expect(library.activeId == Fixtures.loopId)
        #expect(library.past.isEmpty)
        #expect(!env.secrets.log.contains { $0.hasPrefix("delete") })
        // Migrated once: the new index replaces the old file.
        #expect(FileManager.default.fileExists(atPath: env.indexURL.path))
        #expect(!FileManager.default.fileExists(atPath: env.legacyURL.path))
        #expect(try env.store.load() == library)
    }

    @Test func anM3ConfigWithoutItsKeyMigratesToNoLoops() throws {
        let env = Env()
        defer { env.cleanUp() }
        try FileManager.default.createDirectory(at: env.dir, withIntermediateDirectories: true)
        try Data(Self.legacyJSON.utf8).write(to: env.legacyURL)
        #expect(try env.store.load() == LoopLibrary())
        #expect(!FileManager.default.fileExists(atPath: env.legacyURL.path))
    }

    @Test func aMigrationThatCantReadTheKeyYetKeepsTheOldFile() throws {
        let env = Env()
        defer { env.cleanUp() }
        try FileManager.default.createDirectory(at: env.dir, withIntermediateDirectories: true)
        try Data(Self.legacyJSON.utf8).write(to: env.legacyURL)
        env.secrets.put(Fixtures.keyBytes, Fixtures.loopId.hex)
        env.secrets.readError = LoopStoreError.keychain(errSecInteractionNotAllowed)
        #expect(throws: LoopStoreError.self) { try env.store.load() }
        #expect(FileManager.default.fileExists(atPath: env.legacyURL.path))
        env.secrets.readError = nil
        #expect(try env.store.load().saved.map(\.loop) == [Fixtures.loop])
    }

    // MARK: - Keychain attributes

    @Test func indexIsWrittenWithFileProtection() {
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
