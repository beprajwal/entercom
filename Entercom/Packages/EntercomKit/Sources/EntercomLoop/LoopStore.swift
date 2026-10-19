import CryptoKit
import EntercomCore
import Foundation
import Security

/// Persists the one active loop (M3 supports a single loop per device).
/// `delete()` is "leave loop": it removes the key and the config.
public protocol LoopStore: Sendable {
    func load() throws -> Loop?
    /// Replaces whatever loop was stored.
    func save(_ loop: Loop) throws
    func delete() throws
}

/// A store that forgets on relaunch: for tests and previews.
public final class InMemoryLoopStore: LoopStore, @unchecked Sendable {
    private let lock = NSLock()
    private var loop: Loop?

    public init(_ loop: Loop? = nil) { self.loop = loop }

    public func load() throws -> Loop? { lock.withLock { loop } }
    public func save(_ loop: Loop) throws { lock.withLock { self.loop = loop } }
    public func delete() throws { lock.withLock { loop = nil } }
}

/// Where `KeychainLoopStore` keeps loop keys. A seam so the file half can be
/// tested without writing to the developer's real keychain.
public protocol LoopKeyStorage: Sendable {
    /// The key for `account`, nil only if there definitely is none. Any
    /// other failure (locked before first unlock, keychain unavailable)
    /// throws, so callers never mistake "can't read now" for "gone".
    func read(account: String) throws -> Data?
    /// Adds the key, or replaces it in place if `account` already has one.
    func write(_ data: Data, account: String) throws
    /// Removes every loop key ("leave loop").
    func deleteAll() throws
    /// Removes every loop key except `account`'s (one active loop: there is
    /// never more than one worth keeping).
    func deleteAll(except account: String) throws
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

    public func deleteAll() throws {
        let status = SecItemDelete(Self.baseQuery() as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw LoopStoreError.keychain(status) }
    }

    public func deleteAll(except keep: String) throws {
        var query = Self.baseQuery()
        query[kSecReturnAttributes as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitAll
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return }
        guard status == errSecSuccess else { throw LoopStoreError.keychain(status) }
        let accounts = (result as? [[String: Any]] ?? []).compactMap { $0[kSecAttrAccount as String] as? String }
        for account in accounts where account != keep {
            var delete = Self.baseQuery()
            delete[kSecAttrAccount as String] = account
            let status = SecItemDelete(delete as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw LoopStoreError.keychain(status) }
        }
    }
}

/// The production store: the key in the Keychain (see `KeychainKeyStorage`),
/// everything else as JSON in Application Support. The JSON is not secret
/// (name, labels, ids), and keeping it out of the Keychain keeps it readable
/// for debugging and cheap to rewrite on every config edit.
///
/// Never loses the key: `save` adds the new key before touching the JSON and
/// removes other keys only after the JSON points at the new one, and `load`
/// discards the JSON only when the key is definitely missing.
public struct KeychainLoopStore: LoopStore {
    public static let fileName = "loop.json"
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

    private var fileURL: URL { directory.appendingPathComponent(Self.fileName) }

    /// Nil only when there is no config file, or the config's key is
    /// definitely gone. Any other failure (unreadable file, keychain not
    /// readable yet) throws and leaves everything in place.
    public func load() throws -> Loop? {
        let json: Data
        do {
            json = try Data(contentsOf: fileURL)
        } catch CocoaError.fileReadNoSuchFile, CocoaError.fileNoSuchFile {
            return nil
        }
        let stored = try JSONDecoder().decode(StoredLoop.self, from: json)
        guard let loopId = LoopID(stored.loopId),
              let keyData = try keys.read(account: loopId.hex), keyData.count == Loop.keySize else {
            // Config without its key: a backup restored onto another device
            // (the key is this-device-only) or a half-finished leave. Either
            // way there is no usable loop; drop the orphan so L1 shows.
            try? FileManager.default.removeItem(at: fileURL)
            return nil
        }
        return Loop(loopId: loopId, key: SymmetricKey(data: keyData), config: try stored.config())
    }

    public func save(_ loop: Loop) throws {
        let account = loop.loopId.hex
        // Key first: the JSON must never point at a key that isn't there.
        // Same loop (a config edit): the key is already there, leave it be.
        // New loop: add its key alongside the old one.
        let existing = try? keys.read(account: account)
        if existing.map({ !safeCompare($0, loop.keyData) }) ?? true {
            try keys.write(loop.keyData, account: account)
        }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let json = try JSONEncoder().encode(StoredLoop(loop))
        try json.write(to: fileURL, options: Self.writingOptions)
        var url = fileURL
        var values = URLResourceValues()
        values.isExcludedFromBackup = true // useless without the device-only key
        try? url.setResourceValues(values)
        // Only now that the JSON names the new loop can the old key go.
        try keys.deleteAll(except: account)
    }

    public func delete() throws {
        // File first: if deleting the key then fails, the device already
        // reads as "no loop". (`load` also copes with the reverse.)
        if FileManager.default.fileExists(atPath: fileURL.path) {
            try FileManager.default.removeItem(at: fileURL)
        }
        try keys.deleteAll()
    }
}

/// JSON shape of a loop minus its key.
private struct StoredLoop: Codable {
    var loopId: Data
    var name: String
    var templateId: TemplateID
    var keys: [PresetKey]
    var version: UInt32
    var editor: UInt64

    init(_ loop: Loop) {
        loopId = loop.loopId.bytes
        name = loop.config.name
        templateId = loop.config.template.id
        keys = loop.config.template.keys
        version = loop.config.version
        editor = loop.config.editor.raw
    }

    func config() throws -> LoopConfig {
        try LoopConfig(
            name: name, template: LoopTemplate(id: templateId, keys: keys), version: version, editor: NodeID(editor)
        )
    }
}
