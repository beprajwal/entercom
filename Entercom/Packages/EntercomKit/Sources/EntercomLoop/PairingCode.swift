import CommonCrypto
import CryptoKit
import Foundation

/// The short code shown on L3 and typed on the joining device (spec §2):
/// 12 Crockford base32 characters = 60 random bits, shown as
/// `K7QM-4XRD-P2AB`. It doesn't carry the loop key; it authorises one radio
/// handshake (`PairingInviter` / `PairingJoiner`) that delivers the invite.
///
/// Crockford's alphabet drops I, L, O and U so the code survives being read
/// aloud, squinted at and typed on a phone keyboard.
public struct PairingCode: Hashable, Sendable, CustomStringConvertible {
    public static let length = 12
    static let alphabet = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")
    private static let mask: UInt64 = 1 << 60 - 1

    /// Canonical form: 12 upper-case alphabet characters, no separators.
    public let value: String

    /// The 60-bit number the code spells, most significant character first.
    public var bits: UInt64 {
        value.reduce(0) { $0 << 5 | UInt64(Self.alphabet.firstIndex(of: $1)!) }
    }

    /// Spells the low 60 bits of `bits`.
    public init(bits: UInt64) {
        let masked = bits & Self.mask
        value = String((0..<Self.length).map { i in
            Self.alphabet[Int(masked >> (5 * UInt64(Self.length - 1 - i)) & 31)]
        })
    }

    /// Parses what a person typed, forgiving the usual slips: any case,
    /// spaces and dashes (including autocorrected en/em dashes), and the
    /// Crockford look-alikes O→0, I/L→1. Nil if anything else is left or the
    /// length isn't 12.
    public init?(_ typed: String) {
        var chars: [Character] = []
        for ch in typed.uppercased() {
            if ch.isWhitespace || ch == "-" || ch == "–" || ch == "—" { continue }
            switch ch {
            case "O": chars.append("0")
            case "I", "L": chars.append("1")
            default:
                guard Self.alphabet.contains(ch) else { return nil }
                chars.append(ch)
            }
        }
        guard chars.count == Self.length else { return nil }
        value = String(chars)
    }

    public static func generate<R: RandomNumberGenerator>(using rng: inout R) -> PairingCode {
        PairingCode(bits: rng.next())
    }

    /// A fresh code from the system CSPRNG. Regenerate each time L3 opens.
    public static func generate() -> PairingCode {
        var rng = SystemRandomNumberGenerator()
        return generate(using: &rng)
    }

    /// `XXXX-XXXX-XXXX`, for display.
    public var grouped: String {
        let c = Array(value)
        return [c[0..<4], c[4..<8], c[8..<12]].map { String($0) }.joined(separator: "-")
    }

    public var description: String { grouped }
}

/// What both sides derive from the typed code before any radio traffic:
/// `Kc = PBKDF2-HMAC-SHA256(code, "entercom-pair-v1", 600 000, 32 B)` and
/// `pairingTag = HMAC-SHA256(Kc, "entercom-pair")[0..<4]`.
///
/// PBKDF2 is deliberately slow (CryptoKit has no scrypt/Argon2 and we take
/// no third-party crypto), so someone who records a failed impostor
/// handshake pays 600 000 HMACs per guess of a 60-bit code. Derive it off
/// the main actor: it takes a noticeable fraction of a second on a phone.
public struct PairingSecret: Sendable {
    public static let defaultIterations: UInt32 = 600_000
    public static let salt = Data("entercom-pair-v1".utf8)

    public let kc: SymmetricKey
    /// Advertised by the inviter (BLE CTRL value / MPC discovery info) so the
    /// joiner can find the right phone among many without revealing the code.
    public let pairingTag: Data

    /// - Parameter iterations: injectable so tests stay fast; production uses
    ///   the default.
    public init(code: PairingCode, iterations: UInt32 = defaultIterations) {
        // Inputs are fixed-size and valid; CommonCrypto can't fail here.
        let kcBytes = try! Self.pbkdf2(password: Data(code.value.utf8), salt: Self.salt, iterations: iterations, length: 32)
        kc = SymmetricKey(data: kcBytes)
        pairingTag = Data(HMAC<SHA256>.authenticationCode(for: Data("entercom-pair".utf8), using: kc)).prefix(4)
    }

    struct PBKDF2Error: Error { let status: Int32 }

    static func pbkdf2(password: Data, salt: Data, iterations: UInt32, length: Int) throws -> Data {
        var out = Data(count: length)
        let status = out.withUnsafeMutableBytes { outBuf in
            password.withUnsafeBytes { pw in
                salt.withUnsafeBytes { s in
                    CCKeyDerivationPBKDF(
                        CCPBKDFAlgorithm(kCCPBKDF2),
                        pw.baseAddress?.assumingMemoryBound(to: CChar.self), pw.count,
                        s.baseAddress?.assumingMemoryBound(to: UInt8.self), s.count,
                        CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), iterations,
                        outBuf.baseAddress!.assumingMemoryBound(to: UInt8.self), length
                    )
                }
            }
        }
        guard status == kCCSuccess else { throw PBKDF2Error(status: status) }
        return out
    }
}
