package com.beprajwal.entercom

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import androidx.annotation.MainThread
import com.beprajwal.entercom.app.loop.LoopCoordinator
import com.beprajwal.entercom.app.loop.LoopLoad
import com.beprajwal.entercom.app.loop.LoopRuntime
import com.beprajwal.entercom.app.storage.AndroidLoopStore
import com.beprajwal.entercom.loop.LoopStore
import com.beprajwal.entercom.ble.BleExecutor
import com.beprajwal.entercom.ble.BleRadio
import com.beprajwal.entercom.ble.android.AndroidBleRadio
import com.beprajwal.entercom.ble.android.BleHandlerExecutor
import com.beprajwal.entercom.core.BroadcastResult
import com.beprajwal.entercom.core.EntercomLog
import com.beprajwal.entercom.core.MessageType
import com.beprajwal.entercom.core.MessengerEvent
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.PayloadException
import com.beprajwal.entercom.core.TextPreset
import com.beprajwal.entercom.loop.Loop
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Metadata for the Activity route/header; the service alone consumes Messenger events. */
data class OnAirSession(val loop: Loop, val callSign: String, val nodeId: NodeId)

/** Construction seams keep host lifecycle tests free of BLE threads and real coroutine timers. */
internal data class OnAirDependencies(
    val speechFactory: (OnAirService) -> PresetSpeech = { PresetSpeaker(it) },
    val executorFactory: () -> BleExecutor = { BleHandlerExecutor() },
    val radioFactory: (OnAirService, BleExecutor) -> BleRadio = { service, executor ->
        AndroidBleRadio.shared(service, executor)
    },
    val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    val loopStoreFactory: (OnAirService) -> LoopStore = { AndroidLoopStore(it) },
    val hasBluetoothPermissions: (OnAirService) -> Boolean = ::hasLoopPermissions,
    val canStartLoops: (OnAirService) -> Boolean = { service ->
        hasLoopPermissions(service) && service.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.isEnabled == true
    },
    val monotonicSeconds: () -> Double = { SystemClock.elapsedRealtime() / 1000.0 },
    val wallClockMillis: () -> Long = System::currentTimeMillis,
)

class OnAirService : Service() {
    inner class LocalBinder : Binder() { val service: OnAirService get() = this@OnAirService }
    private val binder = LocalBinder()
    internal var dependencies = OnAirDependencies()
    internal var activeStack: OnAirStack? = null
        private set
    private val mutableSession = MutableStateFlow<OnAirSession?>(null)
    val session: StateFlow<OnAirSession?> = mutableSession.asStateFlow()
    private val mutableTalkState = MutableStateFlow(TalkState())
    val talkState: StateFlow<TalkState> = mutableTalkState.asStateFlow()

    private var executor: BleExecutor? = null
    private var radio: BleRadio? = null
    private var scope: CoroutineScope? = null
    private var collector: Job? = null
    private var reducer: TalkReducer? = null
    private var foreground = false
    private var speech: PresetSpeech? = null
    private var serviceScope: CoroutineScope? = null
    private var loopOwner: LoopCoordinator? = null
    private var restoring = false

    /** One coordinator survives every Activity binding for this service lifetime. */
    @MainThread
    fun coordinator(): LoopCoordinator {
        loopOwner?.let { return it }
        val deps = dependencies
        val ownerScope = serviceScope ?: CoroutineScope(SupervisorJob() + deps.mainDispatcher).also { serviceScope = it }
        return LoopCoordinator(deps.loopStoreFactory(this), { NodeIdStore(this).load() },
            { getSharedPreferences("entercom", MODE_PRIVATE).getString("call-sign", "REALME") ?: "REALME" },
            object : LoopRuntime {
                override fun start(loop: Loop, callSign: String) = goOnAir(loop, callSign)
                override fun stop() {
                    clearSession()
                    if (loopOwner?.state?.value?.library?.active == null) stopSelf()
                }
                override fun clearTraffic() { mutableTalkState.value = TalkState() }
                override suspend fun broadcast(type: MessageType, payload: ByteArray): BroadcastResult =
                    activeStack?.messenger?.broadcast(type, payload) ?: throw IllegalStateException("Not on air")
            }, deps.mainDispatcher, deps.ioDispatcher, ownerScope, deps.wallClockMillis,
            { (deps.monotonicSeconds() * 1000).toLong() }, canStart = { deps.canStartLoops(this) },
            isUnlocked = { !getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked },
            log = { EntercomLog.lifecycle.notice(it) }).also { loopOwner = it }
    }

    /** Called by a foreground-service command or the visible bound Activity. */
    @MainThread
    fun restoreLoops() {
        if (restoring) return
        restoring = true
        val owner = coordinator()
        serviceScope!!.launch {
            try {
                if (owner.state.value.load == LoopLoad.Ready) owner.resume() else owner.load()
                if (activeStack == null) {
                    val state = owner.state.value
                    when {
                        state.load is LoopLoad.Failed -> if (dependencies.hasBluetoothPermissions(this@OnAirService))
                            showForeground("STORAGE ERROR · OPEN ENTERCOM")
                        state.library.active == null -> { removeForeground(); stopSelf() }
                        dependencies.hasBluetoothPermissions(this@OnAirService) -> showForeground("LOOP SAVED · BLUETOOTH OFF")
                    }
                }
            } finally { restoring = false }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (activeStack != null) return START_STICKY
        // Revoked Bluetooth permission cannot legally promote a connectedDevice FGS.
        // The durable selection stays intact for the next visible Activity recovery.
        if (!dependencies.hasBluetoothPermissions(this)) { stopSelf(); return START_STICKY }
        showForeground("RESTORING LOOP")
        restoreLoops()
        return START_STICKY
    }

    /** Called by the visible, permission-granted Activity after binding. */
    @MainThread
    fun goOnAir(loop: Loop, callSign: String) {
        clearSession()
        val deps = dependencies
        try {
            showForeground("ON AIR · ${loop.name}")
            val node = NodeIdStore(this).load()
            val ownedExecutor = deps.executorFactory().also { executor = it }
            val ownedRadio = deps.radioFactory(this, ownedExecutor).also { radio = it }
            val ownedScope = CoroutineScope(SupervisorJob() + deps.dispatcher).also { scope = it }
            val stack = OnAirStack(node, callSign, loop, ownedRadio, ownedExecutor,
                deps.monotonicSeconds, ownedScope, dispatcher = deps.dispatcher.limitedParallelism(1),
                pumpContext = deps.dispatcher, wallClockMillis = deps.wallClockMillis)
            activeStack = stack
            mutableSession.value = OnAirSession(loop, callSign, node)
            val speaker = deps.speechFactory(this).also { speech = it }
            val clock = SimpleDateFormat("HH:mm", Locale.ROOT)
            val talkReducer = TalkReducer({ clock.format(Date(it)) }, deps.monotonicSeconds).also { reducer = it }
            // The channel has exactly one consumer. UI collects the snapshots instead.
            val runtimeGeneration = loopOwner?.generation
            collector = ownedScope.launch(deps.mainDispatcher) {
                for (event in stack.messenger.events) {
                    if (activeStack === stack) {
                        if (runtimeGeneration != null) loopOwner?.onEvent(event, runtimeGeneration)
                        if (activeStack !== stack || loopOwner?.canSend == false) continue
                        mutableTalkState.value = talkReducer.reduce(mutableTalkState.value, event, deps.wallClockMillis(), node)
                        if (event is MessengerEvent.Received && event.envelope.type == MessageType.PRESET) {
                            val preset = try { TextPreset.decode(event.envelope.payload) } catch (_: PayloadException) { null }
                            preset?.let { speaker.speak(it.spokenText) }
                        }
                    }
                }
            }
            stack.start()
            // Started + bound ownership survives Activity unbind/death. Establish the
            // loop first: an early onStartCommand must never self-stop a live session.
            startService(Intent(this, OnAirService::class.java))
            EntercomLog.lifecycle.notice("on air ${loop.name} as $callSign node $node")
        } catch (failure: Exception) {
            offAir()
            throw failure
        }
    }

    /** Transport acceptance is recorded as sent, never as an end-to-end ACK. */
    suspend fun broadcast(label: String, urgent: Boolean): BroadcastResult? = withContext(dependencies.mainDispatcher) {
        if (loopOwner?.canSend == false) return@withContext null
        val stack = activeStack ?: return@withContext null
        val talkReducer = reducer ?: return@withContext null
        val preset = TextPreset(label, urgent)
        val result = stack.messenger.broadcast(MessageType.PRESET, preset.payload)
        // A send may finish after leaving or replacing its session.
        if (activeStack !== stack || loopOwner?.canSend == false) return@withContext null
        mutableTalkState.value = talkReducer.sent(mutableTalkState.value, result, preset.label, urgent, dependencies.wallClockMillis())
        result
    }

    @MainThread
    fun offAir() {
        clearSession()
        stopSelf()
    }

    private fun clearSession() {
        val stack = activeStack
        val oldScope = scope
        val wasOnAir = mutableSession.value != null
        activeStack = null
        mutableSession.value = null
        mutableTalkState.value = TalkState()
        reducer = null
        collector?.cancel()
        collector = null
        speech?.shutdown()
        speech = null
        try {
            if (stack != null) stack.stop() else radio?.close()
        } finally {
            // Handler close posts its quit marker after transport.stop's cleanup;
            // it never joins or blocks Main. Messenger must drain before cancellation.
            (executor as? AutoCloseable)?.close()
            val run = stack?.runJob
            if (run == null) oldScope?.cancel() else run.invokeOnCompletion { oldScope?.cancel() }
            executor = null
            radio = null
            scope = null
            removeForeground()
            if (wasOnAir) EntercomLog.lifecycle.notice("off air")
        }
    }

    private fun showForeground(title: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "On air", NotificationManager.IMPORTANCE_LOW))
        val tap = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher).setContentTitle(title).setContentIntent(tap).setOngoing(true).build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        foreground = true
    }

    private fun removeForeground() {
        if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false }
    }

    override fun onDestroy() {
        serviceScope?.cancel()
        serviceScope = null
        loopOwner = null
        clearSession()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "on-air"
        const val NOTIFICATION_ID = 1
    }
}

private fun hasLoopPermissions(service: OnAirService): Boolean = listOf(
    android.Manifest.permission.BLUETOOTH_SCAN,
    android.Manifest.permission.BLUETOOTH_CONNECT,
    android.Manifest.permission.BLUETOOTH_ADVERTISE,
).all { service.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
