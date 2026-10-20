package com.beprajwal.entercom.ble

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException

/** Crosses from the shared physical lane to one transport lane, validating at delivery, not enqueue. */
internal class BleCallbackDispatcher(private val executor: BleExecutor, private val active: () -> Boolean) {
    private val generations = ConcurrentHashMap<String, Long>()
    fun advance(address: String): Long = requireNotNull(generations.merge(address, 1L, Long::plus))
    fun generation(address: String): Long = generations[address] ?: 0L
    fun current(address: String, generation: Long) = generation(address) == generation
    fun dispatch(valid: () -> Boolean = { true }, callback: () -> Unit) {
        if (!active()) return
        try { executor.execute { if (active() && valid()) callback() } }
        catch (failure: RejectedExecutionException) { if (active()) throw failure }
    }
    fun dispatch(address: String, generation: Long, valid: () -> Boolean = { true }, callback: () -> Unit) =
        dispatch({ current(address, generation) && valid() }, callback)
}
