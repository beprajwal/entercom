package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.LoopTags
import com.beprajwal.entercom.core.NodeId
import org.junit.Assert.*
import org.junit.Test

class BleCallbackDispatchTest {
    private class Queued : BleExecutor {
        private var onLane = false
        private val tasks = ArrayDeque<Runnable>()
        override val isCurrentThread: Boolean get() = onLane
        override fun execute(command: Runnable) { tasks += command }
        override fun executeAfter(delayMillis: Long, task: Runnable) = Unit
        override fun cancel(task: Runnable) = Unit
        fun lane(action: () -> Unit) { check(!onLane); onLane = true; try { action() } finally { onLane = false } }
        fun drain() { while (tasks.isNotEmpty()) lane { tasks.removeFirst().run() } }
    }
    @Test fun alreadyQueuedOldGattCallbackCannotClearSameAddressNewConnect() {
        val executor = Queued()
        val fake = FakeBleRadio()
        val gate = BleCallbackDispatcher(executor) { true }
        val radio = object : BleRadio by fake {
            override fun connect(address: String) { gate.advance(address); fake.connect(address) }
            override fun disconnect(address: String) { gate.advance(address); fake.disconnect(address) }
        }
        val tags = LoopTags { listOf(0x11223344u) }
        val transport = BleTransport(NodeId(50u), tags, radio = radio, executor = executor, now = { 1000.0 })
        transport.start(); executor.drain(); fake.take()
        // A callback valid when the hub posts it is still pending in the transport's mailbox.
        executor.lane { fake.listener.onScanResult("A", -60) }; executor.drain()
        gate.dispatch("A", gate.generation("A")) { fake.listener.onDisconnected("A") }
        // In this service turn the old session is retired and a new same-address session starts.
        executor.lane {
            fake.listener.onServicesInvalidated("A")
            fake.listener.onScanResult("A", -60)
        }
        executor.drain()
        assertEquals(listOf("connect A", "disconnect A", "connect A"), fake.take())
        executor.lane { fake.listener.onConnected("A") }; executor.drain()
        assertEquals(listOf("requestMtu A 517"), fake.take())
        transport.stop(); executor.drain()
    }
}
