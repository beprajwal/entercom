package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.Text
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The short code shown on the inviter and typed on the joining device: 12
 * Crockford base32 characters = 60 random bits, shown as `K7QM-4XRD-P2AB`. It
 * authorises one radio handshake that delivers the invite.
 */
class PairingCode private constructor(
    /** Canonical form: 12 upper-case alphabet characters, no separators. */
    val value: String,
) {
    /** The 60-bit number the code spells, most significant character first. */
    val bits: ULong get() = value.fold(0uL) { acc, c -> (acc shl 5) or ALPHABET.indexOf(c).toULong() }

    /** `XXXX-XXXX-XXXX`, for display. */
    val grouped: String get() = value.chunked(4).joinToString("-")

    override fun equals(other: Any?) = other is PairingCode && value == other.value
    override fun hashCode() = value.hashCode()
    override fun toString() = grouped

    companion object {
        const val LENGTH = 12
        const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private const val MASK: ULong = 0x0FFF_FFFF_FFFF_FFFFuL
        private val DASHES = setOf("-", "\u2013", "\u2014")
        private val rng = SecureRandom()

        /** Spells the low 60 bits of [bits]. */
        fun fromBits(bits: ULong): PairingCode {
            val masked = bits and MASK
            return PairingCode(String(CharArray(LENGTH) { i -> ALPHABET[((masked shr (5 * (LENGTH - 1 - i))) and 31uL).toInt()] }))
        }

        /**
         * Parses what a person typed, forgiving the usual slips: any case,
         * whitespace (Unicode White_Space, as Swift's `isWhitespace`), dashes
         * (en/em too), and the look-alikes O→0, I/L→1. Null if anything else is
         * left or the length isn't 12. Iterates characters (grapheme clusters)
         * of the upper-cased text, as Swift does.
         */
        fun parse(typed: String): PairingCode? {
            val chars = StringBuilder()
            for (ch in Text.characters(Text.uppercased(typed))) {
                if (Text.isWhitespace(ch[0]) || ch in DASHES) continue
                when (ch) {
                    "O" -> chars.append('0')
                    "I", "L" -> chars.append('1')
                    else -> {
                        if (ch.length != 1 || ch[0] !in ALPHABET) return null
                        chars.append(ch)
                    }
                }
            }
            return if (chars.length == LENGTH) PairingCode(chars.toString()) else null
        }

        /** A code from 64 random bits ([next] is the generator, e.g. SplitMix64 in tests). */
        fun generate(next: () -> ULong): PairingCode = fromBits(next())

        /** A fresh code from the system CSPRNG. Regenerate each time the code is shown. */
        fun generate(): PairingCode = generate { rng.nextLong().toULong() }
    }
}

/**
 * What both sides derive from the typed code and the inviter's per-code nonce:
 * `Kc = PBKDF2-HMAC-SHA256(code, "entercom-pair-v1" · nonce, iterations, 32)`
 * and `pairingTag = HMAC-SHA256(Kc, "entercom-pair")[0..4]`. The inviter
 * advertises `nonce · pairingTag`. Slow on purpose: derive it off the main thread.
 */
class PairingSecret(code: PairingCode, nonce: ByteArray, iterations: Int = DEFAULT_ITERATIONS) {
    private val kcBytes: ByteArray
    private val nonceBytes = nonce.copyOf()
    private val tagBytes: ByteArray

    init {
        require(nonce.size == NONCE_SIZE) { "a pairing nonce is 8 bytes" }
        kcBytes = pbkdf2(code.value, SALT_PREFIX + nonceBytes, iterations, 32)
        tagBytes = Crypto.hmacSha256(kcBytes, PAIR_LABEL).copyOf(TAG_SIZE)
    }

    val kc: ByteArray get() = kcBytes.copyOf()

    /** The inviter's per-code nonce, part of the PBKDF2 salt. */
    val nonce: ByteArray get() = nonceBytes.copyOf()

    /** Lets the joiner find the right phone among many without revealing the code. */
    val pairingTag: ByteArray get() = tagBytes.copyOf()

    /** What the inviter advertises in pairing mode: `nonce · pairingTag`. */
    val advertisement: ByteArray get() = nonceBytes + tagBytes

    /** Whether [advertisement] is this secret's (same nonce and tag), in constant time. */
    fun matches(advertisement: ByteArray): Boolean = Crypto.constantTimeEquals(advertisement, this.advertisement)

    class Advertisement(val nonce: ByteArray, val pairingTag: ByteArray)

    companion object {
        const val DEFAULT_ITERATIONS = 600_000
        val SALT_PREFIX = "entercom-pair-v1".encodeToByteArray()
        private val PAIR_LABEL = "entercom-pair".encodeToByteArray()
        const val NONCE_SIZE = 8
        const val TAG_SIZE = 4
        const val ADVERTISEMENT_SIZE = NONCE_SIZE + TAG_SIZE

        /** A fresh per-code nonce from the system CSPRNG. */
        fun randomNonce(): ByteArray = Crypto.randomBytes(NONCE_SIZE)

        /** Splits an advertisement; null unless it is exactly 12 bytes. */
        fun parseAdvertisement(data: ByteArray): Advertisement? =
            if (data.size != ADVERTISEMENT_SIZE) null
            else Advertisement(data.copyOf(NONCE_SIZE), data.copyOfRange(NONCE_SIZE, ADVERTISEMENT_SIZE))

        /** PBKDF2-HMAC-SHA256 over JCA; [password] is ASCII (pairing codes), so its char/byte form agree. */
        fun pbkdf2(password: String, salt: ByteArray, iterations: Int, length: Int): ByteArray {
            val spec = PBEKeySpec(password.toCharArray(), salt, iterations, length * 8)
            try {
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }
    }
}
