package com.beprajwal.entercom.ble

import java.util.concurrent.Executor

/**
 * Everything [BleTransport] asks of `android.bluetooth`, with peers named by
 * address. `AndroidBleRadio` (in `…ble.android`) is the only implementation
 * that touches the platform; tests use a fake. The radio makes no decisions:
 * it only places calls and reports callbacks, every one of them on the
 * transport's executor thread.
 *
 * At most one GATT operation is outstanding per address: the transport
 * enforces it (the handshake is sequential, and a link's outbox serialises
 * chunk writes and RSSI reads); the radio only reports.
 *
 * [disconnect] is the transport's own teardown: the radio closes the
 * connection and reports **nothing** for it afterwards (no `onDisconnected`),
 * because the transport has already forgotten it, and a late callback could
 * otherwise hit a new connection to the same address. `onDisconnected` and
 * `onConnectFailed` report only what the transport didn't ask for.
 */
interface BleRadio {
    fun attach(listener: BleRadioListener)

    val isPoweredOn: Boolean

    /** Starts the filtered scan in this mode; failures report the supplied attempt ID. */
    fun startScan(lowPower: Boolean, attemptId: Long)

    fun stopScan()

    /** Starts the connectable advertisement (or restarts it in the new mode): service UUID only. */
    fun startAdvertising(lowLatency: Boolean)

    fun stopAdvertising()

    /** Opens the GATT server with TX, RX (+ CCCD) and CTRL. → [BleRadioListener.onServicePublished]. */
    fun publishService()

    fun removeService()

    /** Final transport teardown; release resources retained across power cycles. Idempotent. */
    fun close() {}

    // Central role

    /** → `onConnected` / `onConnectFailed`, later `onDisconnected`. */
    fun connect(address: String)

    /** Disconnects and closes; nothing is reported for it afterwards. */
    fun disconnect(address: String)

    /** → `onMtuChanged(address, mtu)`. The radio also asks for high connection priority and the 2M PHY there. */
    fun requestMtu(address: String, mtu: Int)

    /** → `onServicesDiscovered(address, found)`: found = our service with TX, RX, CTRL and the CCCD. */
    fun discoverServices(address: String)

    /** → `onCtrlRead(address, value, status)`. */
    fun readCtrl(address: String)

    /** Write with response. → `onCtrlWritten(address, status)`: the raw ATT status (0x08 = refused as another loop). */
    fun writeCtrl(address: String, value: ByteArray)

    /** Notifications on RX, CCCD enable. → `onSubscribed(address, ok)`. */
    fun subscribe(address: String)

    /** Write without response on TX. [STATUS_OK] → `onChunkWritten` follows; [STATUS_BUSY]: not taken, retry after the next callback. */
    fun writeChunk(address: String, chunk: ByteArray): Int

    /** → `onRssi(address, rssi, ok)`. */
    fun readRssi(address: String)

    // Peripheral role

    /**
     * Cancels an incoming central on the GATT server, without touching our
     * client role at the same address. Like [disconnect], suppress subsequent
     * callbacks for the cancelled session; policy state is already removed.
     */
    fun disconnectCentral(address: String)

    fun respond(address: String, requestId: Int, status: Int, value: ByteArray?)

    /** A notification on RX to one central; status as [writeChunk]. → `onNotificationSent`. */
    fun notifyChunk(address: String, chunk: ByteArray): Int

    companion object {
        const val STATUS_OK = 0
        const val STATUS_BUSY = 1
        const val STATUS_FAILED = 2

        // ATT error codes, passed through as they are (Bluetooth Core Vol 3 Part F §3.4.1.1).
        const val ATT_INVALID_OFFSET = 0x07
        const val ATT_INSUFFICIENT_AUTHORIZATION = 0x08
        const val ATT_INVALID_ATTRIBUTE_LENGTH = 0x0D
        const val ATT_UNLIKELY_ERROR = 0x0E

        /** What the transport asks for: the radio's maximum, as the spike. */
        const val REQUESTED_MTU = 517

        /** CoreBluetooth and Android both report 127 when RSSI isn't available. */
        const val RSSI_UNAVAILABLE = 127
    }
}

/** The radio's callbacks, every one on the transport's executor thread. */
interface BleRadioListener {
    fun onPowerChanged(on: Boolean)

    /** A failed initiation or asynchronous scan failure, scoped to the attempt passed to startScan. */
    fun onScanFailed(attemptId: Long)

    fun onScanResult(address: String, rssi: Int)

    fun onServicePublished(ok: Boolean)

    // Central role
    fun onConnected(address: String)

    fun onConnectFailed(address: String)

    fun onDisconnected(address: String)

    /** The outgoing peer changed its GATT database; cached services are no longer valid. */
    fun onServicesInvalidated(address: String)

    fun onMtuChanged(address: String, mtu: Int)

    fun onServicesDiscovered(address: String, found: Boolean)

    fun onCtrlRead(address: String, value: ByteArray?, status: Int)

    fun onCtrlWritten(address: String, status: Int)

    fun onSubscribed(address: String, ok: Boolean)

    fun onChunkWritten(address: String, status: Int)

    fun onRssi(address: String, rssi: Int, ok: Boolean)

    fun onNotification(address: String, chunk: ByteArray)

    // Peripheral role
    fun onCentralConnected(address: String)

    fun onCentralDisconnected(address: String)

    fun onCentralMtu(address: String, mtu: Int)

    fun onCtrlReadRequest(address: String, requestId: Int, offset: Int)

    fun onCtrlWriteRequest(address: String, requestId: Int, value: ByteArray, responseNeeded: Boolean)

    fun onTxWrite(address: String, requestId: Int, value: ByteArray, responseNeeded: Boolean)

    fun onCccdWrite(address: String, requestId: Int, enabled: Boolean, responseNeeded: Boolean)

    fun onNotificationSent(address: String, status: Int)
}

/**
 * The single thread [BleTransport] runs on (Swift: the `entercom.ble`
 * `DispatchQueue`). Android: a `Handler` on the `entercom.ble`
 * `HandlerThread`; tests: inline.
 */
interface BleExecutor : Executor {
    /** Whether the caller is already on the executor's thread (then [stop][BleTransport.stop] runs inline). */
    val isCurrentThread: Boolean

    /** Runs [task] after [delayMillis] on the executor's thread. */
    fun executeAfter(delayMillis: Long, task: Runnable)

    /** Drops [task] if it hasn't run yet. */
    fun cancel(task: Runnable)
}
