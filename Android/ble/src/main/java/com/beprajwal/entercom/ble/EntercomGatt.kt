package com.beprajwal.entercom.ble

import java.util.UUID

/** The GATT contract shared with iOS and macOS (`EntercomGATT` in `BLETransport.swift`). */
object EntercomGatt {
    val SERVICE: UUID = UUID.fromString("E5C0DE02-0001-4B45-9E10-EA75C0DE0002")

    /** Write-without-response, central → peripheral. */
    val TX: UUID = UUID.fromString("E5C0DE02-0002-4B45-9E10-EA75C0DE0002")

    /** Notify, peripheral → central. */
    val RX: UUID = UUID.fromString("E5C0DE02-0003-4B45-9E10-EA75C0DE0002")

    /** Read: the peripheral's node ID · loop tag; write: the central's. */
    val CTRL: UUID = UUID.fromString("E5C0DE02-0004-4B45-9E10-EA75C0DE0002")

    /** The Client Characteristic Configuration descriptor on RX. */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
}
