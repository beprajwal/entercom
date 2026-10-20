package com.beprajwal.entercom.loop

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * HKDF-SHA256 (RFC 5869, extract then expand). API 33's JCA has none, so it is
 * ours (android spec §4), checked against the RFC vectors and Tink.
 */
object Hkdf {
    private const val HASH_LENGTH = 32

    /** A null or empty [salt] means 32 zero bytes, as RFC 5869 and CryptoKit do. */
    fun deriveKey(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * HASH_LENGTH) { "HKDF-SHA256 output is 1…${255 * HASH_LENGTH} bytes" }
        val prk = Crypto.hmacSha256(if (salt == null || salt.isEmpty()) ByteArray(HASH_LENGTH) else salt, ikm)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "HmacSHA256")) }
        val out = ByteArray(length)
        var block = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()
            val n = minOf(block.size, length - offset)
            System.arraycopy(block, 0, out, offset, n)
            offset += n
            counter += 1
        }
        return out
    }
}

/** JCA primitives as the loop layer uses them (android spec §4). */
object Crypto {
    const val GCM_NONCE_SIZE = 12
    const val GCM_TAG_SIZE = 16

    private val rng = SecureRandom()

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(message)

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /** AES-GCM with a 96-bit nonce: `ciphertext · tag(16)`, CryptoKit's layout after the nonce. */
    fun aesGcmSeal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray?): ByteArray {
        require(nonce.size == GCM_NONCE_SIZE) { "a GCM nonce is 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_SIZE * 8, nonce))
        if (aad != null) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    /** The plaintext, or null when anything doesn't authenticate. */
    fun aesGcmOpen(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray?): ByteArray? {
        if (nonce.size != GCM_NONCE_SIZE || sealed.size < GCM_TAG_SIZE) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_SIZE * 8, nonce))
        if (aad != null) cipher.updateAAD(aad)
        return try {
            cipher.doFinal(sealed)
        } catch (_: AEADBadTagException) {
            null
        }
    }

    /** Constant-time comparison, so comparing keys or MACs doesn't leak how many leading bytes matched. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(rng::nextBytes)
}
