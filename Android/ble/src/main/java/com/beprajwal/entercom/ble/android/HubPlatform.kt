package com.beprajwal.entercom.ble.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.ParcelUuid
import com.beprajwal.entercom.ble.AdvertisementPlan
import com.beprajwal.entercom.ble.BleRadio
import java.util.UUID

/** Small physical boundary so host tests exercise the actual hub with controlled platform completions. */
internal interface HubPlatform {
    val isPoweredOn: Boolean
    fun registerPower(handler: Handler, changed: (Boolean) -> Unit)
    fun unregisterPower()
    fun openServer(callback: BluetoothGattServerCallback): HubServer?
    fun advertise(plan: AdvertisementPlan, lowLatency: Boolean, callback: AdvertiseCallback): Boolean
    fun stopAdvertising(callback: AdvertiseCallback)
    fun scan(services: Set<UUID>, lowPower: Boolean, callback: ScanCallback): Boolean
    fun stopScan(callback: ScanCallback)
}
internal interface HubServer {
    fun add(service: BluetoothGattService): Boolean
    fun remove(service: BluetoothGattService)
    fun respond(address: String, id: Int, status: Int, offset: Int, value: ByteArray?)
    fun notify(address: String, characteristic: BluetoothGattCharacteristic, value: ByteArray): Int
    fun cancel(address: String)
    fun close()
}

/** Activity permission checks precede acquisition; the hub catches revocation at every platform call. */
@SuppressLint("MissingPermission")
internal class AndroidHubPlatform(private val context: Context) : HubPlatform {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var receiver: BroadcastReceiver? = null
    private var scanner: BluetoothLeScanner? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    override val isPoweredOn: Boolean get() = manager?.adapter?.isEnabled == true
    override fun registerPower(handler: Handler, changed: (Boolean) -> Unit) {
        if (receiver != null) return
        val owned = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> changed(true)
                    BluetoothAdapter.STATE_OFF -> changed(false)
                }
            }
        }
        // Bluetooth's privileged sender may not have the system UID; this action is system protected.
        context.registerReceiver(owned, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), null, handler, Context.RECEIVER_EXPORTED)
        receiver = owned
    }
    override fun unregisterPower() { receiver?.let { receiver = null; context.unregisterReceiver(it) } }
    override fun openServer(callback: BluetoothGattServerCallback): HubServer? {
        val server = manager?.openGattServer(context, callback) ?: return null
        return object : HubServer {
            private fun device(address: String) = requireNotNull(manager.adapter).getRemoteDevice(address)
            override fun add(service: BluetoothGattService) = server.addService(service)
            override fun remove(service: BluetoothGattService) { server.removeService(service) }
            override fun respond(address: String, id: Int, status: Int, offset: Int, value: ByteArray?) {
                server.sendResponse(device(address), id, status, offset, value)
            }
            override fun notify(address: String, characteristic: BluetoothGattCharacteristic, value: ByteArray): Int =
                when (server.notifyCharacteristicChanged(device(address), characteristic, false, value)) {
                    BluetoothStatusCodes.SUCCESS -> BleRadio.STATUS_OK
                    else -> BleRadio.STATUS_FAILED
                }
            override fun cancel(address: String) = server.cancelConnection(device(address))
            override fun close() = server.close()
        }
    }
    override fun advertise(plan: AdvertisementPlan, lowLatency: Boolean, callback: AdvertiseCallback): Boolean {
        val source = manager?.adapter?.bluetoothLeAdvertiser ?: return false
        advertiser = source
        fun data(uuid: UUID?) = AdvertiseData.Builder().apply { uuid?.let { addServiceUuid(ParcelUuid(it)) } }
            .setIncludeDeviceName(false).setIncludeTxPowerLevel(false).build()
        source.startAdvertising(AdvertiseSettings.Builder()
            .setAdvertiseMode(if (lowLatency) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY else AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(true).build(),
            data(plan.primaryService), data(plan.scanResponseService), callback)
        return true
    }
    override fun stopAdvertising(callback: AdvertiseCallback) { advertiser?.stopAdvertising(callback); advertiser = null }
    override fun scan(services: Set<UUID>, lowPower: Boolean, callback: ScanCallback): Boolean {
        val source = manager?.adapter?.bluetoothLeScanner ?: return false
        scanner = source
        source.startScan(services.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() },
            ScanSettings.Builder().setScanMode(if (lowPower) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_BALANCED).build(), callback)
        return true
    }
    override fun stopScan(callback: ScanCallback) { scanner?.stopScan(callback); scanner = null }
}
