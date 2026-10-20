package com.beprajwal.entercom.ble.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.beprajwal.entercom.ble.BleRadio
import com.beprajwal.entercom.ble.BleRadioListener
import com.beprajwal.entercom.ble.EntercomGatt

/** Mechanical Android boundary. The Activity checks nearby-device permissions before starting transport. */
@SuppressLint("MissingPermission")
class AndroidBleRadio(context: Context, private val handler: Handler) : BleRadio {
    constructor(context: Context, executor: BleHandlerExecutor) : this(context, executor.handler)

    private val context = context.applicationContext
    private val manager = this.context.getSystemService(BluetoothManager::class.java)
    private val debug = this.context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private var listener: BleRadioListener? = null
    private var closed = false
    private var receiverRegistered = false
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private class Client(val gatt: BluetoothGatt) {
        var connected = false
        var mtu = 23
    }
    private val clients = mutableMapOf<String, Client>()
    private var server: BluetoothGattServer? = null
    private var serverGeneration = 0L
    private var rx: BluetoothGattCharacteristic? = null
    private val incoming = mutableMapOf<String, BluetoothDevice>()
    private val cancelled = mutableSetOf<String>()
    private val subscribed = mutableSetOf<String>()
    private val readOffsets = mutableMapOf<Pair<String, Int>, Int>()

    private fun checkThread() {
        if (debug) check(Looper.myLooper() === handler.looper) { "BLE call outside entercom.ble" }
    }

    private fun emit(block: BleRadioListener.() -> Unit) {
        checkThread()
        if (!closed) listener?.block()
    }

    // Permission can be revoked while running; a failed initiation must still finish the transport operation.
    private fun <T> platform(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: RuntimeException) {
        Log.w(TAG, "Bluetooth operation rejected", e)
        fallback
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            handler.post {
                if (!closed && (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_OFF)) {
                    if (state == BluetoothAdapter.STATE_OFF) clients.keys.toList().forEach(::disconnect)
                    emit { onPowerChanged(state == BluetoothAdapter.STATE_ON) }
                }
            }
        }
    }

    override fun attach(listener: BleRadioListener) {
        checkThread()
        check(!closed)
        this.listener = listener
        if (!receiverRegistered) {
            // Bluetooth broadcasts can originate in a privileged non-system UID. The action is system protected.
            context.registerReceiver(powerReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                null, handler, Context.RECEIVER_EXPORTED)
            receiverRegistered = true
        }
    }

    override val isPoweredOn: Boolean get() {
        checkThread()
        return !closed && platform(false) { manager?.adapter?.isEnabled == true }
    }

    override fun startScan(lowPower: Boolean, attemptId: Long) {
        checkThread()
        stopScan()
        if (closed) return
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (scanCallback === this) platform(Unit) { emit { onScanResult(result.device.address, result.rssi) } }
                }
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }
            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    scanFailed(this, attemptId, "Scan failed: $errorCode")
                }
            }
        }
        scanCallback = callback
        val source = platform<BluetoothLeScanner?>(null) { manager?.adapter?.bluetoothLeScanner }
        if (source == null) {
            scanFailed(callback, attemptId, "LE scanner unavailable")
            return
        }
        scanner = source
        val initiated = platform(false) {
            source.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(EntercomGatt.SERVICE)).build()),
                ScanSettings.Builder().setScanMode(if (lowPower) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_BALANCED).build(), callback)
            true
        }
        if (!initiated) scanFailed(callback, attemptId, "Scan initiation rejected")
    }

    private fun scanFailed(callback: ScanCallback, attemptId: Long, reason: String) {
        checkThread()
        if (scanCallback !== callback) return
        stopScan() // forget before stopping: duplicate or late callbacks cannot fail a newer attempt
        Log.w(TAG, reason)
        emit { onScanFailed(attemptId) }
    }

    override fun stopScan() {
        checkThread()
        val source = scanner
        val callback = scanCallback
        scanner = null
        scanCallback = null
        if (source != null && callback != null) platform(Unit) { source.stopScan(callback) }
    }

    override fun startAdvertising(lowLatency: Boolean) {
        checkThread()
        stopAdvertising()
        if (closed) return
        val source = platform<BluetoothLeAdvertiser?>(null) { manager?.adapter?.bluetoothLeAdvertiser } ?: return
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                handler.post { if (advertiseCallback === this) Log.d(TAG, "Advertising") }
            }
            override fun onStartFailure(errorCode: Int) {
                handler.post {
                    if (advertiseCallback === this && errorCode != ADVERTISE_FAILED_ALREADY_STARTED) {
                        Log.w(TAG, "Advertise failed: $errorCode")
                    }
                }
            }
        }
        advertiser = source
        advertiseCallback = callback
        platform(Unit) {
            source.startAdvertising(AdvertiseSettings.Builder()
                .setAdvertiseMode(if (lowLatency) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY else AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(true).build(),
                AdvertiseData.Builder().addServiceUuid(ParcelUuid(EntercomGatt.SERVICE))
                    .setIncludeDeviceName(false).setIncludeTxPowerLevel(false).build(), callback)
        }
    }

    override fun stopAdvertising() {
        checkThread()
        val source = advertiser
        val callback = advertiseCallback
        advertiser = null
        advertiseCallback = null
        if (source != null && callback != null) platform(Unit) { source.stopAdvertising(callback) }
    }

    override fun connect(address: String) {
        checkThread()
        if (closed) return
        disconnect(address)
        val gatt = platform<BluetoothGatt?>(null) {
            manager?.adapter?.getRemoteDevice(address)?.connectGatt(context, false, clientCallback,
                BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler)
        }
        if (gatt == null) emit { onConnectFailed(address) } else clients[address] = Client(gatt)
    }

    override fun disconnect(address: String) {
        checkThread()
        val client = clients.remove(address) ?: return
        // Forget before calling the stack: callbacks from own teardown must never hit a replacement session.
        platform(Unit) { client.gatt.disconnect() }
        platform(Unit) { client.gatt.close() }
    }

    private fun client(gatt: BluetoothGatt, block: (String, Client) -> Unit) {
        checkThread()
        val entry = clients.entries.firstOrNull { it.value.gatt === gatt } ?: return
        if (!closed) block(entry.key, entry.value)
    }

    private fun characteristic(address: String, uuid: java.util.UUID): BluetoothGattCharacteristic? =
        clients[address]?.gatt?.getService(EntercomGatt.SERVICE)?.getCharacteristic(uuid)

    private fun tuneAndReport(address: String, client: Client, mtu: Int) {
        client.mtu = mtu
        platform(Unit) { client.gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH); Unit }
        platform(Unit) { client.gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK,
            BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED) }
        emit { onMtuChanged(address, mtu) }
    }

    override fun requestMtu(address: String, mtu: Int) {
        checkThread()
        val client = clients[address] ?: return
        if (!platform(false) { client.gatt.requestMtu(mtu) }) tuneAndReport(address, client, client.mtu)
    }

    override fun discoverServices(address: String) {
        checkThread()
        if (!platform(false) { clients[address]?.gatt?.discoverServices() == true }) emit { onServicesDiscovered(address, false) }
    }

    override fun readCtrl(address: String) {
        checkThread()
        if (!platform(false) {
            val c = characteristic(address, EntercomGatt.CTRL)
            c != null && clients[address]?.gatt?.readCharacteristic(c) == true
        }) emit { onCtrlRead(address, null, BluetoothGatt.GATT_FAILURE) }
    }

    override fun writeCtrl(address: String, value: ByteArray) {
        checkThread()
        val status = platform(BluetoothStatusCodes.ERROR_UNKNOWN) {
            val c = characteristic(address, EntercomGatt.CTRL)
            if (c == null) BluetoothStatusCodes.ERROR_UNKNOWN else clients[address]?.gatt?.writeCharacteristic(
                c, value.copyOf(), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ?: BluetoothStatusCodes.ERROR_UNKNOWN
        }
        if (status != BluetoothStatusCodes.SUCCESS) emit { onCtrlWritten(address, BluetoothGatt.GATT_FAILURE) }
    }

    override fun subscribe(address: String) {
        checkThread()
        val ok = platform(false) {
            val gatt = clients[address]?.gatt
            val c = characteristic(address, EntercomGatt.RX)
            val d = c?.getDescriptor(EntercomGatt.CCCD)
            gatt != null && c != null && d != null && gatt.setCharacteristicNotification(c, true) &&
                gatt.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        }
        if (!ok) emit { onSubscribed(address, false) }
    }

    override fun writeChunk(address: String, chunk: ByteArray): Int {
        checkThread()
        return mapStatus(platform(BluetoothStatusCodes.ERROR_UNKNOWN) {
            val c = characteristic(address, EntercomGatt.TX)
            if (c == null) BluetoothStatusCodes.ERROR_UNKNOWN else clients[address]?.gatt?.writeCharacteristic(
                c, chunk.copyOf(), BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ?: BluetoothStatusCodes.ERROR_UNKNOWN
        })
    }

    override fun readRssi(address: String) {
        checkThread()
        if (!platform(false) { clients[address]?.gatt?.readRemoteRssi() == true }) {
            emit { onRssi(address, BleRadio.RSSI_UNAVAILABLE, false) }
        }
    }

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = client(gatt) { address, client ->
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                clients.remove(address)
                platform(Unit) { gatt.close() }
                if (client.connected) emit { onDisconnected(address) } else emit { onConnectFailed(address) }
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !client.connected) {
                client.connected = true
                emit { onConnected(address) }
            }
        }
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = client(gatt) { address, client ->
            tuneAndReport(address, client, if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) mtu else client.mtu)
        }
        override fun onServiceChanged(gatt: BluetoothGatt) = client(gatt) { address, _ ->
            emit { onServicesInvalidated(address) }
        }
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = client(gatt) { address, _ ->
            val found = status == BluetoothGatt.GATT_SUCCESS && characteristic(address, EntercomGatt.TX) != null &&
                characteristic(address, EntercomGatt.CTRL) != null && characteristic(address, EntercomGatt.RX)?.getDescriptor(EntercomGatt.CCCD) != null
            emit { onServicesDiscovered(address, found) }
        }
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) = client(gatt) { address, _ ->
            if (characteristic.uuid == EntercomGatt.CTRL) emit { onCtrlRead(address, value.copyOf(), status) }
        }
        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = client(gatt) { address, _ ->
            when (characteristic.uuid) {
                EntercomGatt.CTRL -> emit { onCtrlWritten(address, status) }
                EntercomGatt.TX -> emit { onChunkWritten(address, if (status == BluetoothGatt.GATT_SUCCESS) BleRadio.STATUS_OK else BleRadio.STATUS_FAILED) }
            }
        }
        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = client(gatt) { address, _ ->
            if (descriptor.uuid == EntercomGatt.CCCD && descriptor.characteristic.uuid == EntercomGatt.RX) emit { onSubscribed(address, status == BluetoothGatt.GATT_SUCCESS) }
        }
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) = client(gatt) { address, _ ->
            if (characteristic.uuid == EntercomGatt.RX) emit { onNotification(address, value.copyOf()) }
        }
        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) = client(gatt) { address, _ ->
            emit { onRssi(address, rssi, status == BluetoothGatt.GATT_SUCCESS) }
        }
    }

    override fun publishService() {
        checkThread()
        removeService()
        if (closed) return
        val generation = serverGeneration
        val service = BluetoothGattService(EntercomGatt.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(BluetoothGattCharacteristic(EntercomGatt.TX,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE, BluetoothGattCharacteristic.PERMISSION_WRITE))
        rx = BluetoothGattCharacteristic(EntercomGatt.RX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
            addDescriptor(BluetoothGattDescriptor(EntercomGatt.CCCD,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        }.also { service.addCharacteristic(it) }
        service.addCharacteristic(BluetoothGattCharacteristic(EntercomGatt.CTRL,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE))
        server = platform<BluetoothGattServer?>(null) { manager?.openGattServer(context, serverCallback(generation)) }
        if (!platform(false) { server?.addService(service) == true }) {
            removeService()
            emit { onServicePublished(false) }
        }
    }

    override fun removeService() {
        checkThread()
        serverGeneration++
        val old = server
        server = null
        rx = null
        incoming.clear()
        cancelled.clear()
        subscribed.clear()
        readOffsets.clear()
        if (old != null) platform(Unit) { old.close() }
        // The power receiver stays registered so a subsequent STATE_ON can republish.
    }

    override fun disconnectCentral(address: String) {
        checkThread()
        val device = incoming.remove(address)
        cancelled += address
        subscribed.remove(address)
        readOffsets.keys.removeAll { it.first == address }
        if (device != null) platform(Unit) { server?.cancelConnection(device); Unit }
    }

    override fun respond(address: String, requestId: Int, status: Int, value: ByteArray?) {
        checkThread()
        val offset = readOffsets.remove(address to requestId) ?: 0
        val device = incoming[address] ?: return
        platform(Unit) { server?.sendResponse(device, requestId, status, if (status == BluetoothGatt.GATT_SUCCESS) offset else 0, value?.copyOf()); Unit }
    }

    override fun notifyChunk(address: String, chunk: ByteArray): Int {
        checkThread()
        val device = incoming[address] ?: return BleRadio.STATUS_FAILED
        val c = rx ?: return BleRadio.STATUS_FAILED
        if (address !in subscribed) return BleRadio.STATUS_FAILED
        return mapStatus(platform(BluetoothStatusCodes.ERROR_UNKNOWN) {
            server?.notifyCharacteristicChanged(device, c, false, chunk.copyOf()) ?: BluetoothStatusCodes.ERROR_UNKNOWN
        })
    }

    private fun serverCallback(generation: Long) = object : BluetoothGattServerCallback() {
        private fun post(block: () -> Unit) {
            handler.post { if (!closed && generation == serverGeneration && server != null) { checkThread(); platform(Unit, block) } }
        }
        private fun active(device: BluetoothDevice, block: (String) -> Unit) {
            val address = device.address
            if (address !in cancelled && incoming.containsKey(address)) block(address)
        }
        private fun answer(device: BluetoothDevice, id: Int, status: Int, offset: Int = 0, value: ByteArray? = null) {
            server?.sendResponse(device, id, status, offset, value)
        }
        override fun onServiceAdded(status: Int, service: BluetoothGattService) = post {
            if (service.uuid == EntercomGatt.SERVICE) emit { onServicePublished(status == BluetoothGatt.GATT_SUCCESS) }
        }
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = post {
            val address = device.address
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                cancelled.remove(address)
                incoming[address] = device
                emit { onCentralConnected(address) }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val known = incoming.remove(address) != null
                subscribed.remove(address)
                readOffsets.keys.removeAll { it.first == address }
                if (known && address !in cancelled) emit { onCentralDisconnected(address) }
            }
        }
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = post {
            active(device) { emit { onCentralMtu(it, mtu) } }
        }
        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) = post {
            active(device) { address ->
                if (characteristic.uuid != EntercomGatt.CTRL) answer(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED)
                else {
                    readOffsets[address to requestId] = offset
                    emit { onCtrlReadRequest(address, requestId, offset) }
                }
            }
        }
        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val owned = value.copyOf()
            post {
                active(device) { address ->
                    val error = when {
                        preparedWrite -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                        offset != 0 -> BluetoothGatt.GATT_INVALID_OFFSET
                        characteristic.uuid != EntercomGatt.CTRL && characteristic.uuid != EntercomGatt.TX -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                        else -> BluetoothGatt.GATT_SUCCESS
                    }
                    if (error != BluetoothGatt.GATT_SUCCESS) {
                        if (responseNeeded) answer(device, requestId, error)
                    } else if (characteristic.uuid == EntercomGatt.CTRL) emit { onCtrlWriteRequest(address, requestId, owned, responseNeeded) }
                    else emit { onTxWrite(address, requestId, owned, responseNeeded) }
                }
            }
        }
        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val owned = value.copyOf()
            post {
                active(device) { address ->
                    val error = when {
                        preparedWrite -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                        offset != 0 -> BluetoothGatt.GATT_INVALID_OFFSET
                        descriptor.uuid != EntercomGatt.CCCD || descriptor.characteristic.uuid != EntercomGatt.RX -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                        owned.size != 2 -> BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH
                        !owned.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) &&
                            !owned.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                        else -> BluetoothGatt.GATT_SUCCESS
                    }
                    if (error != BluetoothGatt.GATT_SUCCESS) {
                        if (responseNeeded) answer(device, requestId, error)
                    } else {
                        val enabled = owned.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        if (enabled) subscribed += address else subscribed.remove(address)
                        emit { onCccdWrite(address, requestId, enabled, responseNeeded) }
                    }
                }
            }
        }
        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) = post {
            active(device) { address ->
                val value = if (address in subscribed) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                when {
                    descriptor.uuid != EntercomGatt.CCCD || descriptor.characteristic.uuid != EntercomGatt.RX -> answer(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED)
                    offset !in 0..value.size -> answer(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET)
                    else -> answer(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
                }
            }
        }
        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) = post {
            active(device) { answer(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED) }
        }
        override fun onNotificationSent(device: BluetoothDevice, status: Int) = post {
            active(device) { address ->
                if (address in subscribed) emit { onNotificationSent(address, if (status == BluetoothGatt.GATT_SUCCESS) BleRadio.STATUS_OK else BleRadio.STATUS_FAILED) }
            }
        }
    }

    override fun close() {
        checkThread()
        if (closed) return
        closed = true
        stopScan()
        stopAdvertising()
        clients.keys.toList().forEach(::disconnect)
        removeService()
        if (receiverRegistered) {
            receiverRegistered = false
            platform(Unit) { context.unregisterReceiver(powerReceiver) }
        }
        listener = null
    }

    private fun mapStatus(status: Int): Int = when (status) {
        BluetoothStatusCodes.SUCCESS -> BleRadio.STATUS_OK
        BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> BleRadio.STATUS_BUSY
        else -> BleRadio.STATUS_FAILED
    }

    private companion object { const val TAG = "Entercom.ble" }
}
