package com.beprajwal.entercom.ble.android

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanRecord
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.robolectric.util.ReflectionHelpers
import android.content.Context
import android.os.Handler
import android.os.Looper
import org.robolectric.RuntimeEnvironment
import com.beprajwal.entercom.ble.AdvertisementPlan
import com.beprajwal.entercom.ble.BleRadio
import com.beprajwal.entercom.ble.BleServiceOwner
import com.beprajwal.entercom.ble.EntercomGatt
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AndroidBleHubTest {
    private class Server : HubServer {
        val added = mutableListOf<BluetoothGattService>()
        val removed = mutableListOf<BluetoothGattService>()
        val notified = mutableListOf<Pair<String, UUID>>()
        val cancelled = mutableListOf<String>()
        var closes = 0
        override fun add(service: BluetoothGattService): Boolean { added += service; return true }
        override fun remove(service: BluetoothGattService) { removed += service }
        override fun respond(address: String, id: Int, status: Int, offset: Int, value: ByteArray?) = Unit
        override fun notify(address: String, characteristic: android.bluetooth.BluetoothGattCharacteristic, value: ByteArray): Int {
            notified += address to characteristic.service.uuid; return BleRadio.STATUS_OK
        }
        override fun cancel(address: String) { cancelled += address }
        override fun close() { closes++ }
    }
    private class Platform : HubPlatform {
        override var isPoweredOn = true
        val servers = mutableListOf<Server>()
        val callbacks = mutableListOf<BluetoothGattServerCallback>()
        val advertisements = mutableListOf<Pair<AdvertisementPlan, AdvertiseCallback>>()
        val scanCallbacks = mutableListOf<ScanCallback>()
        val scanFilters = mutableListOf<Set<UUID>>()
        val scanModes = mutableListOf<Boolean>()
        var scanAccepted = true
        var scanStarts = 0
        var scanStops = 0
        var unregisters = 0
        var advertiseStops = 0
        var power: ((Boolean) -> Unit)? = null
        override fun registerPower(handler: Handler, changed: (Boolean) -> Unit) { power = changed }
        override fun unregisterPower() { unregisters++ }
        override fun openServer(callback: BluetoothGattServerCallback): HubServer {
            callbacks += callback
            return Server().also { servers += it }
        }
        override fun advertise(plan: AdvertisementPlan, lowLatency: Boolean, callback: AdvertiseCallback): Boolean {
            advertisements += plan to callback; return true
        }
        override fun stopAdvertising(callback: AdvertiseCallback) { advertiseStops++ }
        override fun scan(services: Set<UUID>, lowPower: Boolean, callback: ScanCallback): Boolean {
            scanStarts++; scanCallbacks += callback; scanFilters += services; scanModes += lowPower; return scanAccepted
        }
        override fun stopScan(callback: ScanCallback) { scanStops++ }
    }
    private class Listener : HubEndpointListener {
        val events = mutableListOf<String>()
        override fun onPublished(ok: Boolean) { events += "published $ok" }
        override fun onNotificationSent(address: String, status: Int) { events += "sent $address $status" }
        override fun onPowerChanged(on: Boolean) { events += "power $on" }
        override fun onAdvertisingFailed(error: Int) { events += "advertise $error" }
        override fun onScanFailed(attemptId: Long) { events += "scan $attemptId" }
        override fun onScanResult(address: String, rssi: Int) { events += "found $address" }
        override fun onRead(address: String, requestId: Int, offset: Int) { events += "read $requestId" }
        override fun onWrite(address: String, requestId: Int, characteristic: UUID, value: ByteArray, responseNeeded: Boolean) { events += "write $requestId ${value.single()}" }
        override fun onSubscription(address: String, requestId: Int, enabled: Boolean, responseNeeded: Boolean) { events += "subscription $requestId $enabled" }
    }
    private val context = RuntimeEnvironment.getApplication() as Context
    private val platform = Platform()
    private val hub = AndroidBleHub(context, Handler(Looper.getMainLooper()), platform)
    private val loopListener = Listener()
    private val pairingListener = Listener()
    private val loop = hub.acquire(BleServiceOwner.LOOP, HubServiceDefinition.LOOP, loopListener)
    private val pairDefinition = HubServiceDefinition(UUID.fromString("E5C0DE02-0101-4B45-9E10-EA75C0DE0002"),
        UUID.fromString("E5C0DE02-0103-4B45-9E10-EA75C0DE0002"), UUID.fromString("E5C0DE02-0104-4B45-9E10-EA75C0DE0002"),
        UUID.fromString("E5C0DE02-0102-4B45-9E10-EA75C0DE0002"), false)
    private fun drain() = shadowOf(Looper.getMainLooper()).idle()
    private fun added(index: Int = platform.servers.last().added.lastIndex) {
        platform.callbacks.last().onServiceAdded(BluetoothGatt.GATT_SUCCESS, platform.servers.last().added[index]); drain()
    }

    @Test fun onePhysicalServerSerializesAddsAndOnlyRetiringServiceIsRemoved() {
        val pair = hub.acquire(BleServiceOwner.PAIRING, pairDefinition, pairingListener)
        loop.publish(); pair.publish(); drain()
        assertEquals(1, platform.servers.size)
        assertEquals(1, platform.servers.single().added.size)
        added(0)
        assertEquals(2, platform.servers.single().added.size)
        added(1)
        loop.advertise(true); pair.advertise(true); drain()
        assertEquals(AdvertisementPlan(EntercomGatt.SERVICE, pairDefinition.service), platform.advertisements.last().first)
        pair.close(); drain()
        assertEquals(listOf(pairDefinition.service), platform.servers.single().removed.map { it.uuid })
        assertEquals(0, platform.servers.single().closes)
        loop.close(); drain()
        assertEquals(1, platform.servers.single().closes)
        assertEquals(1, platform.unregisters)
    }

    @Test fun removedPublicationCallbackDoesNotReviveAdvertisingAndReceiverSurvivesUnpublish() {
        loop.publish(); drain()
        val old = platform.servers.single().added.single()
        loop.advertise(true); loop.unpublish(); drain()
        platform.callbacks.single().onServiceAdded(BluetoothGatt.GATT_SUCCESS, old); drain()
        assertTrue(platform.advertisements.isEmpty())
        assertEquals(0, platform.unregisters)
        assertEquals(1, platform.servers.single().closes)
        loop.close(); drain()
        assertEquals(1, platform.unregisters)
    }

    @Test fun powerCycleRejectsOldServerCallbacksAndRepublishesUsingExistingLease() {
        loop.publish(); drain(); added()
        val callback = platform.callbacks.single()
        val old = platform.servers.single().added.single()
        platform.power!!(false); drain()
        assertEquals(listOf("published true", "power false"), loopListener.events)
        assertEquals(0, platform.unregisters)
        platform.power!!(true); drain()
        callback.onServiceAdded(BluetoothGatt.GATT_SUCCESS, old); drain()
        assertEquals(2, platform.servers.size)
        added()
        assertEquals(listOf("published true", "power false", "power true", "published true"), loopListener.events)
        loop.close(); drain()
    }

    @Test fun oversizedPairingAdvertisementFallsBackToLoopAndReportsUnavailability() {
        val pair = hub.acquire(BleServiceOwner.PAIRING, pairDefinition, pairingListener)
        loop.publish(); pair.publish(); drain(); added(0); added(1)
        loop.advertise(true); pair.advertise(true); drain()
        platform.advertisements.last().second.onStartFailure(AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE); drain()
        assertEquals(listOf("published true", "advertise 1"), pairingListener.events)
        assertEquals(AdvertisementPlan(EntercomGatt.SERVICE, null), platform.advertisements.last().first)
        pair.close(); loop.close(); drain()
    }

    @Test fun pairingAdvertisingFailuresAreEndpointScoped() {
        val pair = hub.acquire(BleServiceOwner.PAIRING, pairDefinition, pairingListener)
        loop.publish(); pair.publish(); drain(); added(0); added(1)
        loop.advertise(true); pair.advertise(true); drain()
        platform.advertisements.last().second.onStartFailure(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR); drain()
        assertEquals(listOf("published true", "advertise 4"), pairingListener.events)
        assertEquals(listOf("published true"), loopListener.events)
        pair.close(); loop.close(); drain()
    }

    @Test fun queuedAdditionCannotPublishAfterOffThreadUnpublishIntent() {
        loop.publish(); loop.advertise(true); drain()
        platform.callbacks.single().onServiceAdded(0, platform.servers.single().added.single())
        Thread { loop.unpublish() }.apply { start(); join() }
        drain()
        assertTrue(loopListener.events.isEmpty())
        assertTrue(platform.advertisements.isEmpty())
        loop.close(); drain()
    }

    @Test fun retiringPendingAdditionDrainsBeforeOtherOwnersAddition() {
        val pair = hub.acquire(BleServiceOwner.PAIRING, pairDefinition, pairingListener)
        loop.publish(); pair.publish(); drain()
        loop.close(); drain()
        assertEquals(1, platform.servers.single().added.size)
        added(0)
        assertEquals(2, platform.servers.single().added.size)
        added(1)
        assertTrue(loopListener.events.isEmpty())
        assertEquals(listOf("published true"), pairingListener.events)
        assertEquals(listOf(EntercomGatt.SERVICE), platform.servers.single().removed.map { it.uuid })
        pair.close(); drain()
    }

    @Test fun sharedScanBudgetRetriesLatestFiltersAndRejectsOldFailure() {
        val pair = hub.acquire(BleServiceOwner.PAIRING, pairDefinition, pairingListener)
        loop.startScan(false, 1)
        pair.startScan(true, 2)
        loop.stopScan()
        loop.startScan(false, 3)
        assertEquals(4, platform.scanStarts)
        loop.startScan(true, 4)
        assertEquals(4, platform.scanStarts)
        assertEquals(setOf(EntercomGatt.SERVICE, pairDefinition.service), platform.scanFilters.last())
        shadowOf(Looper.getMainLooper()).idleFor(30, TimeUnit.SECONDS)
        assertEquals(5, platform.scanStarts)
        assertTrue(platform.scanModes.last())
        platform.scanCallbacks.first().onScanFailed(3); drain()
        assertTrue(loopListener.events.isEmpty())
        platform.scanCallbacks.last().onScanFailed(3); drain()
        assertEquals(listOf("scan 4"), loopListener.events)
        assertEquals(listOf("scan 2"), pairingListener.events)
        platform.scanAccepted = false
        loop.startScan(false, 5); drain()
        assertEquals(listOf("scan 4", "scan 5"), loopListener.events)
        loop.stopScan(); pair.stopScan()
        platform.scanCallbacks.last().onScanFailed(3); drain()
        assertEquals(2, loopListener.events.size)
        pair.close(); loop.close(); drain()
    }

    @Suppress("DEPRECATION") // Synthetic platform records, not camera/radio hardware evidence.
    @Test fun deferredPairingFilterDoesNotReceivePhysicalLoopScanResults() {
        val pair = hub.acquire(BleServiceOwner.PAIRING, pairDefinition, pairingListener)
        loop.startScan(false, 1); loop.startScan(true, 2); loop.startScan(false, 3); loop.startScan(true, 4)
        pair.startScan(false, 5)
        assertEquals(4, platform.scanStarts)
        assertEquals(setOf(EntercomGatt.SERVICE), platform.scanFilters.last())
        val device = context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice("02:00:00:00:00:04")
        fun record(vararg uuids: UUID): ScanRecord {
            val bytes = byteArrayOf((1 + 16 * uuids.size).toByte(), 7) + uuids.flatMap { uuid ->
                ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putLong(uuid.leastSignificantBits).putLong(uuid.mostSignificantBits).array().toList()
            }.toByteArray()
            return ReflectionHelpers.callStaticMethod(ScanRecord::class.java, "parseFromBytes", ReflectionHelpers.ClassParameter.from(ByteArray::class.java, bytes))
        }
        val callback = platform.scanCallbacks.last()
        callback.onScanResult(0, ScanResult(device, record(EntercomGatt.SERVICE), -60, 0)); drain()
        assertEquals(listOf("found ${device.address}"), loopListener.events)
        assertTrue(pairingListener.events.isEmpty())
        callback.onScanResult(0, ScanResult(device, null, -60, 1)); drain()
        assertEquals(2, loopListener.events.size)
        assertTrue(pairingListener.events.isEmpty())
        callback.onScanResult(0, ScanResult(device, record(EntercomGatt.SERVICE, pairDefinition.service), -60, 2)); drain()
        assertEquals(3, loopListener.events.size)
        assertEquals(listOf("found ${device.address}"), pairingListener.events)
        pair.close(); loop.close(); drain()
    }

    @Suppress("DEPRECATION") // Public legacy constructor supplies a real platform result without a fabricated scan record.
    @Test fun scanResultsAlreadyQueuedForEndpointAreDiscardedAfterRequestReplacement() {
        val pending = mutableListOf<() -> Unit>()
        var delivered = 0
        lateinit var peer: AndroidBleHub.Endpoint
        peer = hub.acquire(BleServiceOwner.PAIRING, pairDefinition, object : HubEndpointListener {
            override fun onScanResult(address: String, rssi: Int) {
                val valid = peer.scanDeliveryGuard()
                pending += { if (valid()) delivered++ }
            }
        })
        val device = context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice("02:00:00:00:00:03")
        peer.startScan(false, 1)
        platform.scanCallbacks.last().onScanResult(0, ScanResult(device, null, -60, 0)); drain()
        peer.stopScan(); peer.startScan(false, 2)
        pending.removeAt(0).invoke()
        assertEquals(0, delivered)
        platform.scanCallbacks.last().onScanResult(0, ScanResult(device, null, -60, 1)); drain()
        pending.removeAt(0).invoke()
        assertEquals(1, delivered)
        peer.close(); loop.close(); drain()
    }

    @Test fun reusedCharacteristicAndDescriptorUuidsKeepServiceRoutingAndAuthorizationSeparate() {
        val definition = pairDefinition.copy(tx = EntercomGatt.TX, rx = EntercomGatt.RX, control = EntercomGatt.CTRL)
        val pair = hub.acquire(BleServiceOwner.PAIRING, definition, pairingListener)
        loop.publish(); pair.publish(); drain(); added(0); added(1)
        val server = platform.servers.single()
        val callback = platform.callbacks.single()
        val device = context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice("02:00:00:00:00:02")
        callback.onConnectionStateChange(device, 0, BluetoothProfile.STATE_CONNECTED); drain()
        val loopService = server.added[0]
        val pairService = server.added[1]
        callback.onCharacteristicReadRequest(device, 10, 0, pairService.getCharacteristic(EntercomGatt.CTRL))
        callback.onCharacteristicWriteRequest(device, 11, loopService.getCharacteristic(EntercomGatt.CTRL), false, true, 0, byteArrayOf(7))
        callback.onDescriptorWriteRequest(device, 12, loopService.getCharacteristic(EntercomGatt.RX).descriptors.single(), false, true, 0, byteArrayOf(1, 0))
        callback.onDescriptorWriteRequest(device, 13, pairService.getCharacteristic(EntercomGatt.RX).descriptors.single(), false, true, 0, byteArrayOf(1, 0))
        drain()
        assertEquals(listOf("published true", "write 11 7", "subscription 12 true"), loopListener.events)
        assertEquals(listOf("published true", "read 10", "subscription 13 true"), pairingListener.events)
        assertEquals(BleRadio.STATUS_FAILED, loop.notify(device.address, byteArrayOf(1)))
        assertEquals(BleRadio.STATUS_OK, pair.notify(device.address, byteArrayOf(2)))
        loop.respond(device.address, 11, 0, null)
        assertEquals(BleRadio.STATUS_OK, loop.notify(device.address, byteArrayOf(3)))
        pair.close(); loop.close(); drain()
    }

    @Test fun serviceSpecificSubscriptionAndInflightTombstoneProtectOtherEndpointsCompletion() {
        val pair = hub.acquire(BleServiceOwner.PAIRING, pairDefinition, pairingListener)
        loop.publish(); pair.publish(); drain(); added(0); added(1)
        val server = platform.servers.single()
        val callback = platform.callbacks.single()
        val device = context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice("02:00:00:00:00:01")
        callback.onConnectionStateChange(device, 0, BluetoothProfile.STATE_CONNECTED); drain()
        val loopService = server.added[0]
        val pairService = server.added[1]
        callback.onCharacteristicWriteRequest(device, 1, loopService.getCharacteristic(EntercomGatt.CTRL), false, true, 0, byteArrayOf(1)); drain()
        loop.respond(device.address, 1, 0, null); drain()
        callback.onDescriptorWriteRequest(device, 2, loopService.getCharacteristic(EntercomGatt.RX).descriptors.single(), false, true, 0, byteArrayOf(1, 0)); drain()
        callback.onDescriptorWriteRequest(device, 3, pairService.getCharacteristic(pairDefinition.rx).descriptors.single(), false, true, 0, byteArrayOf(1, 0)); drain()
        assertEquals(BleRadio.STATUS_OK, loop.notify(device.address, byteArrayOf(1)))
        assertEquals(BleRadio.STATUS_OK, pair.notify(device.address, byteArrayOf(2)))
        drain()
        assertEquals(listOf(device.address to EntercomGatt.SERVICE), server.notified)
        loop.cancelCentral(device.address); drain()
        assertTrue(server.cancelled.isEmpty())
        callback.onNotificationSent(device, 0); drain()
        assertEquals(listOf(device.address to EntercomGatt.SERVICE, device.address to pairDefinition.service), server.notified)
        callback.onNotificationSent(device, 0); drain()
        assertEquals(1, pairingListener.events.count { it == "sent ${device.address} 0" })
        assertEquals(1, loopListener.events.count { it == "sent ${device.address} 2" })
        pair.close(); loop.close(); drain()
    }
}
