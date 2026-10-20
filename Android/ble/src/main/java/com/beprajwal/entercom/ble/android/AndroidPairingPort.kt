package com.beprajwal.entercom.ble.android

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Handler
import java.util.concurrent.ConcurrentHashMap
import com.beprajwal.entercom.ble.*
import com.beprajwal.entercom.core.PairingRole

/** Client operation seam: production below uses Android GATT; host tests drive completion ordering. */
internal fun interface PairingClientFactory {
    fun open(address: String, handler: Handler, listener: PairingClientListener): PairingClient?
}
internal interface PairingClient {
    fun requestMtu(): Boolean
    fun discoverServices(): Boolean
    fun readAdvert(): Boolean
    fun subscribe(): Boolean
    fun write(bytes: ByteArray): Int
    fun disconnect()
    fun close()
}
internal interface PairingClientListener {
    fun onConnected()
    fun onDisconnected()
    fun onMtu(mtu: Int)
    fun onServices(found: Boolean)
    fun onInvalidated() { onServices(false) }
    fun onAdvert(bytes: ByteArray?, status: Int)
    fun onSubscribed(ok: Boolean)
    fun onChunk(bytes: ByteArray)
    fun onWritten(status: Int)
}

/** One PAIRING lease on the process hub; never owns another server, advertiser or scan budget. */
class AndroidPairingPort internal constructor(
    callbackExecutor: BleExecutor,
    private val endpointFactory: (HubEndpointListener) -> AndroidBleHub.Endpoint,
    private val clientFactory: PairingClientFactory,
    private val onUnavailable: () -> Unit,
) : PairingPort {
    @Volatile private var closed = false
    @Volatile private var listener: PairingPortListener? = null
    private val callbacks = BleCallbackDispatcher(callbackExecutor) { !closed }
    private val endpointDelegate: Lazy<AndroidBleHub.Endpoint> = lazy { endpointFactory(serverListener) }
    private val endpoint: AndroidBleHub.Endpoint get() = endpointDelegate.value
    private val hub: AndroidBleHub get() = endpoint.hub
    private var role: PairingRole? = null
    private var started = false
    private var scanAttempt = 0L
    private val clients = mutableMapOf<String, Client>() // hub lane
    private val liveGenerations = ConcurrentHashMap<String, Long>()
    private val peripheralMtu = mutableMapOf<String, Int>()
    private enum class Phase { CONNECTING, MTU, SERVICES, READ, READY, SUBSCRIBE, SUBSCRIBED, DISCONNECTING }
    private class Client(val address: String, val generation: Long, var selected: Boolean) {
        lateinit var gatt: PairingClient
        @Volatile var active = true
        @Volatile var delivering = true
        var phase = Phase.CONNECTING
        var mtu = 23
        var timeout: Runnable? = null
    }
    override fun attach(listener: PairingPortListener) { check(!closed); this.listener = listener }
    private fun onHub(action: () -> Unit) {
        if (closed) return
        try {
            val owned = endpoint
            owned.hub.dispatch { if (!closed && owned.current()) action() }
        } catch (_: RuntimeException) { unavailable() }
    }
    private fun emit(valid: () -> Boolean = { true }, action: PairingPortListener.() -> Unit) {
        val target = listener ?: return
        callbacks.dispatch(valid) { target.action() }
    }
    private fun emitClient(client: Client, terminal: Boolean = false, action: PairingPortListener.() -> Unit) =
        emit({ callbacks.current(client.address, client.generation) && (terminal || client.active && client.delivering) }, action)
    private fun emitServer(address: String? = null, action: PairingPortListener.() -> Unit) = emit(endpoint.deliveryGuard(address), action)
    private fun <T> safe(fallback: T, action: () -> T): T = try { action() } catch (_: RuntimeException) { fallback }
    private fun unavailable() {
        callbacks.dispatch {
            onUnavailable()
            listener?.onUnavailable()
        }
    }
    override fun start(role: PairingRole) = onHub {
        if (!started) { started = true; this.role = role; endpoint.replayPower() }
    }
    private fun power(on: Boolean) {
        if (!on) {
            clients.values.toList().forEach { callbacks.advance(it.address); closeClient(it) }
            peripheralMtu.clear()
        } else when (role) {
            is PairingRole.Inviter -> endpoint.publish()
            PairingRole.Joiner -> endpoint.startScan(false, ++scanAttempt)
            null -> Unit
        }
        emit { onPowerChanged(on) }
    }
    override fun probe(address: String) { open(address, false) }
    override fun connect(address: String) { open(address, true) }
    private fun open(address: String, selected: Boolean) {
        if (closed) return
        // Probe selection may arrive from another executor; upgrading never opens a second GATT.
        // Removing a terminal session invalidates already-queued old deliveries before replacement.
        val generation = liveGenerations[address] ?: callbacks.advance(address)
        onHub {
            if (role != PairingRole.Joiner || !callbacks.current(address, generation)) return@onHub
            val existing = clients[address]
            if (existing != null && existing.active && existing.generation == generation && existing.phase != Phase.DISCONNECTING) {
                if (selected) {
                    existing.selected = true
                    if (existing.phase == Phase.READY) emitClient(existing) { onConnected(address) }
                }
                return@onHub
            }
            existing?.let(::closeClient)
            val client = Client(address,generation,selected)
            val callback = clientListener(client)
            val gatt = safe<PairingClient?>(null) { clientFactory.open(address,hub.handler,callback) }
            if (gatt == null) { emit({ callbacks.current(address,generation) }) { onSetupFailed(address) }; return@onHub }
            client.gatt = gatt; clients[address] = client; liveGenerations[address] = generation
            endpoint.clientOpened(address); arm(client)
        }
    }
    private fun clientListener(client: Client) = object : PairingClientListener {
        private fun current(action: () -> Unit) = hub.dispatch {
            if (!closed && clients[client.address] === client && client.active && callbacks.current(client.address,client.generation)) action()
        }
        override fun onConnected() = current {
            if (client.phase != Phase.CONNECTING) return@current
            client.phase = Phase.MTU
            if (!safe(false) { client.gatt.requestMtu() }) fail(client) else arm(client)
        }
        override fun onMtu(mtu: Int) = current {
            if (client.phase != Phase.MTU) return@current
            client.mtu = mtu.coerceIn(23,517); client.phase = Phase.SERVICES
            if (!safe(false) { client.gatt.discoverServices() }) fail(client) else arm(client)
        }
        override fun onServices(found: Boolean) = current {
            if (client.phase != Phase.SERVICES) return@current
            if (!found) { fail(client); return@current }
            if (client.selected) {
                client.phase = Phase.READY; emitClient(client) { onConnected(client.address) }; arm(client)
            } else {
                client.phase = Phase.READ
                if (!safe(false) { client.gatt.readAdvert() }) fail(client) else arm(client)
            }
        }
        override fun onAdvert(bytes: ByteArray?, status: Int) {
            val owned = bytes?.copyOf()
            current {
                if (client.phase != Phase.READ) return@current
                client.phase = Phase.READY; disarm(client)
                if (client.selected) {
                    if (status == 0 && owned != null) { emitClient(client) { onConnected(client.address) }; arm(client) } else fail(client)
                } else emitClient(client) { onProbeValue(client.address,owned,status) }
            }
        }
        override fun onSubscribed(ok: Boolean) = current {
            if (client.phase != Phase.SUBSCRIBE) return@current
            if (!ok) { fail(client); return@current }
            client.phase = Phase.SUBSCRIBED; disarm(client)
            emitClient(client) { onSubscribed(client.address,client.mtu) }
        }
        override fun onChunk(bytes: ByteArray) {
            val owned = bytes.copyOf()
            current { if (client.phase == Phase.SUBSCRIBED) emitClient(client) { onChunk(client.address,owned) } }
        }
        override fun onWritten(status: Int) = current {
            if (client.phase == Phase.SUBSCRIBED) emitClient(client) { onChunkWritten(client.address,status) }
        }
        override fun onInvalidated() = current { fail(client) }
        override fun onDisconnected() = current {
            closeClient(client)
            emitClient(client,true) { onDisconnected(client.address) }
        }
    }
    override fun subscribe(address: String) = onHub {
        val client = clients[address] ?: return@onHub
        if (client.phase != Phase.READY || !client.selected) return@onHub
        client.phase = Phase.SUBSCRIBE
        if (!safe(false) { client.gatt.subscribe() }) fail(client) else arm(client)
    }
    override fun disconnect(address: String) = onHub {
        val client = clients[address] ?: return@onHub
        if (client.phase == Phase.DISCONNECTING) return@onHub
        client.delivering = false; client.phase = Phase.DISCONNECTING
        liveGenerations.remove(address, client.generation)
        safe(Unit) { client.gatt.disconnect() }
        // Android may omit disconnect completion after a lost probe; close that client before reporting.
        arm(client,5_000) { closeClient(client); emitClient(client,true) { onDisconnected(address) } }
    }
    private fun arm(client: Client, millis: Long = 10_000, timeout: () -> Unit = { fail(client) }) {
        disarm(client)
        val action = Runnable { if (!closed && clients[client.address] === client && client.active) timeout() }
        client.timeout = action; hub.handler.postDelayed(action,millis)
    }
    private fun disarm(client: Client) { client.timeout?.let { hub.handler.removeCallbacks(it) }; client.timeout = null }
    private fun fail(client: Client) {
        closeClient(client)
        emitClient(client,true) { onSetupFailed(client.address) }
    }
    private fun closeClient(client: Client) {
        if (!client.active) return
        client.active = false; client.delivering = false; disarm(client)
        clients.remove(client.address,client); liveGenerations.remove(client.address,client.generation)
        endpoint.clientClosed(client.address)
        safe(Unit) { client.gatt.disconnect() }; safe(Unit) { client.gatt.close() }
    }
    override fun writeChunk(address: String, bytes: ByteArray): Int {
        if (closed || !endpointDelegate.isInitialized()) return BleRadio.STATUS_FAILED
        val generation = callbacks.generation(address); val owned = bytes.copyOf()
        return hub.call {
            val client = clients[address]?.takeIf { it.active && it.generation == generation && it.phase == Phase.SUBSCRIBED }
            if (client == null) BleRadio.STATUS_FAILED else safe(BleRadio.STATUS_FAILED) { client.gatt.write(owned) }
        }
    }
    override fun notifyChunk(address: String, bytes: ByteArray): Int =
        if (closed || !endpointDelegate.isInitialized()) BleRadio.STATUS_FAILED else endpoint.notify(address,bytes)
    override fun respond(address: String, requestId: Int, status: Int, bytes: ByteArray?) {
        if (!closed && endpointDelegate.isInitialized()) endpoint.respond(address,requestId,status,bytes)
    }
    override fun stop() {
        if (closed) return
        closed = true
        if (endpointDelegate.isInitialized()) endpoint.close()
        listener = null
    }
    private val serverListener = object : HubEndpointListener {
        override fun onPowerChanged(on: Boolean) { if (started) power(on) }
        override fun onPublished(ok: Boolean) { if (ok) endpoint.advertise(true) else unavailable() }
        override fun onAdvertisingFailed(error: Int) = unavailable()
        override fun onScanFailed(attemptId: Long) = unavailable()
        override fun onScanResult(address: String,rssi: Int) = emit(endpoint.scanDeliveryGuard()) { onDiscovered(address) }
        override fun onConnected(address: String) { peripheralMtu[address]=23 }
        override fun onDisconnected(address: String) { peripheralMtu.remove(address); emitServer(address) { onPeripheralUnsubscribed(address) } }
        override fun onMtuChanged(address: String,mtu: Int) { peripheralMtu[address]=mtu.coerceIn(23,517) }
        override fun onRead(address: String,requestId: Int,offset: Int) = emitServer(address) { onAdvertRead(address,requestId,offset) }
        override fun onWrite(address: String,requestId: Int,characteristic: java.util.UUID,value: ByteArray,responseNeeded: Boolean) {
            if (characteristic == PairingGatt.TX) {
                val owned=value.copyOf();emitServer(address) { onWriteRequest(address,requestId,owned,responseNeeded) }
            }
        }
        override fun onSubscription(address: String,requestId: Int,enabled: Boolean,responseNeeded: Boolean) {
            if (responseNeeded) endpoint.respond(address,requestId,0,null)
            val mtu=peripheralMtu[address] ?: 23
            emitServer(address) { if(enabled)onPeripheralSubscribed(address,mtu) else onPeripheralUnsubscribed(address) }
        }
        override fun onNotificationSent(address: String,status: Int) = emitServer(address) { onNotificationSent(address,status) }
        override fun onLeaseClosed() {
            closed=true;clients.values.toList().forEach(::closeClient);peripheralMtu.clear();listener=null
        }
    }
    companion object {
        fun shared(context: Context, callbackExecutor: BleExecutor, onUnavailable: () -> Unit = {}): AndroidPairingPort {
            val app = context.applicationContext
            return AndroidPairingPort(callbackExecutor,{ listener ->
                AndroidBleHub.acquireShared(app,BleServiceOwner.PAIRING,
                    HubServiceDefinition(PairingGatt.SERVICE,PairingGatt.TX,PairingGatt.RX,PairingGatt.ADVERT,false),listener)
            }, AndroidPairingClients(app),onUnavailable)
        }
    }
}

/** Android-only wire operations. Every callback is filtered by service AND characteristic identity. */
@SuppressLint("MissingPermission")
private class AndroidPairingClients(private val context: Context) : PairingClientFactory {
    override fun open(address: String,handler: Handler,listener: PairingClientListener): PairingClient? {
        val manager=context.getSystemService(BluetoothManager::class.java) ?: return null
        val device=manager.adapter?.getRemoteDevice(address) ?: return null
        val callback=object:BluetoothGattCallback(){
            override fun onConnectionStateChange(gatt:BluetoothGatt,status:Int,newState:Int) {
                if(status!=0 || newState==BluetoothProfile.STATE_DISCONNECTED)listener.onDisconnected()
                else if(newState==BluetoothProfile.STATE_CONNECTED)listener.onConnected()
            }
            override fun onMtuChanged(gatt:BluetoothGatt,mtu:Int,status:Int){listener.onMtu(if(status==0)mtu else 23)}
            override fun onServicesDiscovered(gatt:BluetoothGatt,status:Int){
                val service=gatt.getService(PairingGatt.SERVICE)
                val advert=service?.getCharacteristic(PairingGatt.ADVERT)
                val tx=service?.getCharacteristic(PairingGatt.TX)
                val rx=service?.getCharacteristic(PairingGatt.RX)
                listener.onServices(status==0 && advert!=null && tx!=null && rx?.getDescriptor(EntercomGatt.CCCD)!=null &&
                    advert.properties and BluetoothGattCharacteristic.PROPERTY_READ!=0 &&
                    tx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE!=0 &&
                    rx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY!=0)
            }
            override fun onCharacteristicRead(gatt:BluetoothGatt,characteristic:BluetoothGattCharacteristic,value:ByteArray,status:Int){
                if(characteristic.service.uuid==PairingGatt.SERVICE && characteristic.uuid==PairingGatt.ADVERT)listener.onAdvert(value.copyOf(),status)
            }
            override fun onDescriptorWrite(gatt:BluetoothGatt,descriptor:BluetoothGattDescriptor,status:Int){
                if(descriptor.characteristic.service.uuid==PairingGatt.SERVICE && descriptor.characteristic.uuid==PairingGatt.RX && descriptor.uuid==EntercomGatt.CCCD)listener.onSubscribed(status==0)
            }
            override fun onCharacteristicChanged(gatt:BluetoothGatt,characteristic:BluetoothGattCharacteristic,value:ByteArray){
                if(characteristic.service.uuid==PairingGatt.SERVICE && characteristic.uuid==PairingGatt.RX)listener.onChunk(value.copyOf())
            }
            override fun onCharacteristicWrite(gatt:BluetoothGatt,characteristic:BluetoothGattCharacteristic,status:Int){
                if(characteristic.service.uuid==PairingGatt.SERVICE && characteristic.uuid==PairingGatt.TX)listener.onWritten(if(status==0)BleRadio.STATUS_OK else BleRadio.STATUS_FAILED)
            }
            override fun onServiceChanged(gatt:BluetoothGatt){listener.onInvalidated()}
        }
        val gatt=device.connectGatt(context,false,callback,BluetoothDevice.TRANSPORT_LE,BluetoothDevice.PHY_LE_1M_MASK,handler) ?: return null
        return object:PairingClient {
            private fun characteristic(uuid:java.util.UUID)=gatt.getService(PairingGatt.SERVICE)?.getCharacteristic(uuid)
            override fun requestMtu():Boolean {
                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK,BluetoothDevice.PHY_LE_2M_MASK,BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                return gatt.requestMtu(517)
            }
            override fun discoverServices()=gatt.discoverServices()
            override fun readAdvert():Boolean=characteristic(PairingGatt.ADVERT)?.let(gatt::readCharacteristic)==true
            override fun subscribe():Boolean {
                val rx=characteristic(PairingGatt.RX) ?: return false
                val descriptor=rx.getDescriptor(EntercomGatt.CCCD) ?: return false
                return gatt.setCharacteristicNotification(rx,true) && gatt.writeDescriptor(descriptor,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)==BluetoothStatusCodes.SUCCESS
            }
            override fun write(bytes:ByteArray):Int {
                val tx=characteristic(PairingGatt.TX) ?: return BleRadio.STATUS_FAILED
                return when(gatt.writeCharacteristic(tx,bytes,BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)){
                    BluetoothStatusCodes.SUCCESS->BleRadio.STATUS_OK
                    BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY->BleRadio.STATUS_BUSY
                    else->BleRadio.STATUS_FAILED
                }
            }
            override fun disconnect()=gatt.disconnect()
            override fun close()=gatt.close()
        }
    }
}
