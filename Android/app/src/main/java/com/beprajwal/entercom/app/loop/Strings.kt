package com.beprajwal.entercom.app.loop

import com.beprajwal.entercom.loop.PairingError

/** Shared pairing copy for typed input, camera and protocol events. */
object Strings {
    const val CHECK_CODE = "CHECK THE CODE · 12 CHARACTERS"
    const val NOT_QR = "NOT AN ENTERCOM QR"
    const val CHECKING_CODE = "CHECKING CODE"
    const val BUSY_RETRYING = "BUSY · RETRYING"
    const val NOT_FOUND = "NOT FOUND NEARBY · IS THE CODE STILL SHOWING?"
    const val NO_ANSWER = "NO ANSWER · TRY AGAIN"
    const val SAVE_FAILED = "COULDN'T SAVE THE LOOP · STORAGE ERROR"

    fun ended(name: String): String = "$name HAS ENDED · START A NEW LOOP"
    fun pairingError(error: PairingError): String = when (error) {
        PairingError.AUTH_FAILED -> "WRONG CODE · CHECK AND TRY AGAIN"
        PairingError.EXPIRED -> "CODE EXPIRED · ASK FOR A NEW ONE"
        PairingError.LOCKED -> "CODE LOCKED · ASK FOR A NEW ONE"
        PairingError.USED -> "CODE ALREADY USED · ASK FOR A NEW ONE"
        PairingError.BUSY -> "INVITER BUSY · TRY AGAIN"
        PairingError.MALFORMED -> "PAIRING FAILED · TRY AGAIN"
    }
}
