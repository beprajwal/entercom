package com.beprajwal.entercom

import com.beprajwal.entercom.ble.BleExecutor
import com.beprajwal.entercom.ble.BleRadio
import com.beprajwal.entercom.ble.BleTransport
import com.beprajwal.entercom.ble.LinkSelector
import com.beprajwal.entercom.core.CompositeTransport
import com.beprajwal.entercom.core.LoopTags
import com.beprajwal.entercom.core.Messenger
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.loop.Loop
import com.beprajwal.entercom.loop.LoopCipher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/** One sealed radio session. Stop its transport to let Messenger drain and finish. */
class OnAirStack(
    nodeId: NodeId,
    callSign: String,
    loop: Loop,
    radio: BleRadio,
    executor: BleExecutor,
    monotonicSeconds: () -> Double,
    private val scope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    pumpContext: CoroutineContext = Dispatchers.Default,
    wallClockMillis: () -> Long = System::currentTimeMillis,
) {
    val cipher = LoopCipher(loop)
    val tags = LoopTags(cipher)
    private val ble = BleTransport(nodeId, tags, LinkSelector(), radio, executor, monotonicSeconds, wallClockMillis)
    private val composite = CompositeTransport(listOf(CompositeTransport.Member(ble, 1)), pumpContext)
    val messenger = Messenger(nodeId, callSign, composite, monotonicSeconds, wallClockMillis = wallClockMillis,
        sealer = cipher, dispatcher = dispatcher)
    internal var runJob: Job? = null
        private set

    private var stopped = false

    init {
        ble.setSolePathCheck(messenger::isSolePath)
        ble.setVerifiedCheck(messenger::isVerified)
    }

    fun start() {
        if (runJob != null || stopped) return
        runJob = scope.launch { messenger.run() }
        composite.start()
    }

    fun stop() {
        if (stopped) return
        stopped = true
        composite.stop()
    }
}
