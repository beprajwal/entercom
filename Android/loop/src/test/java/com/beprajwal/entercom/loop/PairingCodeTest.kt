package com.beprajwal.entercom.loop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodeTest {
    companion object {
        /** SplitMix64, the Swift tests' `SeededRNG`. */
        fun splitMix(seed: ULong): () -> ULong {
            var state = seed
            return {
                state += 0x9E3779B97F4A7C15uL
                var z = state
                z = (z xor (z shr 30)) * 0xBF58476D1CE4E5B9uL
                z = (z xor (z shr 27)) * 0x94D049BB133111EBuL
                z xor (z shr 31)
            }
        }

        val code = PairingCode.parse("K7QM-4XRD-P2AB")!!
        val nonce = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    }

    // Golden vectors

    @Test
    fun parseTableMatchesSwift() {
        for (c in Fixtures.cases("pairing", "code.parse")) {
            val parsed = PairingCode.parse(c.str("typed"))
            if (c.isNull("expect")) {
                assertNull(c.id, parsed)
            } else {
                val e = c.obj("expect")
                assertNotNull(c.id, parsed)
                assertEquals(c.id, e.str("value"), parsed!!.value)
                assertEquals(c.id, e.u64("bits"), parsed.bits)
                assertEquals(c.id, e.str("grouped"), parsed.grouped)
            }
        }
    }

    @Test
    fun bitsAndGenerationMatchSwift() {
        for (c in Fixtures.cases("pairing", "code.fromBits")) {
            val code = PairingCode.fromBits(c.u64("bits"))
            val e = c.obj("expect")
            assertEquals(c.id, e.str("value"), code.value)
            assertEquals(c.id, e.u64("bits"), code.bits)
            assertEquals(c.id, e.str("grouped"), code.grouped)
        }
        val c = Fixtures.cases("pairing", "code.generate").single()
        val next = splitMix(c.u64("splitMixState"))
        assertEquals(c.obj("expect").strings("values"), List(5) { PairingCode.generate(next).value })
    }

    @Test
    fun pbkdf2MatchesSwiftIncludingTheProductionCount() {
        val cases = Fixtures.cases("pairing", "pbkdf2")
        assertTrue(cases.any { it.has("slow") && it.bool("slow") })
        for (c in cases) {
            val out = PairingSecret.pbkdf2(c.str("password"), c.bytes("salt"), c.int("iterations"), c.int("length"))
            assertArrayEquals(c.id, c.obj("expect").bytes("output"), out)
        }
    }

    @Test
    fun secretsMatchSwiftIncludingTheProductionCount() {
        for (c in Fixtures.cases("pairing", "secret")) {
            val secret = PairingSecret(PairingCode.parse(c.str("code"))!!, c.bytes("nonce"), c.int("iterations"))
            val e = c.obj("expect")
            assertArrayEquals(c.id, e.bytes("kc"), secret.kc)
            assertArrayEquals(c.id, e.bytes("pairingTag"), secret.pairingTag)
            assertArrayEquals(c.id, e.bytes("advertisement"), secret.advertisement)
            assertTrue(c.id, secret.matches(e.bytes("advertisement")))
        }
        for (c in Fixtures.cases("pairing", "advertisement.parse")) {
            val parsed = PairingSecret.parseAdvertisement(c.bytes("data"))
            if (c.isNull("expect")) {
                assertNull(c.id, parsed)
            } else {
                assertArrayEquals(c.id, c.obj("expect").bytes("nonce"), parsed!!.nonce)
                assertArrayEquals(c.id, c.obj("expect").bytes("pairingTag"), parsed.pairingTag)
            }
        }
    }

    // Ported from PairingTests.swift

    @Test
    fun generatesTwelveCrockfordCharacters() {
        val next = splitMix(1u)
        val seen = HashSet<String>()
        repeat(200) {
            val code = PairingCode.generate(next)
            assertEquals(12, code.value.length)
            assertTrue(code.value.all { it in PairingCode.ALPHABET })
            assertTrue(code.bits < (1uL shl 60))
            seen += code.value
        }
        assertEquals(200, seen.size)
        assertEquals(PairingCode.generate(splitMix(42u)), PairingCode.generate(splitMix(42u)))
        assertNotEquals(PairingCode.generate(), PairingCode.generate())
    }

    @Test
    fun bitsMapToBase32MostSignificantFirst() {
        assertEquals("000000000000", PairingCode.fromBits(0u).value)
        assertEquals("ZZZZZZZZZZZZ", PairingCode.fromBits((1uL shl 60) - 1uL).value)
        assertEquals("ZZZZZZZZZZZZ", PairingCode.fromBits(ULong.MAX_VALUE).value) // masked to 60 bits
        assertEquals("00000000000Z", PairingCode.fromBits(31u).value)
        assertEquals("A00000000000", PairingCode.fromBits(10uL shl 55).value)
        for (bits in listOf(0uL, 1uL, 12345uL, 1uL shl 59, (1uL shl 60) - 1uL)) {
            assertEquals(bits, PairingCode.parse(PairingCode.fromBits(bits).value)!!.bits)
        }
    }

    @Test
    fun normalisesWhatPeopleType() {
        assertEquals("K7QM-4XRD-P2AB", code.grouped)
        assertEquals("K7QM-4XRD-P2AB", code.toString())
        assertEquals(code, PairingCode.parse("k7qm-4xrd-p2ab"))
        assertEquals(code, PairingCode.parse(" K7QM 4XRD P2AB\n"))
        assertEquals(code, PairingCode.parse("K7QM–4XRD—P2AB"))
        assertEquals("011011000000", PairingCode.parse("OILo-il00-0000")!!.value)
        assertNull(PairingCode.parse("K7QM4XRDP2A"))
        assertNull(PairingCode.parse("K7QM4XRDP2AU"))
        assertNull(PairingCode.parse(""))
    }

    @Test
    fun theSecretBindsCodeAndNonce() {
        val fast = PairingSecret(code, nonce, 1000)
        assertEquals("739a07e2", Fixtures.hex(fast.pairingTag))
        assertArrayEquals(nonce, fast.nonce)
        assertArrayEquals(fast.pairingTag, PairingSecret(PairingCode.parse("k7qm4xrdp2ab")!!, nonce, 1000).pairingTag)
        assertFalse(PairingSecret(PairingCode.parse("K7QM4XRDP2AC")!!, nonce, 1000).matches(fast.advertisement))
        assertFalse(PairingSecret(code, ByteArray(8) { 9 }, 1000).kc.contentEquals(fast.kc))
        assertArrayEquals(nonce + fast.pairingTag, fast.advertisement)
        assertThrows(IllegalArgumentException::class.java) { PairingSecret(code, ByteArray(7), 1000) }
    }

    @Test
    fun defaultsAndNonces() {
        assertEquals(600_000, PairingSecret.DEFAULT_ITERATIONS)
        assertEquals(12, PairingSecret.ADVERTISEMENT_SIZE)
        val a = PairingSecret.randomNonce()
        assertEquals(8, a.size)
        assertFalse(a.contentEquals(PairingSecret.randomNonce()))
    }
}
