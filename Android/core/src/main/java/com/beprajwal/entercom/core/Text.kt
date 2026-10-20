package com.beprajwal.entercom.core

import java.nio.ByteBuffer
import java.text.Normalizer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * UTF-8 and text rules that must match Swift's `String` byte for byte
 * (android spec §2.1; pinned by `payloads.json` and `invite.json`).
 */
object Text {
    /** One extended grapheme cluster: Swift's `Character`. */
    private val grapheme = Regex("\\X")

    /** The extended grapheme clusters of [s], Swift's `Array(s)`. */
    fun characters(s: String): List<String> = grapheme.findAll(s).map { it.value }.toList()

    fun utf8Size(s: String): Int = s.encodeToByteArray().size

    /**
     * Drops whole characters (grapheme clusters) from the end until the UTF-8
     * form fits [maxBytes]: Swift's `while s.utf8.count > max { s = s.dropLast() }`.
     */
    fun trimmed(s: String, maxBytes: Int): String {
        if (utf8Size(s) <= maxBytes) return s
        val chars = characters(s).toMutableList()
        var size = utf8Size(s)
        while (size > maxBytes && chars.isNotEmpty()) size -= utf8Size(chars.removeAt(chars.lastIndex))
        return chars.joinToString("")
    }

    /**
     * Strict UTF-8 decode, as Foundation's `String(bytes:encoding: .utf8)`:
     * null for any malformed, overlong or surrogate sequence, and one leading
     * byte-order mark is dropped (Foundation does; the fixtures pin it).
     */
    fun decodeUtf8(bytes: ByteArray): String? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val s = try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        return if (s.startsWith('\uFEFF')) s.substring(1) else s
    }

    /**
     * Swift's `String.lowercased()`: each code point mapped on its own, with no
     * context rules (so a word-final Σ becomes σ, not Java's ς).
     */
    fun lowercased(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            append(String(Character.toChars(cp)).lowercase(Locale.ROOT))
            i += Character.charCount(cp)
        }
    }

    /** NFC, for Swift's `String ==` (canonically equivalent strings are equal). */
    fun canonical(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

    /** Swift's `String.uppercased()` (locale-independent). */
    fun uppercased(s: String): String = s.uppercase(Locale.ROOT)

    /** Swift's `Character.isWhitespace`: the Unicode White_Space property. */
    fun isWhitespace(c: Char): Boolean = when (c) {
        '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', ' ', '\u0085', '\u00A0', '\u1680',
        in '\u2000'..'\u200A', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000',
        -> true
        else -> false
    }
}
