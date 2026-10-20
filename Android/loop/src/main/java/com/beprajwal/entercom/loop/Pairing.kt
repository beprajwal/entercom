package com.beprajwal.entercom.loop

import com.google.crypto.tink.subtle.X25519
import java.security.InvalidKeyException

/** Why a pairing step was refused. */
enum class PairingError {
    /** More than [PairingInviter.VALIDITY_MILLIS] since the code was shown; no new handshake can start. */
    EXPIRED,

    /** [PairingInviter.MAX_FAILED_ATTEMPTS] handshakes were started; show a new code. */
    LOCKED,

    /** The code already admitted someone; it never works twice. */
    USED,

    /** Another handshake is in flight on this code; try again once it ends. */
    BUSY,

    /** Wrong length or not a usable X25519 key. */
    MALFORMED,

    /** The other side didn't know the code, a message was tampered with, or it belongs to another handshake. */
    AUTH_FAILED,
}

class PairingException(val error: PairingError) : Exception(error.name)

private fun pairingFail(error: PairingError): Nothing = throw PairingException(error)

/**
 * The handshake's crypto (M3 spec §2):
 * - `PAIR1` joiner → inviter: ephemeral X25519 public key A (32 B).
 * - `PAIR2` inviter → joiner: B (32 B) · AES-GCM(Kp, invite) as `nonce(12) · ciphertext · tag(16)`, no AAD.
 * - `PAIR3` joiner → inviter: HMAC-SHA256(Kp, "ok") (32 B).
 *
 * `Kp = HKDF-SHA256(ikm: X25519(a, B), salt: Kc, info: "entercom-pair" · A · B, 32)`.
 */
internal object PairingCrypto {
    const val PUBLIC_KEY_SIZE = 32
    private val PAIR_INFO = "entercom-pair".encodeToByteArray()
    private val PAIR3_LABEL = "ok".encodeToByteArray()

    /** Both ephemeral keys go into `info`, joiner first, so Kp is bound to this exact exchange. */
    fun sessionKey(shared: ByteArray, kc: ByteArray, a: ByteArray, b: ByteArray): ByteArray =
        Hkdf.deriveKey(shared, kc, PAIR_INFO + a + b, 32)

    fun confirmation(kp: ByteArray): ByteArray = Crypto.hmacSha256(kp, PAIR3_LABEL)

    /** Throws MALFORMED unless [peer] is 32 bytes. */
    fun checkPublicKey(peer: ByteArray) {
        if (peer.size != PUBLIC_KEY_SIZE) pairingFail(PairingError.MALFORMED)
    }

    /** X25519; a low-order peer key (all-zero shared secret) is MALFORMED, as CryptoKit refuses it. */
    fun sharedSecret(privateKey: ByteArray, peer: ByteArray): ByteArray = try {
        X25519.computeSharedSecret(privateKey, peer)
    } catch (_: InvalidKeyException) {
        pairingFail(PairingError.MALFORMED)
    }

    fun publicKey(privateKey: ByteArray): ByteArray = X25519.publicFromPrivate(privateKey)
}

/**
 * One in-flight handshake on the inviter's side, returned with its PAIR2. The
 * transport keeps it with the link it came from and hands it back with that
 * link's PAIR3.
 */
class PairingSession internal constructor(a: ByteArray, b: ByteArray, internal val kp: ByteArray) {
    private val aBytes = a.copyOf()
    private val bBytes = b.copyOf()

    /** The joiner's ephemeral public key (PAIR1). */
    val a: ByteArray get() = aBytes.copyOf()

    /** The inviter's ephemeral public key (first half of PAIR2). */
    val b: ByteArray get() = bBytes.copyOf()

    /** `a · b`: names this exact exchange. */
    internal val id: ByteArray get() = aBytes + bBytes
}

/**
 * The inviter's half of short-code pairing: holds the loop invite and gives it
 * to the first device that proves it knows the code. Not a formal PAKE (see
 * the Swift type for the threat model). State follows disclosure: every PAIR1
 * that gets a PAIR2 is charged up front; one handshake in flight per code,
 * pending ones stop blocking after [pendingTimeoutMillis]; locked and expired
 * only stop *new* handshakes.
 *
 * A plain value: the caller owns the clock (ms since 1970) and serialises access.
 */
class PairingInviter(
    loop: Loop,
    secret: PairingSecret,
    val issuedAtMillis: Long,
    val pendingTimeoutMillis: Long = DEFAULT_PENDING_TIMEOUT_MILLIS,
) {
    enum class Status { OPEN, USED, LOCKED, EXPIRED }

    class Pair2(val pair2: ByteArray, val session: PairingSession)

    private class Pending(val id: ByteArray, val startedAtMillis: Long)

    private val invite = LoopInvite.encode(loop)
    private val kc = secret.kc

    /** The code's tag (see [PairingSecret.pairingTag]). */
    val pairingTag: ByteArray = secret.pairingTag

    /** What to advertise while in pairing mode: `nonce · pairingTag`. */
    val advertisement: ByteArray = secret.advertisement

    /** Attempts charged so far. */
    var failedAttempts = 0
        private set

    /** Devices this code admitted: 0 or 1, since a code is single use. */
    var joinedCount = 0
        private set

    private val used: Boolean get() = joinedCount > 0
    private var pending: Pending? = null

    /** Whether a new handshake could start now. */
    fun status(nowMillis: Long): Status = when {
        used -> Status.USED
        failedAttempts >= MAX_FAILED_ATTEMPTS -> Status.LOCKED
        nowMillis - issuedAtMillis >= VALIDITY_MILLIS -> Status.EXPIRED
        else -> Status.OPEN
    }

    /** Whether a handshake is in flight and still blocking new ones. */
    fun isBusy(nowMillis: Long): Boolean {
        val p = pending ?: return false
        return nowMillis - p.startedAtMillis < pendingTimeoutMillis
    }

    /**
     * Answers a PAIR1 with a PAIR2 and charges one attempt. Throws [PairingException].
     * @param ephemeral this handshake's X25519 private key; injectable for tests.
     */
    fun receivePair1(pair1: ByteArray, nowMillis: Long, ephemeral: ByteArray = X25519.generatePrivateKey()): Pair2 =
        receivePair1(pair1, nowMillis, ephemeral, Crypto.randomBytes(Crypto.GCM_NONCE_SIZE))

    /** [receivePair1] with an explicit GCM nonce: the golden vectors pin PAIR2's bytes. */
    internal fun receivePair1(pair1: ByteArray, nowMillis: Long, ephemeral: ByteArray, gcmNonce: ByteArray): Pair2 {
        when (status(nowMillis)) {
            Status.OPEN -> Unit
            Status.USED -> pairingFail(PairingError.USED)
            Status.LOCKED -> pairingFail(PairingError.LOCKED)
            Status.EXPIRED -> pairingFail(PairingError.EXPIRED)
        }
        val a = pair1.copyOf()
        PairingCrypto.checkPublicKey(a)
        if (isBusy(nowMillis)) pairingFail(PairingError.BUSY)
        val shared = PairingCrypto.sharedSecret(ephemeral, a)
        val b = PairingCrypto.publicKey(ephemeral)
        val kp = PairingCrypto.sessionKey(shared, kc, a, b)
        val sealed = gcmNonce + Crypto.aesGcmSeal(kp, gcmNonce, invite, null)
        val session = PairingSession(a, b, kp)
        failedAttempts += 1
        pending = Pending(session.id, nowMillis) // replaces a timed-out one
        return Pair2(b + sealed, session)
    }

    /**
     * Checks the joiner's confirmation. On success the code is used up and
     * [joinedCount] goes to 1. Fails only for USED or a session that isn't the
     * current one ([nowMillis] is accepted for symmetry).
     */
    @Suppress("UNUSED_PARAMETER")
    fun receivePair3(pair3: ByteArray, session: PairingSession, nowMillis: Long) {
        if (used) pairingFail(PairingError.USED)
        val current = pending
        if (current == null || !Crypto.constantTimeEquals(current.id, session.id)) pairingFail(PairingError.AUTH_FAILED)
        // One PAIR3 per session: a wrong one ends it and frees the code.
        pending = null
        if (!Crypto.constantTimeEquals(pair3, PairingCrypto.confirmation(session.kp))) pairingFail(PairingError.AUTH_FAILED)
        joinedCount += 1
    }

    companion object {
        /** How long a code stays valid after it is shown. */
        const val VALIDITY_MILLIS = 10 * 60_000L
        const val MAX_FAILED_ATTEMPTS = 5

        /** How long a pending handshake blocks a new PAIR1. */
        const val DEFAULT_PENDING_TIMEOUT_MILLIS = 15_000L
    }
}

/**
 * The joiner's half: built from the typed code and the nonce read from the
 * inviter's advertisement; sends PAIR1, opens PAIR2, answers with PAIR3.
 * [receivePair2] commits nothing: show [Loop.preview] first.
 */
class PairingJoiner(secret: PairingSecret, ephemeral: ByteArray = X25519.generatePrivateKey()) {
    class Joined(val loop: Loop, val pair3: ByteArray)

    private val kc = secret.kc
    private val privateKey = ephemeral.copyOf()

    /** PAIR1: the ephemeral public key A. */
    val pair1: ByteArray = PairingCrypto.publicKey(privateKey)

    /** The loop from the invite (not saved) and the PAIR3 to send once the user confirms. Throws [PairingException]. */
    fun receivePair2(pair2: ByteArray): Joined {
        if (pair2.size < PairingCrypto.PUBLIC_KEY_SIZE + Crypto.GCM_NONCE_SIZE + Crypto.GCM_TAG_SIZE) pairingFail(PairingError.MALFORMED)
        val b = pair2.copyOf(PairingCrypto.PUBLIC_KEY_SIZE)
        val shared = PairingCrypto.sharedSecret(privateKey, b)
        val kp = PairingCrypto.sessionKey(shared, kc, pair1, b)
        val nonceEnd = PairingCrypto.PUBLIC_KEY_SIZE + Crypto.GCM_NONCE_SIZE
        val plaintext = Crypto.aesGcmOpen(
            kp, pair2.copyOfRange(PairingCrypto.PUBLIC_KEY_SIZE, nonceEnd), pair2.copyOfRange(nonceEnd, pair2.size), null,
        ) ?: pairingFail(PairingError.AUTH_FAILED)
        // Authenticated, so it came from the inviter; a bad invite is a bug or version skew.
        val loop = try {
            LoopInvite.decode(plaintext)
        } catch (_: LoopDecodeException) {
            pairingFail(PairingError.MALFORMED)
        }
        return Joined(loop, PairingCrypto.confirmation(kp))
    }
}

/** What the joiner is shown before committing to a loop: enough to recognise it, nothing secret. */
data class LoopPreview(val name: String, val templateId: TemplateId, val keyLabels: List<String>, val urgentLabel: String) {
    constructor(loop: Loop) : this(
        loop.config.name, loop.config.template.id, loop.config.template.keys.map { it.label },
        loop.config.template.keys.firstOrNull { it.urgent }?.label ?: "",
    )

    /** "JOIN SUNDAY RIDE (RIDE)?" */
    val confirmPrompt: String get() = "JOIN $name (${templateId.displayName})?"
}

/** For the joiner's confirm screen. */
val Loop.preview: LoopPreview get() = LoopPreview(this)
