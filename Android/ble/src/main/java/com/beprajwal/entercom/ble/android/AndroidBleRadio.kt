package com.beprajwal.entercom.ble.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.RejectedExecutionException
import com.beprajwal.entercom.ble.BleCallbackDispatcher
import com.beprajwal.entercom.ble.BleExecutor
import com.beprajwal.entercom.ble.BleRadio
import com.beprajwal.entercom.ble.BleRadioListener
import com.beprajwal.entercom.ble.BleServiceOwner
import com.beprajwal.entercom.ble.EntercomGatt

/** A3 LOOP facade. Activity permission checks precede start; the hub owns physical resources. */
@SuppressLint("MissingPermission")
class AndroidBleRadio private constructor(
    context: Context,
    private val callbackExecutor: BleExecutor,
    private val endpointFactory: (HubEndpointListener) -> AndroidBleHub.Endpoint,
) : BleRadio {
    /** Compatibility: this private hub uses the caller's BLE handler; it never quits that handler. */
    constructor(context: Context, handler: Handler) : this(context, HandlerCallbacks(handler), { listener ->
        AndroidBleHub(context.applicationContext, handler).acquire(BleServiceOwner.LOOP, HubServiceDefinition.LOOP, listener)
    })
    constructor(context: Context, executor: BleHandlerExecutor) : this(context, executor.handler)

    private val context = context.applicationContext
    private val manager = this.context.getSystemService(BluetoothManager::class.java)
    @Volatile private var listener: BleRadioListener? = null
    @Volatile private var closed = false
    private val callbacks = BleCallbackDispatcher(callbackExecutor) { !closed }
    private class Client(val address: String, val generation: Long, val gatt: BluetoothGatt) {
        @Volatile var active = true
        var connected = false
        var mtu = 23
    }
    private val clients = mutableMapOf<String, Client>() // hub thread only
    private val endpointDelegate = lazy { endpointFactory(serverListener) }
    private val endpoint: AndroidBleHub.Endpoint get() = endpointDelegate.value
    private val hub: AndroidBleHub get() = endpoint.hub

    private fun onHub(action: () -> Unit) {
        if (closed) return
        val port = endpoint
        port.hub.dispatch { if (!closed && port.current()) action() }
    }
    private fun emit(valid: () -> Boolean = { true }, block: BleRadioListener.() -> Unit) {
        hub.checkThread()
        val target = listener ?: return
        callbacks.dispatch(valid) { target.block() }
    }
    private fun emitClient(client: Client, terminal: Boolean = false, block: BleRadioListener.() -> Unit) =
        emit({ callbacks.current(client.address, client.generation) && (terminal || client.active) }, block)
    private fun emitServer(address: String? = null, block: BleRadioListener.() -> Unit) = emit(endpoint.deliveryGuard(address), block)
    private fun <T> platform(fallback: T, block: () -> T): T = try { block() } catch (failure: RuntimeException) {
        Log.w(TAG, "Bluetooth operation rejected", failure); fallback
    }

    override fun attach(listener: BleRadioListener) { check(!closed); this.listener = listener; endpoint.replayPower() }
    override val isPoweredOn: Boolean get() = !closed && endpoint.hub.isPoweredOn
    override fun startScan(lowPower: Boolean, attemptId: Long) { if (!closed) endpoint.startScan(lowPower, attemptId) }
    override fun stopScan() { if (endpointDelegate.isInitialized()) endpoint.stopScan() }
    override fun startAdvertising(lowLatency: Boolean) { if (!closed) endpoint.advertise(lowLatency) }
    override fun stopAdvertising() { if (endpointDelegate.isInitialized()) endpoint.stopAdvertising() }
    override fun publishService() { if (!closed) endpoint.publish() }
    override fun removeService() { if (endpointDelegate.isInitialized()) endpoint.unpublish() }

    override fun connect(address: String) {
        if (closed) return
        val generation = callbacks.advance(address)
        onHub {
            if (!callbacks.current(address, generation)) return@onHub
            disconnectOnHub(address)
            val gatt = platform<BluetoothGatt?>(null) {
                manager?.adapter?.getRemoteDevice(address)?.connectGatt(context, false, clientCallback,
                    BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, hub.handler)
            }
            if (gatt == null) emit({ callbacks.current(address, generation) }) { onConnectFailed(address) }
            else {
                clients[address] = Client(address, generation, gatt)
                endpoint.clientOpened(address)
            }
        }
    }
    override fun disconnect(address: String) {
        callbacks.advance(address) // invalidate pending deliveries before the physical-thread task runs
        if (endpointDelegate.isInitialized()) hub.dispatch { disconnectOnHub(address) }
    }
    private fun disconnectOnHub(address: String) {
        val client = clients.remove(address) ?: return
        client.active = false
        endpoint.clientClosed(address)
        platform(Unit) { client.gatt.disconnect() }
        platform(Unit) { client.gatt.close() }
    }
    private fun client(gatt: BluetoothGatt, action: (Client) -> Unit) {
        hub.checkThread()
        val client = clients.values.firstOrNull { it.gatt === gatt } ?: return
        if (!closed && client.active && callbacks.current(client.address, client.generation)) action(client)
    }
    private fun operation(address: String, action: (Client?) -> Unit) {
        val generation = callbacks.generation(address)
        onHub { if (callbacks.current(address, generation)) action(clients[address]?.takeIf { it.generation == generation }) }
    }
    private fun characteristic(client: Client, uuid: java.util.UUID): BluetoothGattCharacteristic? =
        client.gatt.getService(EntercomGatt.SERVICE)?.getCharacteristic(uuid)
    private fun tuneAndReport(client: Client, mtu: Int) {
        client.mtu = mtu
        platform(Unit) { client.gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH); Unit }
        platform(Unit) { client.gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED) }
        emitClient(client) { onMtuChanged(client.address, mtu) }
    }
    override fun requestMtu(address: String, mtu: Int) = operation(address) { client ->
        if (client != null && !platform(false) { client.gatt.requestMtu(mtu) }) tuneAndReport(client, client.mtu)
    }
    override fun discoverServices(address: String) = operation(address) { client ->
        if (client != null && !platform(false) { client.gatt.discoverServices() }) emitClient(client) { onServicesDiscovered(address, false) }
    }
    override fun readCtrl(address: String) = operation(address) { client ->
        if (client != null && !platform(false) { characteristic(client, EntercomGatt.CTRL)?.let { client.gatt.readCharacteristic(it) } == true }) {
            emitClient(client) { onCtrlRead(address, null, BluetoothGatt.GATT_FAILURE) }
        }
    }
    override fun writeCtrl(address: String, value: ByteArray) {
        val owned = value.copyOf()
        operation(address) { client ->
            if (client != null) {
                val status = platform(BluetoothStatusCodes.ERROR_UNKNOWN) {
                    characteristic(client, EntercomGatt.CTRL)?.let { client.gatt.writeCharacteristic(it, owned, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) }
                        ?: BluetoothStatusCodes.ERROR_UNKNOWN
                }
                if (status != BluetoothStatusCodes.SUCCESS) emitClient(client) { onCtrlWritten(address, BluetoothGatt.GATT_FAILURE) }
            }
        }
    }
    override fun subscribe(address: String) = operation(address) { client ->
        if (client != null) {
            val ok = platform(false) {
                val rx = characteristic(client, EntercomGatt.RX)
                val descriptor = rx?.getDescriptor(EntercomGatt.CCCD)
                rx != null && descriptor != null && client.gatt.setCharacteristicNotification(rx, true) &&
                    client.gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            }
            if (!ok) emitClient(client) { onSubscribed(address, false) }
        }
    }
    override fun writeChunk(address: String, chunk: ByteArray): Int {
        if (closed) return BleRadio.STATUS_FAILED
        val generation = callbacks.generation(address)
        val owned = chunk.copyOf()
        return hub.call {
            val client = clients[address]?.takeIf { it.active && it.generation == generation && callbacks.current(address, generation) }
            if (client == null || closed) BleRadio.STATUS_FAILED else mapStatus(platform(BluetoothStatusCodes.ERROR_UNKNOWN) {
                characteristic(client, EntercomGatt.TX)?.let { client.gatt.writeCharacteristic(it, owned, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) }
                    ?: BluetoothStatusCodes.ERROR_UNKNOWN
            })
        }
    }
    override fun readRssi(address: String) = operation(address) { client ->
        if (client != null && !platform(false) { client.gatt.readRemoteRssi() }) emitClient(client) { onRssi(address, BleRadio.RSSI_UNAVAILABLE, false) }
    }

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = client(gatt) { client ->
            if (status != 0 || newState == BluetoothProfile.STATE_DISCONNECTED) {
                clients.remove(client.address); client.active = false; endpoint.clientClosed(client.address)
                platform(Unit) { gatt.close() }
                if (client.connected) emitClient(client, true) { onDisconnected(client.address) }
                else emitClient(client, true) { onConnectFailed(client.address) }
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !client.connected) {
                client.connected = true
                emitClient(client) { onConnected(client.address) }
            }
        }
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = client(gatt) { client ->
            tuneAndReport(client, if (status == 0 && mtu >= 23) mtu else client.mtu)
        }
        override fun onServiceChanged(gatt: BluetoothGatt) = client(gatt) { client -> emitClient(client) { onServicesInvalidated(client.address) } }
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = client(gatt) { client ->
            val found = status == 0 && characteristic(client, EntercomGatt.TX) != null && characteristic(client, EntercomGatt.CTRL) != null &&
                characteristic(client, EntercomGatt.RX)?.getDescriptor(EntercomGatt.CCCD) != null
            emitClient(client) { onServicesDiscovered(client.address, found) }
        }
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) = client(gatt) { client ->
            if (characteristic.service.uuid == EntercomGatt.SERVICE && characteristic.uuid == EntercomGatt.CTRL) {
                val owned = value.copyOf(); emitClient(client) { onCtrlRead(client.address, owned, status) }
            }
        }
        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = client(gatt) { client ->
            if (characteristic.service.uuid == EntercomGatt.SERVICE) when (characteristic.uuid) {
                EntercomGatt.CTRL -> emitClient(client) { onCtrlWritten(client.address, status) }
                EntercomGatt.TX -> emitClient(client) { onChunkWritten(client.address, if (status == 0) BleRadio.STATUS_OK else BleRadio.STATUS_FAILED) }
            }
        }
        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = client(gatt) { client ->
            if (descriptor.characteristic.service.uuid == EntercomGatt.SERVICE && descriptor.uuid == EntercomGatt.CCCD && descriptor.characteristic.uuid == EntercomGatt.RX) {
                emitClient(client) { onSubscribed(client.address, status == 0) }
            }
        }
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) = client(gatt) { client ->
            if (characteristic.service.uuid == EntercomGatt.SERVICE && characteristic.uuid == EntercomGatt.RX) {
                val owned = value.copyOf(); emitClient(client) { onNotification(client.address, owned) }
            }
        }
        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) = client(gatt) { client -> emitClient(client) { onRssi(client.address, rssi, status == 0) } }
    }

    private val serverListener = object : HubEndpointListener {
        override fun onPowerChanged(on: Boolean) {
            if (!on) for (address in clients.keys.toList()) { callbacks.advance(address); disconnectOnHub(address) }
            emit { onPowerChanged(on) }
        }
        override fun onScanResult(address: String, rssi: Int) = emit(endpoint.scanDeliveryGuard()) { onScanResult(address, rssi) }
        override fun onScanFailed(attemptId: Long) = emit { onScanFailed(attemptId) }
        override fun onPublished(ok: Boolean) = emitServer { onServicePublished(ok) }
        override fun onConnected(address: String) = emitServer(address) { onCentralConnected(address) }
        override fun onDisconnected(address: String) = emitServer(address) { onCentralDisconnected(address) }
        override fun onMtuChanged(address: String, mtu: Int) = emitServer(address) { onCentralMtu(address, mtu) }
        override fun onRead(address: String, requestId: Int, offset: Int) = emitServer(address) { onCtrlReadRequest(address, requestId, offset) }
        override fun onWrite(address: String, requestId: Int, characteristic: java.util.UUID, value: ByteArray, responseNeeded: Boolean) {
            if (characteristic == EntercomGatt.CTRL) emitServer(address) { onCtrlWriteRequest(address, requestId, value, responseNeeded) }
            else emitServer(address) { onTxWrite(address, requestId, value, responseNeeded) }
        }
        override fun onSubscription(address: String, requestId: Int, enabled: Boolean, responseNeeded: Boolean) =
            emitServer(address) { onCccdWrite(address, requestId, enabled, responseNeeded) }
        override fun onNotificationSent(address: String, status: Int) = emitServer(address) { onNotificationSent(address, status) }
        override fun onLeaseClosed() {
            closed = true
            clients.keys.toList().forEach(::disconnectOnHub)
            listener = null
        }
    }
    override fun disconnectCentral(address: String) { if (!closed) endpoint.cancelCentral(address) }
    override fun respond(address: String, requestId: Int, status: Int, value: ByteArray?) { if (!closed) endpoint.respond(address, requestId, status, value) }
    override fun notifyChunk(address: String, chunk: ByteArray): Int = if (closed) BleRadio.STATUS_FAILED else endpoint.notify(address, chunk)
    override fun close() {
        if (closed) return
        closed = true
        if (endpointDelegate.isInitialized()) endpoint.close()
        listener = null
    }
    private fun mapStatus(status: Int): Int = when (status) {
        BluetoothStatusCodes.SUCCESS -> BleRadio.STATUS_OK
        BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> BleRadio.STATUS_BUSY
        else -> BleRadio.STATUS_FAILED
    }
    companion object {
        private const val TAG = "Entercom.ble"
        /** Physical work stays on the process hub; listener delivery is generation-checked on the caller's lane. */
        fun shared(context: Context, callbackExecutor: BleExecutor): AndroidBleRadio = AndroidBleRadio(context.applicationContext, callbackExecutor) { listener ->
            AndroidBleHub.acquireShared(context.applicationContext, BleServiceOwner.LOOP, HubServiceDefinition.LOOP, listener)
        }
    }
}

private class HandlerCallbacks(private val handler: Handler) : BleExecutor {
    override val isCurrentThread: Boolean get() = Looper.myLooper() === handler.looper
    override fun execute(command: Runnable) { if (!handler.post(command)) throw RejectedExecutionException("BLE callback lane closed") }
    override fun executeAfter(delayMillis: Long, task: Runnable) { check(handler.postDelayed(task, delayMillis)) }
    override fun cancel(task: Runnable) = handler.removeCallbacks(task)
}
