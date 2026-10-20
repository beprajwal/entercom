package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.NodeId
import com.google.gson.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InviteTest {
    companion object {
        /** `{"error", "value"?}` names for a [LoopDecodeError], as FixturesLoopTests.swift writes them. */
        fun name(e: LoopDecodeError): Pair<String, Int?> = when (e) {
            is LoopDecodeError.UnsupportedVersion -> "unsupportedVersion" to e.version.toInt()
            LoopDecodeError.Truncated -> "truncated" to null
            LoopDecodeError.TrailingBytes -> "trailingBytes" to null
            LoopDecodeError.InvalidUtf8 -> "invalidUTF8" to null
            is LoopDecodeError.UnknownTemplate -> "unknownTemplate" to e.template.toInt()
            LoopDecodeError.NotAnInvite -> "notAnInvite" to null
            is LoopDecodeError.InvalidConfig -> when (val m = e.error) {
                is LoopModelError.WrongKeyCount -> "invalidConfig.wrongKeyCount" to m.count
                is LoopModelError.UrgentCount -> "invalidConfig.urgentCount" to m.count
                is LoopModelError.LabelLength -> "invalidConfig.labelLength" to m.index
                is LoopModelError.DuplicateLabel -> "invalidConfig.duplicateLabel" to m.index
                LoopModelError.NameTooLong -> "invalidConfig.nameTooLong" to null
                LoopModelError.BadStarterKey -> "invalidConfig.badStarterKey" to null
            }
        }

        /** Checks [decode] against a case's `expect` (a loop) or `error`/`value`. */
        fun assertLoopOutcome(c: JsonObject, decode: () -> Loop) =
            assertOutcome(c, decode) { assertEquals(c.id, LoopFixtures.loop(c.obj("expect")), it) }

        /** Checks [decode] against a case's `expect` (a config) or `error`/`value`. */
        fun assertLoopOutcomeOf(c: JsonObject, decode: () -> LoopConfig) =
            assertOutcome(c, decode) { assertEquals(c.id, LoopFixtures.config(c.obj("expect")), it) }

        private fun <T> assertOutcome(c: JsonObject, decode: () -> T, check: (T) -> Unit) {
            if (c.has("error")) {
                val e = assertThrows(c.id, LoopDecodeException::class.java) { decode() }
                val (name, value) = name(e.error)
                assertEquals(c.id, c.str("error"), name)
                assertEquals(c.id, if (c.has("value")) c.int("value") else null, value)
            } else {
                check(decode())
            }
        }

        val v1Golden: ByteArray get() = Fixtures.cases("invite").single { it.id == "v1-golden" }.bytes("bytes")
    }

    // Golden vectors

    @Test
    fun encodeCasesRoundTripEveryWay() {
        val cases = Fixtures.cases("invite", "encode")
        assertEquals(11, cases.size)
        for (c in cases) {
            val loop = LoopFixtures.loop(c.obj("loop"))
            val bytes = c.bytes("bytes")
            assertArrayEquals(c.id, bytes, LoopInvite.encode(loop))
            assertEquals(c.id, loop, LoopInvite.decode(bytes))
            assertEquals(c.id, c.str("url"), LoopInvite.url(loop))
            assertEquals(c.id, c.str("base64url"), Base64Url.encode(bytes))
            assertEquals(c.id, loop, LoopInvite.decodeUrl(c.str("url")))
            assertEquals(c.id, loop, LoopInvite.decodeText(c.str("base64url")))
        }
    }

    @Test
    fun decodeCasesMatchSwiftIncludingEveryTruncation() {
        val all = Fixtures.cases("invite")
        val bases = all.filter { it.str("kind") == "encode" }.associate { it.id to it.bytes("bytes") }
        val cases = Fixtures.cases("invite", "decode")
        assertEquals(124 + 176, cases.count { it.has("truncateTo") })
        for (c in cases) {
            val bytes = if (c.has("truncateTo")) bases.getValue(c.str("of")).copyOf(c.int("truncateTo")) else c.bytes("bytes")
            assertLoopOutcome(c) { LoopInvite.decode(bytes) }
        }
    }

    @Test
    fun textAndUrlCasesMatchSwift() {
        for (c in Fixtures.cases("invite", "decodeText")) assertLoopOutcome(c) { LoopInvite.decodeText(c.str("text")) }
        for (c in Fixtures.cases("invite", "decodeUrl")) assertLoopOutcome(c) { LoopInvite.decodeUrl(c.str("url")) }
    }

    @Test
    fun base64UrlCasesMatchSwift() {
        for (c in Fixtures.cases("invite", "base64url.encode")) {
            assertEquals(c.id, c.obj("expect").str("text"), Base64Url.encode(c.bytes("data")))
        }
        for (c in Fixtures.cases("invite", "base64url.decode")) {
            val expect = c.obj("expect")
            val decoded = Base64Url.decode(c.str("text"))
            if (expect.isNull("data")) assertNull(c.id, decoded) else assertArrayEquals(c.id, expect.bytes("data"), decoded)
        }
    }

    // Ported from InviteTests.swift / StarterInviteTests.swift

    @Test
    fun goldenLoopsEncodeAsInSwift() {
        assertArrayEquals(v1Golden, LoopInvite.encode(LoopFixtures.loop))
        val v2 = LoopInvite.encode(LoopFixtures.starterLoop)
        assertArrayEquals(v2, LoopInvite.encode(LoopFixtures.memberLoop))
        assertEquals(LoopFixtures.memberLoop, LoopInvite.decode(v2))
        assertNull(LoopInvite.decode(v2).signingKey)
        assertEquals(LoopFixtures.loop, LoopInvite.decode(v1Golden))
        assertNull(LoopInvite.decode(v1Golden).starter)
    }

    @Test
    fun v2NeverCarriesTheSigningKey() {
        val invite = LoopInvite.encode(LoopFixtures.starterLoop)
        assertFalse(Fixtures.hex(invite).contains(Fixtures.hex(LoopFixtures.starterSeed)))
    }

    @Test
    fun createdLoopsRoundTrip() {
        for (t in LoopTemplate.builtIns) {
            val loop = Loop.create("Café 🚲", t, NodeId(ULong.MAX_VALUE), starterName = "Zoë 🚲")
            assertEquals(loop.withoutSigningKey, LoopInvite.decode(LoopInvite.encode(loop)))
            assertEquals(loop.withoutSigningKey, LoopInvite.decodeUrl(LoopInvite.url(loop)))
        }
    }

    @Test
    fun pastedTextMayCarryWhitespaceAndThePrefix() {
        val url = LoopInvite.url(LoopFixtures.loop)
        assertEquals(LoopFixtures.loop, LoopInvite.decodeText("  $url\n"))
        assertEquals(LoopFixtures.loop, LoopInvite.decodeText("\u00A0${url.removePrefix(LoopInvite.URL_PREFIX)}\u3000"))
        val e = assertThrows(LoopDecodeException::class.java) { LoopInvite.decodeUrl("not a url at all") }
        assertEquals(LoopDecodeError.NotAnInvite, e.error)
    }

    @Test
    fun base64UrlHasNoPaddingAndRejectsImpossibleLengths() {
        for (count in 0 until 8) {
            val data = ByteArray(count) { (0xF8 + it).toByte() }
            val text = Base64Url.encode(data)
            assertFalse(text.contains('=') || text.contains('+') || text.contains('/'))
            assertArrayEquals(data, Base64Url.decode(text))
        }
        assertNull(Base64Url.decode("a"))
        assertNull(Base64Url.decode("abcde"))
    }
}
