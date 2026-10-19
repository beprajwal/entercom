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
    func read(account: String) throws -> Data?
    func write(_ data: Data, account: String) throws
    /// Removes every loop key (one active loop: there is never more than one
    /// worth keeping).
    func deleteAll() throws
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
        query[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        query[kSecValueData as String] = data
        return query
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

    public func write(_ data: Data, account: String) throws {
        let status = SecItemAdd(Self.addQuery(data, account: account) as CFDictionary, nil)
        guard status == errSecSuccess else { throw LoopStoreError.keychain(status) }
    }

    public func deleteAll() throws {
        let status = SecItemDelete(Self.baseQuery() as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw LoopStoreError.keychain(status) }
    }
}

/// The production store: the key in the Keychain (see `KeychainKeyStorage`),
/// everything else as JSON in Application Support. The JSON is not secret
/// (name, labels, ids), and keeping it out of the Keychain keeps it readable
/// for debugging and cheap to rewrite on every config edit.
public struct KeychainLoopStore: LoopStore {
    public static let fileName = "loop.json"

    private let directory: URL
    private let keys: LoopKeyStorage

    /// - Parameter directory: defaults to `Application Support/Entercom`.
    public init(directory: URL? = nil, keys: LoopKeyStorage = KeychainKeyStorage()) {
        self.directory = directory
            ?? URL.applicationSupportDirectory.appendingPathComponent("Entercom", isDirectory: true)
        self.keys = keys
    }

    private var fileURL: URL { directory.appendingPathComponent(Self.fileName) }

    public func load() throws -> Loop? {
        guard let json = try? Data(contentsOf: fileURL) else { return nil }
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
        // Key first: the JSON must never point at a key that isn't there.
        try keys.deleteAll()
        try keys.write(loop.keyData, account: loop.loopId.hex)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let json = try JSONEncoder().encode(StoredLoop(loop))
        try json.write(to: fileURL, options: .atomic)
        var url = fileURL
        var values = URLResourceValues()
        values.isExcludedFromBackup = true // useless without the device-only key
        try? url.setResourceValues(values)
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
