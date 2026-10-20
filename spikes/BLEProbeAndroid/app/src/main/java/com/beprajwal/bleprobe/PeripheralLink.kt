package com.beprajwal.bleprobe

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Events emitted by both links. Delivered on a binder thread; the receiver re-posts them. */
sealed interface LinkEvent {
    data object Ready : LinkEvent
    data class Connected(val peer: String, val mtu: Int) : LinkEvent
    data class RunConfigReceived(val config: RunConfig) : LinkEvent
    class ChunkReceived(val data: ByteArray, val receivedAtNanos: Long) : LinkEvent
    data class Disconnected(val reason: String) : LinkEvent
    data class Info(val message: String) : LinkEvent
    data class Failed(val reason: String) : LinkEvent
}

/** Max ATT value per write/notify for a negotiated ATT MTU (same meaning as iOS maximumWriteValueLength). */
fun payloadFor(attMtu: Int): Int = minOf(attMtu - 3, 512)

/**
 * Peripheral role: GATT server hosting TX/RX/CTRL plus a connectable
 * advertisement carrying only the service UUID. Receives TX writes, can also
 * send on RX via notifications, paced one-in-flight on onNotificationSent.
 */
@SuppressLint("MissingPermission") // permissions are checked by MainActivity before a role starts
class PeripheralLink(private val context: Context, private val events: (LinkEvent) -> Unit) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private lateinit var rx: BluetoothGattCharacteristic

    @Volatile private var subscriber: BluetoothDevice? = null
    private val attMtuByDevice = HashMap<String, Int>()
    private val notifySlot = Semaphore(1)
    @Volatile private var advertising = false
    @Volatile private var stopped = false

    fun start() {
        val adapter = manager.adapter
        if (adapter == null || !adapter.isEnabled) {
            events(LinkEvent.Failed("Bluetooth is off"))
            return
        }
        val tx = BluetoothGattCharacteristic(
            Gatt.TX,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        rx = BluetoothGattCharacteristic(Gatt.RX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
            addDescriptor(
                BluetoothGattDescriptor(
                    Gatt.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
        }
        val ctrl = BluetoothGattCharacteristic(
            Gatt.CTRL,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val service = BluetoothGattService(Gatt.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(tx)
            addCharacteristic(rx)
            addCharacteristic(ctrl)
        }
        server = manager.openGattServer(context, callback)
        if (server == null) {
            events(LinkEvent.Failed("openGattServer returned null"))
            return
        }
        server?.addService(service) // advertising starts in onServiceAdded
    }

    fun stop() {
        stopped = true
        stopAdvertising()
        server?.close()
        server = null
        subscriber = null
    }

    /**
     * Sends one chunk on RX to the subscribed central. Blocks until the stack
     * accepts it (one notification in flight, released by onNotificationSent).
     * Returns false if no central is subscribed or the stack stays busy for 10 s.
     */
    fun notifyChunk(data: ByteArray): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val device = subscriber ?: return false
            val srv = server ?: return false
            notifySlot.tryAcquire(500, TimeUnit.MILLISECONDS) // previous notification's onNotificationSent
            val rc = srv.notifyCharacteristicChanged(device, rx, false, data)
            if (rc == BluetoothStatusCodes.SUCCESS) return true
            releaseSlot()
            Thread.sleep(2)
        }
        return false
    }

    private fun releaseSlot() {
        if (notifySlot.availablePermits() == 0) notifySlot.release()
    }

    private fun startAdvertising() {
        if (stopped || advertising) return
        val advertiser = manager.adapter?.bluetoothLeAdvertiser ?: run {
            events(LinkEvent.Failed("no LE advertiser (Bluetooth off?)"))
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // Flags (3) + 128-bit service UUID (18) = 21 of 31 bytes. No device name.
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(Gatt.SERVICE))
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()
        advertiser.startAdvertising(settings, data, advertiseCallback)
    }

    private fun stopAdvertising() {
        if (!advertising) return
        advertising = false
        manager.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        private var announced = false
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            if (!announced) {
                announced = true
                events(LinkEvent.Ready)
            } else {
                events(LinkEvent.Info("advertising again"))
            }
        }

        override fun onStartFailure(errorCode: Int) {
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                advertising = true
                return
            }
            events(LinkEvent.Failed("advertise failed: code $errorCode"))
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                events(LinkEvent.Failed("addService failed: status $status"))
                return
            }
            startAdvertising()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                events(LinkEvent.Info("central ${device.address} link up (status $status)"))
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                synchronized(attMtuByDevice) { attMtuByDevice.remove(device.address) }
                if (subscriber?.address == device.address) {
                    subscriber = null
                    releaseSlot()
                    events(LinkEvent.Disconnected("central disconnected (status $status)"))
                }
                // A legacy connectable advertisement stops once a central
                // connects; restart it so the walk-back test can reconnect.
                advertising = false
                manager.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
                startAdvertising()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            synchronized(attMtuByDevice) { attMtuByDevice[device.address] = mtu }
            events(LinkEvent.Info("ATT MTU $mtu from ${device.address}"))
        }

        override fun onPhyUpdate(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            events(LinkEvent.Info("PHY tx=${phyName(txPhy)} rx=${phyName(rxPhy)}"))
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            val now = SystemClock.elapsedRealtimeNanos()
            when (characteristic.uuid) {
                Gatt.TX -> {
                    events(LinkEvent.ChunkReceived(value.copyOf(), now))
                    if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                Gatt.CTRL -> {
                    val config = RunConfig.decode(value)
                    if (config != null) {
                        events(LinkEvent.RunConfigReceived(config))
                        if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                    } else if (responseNeeded) {
                        server?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null)
                    }
                }
                else -> if (responseNeeded) {
                    server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (descriptor.uuid != Gatt.CCCD) {
                if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                return
            }
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            val enabled = value.isNotEmpty() && (value[0].toInt() and 0x01) != 0
            if (enabled) {
                subscriber = device
                releaseSlot()
                val mtu = synchronized(attMtuByDevice) { attMtuByDevice[device.address] } ?: 23
                events(LinkEvent.Connected(device.address, payloadFor(mtu)))
            } else if (subscriber?.address == device.address) {
                subscriber = null
                events(LinkEvent.Disconnected("central unsubscribed"))
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor,
        ) {
            val value = if (subscriber?.address == device.address) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            }
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            releaseSlot()
        }
    }
}

fun phyName(phy: Int): String = when (phy) {
    1 -> "1M"
    2 -> "2M"
    3 -> "Coded"
    else -> "?$phy"
}
