package com.beprajwal.entercom.ble

import com.beprajwal.entercom.core.PairingRole

class FakePairingPort : PairingPort {
    lateinit var listener: PairingPortListener
    val calls = mutableListOf<String>()
    val results = ArrayDeque<Int>()
    val chunks = mutableListOf<ByteArray>()
    var onChunk: (() -> Unit)? = null
    override fun attach(listener: PairingPortListener) { this.listener = listener; calls += "attach" }
    override fun start(role: PairingRole) { calls += "start"; listener.onPowerChanged(true) }
    override fun stop() { calls += "stop" }
    override fun probe(address: String) { calls += "probe $address" }
    override fun connect(address: String) { calls += "connect $address" }
    override fun disconnect(address: String) { calls += "disconnect $address" }
    override fun subscribe(address: String) { calls += "subscribe $address" }
    override fun writeChunk(address: String, bytes: ByteArray): Int = chunk("write", address, bytes)
    override fun notifyChunk(address: String, bytes: ByteArray): Int = chunk("notify", address, bytes)
    private fun chunk(kind: String, address: String, bytes: ByteArray): Int {
        calls += "$kind $address"
        val result = results.removeFirstOrNull() ?: BleRadio.STATUS_OK
        if (result == BleRadio.STATUS_OK) chunks += bytes.copyOf()
        onChunk?.invoke()
        return result
    }
    data class Response(val address: String, val id: Int, val status: Int, val bytes: ByteArray?)
    val responses = mutableListOf<Response>()
    override fun respond(address: String, requestId: Int, status: Int, bytes: ByteArray?) {
        responses += Response(address,requestId,status,bytes?.copyOf())
    }
}
