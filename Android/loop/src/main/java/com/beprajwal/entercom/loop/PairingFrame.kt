package com.beprajwal.entercom.loop

/**
 * A pairing message on the radio: `kind(1) · body`. 1 PAIR1, 2 PAIR2, 3 PAIR3,
 * 4 REFUSED + one reason byte (busy 1, expired 2, locked 3, used 4,
 * malformed 5, authFailed 6).
 */
sealed class PairingFrame {
    class Pair1(body: ByteArray) : PairingFrame() {
        val body: ByteArray = body.copyOf()
    }

    class Pair2(body: ByteArray) : PairingFrame() {
        val body: ByteArray = body.copyOf()
    }

    class Pair3(body: ByteArray) : PairingFrame() {
        val body: ByteArray = body.copyOf()
    }

    data class Refused(val error: PairingError) : PairingFrame()

    val encoded: ByteArray
        get() = when (this) {
            is Pair1 -> byteArrayOf(1) + body
            is Pair2 -> byteArrayOf(2) + body
            is Pair3 -> byteArrayOf(3) + body
            is Refused -> byteArrayOf(4, code(error).toByte())
        }

    override fun equals(other: Any?): Boolean = other is PairingFrame && encoded.contentEquals(other.encoded)
    override fun hashCode(): Int = encoded.contentHashCode()

    companion object {
        private val reasons = listOf(
            PairingError.BUSY to 1, PairingError.EXPIRED to 2, PairingError.LOCKED to 3,
            PairingError.USED to 4, PairingError.MALFORMED to 5, PairingError.AUTH_FAILED to 6,
        )

        private fun code(error: PairingError): Int = reasons.first { it.first == error }.second

        /** Throws [PairingException] (MALFORMED) for anything but the layouts above. */
        fun decode(data: ByteArray): PairingFrame {
            if (data.isEmpty()) throw PairingException(PairingError.MALFORMED)
            val body = data.copyOfRange(1, data.size)
            return when (data[0].toInt()) {
                1 -> if (body.isNotEmpty()) Pair1(body) else null
                2 -> if (body.isNotEmpty()) Pair2(body) else null
                3 -> if (body.isNotEmpty()) Pair3(body) else null
                4 -> if (body.size == 1) reasons.firstOrNull { it.second == body[0].toInt() }?.let { Refused(it.first) } else null
                else -> null
            } ?: throw PairingException(PairingError.MALFORMED)
        }
    }
}
