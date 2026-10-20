package com.beprajwal.entercom.ble.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.beprajwal.entercom.ble.AdvertisementPlan
import com.beprajwal.entercom.ble.BleRadio
import com.beprajwal.entercom.ble.BleServiceLease
import com.beprajwal.entercom.ble.BleServiceOwner
import com.beprajwal.entercom.ble.BleServiceRegistry
import com.beprajwal.entercom.ble.EntercomGatt
import com.beprajwal.entercom.ble.HubNotification
import com.beprajwal.entercom.ble.ServicePublication
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CompletableFuture

/** Definition used by LOOP today and PAIRING's ADVERT/TX/RX endpoint next. */
data class HubServiceDefinition(val service: UUID, val tx: UUID, val rx: UUID, val control: UUID, val controlWritable: Boolean) {
    internal fun create(): BluetoothGattService = BluetoothGattService(service, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        addCharacteristic(BluetoothGattCharacteristic(tx, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE, BluetoothGattCharacteristic.PERMISSION_WRITE))
        addCharacteristic(BluetoothGattCharacteristic(rx, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
            addDescriptor(BluetoothGattDescriptor(EntercomGatt.CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        })
        addCharacteristic(BluetoothGattCharacteristic(control,
            BluetoothGattCharacteristic.PROPERTY_READ or if (controlWritable) BluetoothGattCharacteristic.PROPERTY_WRITE else 0,
            BluetoothGattCharacteristic.PERMISSION_READ or if (controlWritable) BluetoothGattCharacteristic.PERMISSION_WRITE else 0))
    }
    companion object { val LOOP = HubServiceDefinition(EntercomGatt.SERVICE, EntercomGatt.TX, EntercomGatt.RX, EntercomGatt.CTRL, true) }
}
interface HubEndpointListener {
    fun onPowerChanged(on: Boolean) {}
    fun onScanResult(address: String, rssi: Int) {}
    fun onScanFailed(attemptId: Long) {}
    fun onPublished(ok: Boolean) {}
    fun onAdvertisingFailed(error: Int) {}
    fun onConnected(address: String) {}
    fun onDisconnected(address: String) {}
    fun onMtuChanged(address: String, mtu: Int) {}
    fun onRead(address: String, requestId: Int, offset: Int) {}
    fun onWrite(address: String, requestId: Int, characteristic: UUID, value: ByteArray, responseNeeded: Boolean) {}
    fun onSubscription(address: String, requestId: Int, enabled: Boolean, responseNeeded: Boolean) {}
    fun onNotificationSent(address: String, status: Int) {}
    fun onLeaseClosed() {}
}

/** One application-context physical owner; all state and callbacks are confined to handler. */
@SuppressLint("MissingPermission") // Activity grants Nearby Devices before acquiring an endpoint.
class AndroidBleHub internal constructor(
    context: Context,
    val handler: Handler,
    private val platform: HubPlatform = AndroidHubPlatform(context.applicationContext),
    private val clockMillis: () -> Long = SystemClock::elapsedRealtime,
    private val onIdle: () -> Unit = {},
) {
    private val registry = BleServiceRegistry()
    private val endpoints = linkedMapOf<BleServiceLease, Endpoint>()
    private val referenceLock = Any()
    private var reservations = 0
    @Volatile private var closed = false
    @Volatile var isPoweredOn = false
        private set
    private var receiverRegistered = false
    private var server: HubServer? = null
    private var serverGeneration = 0L
    private val services = mutableMapOf<ServicePublication, BluetoothGattService>()
    private val publicationDeliveries = mutableMapOf<ServicePublication, Long>()
    private val physicalPeers = mutableSetOf<String>()
    private val routing = ConcurrentHashMap<UUID, Endpoint>()
    private var advertising: AdvertiseCallback? = null
    private var advertisedPlan = AdvertisementPlan(null, null)
    private var advertisedLowLatency = true
    private var pairingAdvertisementBlocked = false
    internal data class Request(val offset: Int, val authorizes: Boolean)
    private data class ScanRequest(val lowPower: Boolean, val attempt: Long)
    private val scans = mutableMapOf<Endpoint, ScanRequest>()
    private val scanStarts = ArrayDeque<Long>()
    private var scanCallback: ScanCallback? = null
    private var scanServices = emptySet<UUID>()
    private var scanLowPower = false
    private val scanRetry = Runnable { reconfigureScan() }

    val isCurrentThread: Boolean get() = Looper.myLooper() === handler.looper
    internal fun checkThread() { check(isCurrentThread) { "BLE hub outside entercom.ble" } }
    fun dispatch(action: () -> Unit) {
        if (isCurrentThread) action() else check(handler.post { action() }) { "BLE hub closed" }
    }
    /** Only initiation status crosses threads. Never waits on Main or while invoking a listener. */
    fun <T> call(action: () -> T): T {
        if (isCurrentThread) return action()
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Radio initiation must run on the BLE executor, not Main" }
        val done = CompletableFuture<T>()
        check(handler.post { try { done.complete(action()) } catch (failure: Throwable) { done.completeExceptionally(failure) } })
        return done.get()
    }
    private fun <T> safe(fallback: T, block: () -> T): T = try { block() } catch (failure: RuntimeException) {
        Log.w(TAG, "Bluetooth operation rejected", failure); fallback
    }

    fun acquire(owner: BleServiceOwner, definition: HubServiceDefinition, listener: HubEndpointListener): Endpoint {
        synchronized(referenceLock) { check(!closed); reservations++ }
        val endpoint = Endpoint(definition, listener)
        dispatch {
            endpoints.values.firstOrNull { it.token.owner == owner }?.close()
            endpoint.token = registry.acquire(owner)
            endpoints[endpoint.token] = endpoint
            if (!receiverRegistered) {
                receiverRegistered = true
                safe(Unit) { platform.registerPower(handler) { on -> dispatch { powerChanged(on) } } }
                isPoweredOn = safe(false) { platform.isPoweredOn }
            }
        }
        return endpoint
    }

    inner class Endpoint internal constructor(val definition: HubServiceDefinition, internal val listener: HubEndpointListener) : AutoCloseable {
        val hub: AndroidBleHub get() = this@AndroidBleHub
        internal lateinit var token: BleServiceLease
        @Volatile internal var closed = false
        private val deliveryRevision = AtomicLong()
        private val scanRevision = AtomicLong()
        private val peerEpochs = ConcurrentHashMap<String, Long>()
        internal fun advancePeer(address: String) { peerEpochs.merge(address, 1L, Long::plus) }
        internal fun invalidateDelivery(): Long = deliveryRevision.incrementAndGet()
        internal fun deliveryRevision(): Long = deliveryRevision.get()
        /** Capture on the hub, evaluate on the endpoint's callback lane. */
        fun deliveryGuard(address: String? = null): () -> Boolean {
            val revision = deliveryRevision.get()
            val peer = address?.let { peerEpochs[it] ?: 0L }
            return { !closed && deliveryRevision.get() == revision &&
                (address == null || (peerEpochs[address] ?: 0L) == peer) }
        }
        internal val peers = mutableSetOf<String>()
        internal val blocked = mutableSetOf<String>()
        internal val clients = mutableSetOf<String>()
        internal val requests = mutableMapOf<Pair<String, Int>, Request>()
        internal fun current() = !closed && ::token.isInitialized && registry.current(token)
        internal fun run(action: () -> Unit) = dispatch { if (current()) action() }
        fun replayPower() = run { listener.onPowerChanged(isPoweredOn) }
        fun publish() {
            val intent = invalidateDelivery()
            run {
                if (deliveryRevision() != intent) return@run
                removePublication(this)
                registry.publish(token)?.let { publicationDeliveries[it] = intent }
                pairingAdvertisementBlocked = false
                pumpAdditions()
            }
        }
        fun unpublish() {
            invalidateDelivery()
            run { removePublication(this); closeUnusedServer(); reconfigureAdvertising() }
        }
        fun advertise(lowLatency: Boolean) = run {
            registry.advertise(token, true, lowLatency); reconfigureAdvertising(force = true)
        }
        fun stopAdvertising() = run { registry.advertise(token, false); reconfigureAdvertising() }
        /** Invalidates results already handed to an endpoint's callback executor when its request changes. */
        fun scanDeliveryGuard(): () -> Boolean {
            val revision = scanRevision.get()
            return { !closed && scanRevision.get() == revision }
        }
        fun startScan(lowPower: Boolean, attemptId: Long) {
            val revision = scanRevision.incrementAndGet()
            run {
                if (scanRevision.get() != revision) return@run
                scans[this] = ScanRequest(lowPower, attemptId); reconfigureScan()
            }
        }
        fun stopScan() {
            scanRevision.incrementAndGet()
            run { scans.remove(this); reconfigureScan() }
        }
        fun clientOpened(address: String) = run { clients += address }
        fun clientClosed(address: String) = run { clients.remove(address) }
        fun cancelCentral(address: String) {
            advancePeer(address)
            run {
            cancelNotifications(registry.cancelPeer(token, address))
            blocked += address
            peers.remove(address)
            requests.keys.removeAll { it.first == address }
            // Server cancellation is physical: retain it while any other endpoint/role still uses it.
            if (endpoints.values.none { address in it.peers || address in it.clients }) safe(Unit) { server?.cancel(address); Unit }
            }
        }
        fun respond(address: String, requestId: Int, status: Int, value: ByteArray?) {
            val owned = value?.copyOf()
            val valid = deliveryGuard(address)
            run {
                if (!valid()) return@run
                val request = requests.remove(address to requestId)
                if (address !in peers || address in blocked) return@run
                if (status == 0 && request?.authorizes == true) registry.authorize(token, address)
                safe(Unit) { server?.respond(address, requestId, status, if (status == 0) request?.offset ?: 0 else 0, owned); Unit }
            }
        }
        fun notify(address: String, bytes: ByteArray): Int {
            val owned = bytes.copyOf()
            return call {
                if (!current() || address !in peers || address in blocked || !registry.authorized(token, address)) BleRadio.STATUS_FAILED
                else registry.enqueue(token, address, definition.rx, owned).also { if (it == BleRadio.STATUS_OK) pumpNotifications(address) }
            }
        }
        override fun close() {
            synchronized(this) { if (closed) return; closed = true }
            dispatch {
                if (::token.isInitialized && registry.current(token)) {
                    removePublication(this)
                    cancelNotifications(registry.release(token))
                    endpoints.remove(token)
                }
                scans.remove(this)
                listener.onLeaseClosed()
                synchronized(referenceLock) { reservations--; if (reservations == 0) closedHub() }
                if (!this@AndroidBleHub.closed) { closeUnusedServer(); reconfigureAdvertising(); reconfigureScan() }
            }
        }
    }

    private fun removePublication(endpoint: Endpoint) {
        routing.remove(endpoint.definition.service, endpoint)
        cancelNotifications(registry.unpublish(endpoint.token))
        endpoint.peers.clear(); endpoint.blocked.clear(); endpoint.requests.clear()
        val obsolete = services.filterKeys { it.lease == endpoint.token && it != registry.adding }
        for ((publication, service) in obsolete) { safe(Unit) { server?.remove(service); Unit }; services.remove(publication) }
    }
    private fun closeUnusedServer() {
        if (!registry.hasPublications) closeServer()
    }
    private fun pumpAdditions() {
        checkThread()
        if (closed || !isPoweredOn) return
        val publication = registry.nextAddition() ?: return
        val endpoint = endpoints[publication.lease] ?: return
        if (server == null) {
            val generation = ++serverGeneration
            server = safe<HubServer?>(null) { platform.openServer(serverCallback(generation)) }
        }
        val service = endpoint.definition.create()
        publicationDeliveries.putIfAbsent(publication, endpoint.deliveryRevision())
        services[publication] = service
        if (!safe(false) { server?.add(service) == true }) finishAddition(publication, service, false)
    }
    private fun finishAddition(publication: ServicePublication, service: BluetoothGattService, ok: Boolean) {
        val registered = registry.completeAddition(publication, ok)
        val endpoint = endpoints[publication.lease]
        val accepted = registered && endpoint?.current() == true && endpoint.deliveryRevision() == publicationDeliveries[publication]
        publicationDeliveries.remove(publication)
        if (registered && !accepted) cancelNotifications(registry.unpublish(publication.lease))
        if (!accepted || !ok) { safe(Unit) { server?.remove(service); Unit }; services.remove(publication) }
        if (accepted) endpoints[publication.lease]?.takeIf { it.current() }?.let { endpoint ->
            if (ok) {
                routing[endpoint.definition.service] = endpoint
                for (address in physicalPeers) if (endpoint.peers.add(address)) endpoint.listener.onConnected(address)
            }
            endpoint.listener.onPublished(ok)
        }
        pumpAdditions()
        reconfigureAdvertising()
    }
    private fun cancelNotifications(cancelled: List<HubNotification>) {
        for (notification in cancelled) endpoints[notification.lease]?.listener?.onNotificationSent(notification.address, BleRadio.STATUS_FAILED)
    }
    private fun pumpNotifications(address: String) {
        while (true) {
            val next = registry.nextNotification(address) ?: return
            val endpoint = endpoints[next.lease]
            val service = services.entries.firstOrNull { it.key.lease == next.lease && registry.published(next.lease) }?.value
            val characteristic = service?.getCharacteristic(next.characteristic)
            val status = if (endpoint?.current() != true || characteristic == null) BleRadio.STATUS_FAILED
                else safe(BleRadio.STATUS_FAILED) { server?.notify(address, characteristic, next.bytes) ?: BleRadio.STATUS_FAILED }
            if (status == BleRadio.STATUS_OK) return
            // No physical operation was accepted, so there is no callback to wait for.
            registry.completeNotification(address)?.let { endpoints[it.lease]?.listener?.onNotificationSent(address, BleRadio.STATUS_FAILED) }
        }
    }
    private fun closeServer() {
        serverGeneration++
        val old = server
        server = null
        services.clear(); publicationDeliveries.clear(); physicalPeers.clear(); routing.clear()
        endpoints.values.forEach { it.invalidateDelivery(); it.peers.clear(); it.blocked.clear(); it.requests.clear() }
        cancelNotifications(registry.invalidateServer())
        if (old != null) safe(Unit) { old.close() }
    }
    private fun powerChanged(on: Boolean) {
        if (closed || isPoweredOn == on) return
        isPoweredOn = on
        if (!on) { stopPhysicalScan(); stopPhysicalAdvertising(); closeServer() }
        for (endpoint in endpoints.values.toList()) if (endpoint.current()) endpoint.listener.onPowerChanged(on)
        if (on) { pumpAdditions(); reconfigureScan(); reconfigureAdvertising() }
    }
    private fun closedHub() {
        closed = true
        handler.removeCallbacks(scanRetry)
        stopPhysicalScan(); stopPhysicalAdvertising(); closeServer()
        if (receiverRegistered) { receiverRegistered = false; safe(Unit) { platform.unregisterPower() } }
        onIdle()
    }

    private fun stopPhysicalAdvertising() {
        val callback = advertising
        advertising = null
        advertisedPlan = AdvertisementPlan(null, null)
        if (callback != null) safe(Unit) { platform.stopAdvertising(callback) }
    }
    private fun reconfigureAdvertising(force: Boolean = false) {
        var plan = registry.advertisementPlan
        if (pairingAdvertisementBlocked && plan.scanResponseService != null) plan = plan.copy(scanResponseService = null)
        if (pairingAdvertisementBlocked && plan.primaryService == BleServiceRegistry.PAIRING_SERVICE) plan = AdvertisementPlan(null, null)
        val latency = registry.lowLatencyAdvertising
        if (!force && plan == advertisedPlan && latency == advertisedLowLatency) return
        stopPhysicalAdvertising()
        if (closed || !isPoweredOn || plan.primaryService == null) return
        val callback = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) { dispatch {
                if (advertising !== this) return@dispatch
                if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) return@dispatch
                val includesPairing = plan.scanResponseService != null || plan.primaryService == BleServiceRegistry.PAIRING_SERVICE
                if (includesPairing) endpoints.values.firstOrNull { it.token.owner == BleServiceOwner.PAIRING && it.current() }
                    ?.listener?.onAdvertisingFailed(errorCode)
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && includesPairing) {
                    pairingAdvertisementBlocked = true
                    reconfigureAdvertising(force = true)
                } else Log.w(TAG, "Advertising failed: $errorCode")
            } }
        }
        advertising = callback; advertisedPlan = plan; advertisedLowLatency = latency
        if (!safe(false) { platform.advertise(plan, latency, callback) }) callback.onStartFailure(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR)
    }
    private fun stopPhysicalScan() {
        val callback = scanCallback
        scanCallback = null; scanServices = emptySet()
        if (callback != null) safe(Unit) { platform.stopScan(callback) }
    }
    private fun reconfigureScan() {
        handler.removeCallbacks(scanRetry)
        scans.keys.removeAll { !it.current() }
        if (closed || !isPoweredOn || scans.isEmpty()) { stopPhysicalScan(); return }
        val wanted = scans.keys.mapTo(mutableSetOf()) { it.definition.service }
        val lowPower = scans.values.all { it.lowPower }
        if (scanCallback != null && wanted == scanServices && lowPower == scanLowPower) return
        val now = clockMillis()
        while (scanStarts.firstOrNull()?.let { now - it >= 30_000 } == true) scanStarts.removeFirst()
        if (scanStarts.size >= 4) {
            handler.postDelayed(scanRetry, (30_000 - (now - scanStarts.first())).coerceAtLeast(1))
            return
        }
        stopPhysicalScan()
        scanStarts += now
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { dispatch {
                if (scanCallback !== this) return@dispatch
                safe(Unit) {
                    val uuids = result.scanRecord?.serviceUuids?.mapTo(mutableSetOf()) { it.uuid }.orEmpty()
                    for (endpoint in scans.keys.toList()) if (endpoint.current() && (endpoint.definition.service in uuids || (uuids.isEmpty() && scanServices.size == 1 && endpoint.definition.service in scanServices))) {
                        endpoint.listener.onScanResult(result.device.address, result.rssi)
                    }
                }
            } }
            override fun onBatchScanResults(results: MutableList<ScanResult>) { results.forEach { onScanResult(0, it) } }
            override fun onScanFailed(errorCode: Int) { dispatch {
                if (scanCallback !== this) return@dispatch
                Log.w(TAG, "Scan failed: $errorCode")
                stopPhysicalScan()
                val failed = scans.toMap(); scans.clear()
                for ((endpoint, request) in failed) if (endpoint.current()) endpoint.listener.onScanFailed(request.attempt)
            } }
        }
        scanCallback = callback; scanServices = wanted; scanLowPower = lowPower
        if (!safe(false) { platform.scan(wanted, lowPower, callback) }) callback.onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
    }

    private fun serverCallback(generation: Long) = object : BluetoothGattServerCallback() {
        private fun post(action: () -> Unit) { handler.post { if (!closed && server != null && serverGeneration == generation) safe(Unit, action) } }
        private fun endpoint(service: BluetoothGattService): Endpoint? = services.entries.firstOrNull { it.value === service }
            ?.key?.takeIf { registry.published(it.lease) }?.let { endpoints[it.lease] }?.takeIf { it.current() }
        private fun postFor(service: UUID, address: String, action: () -> Unit) {
            val guard = routing[service]?.deliveryGuard(address) ?: return
            post { if (guard()) action() }
        }
        private fun active(endpoint: Endpoint, address: String) = address in endpoint.peers && address !in endpoint.blocked
        private fun answer(address: String, id: Int, status: Int, offset: Int = 0, value: ByteArray? = null) { server?.respond(address, id, status, offset, value) }
        override fun onServiceAdded(status: Int, service: BluetoothGattService) = post {
            val publication = registry.adding ?: return@post
            if (services[publication] === service) finishAddition(publication, service, status == BluetoothGatt.GATT_SUCCESS)
        }
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val address = device.address
            if (newState == BluetoothProfile.STATE_CONNECTED || newState == BluetoothProfile.STATE_DISCONNECTED) {
                routing.values.toList().forEach { it.advancePeer(address) }
            }
            post {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == 0) {
                physicalPeers += address
                for (endpoint in endpoints.values) if (registry.published(endpoint.token)) {
                    endpoint.blocked.remove(address)
                    if (endpoint.peers.add(address)) endpoint.listener.onConnected(address)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                physicalPeers.remove(address)
                for (endpoint in endpoints.values) {
                    cancelNotifications(registry.cancelPeer(endpoint.token, address))
                    endpoint.requests.keys.removeAll { it.first == address }
                    if (endpoint.peers.remove(address)) endpoint.listener.onDisconnected(address)
                    endpoint.blocked.remove(address)
                }
                // Keep a cancelled in-flight operation as a tombstone until its platform completion.
                // Otherwise a late callback could acknowledge a new service/session at this address.
            }
            }
        }
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            val guards = routing.values.associateWith { it.deliveryGuard(device.address) }
            post {
                for ((endpoint, valid) in guards) if (valid() && active(endpoint, device.address)) endpoint.listener.onMtuChanged(device.address, mtu)
            }
        }
        override fun onCharacteristicReadRequest(device: BluetoothDevice, id: Int, offset: Int, characteristic: BluetoothGattCharacteristic) = postFor(characteristic.service.uuid, device.address) {
            val endpoint = endpoint(characteristic.service) ?: return@postFor
            val address = device.address
            if (characteristic.uuid != endpoint.definition.control) { answer(address, id, BluetoothGatt.GATT_READ_NOT_PERMITTED); return@postFor }
            // A fresh control read begins this endpoint's handshake again on an ACL kept for another service.
            if (address in physicalPeers && address in endpoint.blocked) {
                endpoint.advancePeer(address)
                endpoint.blocked.remove(address); endpoint.peers += address; endpoint.listener.onConnected(address)
            }
            if (!active(endpoint, address)) return@postFor
            endpoint.requests[address to id] = Request(offset, false)
            endpoint.listener.onRead(address, id, offset)
        }
        override fun onCharacteristicWriteRequest(device: BluetoothDevice, id: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val owned = value.copyOf()
            postFor(characteristic.service.uuid, device.address) {
                val endpoint = endpoint(characteristic.service) ?: return@postFor
                val address = device.address
                val error = when {
                    preparedWrite -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    offset != 0 -> BluetoothGatt.GATT_INVALID_OFFSET
                    !active(endpoint, address) -> BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION
                    characteristic.uuid == endpoint.definition.tx -> 0
                    characteristic.uuid == endpoint.definition.control && endpoint.definition.controlWritable -> 0
                    else -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                }
                if (error != 0) { if (responseNeeded) answer(address, id, error); return@postFor }
                endpoint.requests[address to id] = Request(0, characteristic.uuid == endpoint.definition.control)
                endpoint.listener.onWrite(address, id, characteristic.uuid, owned, responseNeeded)
                if (!responseNeeded) endpoint.requests.remove(address to id)
            }
        }
        override fun onDescriptorWriteRequest(device: BluetoothDevice, id: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val owned = value.copyOf()
            postFor(descriptor.characteristic.service.uuid, device.address) {
                val endpoint = endpoint(descriptor.characteristic.service) ?: return@postFor
                val address = device.address
                val error = when {
                    preparedWrite -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    offset != 0 -> BluetoothGatt.GATT_INVALID_OFFSET
                    !active(endpoint, address) -> BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION
                    descriptor.uuid != EntercomGatt.CCCD || descriptor.characteristic.uuid != endpoint.definition.rx -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                    owned.size != 2 -> BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH
                    !owned.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) && !owned.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    else -> 0
                }
                if (error != 0) { if (responseNeeded) answer(address, id, error); return@postFor }
                val enabled = owned.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                registry.subscribe(endpoint.token, address, endpoint.definition.rx, enabled)
                if (enabled && !endpoint.definition.controlWritable) registry.authorize(endpoint.token, address)
                if (!enabled) cancelNotifications(registry.cancelPeer(endpoint.token, address))
                endpoint.listener.onSubscription(address, id, enabled, responseNeeded)
            }
        }
        override fun onDescriptorReadRequest(device: BluetoothDevice, id: Int, offset: Int, descriptor: BluetoothGattDescriptor) = postFor(descriptor.characteristic.service.uuid, device.address) {
            val endpoint = endpoint(descriptor.characteristic.service) ?: return@postFor
            val address = device.address
            if (!active(endpoint, address)) return@postFor
            val value = if (registry.subscribed(endpoint.token, address, endpoint.definition.rx)) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            when {
                descriptor.uuid != EntercomGatt.CCCD || descriptor.characteristic.uuid != endpoint.definition.rx -> answer(address, id, BluetoothGatt.GATT_READ_NOT_PERMITTED)
                offset !in 0..value.size -> answer(address, id, BluetoothGatt.GATT_INVALID_OFFSET)
                else -> answer(address, id, 0, offset, value.copyOfRange(offset, value.size))
            }
        }
        override fun onExecuteWrite(device: BluetoothDevice, id: Int, execute: Boolean) = post { answer(device.address, id, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED) }
        override fun onNotificationSent(device: BluetoothDevice, status: Int) = post {
            val address = device.address
            registry.completeNotification(address)?.let { endpoints[it.lease]?.listener?.onNotificationSent(address, if (status == 0) BleRadio.STATUS_OK else BleRadio.STATUS_FAILED) }
            pumpNotifications(address)
        }
    }

    companion object {
        private const val TAG = "Entercom.ble"
        private var shared: AndroidBleHub? = null
        @Synchronized
        fun acquireShared(context: Context, owner: BleServiceOwner, definition: HubServiceDefinition, listener: HubEndpointListener): Endpoint {
            while (true) {
                var hub = shared
                if (hub == null || hub.closed) {
                    val executor = BleHandlerExecutor()
                    hub = AndroidBleHub(context.applicationContext, executor.handler, onIdle = { executor.close() })
                    shared = hub
                }
                try { return hub.acquire(owner, definition, listener) } catch (failure: IllegalStateException) {
                    if (!hub.closed) throw failure
                    shared = null
                }
            }
        }
    }
}
