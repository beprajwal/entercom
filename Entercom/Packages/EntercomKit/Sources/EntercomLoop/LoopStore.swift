import CryptoKit
import EntercomCore
import Foundation
import Security

/// Persists every loop on this device (M3.1 spec §8): the saved loops with
/// their keys, which one is on air, and PAST.
public protocol LoopStore: Sendable {
    /// Everything stored; an empty library when nothing is.
    func load() throws -> LoopLibrary
    /// As `load`, but never writes anything (no index repair, no
    /// migration): safe beside saves running at the same time.
    func peek() throws -> LoopLibrary
    /// Replaces what is stored with `library`. Keys of loops that are no
    /// longer saved (left, ended) are deleted; no other loop's key is touched.
    func save(_ library: LoopLibrary) throws
}

/// A store that forgets on relaunch: for tests and previews.
extension LoopStore {
    public func peek() throws -> LoopLibrary { try load() }
}

public final class InMemoryLoopStore: LoopStore, @unchecked Sendable {
    private let lock = NSLock()
    private var library: LoopLibrary

    public init(_ library: LoopLibrary = LoopLibrary()) { self.library = library }

    public func load() throws -> LoopLibrary { lock.withLock { library } }
    public func save(_ library: LoopLibrary) throws { lock.withLock { self.library = library } }
}

/// When a Keychain item may be read.
public enum KeyAccessibility: Sendable, Equatable {
    /// After the first unlock since boot, also while locked (a loop key: the
    /// radio keeps decrypting in a pocket).
    case afterFirstUnlock
    /// Only while the device is unlocked (a starter's signing key: ending a
    /// loop is always a user action on an unlocked phone).
    case whenUnlocked
}

/// Where `KeychainLoopStore` keeps loop secrets: one item per loop (account
/// = loopId hex) and, on the starter's phone, one for its signing key
/// (account = loopId hex + `.starter`). A seam so the file half can be
/// tested without writing to the developer's real keychain.
public protocol LoopKeyStorage: Sendable {
    /// The item for `account`, nil only if there definitely is none. Any
    /// other failure (locked before first unlock, keychain unavailable)
    /// throws, so callers never mistake "can't read now" for "gone".
    func read(account: String) throws -> Data?
    /// Adds the item, or replaces it (data and accessibility) in place if
    /// `account` already has one. If it has one that can't be replaced now,
    /// throws `LoopStoreError.existingItemNotWritable`.
    func write(_ data: Data, account: String, accessibility: KeyAccessibility) throws
    /// Removes `account`'s item; no error if there is none.
    func delete(account: String) throws
    /// Every account that has an item.
    func accounts() throws -> [String]
}

extension LoopKeyStorage {
    /// A loop key's item: readable after first unlock.
    public func write(_ data: Data, account: String) throws {
        try write(data, account: account, accessibility: .afterFirstUnlock)
    }
}

public enum LoopStoreError: Error, Equatable, Sendable {
    case keychain(OSStatus)
    /// The item exists (add said duplicate) but can't be updated now —
    /// e.g. a when-unlocked item while the phone is locked.
    case existingItemNotWritable(OSStatus)
}

/// Loop keys as generic-password items in the Keychain.
///
/// Loop keys: `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`: a
/// walkie-talkie must keep decrypting with the screen locked in a pocket, so
/// "after first unlock" rather than "when unlocked". Starter signing keys:
/// `kSecAttrAccessibleWhenUnlockedThisDeviceOnly` — only END LOOP uses one,
/// and that is always a user action on an unlocked phone. "This device
/// only" keeps both out of backups and iCloud Keychain, so a loop never
/// silently spreads to another device. The data-protection keychain is requested on macOS too,
/// where that attribute is otherwise ignored.
///
/// **macOS:** the data-protection keychain needs a signed build with an
/// application-identifier entitlement (`com.apple.application-identifier`,
/// i.e. a provisioning profile / team signing — keychain-access-groups
/// follow from it). An ad-hoc or unsigned build (including `swift test`)
/// gets `errSecMissingEntitlement` (-34018) from every call. The app target
/// must be signed for macOS runs; tests use an in-memory `LoopKeyStorage`.
public struct KeychainKeyStorage: LoopKeyStorage {
    public static let service = "com.beprajwal.entercom.loop"

    public init() {}

    static func baseQuery() -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecUseDataProtectionKeychain as String: true,
        ]
    }

    static func addQuery(_ data: Data, account: String, accessibility: KeyAccessibility = .afterFirstUnlock) -> [String: Any] {
        var query = baseQuery()
        query[kSecAttrAccount as String] = account
        query.merge(updateAttributes(data, accessibility: accessibility)) { $1 }
        return query
    }

    /// What `write` sets on an existing item (`SecItemUpdate`).
    static func updateAttributes(_ data: Data, accessibility: KeyAccessibility = .afterFirstUnlock) -> [String: Any] {
        [
            kSecAttrAccessible as String: accessibility.secValue,
            kSecValueData as String: data,
        ]
    }

    public func read(account: String) throws -> Data? {
        var query = Self.baseQuery()
        query[kSecAttrAccount as String] = account
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw LoopStoreError.keychain(status) }
        return result as? Data
    }

    /// Add, or update in place: never delete-then-add, which could lose the
    /// key if the add failed.
    public func write(_ data: Data, account: String, accessibility: KeyAccessibility) throws {
        var status = SecItemAdd(Self.addQuery(data, account: account, accessibility: accessibility) as CFDictionary, nil)
        if status == errSecDuplicateItem {
            var query = Self.baseQuery()
            query[kSecAttrAccount as String] = account
            status = SecItemUpdate(
                query as CFDictionary, Self.updateAttributes(data, accessibility: accessibility) as CFDictionary
            )
            guard status == errSecSuccess else { throw LoopStoreError.existingItemNotWritable(status) }
        }
        guard status == errSecSuccess else { throw LoopStoreError.keychain(status) }
    }

    public func delete(account: String) throws {
        var query = Self.baseQuery()
        query[kSecAttrAccount as String] = account
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw LoopStoreError.keychain(status) }
    }

    public func accounts() throws -> [String] {
        var query = Self.baseQuery()
        query[kSecReturnAttributes as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitAll
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return [] }
        guard status == errSecSuccess else { throw LoopStoreError.keychain(status) }
        return (result as? [[String: Any]] ?? []).compactMap { $0[kSecAttrAccount as String] as? String }
    }
}
extension KeyAccessibility {
    var secValue: CFString {
        switch self {
        case .afterFirstUnlock: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        case .whenUnlocked: kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        }
    }
}

/// The production store: each saved loop's secrets in the Keychain (see
/// `KeychainKeyStorage`; one item per loop with its `key(32)`, and on the
/// phone that started it a second, when-unlocked item with the starter's
/// Ed25519 signing key (32)), everything else
/// as one JSON index in Application Support — saved loops, which is on air
/// (`activeLoopId`), and PAST (never a key). The JSON is not secret (names,
/// labels, ids, public keys), and keeping it out of the Keychain keeps it
/// readable for debugging and cheap to rewrite on every edit.
///
/// Never loses a key: `save` writes every new or changed key before the
/// JSON, and deletes a key only after the JSON no longer names its loop, and
/// only that loop's; `load` drops a saved loop only when its key is
/// definitely missing. A failed delete leaves an orphan item that no JSON
/// names and the next `save` removes.
///
/// Migration: an M3 install (`loop.json`, one loop) loads as one saved loop
/// on air; the index is written and the old file removed. A loop item of the
/// first M3.1 builds (`key(32) + signingKey(32)` in one after-first-unlock
/// item) still loads; the next `save` moves the signing key to its own item
/// and only then cuts the loop item down to the key. If that write fails
/// (the phone is locked) the combined item is kept as it is.
///
/// A signing key that can't be read (the phone is locked: its item is
/// when-unlocked) loads as none — the loop is kept, just not endable from
/// this load; `load` again once unlocked.
public struct KeychainLoopStore: LoopStore {
    public static let fileName = "loops.json"
    /// The M3 single-loop file.
    public static let legacyFileName = "loop.json"
    /// Atomic, and readable after first unlock like the key (a locked phone
    /// in a pocket keeps working).
    static let writingOptions: Data.WritingOptions = [.atomic, .completeFileProtectionUntilFirstUserAuthentication]

    private let directory: URL
    private let keys: LoopKeyStorage

    /// - Parameter directory: defaults to `Application Support/Entercom`.
    public init(directory: URL? = nil, keys: LoopKeyStorage = KeychainKeyStorage()) {
        self.directory = directory
            ?? URL.applicationSupportDirectory.appendingPathComponent("Entercom", isDirectory: true)
        self.keys = keys
    }

    private var indexURL: URL { directory.appendingPathComponent(Self.fileName) }
    private var legacyURL: URL { directory.appendingPathComponent(Self.legacyFileName) }

    /// An empty library only when nothing is stored. A saved loop whose key
    /// is definitely gone (a backup restored onto another device: the key is
    /// this-device-only) is dropped; any other failure (unreadable file,
    /// keychain not readable yet) throws and leaves everything in place.
    public func load() throws -> LoopLibrary { try load(writing: true) }

    /// Reads only: a dropped loop isn't written out, an M3 file isn't migrated.
    public func peek() throws -> LoopLibrary { try load(writing: false) }

    private func load(writing: Bool) throws -> LoopLibrary {
        if let json = try Self.contents(of: indexURL) {
            let index = try JSONDecoder().decode(StoredIndex.self, from: json)
            var saved: [SavedLoop] = []
            for record in index.saved {
                let account = record.loopId.hex
                guard let secret = try keys.read(account: account) else { continue }
                let signing = record.starter == nil ? nil : try? keys.read(account: Self.signingAccount(account))
                guard let loop = try record.loop(secret: secret, signingSecret: signing) else { continue }
                saved.append(SavedLoop(
                    loop: loop, joinedAt: record.joinedAt, lastOnAir: record.lastOnAir, membersSeen: record.membersSeen,
                    nodesSeen: Set((record.nodesSeen ?? []).map(NodeID.init))
                ))
            }
            let library = LoopLibrary(
                saved: saved, activeId: index.activeLoopId, past: index.past,
                endedLoopIds: Set(index.endedLoopIds ?? [])
            )
            if writing, saved.count != index.saved.count { try? writeIndex(library) }
            return library
        }
        if let json = try Self.contents(of: legacyURL) {
            return try migrate(json, writing: writing)
        }
        return LoopLibrary()
    }

    private func migrate(_ json: Data, writing: Bool = true) throws -> LoopLibrary {
        let stored = try JSONDecoder().decode(LegacyLoop.self, from: json)
        guard let loopId = LoopID(stored.loopId),
              let keyData = try keys.read(account: loopId.hex), keyData.count == Loop.keySize else {
            // A config without its key was "no loop" in M3 too.
            if writing { try? FileManager.default.removeItem(at: legacyURL) }
            return LoopLibrary()
        }
        let created = (try? FileManager.default.attributesOfItem(atPath: legacyURL.path)[.creationDate]) as? Date
        let loop = Loop(loopId: loopId, key: SymmetricKey(data: keyData), config: try stored.config())
        let library = LoopLibrary(saved: [SavedLoop(loop: loop, joinedAt: created ?? Date())], activeId: loopId)
        guard writing else { return library }
        try save(library)
        try? FileManager.default.removeItem(at: legacyURL)
        return library
    }

    /// The signing key's item for the loop whose item is `account`.
    static func signingAccount(_ account: String) -> String { account + ".starter" }

    public func save(_ library: LoopLibrary) throws {
        // Keys first: the JSON must never name a loop whose key isn't there.
        // Unchanged keys (config edits, members seen) are left alone.
        for entry in library.saved {
            let account = entry.loop.loopId.hex
            let key = entry.loop.keyData
            var secret = key
            var signingOut = false
            if let signing = entry.loop.signingKey?.rawRepresentation {
                switch writeSigningKey(signing, for: account) {
                case .stored: break
                case .absent:
                    // No signing item and none can be added now (locked):
                    // it stays with the loop key, as the first M3.1 builds
                    // kept it, rather than being lost.
                    secret += signing
                case .unavailable:
                    // Its item exists but is out of reach (locked). Leave
                    // both items as they are — never fold it back into the
                    // after-first-unlock loop item.
                    signingOut = true
                }
            }
            let existing = try? keys.read(account: account)
            if signingOut {
                // Only a missing or wrong loop key is written, key alone.
                if existing.map({ !($0.count >= key.count && safeCompare($0.prefix(key.count), key)) }) ?? true {
                    try keys.write(key, account: account)
                }
            } else if existing.map({ !($0.count == secret.count && safeCompare($0, secret)) }) ?? true {
                try keys.write(secret, account: account)
            }
        }
        try writeIndex(library)
        // Only now that the JSON no longer names them can old keys go. Best
        // effort: an orphan is never read and goes with the next save. A
        // saved loop's signing item stays even when it couldn't be read.
        let keep = Set(library.saved.flatMap { [$0.loop.loopId.hex, Self.signingAccount($0.loop.loopId.hex)] })
        for account in (try? keys.accounts()) ?? [] where !keep.contains(account) {
            try? keys.delete(account: account)
        }
    }

    private enum SigningItem {
        /// Its own item holds it.
        case stored
        /// There is definitely no item and one couldn't be added.
        case absent
        /// An item exists (or may) but can't be read or updated right now.
        case unavailable
    }

    /// Writes the signing key's own item unless it already holds it.
    private func writeSigningKey(_ signing: Data, for account: String) -> SigningItem {
        let item = Self.signingAccount(account)
        let existing: Data?
        do {
            existing = try keys.read(account: item)
        } catch {
            return .unavailable // it may well be there, locked
        }
        if let existing, safeCompare(existing, signing) { return .stored }
        do {
            try keys.write(signing, account: item, accessibility: .whenUnlocked)
            return .stored
        } catch LoopStoreError.existingItemNotWritable {
            return .unavailable
        } catch {
            return existing == nil ? .absent : .unavailable
        }
    }

    private func writeIndex(_ library: LoopLibrary) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let json = try JSONEncoder().encode(StoredIndex(library))
        try json.write(to: indexURL, options: Self.writingOptions)
        var url = indexURL
        var values = URLResourceValues()
        values.isExcludedFromBackup = true // useless without the device-only keys
        try? url.setResourceValues(values)
    }

    /// The file's bytes, nil only if it doesn't exist.
    private static func contents(of url: URL) throws -> Data? {
        do {
            return try Data(contentsOf: url)
        } catch CocoaError.fileReadNoSuchFile, CocoaError.fileNoSuchFile {
            return nil
        }
    }
}

/// JSON shape of the whole library (format 2; `endedLoopIds` was added
/// later and is absent from older files).
private struct StoredIndex: Codable {
    var format = 2
    var activeLoopId: LoopID?
    var saved: [StoredSaved]
    var past: [PastLoop]
    var endedLoopIds: [LoopID]?

    init(_ library: LoopLibrary) {
        activeLoopId = library.activeId
        saved = library.saved.map(StoredSaved.init)
        past = library.past
        endedLoopIds = library.endedLoopIds.sorted { $0.hex < $1.hex }
    }
}

private struct StoredStarter: Codable {
    var publicKey: Data
    var nodeId: UInt64
    var name: String
    var startedAtMillis: UInt64
}

/// A saved loop minus its secrets.
private struct StoredSaved: Codable {
    var loopId: LoopID
    var name: String
    var templateId: TemplateID
    var keys: [PresetKey]
    var version: UInt32
    var editor: UInt64
    var starter: StoredStarter?
    var joinedAt: Date
    var lastOnAir: Date?
    var membersSeen: [String]
    /// Absent from indexes written before it existed.
    var nodesSeen: [UInt64]?

    init(_ entry: SavedLoop) {
        let loop = entry.loop
        loopId = loop.loopId
        name = loop.config.name
        templateId = loop.config.template.id
        keys = loop.config.template.keys
        version = loop.config.version
        editor = loop.config.editor.raw
        starter = loop.starter.map {
            StoredStarter(publicKey: $0.publicKey, nodeId: $0.nodeId.raw, name: $0.name, startedAtMillis: $0.startedAtMillis)
        }
        joinedAt = entry.joinedAt
        lastOnAir = entry.lastOnAir
        membersSeen = entry.membersSeen
        nodesSeen = entry.nodesSeen.map(\.raw).sorted()
    }

    /// Nil when `secret` isn't a loop's Keychain item (treated as missing).
    /// The signing key comes from a combined (older) item, else from
    /// `signingSecret`, and only if it matches the starter's public key.
    func loop(secret: Data, signingSecret: Data? = nil) throws -> Loop? {
        guard secret.count == Loop.keySize || secret.count == Loop.keySize * 2 else { return nil }
        let config = try LoopConfig(
            name: name, template: LoopTemplate(decoding: templateId, keys: keys), version: version, editor: NodeID(editor)
        )
        let starter = try starter.map {
            try LoopStarter(
                publicKey: $0.publicKey, nodeId: NodeID($0.nodeId), name: $0.name,
                startedAt: Date(timeIntervalSince1970: TimeInterval($0.startedAtMillis) / 1000)
            )
        }
        var signingKey: Curve25519.Signing.PrivateKey?
        let signingBytes = secret.count == Loop.keySize * 2 ? secret.suffix(32) : signingSecret
        if let signingBytes, signingBytes.count == 32,
           let key = try? Curve25519.Signing.PrivateKey(rawRepresentation: signingBytes),
           key.publicKey.rawRepresentation == starter?.publicKey {
            signingKey = key
        }
        return Loop(
            loopId: loopId, key: SymmetricKey(data: secret.prefix(Loop.keySize)), config: config,
            starter: starter, signingKey: signingKey
        )
    }
}

/// JSON shape of the M3 single-loop file (`loop.json`), read for migration.
private struct LegacyLoop: Codable {
    var loopId: Data
    var name: String
    var templateId: TemplateID
    var keys: [PresetKey]
    var version: UInt32
    var editor: UInt64

    func config() throws -> LoopConfig {
        try LoopConfig(
            name: name, template: LoopTemplate(decoding: templateId, keys: keys), version: version, editor: NodeID(editor)
        )
    }
}
