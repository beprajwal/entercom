import Foundation

/// Why a golden vector file didn't match.
public enum FixtureError: Error, Equatable, CustomStringConvertible {
    /// The file isn't there: run the fixture tests with
    /// `ENTERCOM_WRITE_FIXTURES=1` and commit `fixtures/`.
    case missing(String)
    /// The file differs from what the code produces now: the wire format
    /// moved. Regenerate and review the diff.
    case drift(String)
    /// The file isn't the JSON shape `Fixture` writes.
    case unreadable(String)

    public var description: String {
        switch self {
        case .missing(let path): "fixture missing: \(path) (run with ENTERCOM_WRITE_FIXTURES=1)"
        case .drift(let path): "fixture drift: \(path) no longer matches the code (regenerate with ENTERCOM_WRITE_FIXTURES=1 and review the diff)"
        case .unreadable(let path): "fixture unreadable: \(path)"
        }
    }
}

/// One golden vector file, `fixtures/<name>.json` at the repository root,
/// shared by the Swift and Kotlin suites (android spec §3):
/// `{ "name", "generatedBy": "swift", "cases": [...] }`.
///
/// The Swift tests are the source of truth. `check()` writes the file when
/// `ENTERCOM_WRITE_FIXTURES` is set and otherwise compares it with what the
/// code produces now, so a change that moves bytes fails its own suite until
/// the fixture is regenerated and reviewed in the diff.
///
/// Values are JSON-safe by convention: bytes as lower-case hex strings,
/// 64-bit integers as 16 hex digits (`hex64`), smaller integers as numbers,
/// no floating point.
public struct Fixture: Sendable {
    public let name: String
    /// Canonical JSON: pretty-printed, sorted keys, trailing newline.
    public let json: Data

    /// - Precondition: `cases` holds only JSON-representable values.
    public init(name: String, cases: [[String: Any]]) {
        self.name = name
        let object: [String: Any] = ["name": name, "generatedBy": "swift", "cases": cases]
        precondition(JSONSerialization.isValidJSONObject(object), "fixture \(name) holds a non-JSON value")
        // Valid by the check above.
        json = try! Self.canonical(object)
    }

    /// The repository root: six levels above this file
    /// (`Entercom/Packages/EntercomKit/Sources/FixtureKit/Fixture.swift`).
    public static var repositoryRoot: URL {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<6 { url.deleteLastPathComponent() }
        return url
    }

    /// `$ENTERCOM_FIXTURES_DIR`, or `fixtures/` at the repository root.
    public static var defaultDirectory: URL {
        if let dir = ProcessInfo.processInfo.environment["ENTERCOM_FIXTURES_DIR"], !dir.isEmpty {
            return URL(fileURLWithPath: dir)
        }
        return repositoryRoot.appendingPathComponent("fixtures")
    }

    /// Whether `ENTERCOM_WRITE_FIXTURES` is set (to anything but empty or 0).
    public static var writeRequested: Bool {
        let value = ProcessInfo.processInfo.environment["ENTERCOM_WRITE_FIXTURES"] ?? ""
        return !value.isEmpty && value != "0"
    }

    /// Writes the file (write mode) or checks it against `json`.
    /// - Parameters: both default to the environment; tests pass them
    ///   explicitly (the environment is shared by suites running in parallel).
    public func check(directory: URL = Fixture.defaultDirectory, write: Bool = Fixture.writeRequested) throws {
        let url = directory.appendingPathComponent("\(name).json")
        if write {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try json.write(to: url, options: .atomic)
            return
        }
        guard let stored = FileManager.default.contents(atPath: url.path) else { throw FixtureError.missing(url.path) }
        guard let object = try? JSONSerialization.jsonObject(with: stored),
              let canonicalStored = try? Self.canonical(object) else { throw FixtureError.unreadable(url.path) }
        guard canonicalStored == json else { throw FixtureError.drift(url.path) }
    }

    static func canonical(_ object: Any) throws -> Data {
        var data = try JSONSerialization.data(
            withJSONObject: object, options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        )
        data.append(0x0A)
        return data
    }

    // MARK: Encoding helpers

    /// Lower-case hex.
    public static func hex<D: Sequence>(_ bytes: D) -> String where D.Element == UInt8 {
        bytes.map { String(format: "%02x", $0) }.joined()
    }

    /// A 64-bit value as 16 lower-case hex digits (JSON numbers stop being
    /// exact past 2^53, and Gson reads them as doubles).
    public static func hex64(_ value: UInt64) -> String { String(format: "%016llx", value) }

    /// Nil unless `hex` is an even number of hex digits.
    public static func data(hex: String) -> Data? {
        let chars = Array(hex.utf8)
        guard chars.count % 2 == 0 else { return nil }
        var out = Data(capacity: chars.count / 2)
        var i = 0
        while i < chars.count {
            guard let hi = nibble(chars[i]), let lo = nibble(chars[i + 1]) else { return nil }
            out.append(hi << 4 | lo)
            i += 2
        }
        return out
    }

    private static func nibble(_ c: UInt8) -> UInt8? {
        switch c {
        case UInt8(ascii: "0")...UInt8(ascii: "9"): c - UInt8(ascii: "0")
        case UInt8(ascii: "a")...UInt8(ascii: "f"): c - UInt8(ascii: "a") + 10
        case UInt8(ascii: "A")...UInt8(ascii: "F"): c - UInt8(ascii: "A") + 10
        default: nil
        }
    }

    /// `count` bytes from SplitMix64 seeded with `seed`, each output word
    /// big-endian, so regenerated fixtures are identical.
    public static func seededBytes(seed: UInt64, count: Int) -> Data {
        var state = seed
        var out = Data(capacity: count)
        while out.count < count {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            z ^= z >> 31
            for shift in stride(from: 56, through: 0, by: -8) where out.count < count {
                out.append(UInt8(truncatingIfNeeded: z >> UInt64(shift)))
            }
        }
        return out
    }
}
