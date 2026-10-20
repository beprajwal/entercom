package com.beprajwal.entercom.ble

import java.util.UUID

/** Pairing is a separate endpoint: no loop CTRL authorization or loop identity leaks here. */
object PairingGatt {
    val SERVICE: UUID = UUID.fromString("E5C0DE02-0101-4B45-9E10-EA75C0DE0002")
    val ADVERT: UUID = UUID.fromString("E5C0DE02-0102-4B45-9E10-EA75C0DE0002")
    val TX: UUID = UUID.fromString("E5C0DE02-0103-4B45-9E10-EA75C0DE0002")
    val RX: UUID = UUID.fromString("E5C0DE02-0104-4B45-9E10-EA75C0DE0002")
}
