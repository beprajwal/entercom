package com.beprajwal.bleprobe

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Central role: scan by service UUID, connect, request MTU 517, request
 * CONNECTION_PRIORITY_HIGH (and 2M PHY), discover, subscribe to RX. Sends on
 * TX with write-without-response, one write in flight, paced on
 * onCharacteristicWrite. Mirrors BLEKit's CentralLink, including resuming the
 * scan on every disconnect (the walk-apart/walk-back test needs it).
 */
@SuppressLint("MissingPermission") // permissions are checked by MainActivity before a role starts
class CentralLink(private val context: Context, private val events: (LinkEvent) -> Unit) {
    private val manager = context.getSystemService(BluetoothManager::class.java)

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var tx: BluetoothGattCharacteristic? = null
    @Volatile private var ctrl: BluetoothGattCharacteristic? = null
    @Volatile private var ready = false
    @Volatile private var connecting = false
    @Volatile private var stopped = false
    @Volatile var attMtu = 23; private set
    @Volatile var rssi: Int? = null; private set
    @Volatile var phy = "1M"; private set

    private val writeSlot = Semaphore(1)
    private val ctrlDone = Semaphore(0)
    @Volatile private var ctrlStatus = -1

    companion object { @Volatile var DEBUG_UNFILTERED = false }

    fun start() {
        val adapter = manager.adapter
        if (adapter == null || !adapter.isEnabled) {
            events(LinkEvent.Failed("Bluetooth is off"))
            return
        }
        startScanning()
        events(LinkEvent.Ready)
    }

    fun stop() {
        stopped = true
        stopScanning()
        gatt?.disconnect()
        gatt?.close()
        reset()
    }

    fun readRssi() {
        if (ready) gatt?.readRemoteRssi()
    }

    /**
     * Writes the RunConfig to CTRL with response and waits for the ATT
     * response (the iOS/Mac senders sleep 150 ms instead). Returns success.
     */
    fun writeConfig(config: RunConfig): Boolean {
        val g = gatt ?: return false
        val c = ctrl ?: return false
        ctrlDone.drainPermits()
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (true) {
            val rc = g.writeCharacteristic(c, config.encoded(), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            if (rc == BluetoothStatusCodes.SUCCESS) break
            if (SystemClock.elapsedRealtime() > deadline || !ready) return false
            Thread.sleep(10)
        }
        if (!ctrlDone.tryAcquire(3, TimeUnit.SECONDS)) return false
        return ctrlStatus == BluetoothGatt.GATT_SUCCESS
    }

    /**
     * Writes one chunk to TX without response. Blocks until the stack takes it.
     * Returns false if the link is down or the stack stays busy for 10 s.
     */
    fun writeChunk(data: ByteArray): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!ready) return false
            val g = gatt ?: return false
            val c = tx ?: return false
            writeSlot.tryAcquire(500, TimeUnit.MILLISECONDS) // previous write's onCharacteristicWrite
            val rc = g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            if (rc == BluetoothStatusCodes.SUCCESS) return true
            releaseSlot() // busy (another GATT op in flight): back off and retry
            Thread.sleep(2)
        }
        return false
    }

    private fun releaseSlot() {
        if (writeSlot.availablePermits() == 0) writeSlot.release()
    }

    private fun startScanning() {
        if (stopped) return
        val scanner = manager.adapter?.bluetoothLeScanner ?: run {
            events(LinkEvent.Failed("no LE scanner (Bluetooth off?)"))
            return
        }
        val filters = if (DEBUG_UNFILTERED) emptyList() else listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Gatt.SERVICE)).build())
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        scanner.startScan(filters, settings, scanCallback)
    }

    private fun stopScanning() {
        manager.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
    }

    private fun reset() {
        ready = false
        connecting = false
        gatt = null
        tx = null
        ctrl = null
        rssi = null
        releaseSlot()
        ctrlStatus = -1
        ctrlDone.release() // wake a writeConfig waiting on a link that just died
    }

    private fun dropAndRescan(g: BluetoothGatt, reason: String) {
        g.disconnect()
        g.close()
        reset()
        events(LinkEvent.Disconnected(reason))
        startScanning()
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (DEBUG_UNFILTERED) {
                val rec = result.scanRecord
                android.util.Log.d(Probe.TAG, "scan ${result.device.address} rssi=${result.rssi} uuids=${rec?.serviceUuids} name=${rec?.deviceName} raw=${rec?.bytes?.joinToString("") { "%02x".format(it) }}")
                if (rec?.serviceUuids?.contains(ParcelUuid(Gatt.SERVICE)) != true) return
            }
            if (connecting || stopped) return
            connecting = true
            stopScanning()
            rssi = result.rssi
            events(LinkEvent.Info("found ${result.device.address} rssi ${result.rssi}, connecting"))
            gatt = result.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            events(LinkEvent.Failed("scan failed: code $errorCode"))
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                events(LinkEvent.Info("link up, requesting MTU 517"))
                if (!g.requestMtu(517)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                reset()
                events(LinkEvent.Disconnected("peripheral disconnected (status $status)"))
                startScanning()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            attMtu = mtu
            events(LinkEvent.Info("ATT MTU $mtu (status $status)"))
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
            if (!g.discoverServices()) dropAndRescan(g, "discoverServices refused")
        }

        override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            phy = "tx ${phyName(txPhy)} / rx ${phyName(rxPhy)}"
            events(LinkEvent.Info("PHY $phy (status $status)"))
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(Gatt.SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || service == null) {
                dropAndRescan(g, "service discovery failed (status $status)")
                return
            }
            val txC = service.getCharacteristic(Gatt.TX)
            val rxC = service.getCharacteristic(Gatt.RX)
            val ctrlC = service.getCharacteristic(Gatt.CTRL)
            val cccd = rxC?.getDescriptor(Gatt.CCCD)
            if (txC == null || rxC == null || ctrlC == null || cccd == null) {
                dropAndRescan(g, "characteristic discovery failed: tx/rx/ctrl/cccd missing")
                return
            }
            tx = txC
            ctrl = ctrlC
            g.setCharacteristicNotification(rxC, true)
            val rc = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            if (rc != BluetoothStatusCodes.SUCCESS) dropAndRescan(g, "notify setup failed (rc $rc)")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != Gatt.CCCD) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                dropAndRescan(g, "notify setup failed (status $status)")
                return
            }
            ready = true
            releaseSlot()
            events(LinkEvent.Connected(g.device.address, payloadFor(attMtu)))
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid != Gatt.RX) return
            events(LinkEvent.ChunkReceived(value, SystemClock.elapsedRealtimeNanos()))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            when (characteristic.uuid) {
                Gatt.TX -> releaseSlot()
                Gatt.CTRL -> {
                    ctrlStatus = status
                    ctrlDone.release()
                }
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this@CentralLink.rssi = rssi
        }
    }
}
