package com.beprajwal.entercom

import com.beprajwal.entercom.ble.BleRadio
import com.beprajwal.entercom.ble.BleRadioListener
import com.beprajwal.entercom.ble.BleExecutor
import com.beprajwal.entercom.core.Hex

/**
 * A radio the test plays: every call is recorded as a line (`"connect A"`,
 * `"writeCtrl A <hex>"`, `"respond A 3 8 -"` …) and the test answers through
 * [listener], as the phone would. [results] scripts what `writeChunk` /
 * `notifyChunk` return (default OK); accepted chunks are kept per address in
 * [chunks].
 */
class FakeBleRadio : BleRadio {
    lateinit var listener: BleRadioListener
    val calls = mutableListOf<String>()

    /** Return values for the next `writeChunk` / `notifyChunk` calls, in order; OK once empty. */
    val results = ArrayDeque<Int>()

    /** Chunks the radio took (status OK), per address, in order. */
    val chunks = mutableMapOf<String, MutableList<ByteArray>>()
    var acknowledgedChunks = 0

    /** Called inside `startScan`, to play a platform that calls back synchronously. */
    var onStartScan: (() -> Unit)? = null

    var onChunk: ((String) -> Unit)? = null

    override var isPoweredOn = true

    /** The recorded calls since the last [take], then forgets them. */
    fun take(): List<String> = calls.toList().also { calls.clear() }

    /** The recorded calls matching [prefix] since the last [take] (kept). */
    fun calls(prefix: String): List<String> = calls.filter { it.startsWith(prefix) }

    override fun attach(listener: BleRadioListener) {
        this.listener = listener
        calls += "attach"
    }

    override fun startScan(lowPower: Boolean, attemptId: Long) {
        calls += "startScan ${if (lowPower) "lowPower" else "balanced"}"
        onStartScan?.invoke()
    }

    override fun stopScan() {
        calls += "stopScan"
    }

    override fun startAdvertising(lowLatency: Boolean) {
        calls += "startAdvertising ${if (lowLatency) "lowLatency" else "balanced"}"
    }

    override fun stopAdvertising() {
        calls += "stopAdvertising"
    }

    override fun publishService() {
        calls += "publishService"
    }

    override fun removeService() {
        calls += "removeService"
    }

    override fun close() {
        calls += "close"
    }

    override fun connect(address: String) {
        calls += "connect $address"
    }

    override fun disconnect(address: String) {
        calls += "disconnect $address"
    }

    override fun disconnectCentral(address: String) {
        calls += "disconnectCentral $address"
    }

    override fun requestMtu(address: String, mtu: Int) {
        calls += "requestMtu $address $mtu"
    }

    override fun discoverServices(address: String) {
        calls += "discoverServices $address"
    }

    override fun readCtrl(address: String) {
        calls += "readCtrl $address"
    }

    override fun writeCtrl(address: String, value: ByteArray) {
        calls += "writeCtrl $address ${Hex.encode(value)}"
    }

    override fun subscribe(address: String) {
        calls += "subscribe $address"
    }

    override fun writeChunk(address: String, chunk: ByteArray): Int = take(address, chunk, "writeChunk")

    override fun readRssi(address: String) {
        calls += "readRssi $address"
    }

    override fun respond(address: String, requestId: Int, status: Int, value: ByteArray?) {
        calls += "respond $address $requestId $status ${value?.let(Hex::encode) ?: "-"}"
    }

    override fun notifyChunk(address: String, chunk: ByteArray): Int = take(address, chunk, "notifyChunk")

    private fun take(address: String, chunk: ByteArray, name: String): Int {
        val status = results.removeFirstOrNull() ?: BleRadio.STATUS_OK
        calls += "$name $address ${chunkLabel(chunk)} $status"
        if (status == BleRadio.STATUS_OK) chunks.getOrPut(address) { mutableListOf() } += chunk
        if (status == BleRadio.STATUS_OK) onChunk?.invoke(address)
        return status
    }

    companion object {
        /** `key/index/count` from a chunk's header, e.g. `0/1/5`. */
        fun chunkLabel(chunk: ByteArray): String {
            fun u16(at: Int) = ((chunk[at].toInt() and 0xFF) shl 8) or (chunk[at + 1].toInt() and 0xFF)
            return "${u16(0)}/${u16(2)}/${u16(4)}"
        }
    }
}

/** Runs everything at once on the caller's thread; delayed tasks are kept for the test to inspect (it calls `tick()` itself). */
class InlineBleExecutor : BleExecutor {
    val delayed = mutableListOf<Pair<Long, Runnable>>()

    override val isCurrentThread: Boolean get() = true

    override fun execute(command: Runnable) = command.run()

    override fun executeAfter(delayMillis: Long, task: Runnable) {
        delayed += delayMillis to task
    }

    override fun cancel(task: Runnable) {
        delayed.removeAll { it.second === task }
    }
}
