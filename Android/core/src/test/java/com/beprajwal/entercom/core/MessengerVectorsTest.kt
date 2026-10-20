package com.beprajwal.entercom.core

import com.beprajwal.entercom.loop.LoopCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** `messenger.json`: the constants, `hops`, the hello retry waits and the relay rule's bytes, as the Swift code has them. */
class MessengerVectorsTest {
    @Test
    fun constantsMatchSwift() {
        val c = Fixtures.cases("messenger", "constants").single().obj("expect")
        val m = Messenger
        val expected = mapOf(
            "defaultTTL" to m.DEFAULT_TTL.toLong(),
            "presenceIntervalMs" to m.PRESENCE_INTERVAL_MS,
            "relayDelayMinMs" to m.RELAY_DELAY_MIN_MS,
            "relayDelayMaxMs" to m.RELAY_DELAY_MAX_MS,
            "linkUpPresenceDelayMs" to m.DEFAULT_LINK_UP_PRESENCE_DELAY_MS,
            "replayPacingMs" to m.DEFAULT_REPLAY_PACING_MS,
            "helloRetryIntervalMs" to m.HELLO_RETRY_INTERVAL_MS,
            "helloAttempts" to m.HELLO_ATTEMPTS.toLong(),
            "helloBackoffCapMs" to m.HELLO_BACKOFF_CAP_MS,
            "helloGiveUpMs" to m.HELLO_GIVE_UP_MS,
            "helloQuietIntervalMs" to m.HELLO_QUIET_INTERVAL_MS,
            "helloAnswerIntervalS" to m.HELLO_ANSWER_INTERVAL_SECONDS.toLong(),
            "ackWindowMs" to m.DEFAULT_ACK_WINDOW_MS,
            "ackJitterMaxMs" to m.ACK_JITTER_MAX_MS,
            "reliableRetentionS" to m.RELIABLE_RETENTION_SECONDS.toLong(),
            "reliableCapacity" to m.RELIABLE_CAPACITY.toLong(),
            "clockSkewAllowanceS" to m.CLOCK_SKEW_ALLOWANCE_SECONDS.toLong(),
            "reliableMaxOriginAgeS" to m.RELIABLE_MAX_ORIGIN_AGE_SECONDS.toLong(),
            "liveMaxOriginAgeS" to m.LIVE_MAX_ORIGIN_AGE_SECONDS.toLong(),
            "dedupRetentionS" to m.DEDUP_RETENTION_SECONDS.toLong(),
            "dedupCapacity" to m.DEDUP_CAPACITY.toLong(),
            "reliableDedupRetentionS" to m.RELIABLE_DEDUP_RETENTION_SECONDS.toLong(),
            "reliableDedupCapacity" to m.RELIABLE_DEDUP_CAPACITY.toLong(),
            "expectedMinSegments" to m.EXPECTED_MIN_SEGMENTS.toLong(),
            "ackMaxIds" to Ack.MAX_IDS.toLong(),
            "arrivalsCapacity" to ArrivalLinks.DEFAULT_CAPACITY.toLong(),
            "arrivalsMaxAgeS" to ArrivalLinks.DEFAULT_MAX_AGE.toLong(),
            "lowTTLCapacity" to m.LOW_TTL_CAPACITY.toLong(),
            "lowTTLMaxAgeS" to m.LOW_TTL_MAX_AGE_SECONDS.toLong(),
        )
        assertEquals(c.keySet(), expected.keys)
        for ((key, value) in expected) assertEquals(key, c.get(key).asLong, value)
        // The fractional ones are whole numbers on both sides.
        assertEquals(630.0, m.RELIABLE_MAX_ORIGIN_AGE_SECONDS, 0.0)
        assertEquals(2.0, m.HELLO_ANSWER_INTERVAL_SECONDS, 0.0)
    }

    @Test
    fun hopsClampToTheMeshRadius() {
        for (case in Fixtures.cases("messenger", "hops")) {
            assertEquals(case.id, case.obj("expect").int("hops"), Messenger.hops(case.int("ttl").toUByte()))
        }
    }

    @Test
    fun helloRetryWaits() {
        for (case in Fixtures.cases("messenger", "helloRetryWaits")) {
            val waits = Messenger.helloRetryWaits(case.int("intervalMs").toLong())
            val expect = case.obj("expect")
            assertEquals(case.id, expect.getAsJsonArray("waitsMs").map { it.asLong }, waits)
            assertEquals(case.id, expect.get("totalMs").asLong, waits.sum())
        }
    }

    @Test
    fun relayAndReplayCopiesKeepTheSealedBytes() {
        val case = Fixtures.cases("messenger", "relay").single()
        val cipher = LoopCipher(case.bytes("key"))
        val now = case.u64("nowMillis").toLong()
        val expect = case.obj("expect")
        val raw = Envelope.decodeHeader(case.bytes("frame"))
        val relayed = Messenger.relayCopy(raw).encoded()
        val replayed = Messenger.replayCopy(raw).encoded()
        val capped = Messenger.relayCopy(Envelope.decodeHeader(case.bytes("frame200"))).encoded()
        assertArrayEquals(expect.bytes("relayed"), relayed)
        assertArrayEquals(expect.bytes("replayed"), replayed)
        assertArrayEquals(expect.bytes("cappedFrom200"), capped)
        for (frame in listOf(case.bytes("frame"), relayed, replayed, capped)) {
            val copy = Envelope.decodeHeader(frame)
            assertArrayEquals(raw.payload, copy.payload)
            assertArrayEquals(expect.bytes("plaintext"), cipher.open(copy.payload, frame.copyOf(Envelope.HEADER_SIZE), now))
        }
        assertEquals(7, Envelope.decodeHeader(relayed).ttl.toInt())
        assertEquals(true, Envelope.decodeHeader(replayed).isReplayed)
    }
}
