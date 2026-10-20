package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.Text
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64

/**
 * A loop invite: everything a phone needs to join, key included. Shown as a QR
 * (`entercom://join/<base64url>`), pasted as text, or sent inside a short-code
 * pairing handshake.
 *
 * v1: `01 · loopId(16) · key(32) · configVersion(4) · editor(8) · nameLen(1) ·
 * name · template(1) · 6 × (flags(1) · len(1) · label)`.
 * v2 inserts the starter after the key: `starterKey(32) · starterNode(8) ·
 * startedAt(8, ms) · nameLen(1) · name`. A loop without a starter is still
 * encoded as v1; both decode. Strict: truncation, trailing bytes, unknown
 * versions and templates and invalid configs are all rejected.
 */
object LoopInvite {
    const val VERSION: UByte = 2u
    const val VERSION_WITHOUT_STARTER: UByte = 1u
    const val URL_PREFIX = "entercom://join/"

    fun encode(loop: Loop): ByteArray {
        val w = WireWriter()
        val starter = loop.starter
        w.u8(if (starter == null) VERSION_WITHOUT_STARTER else VERSION)
        w.bytes(loop.loopId.bytes)
        w.bytes(loop.keyData)
        if (starter != null) {
            w.bytes(starter.publicKey)
            w.u64(starter.nodeId.raw)
            w.u64(starter.startedAtMillis)
            w.shortString(starter.name)
        }
        ConfigWire.write(loop.config, w)
        return w.toByteArray()
    }

    /** Throws [LoopDecodeException]. */
    fun decode(data: ByteArray): Loop {
        val r = WireReader(data)
        val v = r.u8()
        if (v != VERSION && v != VERSION_WITHOUT_STARTER) decodeFail(LoopDecodeError.UnsupportedVersion(v))
        val loopId = LoopId.of(r.bytes(LoopId.SIZE))!!
        val key = r.bytes(Loop.KEY_SIZE)
        var starter: LoopStarter? = null
        if (v == VERSION) {
            val publicKey = r.bytes(LoopStarter.PUBLIC_KEY_SIZE)
            val node = NodeId(r.u64())
            val startedAt = r.u64()
            val name = r.shortString()
            starter = try {
                LoopStarter(publicKey, node, name, startedAt)
            } catch (e: LoopModelException) {
                decodeFail(LoopDecodeError.InvalidConfig(e.error))
            }
        }
        val config = ConfigWire.read(r)
        r.finish()
        return Loop(loopId, key, config, starter)
    }

    /** The QR contents. */
    fun url(loop: Loop): String = URL_PREFIX + Base64Url.encode(encode(loop))

    /** Swift's `decode(url:)`: scheme `entercom`, host `join`, then the text rules. */
    fun decodeUrl(url: String): Loop {
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            decodeFail(LoopDecodeError.NotAnInvite)
        }
        if (uri.scheme != "entercom" || uri.host != "join") decodeFail(LoopDecodeError.NotAnInvite)
        return decodeText(url)
    }

    /** Pasted text: the full URL or just its base64url part, surrounding whitespace ignored. */
    fun decodeText(text: String): Loop {
        var payload = text.trim(Text::isWhitespace)
        if (payload.startsWith(URL_PREFIX)) payload = payload.substring(URL_PREFIX.length)
        val data = Base64Url.decode(payload) ?: decodeFail(LoopDecodeError.NotAnInvite)
        return decode(data)
    }
}

/**
 * RFC 4648 §5 base64url without padding. Decoding mirrors iOS exactly (pinned
 * by `invite.json`): padding is optional, the standard `+` `/` alphabet is
 * accepted too, and a length ≡ 1 (mod 4) is impossible.
 */
object Base64Url {
    fun encode(data: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    /** Null for characters outside the alphabet or an impossible length. */
    fun decode(text: String): ByteArray? {
        if (text.length % 4 == 1) return null
        val base64 = text.replace('-', '+').replace('_', '/')
        val padded = base64 + "=".repeat((4 - base64.length % 4) % 4)
        return try {
            Base64.getDecoder().decode(padded)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
