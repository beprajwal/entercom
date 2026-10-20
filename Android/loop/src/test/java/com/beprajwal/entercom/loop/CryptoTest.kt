package com.beprajwal.entercom.loop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class CryptoTest {
    private fun h(s: String) = Fixtures.hex(s)
    private fun range(from: Int, count: Int) = ByteArray(count) { (from + it).toByte() }

    @Test
    fun hkdfMatchesRfc5869() {
        // Test case 1
        assertArrayEquals(
            h("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
            Hkdf.deriveKey(ByteArray(22) { 0x0b }, range(0, 13), range(0xf0, 10), 42),
        )
        // Test case 2: longer inputs and output
        assertArrayEquals(
            h(
                "b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c59045a99cac7827271cb41c65e590e09da3275600c" +
                    "2f09b8367793a9aca3db71cc30c58179ec3e87c14c01d5c1f3434f1d87",
            ),
            Hkdf.deriveKey(range(0, 80), range(0x60, 80), range(0xb0, 80), 82),
        )
        // Test case 3: zero-length salt and info
        val okm3 = h("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8")
        assertArrayEquals(okm3, Hkdf.deriveKey(ByteArray(22) { 0x0b }, ByteArray(0), ByteArray(0), 42))
        assertArrayEquals(okm3, Hkdf.deriveKey(ByteArray(22) { 0x0b }, null, ByteArray(0), 42))
        assertArrayEquals(okm3, Hkdf.deriveKey(ByteArray(22) { 0x0b }, ByteArray(32), ByteArray(0), 42))
    }

    @Test
    fun hkdfAgreesWithTink() {
        val rng = Random(20261020)
        repeat(20) {
            val ikm = ByteArray(1 + rng.nextInt(64)).also(rng::nextBytes)
            val salt = ByteArray(rng.nextInt(64)).also(rng::nextBytes)
            val info = ByteArray(rng.nextInt(64)).also(rng::nextBytes)
            val length = 1 + rng.nextInt(100)
            assertArrayEquals(
                com.google.crypto.tink.subtle.Hkdf.computeHkdf("HMACSHA256", ikm, salt, info, length),
                Hkdf.deriveKey(ikm, salt, info, length),
            )
        }
    }

    @Test
    fun hkdfBoundsTheOutput() {
        assertEquals(255 * 32, Hkdf.deriveKey(ByteArray(32), null, ByteArray(0), 255 * 32).size)
        assertThrows(IllegalArgumentException::class.java) { Hkdf.deriveKey(ByteArray(32), null, ByteArray(0), 255 * 32 + 1) }
        assertThrows(IllegalArgumentException::class.java) { Hkdf.deriveKey(ByteArray(32), null, ByteArray(0), 0) }
    }

    @Test
    fun hmacAndSha256() {
        // RFC 4231 test case 2.
        assertArrayEquals(
            h("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"),
            Crypto.hmacSha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()),
        )
        assertArrayEquals(
            h("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
            Crypto.sha256("abc".encodeToByteArray()),
        )
    }

    @Test
    fun aesGcmIsCiphertextThenTag() {
        // NIST GCM test case 14 (AES-256, zero key, zero IV, one zero block).
        val sealed = Crypto.aesGcmSeal(ByteArray(32), ByteArray(12), ByteArray(16), ByteArray(0))
        assertArrayEquals(h("cea7403d4d606b6e074ec5d3baf39d18" + "d0d1c8a799996bf0265b98b5d48ab919"), sealed)
        assertArrayEquals(ByteArray(16), Crypto.aesGcmOpen(ByteArray(32), ByteArray(12), sealed, ByteArray(0)))
    }

    @Test
    fun aesGcmOpenReturnsNullOnAnyMismatch() {
        val key = Crypto.randomBytes(32)
        val nonce = Crypto.randomBytes(12)
        val sealed = Crypto.aesGcmSeal(key, nonce, "HAZARD".encodeToByteArray(), byteArrayOf(1, 2))
        assertEquals(6 + 16, sealed.size)
        assertArrayEquals("HAZARD".encodeToByteArray(), Crypto.aesGcmOpen(key, nonce, sealed, byteArrayOf(1, 2)))
        assertNull(Crypto.aesGcmOpen(key, nonce, sealed, byteArrayOf(1, 3)))
        assertNull(Crypto.aesGcmOpen(key, Crypto.randomBytes(12), sealed, byteArrayOf(1, 2)))
        assertNull(Crypto.aesGcmOpen(Crypto.randomBytes(32), nonce, sealed, byteArrayOf(1, 2)))
        val tampered = sealed.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull(Crypto.aesGcmOpen(key, nonce, tampered, byteArrayOf(1, 2)))
        assertNull(Crypto.aesGcmOpen(key, nonce, sealed.copyOf(15), byteArrayOf(1, 2)))
    }

    @Test
    fun constantTimeEqualsAndRandomBytes() {
        assertTrue(Crypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 2)))
        assertFalse(Crypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 3)))
        assertFalse(Crypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 2, 3)))
        assertTrue(Crypto.constantTimeEquals(ByteArray(0), ByteArray(0)))
        assertEquals(32, Crypto.randomBytes(32).size)
        assertEquals(0, Crypto.randomBytes(0).size)
        assertNotEquals(Crypto.randomBytes(16).toList(), Crypto.randomBytes(16).toList())
    }
}
