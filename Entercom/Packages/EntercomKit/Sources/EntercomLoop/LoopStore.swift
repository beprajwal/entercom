import CryptoKit
import EntercomCore
import Foundation
import Security

/// Persists every loop on this device (M3.1 spec §8): the saved loops with
/// their keys, which one is on air, and PAST.
public protocol LoopStore: Sendable {
    /// Everything stored; an empty library when nothing is.
    func load() throws -> LoopLibrary
    /// Replaces what is stored with `library`. Keys of loops that are no
    /// longer saved (left, ended) are deleted; no other loop's key is touched.
    func save(_ library: LoopLibrary) throws
}

/// A store that forgets on relaunch: for tests and previews.
public final class InMemoryLoopStore: LoopStore, @unchecked Sendable {
    private let lock = NSLock()
    private var library: LoopLibrary

    public init(_ library: LoopLibrary = LoopLibrary()) { self.library = library }

    public func load() throws -> LoopLibrary { lock.withLock { library } }
    public func save(_ library: LoopLibrary) throws { lock.withLock { self.library = library } }
}

/// Where `KeychainLoopStore` keeps loop secrets, one item per loop (account
/// = loopId hex). A seam so the file half can be tested without writing to
/// the developer's real keychain.
public protocol LoopKeyStorage: Sendable {
    /// The item for `account`, nil only if there definitely is none. Any
    /// other failure (locked before first unlock, keychain unavailable)
    /// throws, so callers never mistake "can't read now" for "gone".
    func read(account: String) throws -> Data?
    /// Adds the item, or replaces it in place if `account` already has one.
    func write(_ data: Data, account: String) throws
    /// Removes `account`'s item; no error if there is none.
    func delete(account: String) throws
    /// Every account that has an item.
    func accounts() throws -> [String]
}

public enum LoopStoreError: Error, Equatable, Sendable {
    case keychain(OSStatus)
}

/// Loop keys as generic-password items in the Keychain.
///
/// `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`: a walkie-talkie must
/// keep decrypting with the screen locked in a pocket, so "after first
/// unlock" rather than "when unlocked"; "this device only" keeps the key out
/// of backups and iCloud Keychain, so a loop never silently spreads to
/// another device. The data-protection keychain is requested on macOS too,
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

    static func addQuery(_ data: Data, account: String) -> [String: Any] {
        var query = baseQuery()
        query[kSecAttrAccount as String] = account
        query.merge(updateAttributes(data)) { $1 }
        return query
    }

    /// What `write` sets on an existing item (`SecItemUpdate`).
    static func updateAttributes(_ data: Data) -> [String: Any] {
        [
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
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
    public func write(_ data: Data, account: String) throws {
        var status = SecItemAdd(Self.addQuery(data, account: account) as CFDictionary, nil)
        if status == errSecDuplicateItem {
            var query = Self.baseQuery()
            query[kSecAttrAccount as String] = account
            status = SecItemUpdate(query as CFDictionary, Self.updateAttributes(data) as CFDictionary)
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


/// The production store: each saved loop's secrets in the Keychain (see
/// `KeychainKeyStorage`; one item per loop: `key(32)`, plus the starter's
/// Ed25519 signing key (32) on the phone that started it), everything else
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
/// on air; the index is written and the old file removed.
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
    public func load() throws -> LoopLibrary {
        if let json = try Self.contents(of: indexURL) {
            let index = try JSONDecoder().decode(StoredIndex.self, from: json)
            var saved: [SavedLoop] = []
            for record in index.saved {
                guard let secret = try keys.read(account: record.loopId.hex),
                      let loop = try record.loop(secret: secret) else { continue }
                saved.append(SavedLoop(
                    loop: loop, joinedAt: record.joinedAt, lastOnAir: record.lastOnAir, membersSeen: record.membersSeen
                ))
            }
            let library = LoopLibrary(saved: saved, activeId: index.activeLoopId, past: index.past)
            if saved.count != index.saved.count { try? writeIndex(library) }
            return library
        }
        if let json = try Self.contents(of: legacyURL) {
            return try migrate(json)
        }
        return LoopLibrary()
    }

    private func migrate(_ json: Data) throws -> LoopLibrary {
        let stored = try JSONDecoder().decode(LegacyLoop.self, from: json)
        guard let loopId = LoopID(stored.loopId),
              let keyData = try keys.read(account: loopId.hex), keyData.count == Loop.keySize else {
            // A config without its key was "no loop" in M3 too.
            try? FileManager.default.removeItem(at: legacyURL)
            return LoopLibrary()
        }
        let created = (try? FileManager.default.attributesOfItem(atPath: legacyURL.path)[.creationDate]) as? Date
        let loop = Loop(loopId: loopId, key: SymmetricKey(data: keyData), config: try stored.config())
        let library = LoopLibrary(saved: [SavedLoop(loop: loop, joinedAt: created ?? Date())], activeId: loopId)
        try save(library)
        try? FileManager.default.removeItem(at: legacyURL)
        return library
    }

    public func save(_ library: LoopLibrary) throws {
        // Keys first: the JSON must never name a loop whose key isn't there.
        // Unchanged keys (config edits, members seen) are left alone.
        for entry in library.saved {
            let account = entry.loop.loopId.hex
            let secret = entry.loop.secretData
            let existing = try? keys.read(account: account)
            if existing.map({ !safeCompare($0, secret) }) ?? true {
                try keys.write(secret, account: account)
            }
        }
        try writeIndex(library)
        // Only now that the JSON no longer names them can old keys go. Best
        // effort: an orphan is never read and goes with the next save.
        let keep = Set(library.saved.map { $0.loop.loopId.hex })
        for account in (try? keys.accounts()) ?? [] where !keep.contains(account) {
            try? keys.delete(account: account)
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

extension Loop {
    /// The Keychain item: `key(32)`, plus the signing key (32) on the
    /// starter's phone.
    var secretData: Data { keyData + (signingKey?.rawRepresentation ?? Data()) }
}

/// JSON shape of the whole library (format 2).
private struct StoredIndex: Codable {
    var format = 2
    var activeLoopId: LoopID?
    var saved: [StoredSaved]
    var past: [PastLoop]

    init(_ library: LoopLibrary) {
        activeLoopId = library.activeId
        saved = library.saved.map(StoredSaved.init)
        past = library.past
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
    }

    /// Nil when `secret` isn't a loop's Keychain item (treated as missing).
    func loop(secret: Data) throws -> Loop? {
        guard secret.count == Loop.keySize || secret.count == Loop.keySize * 2 else { return nil }
        let config = try LoopConfig(
            name: name, template: LoopTemplate(id: templateId, keys: keys), version: version, editor: NodeID(editor)
        )
        let starter = try starter.map {
            try LoopStarter(
                publicKey: $0.publicKey, nodeId: NodeID($0.nodeId), name: $0.name,
                startedAt: Date(timeIntervalSince1970: TimeInterval($0.startedAtMillis) / 1000)
            )
        }
        var signingKey: Curve25519.Signing.PrivateKey?
        if secret.count == Loop.keySize * 2,
           let key = try? Curve25519.Signing.PrivateKey(rawRepresentation: secret.suffix(32)),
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
            name: name, template: LoopTemplate(id: templateId, keys: keys), version: version, editor: NodeID(editor)
        )
    }
}
