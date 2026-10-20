package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.PairingRole

/** Platform operations only. Callbacks run on the radio executor; initiation statuses reuse BleRadio. */
interface PairingPort {
    fun attach(listener: PairingPortListener)
    fun start(role: PairingRole)
    fun stop()
    fun probe(address: String)
    fun connect(address: String)
    /** Unlike loop BleRadio, a requested probe disconnect MUST report onDisconnected once closed. */
    fun disconnect(address: String)
    fun subscribe(address: String)
    fun writeChunk(address: String, bytes: ByteArray): Int
    fun notifyChunk(address: String, bytes: ByteArray): Int
    fun respond(address: String, requestId: Int, status: Int, bytes: ByteArray?)
}
interface PairingPortListener {
    fun onPowerChanged(on: Boolean)
    fun onDiscovered(address: String)
    fun onProbeValue(address: String, value: ByteArray?, status: Int)
    /** The selected client's MTU/service setup is ready for subscribe(). */
    fun onConnected(address: String)
    fun onSetupFailed(address: String)
    fun onDisconnected(address: String)
    fun onSubscribed(address: String, mtu: Int)
    fun onChunk(address: String, bytes: ByteArray)
    fun onPeripheralSubscribed(address: String, mtu: Int)
    fun onPeripheralUnsubscribed(address: String)
    fun onAdvertRead(address: String, requestId: Int, offset: Int)
    fun onWriteRequest(address: String, requestId: Int, bytes: ByteArray, responseNeeded: Boolean)
    fun onChunkWritten(address: String, status: Int)
    fun onNotificationSent(address: String, status: Int)
    /** Availability has no wire/protocol meaning. Presentation receives it through its factory callback. */
    fun onUnavailable() {}
}
