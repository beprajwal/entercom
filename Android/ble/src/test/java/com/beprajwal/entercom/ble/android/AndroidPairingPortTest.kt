package com.beprajwal.entercom.ble.android

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.ScanCallback
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.beprajwal.entercom.ble.*
import com.beprajwal.entercom.core.PairingRole
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AndroidPairingPortTest {
    private class Executor : BleExecutor {
        val queued=ArrayDeque<Runnable>()
        override val isCurrentThread=true
        override fun execute(command:Runnable){queued+=command}
        override fun executeAfter(delayMillis:Long,task:Runnable){queued+=task}
        override fun cancel(task:Runnable){queued.remove(task)}
        fun drain(){while(queued.isNotEmpty())queued.removeFirst().run()}
    }
    private class Server : HubServer {
        val added=mutableListOf<BluetoothGattService>();var closes=0
        val responses=mutableListOf<Pair<Int,ByteArray?>>()
        override fun add(service:BluetoothGattService):Boolean{added+=service;return true}
        override fun remove(service:BluetoothGattService)=Unit
        override fun respond(address:String,id:Int,status:Int,offset:Int,value:ByteArray?){responses+=status to value}
        override fun notify(address:String,characteristic:BluetoothGattCharacteristic,value:ByteArray)=BleRadio.STATUS_OK
        override fun cancel(address:String)=Unit
        override fun close(){closes++}
    }
    private class Platform : HubPlatform {
        override var isPoweredOn=true
        val server=Server();lateinit var callback:BluetoothGattServerCallback
        var power:((Boolean)->Unit)?=null;var scans=0;var stops=0;var advertising:AdvertiseCallback?=null
        override fun registerPower(handler:Handler,changed:(Boolean)->Unit){power=changed}
        override fun unregisterPower()=Unit
        override fun openServer(callback:BluetoothGattServerCallback):HubServer{this.callback=callback;return server}
        override fun advertise(plan:AdvertisementPlan,lowLatency:Boolean,callback:AdvertiseCallback):Boolean{advertising=callback;return true}
        override fun stopAdvertising(callback:AdvertiseCallback)=Unit
        override fun scan(services:Set<UUID>,lowPower:Boolean,callback:ScanCallback):Boolean{scans++;return true}
        override fun stopScan(callback:ScanCallback){stops++}
    }
    private class Client(val listener:PairingClientListener) : PairingClient {
        val calls=mutableListOf<String>();var accepted=true;var writes=0;var closes=0
        override fun requestMtu():Boolean{calls+="mtu";return accepted}
        override fun discoverServices():Boolean{calls+="services";return accepted}
        override fun readAdvert():Boolean{calls+="read";return accepted}
        override fun subscribe():Boolean{calls+="subscribe";return accepted}
        override fun write(bytes:ByteArray):Int{writes++;return BleRadio.STATUS_OK}
        override fun disconnect(){calls+="disconnect"}
        override fun close(){closes++}
    }
    private class Listener : PairingPortListener {
        val events=mutableListOf<String>()
        override fun onPowerChanged(on:Boolean){events+="power $on"}
        override fun onDiscovered(address:String){events+="discovered $address"}
        override fun onProbeValue(address:String,value:ByteArray?,status:Int){events+="probe $address $status"}
        override fun onConnected(address:String){events+="connected $address"}
        override fun onSetupFailed(address:String){events+="failed $address"}
        override fun onDisconnected(address:String){events+="disconnected $address"}
        override fun onSubscribed(address:String,mtu:Int){events+="subscribed $address $mtu"}
        override fun onChunk(address:String,bytes:ByteArray){events+="chunk $address"}
        override fun onPeripheralSubscribed(address:String,mtu:Int){events+="peripheral $address $mtu"}
        override fun onPeripheralUnsubscribed(address:String){events+="unsubscribed $address"}
        override fun onAdvertRead(address:String,requestId:Int,offset:Int){events+="read $address $offset"}
        override fun onWriteRequest(address:String,requestId:Int,bytes:ByteArray,responseNeeded:Boolean){events+="write $address"}
        override fun onChunkWritten(address:String,status:Int){events+="written $address $status"}
        override fun onNotificationSent(address:String,status:Int){events+="notified $address $status"}
    }
    private class Rig {
        val context:Context=RuntimeEnvironment.getApplication();val executor=Executor();val platform=Platform()
        val hub=AndroidBleHub(context,Handler(Looper.getMainLooper()),platform)
        val clients=mutableListOf<Client>();val listener=Listener();var unavailable=0;var openFails=false
        val port=AndroidPairingPort(executor,{ l->hub.acquire(BleServiceOwner.PAIRING,
            HubServiceDefinition(PairingGatt.SERVICE,PairingGatt.TX,PairingGatt.RX,PairingGatt.ADVERT,false),l)},
            PairingClientFactory { _,_,l -> if(openFails)null else Client(l).also{clients+=it} },{unavailable++})
        init{port.attach(listener)}
        fun drain(){shadowOf(Looper.getMainLooper()).idle();executor.drain()}
        fun start(role:PairingRole=PairingRole.Joiner){port.start(role);drain();listener.events.clear()}
        fun ready(client:Client=clients.last(),mtu:Int=517){client.listener.onConnected();client.listener.onMtu(mtu);client.listener.onServices(true);drain()}
    }
    @Test fun joinerUsesOneHubScanAndProbeSetupIsStrictlySequential() {
        val r=Rig();r.start();assertEquals(1,r.platform.scans)
        r.port.probe("A");val client=r.clients.single();client.listener.onConnected()
        assertEquals(listOf("mtu"),client.calls)
        client.listener.onMtu(23);assertEquals(listOf("mtu","services"),client.calls)
        client.listener.onServices(true);assertEquals(listOf("mtu","services","read"),client.calls)
        client.listener.onAdvert(ByteArray(12),0);r.drain()
        assertEquals(listOf("probe A 0"),r.listener.events);assertEquals(1,r.platform.scans)
        r.port.disconnect("A");assertEquals(0,client.closes);client.listener.onDisconnected();r.drain();assertEquals(1,client.closes)
        assertEquals("disconnected A",r.listener.events.last());r.port.stop()
    }
    @Test fun selectedPathUpgradesProbeAndWaitsForCccdCompletionBeforeSubscription() {
        val r=Rig();r.start();r.port.probe("A");val c=r.clients.single();r.port.connect("A")
        r.ready(c);assertEquals("connected A",r.listener.events.last());assertFalse(c.calls.contains("read"))
        r.port.subscribe("A");assertEquals("subscribe",c.calls.last())
        assertFalse(r.listener.events.any{it.startsWith("subscribed")})
        c.listener.onSubscribed(true);r.drain();assertEquals("subscribed A 517",r.listener.events.last());r.port.stop()
    }
    @Test fun missingServiceOrCharacteristicAndSubscriptionFailuresCloseGattExactlyOnce() {
        val r=Rig();r.start();r.port.connect("A");var c=r.clients.last()
        c.listener.onConnected();c.listener.onMtu(23);c.listener.onServices(false);r.drain()
        assertEquals(listOf("failed A"),r.listener.events);assertEquals(1,c.closes)
        c.listener.onDisconnected();r.drain();assertEquals(1,c.closes);assertEquals(1,r.listener.events.size)
        r.port.connect("A");c=r.clients.last();r.ready(c);r.port.subscribe("A");c.listener.onSubscribed(false);r.drain()
        assertEquals("failed A",r.listener.events.last());assertEquals(1,c.closes);r.port.stop()
    }
    @Test fun immediateGattOperationRejectionFailsAndClosesClient() {
        val r=Rig();r.start();r.port.probe("A");val c=r.clients.single();c.accepted=false
        c.listener.onConnected();r.drain();assertEquals(1,c.closes);assertEquals(listOf("failed A"),r.listener.events);r.port.stop()
    }
    @Test fun staleCallbacksCannotFailNewConnectionAtSameAddress() {
        val r=Rig();r.start();r.port.connect("A");val old=r.clients.single();r.ready(old)
        // Connected was queued to caller; reconnect before delivery invalidates it.
        r.listener.events.clear();old.listener.onDisconnected();r.port.connect("A");val fresh=r.clients.last()
        old.listener.onServices(false);r.executor.drain();assertTrue(r.listener.events.isEmpty())
        r.ready(fresh);assertEquals(listOf("connected A"),r.listener.events);assertEquals(1,old.closes);r.port.stop()
    }
    @Test fun readFailureAndConnectRejectionPreserveTypedProbeStatusAndCloseAllResources() {
        val r=Rig();r.start();r.port.probe("A");val c=r.clients.single();r.ready(c)
        c.listener.onAdvert(null,5);r.drain();assertEquals("probe A 5",r.listener.events.last())
        r.port.disconnect("A");c.listener.onDisconnected();r.drain();assertEquals(1,c.closes)
        r.openFails=true;r.port.connect("B");r.drain();assertEquals("failed B",r.listener.events.last());r.port.stop()
    }
    @Test fun powerOffClosesClientsAndStopIsIdempotentAndInvalidatesQueuedDelivery() {
        val r=Rig();r.start();r.port.connect("A");val c=r.clients.single();r.ready(c)
        r.platform.power!!(false);r.drain();assertEquals(1,c.closes);assertEquals("power false",r.listener.events.last())
        r.platform.power!!(true);r.port.stop();r.port.stop();r.drain()
        assertEquals(1,c.closes);assertEquals(2,r.platform.stops);assertFalse(r.listener.events.last()=="power true")
    }
    @Test fun inviterPublishesExactCharacteristicsAndAdvertisingFailureReportsAvailability() {
        val r=Rig();r.start(PairingRole.Inviter(ByteArray(12)))
        val service=r.platform.server.added.single();assertEquals(PairingGatt.SERVICE,service.uuid)
        assertEquals(BluetoothGattCharacteristic.PROPERTY_READ,service.getCharacteristic(PairingGatt.ADVERT).properties)
        assertEquals(BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,service.getCharacteristic(PairingGatt.TX).properties)
        assertNotNull(service.getCharacteristic(PairingGatt.RX).getDescriptor(EntercomGatt.CCCD))
        r.platform.callback.onServiceAdded(0,service);r.drain()
        r.platform.advertising!!.onStartFailure(AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE);r.drain()
        assertEquals(1,r.unavailable);r.port.stop();r.drain();assertEquals(1,r.platform.server.closes)
    }
    @Test fun inviterServerCallbacksUseSubscriptionMtuAndKeepControlReadIndependent() {
        val r=Rig();r.start(PairingRole.Inviter(ByteArray(12)));val service=r.platform.server.added.single()
        r.platform.callback.onServiceAdded(0,service);r.drain()
        val device=r.context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice("00:11:22:33:44:55")
        r.platform.callback.onConnectionStateChange(device,0,BluetoothProfile.STATE_CONNECTED);r.drain()
        r.platform.callback.onMtuChanged(device,103);r.drain()
        r.platform.callback.onCharacteristicReadRequest(device,1,4,service.getCharacteristic(PairingGatt.ADVERT));r.drain()
        assertTrue(r.listener.events.contains("read ${device.address} 4"))
        r.platform.callback.onDescriptorWriteRequest(device,2,service.getCharacteristic(PairingGatt.RX).getDescriptor(EntercomGatt.CCCD),false,true,0,byteArrayOf(1,0));r.drain()
        assertTrue(r.listener.events.contains("peripheral ${device.address} 103"))
        r.platform.callback.onDescriptorWriteRequest(device,3,service.getCharacteristic(PairingGatt.RX).getDescriptor(EntercomGatt.CCCD),false,true,0,byteArrayOf(0,0));r.drain()
        assertTrue(r.listener.events.contains("unsubscribed ${device.address}"));r.port.stop()
    }
    @Test fun serviceInvalidationAfterLinkUpClosesClientAndFailsSetup() {
        val r=Rig();r.start();r.port.connect("A");val c=r.clients.single();r.ready(c)
        r.port.subscribe("A");c.listener.onSubscribed(true);r.drain();r.listener.events.clear()
        c.listener.onInvalidated();r.drain()
        assertEquals(1,c.closes);assertEquals(listOf("failed A"),r.listener.events);r.port.stop()
    }
    @Test fun setupTimeoutAndMissingDisconnectCallbackCloseEachGattOnce() {
        val r=Rig();r.start();r.port.probe("A");val first=r.clients.single()
        shadowOf(Looper.getMainLooper()).idleFor(10,java.util.concurrent.TimeUnit.SECONDS);r.drain()
        assertEquals(1,first.closes);assertEquals("failed A",r.listener.events.last())
        r.port.probe("A");val second=r.clients.last();r.ready(second)
        r.port.disconnect("A");shadowOf(Looper.getMainLooper()).idleFor(5,java.util.concurrent.TimeUnit.SECONDS);r.drain()
        assertEquals(1,second.closes);assertEquals("disconnected A",r.listener.events.last());r.port.stop()
    }
    @Test fun upgradingProbeFromAnotherCallbackLaneKeepsExistingGattAndSerialRead() {
        val r=Rig();r.start();r.port.probe("A");val c=r.clients.single();r.ready(c)
        // Probe ADVERT is in flight; caller lane is not the hub's Looper.
        val worker=Thread{r.port.connect("A")};worker.start();worker.join(1000)
        assertFalse(worker.isAlive);shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1,r.clients.size);assertEquals(0,c.closes)
        c.listener.onAdvert(ByteArray(12),0);r.drain()
        assertEquals(listOf("connected A"),r.listener.events);r.port.stop()
    }

    @Test fun queuedChunkIsDiscardedWhenClientFailsBeforeCallbackExecutorDelivery() {
        val r=Rig();r.start();r.port.connect("A");val c=r.clients.single();r.ready(c)
        r.port.subscribe("A");c.listener.onSubscribed(true);r.drain();r.listener.events.clear()
        c.listener.onChunk(byteArrayOf(1));c.listener.onInvalidated();r.executor.drain()
        assertEquals(listOf("failed A"),r.listener.events);r.port.stop()
    }

}
